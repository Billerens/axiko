package app.axiko.sense

import android.app.Presentation
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.R
import app.axiko.core.Bridge
import app.axiko.core.Pages
import app.axiko.core.Shots
import app.axiko.core.Themes
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * A page of the workspace as a picture: the face of a home-screen widget, the preview of an
 * artifact. A launcher shows only what RemoteViews can hold — a few kinds of views, no web
 * page — so the page is opened on a display of the app's own that nobody sees (as the agent's
 * screen is, see Probe), at the size wanted, and a picture of it is taken.
 *
 * A page kept open ([keep]) goes on living between pictures: its timers run and its animations
 * move, and each new picture is a frame of it — that is what a live widget is. What the page
 * marks with `data-call`, `data-args` and `data-open` comes back as [Zone]s, the places of the
 * picture a tap can land on.
 *
 * The page can tell it is drawn for a widget (`window.axikoWidget`), and one that loads its
 * data after the load sets `window.widgetReady = false` first and `true` when it is drawn.
 */
object WidgetFace {
    /** A place of the picture that answers a tap, in dp from its top left corner. */
    class Zone(val left: Int, val top: Int, val width: Int, val height: Int, val call: String, val args: String, val open: String)

    class Face(val picture: Bitmap, val zones: List<Zone>)

    private const val TAG = "WidgetFace"
    private const val IDLE_MS = 60_000L
    private const val LOAD_MS = 10_000L
    private const val READY_MS = 4_000L
    private const val SETTLE_MS = 350L
    private const val ZONES = 12

    /** How long a page that rested between pictures is given to draw itself before the next one. */
    private const val ROUSE_MS = 150L

    /** The longest side of the picture: a launcher takes only so many bytes over. */
    private const val MAX_SIDE = 1000

    private const val ZONES_JS = "(function () {" +
        "var found = [].slice.call(document.querySelectorAll('[data-call],[data-open]')).map(function (e) {" +
        "var r = e.getBoundingClientRect();" +
        "return { x: r.left, y: r.top, w: r.width, h: r.height, call: e.getAttribute('data-call') || ''," +
        " args: e.getAttribute('data-args') || '[]', open: e.getAttribute('data-open') || '' }; });" +
        "return JSON.stringify({ wide: window.innerWidth, zones: found }); })()"

