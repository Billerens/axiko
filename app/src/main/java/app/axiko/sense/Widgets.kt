package app.axiko.sense

import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.R
import app.axiko.core.Engine
import app.axiko.core.EngineService
import app.axiko.core.I18n
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * A home-screen widget that shows what a module wants shown. A module takes part by exporting
 * `widget(which)` from its main.js; what it returns decides the look:
 *
 *   { title, text, image, open }      a heading, a few lines, a picture left of them
 *   { page: 'modules/x/ui/card.html' }   a page of the module drawn as the widget's face; what
 *                                      it marks with data-call / data-args / data-open answers taps
 *   { page, live: 2 }                  the page stays open and a new frame of it is shown every
 *                                      two seconds: its clocks tick, its animations move — while
 *                                      somebody can see the home screen (see "live faces" below)
 *   { rows: [{ text, note, done, call, args, open }] }   a list under the title; a tap on a
 *                                      row runs the module's function `call` or opens `open`
 *   { actions: [{ label, call, args, open }] }   up to four buttons along the bottom
 *
 * A function run from a widget runs with the app closed, and the widget is drawn anew after it.
 * A module with several widgets names them in module.json (`"widgets": [{ "id", "title" }]`) and
 * gets the id as `which`. A widget can also show a note that has no module behind it — the
 * outcome of a routine, something the agent was asked to keep in sight (see [note]).
 *
 * The owner picks what a widget shows when placing it, or the app asks the launcher to place
 * one for a given source ([pin]).
 */
class BoardWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = later { ids.forEach { Widgets.draw(it) } }

    /** Another size: a page drawn as the face is drawn for it anew. */
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = later { Widgets.draw(id) }

    override fun onDeleted(context: Context, ids: IntArray) {
        ids.forEach {
            App.prefs.edit().remove("widget.$it").apply()
            Widgets.forget(it)
        }
    }

    private fun later(work: () -> Unit) {
        val pending = goAsync()
        Engine.pool.execute {
            try {
                work()
            } finally {
                pending.finish()
            }
        }
    }
}

/** The small widget with a microphone: one tap, and the chat listens. */
class AskWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_ask)
        val open = Intent(context, MainActivity::class.java).setAction("app.axiko.LISTEN").putExtra("listen", true)
        views.setOnClickPendingIntent(
            R.id.widget_root,
            PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
        )
        ids.forEach { manager.updateAppWidget(it, views) }
    }
}

object Widgets {
    /** What a widget can show: [id] is `module`, `module#which` or `note:name`. */
    class Source(val id: String, val title: String)

    private const val NOTES = "widget.notes"
    private const val ROWS = 12
    private const val ACTIONS = 4
    private const val CORNER_DP = 20
    private const val ACTIONS_DP = 50

    /** Between a page drawn as the face and the buttons under it. */
    private const val GAP_DP = 10
    private const val ROW_DP = 34
    private const val LIST_HEAD_DP = 46

    /** How many widgets may be live at once: each keeps a page of its own open. */
    private const val LIVE_MAX = 4
    private const val LIVE_MIN_MS = 1_000L
    private const val LIVE = "widget.live"

    /** How often a widget nobody can see looks whether it can be seen again. */
    private const val CHECK_MS = 5_000L

    /** How long the page of a widget behind another app stays open: the owner may only have glanced away. */
    private const val LINGER_MS = 30_000L

    /** The pace where frames are spared: the battery saver, or no telling whether the home screen is in front. */
    private const val RARE_MS = 60_000L

    /** How long after a sign of the owner at the home screen a widget keeps its own pace with no way to tell what is in front. */
    private const val FRESH_MS = 120_000L
    private const val WAKE_MS = 300L
    private const val SYSTEM_UI = "com.android.systemui"

    /** The longest side of a widget's picture: sharp on a big widget, light for the launcher. */
    private const val PICTURE_PX = 480

    private val moduleId = Regex("[A-Za-z0-9_-]+")
    private val functionName = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

    /** The chat was asked to listen (the microphone widget); taken once by the chat's page. */
    @Volatile
    var listen = false

    fun takeListen(): Boolean = listen.also { listen = false }

