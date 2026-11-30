package app.axiko.sense

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.agent.Agent
import app.axiko.core.Engine
import app.axiko.core.EngineService
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * Ways into the app from outside it: the text-selection menu, sharing into a module, `axiko://`
 * links and calls from other apps (Tasker, Home Assistant, launchers). Everything that comes
 * in uninvited by the owner's own screens is checked here before it reaches the engine.
 */

/** "Axiko" in the menu that appears over selected text: the text waits in the chat like a shared one. */
class TextMenu : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (!text.isNullOrBlank()) Outside.toChat(this, text)
        finish()
    }
}

/** The entry for `axiko://open/…`, `axiko://ask?text=…` and `axiko://call/<module>/<fn>?args=…&key=…`. */
class LinkEntry : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri != null) when (uri.host) {
            "open" -> Outside.screenPath(uri)?.let { path ->
                startActivity(Intent(this, MainActivity::class.java).putExtra("open", path))
            }
            "ask" -> uri.getQueryParameter("text")?.takeIf { it.isNotBlank() }?.let { Outside.toChat(this, it) }
            "call" -> {
                val parts = uri.pathSegments
                if (parts.size == 2) {
                    EngineService.start(this)
                    Outside.call(parts[0], parts[1], uri.getQueryParameter("args") ?: "[]", uri.getQueryParameter("key"))
                }
            }
        }
        finish()
    }
}

/** Calls from other apps: `app.axiko.CALL` (module, fn, args, key) and `app.axiko.ASK` (text, agent, key). */
class OutsideCall : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra("key")
        when (intent.action) {
            Outside.ACTION_CALL -> {
                EngineService.start(context)
                Outside.call(
                    intent.getStringExtra("module").orEmpty(), intent.getStringExtra("fn").orEmpty(),
                    intent.getStringExtra("args") ?: "[]", key,
                )
            }
            Outside.ACTION_ASK -> {
                EngineService.start(context)
                Outside.ask(intent.getStringExtra("text").orEmpty(), intent.getStringExtra("agent"), key)
            }
        }
    }
}

object Outside {
    const val ACTION_CALL = "app.axiko.CALL"
    const val ACTION_ASK = "app.axiko.ASK"
    private const val ON = "outside.calls"
    private const val KEY = "outside.key"

    private val MODULE = Regex("[A-Za-z0-9_-]+")
    private val FUNCTION = Regex("[A-Za-z_$][A-Za-z0-9_$]*")
    private val SCREEN = Regex("(modules|ui)/[^?#]*\\.html([?#].*)?")

    /** Hands a text to the app the way a share does, so it waits in the chat. */
    fun toChat(context: Context, text: String) {
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** The workspace screen an `axiko://open/…` link names, or null when it is not a screen of modules or ui. */
    fun screenPath(uri: Uri): String? {
        val path = uri.path?.trimStart('/').orEmpty()
        val tail = uri.encodedQuery?.let { "?$it" }.orEmpty() + uri.fragment?.let { "#$it" }.orEmpty()
        return screenPath(path + tail)
    }

    /** The pure part of [screenPath]: a path with an optional query or fragment. */
    fun screenPath(path: String): String? {
        if (!SCREEN.matches(path)) return null
        val file = path.substringBefore('?').substringBefore('#')
        if (file.split('/').any { it == ".." || it == "." || it.isEmpty() } || '\\' in file) return null
        return path
    }

    // ---- outside calls ----------------------------------------------------------------------

    val enabled: Boolean get() = App.prefs.getString(ON, "off") == "on"

    private fun key(): String = App.prefs.getString(KEY, "").orEmpty()

    /** Calls are on and the key is the owner's; a refusal is logged and does nothing else. */
    private fun allowed(what: String, given: String?): Boolean {
        val ok = enabled && key().isNotEmpty() && given != null && sameKey(key(), given)
        if (!ok) Engine.host.log("warn", "Outside $what refused: " + if (enabled) "wrong key" else "outside calls are off")
        return ok
    }

    /** Compared in constant time, so the key cannot be guessed character by character. */
    private fun sameKey(expected: String, given: String): Boolean =
        java.security.MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())

    /** `modules/<module>/main.js`'s function `fn` with the arguments, in the background. */
    fun call(module: String, fn: String, args: String, key: String?) {
        if (!allowed("call", key)) return
        if (!MODULE.matches(module) || !FUNCTION.matches(fn)) {
            Engine.host.log("warn", "Outside call refused: bad module or function name")
            return
        }
        val list = runCatching { JSONArray(args).toString() }.getOrNull()
        if (list == null) {
            Engine.host.log("warn", "Outside call refused: args is not a JSON array")
            return
        }
        Engine.pool.execute {
            runCatching { Engine.rpc("modules/$module/main.js", fn, list) }
                .onFailure { Engine.host.log("error", "Outside call $module.$fn: " + Engine.describe(it)) }
        }
    }

