package app.axiko.agent

import android.content.Intent
import android.graphics.Bitmap
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.util.Base64
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.core.Pages
import app.axiko.core.Workspace
import app.axiko.sense.WidgetFace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Artifacts: pages made for one occasion — a report, a comparison, a gallery of what was
 * generated, a calculator for one question. Each is a folder `artifacts/<id>/` of the workspace
 * with an `index.html` and whatever that page needs next to it. It is a page like a module's,
 * with `window.axiko` and the kit, but it is not a module: no tile on the home screen, nothing
 * that runs in the background, no place in the store. The owner finds them on the "Artifacts"
 * screen and in the chat that made them.
 *
 * `artifact.json` in the folder holds the title and the time it was made; a folder without one
 * is an artifact all the same, named after the folder.
 *
 * The folders are watched: when a file of an artifact changes — the agent rewrote the page, a
 * routine refreshed the data beside it — every open page of that artifact is told at once
 * (`artifact.changed`, see engine/page.js: the page is loaded anew unless it takes the change
 * itself), and its preview is made again.
 */
object Artifacts {
    private const val ROOT = "artifacts"
    private const val MAX_HTML = 4 * 1024 * 1024
    private const val MAX_DOWNLOAD = 5L * 1024 * 1024
    private val ID = Regex("[a-z0-9][a-z0-9_-]{0,63}")

    private fun folder(id: String): File {
        require(ID.matches(id)) { "Имя артефакта: латинские буквы в нижнем регистре, цифры, дефис и подчёркивание, до 64 знаков." }
        return File(Workspace.root, "$ROOT/$id")
    }

    private fun meta(dir: File): JSONObject =
        runCatching { JSONObject(File(dir, "artifact.json").readText()) }.getOrDefault(JSONObject())

    private fun entry(dir: File): JSONObject? {
        val page = File(dir, "index.html")
        if (!page.isFile || !ID.matches(dir.name)) return null
        val meta = meta(dir)
        val files = dir.walkTopDown().filter { it.isFile && it.name != "artifact.json" }.toList()
        return JSONObject()
            .put("id", dir.name)
            .put("title", meta.optString("title").ifBlank { dir.name })
            .put("created", meta.optLong("created", page.lastModified()))
            .put("updated", files.maxOf { it.lastModified() })
            .put("bytes", files.sumOf { it.length() })
            .put("files", files.size)
            .put("path", "$ROOT/${dir.name}/index.html")
    }

    /** Every artifact, the one touched last first. */
    fun list(): JSONArray {
        val all = File(Workspace.root, ROOT).listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { entry(it) }
        return JSONArray(all.sortedByDescending { it.getLong("updated") })
    }

    fun get(id: String): JSONObject = entry(folder(id)) ?: error("Нет такого артефакта: $id")

    /** The id in `artifacts/<id>`, `artifacts/<id>/index.html` or a bare id. */
    fun idOf(path: String): String {
        val parts = path.trim().trim('/').split('/')
        return when {
            parts.size == 1 -> parts[0]
            parts[0] == ROOT && (parts.size == 2 || parts.size == 3 && parts[2] == "index.html") -> parts[1]
            else -> throw IllegalArgumentException("Артефакт — это страница artifacts/<id>/index.html.")
        }
    }

    /** Gives a page that is already written its title (and its time of making, once). */
    fun register(id: String, title: String?): JSONObject {
        val dir = folder(id)
        require(File(dir, "index.html").isFile) { "Сначала запишите страницу artifacts/$id/index.html." }
        val meta = meta(dir)
        if (!title.isNullOrBlank()) meta.put("title", title.trim().take(180))
        if (!meta.has("created")) meta.put("created", System.currentTimeMillis())
        File(dir, "artifact.json").writeText(meta.toString(1))
        follow(id)
        Pages.broadcast("artifacts", "null")
        return get(id)
    }

