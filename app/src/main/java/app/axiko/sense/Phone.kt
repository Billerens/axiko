package app.axiko.sense

import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.telephony.TelephonyManager
import android.widget.Toast
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.R
import app.axiko.core.I18n
import app.axiko.core.Pages
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The phone as a panel in the browser shows it: battery, network, storage, sound, sensors — and
 * the few things done to it from a distance: its volume, the flashlight, ringing to be found,
 * a text or a link sent over, the clipboard both ways.
 *
 * Nothing here runs unless somebody looks. A page asks [watch] every few seconds while it is on
 * screen; changes then come to it as the events `phone` (the state) and `phone.sensors` (the
 * readings, once a second). A page that stopped asking is forgotten ([Leases]) and the sensors
 * and receivers are let go.
 */
object Phone {
    private const val STATE = "state"
    private const val SENSOR = "sensor:"
    private const val TICK = 1_000L

    /** The state is sent anew this often while watched, whatever happened: not every change is announced. */
    private const val REFRESH = 10_000L
    private const val CHANNEL_FIND = "axiko-find"
    private const val CHANNEL_SEND = "axiko-send"
    private const val FIND_ID = "phone-find"
    private const val ACTION_FOUND = "app.axiko.phone.FOUND"
    private const val ACTION_COPY = "app.axiko.phone.COPY"
    private val LINK = Regex("^(https?://|tel:|mailto:|geo:)\\S+$", RegexOption.IGNORE_CASE)

    private val app get() = App.instance
    private val main = Handler(Looper.getMainLooper())
    private val leases = Leases()

    /** Whether some page is looking at the phone right now. */
    val watched: Boolean get() = leases.wanted(STATE)

    // ---- the state ----------------------------------------------------------------------------

    fun status(): JSONObject = JSONObject()
        .put("time", System.currentTimeMillis())
        .put("battery", battery())
        .put("network", network())
        .put("storage", storage())
        .put("memory", memory())
        .put("sound", sound())
        .put("screen", screen())
        .put("device", device())
        .put("torch", JSONObject().put("has", torchId() != null).put("on", torchOn))
        .put("ringing", ringing)
        .put("notices", Notices.on)
        .put("call", runCatching { Messages.call() }.getOrNull() ?: JSONObject.NULL)

