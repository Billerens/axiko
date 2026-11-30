package app.axiko.sense

import android.content.pm.PackageManager
import app.axiko.App
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** The shell calls for the phone's place, calendar, NFC and Bluetooth LE (Native hands them over here). */
object Senses {
    fun call(method: String, args: JSONArray): Any? = when (method) {
        "location.get" -> Locate.get(args.optJSONObject(0))
        "location.last" -> Locate.last() ?: JSONObject.NULL
        "places.list" -> Places.list()
        "places.set" -> Places.set(text(args, 0) ?: throw IllegalArgumentException("Не указан id места."), args.optJSONObject(1) ?: JSONObject())
        "places.remove" -> Places.remove(text(args, 0) ?: throw IllegalArgumentException("Не указан id места."))
        "places.status" -> Places.status()
        "calendar.upcoming" -> CalendarWatch.upcoming(if (args.isNull(0)) 24.0 else args.optDouble(0, 24.0))
        "nfc.read" -> Nfc.read(seconds(args, 0, 20.0))
        "nfc.any" -> Nfc.any(if (args.isNull(0)) null else args.getBoolean(0))
        "nfc.write" -> Nfc.write(args.optJSONObject(0) ?: throw IllegalArgumentException("Что записать: { text }, { uri } или { tag }."), seconds(args, 1, 20.0))
        "ble.scan" -> Ble.scan(args.optJSONObject(0))
        "ble.connect" -> Ble.connect(address(args), seconds(args, 1, 15.0))
        "ble.read" -> Ble.read(address(args), part(args, 1), part(args, 2))
        "ble.write" -> Ble.write(address(args), part(args, 1), part(args, 2), args.opt(3))
        "ble.subscribe" -> Ble.subscribe(address(args), part(args, 1), part(args, 2), true)
        "ble.unsubscribe" -> Ble.subscribe(address(args), part(args, 1), part(args, 2), false)
        "ble.disconnect" -> Ble.disconnect(address(args))
        "ble.connected" -> Ble.connected()
        else -> throw IllegalArgumentException("Неизвестный вызов $method")
    }

    fun granted(permission: String): Boolean =
        App.instance.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** A wait given in seconds by the script, kept within sane bounds. */
    private fun seconds(args: JSONArray, index: Int, fallback: Double): Double =
        (if (args.isNull(index)) fallback else args.optDouble(index, fallback)).coerceIn(1.0, 120.0)

    private fun text(args: JSONArray, index: Int): String? =
        if (args.isNull(index)) null else args.optString(index).takeIf { it.isNotBlank() }

    private fun address(args: JSONArray): String =
        text(args, 0)?.uppercase(Locale.ROOT) ?: throw IllegalArgumentException("Не указан адрес устройства.")

    private fun part(args: JSONArray, index: Int): String =
        text(args, index) ?: throw IllegalArgumentException("Не указаны служба и характеристика.")
}