    /** A name for a new artifact: the Latin letters and digits of the title, or the time. */
    private fun newId(title: String): String {
        val words = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).trim('-')
        val base = words.ifEmpty { "page-" + java.lang.Long.toString(System.currentTimeMillis() / 1000, 36) }
        var id = base
        var count = 1
        while (folder(id).exists()) id = base + "-" + (++count)
        return id
    }

    /** Writes `{ title, html }` as the artifact [id] (a new one without an id); the html may be left out to rename. */
    fun save(id: String?, spec: JSONObject): JSONObject {
        val title = spec.optString("title").trim()
        val name = id?.takeIf { it.isNotBlank() } ?: newId(title)
        val dir = folder(name)
        if (spec.has("html") && !spec.isNull("html")) {
            val html = spec.getString("html")
            require(html.length <= MAX_HTML) { "Страница артефакта слишком велика: картинки и данные положите файлами рядом с ней." }
            dir.mkdirs()
            File(dir, "index.html").writeText(html)
        }
        return register(name, title)
    }

    fun remove(id: String): Boolean {
        val dir = folder(id)
        if (!dir.isDirectory) return false
        val done = dir.deleteRecursively()
        Pages.broadcast("artifacts", "null")
        return done
    }

    /** Shows the artifact: over the chat on a phone, next to a docked chat on a wide screen. */
    fun open(id: String): Boolean {
        val path = get(id).getString("path")
        val activity = MainActivity.current
        if (activity != null && MainActivity.visible) {
            activity.showPage(path)
        } else {
            App.instance.startActivity(
                Intent(App.instance, MainActivity::class.java).setAction("app.axiko.OPEN.artifact").putExtra("open", path)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        return true
    }

    /** Hands the artifact to another app on the phone. */
    fun share(id: String): Boolean = packed(id) { file ->
        ChatCards.share(file, get(id).getString("title"))
        true
    }

    /** The artifact as a file for the browser hub to save on the computer. */
    fun download(id: String): JSONObject = packed(id) { file ->
        require(file.length() <= MAX_DOWNLOAD) { "Для сохранения в браузере артефакт должен быть меньше 5 МБ." }
        val type = if (file.extension == "zip") "application/zip" else "text/html"
        JSONObject().put("name", file.name)
            .put("download", "data:$type;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
    }

    /** The page alone when it is all there is, the folder as a zip otherwise. */
    private fun <T> packed(id: String, use: (File) -> T): T {
        val dir = folder(id)
        val files = dir.walkTopDown().filter { it.isFile && it.name != "artifact.json" }.toList()
        val build = File(App.instance.cacheDir, "artifact-build").apply { deleteRecursively(); mkdirs() }
        val out = if (files.size == 1) {
            File(build, "$id.html").also { File(dir, "index.html").copyTo(it) }
        } else {
            File(build, "$id.zip").also { zip ->
                ZipOutputStream(zip.outputStream().buffered()).use { stream ->
                    for (file in files) {
                        stream.putNextEntry(ZipEntry(id + "/" + file.relativeTo(dir).invariantSeparatorsPath))
                        file.inputStream().use { it.copyTo(stream) }
                        stream.closeEntry()
                    }
                }
            }
        }
        try {
            return use(out)
        } finally {
            build.deleteRecursively()
        }
    }

    // ---- watching -----------------------------------------------------------------------------

    private const val CHANGES = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or
        FileObserver.DELETE or FileObserver.CREATE
    private const val SETTLE_MS = 250L
    private val main = Handler(Looper.getMainLooper())
    private val observers = HashMap<String, FileObserver>()
    private val waiting = HashMap<String, MutableSet<String>>()

    /** Starts following the artifacts' folders; safe to call again. */
    @Synchronized
    fun watch() {
        val root = File(Workspace.root, ROOT)
        root.mkdirs()
        if (ROOT !in observers) {
            observers[ROOT] = object : FileObserver(root, CHANGES) {
                override fun onEvent(event: Int, name: String?) {
                    val id = name?.takeIf { ID.matches(it) } ?: return
                    follow(id)
                    changed(id, "")
                }
            }.also { it.startWatching() }
        }
        root.listFiles().orEmpty().filter { it.isDirectory && ID.matches(it.name) }.forEach { follow(it.name) }
    }

    /** Watches the artifact's folder and the folders inside it (a FileObserver sees one folder, not a tree). */
    @Synchronized
    private fun follow(id: String) {
        val top = File(Workspace.root, "$ROOT/$id")
        observers.keys.filter { it.startsWith("$ROOT/$id/") || it == "$ROOT/$id" }
            .filter { !File(Workspace.root, it).isDirectory }.forEach { observers.remove(it)?.stopWatching() }
        if (!top.isDirectory) return
        top.walkTopDown().filter { it.isDirectory }.take(40).forEach { dir ->
            val key = "$ROOT/$id" + dir.path.removePrefix(top.path).replace(File.separatorChar, '/')
            if (key in observers) return@forEach
            observers[key] = object : FileObserver(dir, CHANGES) {
                override fun onEvent(event: Int, name: String?) {
                    name ?: return
                    val inside = (key.removePrefix("$ROOT/$id").trimStart('/') + "/" + name).trimStart('/')
                    if (File(dir, name).isDirectory) follow(id)
                    changed(id, inside)
                }
            }.also { it.startWatching() }
        }
    }

    /** A file of the artifact changed: its pages and the list hear of it once the writing has settled. */
    private fun changed(id: String, file: String) {
        synchronized(waiting) {
            val files = waiting[id]
            if (files != null) {
                files.add(file)
                return
            }
            waiting[id] = mutableSetOf(file)
        }
        main.postDelayed({
            val files = synchronized(waiting) { waiting.remove(id) }.orEmpty().filter { it.isNotEmpty() }
            File(App.instance.cacheDir, "artifact-previews/$id.jpg").delete()
            Pages.broadcast("artifacts", "null")
            // The title in artifact.json is not what the page shows.
            if (files.any { it != "artifact.json" }) {
                Pages.broadcast("artifact.changed", JSONObject().put("id", id).put("files", JSONArray(files.filter { it != "artifact.json" })).toString())
            }
        }, SETTLE_MS)
    }

    // ---- previews -----------------------------------------------------------------------------

    private const val PREVIEW_WIDE_DP = 360
    private const val PREVIEW_TALL_DP = 480
    private const val PREVIEW_PX = 480

    /** The top of the artifact's page as a small picture (a data: address), made again after its files change; "" when it cannot be drawn. */
    fun preview(id: String): String {
        val entry = get(id)
        val file = File(App.instance.cacheDir, "artifact-previews/$id.jpg")
        if (!file.isFile || file.lastModified() < entry.getLong("updated")) {
            val face = WidgetFace.draw("preview", entry.getString("path"), PREVIEW_WIDE_DP, PREVIEW_TALL_DP, 0, widget = false) ?: return ""
            val whole = face.picture
            val small = Bitmap.createScaledBitmap(whole, PREVIEW_PX, (whole.height.toLong() * PREVIEW_PX / whole.width).toInt().coerceAtLeast(1), true)
            file.parentFile?.mkdirs()
            file.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 84, it) }
        }
        return "data:image/jpeg;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
    }

    /** The shell calls `artifacts.*` (pages and scripts: `axiko.artifacts`). */
    fun native(method: String, args: JSONArray): Any = when (method) {
        "artifacts.list" -> list()
        "artifacts.get" -> get(args.getString(0))
        "artifacts.save" -> save(if (args.isNull(0)) null else args.optString(0), args.optJSONObject(1) ?: JSONObject())
        "artifacts.remove" -> remove(args.getString(0))
        "artifacts.open" -> open(idOf(args.getString(0)))
        "artifacts.share" -> share(args.getString(0))
        "artifacts.download" -> download(args.getString(0))
        "artifacts.preview" -> preview(args.getString(0))
        else -> throw IllegalArgumentException("Неизвестный вызов $method")
    }
}
