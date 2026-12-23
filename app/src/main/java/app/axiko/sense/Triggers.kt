package app.axiko.sense

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.bluetooth.BluetoothDevice
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Telephony
import android.telephony.TelephonyManager
import app.axiko.App
import app.axiko.core.Engine
import app.axiko.update.AppUpdates
import org.json.JSONObject

/**
 * Things that happen to the phone, passed on to scripts as events:
 *   on('power', e => e.charging)            the charger was plugged in or out
 *   on('screen', e => e.state)              'on', 'off', 'unlocked'
 *   on('network', e => e.online, e.wifi)    the connection came, went or changed
 *   on('sms', e => e.from, e.text)          a text message arrived
 *   on('call', e => e.state, e.number)      'ringing', 'offhook', 'idle'
 *   on('headset', e => e.plugged)           wired headphones
 *   on('bluetooth', e => e.connected, e.name, e.address)   a device linked or dropped (the name needs the Bluetooth permission)
 *   on('battery', e => e.level, e.charging, e.low)         the level changed, or the phone says it is low
 * Places, calendar, NFC and Bluetooth LE have their own files: Places, CalendarWatch, NfcTag, Ble.
 * Nothing is delivered until some script subscribes (see Engine.fire).
 */
object Triggers {
    fun start(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_HEADSET_PLUG)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        }
        // The battery is sticky: what it says now is the starting point, not a change.
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { lastBattery = level(it) }
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = handle(intent)
            },
            filter,
            Context.RECEIVER_EXPORTED,
        )

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    AppUpdates.get(context).networkChanged(network, capabilities)
                    val wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    if (wifi != lastWifi || !lastOnline) {
                        lastWifi = wifi
                        lastOnline = true
                        Engine.fire("network", JSONObject().put("online", true).put("wifi", wifi))
                    }
                }

                override fun onLost(network: Network) {
                    AppUpdates.get(context).networkChanged(network, null)
                    lastOnline = false
                    Engine.fire("network", JSONObject().put("online", false).put("wifi", false))
                }
            })
        }
    }

    private var lastOnline = false
    private var lastWifi: Boolean? = null
    private var lastBattery = -1
    private var lastLow = false

    private fun level(intent: Intent): Int {
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        return intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / scale
    }

    /** Fires `battery` when the level or the low flag differs from what scripts were last told. */
    private fun battery(intent: Intent, low: Boolean?) {
        val level = level(intent).takeIf { it >= 0 } ?: return
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val flag = low ?: lastLow
        // Voltage and temperature make the system repeat the broadcast; only a change is news.
        if (level == lastBattery && flag == lastLow) return
        lastBattery = level
        lastLow = flag
        Engine.fire("battery", JSONObject().put("level", level).put("charging", charging).put("low", flag))
    }

    private fun device(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private fun link(intent: Intent, connected: Boolean) {
        val device = device(intent) ?: return
        val name = try { device.name.orEmpty() } catch (_: SecurityException) { "" }
        Engine.fire("bluetooth", JSONObject().put("connected", connected).put("name", name).put("address", device.address.orEmpty()))
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> Engine.fire("power", JSONObject().put("charging", true))
            Intent.ACTION_POWER_DISCONNECTED -> Engine.fire("power", JSONObject().put("charging", false))
            Intent.ACTION_SCREEN_ON -> {
                Widgets.wake(sign = true)
                Engine.fire("screen", JSONObject().put("state", "on"))
            }
            Intent.ACTION_SCREEN_OFF -> {
                Widgets.wake()
                Engine.fire("screen", JSONObject().put("state", "off"))
            }
            Intent.ACTION_USER_PRESENT -> {
                Widgets.wake(sign = true)
                Engine.fire("screen", JSONObject().put("state", "unlocked"))
            }
            Intent.ACTION_HEADSET_PLUG -> Engine.fire("headset", JSONObject().put("plugged", intent.getIntExtra("state", 0) == 1))
            BluetoothDevice.ACTION_ACL_CONNECTED -> link(intent, true)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> link(intent, false)
            Intent.ACTION_BATTERY_CHANGED -> battery(intent, null)
            // These two carry no numbers: the level is read from the sticky broadcast.
            Intent.ACTION_BATTERY_LOW -> App.instance.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { battery(it, true) }
            Intent.ACTION_BATTERY_OKAY -> App.instance.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { battery(it, false) }
            Telephony.Sms.Intents.SMS_RECEIVED_ACTION -> {
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty()
                if (parts.isNotEmpty()) {
                    Engine.fire(
                        "sms",
                        JSONObject().put("from", parts[0].originatingAddress.orEmpty())
                            .put("text", parts.joinToString("") { it.messageBody.orEmpty() }),
                    )
                }
            }
            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> Engine.fire(
                "call",
                JSONObject().put("state", intent.getStringExtra(TelephonyManager.EXTRA_STATE).orEmpty().lowercase())
                    .put("number", intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()),
            )
        }
    }
}
