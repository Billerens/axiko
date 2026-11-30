package app.axiko.agent

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import app.axiko.voice.Tts
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.Normalizer
import java.util.Random
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/** The fixed-length TinyAudio-MF ONNX pipeline. Only one graph is loaded at a time. */
internal object SpecializedTinyAudio {
    fun generate(directory: File, args: JSONObject, cancelled: () -> Boolean): ByteArray {
        val prompt = args.optString("prompt").trim()
        val style = args.optString("style").trim()
        require(prompt.isNotEmpty()) { "A sound description is required." }
        val model = JSONObject(File(directory, "pipeline.json").readText())
        check(model.getString("model") == "tinyaudio_mf" && model.getInt("format_version") == 2)
        val duration = model.getDouble("duration")
        val seconds = args.optDouble("seconds", duration)
        require(seconds in 0.25..duration) { "TinyAudio supports durations from 0.25 to 10 seconds." }
        val text = if (style.isBlank()) prompt else "$prompt. $style"
        val tokens = Tokenizer(File(directory, "tokenizer.json")).encode(text, model.getInt("prompt_max_length"))
        val rate = model.getInt("audio_sample_rate")
        val shape = longArrayOf(1, model.getLong("latent_seq_len"), model.getLong("latent_dim"))
        val seed = args.optLong("seed", Random().nextLong())
        val random = Random(seed)
        val noise = FloatArray((shape[1] * shape[2]).toInt()) { random.nextGaussian().toFloat() }

        val environment = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { sessionOptions ->
            sessionOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            sessionOptions.setIntraOpNumThreads(minOf(4, Runtime.getRuntime().availableProcessors()))
            sessionOptions.setInterOpNumThreads(1)
            return withCancellation(cancelled) { runOptions ->
                val artifacts = model.getJSONObject("artifacts")
                fun <T> stage(
                    stageName: String,
                    outputs: Set<String>,
                    input: Inputs.() -> Unit,
                    output: (OrtSession.Result) -> T,
                ): T {
                    if (cancelled()) throw CancellationException()
                    val file = File(directory, artifacts.getString(stageName))
                    return environment.createSession(file.absolutePath, sessionOptions).use { session ->
                        Inputs(environment).use { tensors ->
                            tensors.input()
                            session.run(tensors.values, outputs, runOptions).use(output)
                        }
                    }
                }

                val conditioning = stage("text_encoder", setOf("text_hidden", "text_padding_mask"), {
                    array("input_ids", arrayOf(tokens.ids))
                    array("attention_mask", arrayOf(tokens.attention))
                }) { result ->
                    val hidden = result.tensor("text_hidden")
                    val padding = result.tensor("text_padding_mask")
                    Conditioning(hidden.floatBuffer, hidden.info.shape, padding.byteBuffer, padding.info.shape)
                }
                val latent = stage("meanflow_step", setOf("x_next"), {
                    floats("text_hidden", conditioning.hidden, conditioning.hiddenShape)
                    booleanMask("text_padding_mask", conditioning.padding, conditioning.paddingShape)
                    floats("x", FloatBuffer.wrap(noise), shape)
                    array("t", floatArrayOf(1f))
                    array("r", floatArrayOf(0f))
                    array("cfg_strength", floatArrayOf(7f))
                    array("cfg_interval_min", floatArrayOf(0f))
                    array("cfg_interval_max", floatArrayOf(1f))
                }) { result -> result.tensor("x_next").floatBuffer }
                stage("vae_decode", setOf("audio"), {
                    floats("x", latent, shape)
                }) { result ->
                    val audio = result.tensor("audio").floatBuffer
                    val frames = minOf(audio.remaining(), (seconds * rate).roundToInt())
                    val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(frames) { pcm.putShort((audio.get().coerceIn(-1f, 1f) * 32767).toInt().toShort()) }
                    Tts.wav(pcm.array(), rate)
                }
            }
        }
    }

    private fun OrtSession.Result.tensor(name: String): OnnxTensor = get(name).get() as OnnxTensor

    private data class Conditioning(
        val hidden: FloatBuffer,
        val hiddenShape: LongArray,
        val padding: ByteBuffer,
        val paddingShape: LongArray,
    )

    private class Inputs(private val environment: OrtEnvironment) : AutoCloseable {
        val values = linkedMapOf<String, OnnxTensor>()

        fun array(name: String, value: Any) {
            values[name] = OnnxTensor.createTensor(environment, value)
        }

        fun floats(name: String, value: FloatBuffer, shape: LongArray) {
            values[name] = OnnxTensor.createTensor(environment, value, shape)
        }

