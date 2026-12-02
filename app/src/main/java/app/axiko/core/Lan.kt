package app.axiko.core

import app.axiko.App
import app.axiko.agent.Agent
import app.axiko.agent.Conversation
import app.axiko.agent.Inbox
import app.axiko.agent.Tools
import app.axiko.voice.Tts
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * The app in a browser on the same network: the phone serves its own screens and chat over
 * HTTP, so the owner's modules are at hand on a computer too. The page there talks to the
 * same engine and the same agents.
 *
 * The phone is found by a name the owner chose — `http://axiko.local:8765` (see [Mdns]). A
 * browser gets in by the key, also the owner's own, or by asking: the owner allows it on the
 * phone ([LanPrompt]). Each browser that is in has a session of its own ([LanAccess]), which the
 * owner sees in the settings and can end.
 *
 * The same port answers HTTPS as well, with a certificate the phone issues to itself ([LanTls]):
 * a browser that trusts the phone's root gets a connection nobody on the network can read, and
 * with it what browsers give only to such pages — the microphone, the clipboard, notifications.
 */
object Lan {
    private const val COOKIE = "axiko"

    /**
     * The session's cookie over HTTPS. A name of its own: a browser lets no plain page replace a
     * cookie marked secure, so with one name a browser that once came by HTTPS could not sign in
     * by HTTP any more.
     */
    private const val SECURE_COOKIE = "__Host-axiko"
    private const val ROOT_PATH = "/__axiko/root.crt"
    private const val FACTORY_COOKIE = "axiko_factory"
    private const val AUDIO_PATH = "/__axiko/audio"
    private const val SCREEN_PATH = "/__axiko/screen"
    private const val PHONE_FILE_PATH = "/__axiko/phone-file"
    private const val CAMERA_PATH = "/__axiko/camera"
    private const val SIGNIN_PATH = "/__axiko/signin"
    private const val SIGNOUT_PATH = "/__axiko/signout"
    private const val PAIR_PATH = "/__axiko/pair"
    private const val AUDIO_BODY_LIMIT = 32 * 1024