    /** A message to an agent (the main one by default); the answer comes as the usual notification. */
    fun ask(text: String, agent: String?, key: String?) {
        if (!allowed("ask", key) || text.isBlank()) return
        val id = agent?.takeIf { it.isNotBlank() } ?: Agent.MAIN
        Engine.pool.execute {
            runCatching { Agent.chat(id).send(text) }
                .onFailure { Engine.host.log("error", "Outside ask $id: " + Engine.describe(it)) }
        }
    }

    // ---- the switch and the key (Settings) --------------------------------------------------

    fun status(): JSONObject = JSONObject().put("on", enabled).put("key", key())

    fun set(on: Boolean): JSONObject {
        val edit = App.prefs.edit().putString(ON, if (on) "on" else "off")
        if (on && key().isEmpty()) edit.putString(KEY, newKey())
        edit.apply()
        return status()
    }

    fun rekey(): JSONObject {
        App.prefs.edit().putString(KEY, newKey()).apply()
        return status()
    }

    private fun newKey(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** The native calls `outside.status`, `outside.set` and `outside.rekey`. */
    fun native(method: String, args: JSONArray): Any = when (method) {
        "outside.set" -> set(args.getBoolean(0))
        "outside.rekey" -> rekey()
        else -> status()
    }
}

/** Sharing into a module: a module that lists mime patterns under `accepts` takes what is shared as `receive(items)`. */
object ShareIn {
    class Target(val id: String, val title: String)

    /** Whether a mime pattern (a whole family like `image` plus a star, the any-type pattern, or an exact type) covers a type. */
    fun matches(pattern: String, type: String): Boolean {
        val want = pattern.trim().lowercase()
        val have = type.trim().lowercase()
        if (want.isEmpty() || have.isEmpty()) return false
        if (want == "*/*" || want == "*") return true
        if (want.endsWith("/*")) return have.substringBefore('/') == want.removeSuffix("/*")
        return want == have
    }

    /** Whether a module that accepts [patterns] takes every one of [types]. */
    fun acceptsAll(patterns: List<String>, types: List<String>): Boolean =
        types.isNotEmpty() && types.all { type -> patterns.any { matches(it, type) } }

    /** The type of every part of a share: text is `text/plain`, a stream has the type its provider gives. */
    fun typesOf(context: Context, text: String?, streams: List<Uri>): List<String> =
        (if (text.isNullOrBlank()) emptyList() else listOf("text/plain")) +
            streams.map { context.contentResolver.getType(it) ?: "application/octet-stream" }

    /** The modules that take all of [types], by title. */
    fun targets(types: List<String>): List<Target> {
        val folders = File(Workspace.root, "modules").listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
        return folders.mapNotNull { folder ->
            runCatching {
                val manifest = JSONObject(File(folder, "module.json").readText())
                val accepts = manifest.optJSONArray("accepts") ?: return@runCatching null
                val patterns = (0 until accepts.length()).map { accepts.optString(it) }
                if (!acceptsAll(patterns, types)) return@runCatching null
                Target(folder.name, manifest.optString("title").ifBlank { folder.name })
            }.getOrNull()
        }
    }

    /**
     * Copies the files into the module's inbox, calls its `receive(items)` and returns the screen
     * to open. Runs off the UI thread; an error is thrown for the caller to show.
     */
    fun deliver(context: Context, module: String, text: String?, streams: List<Uri>): String {
        val items = JSONArray()
        if (!text.isNullOrBlank()) items.put(JSONObject().put("type", "text/plain").put("text", text))
        val stamp = System.currentTimeMillis()
        for ((index, uri) in streams.withIndex()) {
            val resolver = context.contentResolver
            var name = uri.lastPathSegment ?: "file"
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.let { name = it }
                }
            }
            val safe = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80).ifBlank { "file" }
            val path = "modules/$module/data/inbox/$stamp-$index-$safe"
            val target = Workspace.resolve(path, write = true)
            target.parentFile?.mkdirs()
            val input = resolver.openInputStream(uri) ?: error(app.axiko.core.I18n.t("Нельзя прочитать $name"))
            input.use { source -> target.outputStream().use { source.copyTo(it) } }
            items.put(
                JSONObject().put("type", resolver.getType(uri) ?: "application/octet-stream")
                    .put("name", name).put("path", path),
            )
        }
        val answer = Engine.rpc("modules/$module/main.js", "receive", JSONArray().put(items).toString())
        val open = runCatching { JSONObject(answer.orEmpty()).optString("open") }.getOrDefault("")
        return open.ifBlank { "modules/$module/ui/index.html" }
    }
}
