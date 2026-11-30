package app.axiko.sense

import android.app.Activity
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Bundle
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.core.Engine
import app.axiko.core.EngineService
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * An NFC tag brought to the phone, passed on to scripts:
 *   on('nfc', e => e.id, e.tech, e.tag, e.records)
 * `tag` is the name in an axiko://tag/<name> record, which is how a tag of one's own is told from any other.
 * The phone starts NfcTag for a tag while the app is in the background; in front, nfc.read and
 * nfc.write take the tags themselves (see Nfc). Tags of others (no axiko://tag record) come only
 * after nfc.any(true): see the alias NfcAnyTag in the manifest.
 */
class NfcTag : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }
        val messages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)?.toList()
        } else {
            @Suppress("DEPRECATION") intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)?.mapNotNull { it as? NdefMessage }
        }
        finish()
        if (tag == null) return
        EngineService.start(this)
        Engine.pool.execute {
            val message = messages?.firstOrNull() ?: runCatching { Ndef.get(tag)?.cachedNdefMessage }.getOrNull()
            Engine.fire("nfc", Nfc.describe(tag, message))
        }
    }
}

object Nfc {
    /**
     * Whether the phone hands the app every tag, not only the ones written as axiko://tag/<name>;
     * [on] changes it. Off from the start: with it on, the phone offers Axiko for a bank card or a
     * pass held to it as well.
     */
    fun any(on: Boolean?): Boolean {
        val packages = App.instance.packageManager
        val entry = ComponentName(App.instance, "app.axiko.sense.NfcAnyTag")
        if (on != null) {
            packages.setComponentEnabledSetting(
                entry,
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        return packages.getComponentEnabledSetting(entry) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    /** The tag as scripts see it: its id, technologies, the name of an Axiko tag and the records. */
    fun describe(tag: Tag, message: NdefMessage?): JSONObject {
        val records = JSONArray()
        var name = ""
        message?.records?.forEach { record ->
            val uri = runCatching { if (record.tnf == NdefRecord.TNF_WELL_KNOWN || record.tnf == NdefRecord.TNF_ABSOLUTE_URI) record.toUri() else null }.getOrNull()
            when {
                record.tnf == NdefRecord.TNF_WELL_KNOWN && record.type.contentEquals(NdefRecord.RTD_TEXT) ->
                    records.put(JSONObject().put("type", "text").put("value", textOf(record.payload)).put("mime", ""))
                uri != null -> {
                    records.put(JSONObject().put("type", "uri").put("value", uri.toString()).put("mime", ""))
                    if (name.isEmpty() && uri.scheme == "axiko" && uri.host == "tag") name = uri.pathSegments.firstOrNull().orEmpty()
                }
                record.tnf == NdefRecord.TNF_MIME_MEDIA ->
                    records.put(JSONObject().put("type", "mime").put("value", String(record.payload, Charsets.UTF_8)).put("mime", record.toMimeType().orEmpty()))
            }
        }
        return JSONObject()
            .put("id", tag.id.joinToString("") { "%02x".format(it) })
            .put("tech", JSONArray(tag.techList.map { it.substringAfterLast('.') }))
            .put("tag", name)
            .put("records", records)
    }

    /** The text of a well-known "T" record: a status byte with the language's length, the language, then the text. */
    private fun textOf(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        val language = payload[0].toInt() and 0x3f
        val charset = if (payload[0].toInt() and 0x80 != 0) Charsets.UTF_16 else Charsets.UTF_8
        return if (payload.size <= 1 + language) "" else String(payload, 1 + language, payload.size - 1 - language, charset)
    }

    /** Waits for the next tag, reads it. Needs the app on screen. */
    fun read(seconds: Double): JSONObject = session(seconds) { tag ->
        describe(tag, Ndef.get(tag)?.let { ndef ->
            ndef.cachedNdefMessage ?: runCatching { ndef.connect(); ndef.ndefMessage }.getOrNull().also { runCatching { ndef.close() } }
        })
    }

    /** Waits for the next tag and writes `{ text }`, `{ uri }` or `{ tag: name }` onto it, formatting a blank one. */
    fun write(what: JSONObject, seconds: Double): JSONObject {
        val record = when {
            what.optString("text").isNotEmpty() -> NdefRecord.createTextRecord(Locale.getDefault().language, what.getString("text"))
            what.optString("uri").isNotEmpty() -> NdefRecord.createUri(what.getString("uri"))
            what.optString("tag").isNotEmpty() -> NdefRecord.createUri("axiko://tag/" + Uri.encode(what.getString("tag")))
            else -> throw IllegalArgumentException("Что записать: { text }, { uri } или { tag }.")
        }
        val message = NdefMessage(arrayOf(record))
        return session(seconds) { tag ->
            val ndef = Ndef.get(tag)
            try {
                if (ndef != null) {
                    ndef.connect()
                    if (!ndef.isWritable) throw IllegalStateException("Метка защищена от записи.")
                    if (ndef.maxSize < message.byteArrayLength) throw IllegalStateException("На метке не хватает места.")
                    ndef.writeNdefMessage(message)
                } else {
                    val blank = NdefFormatable.get(tag) ?: throw IllegalStateException("Эта метка не хранит записи NDEF.")
                    try {
                        blank.connect()
                        blank.format(message)
                    } finally {
                        runCatching { blank.close() }
                    }
                }
            } catch (error: java.io.IOException) {
                throw IllegalStateException("Не удалось записать метку: ${error.message ?: "связь прервалась"}.")
            } finally {
                runCatching { ndef?.close() }
            }
            JSONObject().put("id", tag.id.joinToString("") { "%02x".format(it) })
        }
    }

    /** One tag at a time: while the app is in front the phone hands tags to this call and not to NfcTag. */
    @Synchronized
    private fun <T> session(seconds: Double, onTag: (Tag) -> T): T {
        val activity: MainActivity = MainActivity.current?.takeIf { MainActivity.visible } ?: throw IllegalStateException("Приложение не на экране.")
        val adapter = NfcAdapter.getDefaultAdapter(App.instance) ?: throw IllegalStateException("На телефоне нет NFC.")
        if (!adapter.isEnabled) throw IllegalStateException("NFC выключен.")
        val replies = LinkedBlockingQueue<Result<T>>()
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
        val armed = LinkedBlockingQueue<Result<Unit>>()
        activity.runOnUiThread {
            armed.offer(runCatching {
                adapter.enableReaderMode(activity, { tag -> replies.offer(runCatching { onTag(tag) }) }, flags, null)
            })
        }
        try {
            armed.poll(5, TimeUnit.SECONDS)?.getOrThrow() ?: throw IllegalStateException("Не удалось включить чтение NFC.")
            val reply = replies.poll((seconds * 1000).toLong(), TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("Метку не поднесли за ${seconds.toInt()} с.")
            return reply.getOrThrow()
        } finally {
            activity.runOnUiThread { runCatching { adapter.disableReaderMode(activity) } }
        }
    }
}
