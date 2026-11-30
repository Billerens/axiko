package app.axiko.agent

import android.graphics.Bitmap
import android.util.Base64
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Uses the Android Local Dream app's documented, on-device HTTP API. */
internal object SpecializedLocalDream {
    private const val BASE_URL = "http://127.0.0.1:8081"
    private const val MAX_IMAGE_SIZE = 1024
    private const val MAX_EVENT_BYTES = MAX_IMAGE_SIZE * MAX_IMAGE_SIZE * 4 + 16 * 1024L
    private const val MAX_STATUS_BYTES = 2048L
    private val jsonMediaType = "application/json".toMediaType()
    private val schedulers = setOf("dpm", "dpm_karras", "dpm_sde", "dpm_sde_karras", "euler_a", "euler_a_karras", "euler", "euler_karras", "lcm")
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()
    private val probeClient = client.newBuilder().callTimeout(1500, TimeUnit.MILLISECONDS).build()

    fun probe(): Boolean = runCatching {
        val payload = JSONObject().put("prompt", "cat")
        probeClient.newCall(post("tokenize", payload, "application/json")).execute().use { response ->
            val body = response.body ?: return@use false
            if (!response.isSuccessful || body.contentType()?.subtype != "json") return@use false
            val source = body.source()
            if (source.request(MAX_STATUS_BYTES + 1)) return@use false
            val result = JSONObject(source.readUtf8())
            result.optInt("max_length") == 77 && result.optInt("count") in 1..77
        }
    }.getOrDefault(false)

    fun generate(args: JSONObject, attach: (Call) -> Unit, cancelled: () -> Boolean): ByteArray {
        val prompt = args.optString("prompt").trim()
        val negative = args.optString("negativePrompt").trim()
        require(prompt.length in 1..5000) { "Enter an image prompt of up to 5000 characters." }
        require(negative.length <= 5000) { "The negative prompt must be at most 5000 characters." }
        val width = args.optInt("width", 512)
        val height = args.optInt("height", 512)
        require(validSide(width) && validSide(height)) { "Image dimensions must be 256–1024 pixels, in multiples of 8." }
        val steps = args.optInt("steps", 20)
        require(steps in 1..50) { "Local Dream supports 1–50 steps in Axiko." }
        val cfg = args.optDouble("cfg", 7.5)
        require(cfg in 1.0..20.0) { "Guidance must be between 1 and 20." }
        val scheduler = args.optString("scheduler", "dpm")
        require(scheduler in schedulers) { "Unknown Local Dream sampler." }
        val payload = JSONObject()
            .put("prompt", prompt)
            .put("negative_prompt", negative)
            .put("width", width)
            .put("height", height)
            .put("steps", steps)
            .put("cfg", cfg)
            .put("scheduler", scheduler)
            .put("show_diffusion_process", false)
        if (args.has("seed") && !args.isNull("seed")) {
            val seed = args.getLong("seed")
            require(seed in 0..0xffff_ffffL) { "Local Dream's seed must be 0–4294967295." }
            payload.put("seed", seed)
        }

        check(!cancelled()) { "Image generation cancelled." }
        check(probe()) { "Open Local Dream and load a model on this device before generating an image." }
        check(!cancelled()) { "Image generation cancelled." }
        val call = client.newCall(post("generate", payload, "text/event-stream"))
        attach(call)
        call.execute().use { response ->
            val body = response.body ?: error("Local Dream returned an empty response.")
            check(response.isSuccessful) { "Local Dream rejected the request (HTTP ${response.code})." }
            check(body.contentType()?.subtype == "event-stream") { "Local Dream returned an unexpected response." }
            val stream = body.source()
            while (!stream.exhausted()) {
                check(!cancelled()) { "Image generation cancelled." }
                val line = stream.readUtf8LineStrict(MAX_EVENT_BYTES)
                if (!line.startsWith("data:")) continue
                val event = JSONObject(line.substring(5).trimStart())
                when (event.optString("type")) {
                    "error" -> error(event.optString("message", "Local Dream generation failed.").take(500))
                    "complete" -> return encodeImage(event)
                }
            }
        }
        throw IOException("Local Dream ended the stream without an image.")
    }

    private fun post(path: String, payload: JSONObject, accept: String) = Request.Builder()
        .url("$BASE_URL/$path")
        .header("Accept", accept)
        .post(payload.toString().toRequestBody(jsonMediaType))
        .build()

    private fun validSide(size: Int) = size in 256..MAX_IMAGE_SIZE && size % 8 == 0

    private fun encodeImage(event: JSONObject): ByteArray {
        val width = event.getInt("width")
        val height = event.getInt("height")
        require(width in 1..MAX_IMAGE_SIZE && height in 1..MAX_IMAGE_SIZE && event.getInt("channels") == 3) {
            "Local Dream returned an unsupported image format."
        }
        val rgb = Base64.decode(event.getString("image"), Base64.DEFAULT)
        require(rgb.size == width * height * 3) { "Local Dream returned an incomplete image." }
        val pixels = IntArray(width * height) { index ->
            val offset = index * 3
            val red = rgb[offset].toInt() and 0xff
            val green = rgb[offset + 1].toInt() and 0xff
            val blue = rgb[offset + 2].toInt() and 0xff
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        }
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Cannot encode the Local Dream image." }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