    private class Screen(
        val display: VirtualDisplay,
        val reader: ImageReader,
        val window: Presentation,
        val bridge: Bridge,
        val width: Int,
        val height: Int,
        val widget: Boolean,
    ) {
        var path: String? = null

        /** The page does not draw itself: see [draw]. */
        var resting = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val turn = Any()
    private val screens = HashMap<String, Screen>()

    /**
     * Whether a page is open here. The app stops the timers of all its pages at once when it
     * goes out of sight (see MainActivity.seen); while a face is open they must go on, or a live
     * widget would show the same frame over and over.
     */
    @Volatile
    var active = false
        private set
    private val idles = HashMap<String, Runnable>()

    /**
     * The page at [path] (within the workspace) drawn [width] × [height] dp, corners rounded by
     * [corner] dp; null when it could not be drawn. Pictures under one [key] share a hidden
     * screen. With [keep] the page stays open and a later call with the same path takes a new
     * frame of it without loading it again, unless [reload] asks. Call off the main thread.
     *
     * Between pictures the page rests: its scripts and timers go on, but it draws nothing — a
     * page with a running animation would otherwise draw sixty frames a second that nobody sees.
     */
    fun draw(key: String, path: String, width: Int, height: Int, corner: Int, keep: Boolean = false, reload: Boolean = true, widget: Boolean = true): Face? = synchronized(turn) {
        onMain { idles.remove(key)?.let { main.removeCallbacks(it) } }
        try {
            val built = onMain {
                val have = screens[key]
                if (have != null && have.width == width && have.height == height && have.widget == widget) {
                    have
                } else {
                    dropNow(key)
                    build(key, width, height, widget).also {
                        screens[key] = it
                        active = true
                    }
                }.also {
                    // Something else may have stopped the timers since (the app left the screen, the agent's screen closed).
                    it.bridge.web.resumeTimers()
                    it.bridge.web.onResume()
                }
            }
            val rested = built.resting
            built.resting = false
            if (reload || built.path != path) {
                built.path = null
                if (!built.bridge.openAndWait(path, LOAD_MS)) {
                    Log.w(TAG, "$path did not load in time")
                    return null
                }
                built.path = path
                val deadline = System.currentTimeMillis() + READY_MS
                while (built.bridge.eval("window.widgetReady === false ? 0 : 1", 2_000) == "0" && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100)
                }
                // Fonts and pictures of the page arrive after its load.
                Thread.sleep(SETTLE_MS)
            } else if (rested) {
                Thread.sleep(ROUSE_MS)
            }
            val whole = onMain { Shots.picture(built.bridge.web, Themes.color("bg", App.instance.getColor(R.color.bg))) }
            if (whole == null) {
                Log.w(TAG, "$path has no size yet: ${built.bridge.web.width}x${built.bridge.web.height}")
                return null
            }
            val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(whole.width, whole.height))
            val fitted = if (scale >= 1f) whole else {
                Bitmap.createScaledBitmap(whole, (whole.width * scale).roundToInt().coerceAtLeast(1), (whole.height * scale).roundToInt().coerceAtLeast(1), true)
            }
            val picture = if (corner > 0) rounded(fitted, corner * App.instance.resources.displayMetrics.density * scale) else fitted
            Face(picture, zones(built, width))
        } catch (error: Throwable) {
            Log.w(TAG, "no picture of $path", error)
            null
        } finally {
            onMain {
                screens[key]?.let {
                    it.bridge.web.onPause()
                    it.resting = true
                }
                if (!keep) {
                    val later = Runnable { dropNow(key) }
                    idles[key] = later
                    main.postDelayed(later, IDLE_MS)
                }
            }
        }
    }

    /** Closes the hidden screen kept under [key]. */
    fun drop(key: String) = main.post { dropNow(key) }

    /** What the page marks as answering a tap, in dp of the widget. */
    private fun zones(screen: Screen, width: Int): List<Zone> = runCatching {
        val raw = screen.bridge.eval(ZONES_JS, 2_000) ?: return emptyList()
        val value = JSONTokener(raw).nextValue()
        val told = if (value is String) JSONObject(value) else value as JSONObject
        // The page counts in its own pixels, which the interface scale makes other than dp.
        val unit = width / told.optDouble("wide", width.toDouble()).coerceAtLeast(1.0)
        val list = told.optJSONArray("zones") ?: JSONArray()
        (0 until list.length()).map { list.getJSONObject(it) }.mapNotNull { item ->
            val wide = (item.optDouble("w") * unit).roundToInt()
            val tall = (item.optDouble("h") * unit).roundToInt()
            if (wide < 8 || tall < 8) null else Zone(
                (item.optDouble("x") * unit).roundToInt().coerceAtLeast(0), (item.optDouble("y") * unit).roundToInt().coerceAtLeast(0),
                wide, tall, item.optString("call"), item.optString("args", "[]"), item.optString("open"),
            )
        }.take(ZONES)
    }.getOrDefault(emptyList())

    /** The picture with its corners cut round: a launcher does not clip what a widget shows. */
    private fun rounded(bitmap: Bitmap, radius: Float): Bitmap {
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(out).drawRoundRect(RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), radius, radius, paint)
        return out
    }

    /** Main thread. */
    private fun build(key: String, width: Int, height: Int, widget: Boolean): Screen {
        val context = App.instance
        val metrics = context.resources.displayMetrics
        val wide = (width * metrics.density).roundToInt().coerceAtLeast(1)
        val tall = (height * metrics.density).roundToInt().coerceAtLeast(1)
        val reader = ImageReader.newInstance(wide, tall, PixelFormat.RGBA_8888, 2)
        // Nobody looks at what the display shows, but frames nobody takes would stop it drawing.
        reader.setOnImageAvailableListener({ runCatching { it.acquireLatestImage()?.close() } }, main)
        val display = context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
            "axiko-face", wide, tall, metrics.densityDpi, reader.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
        )
        try {
            val window = Presentation(context, display.display)
            window.window?.setBackgroundDrawable(ColorDrawable(Themes.color("bg", context.getColor(R.color.bg))))
            val web = WebView(window.context)
            val bridge = Bridge(web, "widget")
            if (widget) WebViewCompat.addDocumentStartJavaScript(web, "window.axikoWidget = true;", setOf(Pages.ORIGIN))
            window.setContentView(web, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            window.setOnDismissListener { if (screens[key]?.window === window) dropNow(key) }
            window.show()
            // The app may be out of sight, its timers stopped: this page needs them to draw itself.
            web.resumeTimers()
            return Screen(display, reader, window, bridge, width, height, widget)
        } catch (error: Throwable) {
            display.release()
            reader.close()
            throw error
        }
    }

    /** Main thread. */
    private fun dropNow(key: String) {
        idles.remove(key)?.let { main.removeCallbacks(it) }
        val old = screens.remove(key) ?: return
        active = screens.isNotEmpty()
        // Timers stop for every page of the app at once: only when no page is left to need them.
        runCatching {
            if (!active && !MainActivity.shown && !app.axiko.core.Probe.active && !OnScreenAssistant.hasVisiblePanel()) old.bridge.web.pauseTimers()
        }
        runCatching { old.window.setOnDismissListener(null) }
        runCatching { old.window.dismiss() }
        runCatching { old.bridge.destroy() }
        runCatching { old.display.release() }
        runCatching { old.reader.close() }
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val done = CountDownLatch(1)
        var value: Result<T>? = null
        main.post {
            value = runCatching(block)
            done.countDown()
        }
        if (!done.await(10, TimeUnit.SECONDS)) error("The main thread did not answer")
        return value!!.getOrThrow()
    }
}
