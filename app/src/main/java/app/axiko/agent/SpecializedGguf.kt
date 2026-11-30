package app.axiko.agent

import net.ladenthin.llama.LlamaModel
import net.ladenthin.llama.parameters.InferenceParameters
import net.ladenthin.llama.parameters.ModelParameters
import net.ladenthin.llama.value.StopReason
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Text translation with the catalog's CPU llama.cpp models. Only one owns its model memory at a time. */
internal object SpecializedGguf {
    private val inference = ReentrantLock()
    private val languageTag = Regex("[a-zA-Z]{2,3}(?:[-_][a-zA-Z0-9]{2,8})*")

    private data class Prompt(val text: String, val endOfTurn: String, val contextSize: Int, val outputLimit: Int)

    fun translate(id: String, dir: File, args: JSONObject, cancelled: () -> Boolean): JSONObject {
        val prompt = preparePrompt(id, args)
        val modelFile = dir.listFiles { file -> file.isFile && file.extension.equals("gguf", ignoreCase = true) }
            ?.singleOrNull()
            ?: throw LlmError("Install the model's GGUF file in Settings → Models first.")
        while (!inference.tryLock(200, TimeUnit.MILLISECONDS)) checkActive(cancelled)
        try {
            checkActive(cancelled)
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val settings = ModelParameters()
                .setModel(modelFile.absolutePath)
                .setCtxSize(prompt.contextSize)
                .setParallel(1)
                .setGpuLayers(0)
                .setThreads(threads)
                .setThreadsBatch(threads)
                .setBatchSize(256)
                .setUbatchSize(128)
                .disableContextShift()
            LlamaModel(settings) { !cancelled() && !Thread.currentThread().isInterrupted }.use { model ->
                checkActive(cancelled)
                val inputTokens = model.encode(prompt.text).size
                val available = prompt.contextSize - inputTokens - 16
                if (available < 64) throw LlmError("Split the source text and context into smaller translation requests.")
                val request = InferenceParameters(prompt.text)
                    .withNPredict(minOf(prompt.outputLimit, available))
                    .withTemperature(0f)
                    .withStopStrings(prompt.endOfTurn)
                val translation = buildString {
                    model.generate(request).use { stream ->
                        for (output in stream) {
                            checkActive(cancelled)
                            append(output.text)
                            if (output.stopReason == StopReason.MAX_TOKENS) {
                                throw LlmError("The translation exceeded the output limit. Split the source text and retry.")
                            }
                        }
                    }
                }.trim()
                checkActive(cancelled)
                if (translation.isBlank()) throw LlmError("The model returned an empty translation.")
                return JSONObject().put("text", translation)
            }
        } catch (error: LinkageError) {
            throw LlmError("The GGUF runtime could not start on this Android build.")
        } catch (error: Exception) {
            checkActive(cancelled)
            throw error
        } finally {
            inference.unlock()
        }
    }

    private fun checkActive(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("Translation cancelled.")
    }

    private fun preparePrompt(id: String, args: JSONObject): Prompt {
        val text = args.optString("text").trim()
        if (text.isEmpty()) throw LlmError("Enter text to translate.")
        val from = language(args.optString("from"))
        val to = language(args.optString("to"))
        val context = args.optString("context").trim()
        val style = args.optString("style").trim()
        val glossaryJson = args.optJSONObject("glossary")
        val glossary = glossaryJson?.keys()?.asSequence()?.mapNotNull { source ->
            val target = glossaryJson.optString(source).trim()
            if (source.isBlank() || target.isBlank()) null else source.trim() to target
        }?.toList().orEmpty()
        val target = to.getDisplayLanguage(Locale.ENGLISH)

        // Match the single-turn templates embedded in the pinned GGUF files. llama.cpp supplies BOS where needed.
        return when (id) {
            "index-translate-2b" -> {
                val constraints = buildList {
                    add("[Hard Constraint] Preserve markup, code and variable placeholders.")
                    if (glossary.isNotEmpty()) add("[Hard Constraint] Terminology mapping: " +
                        glossary.joinToString(", ") { (source, replacement) -> "$source -> $replacement" })
                    if (context.isNotEmpty()) add("[Note] Use this context only as background: $context")
                    if (style.isNotEmpty()) add("[Note] Use this style: $style")
                }.mapIndexed { index, item -> "${index + 1}. $item" }.joinToString("\n")
                val instruction = "Translate the following text into $target and follow the constraints.\n\n" +
                    "[Source]\n$text\n\n[Constraints]\n$constraints\n\nOutput only the translation."
                Prompt("<|im_start|>user\n$instruction<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n",
                    "<|im_end|>", 4096, 2048)
            }
            "hy-mt2-1.8b", "hy-mt3-1.8b" -> {
                val instruction = buildString {
                    if (context.isNotEmpty()) append("[Background Information]\n$context\n\n")
                    if (glossary.isNotEmpty()) {
                        appendLine("Reference the following translations:")
                        glossary.forEach { (source, replacement) -> appendLine("$source translates to $replacement") }
                        appendLine()
                    }
                    appendLine("Translate the following text into $target and output only the translation.")
                    appendLine("Preserve markup, code and variable placeholders.")
                    if (style.isNotEmpty()) appendLine("The translation style must conform to [$style].")
                    append("[Source Text]\n$text")
                }
                Prompt("<｜hy_User｜>$instruction<｜hy_Assistant｜>", "<｜hy_place▁holder▁no▁2｜>", 4096, 2048)
            }
            "translategemma-4b" -> {
                if (context.isNotEmpty() || glossary.isNotEmpty() || style.isNotEmpty()) {
                    throw LlmError("TranslateGemma accepts source text and language codes. Select Index-Translate or Hy-MT for a glossary, background or style.")
                }
                val source = from.getDisplayLanguage(Locale.ENGLISH)
                val instruction = "You are a professional $source (${from.toLanguageTag()}) to " +
                    "$target (${to.toLanguageTag()}) translator. Translate accurately and preserve the meaning and tone.\n" +
                    "Produce only the $target translation. Please translate the following $source text into $target:\n\n\n$text"
                Prompt("<start_of_turn>user\n$instruction<end_of_turn>\n<start_of_turn>model\n", "<end_of_turn>", 2048, 1024)
            }
            else -> throw LlmError("This model does not have a local GGUF translation profile.")
        }
    }

    private fun language(code: String): Locale {
        if (!languageTag.matches(code)) throw LlmError("Use a language code such as ru or en for source and target.")
        return Locale.forLanguageTag(code.replace('_', '-'))
    }
}
