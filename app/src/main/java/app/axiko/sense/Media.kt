package app.axiko.sense

import android.content.ComponentName
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import app.axiko.App
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * What the phone plays and its buttons, for the panel in the browser. With the notification
 * access the playing app's session is read (title, artist, cover, position) and driven directly;
 * without it only the media keys are pressed, as a headset would, and only "playing or not" is known.
 */
object Media {
    private const val ART_SIZE = 192

    private val app get() = App.instance
    private var artKey: String? = null
    private var artData: String? = null

    private fun controller(): MediaController? = runCatching {
        if (!Notices.on) return null
        val sessions = app.getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(app, NoticeService::class.java))
        sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull()
    }.getOrNull()

    private fun label(packageName: String): String = runCatching {
        val pm = app.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)

    /**
     * `{session, playing, title, artist, album, app, package, duration, position, speed, at,
     * canSeek, canNext, canPrevious, art}` — times in ms; `position` was so at `at` (the phone's
     * clock) and moves on with `speed` while playing. `session: false` means only `playing` is known.
     */
    fun now(): JSONObject {
        val audio = app.getSystemService(AudioManager::class.java)
        val controller = controller()
            ?: return JSONObject().put("session", false).put("playing", audio.isMusicActive).put("access", Notices.on)
        val meta = controller.metadata
        val state = controller.playbackState
        val actions = state?.actions ?: 0L
        val playing = state?.state == PlaybackState.STATE_PLAYING || state?.state == PlaybackState.STATE_BUFFERING
        val position = state?.let {
            val elapsed = if (playing) SystemClock.elapsedRealtime() - it.lastPositionUpdateTime else 0L
            (it.position + elapsed * it.playbackSpeed).toLong()
        } ?: 0L
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        return JSONObject()
            .put("session", true)
            .put("access", true)
            .put("playing", playing)
            .put("title", title ?: JSONObject.NULL)
            .put("artist", artist ?: JSONObject.NULL)
            .put("album", meta?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: JSONObject.NULL)
            .put("app", label(controller.packageName))
            .put("package", controller.packageName)
            .put("duration", meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("position", position.coerceAtLeast(0))
            .put("speed", if (playing) (state?.playbackSpeed ?: 1f).toDouble() else 0.0)
            .put("at", System.currentTimeMillis())
            .put("canSeek", actions and PlaybackState.ACTION_SEEK_TO != 0L)
            .put("canNext", actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)
            .put("canPrevious", actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L)
            .put("art", art(meta, controller.packageName + "/" + title + "/" + artist) ?: JSONObject.NULL)
    }

    /** The cover as a small JPEG data URL; the last one is kept, so a playing song is not encoded anew each time. */
    private fun art(meta: MediaMetadata?, key: String): String? {
        if (key == artKey) return artData
        val bitmap = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val data = bitmap?.let {
            val scale = ART_SIZE.toFloat() / maxOf(it.width, it.height)
            val small = if (scale < 1f) Bitmap.createScaledBitmap(it, (it.width * scale).toInt().coerceAtLeast(1), (it.height * scale).toInt().coerceAtLeast(1), true) else it
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 80, out)
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
        artKey = key
        artData = data
        return data
    }

    private val KEYS = mapOf(
        "toggle" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        "play" to KeyEvent.KEYCODE_MEDIA_PLAY,
        "pause" to KeyEvent.KEYCODE_MEDIA_PAUSE,
        "next" to KeyEvent.KEYCODE_MEDIA_NEXT,
        "previous" to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        "stop" to KeyEvent.KEYCODE_MEDIA_STOP,
    )

    /** ("toggle" | "play" | "pause" | "next" | "previous" | "stop") — presses the button; returns what plays then. */
    fun act(action: String): JSONObject {
        val key = KEYS[action] ?: error("Нет такого действия: $action")
        val controller = controller()
        if (controller != null) {
            val controls = controller.transportControls
            val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
            when (action) {
                "toggle" -> if (playing) controls.pause() else controls.play()
                "play" -> controls.play()
                "pause" -> controls.pause()
                "next" -> controls.skipToNext()
                "previous" -> controls.skipToPrevious()
                "stop" -> controls.stop()
            }
        } else {
            val audio = app.getSystemService(AudioManager::class.java)
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        }
        return now()
    }

    /** (ms) — moves the playing track to this moment. */
    fun seek(ms: Long): JSONObject {
        val controller = controller() ?: error("Нет доступа к плееру")
        controller.transportControls.seekTo(ms.coerceAtLeast(0))
        return now()
    }
}
