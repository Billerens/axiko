package app.axiko.sense

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import app.axiko.App
import app.axiko.core.Engine
import app.axiko.core.EngineService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Events of the phone's calendar, passed on to scripts at the minute they begin:
 *   on('calendar', e => e.title, e.begin, e.end, e.location, e.calendar)
 * One alarm is kept for the nearest event; when it rings the events that have begun are fired and
 * the next one is planned. All-day events are left out.
 */
object CalendarWatch {
    private const val FIRED = "calendar.fired"
    private const val PLANNED = "calendar.planned"

    /** An alarm may ring a little before its time. */
    private const val EARLY = 30_000L
    private const val HORIZON = 7 * 24 * 3_600_000L

    private val columns = arrayOf(
        CalendarContract.Instances.EVENT_ID,
        CalendarContract.Instances.TITLE,
        CalendarContract.Instances.BEGIN,
        CalendarContract.Instances.END,
        CalendarContract.Instances.ALL_DAY,
        CalendarContract.Instances.EVENT_LOCATION,
        CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
    )

    private var observing = false
    private val handler = Handler(Looper.getMainLooper())
    private val replan = Runnable { Engine.pool.execute { plan() } }

    private fun allowed() = Senses.granted(Manifest.permission.READ_CALENDAR)

    /** Plans the next alarm and follows changes of the calendar while the process lives. Safe to call again. */
    @Synchronized
    fun start() {
        if (!allowed()) return
        if (!observing) {
            observing = true
            App.instance.contentResolver.registerContentObserver(
                CalendarContract.CONTENT_URI, true,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        // A sync touches many rows at once: plan after it has settled.
                        handler.removeCallbacks(replan)
                        handler.postDelayed(replan, 2000)
                    }
                },
            )
        }
        Engine.pool.execute { plan() }
    }

    /** Events beginning within the next `hours` hours, by their beginning. */
    fun upcoming(hours: Double): JSONArray {
        if (!allowed()) throw IllegalStateException("Нет разрешения на чтение календаря.")
        start()
        val now = System.currentTimeMillis()
        val span = (hours.takeIf { it > 0 } ?: 24.0).coerceAtMost(24.0 * 366)
        return JSONArray().apply { instances(now, now + (span * 3_600_000).toLong()).forEach { put(it) } }
    }

    /** Instances that begin in [from, to), not all-day, earliest first. */
    private fun instances(from: Long, to: Long): List<JSONObject> {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .also { ContentUris.appendId(it, from) }
            .also { ContentUris.appendId(it, to) }
            .build()
        val found = ArrayList<JSONObject>()
        runCatching {
            App.instance.contentResolver.query(uri, columns, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    val begin = cursor.getLong(2)
                    if (cursor.getInt(4) != 0 || begin < from || begin >= to) continue
                    found.add(
                        JSONObject().put("id", cursor.getLong(0).toString()).put("title", cursor.getString(1).orEmpty())
                            .put("begin", begin).put("end", cursor.getLong(3)).put("allDay", false)
                            .put("location", cursor.getString(5).orEmpty()).put("calendar", cursor.getString(6).orEmpty()),
                    )
                }
            }
        }
        return found.sortedBy { it.getLong("begin") }
    }

    private fun pending(): PendingIntent = PendingIntent.getBroadcast(
        App.instance, 0, Intent(App.instance, Receiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Sets the alarm for the nearest beginning after `after`, or clears it when there is none. */
    private fun plan(after: Long = System.currentTimeMillis()) {
        if (!allowed()) return
        val alarms = App.instance.getSystemService(AlarmManager::class.java)
        val next = instances(after + 1, after + HORIZON).firstOrNull()?.getLong("begin")
        if (next == null) {
            App.prefs.edit().remove(PLANNED).apply()
            alarms.cancel(pending())
            return
        }
        App.prefs.edit().putLong(PLANNED, next).apply()
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        runCatching {
            if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending())
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending())
        }.onFailure { runCatching { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending()) } }
    }

    /**
     * The alarm rang: every event that has begun since the moment it was set for is fired, then
     * the next one is planned. A phone that sleeps may ring minutes late, and what began in those
     * minutes is still told — once (the beginning of the last one told is remembered).
     */
    private fun rang() {
        if (!allowed()) return
        val now = System.currentTimeMillis()
        val planned = App.prefs.getLong(PLANNED, 0)
        val told = App.prefs.getLong(FIRED, 0)
        if (planned > 0) {
            val due = instances(maxOf(planned, told + 1), now + EARLY)
            if (due.isNotEmpty()) {
                App.prefs.edit().putLong(FIRED, due.last().getLong("begin")).apply()
                due.forEach { Engine.fire("calendar", it) }
            }
        }
        plan(maxOf(now, App.prefs.getLong(FIRED, 0)))
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            EngineService.start(context)
            Engine.pool.execute { rang() }
        }
    }
}
