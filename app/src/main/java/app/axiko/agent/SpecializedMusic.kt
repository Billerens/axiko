package app.axiko.agent

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.axiko.App
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** Runs the bundled TensorFlow.js inference page against an installed Magenta checkpoint. */
internal object SpecializedMusic {
    private const val HOST = "models.axiko.local"
    private const val PAGE = "https://$HOST/index.html"
    private const val BRIDGE = "AxikoMusicResult"
    private const val ASSETS = "specialized/music"
    private const val MAX_MIDI_BASE64 = 400_000
    private val files = setOf("index.html", "tf.min.js", "music_vae.js", "music_rnn.js", "generate.js")
    private val weightName = Regex("(?:config\\.json|weights_manifest\\.json|group[0-9]+-shard[0-9]+of[0-9]+)")
    private val ui = Handler(Looper.getMainLooper())

    fun generate(id: String, directory: File, args: JSONObject, cancelled: () -> Boolean): ByteArray {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(id == "musicvae" || id == "improv-rnn") { "Неизвестная локальная модель Magenta." }
        val checkpoint = directory.canonicalFile
        val finishing = CompletableFuture<ByteArray>()
        val browser = AtomicReference<WebView?>()
        val request = JSONObject().put("model", id)
        for (key in listOf("notes", "chords", "seed")) if (args.has(key)) request.put(key, args.get(key))

        ui.post {
            if (!finishing.isDone) runCatching {
                browser.set(WebView(App.instance).apply {
                    settings.javaScriptEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    addJavascriptInterface(ResultBridge(finishing), BRIDGE)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse = serve(request, checkpoint)

                        override fun onPageFinished(view: WebView, url: String?) {
                            if (url == PAGE && !finishing.isDone) {
                                view.evaluateJavascript("window.generateMusic($request)", null)
                            }
                        }

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            finishing.completeExceptionally(IllegalStateException("Android WebView остановил генерацию музыки."))
                            return true
                        }
                    }
                })
                browser.get()?.loadUrl(PAGE)
            }.onFailure { finishing.completeExceptionally(it) }
        }

        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        try {
            while (true) {
                if (cancelled()) throw CancellationException()
                if (System.nanoTime() >= deadline) error("Локальная генерация музыки не завершилась за две минуты.")
                try {
                    return finishing.get(200, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // Check cancellation while the renderer works.
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
            }
        } finally {
            finishing.cancel(false)
            ui.post {
                browser.getAndSet(null)?.let { web ->
                    web.removeJavascriptInterface(BRIDGE)
                    web.destroy()
                }
            }
        }
    }

    private fun serve(request: WebResourceRequest, directory: File): WebResourceResponse {
        val url = request.url
        if (request.method == "GET" && url.scheme == "https" && url.host == HOST) {
            val path = url.path.orEmpty().removePrefix("/")
            if (path in files) {
                val type = if (path.endsWith(".html")) "text/html" else "text/javascript"
                return response(type, "UTF-8", App.instance.assets.open("$ASSETS/$path"))
            }
            val name = path.removePrefix("checkpoint/")
            if (name != path && weightName.matches(name)) {
                val file = File(directory, name).canonicalFile
                if (file.parentFile == directory && file.isFile) {
                    val json = name.endsWith(".json")
                    return response(if (json) "application/json" else "application/octet-stream", if (json) "UTF-8" else null, file.inputStream())
                }
            }
        }
        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(byteArrayOf()))
    }

    private fun response(mime: String, encoding: String?, body: InputStream): WebResourceResponse =
        WebResourceResponse(mime, encoding, 200, "OK", mapOf("Cache-Control" to "no-store"), body)

    class ResultBridge(private val finishing: CompletableFuture<ByteArray>) {
        @JavascriptInterface
        fun done(data: String) {
            if (finishing.isDone) return
            runCatching {
                require(data.length in 16..MAX_MIDI_BASE64) { "Недопустимый размер результата MIDI." }
                Base64.decode(data, Base64.DEFAULT).also {
                    require(it.size >= 22 && String(it, 0, 4, Charsets.US_ASCII) == "MThd") { "Модель вернула некорректный MIDI." }
                }
            }.onSuccess { finishing.complete(it) }.onFailure { finishing.completeExceptionally(it) }
        }

        @JavascriptInterface
        fun failed(error: String) {
            finishing.completeExceptionally(IllegalArgumentException(error.take(500)))
        }
    }
}