    private fun battery(): JSONObject {
        val out = JSONObject()
        app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { sticky ->
            val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            if (level >= 0) out.put("level", level * 100 / scale)
            out.put(
                "state",
                when (sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                    BatteryManager.BATTERY_STATUS_FULL -> "full"
                    BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "idle"
                    else -> "unknown"
                },
            )
            out.put(
                "plug",
                when (sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
                    BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                    BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                    BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                    8 -> "dock"
                    else -> JSONObject.NULL
                },
            )
            sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
                ?.let { out.put("temperature", it / 10.0) }
            sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0).takeIf { it > 0 }?.let { out.put("voltage", it / 1000.0) }
            out.put(
                "health",
                when (sticky.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
                    BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                    BatteryManager.BATTERY_HEALTH_OVERHEAT -> "hot"
                    BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                    BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                    BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "overvoltage"
                    BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
                    else -> JSONObject.NULL
                },
            )
        }
        val manager = app.getSystemService(BatteryManager::class.java)
        // The current is left out: phones disagree about its unit and its sign.
        runCatching { manager.computeChargeTimeRemaining() }.getOrNull()?.takeIf { it > 0 }?.let { out.put("fullIn", it) }
        out.put("saver", app.getSystemService(PowerManager::class.java).isPowerSaveMode)
        return out
    }

    private fun network(): JSONObject {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val active = connectivity.activeNetwork
        val capabilities = active?.let { connectivity.getNetworkCapabilities(it) }
        val out = JSONObject()
            .put("online", capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put(
                "kind",
                when {
                    capabilities == null -> "none"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                    else -> "other"
                },
            )
            .put("vpn", capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
            .put("metered", connectivity.isActiveNetworkMetered)
            .put("airplane", Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1)
        capabilities?.let {
            if (it.linkDownstreamBandwidthKbps > 0) out.put("down", it.linkDownstreamBandwidthKbps)
            if (it.linkUpstreamBandwidthKbps > 0) out.put("up", it.linkUpstreamBandwidthKbps)
        }
        val addresses = active?.let { connectivity.getLinkProperties(it) }?.linkAddresses.orEmpty()
            .mapNotNull { (it.address as? Inet4Address)?.hostAddress }
        out.put("addresses", JSONArray(addresses))
        out.put("wifi", wifi())
        cell()?.let { out.put("cell", it) }
        return out
    }

    private fun wifi(): JSONObject {
        val manager = app.getSystemService(WifiManager::class.java)
        val out = JSONObject().put("on", manager.isWifiEnabled)
        @Suppress("DEPRECATION")
        val info = runCatching { manager.connectionInfo }.getOrNull()
        val connected = info != null && info.supplicantState == SupplicantState.COMPLETED
        out.put("connected", connected)
        if (info == null || !connected) return out
        // The name is given only to an app with the location permission; without it the rest still is.
        info.ssid?.trim('"')?.takeIf { it.isNotBlank() && it != WifiManager.UNKNOWN_SSID }?.let { out.put("name", it) }
        out.put("rssi", info.rssi)
        out.put("level", manager.calculateSignalLevel(info.rssi)).put("levels", manager.maxSignalLevel)
        if (info.linkSpeed > 0) out.put("speed", info.linkSpeed)
        if (info.frequency > 0) out.put("frequency", info.frequency)
        return out
    }

    private fun cell(): JSONObject? {
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return null
        val telephony = app.getSystemService(TelephonyManager::class.java) ?: return null
        val out = JSONObject().put("sim", telephony.simState == TelephonyManager.SIM_STATE_READY)
        telephony.networkOperatorName?.takeIf { it.isNotBlank() }?.let { out.put("operator", it) }
        runCatching { telephony.signalStrength?.level }.getOrNull()?.let { out.put("level", it).put("levels", 4) }
        // Needs the permission to read the phone's state; without it the generation is simply not shown.
        runCatching { generation(telephony.dataNetworkType) }.getOrNull()?.let { out.put("type", it) }
        out.put("roaming", telephony.isNetworkRoaming)
        runCatching { telephony.isDataEnabled }.getOrNull()?.let { out.put("data", it) }
        return out
    }

    private fun generation(type: Int): String? = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "Wi-Fi"
        TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A, TelephonyManager.NETWORK_TYPE_EVDO_B, TelephonyManager.NETWORK_TYPE_EHRPD,
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
        TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_1xRTT, TelephonyManager.NETWORK_TYPE_GSM -> "2G"
        else -> null
    }

    private fun storage(): JSONObject {
        val stat = StatFs(Environment.getDataDirectory().path)
        return JSONObject().put("total", stat.totalBytes).put("free", stat.availableBytes)
    }

    private fun memory(): JSONObject {
        val info = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return JSONObject().put("total", info.totalMem).put("free", info.availMem).put("low", info.lowMemory)
    }

    private val STREAMS = linkedMapOf(
        "media" to AudioManager.STREAM_MUSIC,
        "ring" to AudioManager.STREAM_RING,
        "notification" to AudioManager.STREAM_NOTIFICATION,
        "alarm" to AudioManager.STREAM_ALARM,
        "call" to AudioManager.STREAM_VOICE_CALL,
    )

    fun sound(): JSONObject {
        val audio = app.getSystemService(AudioManager::class.java)
        val streams = JSONObject()
        STREAMS.forEach { (name, code) ->
            streams.put(
                name,
                JSONObject().put("value", audio.getStreamVolume(code)).put("min", audio.getStreamMinVolume(code))
                    .put("max", audio.getStreamMaxVolume(code)),
            )
        }
        return JSONObject().put("streams", streams)
            .put(
                "ringer",
                when (audio.ringerMode) {
                    AudioManager.RINGER_MODE_SILENT -> "silent"
                    AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                    else -> "normal"
                },
            )
            .put("playing", audio.isMusicActive)
            .put("dnd", Dnd.get())
    }

    private fun screen(): JSONObject = JSONObject()
        .put("on", app.getSystemService(PowerManager::class.java).isInteractive)
        .put("locked", app.getSystemService(KeyguardManager::class.java).isKeyguardLocked)

    private fun device(): JSONObject = JSONObject()
        .put("maker", Build.MANUFACTURER).put("model", Build.MODEL)
        .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        .put("uptime", SystemClock.elapsedRealtime())

    // ---- watching: changes and sensors, only while somebody looks ---------------------------

    /** The sensors a panel can show, by the names pages use. */
    private val SENSORS = linkedMapOf(
        "light" to Sensor.TYPE_LIGHT,
        "pressure" to Sensor.TYPE_PRESSURE,
        "proximity" to Sensor.TYPE_PROXIMITY,
        "temperature" to Sensor.TYPE_AMBIENT_TEMPERATURE,
        "humidity" to Sensor.TYPE_RELATIVE_HUMIDITY,
        "hinge" to Sensor.TYPE_HINGE_ANGLE,
        "steps" to Sensor.TYPE_STEP_COUNTER,
        "compass" to Sensor.TYPE_ROTATION_VECTOR,
        "accelerometer" to Sensor.TYPE_ACCELEROMETER,
        "gyroscope" to Sensor.TYPE_GYROSCOPE,
        "magnet" to Sensor.TYPE_MAGNETIC_FIELD,
    )

    /** How many numbers of a reading mean something. */
    private val AXES = mapOf("accelerometer" to 3, "gyroscope" to 3, "magnet" to 3)

    private class Reading(val sensor: Sensor) : SensorEventListener {
        @Volatile
        var values: FloatArray? = null

        override fun onSensorChanged(event: SensorEvent) {
            values = event.values.clone()
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private val listening = HashMap<String, Reading>()
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var receiver: BroadcastReceiver? = null
    private var netWatch: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var dirty = false
    private var sentAt = 0L
    private var batterySign = ""

    private val sensors: SensorManager get() = app.getSystemService(SensorManager::class.java)

    private fun stepsAllowed(): Boolean =
        app.checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    /** `[{id, name, locked?}]` — what this phone has; `locked` needs a permission the owner has not given. */
    fun sensorList(): JSONArray = JSONArray().apply {
        SENSORS.forEach { (id, type) ->
            val sensor = sensors.getDefaultSensor(type) ?: return@forEach
            val item = JSONObject().put("id", id).put("name", sensor.name)
            if (id == "steps" && !stepsAllowed()) item.put("locked", true)
            put(item)
        }
    }

    /**
     * A page says it is looking: `{seconds, sensors: [ids]}`. Returns the state, the sensors
     * the phone has and their latest readings; until the time is up the page also gets the
     * events. Asking again before that keeps it going.
     */
    @Synchronized
    fun watch(options: JSONObject?): JSONObject {
        val ms = (options?.optInt("seconds", 20) ?: 20).coerceIn(5, 120) * 1000L
        leases.renew(STATE, ms)
        val wanted = options?.optJSONArray("sensors") ?: JSONArray()
        for (index in 0 until wanted.length()) {
            val id = wanted.optString(index)
            if (id in SENSORS) leases.renew(SENSOR + id, ms)
        }
        start()
        listen(leases.alive())
        return status().put("sensors", sensorList()).put("values", readings())
    }

    private fun start() {
        if (thread != null) return
        val made = HandlerThread("phone-watch").apply { start() }
        thread = made
        val handler = Handler(made.looper)
        worker = handler
        val heard = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                    Messages.heard(intent)
                    dirty = true
                    return
                }
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                    // Voltage makes the system repeat this every few seconds; only what a panel shows is news.
                    val sign = listOf(BatteryManager.EXTRA_LEVEL, BatteryManager.EXTRA_STATUS, BatteryManager.EXTRA_PLUGGED)
                        .joinToString("/") { intent.getIntExtra(it, -1).toString() }
                    if (sign == batterySign) return
                    batterySign = sign
                }
                dirty = true
            }
        }
        receiver = heard
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(WifiManager.RSSI_CHANGED_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        }
        app.registerReceiver(heard, filter, null, handler, Context.RECEIVER_EXPORTED)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                dirty = true
            }

            override fun onLost(network: Network) {
                dirty = true
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                dirty = true
            }
        }
        runCatching { app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback, handler) }
            .onSuccess { netWatch = callback }
        sentAt = SystemClock.elapsedRealtime()
        handler.postDelayed(ticker, TICK)
    }

    private val ticker = Runnable { tick() }

    private fun tick() {
        val handler = synchronized(this) {
            val alive = leases.alive()
            if (alive.isEmpty()) {
                stop()
                null
            } else {
                listen(alive)
                worker
            }
        } ?: return
        val values = readings()
        if (values.length() > 0) Pages.broadcast("phone.sensors", values.toString())
        val now = SystemClock.elapsedRealtime()
        if (dirty || now - sentAt >= REFRESH) {
            dirty = false
            sentAt = now
            runCatching { status() }.onSuccess { Pages.broadcast("phone", it.toString()) }
        }
        handler.postDelayed(ticker, TICK)
    }

    private fun stop() {
        listening.values.forEach { sensors.unregisterListener(it) }
        listening.clear()
        receiver?.let { runCatching { app.unregisterReceiver(it) } }
        receiver = null
        netWatch?.let { runCatching { app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        netWatch = null
        thread?.quitSafely()
        thread = null
        worker = null
    }

    /** Listens to exactly the sensors somebody still wants. */
    private fun listen(alive: Set<String>) {
        val wanted = alive.filter { it.startsWith(SENSOR) }.map { it.removePrefix(SENSOR) }.toSet()
        listening.keys.filter { it !in wanted }.forEach { id -> listening.remove(id)?.let { sensors.unregisterListener(it) } }
        wanted.filter { it !in listening }.forEach { id ->
            if (id == "steps" && !stepsAllowed()) return@forEach
            val sensor = sensors.getDefaultSensor(SENSORS.getValue(id)) ?: return@forEach
            val reading = Reading(sensor)
            if (sensors.registerListener(reading, sensor, SensorManager.SENSOR_DELAY_NORMAL, worker)) listening[id] = reading
        }
    }

    /** `{id: [numbers]}` — what the listened sensors said last. */
    private fun readings(): JSONObject {
        val snapshot = synchronized(this) { listening.mapValues { it.value.values } }
        val out = JSONObject()
        snapshot.forEach { (id, values) ->
            if (values == null || values.isEmpty()) return@forEach
            val shown = if (id == "compass") floatArrayOf(heading(values)) else values.copyOf(minOf(values.size, AXES[id] ?: 1))
            // A sensor with nothing to say yet may hand out a number no measure of anything has.
            if (shown.any { !it.isFinite() || Math.abs(it) > 1e9f }) return@forEach
            out.put(id, JSONArray(shown.map { Math.round(it * 100.0) / 100.0 }))
        }
        return out
    }

    /** Where the top of the phone points, in degrees from north. */
    private fun heading(rotation: FloatArray): Float {
        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, rotation.copyOf(minOf(rotation.size, 4)))
        val angles = FloatArray(3)
        SensorManager.getOrientation(matrix, angles)
        return ((Math.toDegrees(angles[0].toDouble()) + 360.0) % 360.0).toFloat()
    }

    // ---- things done to the phone -----------------------------------------------------------

    private fun <T> onMain(work: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return work()
        val task = FutureTask(work)
        main.post(task)
        return try {
            task.get(5, TimeUnit.SECONDS)
        } catch (failed: java.util.concurrent.ExecutionException) {
            throw failed.cause ?: failed
        }
    }

    /** (stream, value) — one of the phone's volumes; returns the sound as it is now. */
    fun volume(stream: String, value: Int): JSONObject {
        val code = STREAMS[stream] ?: error("Нет такой громкости: $stream")
        val audio = app.getSystemService(AudioManager::class.java)
        val wanted = value.coerceIn(audio.getStreamMinVolume(code), audio.getStreamMaxVolume(code))
        try {
            audio.setStreamVolume(code, wanted, 0)
        } catch (denied: SecurityException) {
            error("Режим «Не беспокоить» не дал изменить громкость")
        }
        dirty = true
        return sound()
    }

    @Volatile
    private var torchOn = false
    private var torchWatched = false
    private var torchKnown = false
    private var torchCamera: String? = null

    private fun torchId(): String? {
        if (torchKnown) return torchCamera
        val cameras = app.getSystemService(CameraManager::class.java)
        val lit = runCatching {
            cameras.cameraIdList.filter { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        }.getOrDefault(emptyList())
        torchCamera = lit.firstOrNull {
            cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: lit.firstOrNull()
        torchKnown = true
        // The owner may switch it on the phone itself: the panel follows.
        if (torchCamera != null && !torchWatched) {
            torchWatched = true
            cameras.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId != torchCamera || torchOn == enabled) return
                        torchOn = enabled
                        dirty = true
                    }
                },
                main,
            )
        }
        return torchCamera
    }

    fun torch(on: Boolean): JSONObject {
        val id = torchId() ?: error("У телефона нет фонарика")
        try {
            app.getSystemService(CameraManager::class.java).setTorchMode(id, on)
        } catch (busy: android.hardware.camera2.CameraAccessException) {
            error("Камера занята другим приложением")
        }
        torchOn = on
        dirty = true
        return JSONObject().put("has", true).put("on", on)
    }

    private var player: MediaPlayer? = null
    private var alarmBefore = -1
    private val silence = Runnable { ring(false) }

    val ringing: Boolean get() = player != null

    /**
     * (on, seconds) — the phone rings at full volume to be found, whatever its sound is set to,
     * until it is stopped from the panel, by the notification on the phone, or the time is up.
     */
    fun ring(on: Boolean, seconds: Int = 60): Boolean = onMain {
        main.removeCallbacks(silence)
        val audio = app.getSystemService(AudioManager::class.java)
        @Suppress("DEPRECATION")
        val vibrator = app.getSystemService(Vibrator::class.java)
        player?.let { old ->
            runCatching { old.stop() }
            old.release()
            player = null
            vibrator?.cancel()
            if (alarmBefore >= 0) runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, alarmBefore, 0) }
            alarmBefore = -1
            manager().cancel(FIND_ID, 0)
        }
        if (on) {
            val sounds = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION)
                .mapNotNull { RingtoneManager.getActualDefaultRingtoneUri(app, it) } +
                listOf(Settings.System.DEFAULT_ALARM_ALERT_URI, Settings.System.DEFAULT_RINGTONE_URI)
            val made = sounds.firstNotNullOfOrNull { sound ->
                val candidate = MediaPlayer()
                runCatching {
                    candidate.setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                    )
                    candidate.setDataSource(app, sound)
                    candidate.isLooping = true
                    candidate.prepare()
                    candidate
                }.onFailure { candidate.release() }.getOrNull()
            } ?: error("На телефоне нет мелодии, которой можно позвонить")
            alarmBefore = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
            made.start()
            player = made
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0))
            findNotice()
            main.postDelayed(silence, seconds.coerceIn(5, 600) * 1000L)
        }
        dirty = true
        if (watched) Pages.broadcast("phone", status().toString())
        ringing
    }

    private fun manager() = app.getSystemService(NotificationManager::class.java)

    private fun findNotice() {
        manager().createNotificationChannel(NotificationChannel(CHANNEL_FIND, I18n.t("Axiko: поиск телефона"), NotificationManager.IMPORTANCE_HIGH))
        val found = PendingIntent.getBroadcast(
            app, FIND_ID.hashCode(), Intent(app, Receiver::class.java).setAction(ACTION_FOUND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager().notify(
            FIND_ID, 0,
            Notification.Builder(app, CHANNEL_FIND)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(I18n.t("Телефон ищут с компьютера"))
                .setContentText(I18n.t("Нажмите, чтобы он замолчал"))
                .setContentIntent(found)
                .setDeleteIntent(found)
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(true)
                .addAction(Notification.Action.Builder(null, I18n.t("Нашёлся"), found).build())
                .build(),
        )
    }

    private val sent = AtomicInteger()

    /**
     * (text) — a text or a link from the computer, shown on the phone as a notification: a tap
     * opens the link, and either can be copied. Returns `{link}`.
     */
    fun send(text: String): JSONObject {
        val body = text.trim()
        require(body.isNotEmpty()) { "Нечего отправлять" }
        require(body.length <= 4000) { "Текст длиннее 4000 знаков" }
        val link = LINK.matches(body)
        val id = "phone-send-" + sent.incrementAndGet()
        manager().createNotificationChannel(NotificationChannel(CHANNEL_SEND, I18n.t("Axiko: с компьютера"), NotificationManager.IMPORTANCE_HIGH))
        val copy = PendingIntent.getBroadcast(
            app, id.hashCode(),
            Intent(app, Receiver::class.java).setAction(ACTION_COPY).putExtra("text", body).putExtra("id", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = if (!link) copy else PendingIntent.getActivity(
            app, id.hashCode(), Intent(Intent.ACTION_VIEW, Uri.parse(body)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(app, CHANNEL_SEND)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(I18n.t("С компьютера"))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
        if (link) builder.addAction(Notification.Action.Builder(null, I18n.t("Открыть"), open).build())
        builder.addAction(Notification.Action.Builder(null, I18n.t("Скопировать"), copy).build())
        manager().notify(id, 0, builder.build())
        return JSONObject().put("link", link)
    }

    // ---- the clipboard ----------------------------------------------------------------------

    private fun clipboard() = app.getSystemService(ClipboardManager::class.java)

    fun clipSet(text: String): Boolean = onMain {
        clipboard().setPrimaryClip(ClipData.newPlainText("Axiko", text))
        true
    }

    private var peek: CompletableFuture<String?>? = null

    /**
     * `{text}` — what the phone's clipboard holds. Android shows the clipboard only to the app
     * in front, so a screen nobody sees ([ClipPeek]) comes to the front for an instant; that
     * takes an unlocked phone, and either Axiko on its screen or the right to draw over apps.
     */
    fun clipGet(): JSONObject {
        if (!app.getSystemService(PowerManager::class.java).isInteractive ||
            app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        ) error("Разблокируйте телефон")
        if (!MainActivity.visible && !Settings.canDrawOverlays(app)) error("Откройте Axiko на телефоне")
        val wait = CompletableFuture<String?>()
        synchronized(this) {
            peek?.complete(null)
            peek = wait
        }
        main.post {
            runCatching {
                app.startActivity(Intent(app, ClipPeek::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            }.onFailure { wait.complete(null) }
        }
        val text = try {
            wait.get(3, TimeUnit.SECONDS)
        } catch (late: TimeoutException) {
            null
        }
        return JSONObject().put("text", text ?: error("Откройте Axiko на телефоне"))
    }

    private fun peeked(text: String?) {
        synchronized(this) { peek.also { peek = null } }?.complete(text)
    }

    /** Comes to the front, reads the clipboard the moment it has the focus, and is gone. */
    class ClipPeek : Activity() {
        private var done = false

        override fun onCreate(state: Bundle?) {
            super.onCreate(state)
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            super.onWindowFocusChanged(hasFocus)
            if (!hasFocus || done) return
            done = true
            val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
            peeked(if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString().orEmpty() else "")
            finishAndRemoveTask()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        override fun onDestroy() {
            super.onDestroy()
            if (!done) peeked(null)
        }
    }

    /** The buttons of the two notifications: "found" silences the ringing, "copy" takes the sent text. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_FOUND -> runCatching { ring(false) }
                ACTION_COPY -> {
                    val text = intent.getStringExtra("text") ?: return
                    runCatching { clipSet(text) }
                    Toast.makeText(context, I18n.t("Скопировано"), Toast.LENGTH_SHORT).show()
                    intent.getStringExtra("id")?.let { context.getSystemService(NotificationManager::class.java).cancel(it, 0) }
                }
            }
        }
    }
}
