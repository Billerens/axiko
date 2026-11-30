package app.axiko.sense

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import app.axiko.App
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Where the phone is, from the framework's own providers (no Play Services). */
object Locate {
    /**
     * A fix no older than `maxAge` seconds, or a new one within `timeout` seconds. `precise: false`
     * leaves the satellites out. The call blocks: scripts run each call on a thread of its own.
     */
    fun get(options: JSONObject?): JSONObject {
        val maxAge = (options?.optDouble("maxAge", 60.0) ?: 60.0).coerceAtLeast(0.0)
        val timeout = (options?.optDouble("timeout", 20.0) ?: 20.0).coerceIn(1.0, 120.0)
        val precise = options?.optBoolean("precise", true) ?: true
        val manager = checked()
        val known = newest(manager)
        if (known != null && ageSeconds(known) <= maxAge) return describe(known)

        val providers = providers(manager, precise && Senses.granted(Manifest.permission.ACCESS_FINE_LOCATION))
        if (providers.isEmpty()) throw IllegalStateException("Определение местоположения выключено.")
        val end = SystemClock.elapsedRealtime() + (timeout * 1000).toLong()
        providers.forEachIndexed { index, provider ->
            val budget = (end - SystemClock.elapsedRealtime()) / (providers.size - index)
            if (budget <= 0) return@forEachIndexed
            val fix = current(manager, provider, budget)
            if (fix != null) return describe(fix)
        }
        throw IllegalStateException("Не удалось определить местоположение.")
    }

    /** The newest fix the phone has, however old; null when there is none. */
    fun last(): JSONObject? = newest(checked())?.let(::describe)

    private fun checked(): LocationManager {
        if (!Senses.granted(Manifest.permission.ACCESS_FINE_LOCATION) && !Senses.granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            throw IllegalStateException("Нет разрешения на геолокацию.")
        }
        return App.instance.getSystemService(LocationManager::class.java)
    }

    /** Providers to try, best first: the fused one where the system has it, then satellites or the network. */
    private fun providers(manager: LocationManager, precise: Boolean): List<String> {
        val order = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) order.add(LocationManager.FUSED_PROVIDER)
        if (precise) order.add(LocationManager.GPS_PROVIDER)
        order.add(LocationManager.NETWORK_PROVIDER)
        return order.filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
    }

    private fun newest(manager: LocationManager): Location? {
        val all = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) all.add(LocationManager.FUSED_PROVIDER)
        all.add(LocationManager.GPS_PROVIDER)
        all.add(LocationManager.NETWORK_PROVIDER)
        all.add(LocationManager.PASSIVE_PROVIDER)
        return all.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.elapsedRealtimeNanos }
    }

    private fun current(manager: LocationManager, provider: String, millis: Long): Location? {
        val box = LinkedBlockingQueue<List<Location?>>()
        val cancel = CancellationSignal()
        try {
            manager.getCurrentLocation(provider, cancel, { it.run() }) { box.offer(listOf(it)) }
        } catch (_: SecurityException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val fix = box.poll(millis, TimeUnit.MILLISECONDS)?.firstOrNull()
        cancel.cancel()
        return fix
    }

    private fun ageSeconds(location: Location): Double =
        (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1e9

    private fun describe(location: Location): JSONObject = JSONObject()
        .put("lat", location.latitude)
        .put("lon", location.longitude)
        .put("accuracy", if (location.hasAccuracy()) location.accuracy.toDouble() else JSONObject.NULL)
        .put("altitude", if (location.hasAltitude()) location.altitude else JSONObject.NULL)
        .put("speed", if (location.hasSpeed()) location.speed.toDouble() else JSONObject.NULL)
        .put("time", location.time)
        .put("provider", location.provider.orEmpty())
}