    /** Modules that export `widget()`, each of their widgets, and the notes: what a widget can be given. */
    fun sources(): List<Source> {
        val out = ArrayList<Source>()
        File(Workspace.root, "modules").listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.forEach { dir ->
            val main = File(dir, "main.js")
            if (!main.isFile || !Regex("exports\\.widget\\s*=").containsMatchIn(main.readText())) return@forEach
            val meta = runCatching { JSONObject(File(dir, "module.json").readText()) }.getOrDefault(JSONObject())
            val title = meta.optString("title").ifBlank { dir.name }
            val several = meta.optJSONArray("widgets")
            if (several == null || several.length() == 0) {
                out.add(Source(dir.name, title))
            } else {
                for (index in 0 until several.length()) {
                    val one = several.optJSONObject(index) ?: continue
                    val which = one.optString("id").takeIf { it.isNotBlank() } ?: continue
                    out.add(Source(dir.name + "#" + which, title + " · " + one.optString("title").ifBlank { which }))
                }
            }
        }
        val notes = notes()
        notes.keys().asSequence().sorted().forEach { name ->
            out.add(Source("note:$name", notes.optJSONObject(name)?.optString("title").orEmpty().ifBlank { name }))
        }
        return out
    }

    // ---- notes: a widget with no module behind it ---------------------------------------------

    private fun notes(): JSONObject = runCatching { JSONObject(App.prefs.getString(NOTES, "{}")!!) }.getOrDefault(JSONObject())

    /** Keeps `{ title, text, image, open }` under [name] for a widget to show, and redraws the widgets that show it. */
    fun note(name: String, content: JSONObject?) {
        val all = notes()
        if (content == null) all.remove(name) else all.put(name, content)
        App.prefs.edit().putString(NOTES, all.toString()).apply()
        refresh("note:$name")
    }

    // ---- drawing ------------------------------------------------------------------------------

    fun draw(id: Int) {
        AppWidgetManager.getInstance(App.instance).updateAppWidget(id, views(id, App.prefs.getString("widget.$id", null)))
    }

    private fun content(source: String): JSONObject {
        if (source.startsWith("note:")) {
            val name = source.substring(5)
            return notes().optJSONObject(name) ?: JSONObject().put("title", name)
        }
        val module = source.substringBefore('#')
        val which = source.substringAfter('#', "")
        val args = JSONArray().apply { if (which.isNotEmpty()) put(which) }
        return runCatching { JSONObject(Engine.rpc("modules/$module/main.js", "widget", args.toString()) ?: "{}") }
            .getOrElse { JSONObject().put("title", module).put("text", "Модуль не ответил: " + Engine.describe(it).lineSequence().first()) }
    }