    /** Speech recorded in a browser, for the phone to recognize: 16-bit samples, 16 kHz, one channel. */
    private const val LISTEN_PATH = "/__axiko/listen"
    private const val DESKTOP_PATH = "/__axiko/desktop"
    private const val LISTEN_RATE = 16_000
    private const val LISTEN_SECONDS = 60
    private const val LISTEN_BODY_LIMIT = LISTEN_RATE * 2 * LISTEN_SECONDS
    private val listenRequests = Semaphore(1)
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "axiko-lan").apply { isDaemon = true } }
    private val streams = EventStreams { workers.execute(it) }
    private val audioRequests = Semaphore(2)

    /**
     * How often an event stream speaks when nothing happens. Its keep-alive is an event a page can
     * see, not a comment: a page that has heard nothing for a few of these knows its stream is gone
     * even when the browser still holds the connection open (see ui/desk/transport.js).
     */
    private const val PING_MS = 15_000L
    private val PING = "event: ping\ndata: {}\n\n".toByteArray()

    /** The first words of every stream: how soon to reconnect, and how often to expect a ping. */
    private val HELLO = "retry: 3000\nevent: hello\ndata: {\"ping\":$PING_MS}\n\n".toByteArray()

    @Volatile
    private var server: ServerSocket? = null

    val wanted: Boolean get() = App.prefs.getString("lan.on", "off") == "on"

    /** Whether browsers can reach the phone now. */
    val serving: Boolean get() = server != null
    val port: Int get() = App.prefs.getString("lan.port", null)?.toIntOrNull() ?: 8765

    /** The phone's name on the network, without ".local". */
    val name: String get() = App.prefs.getString("lan.name", null)?.takeIf { it.isNotBlank() } ?: "axiko"

    /** Whether a browser may ask to be let in, for the owner to allow it on the phone. */
    val pairing: Boolean get() = App.prefs.getString("lan.pair", "on") != "off"

    /** After how many days without a visit a browser is shown out; 0 keeps it for good. */
    val forgetDays: Int get() = App.prefs.getString("lan.forget", null)?.toIntOrNull()?.takeIf { it in FORGET_CHOICES } ?: 90
    private val FORGET_CHOICES = setOf(0, 30, 90, 365)

    /**
     * What a browser kept before every browser had a session of its own: derived from the key.
     * Such a browser is given a session the first time it comes back.
     */
    private val pass: String
        get() = java.security.MessageDigest.getInstance("SHA-256").digest("axiko:$code".toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }

    val access: LanAccess by lazy {
        LanAccess(
            load = { App.prefs.getString("lan.sessions", null) },
            save = { App.prefs.edit().putString("lan.sessions", it).apply() },
        ).also { LanPrompt.attach(it) }
    }

    /** The browsers that are in: `[{id, label, address, how, created, seen}]`. */
    fun sessions(): JSONArray {
        access.forget(forgetDays)
        return access.list()
    }

    /** Shows one browser out, or all of them when [id] is null. Their open pages lose the phone at once. */
    fun revoke(id: String?): JSONArray {
        if (id == null) access.closeAll() else access.close(id)
        streams.closeAll()
        return sessions()
    }

    /**
     * The owner's own name, key, port and the ways in: `{name?, code?, port?, pair?, forget?}`; an
     * empty key asks for a new random one. What is given is checked, and a running server takes it
     * up at once. A changed key shows every browser out.
     */
    fun setup(values: JSONObject): JSONObject {
        val edit = App.prefs.edit()
        val was = port
        val key = code
        if (values.has("https")) LanTls.setMode(values.optString("https"))
        if (values.has("pair")) edit.putString("lan.pair", if (values.optBoolean("pair")) "on" else "off")
        if (values.has("forget")) {
            val wanted = values.optInt("forget", -1)
            require(wanted in FORGET_CHOICES) { I18n.t("Срок — 30, 90 или 365 дней, или 0, чтобы не забывать") }
            edit.putString("lan.forget", wanted.toString())
        }
        if (values.has("name")) {
            val wanted = values.optString("name").trim().lowercase().removeSuffix(".local")
            require(Regex("[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?").matches(wanted)) { I18n.t("Имя в сети — латинские буквы, цифры и дефис, не длиннее 32 знаков") }
            edit.putString("lan.name", wanted)
        }
        if (values.has("code")) {
            val wanted = values.optString("code").trim()
            require(wanted.isEmpty() || (wanted.length >= 4 && wanted.all { it.code in 33..126 })) {
                I18n.t("Ключ — не короче 4 знаков: латинские буквы, цифры и знаки без пробелов")
            }
            if (wanted.isEmpty()) edit.remove("lan.code") else edit.putString("lan.code", wanted)
        }
        if (values.has("port")) {
            val wanted = values.optInt("port")
            require(wanted in 1024..65535) { I18n.t("Порт — число от 1024 до 65535") }
            edit.putString("lan.port", wanted.toString())
        }
        edit.commit()
        if (code != key) revoke(null)
        if (server != null) {
            if (port != was) {
                stop()
                start()
            } else if (Mdns.name != name) {
                Mdns.start(name)
            }
        }
        return status()
    }

    /** The key that lets a browser in: the owner's own, or a random one made once and kept. */
    val code: String
        get() = App.prefs.getString("lan.code", null) ?: run {
            val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
            val random = SecureRandom()
            (1..8).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("").also {
                App.prefs.edit().putString("lan.code", it).apply()
            }
        }

    fun set(on: Boolean) {
        App.prefs.edit().putString("lan.on", if (on) "on" else "off").apply()
        if (on) start() else stop()
    }

    /**
     * `{on, running, port, name, code, named, addresses, pair, forget, https, secure, root}` — the
     * addresses to open in a browser: the one by name first (when the name is announced), then the
     * ones by number. `https` is `off`, `on` or `only`; `secure` are the same addresses over HTTPS,
     * and with `only` they are the `addresses` too. `root` is the phone's root certificate:
     * `{name, sha256, sha1, until}`.
     */
    fun status(): JSONObject {
        val hosts = ArrayList<String>()
        runCatching {
            for (network in NetworkInterface.getNetworkInterfaces()) {
                if (!network.isUp || network.isLoopback) continue
                for (address in network.inetAddresses) {
                    if (address is Inet4Address && address.isSiteLocalAddress) {
                        if (hosts.isEmpty() && Mdns.running) hosts.add("$name.local")
                        hosts.add(address.hostAddress.orEmpty())
                    }
                }
            }
        }
        val https = LanTls.mode
        val secure = JSONArray(if (https == "off") emptyList() else hosts.map { "https://$it:$port" })
        val addresses = if (https == "only") secure else JSONArray(hosts.map { "http://$it:$port" })
        return JSONObject().put("on", wanted).put("running", server != null).put("port", port).put("name", name)
            .put("named", Mdns.running).put("addresses", addresses).put("code", code)
            .put("pair", pairing).put("forget", forgetDays)
            .put("https", https).put("secure", secure)
            .put("root", (if (https == "off") null else LanTls.status()) ?: JSONObject.NULL)
    }

    /** A new root certificate in place of the old one (see [LanTls.renew]). */
    fun renewRoot(): JSONObject {
        LanTls.renew()
        return status()
    }

    @Synchronized
    fun start() {
        if (server != null || !wanted) return
        val socket = runCatching { ServerSocket(port) }.getOrElse {
            Engine.host.log("error", "Доступ с компьютера не запустился: порт $port занят")
            return
        }
        server = socket
        access.forget(forgetDays)
        Mdns.start(name)
        Pages.onBroadcast = { message -> push(message) }
        Thread({
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                workers.execute { runCatching { receive(client) } }
            }
        }, "axiko-lan-accept").apply { isDaemon = true }.start()
        // The root is made before the first browser asks for it: making its key takes a moment.
        if (LanTls.mode != "off") workers.execute { LanTls.status() }
        // Dead event streams are noticed only on a write, on either side: a ping every so often does it.
        Thread({
            while (server === socket) {
                Thread.sleep(PING_MS)
                push(null)
            }
        }, "axiko-lan-ping").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        Mdns.stop()
        Pages.onBroadcast = null
        streams.closeAll()
    }

    /**
     * Sends an event to every browser that listens; null is a keep-alive. Only queues it: the agent
     * that emits never waits for a browser (see EventStreams).
     */
    private fun push(message: String?) {
        streams.send(if (message == null) PING else "data: $message\n\n".toByteArray())
    }

    // ---- HTTP ---------------------------------------------------------------------------------

    private class Request(
        val method: String, val path: String, val query: Map<String, String>,
        val headers: Map<String, String>, val body: ByteArray, val bodyTooLarge: Boolean,
        /** The address as the browser sent it: the path with its query. */
        val target: String,
    )

    private fun pairs(text: String): Map<String, String> = text.split('&').filter { it.contains('=') }.associate {
        runCatching { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            .getOrDefault("" to "")
    }

    private fun read(input: InputStream): Request? {
        val head = StringBuilder()
        var matched = 0
        val end = "\r\n\r\n"
        while (matched < 4) {
            val byte = input.read()
            if (byte < 0 || head.length > 32_768) return null
            head.append(byte.toChar())
            matched = if (byte.toChar() == end[matched]) matched + 1 else if (byte.toChar() == '\r') 1 else 0
        }
        val lines = head.toString().trim().split("\r\n")
        val first = lines[0].split(' ')
        if (first.size < 2) return null
        val headers = lines.drop(1).filter { it.contains(':') }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val target = first[1]
        val path = URLDecoder.decode(target.substringBefore('?'), "UTF-8")
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val limit = when (path) {
            AUDIO_PATH -> AUDIO_BODY_LIMIT
            LISTEN_PATH -> LISTEN_BODY_LIMIT
            else -> null
        }
        val bodyTooLarge = limit != null && length > limit
        if (length < 0 || !bodyTooLarge && length > 64 * 1024 * 1024) return null
        val body = ByteArray(if (bodyTooLarge) 0 else length)
        var got = 0
        while (got < body.size) {
            val read = input.read(body, got, body.size - got)
            if (read < 0) return null
            got += read
        }
        return Request(first[0], path, pairs(target.substringAfter('?', "")), headers, body, bodyTooLarge, target)
    }

    private fun send(out: OutputStream, status: String, type: String, body: ByteArray, extra: String = "") {
        out.write(
            ("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n$extra\r\n").toByteArray(),
        )
        out.write(body)
        out.flush()
    }

    private fun audioError(out: OutputStream, status: String, message: String, extra: String = "") {
        val body = JSONObject().put("error", I18n.t(message)).toString()
        send(out, status, "application/json; charset=utf-8", body.toByteArray(), extra)
    }

    private fun serveAudio(out: OutputStream, request: Request) {
        if (request.method != "POST") {
            audioError(out, "405 Method Not Allowed", "Для озвучки нужен запрос POST", "Allow: POST\r\n")
            return
        }
        if (request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
            audioError(out, "415 Unsupported Media Type", "Для озвучки нужен JSON")
            return
        }
        if (request.bodyTooLarge) {
            audioError(out, "413 Content Too Large", "Текст слишком длинный для озвучки в браузере")
            return
        }
        val text = runCatching { JSONObject(request.body.toString(Charsets.UTF_8)).opt("text") as? String }.getOrNull()
        if (text == null || Tts.speakable(text).isBlank()) {
            audioError(out, "400 Bad Request", "Нечего озвучивать")
            return
        }
        if (text.length > Tts.BROWSER_TEXT_LIMIT) {
            audioError(out, "413 Content Too Large", "Текст слишком длинный для озвучки в браузере")
            return
        }
        if (!audioRequests.tryAcquire()) {
            audioError(out, "429 Too Many Requests", "Телефон уже готовит озвучку. Попробуйте ещё раз чуть позже.")
            return
        }
        try {
            val audio = try {
                Tts.browserAudio(text)
            } catch (error: Tts.BrowserAudioTooLarge) {
                audioError(out, "413 Content Too Large", error.message.orEmpty())
                return
            } catch (error: Exception) {
                audioError(out, "502 Bad Gateway", Vault.scrub(Engine.describe(error)).take(1_000))
                return
            }
            send(out, "200 OK", audio.type, audio.bytes, "X-Content-Type-Options: nosniff\r\n")
        } finally {
            audioRequests.release()
        }
    }

    /** Speech from the computer's microphone, recognized on the phone: `{text}`. */
    private fun serveListen(out: OutputStream, request: Request) {
        if (request.method != "POST") {
            audioError(out, "405 Method Not Allowed", "Для распознавания нужен запрос POST", "Allow: POST\r\n")
            return
        }
        val type = request.headers["content-type"].orEmpty().lowercase()
        if (type.substringBefore(';').trim() != "audio/l16" || !type.replace(" ", "").contains("rate=$LISTEN_RATE")) {
            audioError(out, "415 Unsupported Media Type", "Для распознавания нужен звук 16 кГц")
            return
        }
        if (request.bodyTooLarge) {
            audioError(out, "413 Content Too Large", "Запись длиннее минуты")
            return
        }
        if (request.body.size < LISTEN_RATE / 5) {
            audioError(out, "400 Bad Request", "Нечего распознавать")
            return
        }
        if (!listenRequests.tryAcquire()) {
            audioError(out, "429 Too Many Requests", "Телефон уже распознаёт речь. Попробуйте ещё раз чуть позже.")
            return
        }
        try {
            val body = request.body
            val samples = FloatArray(body.size / 2) { i ->
                ((body[2 * i].toInt() and 0xff) or (body[2 * i + 1].toInt() shl 8)).toShort() / 32768f
            }
            val text = try {
                app.axiko.voice.Stt.transcribe(samples)
            } catch (error: Exception) {
                // The shell's own words, without the class name before them.
                audioError(out, "503 Service Unavailable", (error.message ?: Engine.describe(error)).take(1_000))
                return
            }
            json(out, "200 OK", JSONObject().put("text", text.trim()))
        } finally {
            listenRequests.release()
        }
    }

    private val deskFiles by lazy {
        DeskFiles(
            Workspace.root,
            locate = { path, write -> Workspace.resolve(path, write) },
            allowedRoots = { listOfNotNull(Workspace.root, Drafts.active?.let { Drafts.files(it) }) },
            beforeWrite = { path ->
                if (Drafts.active == null) Workspace.snapshot("Перед сохранением из web: " + path)
            },
        )
    }

    private fun factoryHeader(value: String?): String = when (value) {
        "1" -> "Set-Cookie: " + FACTORY_COOKIE + "=1; Path=/; HttpOnly; SameSite=Lax\r\n"
        "0" -> "Set-Cookie: " + FACTORY_COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax\r\n"
        else -> ""
    }

    private fun factoryMode(request: Request): Boolean {
        if (Workspace.safeMode) return true
        if (request.query["factory"] == "1") return true
        if (request.query["factory"] == "0") return false
        return request.headers["cookie"].orEmpty().split(';').any { it.trim() == FACTORY_COOKIE + "=1" }
    }

    private fun refererPath(request: Request): String? =
        runCatching { URI(request.headers["referer"].orEmpty()).path }.getOrNull()

    /** Match the phone's draft resource handling, including absolute CSS/JS URLs in a preview. */
    private fun servePage(out: OutputStream, request: Request, factory: Boolean) {
        val draft = Drafts.of(request.path) ?: Drafts.of(refererPath(request))
        Drafts.within(draft) {
            val path = if (Drafts.of(request.path) != null) "/" + request.path.trimStart('/').substringAfter('/') else request.path
            val deskPath = DeskAssets.path(path, factory)
            val extra = factoryHeader(request.query["factory"])
            if (deskPath != null) {
                // Recovery also uses the factory kit and bundled libraries. Do not append the
                // owner's theme/decor or runtime translations to these known-working assets.
                val bytes = DeskAssets.read(deskPath, factory, { Workspace.resolve(it) }) { relative ->
                    runCatching { App.instance.assets.open("factory/" + relative).use { it.readBytes() } }.getOrNull()
                }
                if (bytes == null) {
                    send(out, "404 Not Found", "text/plain; charset=utf-8", "Файл web-интерфейса не найден.".toByteArray(), extra)
                } else {
                    val type = when (deskPath.substringAfterLast('.')) {
                        "html" -> "text/html; charset=utf-8"
                        "css" -> "text/css; charset=utf-8"
                        "js", "mjs" -> "text/javascript; charset=utf-8"
                        "json" -> "application/json; charset=utf-8"
                        "webmanifest" -> "application/manifest+json; charset=utf-8"
                        "svg" -> "image/svg+xml"
                        "png" -> "image/png"
                        else -> "application/octet-stream"
                    }
                    send(out, "200 OK", type, if (type.startsWith("text/html")) injectClient(bytes) else bytes, extra)
                }
            } else {
                val response = Pages.serve(path)
                val bytes = response.data.use { it.readBytes() }
                val type = response.mimeType + (response.encoding?.let { "; charset=" + it } ?: "")
                send(out, response.statusCode.toString() + " " + response.reasonPhrase, type,
                    if (response.mimeType == "text/html") injectClient(bytes) else bytes, extra)
            }
        }
    }

    private fun injectClient(bytes: ByteArray): ByteArray {
        val html = String(bytes, Charsets.UTF_8)
        if (Regex("<script\\b[^>]*\\bsrc\\s*=\\s*[\"']/__axiko/client\\.js(?:[?\"'])", RegexOption.IGNORE_CASE).containsMatchIn(html)) return bytes
        val tag = "<script src=\"/__axiko/client.js\"></script>"
        val doctype = Regex("^\\s*<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(html)
        return (if (doctype != null) html.replaceRange(doctype.range, doctype.value + tag) else tag + html).toByteArray()
    }

    // ---- getting in ---------------------------------------------------------------------------

    private fun cookieHeader(token: String, secure: Boolean): String {
        if (!secure) return "Set-Cookie: $COOKIE=$token; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax\r\n"
        access.secure(token)
        return "Set-Cookie: $SECURE_COOKIE=$token; Path=/; Max-Age=31536000; HttpOnly; Secure; SameSite=Lax\r\n"
    }

    private fun json(out: OutputStream, status: String, body: JSONObject, extra: String = "") =
        send(out, status, "application/json; charset=utf-8", body.toString().toByteArray(), extra)

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")

    private val signInTemplate by lazy { App.instance.assets.open("lan/signin.html").use { it.readBytes().decodeToString() } }

    /**
     * The page a browser that is not in gets, whatever it asked for. It belongs to the shell, not
     * to the workspace: an edit of the workspace cannot lock the owner out or change what an
     * outsider sees. Its texts are in the interface's language, its colours are the theme's.
     */
    private fun signInPage(wrong: Boolean, recovery: String?): String {
        val values = mapOf(
            "name" to escape(Agent.name),
            "lang" to I18n.language,
            "theme" to Themes.colors().replace("</", "<\\/"),
            "wrong" to if (wrong) "" else "hidden",
            "pair" to if (pairing) "" else "hidden",
            "factory" to (recovery?.let { "<input type=\"hidden\" name=\"factory\" value=\"$it\">" } ?: ""),
        )
        return Regex("\\{\\{(t:)?([^\\{\\}]+)\\}\\}").replace(signInTemplate) { slot ->
            if (slot.groupValues[1].isNotEmpty()) escape(I18n.t(slot.groupValues[2])) else values[slot.groupValues[2]] ?: ""
        }
    }

    private val INSTALL_ASSETS = mapOf(
        "/ui/desk/manifest.webmanifest" to "application/manifest+json; charset=utf-8",
        "/ui/desk/icon.svg" to "image/svg+xml",
        "/ui/desk/icon-192.png" to "image/png",
        "/ui/desk/icon-512.png" to "image/png",
    )

    private const val SIGNIN_HEADERS = "X-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n" +
        "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
        "connect-src 'self'; form-action 'self'; base-uri 'none'\r\n"

    /**
     * A browser that is not in. The key lets it in — typed into the form, or riding in the address
     * and then dropped from view. Or it asks, and hears the owner's answer by asking again.
     * Anything else gets the sign-in page.
     */
    private fun enter(out: OutputStream, request: Request, address: String, secure: Boolean) {
        val label = LanAccess.label(request.headers["user-agent"])
        val form = if (request.path == SIGNIN_PATH && request.method == "POST") pairs(String(request.body, Charsets.UTF_8)) else null
        val offered = form?.get("k") ?: request.query["k"]
        val recovery = (form?.get("factory") ?: request.query["factory"])?.takeIf { it == "1" || it == "0" }
        if (access.keyFits(address, offered, code)) {
            send(out, if (form != null) "303 See Other" else "302 Found", "text/plain", ByteArray(0),
                cookieHeader(access.open(label, address, "key"), secure) + factoryHeader(recovery) +
                    "Location: " + (if (recovery == null) "/" else "/?factory=$recovery") + "\r\n")
            return
        }
        // What a browser needs to install the hub as an app: the factory's name and icon, nothing of the owner's.
        INSTALL_ASSETS[request.path]?.let { type ->
            val bytes = runCatching { App.instance.assets.open("factory" + request.path).use { it.readBytes() } }.getOrNull()
            if (bytes != null) {
                send(out, "200 OK", type, bytes, "Cache-Control: max-age=86400\r\n")
                return
            }
        }
        when {
            request.path == AUDIO_PATH || request.path == LISTEN_PATH -> audioError(out, "401 Unauthorized", "Нужно войти снова.")
            request.path == PAIR_PATH && request.method == "POST" && request.query.containsKey("id") -> {
                // The browser gave up waiting.
                access.cancel(request.query["id"].orEmpty())
                json(out, "200 OK", JSONObject().put("state", LanAccess.GONE))
            }
            request.path == PAIR_PATH && request.method == "POST" -> {
                if (!pairing) {
                    json(out, "403 Forbidden", JSONObject().put("error", I18n.t("Вход через телефон выключен")))
                    return
                }
                try {
                    val ask = access.ask(label, address)
                    json(out, "200 OK", JSONObject().put("id", ask.id).put("code", ask.code).put("ttl", LanAccess.ASK_TTL))
                } catch (refused: LanAccess.Refused) {
                    json(out, "429 Too Many Requests", JSONObject().put("error", I18n.t(refused.message.orEmpty())))
                }
            }
            request.path == PAIR_PATH -> {
                val (state, token) = access.poll(request.query["id"].orEmpty())
                json(out, "200 OK", JSONObject().put("state", state), token?.let { cookieHeader(it, secure) }.orEmpty())
            }
            else -> send(out, "401 Unauthorized", "text/html; charset=utf-8", signInPage(offered != null, recovery).toByteArray(), SIGNIN_HEADERS)
        }
    }

    /** A connection as it comes: plain, or encrypted when its first byte says so. */
    private fun receive(client: Socket) {
        client.soTimeout = 30_000
        val encrypted = LanTls.mode != "off" && runCatching { LanTls.speaksTls(client, 30_000) }.getOrDefault(false)
        val socket = if (!encrypted) client else runCatching { LanTls.wrap(client, name) }.getOrElse {
            // A browser that does not trust the phone's root hangs up in the middle of the greeting.
            runCatching { client.close() }
            return
        }
        serve(socket, encrypted)
    }

    private val HOST = Regex("[A-Za-z0-9.-]{1,253}(:\\d{1,5})?")

    private fun serve(socket: Socket, secure: Boolean) {
        socket.use {
            socket.soTimeout = 30_000
            val out = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream())
            val request = read(input) ?: return
            val address = socket.inetAddress?.hostAddress.orEmpty()

            // The root's certificate is for anyone to take: it says nothing that a visit by HTTPS does not show.
            if (request.path == ROOT_PATH && request.method == "GET" && LanTls.mode != "off") {
                val bytes = runCatching { LanTls.certificate() }.getOrNull()
                if (bytes == null) send(out, "404 Not Found", "text/plain", ByteArray(0))
                else send(out, "200 OK", "application/x-x509-ca-cert", bytes,
                    "Content-Disposition: attachment; filename=\"axiko-root.crt\"\r\nX-Content-Type-Options: nosniff\r\n")
                return
            }
            // With HTTPS alone wanted, a plain request is shown the way and told nothing else.
            if (!secure && LanTls.mode == "only") {
                val host = request.headers["host"].orEmpty()
                if (!HOST.matches(host)) send(out, "400 Bad Request", "text/plain", ByteArray(0))
                else send(out, "308 Permanent Redirect", "text/plain", ByteArray(0),
                    "Location: https://$host${request.target.takeIf { it.startsWith("/") } ?: "/"}\r\n")
                return
            }

            val cookies = request.headers["cookie"].orEmpty().split(';').map { it.trim() }
            val cookie = cookies.firstOrNull { it.startsWith("$COOKIE=") }?.substringAfter('=')
            val own = if (secure) cookies.firstOrNull { it.startsWith("$SECURE_COOKIE=") }?.substringAfter('=') else null
            // A browser that signed in by HTTP stays in when it moves to HTTPS; the other way it does not.
            val session = (access.find(own) ?: access.find(cookie))?.takeIf { secure || !it.secure }
            val known = session != null
            val factory = factoryMode(request)
            val page = request.method == "GET" && request.path != "/mcp" && !request.path.startsWith("/__axiko/")

            // A browser let in before browsers had sessions gets one and comes back with it.
            if (!known && page && cookie == pass) {
                val back = request.target.takeIf { it.startsWith("/") && !it.startsWith("//") } ?: "/"
                send(out, "302 Found", "text/plain", ByteArray(0),
                    cookieHeader(access.open(LanAccess.label(request.headers["user-agent"]), address, "before"), secure) + "Location: $back\r\n")
                return
            }

            // Agents on other machines come in by the MCP door, with the code as a bearer token.
            if (request.path == "/mcp") {
                val token = request.headers["authorization"]?.removePrefix("Bearer ")?.trim() ?: request.query["k"]
                // A key the owner chose may be short: guessing it is made slow.
                if (!known && !access.keyFits(address, token, code)) {
                    send(out, "401 Unauthorized", "application/json", "{\"error\":\"unauthorized\"}".toByteArray(), "WWW-Authenticate: Bearer\r\n")
                } else if (request.method != "POST") {
                    send(out, "405 Method Not Allowed", "text/plain", ByteArray(0), "Allow: POST\r\n")
                } else {
                    socket.soTimeout = 0
                    val answer = runCatching { mcp(JSONObject(String(request.body))) }.getOrElse {
                        JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL)
                            .put("error", JSONObject().put("code", -32700).put("message", Engine.describe(it)))
                    }
                    if (answer == null) send(out, "202 Accepted", "text/plain", ByteArray(0))
                    else send(out, "200 OK", "application/json; charset=utf-8", answer.toString().toByteArray())
                }
                return
            }

            if (request.path == SIGNOUT_PATH && request.method == "POST") {
                session?.let { access.close(it.id) }
                send(out, "303 See Other", "text/plain", ByteArray(0),
                    "Set-Cookie: $COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax\r\n" +
                        (if (secure) "Set-Cookie: $SECURE_COOKIE=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax\r\n" else "") +
                        "Location: /\r\n")
                return
            }
            if (session == null) {
                enter(out, request, address, secure)
                return
            }
            // A key that rode in the address of a browser already in is dropped from view.
            if (page && request.query.containsKey("k")) {
                val recovery = request.query["factory"]?.takeIf { it == "1" || it == "0" }
                send(out, "302 Found", "text/plain", ByteArray(0),
                    factoryHeader(recovery) + "Location: " + (if (recovery == null) "/" else "/?factory=$recovery") + "\r\n")
                return
            }

            when {
                request.path == AUDIO_PATH -> serveAudio(out, request)
                request.path == LISTEN_PATH -> {
                    socket.soTimeout = 0
                    serveListen(out, request)
                }
                // The phone's screen, frame after frame, for as long as the browser looks (see Cast).
                request.path == SCREEN_PATH && request.method == "GET" -> {
                    socket.soTimeout = 0
                    app.axiko.sense.Cast.stream(out)
                }
                // The phone's camera, frame after frame, for as long as the browser looks (see PhoneCamera).
                request.path == CAMERA_PATH && request.method == "GET" -> {
                    socket.soTimeout = 0
                    app.axiko.sense.PhoneCamera.stream(out, request.query["facing"])
                }
                // A file of the phone's shared storage down to the browser (see PhoneFiles).
                request.path == PHONE_FILE_PATH && request.method == "GET" -> {
                    socket.soTimeout = 0
                    app.axiko.sense.PhoneFiles.serve(out, request.query["path"].orEmpty(), request.query["inline"] == "1")
                }
                // A part of a file from the browser; only the hub's own pages may send one.
                request.path == PHONE_FILE_PATH && request.method == "POST" -> {
                    val origin = request.headers["origin"]?.substringAfter("://")
                    if (origin != null && origin != request.headers["host"]) {
                        send(out, "403 Forbidden", "text/plain", ByteArray(0))
                    } else {
                        val answer = runCatching {
                            app.axiko.sense.PhoneFiles.receive(
                                request.query["path"].orEmpty(),
                                request.query["offset"]?.toLongOrNull() ?: 0L,
                                request.query["last"] == "1",
                                request.body,
                            )
                        }.fold({ JSONObject().put("ok", true).put("result", it) }, { JSONObject().put("error", Engine.describe(it)) })
                        send(out, "200 OK", "application/json; charset=utf-8", answer.toString().toByteArray())
                    }
                }
                // The Linux desktop: the browser's WebSocket goes on to the VNC server (see Desktop).
                request.path == DESKTOP_PATH -> {
                    val key = request.headers["sec-websocket-key"]
                    val origin = request.headers["origin"]?.substringAfter("://")
                    when {
                        !request.headers["upgrade"].equals("websocket", ignoreCase = true) || key == null ->
                            send(out, "426 Upgrade Required", "text/plain", ByteArray(0), "Upgrade: websocket\r\n")
                        // A page of another site may open a WebSocket with the owner's cookie: only the hub's own is let through.
                        origin == null || origin != request.headers["host"] -> send(out, "403 Forbidden", "text/plain", ByteArray(0))
                        else -> {
                            socket.soTimeout = 0
                            val offered = request.headers["sec-websocket-protocol"].orEmpty().split(',').map { it.trim() }
                            Desktop.bridge(WebSocket.open(input, out, key, offered.firstOrNull { it == "binary" }))
                        }
                    }
                }
                request.path == "/__axiko/events" -> {
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                    out.flush()
                    socket.soTimeout = 0
                    val listener = streams.add(out, HELLO) { runCatching { socket.close() } }
                    // Held open until the browser leaves: reading notices that.
                    runCatching { while (socket.getInputStream().read() >= 0) Unit }
                    listener.cut()
                }
                request.path == "/__axiko/rpc" && request.method == "POST" -> {
                    val answer = JSONObject()
                    try {
                        val payload = JSONObject(String(request.body))
                        val result = rpc(payload, factory, refererPath(request), session.id)
                        answer.put("ok", true)
                        if (result != null) answer.put("result", result)
                    } catch (error: Throwable) {
                        answer.put("error", Engine.describe(error))
                        if (error is DeskFiles.Conflict) {
                            answer.put("code", "conflict").put("revision", error.actualRevision ?: JSONObject.NULL)
                        }
                        if (error is DeskFiles.Missing) answer.put("code", "not_found")
                    }
                    send(out, "200 OK", "application/json; charset=utf-8", answer.toString().toByteArray())
                }
                else -> servePage(out, request, factory)
            }
        }
    }

    // ---- the phone as an MCP server ---------------------------------------------------------------

    private const val MCP_VERSION = "2025-06-18"

    /**
     * One JSON-RPC message of the Model Context Protocol (Streamable HTTP, without sessions:
     * every request stands alone). Agents on the owner's other machines get the phone's tools —
     * its notifications, its screen, its files and modules, its shell — and can give the phone's
     * own agent a task. Returns null for a notification, which takes no answer.
     */
    private fun mcp(message: JSONObject): JSONObject? {
        if (!message.has("id")) return null
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", message.get("id"))
        fun fail(code: Int, text: String) = reply.put("error", JSONObject().put("code", code).put("message", text))
        val params = message.optJSONObject("params") ?: JSONObject()
        return when (message.optString("method")) {
            "initialize" -> reply.put(
                "result",
                JSONObject().put("protocolVersion", params.optString("protocolVersion").ifBlank { MCP_VERSION })
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("serverInfo", JSONObject().put("name", "axiko-phone").put("title", "Axiko на телефоне").put("version", "1"))
                    .put(
                        "instructions",
                        "Телефон владельца и приложение Axiko на нём. Инструменты phone_* читают экран и уведомления и действуют в приложениях, " +
                            "fs_* и js_eval работают с рабочей папкой Axiko (модули, данные), shell выполняет команды на телефоне, " +
                            "base_find отвечает по личным данным владельца, axiko_ask поручает задачу агенту на телефоне.",
                    ),
            )
            "ping" -> reply.put("result", JSONObject())
            "tools/list" -> {
                val tools = JSONArray()
                tools.put(
                    JSONObject().put("name", "axiko_ask")
                        .put("description", "Поручить задачу агенту Axiko на телефоне и получить его ответ. Он знает приложение, его модули и данные владельца и сам пользуется инструментами телефона.")
                        .put(
                            "inputSchema",
                            JSONObject("""{"type":"object","properties":{"task":{"type":"string","description":"Что сделать или узнать"},"agent":{"type":"string","description":"Кому; по умолчанию основной агент"}},"required":["task"]}"""),
                        ),
                )
                for (tool in Tools.offered()) {
                    tools.put(JSONObject().put("name", tool.getString("name")).put("description", tool.optString("description")).put("inputSchema", tool.getJSONObject("parameters")))
                }
                reply.put("result", JSONObject().put("tools", tools))
            }
            "tools/call" -> {
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                val content = JSONArray()
                var failed = false
                if (name == "axiko_ask") {
                    val answer = runCatching { Agent.run(args.optString("agent").ifBlank { Agent.MAIN }, args.getString("task")) }
                    failed = answer.isFailure
                    content.put(JSONObject().put("type", "text").put("text", answer.getOrElse { Engine.describe(it) }.ifBlank { "(пустой ответ)" }))
                } else if (Tools.offered().none { it.getString("name") == name }) {
                    return fail(-32602, "Нет инструмента $name")
                } else {
                    val images = ArrayList<String>()
                    val result = Tools.run(name, args.toString(), Conversation(Agent.MAIN, lasting = false, parent = null), images)
                    failed = !result.ok
                    content.put(JSONObject().put("type", "text").put("text", result.text))
                    images.forEach { content.put(JSONObject().put("type", "image").put("data", it).put("mimeType", "image/jpeg")) }
                }
                reply.put("result", JSONObject().put("content", content).put("isError", failed))
            }
            else -> fail(-32601, "Метод не поддерживается: ${message.optString("method")}")
        }
    }

    private fun draftFrom(path: String?): String? {
        val raw = path.orEmpty().trimStart('/')
        if (!raw.startsWith('~')) return null
        return raw.substring(1).substringBefore('/').substringBefore('?').takeIf { it.isNotEmpty() }
    }

    /** A preview's calls use the same draft as its HTML and absolute CSS/JS resources. */
    private fun rpc(request: JSONObject, factory: Boolean, referer: String?, session: String): String? {
        val draft = if (request.has("draft")) {
            request.opt("draft")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
        } else {
            draftFrom(request.optString("where")) ?: draftFrom(referer)
        }
        require(draft == null || Drafts.exists(draft)) { "Черновик уже недоступен. Откройте рабочую версию." }
        return Drafts.within(draft) { rpcInWorkspace(request, factory, session) }
    }

    private val browserVoicePattern = Regex("web-[a-z0-9-]{1,48}")

    private fun browserVoice(client: String): String = client.takeIf(browserVoicePattern::matches).orEmpty()

    /** The phone's ordinary bridge plus the revision-aware web editor operations. */
    private fun rpcInWorkspace(request: JSONObject, factory: Boolean, session: String): String? = when (request.optString("op")) {
        "desk.read" -> deskFiles.read(request.getString("path")).json().toString()
        "desk.write" -> {
            require(request.has("expectedRevision")) { "Не указана версия открытого файла. Перечитайте его перед сохранением." }
            val expected = request.opt("expectedRevision")?.takeIf { it != JSONObject.NULL }?.toString()
            val entry = deskFiles.write(request.getString("path"), request.getString("text"), expected)
            val changed = JSONObject().put("path", entry.path).put("revision", entry.revision)
                .put("draft", Drafts.active ?: JSONObject.NULL)
            Pages.broadcast("workspace.changed", changed.toString())
            if (Drafts.active == null) {
                if (entry.path.startsWith("ui/nav")) Pages.broadcast("nav", "null")
                if (entry.path.startsWith("themes/")) Themes.changed()
                if (entry.path.startsWith("ui/mascot/") || entry.path.startsWith("ui/button/")) Pages.broadcast("mascot", "null")
            }
            entry.json().toString()
        }
        "desk.status" -> JSONObject().put("name", Agent.name).put("host", name).put("protocol", 1)
            .put("version", runCatching { App.instance.packageManager.getPackageInfo(App.instance.packageName, 0).versionName }.getOrDefault(""))
            .put("factory", factory).put("device", android.os.Build.MODEL)
            .put("capabilities", JSONArray(listOf("editable.hub", "files.revisions", "draft.rpc", "factory.recovery", "sessions")))
            .put("session", session).toString()
        "native" -> {
            val method = request.getString("method")
            val args = JSONArray(request.optString("args", "[]"))
            when (method) {
                "agent.send" -> {
                    // "This screen" and spoken replies belong to the requesting browser.
                    val thread = if (args.isNull(2)) null else args.optString(2).takeIf { it.isNotBlank() }
                    Native.encode(
                        Agent.chat(args.getString(0), thread).send(
                            args.getString(1),
                            if (args.optBoolean(3, false)) Inbox.take() else emptyList(),
                            request.optString("where").takeIf { it.isNotBlank() && !it.startsWith("ui/home/") },
                            Native.steer(args, 4),
                            browserVoice = browserVoice(args.optString(5)),
                        ),
                    )
                }
                "agent.retry", "agent.stop" -> {
                    val thread = if (args.isNull(1)) null else args.optString(1).takeIf { it.isNotBlank() }
                    val chat = Agent.chat(args.getString(0), thread)
                    Native.encode(
                        if (method == "agent.retry") chat.retry(browserVoice(args.optString(2)), args.opt(3) as? String)
                        else chat.stop(phoneVoice = false),
                    )
                }
                "chat.work.goal" -> {
                    val thread = (args.opt(1) as? String)?.takeIf { it.isNotBlank() }
                    val chat = Agent.chat(args.getString(0), thread)
                    Native.encode(chat.workGoal(args.getString(2), args.optJSONObject(3) ?: JSONObject(), browserVoice(args.optString(4))))
                }
                else -> Native.encode(Native.call(method, args))
            }
        }
        "call" -> Engine.rpc(request.getString("path"), request.getString("fn"), request.optString("args", "[]"))
        "eval" -> Engine.call("__evalJson", request.getString("code")) as String?
        else -> throw IllegalArgumentException("Неизвестный запрос")
    }
}