        fun booleanMask(name: String, value: ByteBuffer, shape: LongArray) {
            values[name] = OnnxTensor.createTensor(environment, value, shape, OnnxJavaType.BOOL)
        }

        override fun close() {
            values.values.forEach(OnnxTensor::close)
        }
    }

    private fun <T> withCancellation(cancelled: () -> Boolean, run: (OrtSession.RunOptions) -> T): T {
        if (cancelled()) throw CancellationException()
        return OrtSession.RunOptions().use { options ->
            val watcher = Thread({
                try {
                    while (!cancelled()) Thread.sleep(100)
                    options.setTerminate(true)
                } catch (_: InterruptedException) {
                    // Inference completed before cancellation.
                }
            }, "axiko-tinyaudio-cancel").apply {
                isDaemon = true
                start()
            }
            try {
                val result = run(options)
                if (cancelled()) throw CancellationException()
                result
            } finally {
                watcher.interrupt()
                watcher.join()
            }
        }
    }

    private data class Tokens(val ids: LongArray, val attention: LongArray)

    /** The published Ettin tokenizer uses NFC and GPT-2 byte-level BPE. */
    private class Tokenizer(file: File) {
        private val spec = JSONObject(file.readText())
        private val model = spec.getJSONObject("model")
        private val vocab = model.getJSONObject("vocab")
        private val specials = spec.getJSONObject("post_processor").getJSONObject("special_tokens")
        private val merges = model.getJSONArray("merges").let { entries ->
            (0 until entries.length()).associateBy(entries::getString)
        }
        private val added = spec.getJSONArray("added_tokens").let { tokens ->
            (0 until tokens.length()).map(tokens::getJSONObject).associateBy { it.getString("content") }
        }
        private val addedPattern = Regex(added.keys.sortedByDescending(String::length).joinToString("|") { Regex.escape(it) })

        fun encode(text: String, capacity: Int): Tokens {
            val normalized = Normalizer.normalize(text.take(8192), Normalizer.Form.NFC)
            val pad = special("[PAD]")
            val unknown = special("[UNK]")
            val ids = LongArray(capacity) { pad }
            var next = 0
            ids[next++] = special("[CLS]")
            fun writePlain(chunk: String) {
                for (piece in pieces.findAll(chunk)) {
                    if (next >= capacity - 1) break
                    for (token in bpe(piece.value)) {
                        if (next >= capacity - 1) break
                        ids[next++] = vocab.optLong(token, unknown)
                    }
                }
            }
            var offset = 0
            for (match in addedPattern.findAll(normalized)) {
                if (next >= capacity - 1) break
                val entry = added.getValue(match.value)
                val prefix = normalized.substring(offset, match.range.first)
                writePlain(if (entry.optBoolean("lstrip")) prefix.trimEnd() else prefix)
                if (next < capacity - 1) ids[next++] = entry.getLong("id")
                offset = match.range.last + 1
            }
            writePlain(normalized.substring(offset))
            ids[next++] = special("[SEP]")
            return Tokens(ids, LongArray(capacity) { if (it < next) 1 else 0 })
        }

        private fun special(token: String): Long = specials.getJSONObject(token).getJSONArray("ids").getLong(0)

        private fun bpe(text: String): List<String> {
            var tokens = text.toByteArray(Charsets.UTF_8).map { byteAlphabet[it.toInt() and 255].toString() }
            while (tokens.size > 1) {
                var best = -1
                var rank = Int.MAX_VALUE
                for (index in 0 until tokens.lastIndex) {
                    val candidate = merges["${tokens[index]} ${tokens[index + 1]}"] ?: continue
                    if (candidate < rank) {
                        rank = candidate
                        best = index
                    }
                }
                if (best < 0) break
                val left = tokens[best]
                val right = tokens[best + 1]
                val merged = ArrayList<String>(tokens.size)
                var index = 0
                while (index < tokens.size) {
                    if (tokens[index] == left && tokens.getOrNull(index + 1) == right) {
                        merged.add(left + right)
                        index += 2
                    } else {
                        merged.add(tokens[index++])
                    }
                }
                tokens = merged
            }
            return tokens
        }

        companion object {
            private val pieces = Regex("""'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+""")

            private val byteAlphabet = CharArray(256).apply {
                var extra = 256
                for (code in indices) {
                    this[code] = if (code in 33..126 || code in 161..172 || code in 174..255) {
                        code.toChar()
                    } else {
                        (extra++).toChar()
                    }
                }
            }
        }
    }
}
