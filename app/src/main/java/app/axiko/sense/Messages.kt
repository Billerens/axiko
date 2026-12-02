package app.axiko.sense

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import app.axiko.App
import app.axiko.core.Pages
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's texts and calls for the panel in the browser: SMS threads and their messages, a
 * reply sent from the phone's number, the call log, and the call going on now.
 *
 * Each list answers `{allowed: false}` while its permission is not granted (the page asks for it
 * on the phone by `axiko.permission`). The call now is heard while the phone is watched (see
 * Phone): a ringing call comes to pages at once as the event `phone.call`.
 */
object Messages {
    private val app get() = App.instance
    private val names = HashMap<String, String?>()

    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** The contact's name for a number, or null; remembered while the app lives. */
    private fun name(number: String?): String? {
        if (number.isNullOrBlank() || !granted(Manifest.permission.READ_CONTACTS)) return null
        synchronized(names) { if (names.containsKey(number)) return names[number] }
        val found = runCatching {
            app.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        synchronized(names) { names[number] = found }
        return found
    }

    // ---- SMS -----------------------------------------------------------------------------------

    /** (limit) — `{allowed, threads: [{thread, address, name, text, time, out, unread}]}`, newest first. */
    fun threads(limit: Int): JSONObject {
        if (!granted(Manifest.permission.READ_SMS)) return JSONObject().put("allowed", false).put("threads", JSONArray())
        val wanted = limit.coerceIn(1, 200)
        val seen = LinkedHashMap<Long, JSONObject>()
        app.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ),
            null, null, Telephony.Sms.DATE + " DESC",
        )?.use { cursor ->
            var rows = 0
            while (cursor.moveToNext() && rows++ < 5000) {
                val thread = cursor.getLong(0)
                val inbox = cursor.getInt(4) == Telephony.Sms.MESSAGE_TYPE_INBOX
                val unread = inbox && cursor.getInt(5) == 0
                val known = seen[thread]
                if (known != null) {
                    if (unread) known.put("unread", known.optInt("unread") + 1)
                    continue
                }
                if (seen.size >= wanted) continue
                val address = cursor.getString(1).orEmpty()
                seen[thread] = JSONObject()
                    .put("thread", thread)
                    .put("address", address)
                    .put("name", name(address) ?: JSONObject.NULL)
                    .put("text", cursor.getString(2).orEmpty())
                    .put("time", cursor.getLong(3))
                    .put("out", !inbox)
                    .put("unread", if (unread) 1 else 0)
            }
        }
        return JSONObject().put("allowed", true).put("threads", JSONArray(seen.values))
    }

    /** (thread, limit) — `[{id, text, time, out, failed, pending}]`, oldest first. */
    fun thread(thread: Long, limit: Int): JSONArray {
        require(granted(Manifest.permission.READ_SMS)) { "Нет разрешения читать SMS" }
        val list = ArrayList<JSONObject>()
        app.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
            Telephony.Sms.THREAD_ID + " = ?", arrayOf(thread.toString()), Telephony.Sms.DATE + " DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && list.size < limit.coerceIn(1, 500)) {
                val type = cursor.getInt(3)
                list.add(
                    JSONObject()
                        .put("id", cursor.getLong(0))
                        .put("text", cursor.getString(1).orEmpty())
                        .put("time", cursor.getLong(2))
                        .put("out", type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                        .put("failed", type == Telephony.Sms.MESSAGE_TYPE_FAILED)
                        .put("pending", type == Telephony.Sms.MESSAGE_TYPE_OUTBOX || type == Telephony.Sms.MESSAGE_TYPE_QUEUED),
                )
            }
        }
        return JSONArray(list.reversed())
    }

    /** (address, text) — sends an SMS from the phone; the phone files it in the thread itself. */
    fun send(address: String, text: String): Boolean {
        require(granted(Manifest.permission.SEND_SMS)) { "Нет разрешения отправлять SMS" }
        require(address.isNotBlank() && text.isNotBlank()) { "Нет получателя или текста" }
        val sms = app.getSystemService(SmsManager::class.java) ?: error("На телефоне нет SMS")
        val parts = sms.divideMessage(text)
        if (parts.size > 1) sms.sendMultipartTextMessage(address, null, parts, null, null)
        else sms.sendTextMessage(address, null, text, null, null)
        return true
    }

    // ---- calls ---------------------------------------------------------------------------------

    private val CALL_TYPES = mapOf(
        CallLog.Calls.INCOMING_TYPE to "in",
        CallLog.Calls.OUTGOING_TYPE to "out",
        CallLog.Calls.MISSED_TYPE to "missed",
        CallLog.Calls.VOICEMAIL_TYPE to "voicemail",
        CallLog.Calls.REJECTED_TYPE to "rejected",
        CallLog.Calls.BLOCKED_TYPE to "blocked",
    )

    /** (limit) — `{allowed, calls: [{number, name, type, time, duration}]}`, newest first. */
    fun calls(limit: Int): JSONObject {
        if (!granted(Manifest.permission.READ_CALL_LOG)) return JSONObject().put("allowed", false).put("calls", JSONArray())
        val list = JSONArray()
        app.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            null, null, CallLog.Calls.DATE + " DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && list.length() < limit.coerceIn(1, 200)) {
                val number = cursor.getString(0).orEmpty()
                list.put(
                    JSONObject()
                        .put("number", number)
                        .put("name", cursor.getString(1)?.takeIf { it.isNotBlank() } ?: name(number) ?: JSONObject.NULL)
                        .put("type", CALL_TYPES[cursor.getInt(2)] ?: "other")
                        .put("time", cursor.getLong(3))
                        .put("duration", cursor.getLong(4)),
                )
            }
        }
        return JSONObject().put("allowed", true).put("calls", list)
    }

    @Volatile
    private var callState = TelephonyManager.EXTRA_STATE_IDLE

    @Volatile
    private var callNumber: String? = null

    /** A change of the call heard by Phone's receiver while the phone is watched. */
    fun heard(intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        val changed = state != callState || (number != null && number != callNumber)
        if (state == TelephonyManager.EXTRA_STATE_IDLE) callNumber = null
        else if (number != null) callNumber = number
        callState = state
        if (changed) Pages.broadcast("phone.call", call().toString())
    }

    /** `{state: "idle" | "ringing" | "talking", number, name, canAnswer}` — the call now. */
    fun call(): JSONObject {
        val system = runCatching {
            @Suppress("DEPRECATION")
            app.getSystemService(TelephonyManager::class.java).callState
        }.getOrNull()
        val state = when (system) {
            TelephonyManager.CALL_STATE_RINGING -> "ringing"
            TelephonyManager.CALL_STATE_OFFHOOK -> "talking"
            TelephonyManager.CALL_STATE_IDLE -> "idle"
            else -> when (callState) {
                TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
                TelephonyManager.EXTRA_STATE_OFFHOOK -> "talking"
                else -> "idle"
            }
        }
        if (state == "idle") callNumber = null
        val number = callNumber.takeIf { state != "idle" }
        return JSONObject()
            .put("state", state)
            .put("number", number ?: JSONObject.NULL)
            .put("name", name(number) ?: JSONObject.NULL)
            .put("canAnswer", granted(Manifest.permission.ANSWER_PHONE_CALLS))
    }

    /** Takes the ringing call. */
    fun answer(): Boolean {
        require(granted(Manifest.permission.ANSWER_PHONE_CALLS)) { "Нет разрешения управлять звонками" }
        @Suppress("DEPRECATION")
        app.getSystemService(TelecomManager::class.java).acceptRingingCall()
        return true
    }

    /** Declines the ringing call or ends the one going on. */
    fun end(): Boolean {
        require(granted(Manifest.permission.ANSWER_PHONE_CALLS)) { "Нет разрешения управлять звонками" }
        @Suppress("DEPRECATION")
        return app.getSystemService(TelecomManager::class.java).endCall()
    }
}
