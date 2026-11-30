package app.axiko.agent

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Soundbox and Mirli expose a synchronous renderer that returns one WAV per request. */
internal object SpecializedSoundbox {
    fun request(target: Models.Target, args: JSONObject): Request {
        val prompt = args.optString("prompt").trim()
        require(prompt.isNotEmpty()) { "A sound description is required." }
        val style = args.optString("style").trim()
        val body = JSONObject()
            .put("model", target.model)
            .put("task", "generate")
            .put("prompt", if (style.isBlank()) prompt else "$prompt\nStyle: $style")
            .put("keep", false)
        (args.opt("seconds") as? Number)?.let { body.put("duration_s", it) }
        (args.opt("seed") as? Number)?.let { body.put("seed", it) }
        args.optString("lyrics").takeIf { it.isNotBlank() }?.let { body.put("lyrics", it) }

        return Request.Builder()
            .url(target.baseUrl.trimEnd('/') + "/api/render")
            .header("Accept", "audio/wav")
            .apply {
                if (target.key.isNotEmpty()) header("Authorization", "Bearer ${target.key}")
            }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
    }
}
