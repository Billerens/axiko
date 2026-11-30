package app.axiko.agent

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.sqrt

/** The catalog pins the ONNX exports and their matching tokenizers as one model pack. */
internal object SpecializedEmbedding {
    private const val DIMENSIONS = 384
    private const val MAX_BATCH = 32

    private data class Recipe(
        val maxTokens: Int,
        val firstTokenOnly: Boolean = false,
        val queryPrefix: String = "",
        val documentPrefix: String = "",
    )

    private val recipes = mapOf(
        "paraphrase-multilingual-minilm" to Recipe(128),
        "multilingual-e5-small" to Recipe(512, queryPrefix = "query: ", documentPrefix = "passage: "),
        "bge-small-en-v1.5" to Recipe(512, firstTokenOnly = true,
            queryPrefix = "Represent this sentence for searching relevant passages: "),
    )

    fun embed(id: String, directory: File, args: JSONObject, cancelled: () -> Boolean): JSONObject {
        val recipe = recipes.getValue(id)
        val texts = if (args.has("texts")) args.getJSONArray("texts") else JSONArray().put(args.getString("text"))
        require(texts.length() in 1..MAX_BATCH) { "Укажите от 1 до $MAX_BATCH фрагментов текста." }
        val prefix = when (args.optString("purpose", "document")) {
            "query" -> recipe.queryPrefix
            "document" -> recipe.documentPrefix
            else -> throw IllegalArgumentException("Выберите query или document.")
        }
        checkActive(cancelled)
        val tokenizer = Tokenizer(JSONObject(File(directory, "tokenizer.json").readText()))
        val env = OrtEnvironment.getEnvironment()
        val vectors = JSONArray()
        val truncated = JSONArray()
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            options.setInterOpNumThreads(1)
            env.createSession(File(directory, "model_quantized.onnx").path, options).use { session ->
                for (i in 0 until texts.length()) {
                    checkActive(cancelled)
                    val text = texts.getString(i)
                    require(text.isNotBlank() && text.length <= 24_000) { "Укажите до 24000 символов в каждом фрагменте." }
                    val encoded = tokenizer.encode(prefix + text, recipe.maxTokens)
                    vectors.put(vector(env, session, encoded.ids, recipe.firstTokenOnly))
                    truncated.put(encoded.truncated)
                }
            }
        }
        checkActive(cancelled)
        return JSONObject().put("vectors", vectors).put("dimensions", DIMENSIONS)
            .put("model", id).put("truncated", truncated)
    }

    private fun vector(env: OrtEnvironment, session: OrtSession, ids: LongArray, firstOnly: Boolean): JSONArray {
        OnnxTensor.createTensor(env, arrayOf(ids)).use { idsTensor ->
            OnnxTensor.createTensor(env, arrayOf(LongArray(ids.size) { 1 })).use { mask ->
                val inputs = linkedMapOf("input_ids" to idsTensor, "attention_mask" to mask)
                val segments = if ("token_type_ids" in session.inputNames)
                    OnnxTensor.createTensor(env, arrayOf(LongArray(ids.size))) else null
                segments.use {
                    if (segments != null) inputs["token_type_ids"] = segments
                    session.run(inputs).use { result ->
                        val output = result.get("last_hidden_state").orElseThrow() as OnnxTensor
                        require(output.info.shape.contentEquals(longArrayOf(1, ids.size.toLong(), DIMENSIONS.toLong()))) {
                            "Неожиданная форма результата модели."
                        }
                        val hidden = output.floatBuffer
                        val pooled = DoubleArray(DIMENSIONS)
                        // Each input is encoded on its own and has no padding. The mean covers every token.
                        repeat(if (firstOnly) 1 else ids.size) {
                            for (axis in pooled.indices) pooled[axis] += hidden.get().toDouble()
                        }
                        val norm = sqrt(pooled.sumOf { it * it })
                        require(norm > 0.0 && norm.isFinite()) { "Модель вернула некорректный вектор." }
                        return JSONArray(pooled.map { it / norm })
                    }
                }
            }
        }
    }

    private fun checkActive(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException()
    }

    private data class Encoded(val ids: LongArray, val truncated: Boolean)

    private class Tokenizer(settings: JSONObject) {
        private data class SpecialToken(val id: Int, val trimLeft: Boolean, val trimRight: Boolean)

        private val pieces: PieceModel
        private val start: Int
        private val end: Int
        private val specialTokens: Map<String, SpecialToken>
        private val specialPattern: Regex

        init {
            val model = settings.getJSONObject("model")
            val normalizer = settings.getJSONObject("normalizer")
            val template = settings.getJSONObject("post_processor")
            val special = template.getJSONObject("special_tokens")
            val sequence = template.getJSONArray("single")
            fun specialId(index: Int): Int {
                val name = sequence.getJSONObject(index).getJSONObject("SpecialToken").getString("id")
                return special.getJSONObject(name).getJSONArray("ids").getInt(0)
            }
            start = specialId(0)
            end = specialId(sequence.length() - 1)
            val addedTokens = settings.getJSONArray("added_tokens")
            specialTokens = (0 until addedTokens.length()).associate { index ->
                val token = addedTokens.getJSONObject(index)
                token.getString("content") to SpecialToken(token.getInt("id"),
                    token.getBoolean("lstrip"), token.getBoolean("rstrip"))
            }
            specialPattern = Regex(specialTokens.keys.joinToString("|", transform = Regex::escape))
            pieces = when (model.getString("type")) {
                "WordPiece" -> WordPieces(model, normalizer)
                "Unigram" -> UnigramPieces(model, normalizer, settings.getJSONObject("pre_tokenizer"))
                else -> throw IllegalArgumentException("Неизвестный формат токенизатора.")
            }
        }

        fun encode(text: String, limit: Int): Encoded {
            val tokens = contentTokens(text, limit - 1)
            val truncated = tokens.size > limit - 2
            val selected = tokens.take(limit - 2)
            val ids = LongArray(selected.size + 2)
            ids[0] = start.toLong()
            selected.forEachIndexed { i, value -> ids[i + 1] = value.toLong() }
            ids[ids.lastIndex] = end.toLong()
            return Encoded(ids, truncated)
        }

        private fun contentTokens(text: String, limit: Int): List<Int> {
            val tokens = ArrayList<Int>()
            var offset = 0
            for (match in specialPattern.findAll(text)) {
                val token = specialTokens.getValue(match.value)
                if (match.range.first < offset) continue
                val earlier = text.substring(offset, match.range.first)
                val content = if (token.trimLeft) earlier.trimEnd() else earlier
                tokens.addAll(pieces.encode(content, limit - tokens.size))
                if (tokens.size >= limit) return tokens
                tokens.add(token.id)
                if (tokens.size >= limit) return tokens
                offset = match.range.last + 1
                if (token.trimRight) while (offset < text.length && text[offset].isWhitespace()) offset++
            }
            tokens.addAll(pieces.encode(text.substring(offset), limit - tokens.size))
            return tokens
        }
    }

    private interface PieceModel {
        fun encode(text: String, limit: Int): List<Int>
    }

    private class WordPieces(model: JSONObject, settings: JSONObject) : PieceModel {
        private val tokens = model.getJSONObject("vocab")
        private val unknown = tokens.getInt(model.getString("unk_token"))
        private val continuation = model.getString("continuing_subword_prefix")
        private val maxWord = model.getInt("max_input_chars_per_word")
        private val lowercase = settings.optBoolean("lowercase")
        private val stripAccents = settings.optBoolean("strip_accents", lowercase)
        private val split = Regex("[\\p{javaWhitespace}\\p{Z}]+")

        override fun encode(text: String, limit: Int): List<Int> {
            val separated = buildString {
                text.codePoints().forEach { code ->
                    when {
                        Character.isWhitespace(code) || Character.isSpaceChar(code) -> append(' ')
                        code == 0xfffd || Character.getType(code) in controls -> Unit
                        punctuation(code) || chinese(code) -> append(' ').appendCodePoint(code).append(' ')
                        else -> appendCodePoint(code)
                    }
                }
            }
            val surface = if (lowercase) separated.lowercase(Locale.ROOT) else separated
            val normalized = if (stripAccents) {
                buildString {
                    Normalizer.normalize(surface, Normalizer.Form.NFD).codePoints()
                        .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
                        .forEach { appendCodePoint(it) }
                }
            } else surface
            val output = ArrayList<Int>()
            for (word in split.splitToSequence(normalized).filter(String::isNotEmpty)) {
                output.addAll(segment(word))
                if (output.size >= limit) break
            }
            return output.take(limit)
        }

        private fun segment(word: String): List<Int> {
            val points = word.codePoints().toArray()
            if (points.size > maxWord) return listOf(unknown)
            val ids = ArrayList<Int>()
            var start = 0
            while (start < points.size) {
                var end = points.size
                var id = -1
                while (end > start) {
                    val token = String(points, start, end - start)
                    id = tokens.optInt(if (start == 0) token else continuation + token, -1)
                    if (id >= 0) break
                    end--
                }
                if (id < 0) return listOf(unknown)
                ids.add(id)
                start = end
            }
            return ids
        }

        private fun punctuation(code: Int): Boolean =
            code in 33..47 || code in 58..64 || code in 91..96 || code in 123..126 ||
                Character.getType(code) in punctuationTypes

        private fun chinese(code: Int): Boolean =
            code in 0x4e00..0x9fff || code in 0x3400..0x4dbf || code in 0x20000..0x2a6df ||
                code in 0x2a700..0x2b73f || code in 0x2b740..0x2b81f || code in 0x2b820..0x2ceaf ||
                code in 0xf900..0xfaff || code in 0x2f800..0x2fa1f

        private companion object {
            val controls = setOf(Character.CONTROL.toInt(), Character.FORMAT.toInt())
            val punctuationTypes = setOf(
                Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt(),
            )
        }
    }

    private class UnigramPieces(model: JSONObject, settings: JSONObject, preTokenizer: JSONObject) : PieceModel {
        private data class Piece(val id: Int, val score: Double)

        private val vocabulary = model.getJSONArray("vocab")
        private val tokens = (0 until vocabulary.length()).associate { id ->
            val info = vocabulary.getJSONArray(id)
            info.getString(0) to Piece(id, info.getDouble(1))
        }
        private val unrecognized = Piece(model.getInt("unk_id"), tokens.values.minOf { it.score } - 10.0)
        private val maxPiece = tokens.keys.maxOf { it.length }
        private val normalizationSteps = settings.optJSONArray("normalizers")
        private val normalize = SentencePieceMap((normalizationSteps?.getJSONObject(0) ?: settings)
            .getString("precompiled_charsmap"))
        private val repeatedSpaces = normalizationSteps?.let { Regex(" {2,}") }
        private val whitespaceSplit = if (preTokenizer.getString("type") == "Sequence")
            Regex("[\\p{Z}\\u0009-\\u000d\\u0085]+") else null

        override fun encode(text: String, limit: Int): List<Int> {
            val normalized = normalize.apply(text)
            val surface = repeatedSpaces?.replace(normalized, " ") ?: normalized
            val chunks = whitespaceSplit?.splitToSequence(surface) ?: sequenceOf(surface)
            val output = ArrayList<Int>()
            for (chunk in chunks) {
                if (chunk.isEmpty()) continue
                val spaced = chunk.replace(' ', '▁')
                val main = if (spaced.startsWith('▁')) spaced else "▁" + spaced
                var start = 0
                while (start < main.length) {
                    val end = main.indexOf('▁', start + 1).takeIf { it >= 0 } ?: main.length
                    output.addAll(segment(main.substring(start, end)))
                    if (output.size >= limit) return output.take(limit)
                    start = end
                }
            }
            return output
        }

        private fun segment(word: String): List<Int> {
            val score = DoubleArray(word.length + 1) { Double.NEGATIVE_INFINITY }
            val previous = IntArray(word.length + 1)
            val ids = IntArray(word.length + 1)
            score[0] = 0.0
            fun advance(start: Int, end: Int, piece: Piece) {
                val value = score[start] + piece.score
                if (value > score[end]) {
                    score[end] = value
                    previous[end] = start
                    ids[end] = piece.id
                }
            }
            var start = 0
            while (start < word.length) {
                val next = start + Character.charCount(word.codePointAt(start))
                var end = next
                var hasSingle = false
                while (end <= word.length && end - start <= maxPiece) {
                    tokens[word.substring(start, end)]?.let {
                        if (end == next) hasSingle = true
                        advance(start, end, it)
                    }
                    if (end == word.length) break
                    end += Character.charCount(word.codePointAt(end))
                }
                if (!hasSingle) advance(start, next, unrecognized)
                start = next
            }
            val reversed = ArrayList<Int>()
            var end = word.length
            while (end > 0) {
                val id = ids[end]
                if (id != unrecognized.id || reversed.lastOrNull() != id) reversed.add(id)
                end = previous[end]
            }
            return reversed.asReversed()
        }
    }

    /** The two multilingual exports carry a SentencePiece normalization trie with UTF-8 replacements. */
    private class SentencePieceMap(charsmap: String) {
        private val bytes = Base64.getDecoder().decode(charsmap)
        private val binary = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private val trieSize = binary.getInt(0)
        private val replacements = trieSize + 4

        fun apply(text: String): String = buildString {
            val graphemes = BreakIterator.getCharacterInstance(Locale.ROOT)
            graphemes.setText(text)
            var start = graphemes.first()
            var end = graphemes.next()
            while (end != BreakIterator.DONE) {
                val group = text.substring(start, end)
                val data = group.toByteArray()
                val whole = if (data.size < 6) transform(data) else null
                if (whole != null) {
                    append(whole)
                } else {
                    group.codePoints().forEach { code ->
                        val character = String(Character.toChars(code))
                        append(transform(character.toByteArray()) ?: character)
                    }
                }
                start = end
                end = graphemes.next()
            }
        }

        private fun transform(key: ByteArray): String? {
            var node = offset(unit(0))
            for (source in key) {
                val label = source.toInt() and 0xff
                if (label == 0) return null
                node = node xor label
                if (node !in 0 until trieSize / 4) return null
                val entry = unit(node)
                if (entry and 0x800000ff.toInt() != label) return null
                node = node xor offset(entry)
                if (entry and 0x100 != 0) {
                    val start = replacements + (unit(node) and Int.MAX_VALUE)
                    var end = start
                    while (end < bytes.size && bytes[end] != 0.toByte()) end++
                    return String(bytes, start, end - start, Charsets.UTF_8)
                }
            }
            return null
        }

        private fun unit(node: Int): Int = binary.getInt(4 + 4 * node)
        private fun offset(entry: Int): Int = (entry ushr 10) shl ((entry and 0x200) ushr 6)
    }
}
