package app.axiko.sense

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import app.axiko.App
import app.axiko.R
import app.axiko.core.Engine
import app.axiko.core.I18n
import app.axiko.core.Pages
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The phone's screen for a browser of the hub: a stream of JPEG frames, each replacing the one
 * before (see `Lan`, which serves it). The picture has two sources. The system's screen capture
 * is smooth, and the owner allows it on the phone every time. The screen service's own pictures
 * need no asking and come a few times a second; they are what a browser gets while the capture
 * is not on. Without either there is nothing to show.
 *
 * Frames are made only for someone: with no browser watching, the service's pictures stop, and a
 * capture that was allowed is kept for a while and then let go. A notification on the phone says
 * that the screen is seen, and stops it.
 */
object Cast {
    private const val CHANNEL = "axiko-cast"
    private const val CHANNEL_ASK = "axiko-cast-ask"
    private const val NOTICE_ID = 0x5c4ee7
    private const val ASK_TAG = "screen-cast-ask"
    private const val ACTION_STOP = "app.axiko.cast.STOP"
    private const val PREF = "screen.cast"

    /** A still screen is sent again this often: the write is what notices a browser that left. */
    private const val KEEP_MS = 2_000L

    /** How long the owner has to answer on the phone. */
    private const val ASK_MS = 90_000L

    /** With nobody watching, a capture that is kept makes a frame this often, to have a fresh one for whoever comes. */
    private const val IDLE_GAP = 2_000L
    private const val TICK_MS = 2_000L

    private val SIZES = setOf(0, 480, 720, 1080)
    private val RATES = setOf(5, 10, 15, 30)
    private val HOLDS = setOf(1, 5, 30)