    /** What widget [id] shows for [source] (null: none chosen yet). Call off the main thread. */
    fun views(id: Int, source: String?): RemoteViews {
        val app = App.instance
        if (source == null) {
            return RemoteViews(app.packageName, R.layout.widget_board).apply {
                setTextViewText(R.id.widget_title, "Axiko")
                setTextViewText(R.id.widget_text, I18n.t("Удерживайте виджет и выберите модуль"))
                setViewVisibility(R.id.widget_image, View.GONE)
                setViewVisibility(R.id.widget_face_box, View.GONE)
                setViewVisibility(R.id.widget_actions, View.GONE)
                setOnClickPendingIntent(R.id.widget_root, opening(id, 0, MainActivity.HOME))
            }.also { alive(id, null) }
        }
        val module = source.takeIf { !it.startsWith("note:") }?.substringBefore('#')
        val content = content(source)
        val rows = content.optJSONArray("rows")?.takeIf { it.length() > 0 }
        val actions = content.optJSONArray("actions")?.takeIf { it.length() > 0 }
        val open = content.optString("open").ifBlank { module?.let { "modules/$it/ui/index.html" } ?: MainActivity.HOME }
        val title = content.optString("title").ifBlank { module ?: source.substringAfter(':') }
        val views = RemoteViews(app.packageName, if (rows != null) R.layout.widget_list else R.layout.widget_board)
        var still = true
        var faced = false
        views.setTextViewText(R.id.widget_title, title)
        views.setTextViewText(R.id.widget_text, content.optString("text"))

        if (rows != null) {
            views.setViewVisibility(R.id.widget_text, if (content.optString("text").isBlank()) View.GONE else View.VISIBLE)
            views.removeAllViews(R.id.widget_rows)
            // As many rows as the height holds: one cut in half reads as a broken widget.
            val room = size(id).second - LIST_HEAD_DP - (if (content.optString("text").isBlank()) 0 else 20) - (if (actions != null) ACTIONS_DP else 0)
            for (index in 0 until minOf(rows.length(), ROWS, (room / ROW_DP).coerceAtLeast(1))) {
                val row = rows.optJSONObject(index) ?: continue
                val line = RemoteViews(app.packageName, R.layout.widget_row)
                val done = row.optBoolean("done")
                line.setTextViewText(R.id.row_text, row.optString("text"))
                line.setTextViewText(R.id.row_note, row.optString("note"))
                line.setViewVisibility(R.id.row_note, if (row.optString("note").isBlank()) View.GONE else View.VISIBLE)
                line.setInt(R.id.row_text, "setPaintFlags", Paint.ANTI_ALIAS_FLAG or if (done) Paint.STRIKE_THRU_TEXT_FLAG else 0)
                line.setTextColor(R.id.row_text, app.getColor(if (done) R.color.widget_muted else R.color.ink))
                tap(id, 10 + index, module, row, null)?.let { line.setOnClickPendingIntent(R.id.row_root, it) }
                views.addView(R.id.widget_rows, line)
            }
        } else {
            // A page of the module as the face; what it could not draw falls back to the words.
            val (width, height) = size(id)
            val page = content.optString("page").takeIf { it.isNotBlank() }
            val tall = (height - if (actions != null) ACTIONS_DP + GAP_DP else 0).coerceAtLeast(40)
            val every = if (page != null && id != 0) liveMs(id, content) else 0L
            val face = page?.let { WidgetFace.draw(if (every > 0) "widget:$id" else "still", it, width, tall, CORNER_DP, keep = every > 0) }
            still = face == null || every == 0L
            faced = face != null
            if (!still) alive(id, Live(page!!, width, tall, every))
            val picture = if (face == null) content.optString("image").takeIf { it.isNotBlank() }?.let { picture(it) } else null
            views.setViewVisibility(R.id.widget_face_box, if (face != null) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.widget_card, if (face != null) View.GONE else View.VISIBLE)
            face?.let { views.setImageViewBitmap(if (id == 0) R.id.widget_face_fit else R.id.widget_face, it.picture) }
            views.setViewVisibility(R.id.widget_face, if (id == 0) View.GONE else View.VISIBLE)
            views.setViewVisibility(R.id.widget_face_fit, if (id == 0) View.VISIBLE else View.GONE)
            views.removeAllViews(R.id.widget_zones)
            // The places of the page that answer a tap: a clear view over each (the launcher lays them out since Android 12).
            if (face != null && Build.VERSION.SDK_INT >= 31) {
                face.zones.forEachIndexed { index, zone ->
                    val item = JSONObject().put("call", zone.call).put("open", zone.open)
                        .put("args", runCatching { JSONArray(zone.args) }.getOrDefault(JSONArray()))
                    val tap = tap(id, 200 + index, module, item, null) ?: return@forEachIndexed
                    val spot = RemoteViews(app.packageName, R.layout.widget_zone)
                    spot.setViewLayoutWidth(R.id.zone_root, zone.width.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                    spot.setViewLayoutHeight(R.id.zone_root, zone.height.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                    spot.setViewLayoutMargin(R.id.zone_root, RemoteViews.MARGIN_START, zone.left.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                    spot.setViewLayoutMargin(R.id.zone_root, RemoteViews.MARGIN_TOP, zone.top.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                    spot.setOnClickPendingIntent(R.id.zone_root, tap)
                    views.addView(R.id.widget_zones, spot)
                }
            }
            views.setViewVisibility(R.id.widget_image, if (picture != null) View.VISIBLE else View.GONE)
            picture?.let { views.setImageViewBitmap(R.id.widget_image, it) }
        }
        if (still) alive(id, null)

        views.removeAllViews(R.id.widget_actions)
        views.setViewVisibility(R.id.widget_actions, if (actions != null) View.VISIBLE else View.GONE)
        if (actions != null) {
            // Words above the buttons bring room of their own; a page drawn edge to edge does not.
            val side = px(10)
            views.setViewPadding(R.id.widget_actions, side, if (faced) px(GAP_DP) else 0, side, side)
            for (index in 0 until minOf(actions.length(), ACTIONS)) {
                val action = actions.optJSONObject(index) ?: continue
                val button = RemoteViews(app.packageName, R.layout.widget_action)
                button.setTextViewText(R.id.action_text, action.optString("label"))
                (tap(id, 100 + index, module, action, open) ?: opening(id, 100 + index, open)).let { button.setOnClickPendingIntent(R.id.action_text, it) }
                views.addView(R.id.widget_actions, button)
            }
        }
        views.setOnClickPendingIntent(R.id.widget_root, opening(id, 0, open))
        return views
    }

    /** What a tap on a row or a button does: the module's function, or a screen; null for nothing of its own. */
    private fun tap(id: Int, slot: Int, module: String?, item: JSONObject, fallback: String?): PendingIntent? {
        val call = item.optString("call")
        if (module != null && functionName.matches(call)) {
            val run = Intent(App.instance, WidgetTap::class.java).setAction("app.axiko.WIDGET.$id.$slot")
                .putExtra("module", module).putExtra("fn", call)
                .putExtra("args", (item.optJSONArray("args") ?: JSONArray()).toString())
            return PendingIntent.getBroadcast(App.instance, 0, run, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val open = item.optString("open").ifBlank { fallback ?: return null }
        return opening(id, slot, open)
    }

    private fun opening(id: Int, slot: Int, path: String): PendingIntent = PendingIntent.getActivity(
        App.instance, 0,
        Intent(App.instance, MainActivity::class.java).setAction("app.axiko.OPEN.$id.$slot").putExtra("open", path),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun px(dp: Int): Int = (dp * App.instance.resources.displayMetrics.density).toInt()

    /** The widget's size in dp as the launcher tells it; a usual one before it is told. */
    private fun size(id: Int): Pair<Int, Int> {
        val app = App.instance
        val options = AppWidgetManager.getInstance(app).getAppWidgetOptions(id)
        val upright = app.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        val width = options.getInt(if (upright) AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
        val height = options.getInt(if (upright) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
        return (if (width > 0) width else 280) to (if (height > 0) height else 200)
    }

    /**
     * A picture from the workspace (`data/...`), made small enough to cross over to the launcher,
     * which cannot read the app's files itself; null when there is nothing to show.
     */
    private fun picture(path: String): Bitmap? {
        val file = Workspace.resolve(path)
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > PICTURE_PX) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /**
     * Redraws every widget, or only those of one module or note (`module`, `note:name`) — a
     * module calls this when its data changes.
     */
    fun refresh(source: String? = null) {
        val app = App.instance
        val ids = AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, BoardWidget::class.java))
        Engine.pool.execute {
            ids.filter { id ->
                val shown = App.prefs.getString("widget.$id", null)
                source == null || shown == source || shown?.substringBefore('#') == source
            }.forEach { draw(it) }
        }
    }

    // ---- live faces ---------------------------------------------------------------------------
    // A launcher takes pictures, not pages. A live widget is a page that stays open out of sight
    // and whose picture is taken anew every so often — only while somebody can see the home
    // screen, so that it costs the battery nothing the rest of the time:
    //   the screen is off                     no frames, the page is closed, nothing is scheduled
    //   the phone is locked, Axiko itself or
    //   another app is in front               no frames; the page is closed after a while
    //   the battery saver is on               a frame a minute, the page closed between frames
    //   a frame equal to the one shown        is not sent to the launcher
    // Which app is in front is known from the screen service or, where the owner allowed it, from
    // the usage records. With neither a widget keeps its pace for two minutes after a sign of the
    // owner at the home screen (the phone unlocked, Axiko left, a tap on a widget) and slows down
    // after that — unless the owner chose "always" in Settings.

    private class Live(val path: String, val width: Int, val height: Int, val every: Long) {
        /** The frame the launcher has. */
        var shown: Bitmap? = null

        /** Since when nobody could see the widget; 0 while it is in sight. */
        var unseen = 0L
    }

    private enum class Sight { SEEN, RARE, HIDDEN, OFF }

    private val living = ConcurrentHashMap<Int, Live>()
    private val closed = ConcurrentHashMap.newKeySet<Int>()
    private val due = ConcurrentHashMap<Int, ScheduledFuture<*>>()
    private val clock = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "axiko-widgets").apply { isDaemon = true } }

    @Volatile
    private var fresh = SystemClock.elapsedRealtime()

    /** Live widgets as the owner set them in Settings: "off", "on" (frames are spared out of sight), "always". */
    var liveMode: String
        get() = App.prefs.getString(LIVE, "on")!!
        set(value) {
            require(value in setOf("off", "on", "always")) { "widget.live: off, on, always" }
            App.prefs.edit().putString(LIVE, value).apply()
            refresh()
        }

    /** The pause between frames the widget's content asks for (`live`: seconds, or true for one); 0 for a still one. */
    private fun liveMs(id: Int, content: JSONObject): Long {
        val asked = content.opt("live")
        val seconds = when (asked) {
            is Boolean -> if (asked) 1.0 else 0.0
            is Number -> asked.toDouble()
            else -> 0.0
        }
        if (seconds <= 0 || liveMode == "off") return 0
        if (!living.containsKey(id) && living.size >= LIVE_MAX) return 0
        return (seconds * 1000).toLong().coerceAtLeast(LIVE_MIN_MS)
    }

    private fun alive(id: Int, live: Live?) {
        if (live == null) {
            due.remove(id)?.cancel(false)
            if (living.remove(id) != null) WidgetFace.drop("widget:$id")
            closed.remove(id)
            return
        }
        if (living.put(id, live) == null) next(id, live.every)
    }

    private fun next(id: Int, delay: Long) {
        due.put(id, clock.schedule({ frame(id) }, delay, TimeUnit.MILLISECONDS))?.cancel(false)
    }

    /** A widget was taken off the home screen. */
    internal fun forget(id: Int) = alive(id, null)

    /**
     * Something changed in what the owner may be looking at (the screen went on or off, another
     * app came in front, Axiko left the screen): the live widgets look anew at once. [sign] — the
     * owner is likely at the home screen now.
     */
    fun wake(sign: Boolean = false) {
        if (living.isEmpty()) return
        if (sign) fresh = SystemClock.elapsedRealtime()
        living.keys.forEach { next(it, WAKE_MS) }
    }

    private var homeApp: String? = null
    private var homeAt = 0L

    /** The launcher the owner uses; null where there is no telling. */
    private fun home(): String? {
        val now = SystemClock.elapsedRealtime()
        if (homeAt == 0L || now - homeAt > 60_000) {
            homeAt = now
            homeApp = runCatching {
                App.instance.packageManager
                    .resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName?.takeIf { it != "android" }
            }.getOrNull()
        }
        return homeApp
    }

    private var usageApp: String? = null
    private var usageAt = 0L

    /** The app in front; null where the phone does not tell (no screen service, no access to the usage records). */
    private fun front(home: String): String? {
        val app = App.instance
        ScreenService.instance?.let { service ->
            val heard = ScreenService.front.ifEmpty { return@let }
            if (heard == home) return heard
            // The last window heard of may have been a keyboard or something drawn over the home screen: the window in use settles it.
            val now = runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (now == home) ScreenService.front = home
            return ScreenService.front
        }
        val allowed = app.getSystemService(AppOpsManager::class.java)
            .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName) == AppOpsManager.MODE_ALLOWED
        if (!allowed) return null
        val now = System.currentTimeMillis()
        if (now - usageAt < 2_000) return usageApp
        val events = app.getSystemService(UsageStatsManager::class.java).queryEvents(if (usageAt == 0L) now - 6 * 3600_000L else usageAt, now)
        val event = UsageEvents.Event()
        while (events.getNextEvent(event)) {
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED && event.packageName != app.packageName) usageApp = event.packageName
        }
        usageAt = now
        return usageApp
    }

    /** Whether somebody can see the home screen now, as far as the phone tells. Called on the widgets' own thread. */
    private fun sight(): Sight {
        val app = App.instance
        val power = app.getSystemService(PowerManager::class.java)
        if (!power.isInteractive) return Sight.OFF
        if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked || MainActivity.shown) return Sight.HIDDEN
        val front = home()?.let { home -> runCatching { front(home) }.getOrNull()?.let { it == home } }
        if (front == false) return Sight.HIDDEN
        if (power.isPowerSaveMode) return Sight.RARE
        if (front == true || liveMode == "always" || SystemClock.elapsedRealtime() - fresh < FRESH_MS) return Sight.SEEN
        return Sight.RARE
    }

    private fun frame(id: Int) {
        val live = living[id] ?: return
        val app = App.instance
        var pause = live.every
        try {
            val sight = sight()
            if (sight == Sight.OFF || sight == Sight.HIDDEN) {
                val now = SystemClock.elapsedRealtime()
                if (live.unseen == 0L) live.unseen = now
                if ((sight == Sight.OFF || now - live.unseen >= LINGER_MS) && closed.add(id)) WidgetFace.drop("widget:$id")
                // With the screen off nothing is scheduled at all: wake() starts the widgets again.
                pause = if (sight == Sight.OFF) 0 else CHECK_MS
            } else {
                live.unseen = 0
                val face = WidgetFace.draw("widget:$id", live.path, live.width, live.height, CORNER_DP, keep = true, reload = closed.remove(id))
                if (face != null && living[id] === live && live.shown?.let { face.picture.sameAs(it) } != true) {
                    val views = RemoteViews(app.packageName, R.layout.widget_board)
                    views.setImageViewBitmap(R.id.widget_face, face.picture)
                    AppWidgetManager.getInstance(app).partiallyUpdateAppWidget(id, views)
                    live.shown = face.picture
                }
                if (sight == Sight.RARE && live.every < RARE_MS) {
                    // Between frames this far apart an open page would only go on working unseen.
                    pause = RARE_MS
                    if (closed.add(id)) WidgetFace.drop("widget:$id")
                }
            }
        } catch (error: Throwable) {
            Engine.host.log("error", "Живой виджет: " + Engine.describe(error))
        }
        if (pause > 0 && living[id] != null) next(id, pause) else due.remove(id)
    }

    // ---- placing ------------------------------------------------------------------------------

    /**
     * Asks the launcher to place a widget for [source]: the owner sees the launcher's own
     * "add to the home screen" and has nothing to look for in its list of widgets. False when
     * the launcher cannot do that. Call off the main thread.
     */
    fun pin(source: String): Boolean {
        val app = App.instance
        val manager = AppWidgetManager.getInstance(app)
        if (!manager.isRequestPinAppWidgetSupported) return false
        if (sources().none { it.id == source }) throw IllegalArgumentException("Нет такого виджета: $source")
        // The launcher adds the id of the widget it has placed, so the intent must stay open to that.
        val placed = PendingIntent.getBroadcast(
            app, source.hashCode(),
            Intent(app, WidgetTap::class.java).setAction(WidgetTap.PLACED).putExtra("source", source),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val preview = Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, views(0, source)) }
        return manager.requestPinAppWidget(ComponentName(app, BoardWidget::class.java), preview, placed)
    }

    /** A widget's row or button asked for a module's function: it runs, and the module's widgets are drawn anew. */
    internal fun pressed(intent: Intent) {
        val module = intent.getStringExtra("module").orEmpty()
        val fn = intent.getStringExtra("fn").orEmpty()
        if (!moduleId.matches(module) || !functionName.matches(fn)) return
        try {
            Engine.rpc("modules/$module/main.js", fn, intent.getStringExtra("args") ?: "[]")
        } catch (error: Throwable) {
            Engine.host.log("error", "Виджет $module.$fn: " + Engine.describe(error))
        }
        val app = App.instance
        AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, BoardWidget::class.java))
            .filter { App.prefs.getString("widget.$it", null)?.substringBefore('#') == module }
            .forEach { draw(it) }
        wake(sign = true)
    }
}

