package app.axiko.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Who is let into the hub. Every browser gets a session of its own — a random token in its
 * cookie, of which the phone keeps only the hash — so the owner sees who is in and shows one
 * browser out without changing the key for the rest.
 *
 * A browser gets in by the key, or by asking: it shows a short code, and the owner allows it on
 * the phone ([ask], [answer], [poll]). Guessing the key is made slow for the address that guesses.
 */
class LanAccess(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    class Session(
        val id: String, val hash: String, val label: String, val address: String,
        /** `key`, `phone` (allowed on the phone) or `before` (let in before browsers had sessions). */
        val how: String,
        val created: Long, var seen: Long,
        /** Its cookie was given over HTTPS and travels no other way: plain HTTP does not let it in. */
        var secure: Boolean = false,
    ) {
        fun json(): JSONObject = JSONObject().put("id", id).put("label", label).put("address", address)
            .put("how", how).put("created", created).put("seen", seen).put("secure", secure)
    }

    /** A browser waiting to be let in. [id] is its own secret; the phone names it by [ref]. */
    class Ask(val id: String, val ref: String, val code: String, val label: String, val address: String, val created: Long) {
        var state: String = WAITING
            internal set
        internal var token: String? = null

        fun json(): JSONObject = JSONObject().put("ref", ref).put("code", code).put("label", label)
            .put("address", address).put("created", created).put("state", state)
    }

    class Refused(message: String) : Exception(message)

    private val random = SecureRandom()
    private val sessions: ArrayList<Session> by lazy { read() }
    private val asks = ArrayList<Ask>()
    private val held = HashMap<String, Long>()
    private var saved = 0L

    /** Called with an ask that now waits for the owner, and with one that waits no longer. */
    var onAsk: (Ask) -> Unit = {}
    var onSettled: (Ask) -> Unit = {}

    // ---- sessions ------------------------------------------------------------------------------

    private fun read(): ArrayList<Session> {
        val out = ArrayList<Session>()
        val list = runCatching { JSONArray(load() ?: "[]") }.getOrElse { JSONArray() }
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val hash = item.optString("hash")
            if (hash.isEmpty()) continue
            out.add(
                Session(
                    item.optString("id"), hash, item.optString("label"), item.optString("address"),
                    item.optString("how", "key"), item.optLong("created"), item.optLong("seen"),
                    item.optBoolean("secure"),
                ),
            )
        }
        return out
    }

    private fun write() {
        val list = JSONArray()
        sessions.forEach { list.put(it.json().put("hash", it.hash)) }
        save(list.toString())
        saved = now()
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun hash(token: String) = hex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))

    private fun secret(bytes: Int) = hex(ByteArray(bytes).also { random.nextBytes(it) })

    /** Lets a browser in; returns the token for its cookie. */
    @Synchronized
    fun open(label: String, address: String, how: String): String {
        val token = secret(32)
        val time = now()
        sessions.add(Session(secret(6), hash(token), label.take(80), address.take(64), how, time, time))
        while (sessions.size > MAX_SESSIONS) sessions.remove(sessions.minByOrNull { it.seen })
        write()
        return token
    }

    /**
     * The session of a cookie's token, or null. Notes that the browser was here; the note is
     * written down now and then, not with every request.
     */
    @Synchronized
    fun find(token: String?): Session? {
        if (token.isNullOrEmpty() || token.length != 64) return null
        val wanted = hash(token)
        val session = sessions.firstOrNull { MessageDigest.isEqual(it.hash.toByteArray(), wanted.toByteArray()) } ?: return null
        val time = now()
        session.seen = time
        if (time - saved > SEEN_STEP) write()
        return session
    }

    /** Notes that the session's cookie was given over HTTPS (see [Session.secure]). */
    @Synchronized
    fun secure(token: String) {
        val session = find(token) ?: return
        if (session.secure) return
        session.secure = true
        write()
    }

    /** The browsers that are in, the one seen last first. */
    @Synchronized
    fun list(): JSONArray = JSONArray().also { out -> sessions.sortedByDescending { it.seen }.forEach { out.put(it.json()) } }

    @Synchronized
    fun close(id: String): Boolean {
        val removed = sessions.removeAll { it.id == id }
        if (removed) write()
        return removed
    }

    @Synchronized
    fun closeAll() {
        if (sessions.isEmpty()) return
        sessions.clear()
        write()
    }

    /** Shows out the browsers not seen for [days]; 0 keeps them all. True when any left. */
    @Synchronized
    fun forget(days: Int): Boolean {
        if (days <= 0) return false
        val edge = now() - days * DAY
        val removed = sessions.removeAll { it.seen < edge }
        if (removed) write()
        return removed
    }

    // ---- the key -------------------------------------------------------------------------------

    private class Tries(var wrong: Int = 0, var last: Long = 0, var until: Long = 0)

    private val tries = HashMap<String, Tries>()

    private fun triesOf(address: String): Tries = synchronized(tries) {
        val time = now()
        tries.entries.removeAll { time - it.value.last > TRIES_KEPT }
        if (tries.size >= MAX_ADDRESSES) tries.entries.minByOrNull { it.value.last }?.let { tries.remove(it.key) }
        tries.getOrPut(address) { Tries(last = time) }
    }

    /**
     * Whether [offered] is the [key]. A wrong one costs the address that offered it a wait, longer
     * with every few misses; its next tries queue behind that wait, so guessing in parallel gains nothing.
     */
    fun keyFits(address: String, offered: String?, key: String): Boolean {
        if (offered == null) return false
        val state = triesOf(address)
        synchronized(state) {
            val wait = state.until - now()
            if (wait > 0) pause(wait)
            val time = now()
            state.last = time
            if (MessageDigest.isEqual(offered.toByteArray(), key.toByteArray())) {
                state.wrong = 0
                state.until = 0
                return true
            }
            state.wrong++
            state.until = time + wait(state.wrong)
            return false
        }
    }

    // ---- asking to be let in --------------------------------------------------------------------

    private fun sweep(time: Long): List<Ask> {
        val gone = asks.filter { time - it.created > ASK_TTL }
        asks.removeAll(gone)
        gone.filter { it.state == WAITING }.forEach { it.state = GONE }
        held.entries.removeAll { it.value <= time }
        return gone
    }

    /**
     * A browser asks to be let in. One ask per address: a new one takes the place of the one
     * before. Refused when too many wait or the owner has just said no to this address.
     */
    fun ask(label: String, address: String): Ask {
        val settled = ArrayList<Ask>()
        val ask = try {
            synchronized(this) {
                val time = now()
                settled += sweep(time)
                if ((held[address] ?: 0) > time) throw Refused("Вход с этого адреса отклонён. Попробуйте позже или введите ключ.")
                asks.filter { it.address == address && it.state == WAITING }.forEach {
                    it.state = GONE
                    asks.remove(it)
                    settled += it
                }
                if (asks.count { it.state == WAITING } >= MAX_ASKS) throw Refused("Слишком много запросов на вход. Попробуйте позже или введите ключ.")
                val code = (1..4).map { random.nextInt(10) }.joinToString("")
                Ask(secret(16), secret(4), code, label.take(80), address.take(64), time).also { asks.add(it) }
            }
        } finally {
            settled.forEach(onSettled)
        }
        onAsk(ask)
        return ask
    }

    /** The asks the owner has not answered yet. */
    fun waiting(): List<Ask> {
        val gone: List<Ask>
        val left: List<Ask>
        synchronized(this) {
            gone = sweep(now())
            left = asks.filter { it.state == WAITING }
        }
        gone.forEach(onSettled)
        return left
    }

    /** The owner's answer on the phone. Null when the ask is no longer waiting. */
    fun answer(ref: String, allow: Boolean): Ask? {
        val gone: List<Ask>
        val ask = synchronized(this) {
            gone = sweep(now())
            asks.firstOrNull { it.ref == ref && it.state == WAITING }?.also { found ->
                if (allow) {
                    found.token = open(found.label, found.address, "phone")
                    found.state = ALLOWED
                } else {
                    found.state = REFUSED
                    held[found.address] = now() + HOLD
                }
            }
        }
        gone.forEach(onSettled)
        ask?.let(onSettled)
        return ask
    }

    /** The browser itself gave up waiting. */
    fun cancel(id: String) {
        val ask = synchronized(this) {
            val found = asks.firstOrNull { it.state == WAITING && MessageDigest.isEqual(it.id.toByteArray(), id.toByteArray()) } ?: return
            found.state = GONE
            asks.remove(found)
            found
        }
        onSettled(ask)
    }

    /**
     * What a waiting browser hears: `waiting`, `refused`, `gone` or `allowed` — the last one once,
     * with the token for its cookie.
     */
    fun poll(id: String): Pair<String, String?> {
        val gone: List<Ask>
        val heard = synchronized(this) {
            gone = sweep(now())
            val ask = asks.firstOrNull { MessageDigest.isEqual(it.id.toByteArray(), id.toByteArray()) }
            when {
                ask == null -> GONE to null
                ask.state == WAITING -> WAITING to null
                else -> {
                    asks.remove(ask)
                    ask.state to ask.token.also { ask.token = null }
                }
            }
        }
        gone.forEach(onSettled)
        return heard
    }

    companion object {
        const val WAITING = "waiting"
        const val ALLOWED = "allowed"
        const val REFUSED = "refused"
        const val GONE = "gone"

        /** How long a browser's ask waits for the owner. */
        const val ASK_TTL = 2 * 60_000L
        private const val HOLD = 5 * 60_000L
        private const val MAX_ASKS = 3
        private const val MAX_SESSIONS = 40
        private const val MAX_ADDRESSES = 256
        private const val SEEN_STEP = 5 * 60_000L
        private const val TRIES_KEPT = 15 * 60_000L
        private const val DAY = 24 * 60 * 60_000L
        private const val FIRST_WAIT = 700L
        private const val LONGEST_WAIT = 30_000L

        /** The wait after the [wrong]-th miss in a row: doubles with every five. */
        fun wait(wrong: Int): Long = minOf(FIRST_WAIT shl minOf(wrong / 5, 10), LONGEST_WAIT)

        /** "Chrome, Windows" from a User-Agent header: enough for the owner to tell browsers apart. */
        fun label(agent: String?): String {
            val text = agent.orEmpty()
            val browser = when {
                "Edg/" in text || "EdgA/" in text || "EdgiOS/" in text -> "Edge"
                "OPR/" in text || "Opera" in text -> "Opera"
                "YaBrowser/" in text -> "Yandex"
                "SamsungBrowser/" in text -> "Samsung Internet"
                "Firefox/" in text || "FxiOS/" in text -> "Firefox"
                "Chrome/" in text || "CriOS/" in text -> "Chrome"
                "Safari/" in text -> "Safari"
                else -> ""
            }
            val system = when {
                "Windows" in text -> "Windows"
                "Android" in text -> "Android"
                "iPhone" in text -> "iPhone"
                "iPad" in text -> "iPad"
                "Mac OS X" in text || "Macintosh" in text -> "macOS"
                "CrOS" in text -> "ChromeOS"
                "Linux" in text -> "Linux"
                else -> ""
            }
            return listOf(browser, system).filter { it.isNotEmpty() }.joinToString(", ")
        }
    }
}
