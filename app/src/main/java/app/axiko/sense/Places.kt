package app.axiko.sense

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import app.axiko.App
import app.axiko.core.Engine
import app.axiko.core.EngineService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Named places the phone tells scripts about when it comes or goes:
 *   on('place', e => e.id, e.title, e.inside, e.lat, e.lon, e.radius)
 * The system watches the circles (proximity alerts), so nothing runs between crossings. The places
 * are kept in the app's settings and armed again whenever the app starts, which includes the phone's boot.
 */
object Places {
    private const val KEY = "places"
    private const val MIN_RADIUS = 50.0
    private const val DEFAULT_RADIUS = 150.0

    @Synchronized
    fun list(): JSONArray = JSONArray(App.prefs.getString(KEY, "[]") ?: "[]")

    /** Saves the place (a new id adds one) and watches it from now on. */
    @Synchronized
    fun set(id: String, spec: JSONObject): JSONObject {
        if (!Senses.granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            throw IllegalStateException("Нужно разрешение на точную геолокацию.")
        }
        val lat = spec.optDouble("lat", Double.NaN)
        val lon = spec.optDouble("lon", Double.NaN)
        if (lat.isNaN() || lon.isNaN() || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            throw IllegalArgumentException("Нужны координаты: lat от -90 до 90 и lon от -180 до 180.")
        }
        val radius = spec.optDouble("radius", DEFAULT_RADIUS).let { if (it.isNaN()) DEFAULT_RADIUS else it }.coerceIn(MIN_RADIUS, 100000.0)
        val place = JSONObject()
            .put("id", id)
            .put("title", spec.optString("title").ifBlank { id })
            .put("lat", lat)
            .put("lon", lon)
            .put("radius", radius)
        val all = list()
        val rest = JSONArray()
        for (i in 0 until all.length()) {
            val item = all.getJSONObject(i)
            if (item.optString("id") == id) {
                // Standing on a moved circle says nothing about the old one: forget what was known.
                val same = item.optDouble("lat") == lat && item.optDouble("lon") == lon && item.optDouble("radius") == radius
                if (same && item.has("inside")) place.put("inside", item.getBoolean("inside"))
                unwatch(id)
            } else {
                rest.put(item)
            }
        }
        rest.put(place)
        App.prefs.edit().putString(KEY, rest.toString()).apply()
        watch(place)
        return place
    }

    @Synchronized
    fun remove(id: String): Boolean {
        val all = list()
        val rest = JSONArray()
        var found = false
        for (i in 0 until all.length()) {
            val item = all.getJSONObject(i)
            if (item.optString("id") == id) found = true else rest.put(item)
        }
        if (!found) return false
        unwatch(id)
        App.prefs.edit().putString(KEY, rest.toString()).apply()
        return true
    }

    /** Which of the permissions the places need are granted. */
    fun status(): JSONObject = JSONObject()
        .put("fine", Senses.granted(Manifest.permission.ACCESS_FINE_LOCATION))
        .put("background", Senses.granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    /** Watches every saved place again: the system forgets its alerts when the phone restarts. */
    @Synchronized
    fun arm() {
        val all = list()
        for (i in 0 until all.length()) watch(all.getJSONObject(i))
    }

    private fun intent(id: String): Intent =
        Intent(App.instance, Receiver::class.java).setData(Uri.fromParts("axiko-place", id, null))

    // The system adds the crossing's direction to the intent, so the pending intent has to be mutable.
    private fun pending(id: String): PendingIntent =
        PendingIntent.getBroadcast(App.instance, id.hashCode(), intent(id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun watch(place: JSONObject) {
        if (!Senses.granted(Manifest.permission.ACCESS_FINE_LOCATION)) return
        runCatching {
            App.instance.getSystemService(LocationManager::class.java).addProximityAlert(
                place.getDouble("lat"), place.getDouble("lon"), place.getDouble("radius").toFloat(), -1L, pending(place.getString("id")),
            )
        }.onFailure { Engine.host.log("error", "Место ${place.optString("id")}: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun unwatch(id: String) {
        runCatching { App.instance.getSystemService(LocationManager::class.java).removeProximityAlert(pending(id)) }
    }

    /** The phone crossed the circle of a place. */
    @Synchronized
    private fun crossed(id: String, entering: Boolean) {
        val all = list()
        for (i in 0 until all.length()) {
            val place = all.getJSONObject(i)
            if (place.optString("id") != id) continue
            // The system reports "inside" again whenever a place is armed while the phone stands in it.
            if (place.has("inside") && place.getBoolean("inside") == entering) return
            place.put("inside", entering)
            App.prefs.edit().putString(KEY, all.toString()).apply()
            Engine.fire(
                "place",
                JSONObject().put("id", id).put("title", place.optString("title")).put("inside", entering)
                    .put("lat", place.optDouble("lat")).put("lon", place.optDouble("lon")).put("radius", place.optDouble("radius")),
            )
            return
        }
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.data?.schemeSpecificPart ?: return
            val entering = intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, true)
            EngineService.start(context)
            Engine.pool.execute { crossed(id, entering) }
        }
    }
}
