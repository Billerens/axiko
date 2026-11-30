package app.axiko.agent

import app.axiko.App
import com.duckduckgo.translatekit.ModelSpec
import com.duckduckgo.translatekit.TranslateKit
import org.json.JSONObject
import java.io.File

/** The two Russian/English directions ship as separately verified downloads in one local pack. */
internal object SpecializedBergamot {
    fun supports(from: String, to: String): Boolean =
        from == "ru" && to == "en" || from == "en" && to == "ru"

    fun translate(directory: File, args: JSONObject): JSONObject {
        val from = args.getString("from")
        val to = args.getString("to")
        require(supports(from, to)) { "Локальный Bergamot поддерживает русский ↔ английский." }
        val pair = from + to
        TranslateKit.init(App.instance)
        val model = TranslateKit.loadModel(ModelSpec(
            sourceLang = from,
            targetLang = to,
            modelPath = File(directory, "model.$pair.intgemm.alphas.bin").path,
            vocabPaths = listOf(File(directory, "vocab.$pair.spm").path),
            shortlistPath = File(directory, "lex.50.50.$pair.s2t.bin").path,
        ))
        try {
            val text = model.translate(args.getString("text"), isHtml = false).text
            return JSONObject().put("text", text)
        } finally {
            model.close()
        }
    }
}