/** Taps on a widget's rows and buttons, and the launcher's word that a widget asked for was placed. */
class WidgetTap : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        EngineService.start(context)
        val pending = goAsync()
        Engine.pool.execute {
            try {
                if (intent.action == PLACED) {
                    val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                    val source = intent.getStringExtra("source")
                    if (id != AppWidgetManager.INVALID_APPWIDGET_ID && source != null) {
                        App.prefs.edit().putString("widget.$id", source).commit()
                        Widgets.draw(id)
                    }
                } else {
                    Widgets.pressed(intent)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val PLACED = "app.axiko.WIDGET.PLACED"
    }
}

/** Shown when a widget is placed: what it should show. */
class WidgetChoice : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        val sources = Widgets.sources()
        if (sources.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("Пока ни один модуль не умеет показывать себя в виджете. Попросите Axiko: «сделай виджет для заметок».")
                .setPositiveButton(I18n.t("Понятно"), null)
                .setOnDismissListener { finish() }
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(I18n.t("Что показывать"))
            .setItems(sources.map { it.title }.toTypedArray()) { _, which ->
                App.prefs.edit().putString("widget.$id", sources[which].id).commit()
                Engine.pool.execute { Widgets.draw(id) }
                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                finish()
            }
            .setOnCancelListener { finish() }
            .show()
    }
}
