package app.axiko.agent

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.CancellationException

/** The pinned English ↔ Russian OPUS-MT exports share a Marian tokenizer and tensor layout. */
internal object SpecializedOpus {
    private const val EOS = 0
    private const val START = 62517
    private const val MAX_TOKENS = 512

    fun supports(from: String, to: String): Boolean =
        from == "en" && to == "ru" || from == "ru" && to == "en"

    fun translate(directory: File, args: JSONObject, cancelled: () -> Boolean): JSONObject {
        val from = args.getString("from")
        val to = args.getString("to")
        require(supports(from, to)) { "OPUS-MT поддерживает английский ↔ русский." }
        val prefix = "$from-$to"
        val tokenizer = Tokenizer(File(directory, "tokenizer.json"))
        val source = tokenizer.encode(args.getString("text"))
        checkActive(cancelled)

        val environment = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        val mask = OnnxTensor.createTensor(environment, arrayOf(LongArray(source.size) { 1 }))
        options.use {
            it.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            it.setInterOpNumThreads(1)
            mask.use {
                val encoded = environment.createSession(File(directory, "$prefix-encoder.onnx").path, options)
                    .use { session ->
                        OnnxTensor.createTensor(environment, arrayOf(source)).use { input ->
                            session.run(mapOf("input_ids" to input, "attention_mask" to mask)).use { result ->
                                val hidden = result.tensor("last_hidden_state")
                                OnnxTensor.createTensor(environment, hidden.floatBuffer, hidden.info.shape)
                            }
                        }
                    }
                return encoded.use {
                    checkActive(cancelled)
                    environment.createSession(File(directory, "$prefix-decoder.onnx").path, options).use { decoder ->
                        val tokens = decode(environment, decoder, encoded, mask, cancelled)
                        JSONObject().put("text", tokenizer.decode(tokens))
                            .put("credit", "OPUS-MT · University of Helsinki")
                    }
                }
            }
        }
    }

    private fun decode(
        environment: OrtEnvironment,
        decoder: OrtSession,
        encoded: OnnxTensor,
        mask: OnnxTensor,
        cancelled: () -> Boolean,
    ): List<Int> {
        val output = ArrayList<Int>()
        val cacheInputs = decoder.inputNames.filter { it.startsWith("past_key_values.") }
        val emptyShape = longArrayOf(1, 8, 0, 64)
        var initial: OrtSession.Result? = null
        var previous: OrtSession.Result? = null
        try {
            OnnxTensor.createTensor(environment, FloatBuffer.allocate(0), emptyShape).use { emptyCache ->
                var token = START
                while (output.size < MAX_TOKENS - 1) {
                    checkActive(cancelled)
                    val input = OnnxTensor.createTensor(environment, arrayOf(longArrayOf(token.toLong())))
                    val cached = OnnxTensor.createTensor(environment, booleanArrayOf(previous != null))
                    val next = input.use {
                        cached.use {
                            val inputs = linkedMapOf(
                                "input_ids" to input, "encoder_attention_mask" to mask,
                                "encoder_hidden_states" to encoded, "use_cache_branch" to cached,
                            )
                            for (name in cacheInputs) {
                                // The first pass retains cross-attention keys for the source.
                                // Only self-attention keys are updated on subsequent steps.
                                val source = if (".encoder." in name) initial else previous
                                inputs[name] = source?.tensor(name.replaceFirst("past_key_values.", "present.")) ?: emptyCache
                            }
                            decoder.run(inputs)
                        }
                    }
                    val old = previous
                    previous = next
                    if (old != null && old !== initial) old.close()
                    if (initial == null) initial = next
                    token = bestToken(next.tensor("logits").floatBuffer)
                    if (token == EOS) return output
                    output.add(token)
                }
            }
            throw IllegalArgumentException("Перевод не поместился в ограничение модели. Разбейте текст на части.")
        } finally {
            if (previous !== initial) previous?.close()
            initial?.close()
        }
    }

    private fun bestToken(scores: FloatBuffer): Int {
        var best = EOS
        var bestScore = Float.NEGATIVE_INFINITY
        while (scores.hasRemaining()) {
            val id = scores.position()
            val score = scores.get()
            if (id != START && score > bestScore) {
                best = id
                bestScore = score
            }
        }
        return best
    }

    private fun OrtSession.Result.tensor(name: String) = get(name).orElseThrow() as OnnxTensor

    private fun checkActive(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException()
    }

    /** Implements the pinned tokenizer's whitespace, metaspace and unigram rules. */
    private class Tokenizer(file: File) {
        private data class Piece(val id: Int, val score: Double)

        private val model = JSONObject(file.readText()).getJSONObject("model")
        private val vocabulary = model.getJSONArray("vocab")
        private val names = List(vocabulary.length()) { vocabulary.getJSONArray(it).getString(0) }
        private val tokens = names.withIndex().associate { (id, name) ->
            name to Piece(id, vocabulary.getJSONArray(id).getDouble(1))
        }
        private val unknown = model.getInt("unk_id")
        private val unknownScore = tokens.values.minOf { it.score } - 10.0
        private val longest = names.maxOf { it.length }
        private val words = Regex("[\\p{javaWhitespace}\\p{Z}\\u0085]+")

        fun encode(text: String): LongArray {
            val output = ArrayList<Long>()
            for (word in text.split(words)) {
                if (word.isEmpty()) continue
                val pieces = pieces("▁$word")
                require(output.size + pieces.size < MAX_TOKENS) {
                    "OPUS-MT принимает до 512 токенов. Разбейте текст на части."
                }
                pieces.forEach { output.add(it.toLong()) }
            }
            output.add(EOS.toLong())
            return output.toLongArray()
        }

        private fun pieces(word: String): List<Int> {
            val total = word.length
            val score = DoubleArray(total + 1) { Double.NEGATIVE_INFINITY }
            val previous = IntArray(total + 1)
            val ids = IntArray(total + 1)
            score[0] = 0.0
            var start = 0
            while (start < total) {
                val single = start + Character.charCount(word.codePointAt(start))
                var end = single
                var hasSingle = false
                while (end <= total && end - start <= longest) {
                    val piece = tokens[word.substring(start, end)]
                    if (piece != null) {
                        if (end == single) hasSingle = true
                        val sum = score[start] + piece.score
                        if (sum > score[end]) {
                            score[end] = sum
                            previous[end] = start
                            ids[end] = piece.id
                        }
                    }
                    if (end == total) break
                    end += Character.charCount(word.codePointAt(end))
                }
                if (!hasSingle && score[start] + unknownScore > score[single]) {
                    score[single] = score[start] + unknownScore
                    previous[single] = start
                    ids[single] = unknown
                }
                start = single
            }
            val result = ArrayList<Int>()
            var end = total
            while (end > 0) {
                val id = ids[end]
                if (id != unknown || result.lastOrNull() != unknown) result.add(id)
                end = previous[end]
            }
            return result.asReversed()
        }

        fun decode(ids: List<Int>): String = buildString {
            ids.forEach { id -> if (id != EOS && id != START && id != unknown) append(names[id]) }
        }.replace('▁', ' ').trim()
            .replace(Regex(" ([.?!,])"), "$1")
    }
}
