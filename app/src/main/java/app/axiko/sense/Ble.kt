package app.axiko.sense

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Build
import android.os.ParcelUuid
import app.axiko.App
import app.axiko.core.Engine
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth LE for scripts: look around, connect, read, write, listen. Every call blocks until the
 * device has answered or the time is up. Notifications and a dropped connection come as events:
 *   on('ble', e => e.address, e.service, e.characteristic, e.hex, e.text)
 *   on('ble', e => e.address, e.connected)       the connection was lost (connected is false)
 */
@SuppressLint("MissingPermission")
object Ble {
    private val links = ConcurrentHashMap<String, Link>()
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** What the device said to the operation in progress: a value, or why it failed. */
    private class Reply(val value: Any?, val error: String?)

    private class Link(val address: String) : BluetoothGattCallback() {
        lateinit var gatt: BluetoothGatt

        @Volatile
        var ready = false
        val replies = LinkedBlockingQueue<Reply>()

        fun release() {
            if (!::gatt.isInitialized) return
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }

        /** One operation at a time: the stack allows no more, and the replies would mix. */
        private val turn = Any()

        fun exec(seconds: Long, begin: () -> Boolean): Any? = synchronized(turn) {
            replies.clear()
            if (!begin()) throw IllegalStateException("Устройство не приняло команду.")
            val reply = replies.poll(seconds, TimeUnit.SECONDS) ?: throw IllegalStateException("Устройство не ответило.")
            if (reply.error != null) throw IllegalStateException(reply.error)
            reply.value
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!gatt.discoverServices()) replies.offer(Reply(null, "Не удалось получить список служб."))
                return
            }
            if (newState != BluetoothProfile.STATE_DISCONNECTED && status == BluetoothGatt.GATT_SUCCESS) return
            // A drop, or a connection that never came; a disconnect asked for has left the table already.
            val mine = links.remove(address, this)
            runCatching { gatt.close() }
            replies.offer(Reply(null, "Соединение с устройством потеряно."))
            if (mine && ready) Engine.fire("ble", JSONObject().put("address", address).put("connected", false))
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                ready = true
                replies.offer(Reply(null, null))
            } else {
                replies.offer(Reply(null, "Не удалось получить список служб."))
            }
        }

        @Deprecated("Replaced on Android 13")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) @Suppress("DEPRECATION") read(characteristic.value, status)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            read(value, status)

        private fun read(value: ByteArray?, status: Int) {
            replies.offer(if (status == BluetoothGatt.GATT_SUCCESS) Reply(value ?: ByteArray(0), null) else Reply(null, "Не удалось прочитать значение (код $status)."))
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            replies.offer(if (status == BluetoothGatt.GATT_SUCCESS) Reply(true, null) else Reply(null, "Не удалось записать значение (код $status)."))
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            replies.offer(if (status == BluetoothGatt.GATT_SUCCESS) Reply(true, null) else Reply(null, "Не удалось включить уведомления (код $status)."))
        }

        @Deprecated("Replaced on Android 13")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) @Suppress("DEPRECATION") changed(characteristic, characteristic.value)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            changed(characteristic, value)

        private fun changed(characteristic: BluetoothGattCharacteristic, value: ByteArray?) {
            val bytes = value ?: return
            Engine.fire(
                "ble",
                JSONObject().put("address", address).put("service", characteristic.service.uuid.toString())
                    .put("characteristic", characteristic.uuid.toString()).put("hex", hex(bytes)).put("text", utf8(bytes)),
            )
        }
    }

    /** Devices that advertise, strongest signal of each: `{ seconds = 5, name, service }`. */
    fun scan(options: JSONObject?): JSONArray {
        val adapter = adapter(scan = true)
        val scanner = adapter.bluetoothLeScanner ?: throw IllegalStateException("Bluetooth выключен.")
        val seconds = (options?.optDouble("seconds", 5.0) ?: 5.0).coerceIn(1.0, 60.0)
        val name = options?.optString("name").orEmpty().lowercase()
        val service = options?.optString("service")?.takeIf { it.isNotBlank() }?.let(::uuid)
        val found = ConcurrentHashMap<String, ScanResult>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address
                val old = found[address]
                if (old == null || old.rssi < result.rssi) found[address] = result
            }
        }
        val filters = if (service != null) listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(service)).build()) else emptyList()
        try {
            scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        } catch (error: IllegalStateException) {
            throw IllegalStateException("Bluetooth выключен.")
        }
        try {
            Thread.sleep((seconds * 1000).toLong())
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
        val rows = found.values.map { result ->
            val record = result.scanRecord
            JSONObject().put("address", result.device.address)
                .put("name", record?.deviceName ?: deviceName(result.device))
                .put("rssi", result.rssi)
                .put("services", JSONArray(record?.serviceUuids.orEmpty().map { it.uuid.toString() }))
        }
        return JSONArray(rows.filter { it.getString("name").lowercase().contains(name) }.sortedByDescending { it.getInt("rssi") })
    }

    /** Connects, finds the services and keeps the connection; the services come back with what each can do. */
    fun connect(address: String, seconds: Double): JSONObject {
        links[address]?.let { return describe(it) }
        val adapter = adapter(scan = false)
        if (!BluetoothAdapter.checkBluetoothAddress(address)) throw IllegalArgumentException("Адрес устройства — вида AA:BB:CC:DD:EE:FF.")
        val link = Link(address)
        links[address] = link
        try {
            link.gatt = adapter.getRemoteDevice(address).connectGatt(App.instance, false, link, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
            val reply = link.replies.poll(seconds.toLong(), TimeUnit.SECONDS) ?: throw IllegalStateException("Устройство не отозвалось.")
            if (reply.error != null) throw IllegalStateException(reply.error)
        } catch (error: Throwable) {
            links.remove(address, link)
            link.release()
            throw error
        }
        return describe(link)
    }

    fun read(address: String, service: String, characteristic: String): JSONObject {
        val link = link(address)
        val item = find(link, service, characteristic)
        val value = link.exec(10) { link.gatt.readCharacteristic(item) } as ByteArray
        return JSONObject().put("hex", hex(value)).put("text", utf8(value))
    }

    /** `value` is a string of hex digits or `{ text }`. */
    fun write(address: String, service: String, characteristic: String, value: Any?): Boolean {
        val bytes = when {
            value is JSONObject && value.has("text") -> value.getString("text").toByteArray(Charsets.UTF_8)
            value is String -> unhex(value)
            else -> throw IllegalArgumentException("Значение — строка шестнадцатеричных цифр или { text }.")
        }
        val link = link(address)
        val item = find(link, service, characteristic)
        val type = if (item.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        link.exec(10) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                link.gatt.writeCharacteristic(item, bytes, type) == 0
            } else {
                @Suppress("DEPRECATION") run {
                    item.writeType = type
                    item.value = bytes
                    link.gatt.writeCharacteristic(item)
                }
            }
        }
        return true
    }

    /** Starts or stops the notifications of a characteristic; each one fires the `ble` event. */
    fun subscribe(address: String, service: String, characteristic: String, on: Boolean): Boolean {
        val link = link(address)
        val item = find(link, service, characteristic)
        val indicate = item.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0 &&
            item.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        if (item.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0) {
            throw IllegalStateException("Характеристика не умеет присылать уведомления.")
        }
        if (!link.gatt.setCharacteristicNotification(item, on)) throw IllegalStateException("Не удалось переключить уведомления.")
        val descriptor = item.getDescriptor(CCCD) ?: return true
        val value = when {
            !on -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            indicate -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        link.exec(10) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                link.gatt.writeDescriptor(descriptor, value) == 0
            } else {
                @Suppress("DEPRECATION") run {
                    descriptor.value = value
                    link.gatt.writeDescriptor(descriptor)
                }
            }
        }
        return true
    }

    fun disconnect(address: String): Boolean {
        val link = links.remove(address) ?: return false
        link.release()
        return true
    }

    fun connected(): JSONArray = JSONArray(links.keys.toList())

    private fun adapter(scan: Boolean): BluetoothAdapter {
        val adapter = App.instance.getSystemService(BluetoothManager::class.java)?.adapter ?: throw IllegalStateException("На телефоне нет Bluetooth.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val need = if (scan) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.BLUETOOTH_CONNECT
            if (!Senses.granted(need)) throw IllegalStateException("Нет разрешения на Bluetooth.")
        } else if (scan && !Senses.granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            throw IllegalStateException("Для поиска устройств нужно разрешение на геолокацию.")
        }
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth выключен.")
        return adapter
    }

    private fun link(address: String): Link =
        links[address] ?: throw IllegalStateException("Нет соединения с $address: сначала ble.connect.")

    private fun find(link: Link, service: String, characteristic: String): BluetoothGattCharacteristic =
        link.gatt.getService(uuid(service))?.getCharacteristic(uuid(characteristic))
            ?: throw IllegalArgumentException("У устройства нет такой характеристики.")

    private fun describe(link: Link): JSONObject = JSONObject()
        .put("address", link.address)
        .put("name", deviceName(link.gatt.device))
        .put("services", JSONArray(link.gatt.services.map { service ->
            JSONObject().put("uuid", service.uuid.toString()).put(
                "characteristics",
                JSONArray(service.characteristics.map {
                    JSONObject().put("uuid", it.uuid.toString())
                        .put("read", it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0)
                        .put("write", it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                        .put("notify", it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)
                }),
            )
        }))

    private fun deviceName(device: android.bluetooth.BluetoothDevice): String =
        runCatching { device.name }.getOrNull().orEmpty()

    /** A UUID in full, or the 16-bit short form of the Bluetooth standard ("180f"). */
    private fun uuid(text: String): UUID = try {
        if (text.length <= 8 && text.all { it.isLetterOrDigit() }) UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(text.toLong(16)))
        else UUID.fromString(text)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("«$text» — не UUID.")
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun unhex(text: String): ByteArray {
        val digits = text.replace(Regex("[\\s:-]"), "").removePrefix("0x")
        if (digits.length % 2 != 0 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            throw IllegalArgumentException("Значение — строка шестнадцатеричных цифр или { text }.")
        }
        return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** The bytes as text, or "" when they are not UTF-8 text. */
    private fun utf8(bytes: ByteArray): String = runCatching {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        if (text.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) "" else text
    }.getOrDefault("")
}