    private const val BOUNDARY = "axikoframe"
    private val HEAD = ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
        "Cache-Control: no-store\r\nConnection: close\r\n\r\n--$BOUNDARY\r\n").toByteArray()
    private val TAIL = "\r\n--$BOUNDARY\r\n".toByteArray()

    private val app get() = App.instance
    private val hub = FrameHub()
    private val viewers = AtomicInteger()
    private val made = AtomicInteger()
    private val thread by lazy { HandlerThread("axiko-cast").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }

    @Volatile
    private var projection: MediaProjection? = null

    /** The owner stopped it on the phone: nothing is shown until a browser asks to see the screen again. */
    @Volatile
    private var shut = false

    @Volatile
    private var askedAt = 0L

    @Volatile
    private var rate = 0.0

    // Touched on the cast thread only.
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var scratch: Bitmap? = null
    private var shape = 0 to 0
    private var encodedAt = 0L
    private var pending = false
    private var shots: Thread? = null
    private var tickedAt = 0L
    /** What the phone's notification says now: that the screen is seen (true) or only may be (false); null without one. */
    private var noticed: Boolean? = null
    private var awakeLock: PowerManager.WakeLock? = null

    // ---- the owner's settings -----------------------------------------------------------------

    private class Settings(val size: Int, val quality: Int, val fps: Int, val hold: Int, val awake: Boolean) {
        fun json(): JSONObject = JSONObject().put("size", size).put("quality", quality).put("fps", fps).put("hold", hold).put("awake", awake)
    }

    @Volatile
    private var loaded: Settings? = null

    private fun settings(): Settings = loaded ?: run {
        val kept = runCatching { JSONObject(App.prefs.getString(PREF, null) ?: "{}") }.getOrDefault(JSONObject())
        Settings(
            kept.optInt("size", 720).takeIf { it in SIZES } ?: 720,
            kept.optInt("quality", 70).coerceIn(30, 95),
            kept.optInt("fps", 10).takeIf { it in RATES } ?: 10,
            kept.optInt("hold", 5).takeIf { it in HOLDS } ?: 5,
            kept.optBoolean("awake", false),
        ).also { loaded = it }
    }

    /**
     * `{size?, quality?, fps?, hold?, awake?}`: the shorter side of a frame in pixels (0 — as on the
     * phone), the JPEG quality, frames a second at most, minutes an allowed capture is kept with
     * nobody watching, and whether the phone's screen stays on while it is watched.
     */
    fun setup(values: JSONObject): JSONObject {
        val now = settings()
        if (values.has("size")) require(values.optInt("size", -1) in SIZES) { I18n.t("Размер кадра — 480, 720, 1080 или 0, как на телефоне") }
        if (values.has("fps")) require(values.optInt("fps") in RATES) { I18n.t("Кадров в секунду — 5, 10, 15 или 30") }
        if (values.has("hold")) require(values.optInt("hold") in HOLDS) { I18n.t("Держать разрешение — 1, 5 или 30 минут") }
        val next = Settings(
            values.optInt("size", now.size), values.optInt("quality", now.quality).coerceIn(30, 95),
            values.optInt("fps", now.fps), values.optInt("hold", now.hold), values.optBoolean("awake", now.awake),
        )
        App.prefs.edit().putString(PREF, next.json().toString()).apply()
        loaded = next
        handler.post {
            if (projection != null && next.size != now.size) runCatching { build() }
            arrange()
        }
        return status()
    }

    // ---- what a browser is told ---------------------------------------------------------------

    private fun asking(): Boolean = askedAt != 0L && SystemClock.elapsedRealtime() - askedAt < ASK_MS

    /** Where the picture comes from now: "projection", "shots", or null when there is none to show. */
    private fun source(): String? = when {
        shut -> null
        projection != null -> "projection"
        Screen.on -> "shots"
        else -> null
    }

    /**
     * `{source, projection: 'on'|'asking'|'off', control, shut, viewers, fps, screen: {width,
     * height, on, locked}, frame: {width, height}?, settings}`.
     */
    fun status(): JSONObject {
        val (width, height) = realSize()
        val frame = hub.latest()
        return JSONObject()
            .put("source", source() ?: JSONObject.NULL)
            .put("projection", if (projection != null) "on" else if (asking()) "asking" else "off")
            .put("control", Screen.on).put("shut", shut).put("viewers", viewers.get())
            .put("fps", Math.round(rate * 10) / 10.0)
            .put(
                "screen",
                JSONObject().put("width", width).put("height", height)
                    .put("on", app.getSystemService(PowerManager::class.java).isInteractive)
                    .put("locked", app.getSystemService(KeyguardManager::class.java).isKeyguardLocked),
            )
            .put("frame", frame?.let { JSONObject().put("width", it.width).put("height", it.height) } ?: JSONObject.NULL)
            .put("settings", settings().json())
    }

    private fun realSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    /** The size of a frame for a screen of this size: the owner's shorter side, even numbers. */
    private fun fit(width: Int, height: Int): Pair<Int, Int> {
        val wanted = settings().size
        val scale = if (wanted == 0) 1f else minOf(1f, wanted.toFloat() / minOf(width, height))
        return ((width * scale).toInt() / 2 * 2).coerceAtLeast(2) to ((height * scale).toInt() / 2 * 2).coerceAtLeast(2)
    }

    private fun jpeg(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream(96 * 1024).also { bitmap.compress(Bitmap.CompressFormat.JPEG, settings().quality, it) }.toByteArray()

    private fun publish(bytes: ByteArray, width: Int, height: Int) {
        hub.publish(bytes, width, height)
        made.incrementAndGet()
    }

    // ---- the stream ---------------------------------------------------------------------------

    /**
     * Sends the screen to one browser until it leaves or there is nothing to show: frames of a
     * `multipart/x-mixed-replace` answer, which an `<img>` draws one over another. The caller's
     * thread stays here for as long as that takes.
     */
    fun stream(out: OutputStream) {
        out.write(HEAD)
        out.flush()
        viewers.incrementAndGet()
        handler.post { arrange() }
        try {
            var seen = -1L
            var sentAt = 0L
            while (source() != null) {
                var frame = hub.await(seen, 500)
                val now = SystemClock.elapsedRealtime()
                if (frame == null) {
                    if (now - sentAt < KEEP_MS) continue
                    frame = hub.latest() ?: continue
                }
                out.write("Content-Type: image/jpeg\r\nContent-Length: ${frame.bytes.size}\r\n\r\n".toByteArray())
                out.write(frame.bytes)
                // The boundary follows at once: a browser draws a frame when it sees where the frame ends.
                out.write(TAIL)
                out.flush()
                seen = frame.number
                sentAt = now
            }
        } catch (gone: IOException) {
            // The browser left.
        } finally {
            viewers.decrementAndGet()
            handler.post { arrange() }
        }
    }

    /** Brings everything in line with who is watching and what is allowed. On the cast thread. */
    private fun arrange() {
        val watching = viewers.get() > 0
        if (watching && projection == null && !shut && Screen.on && shots?.isAlive != true) {
            shots = Thread({ runCatching { shoot() } }, "axiko-cast-shots").apply {
                isDaemon = true
                start()
            }
        }
        // A frame put off for a calmer pace is wanted now.
        if (watching && pending) {
            handler.removeCallbacks(grabLater)
            grabLater.run()
        }
        handler.removeCallbacks(letGo)
        if (!watching && projection != null) handler.postDelayed(letGo, settings().hold * 60_000L)
        if (!watching && projection == null) hub.clear()
        stayAwake(watching && settings().awake)
        notice(watching)
        handler.removeCallbacks(ticker)
        if (watching || asking()) handler.postDelayed(ticker, TICK_MS)
        if (!watching) rate = 0.0
        Pages.broadcast("screen.cast", status().toString())
    }

    private val ticker = Runnable {
        val now = SystemClock.elapsedRealtime()
        if (tickedAt != 0L && now > tickedAt) rate = made.getAndSet(0) * 1000.0 / (now - tickedAt) else made.set(0)
        tickedAt = now
        if (askedAt != 0L && !asking()) refused()
        arrange()
    }

    private val letGo = Runnable { if (viewers.get() == 0) release() }

    /** The screen service's own pictures, for as long as someone watches and the capture is not on. */
    private fun shoot() {
        var last: ByteArray? = null
        while (viewers.get() > 0 && projection == null && !shut && Screen.on) {
            val started = SystemClock.elapsedRealtime()
            runCatching {
                val picture = Screen.picture()
                val (width, height) = fit(picture.width, picture.height)
                val scaled = if (width != picture.width) Bitmap.createScaledBitmap(picture, width, height, true) else picture
                val bytes = jpeg(scaled)
                if (scaled !== picture) scaled.recycle()
                picture.recycle()
                // A screen that did not change is not sent anew.
                if (!bytes.contentEquals(last)) {
                    last = bytes
                    publish(bytes, width, height)
                }
            }
            val gap = maxOf(Screen.PICTURE_GAP, 1000L / settings().fps)
            Thread.sleep((gap - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(20))
        }
    }

    // ---- the system's screen capture ----------------------------------------------------------

    /**
     * Asks the owner, on the phone, to allow the capture: the system's own question, opened at
     * once where Android lets the app open it, and waiting behind a notification otherwise.
     */
    fun ask(): JSONObject {
        if (projection != null) return status()
        shut = false
        askedAt = SystemClock.elapsedRealtime()
        val open = Intent(app, Ask::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        manager().createNotificationChannel(NotificationChannel(CHANNEL_ASK, I18n.t("Axiko: вопрос о показе экрана"), NotificationManager.IMPORTANCE_HIGH))
        manager().notify(
            ASK_TAG, 0,
            Notification.Builder(app, CHANNEL_ASK)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(I18n.t("Браузер просит показать экран"))
                .setContentText(I18n.t("Нажмите, чтобы ответить"))
                .setContentIntent(PendingIntent.getActivity(app, ASK_TAG.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build(),
        )
        // The screen service may open a window from the background; the app itself only when it is in sight.
        runCatching { (ScreenService.instance ?: app).startActivity(open) }
        handler.post { arrange() }
        return status()
    }

    private fun refused() {
        askedAt = 0L
        manager().cancel(ASK_TAG, 0)
        handler.post { arrange() }
    }

    /** Does a piece of work on the cast thread and waits for it, so the answer tells what came of it. */
    private fun settle(work: () -> Unit) {
        val done = CountDownLatch(1)
        handler.post {
            runCatching(work)
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
    }

    /** Ends the capture; the service's pictures, where there are any, take over. */
    fun stop(): JSONObject {
        askedAt = 0L
        manager().cancel(ASK_TAG, 0)
        settle { if (projection != null) release() else arrange() }
        return status()
    }

    /** A browser asks to see the screen after the owner stopped it on the phone. */
    fun open(): JSONObject {
        shut = false
        settle { arrange() }
        return status()
    }

    /** The owner's "stop" on the phone: no browser sees the screen until one asks again. */
    private fun shutNow() {
        shut = true
        askedAt = 0L
        manager().cancel(ASK_TAG, 0)
        hub.nudge()
        handler.post {
            release()
            hub.clear()
            arrange()
        }
    }

    private fun begin(code: Int, data: Intent) {
        val taken = app.getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            ?: error("Система не дала захват экрана")
        taken.registerCallback(
            object : MediaProjection.Callback() {
                // The system ended it: the owner's "stop" in the status bar, a locked phone, another capture.
                override fun onStop() = release()
            },
            handler,
        )
        handler.post {
            projection = taken
            askedAt = 0L
            manager().cancel(ASK_TAG, 0)
            try {
                build()
                app.getSystemService(DisplayManager::class.java).registerDisplayListener(turned, handler)
            } catch (error: Exception) {
                Engine.host.log("error", "Показ экрана не начался: " + Engine.describe(error))
                release()
            }
            arrange()
        }
    }

    /** A turned or unfolded phone has another screen: the frames follow it. */
    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && projection != null && realSize() != shape) runCatching { build() }
        }
    }

    /** Makes the surface the screen is mirrored to, in the size of a frame. On the cast thread. */
    private fun build() {
        val taken = projection ?: return
        val real = realSize()
        val (width, height) = fit(real.first, real.second)
        val next = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        next.setOnImageAvailableListener({ onImage() }, handler)
        val density = (app.resources.displayMetrics.densityDpi * width / real.first).coerceAtLeast(72)
        val shown = display
        if (shown == null) {
            display = taken.createVirtualDisplay(
                "axiko-cast", width, height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, handler,
            )
        } else {
            // A capture may make its display only once: the same one is given another size and surface.
            shown.resize(width, height, density)
            shown.surface = next.surface
        }
        reader?.close()
        reader = next
        shape = real
    }

    private val grabLater = Runnable {
        pending = false
        grab()
    }

    /** The screen changed. Frames are made no faster than the owner's pace; the last change is never lost. */
    private fun onImage() {
        val gap = if (viewers.get() > 0) 1000L / settings().fps else IDLE_GAP
        val wait = encodedAt + gap - SystemClock.elapsedRealtime()
        if (wait <= 0) {
            grab()
        } else if (!pending) {
            pending = true
            handler.postDelayed(grabLater, wait)
        }
    }

    private fun grab() {
        val image = runCatching { reader?.acquireLatestImage() }.getOrNull() ?: return
        try {
            val plane = image.planes[0]
            // A row may be longer than the picture is wide: the rest of it is cut off.
            val wide = plane.rowStride / plane.pixelStride
            val bitmap = scratch?.takeIf { it.width == wide && it.height == image.height }
                ?: Bitmap.createBitmap(wide, image.height, Bitmap.Config.ARGB_8888).also {
                    scratch?.recycle()
                    scratch = it
                }
            bitmap.copyPixelsFromBuffer(plane.buffer)
            val shown = if (wide == image.width) bitmap else Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            val bytes = jpeg(shown)
            if (shown !== bitmap) shown.recycle()
            publish(bytes, image.width, image.height)
            encodedAt = SystemClock.elapsedRealtime()
        } catch (error: Exception) {
            Engine.host.log("error", "Кадр экрана не получился: " + Engine.describe(error))
        } finally {
            image.close()
        }
    }

    /** Lets the capture go. On the cast thread. */
    private fun release() {
        val taken = projection ?: return
        projection = null
        runCatching { app.getSystemService(DisplayManager::class.java).unregisterDisplayListener(turned) }
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        scratch?.recycle()
        scratch = null
        handler.removeCallbacks(grabLater)
        pending = false
        runCatching { taken.stop() }
        app.stopService(Intent(app, Holder::class.java))
        noticed = null
        arrange()
    }

    // ---- the phone's side ---------------------------------------------------------------------

    private fun manager() = app.getSystemService(NotificationManager::class.java)

    private fun notification(watching: Boolean): Notification {
        manager().createNotificationChannel(NotificationChannel(CHANNEL, I18n.t("Axiko: показ экрана"), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getBroadcast(
            app, NOTICE_ID, Intent(app, Receiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(I18n.t(if (watching) "Экран виден в браузере" else "Показ экрана разрешён"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, I18n.t("Остановить"), stop).build())
            .build()
    }

    /** While the screen is seen, or may be, the phone says so. The notification is touched only when its words change. */
    private fun notice(watching: Boolean) {
        val wanted = if ((watching && source() != null) || projection != null) watching else null
        if (wanted == noticed) return
        if (wanted != null) manager().notify(NOTICE_ID, notification(wanted)) else manager().cancel(NOTICE_ID)
        noticed = wanted
    }

    @Suppress("DEPRECATION")
    private fun stayAwake(on: Boolean) {
        if (on == (awakeLock != null)) return
        if (on) {
            awakeLock = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "axiko:cast").also { it.acquire(6 * 60 * 60 * 1000L) }
        } else {
            runCatching { awakeLock?.release() }
            awakeLock = null
        }
    }

    /** Turns the phone's screen on, as a press of its button would. Whether it is on afterwards. */
    @Suppress("DEPRECATION")
    fun wake(): Boolean {
        val power = app.getSystemService(PowerManager::class.java)
        if (!power.isInteractive) {
            power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "axiko:wake").acquire(3_000)
            Thread.sleep(400)
        }
        handler.post { arrange() }
        return power.isInteractive
    }

    /** The system's question about capturing the screen, asked from a window nobody sees. */
    class Ask : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            if (savedInstanceState != null) return
            getSystemService(NotificationManager::class.java).cancel(ASK_TAG, 0)
            val projections = getSystemService(MediaProjectionManager::class.java)
            // The whole screen, not one app of the owner's choice: a browser controls the phone, not an app.
            val question = if (Build.VERSION.SDK_INT >= 34) {
                projections.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                projections.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            runCatching { startActivityForResult(question, 1) }.onFailure {
                refused()
                finish()
            }
        }

        @Deprecated("The platform's own way of asking")
        override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
            if (resultCode == RESULT_OK && data != null) {
                // The capture lives in a service the system can see; it starts while this window is still up.
                runCatching { startForegroundService(Intent(this, Holder::class.java).putExtra("code", resultCode).putExtra("data", data)) }
                    .onFailure { refused() }
            } else {
                refused()
            }
            finish()
        }
    }

    /** Android lets a capture run only inside a service of its kind, with a notification of its own. */
    class Holder : android.app.Service() {
        override fun onBind(intent: Intent?): IBinder? = null

        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            val watching = viewers.get() > 0
            startForeground(NOTICE_ID, notification(watching), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            noticed = watching
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>("data")
            val code = intent?.getIntExtra("code", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
            if (data == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            runCatching { begin(code, data) }.onFailure {
                Engine.host.log("error", "Показ экрана не начался: " + Engine.describe(it))
                refused()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        override fun onDestroy() {
            handler.post { release() }
            super.onDestroy()
        }
    }

    /** "Stop" in the notification. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_STOP) shutNow()
        }
    }
}
