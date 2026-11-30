package app.axiko.agent

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import app.axiko.App
import app.axiko.core.Engine
import app.axiko.core.Vault
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.UUID

/** The chat stores structured results. Media bytes remain in their workspace files. */
internal object ChatCards {
    private const val NOTES = "modules/notes-studio/main.js"
    private const val MAX_ITEMS = 16
    private const val MAX_TEXT = 24_000
    private const val MAX_IMAGE_FILE = 32L * 1024 * 1024
    private const val MAX_DOWNLOAD = 5L * 1024 * 1024
    private const val MAX_SHARE = 25L * 1024 * 1024
    private const val FILE_SHARE_LIFETIME = 24L * 60 * 60 * 1000
    private val MARKDOWN_LINK = Regex("""(?<!!)\[([^\]\n]{1,180})\]\((https?://[^)\s<>]+)\)""", RegexOption.IGNORE_CASE)
    private val BARE_LINK = Regex("""https?://[^\s<>"'\x60\[\]]+""", RegexOption.IGNORE_CASE)
    private val FENCED_CODE = Regex("""(?ms)^[ ]{0,3}(\x60{3,}|~{3,})[^\n]*\n.*?(?:^[ ]{0,3}\1[ \t]*$|\z)""")
    private val IMAGE_TYPES = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
    private val TEXT_TYPES = setOf("txt", "md", "csv", "tsv", "json", "xml", "yaml", "yml", "log", "kt", "js", "css", "html")

    private fun short(value: String, max: Int): String = Vault.scrub(value.trim()).take(max)

    private fun list(value: JSONArray?, name: String): List<JSONObject> {
        require(value != null && value.length() in 1..MAX_ITEMS) { "Добавьте от 1 до $MAX_ITEMS элементов в $name." }
        return List(value.length()) { value.getJSONObject(it) }
    }

    private fun checkedUrl(value: String): String {
        val url = value.trim()
        require(url.length in 8..2048 && url == Vault.scrub(url)) { "Недопустимая ссылка." }
        val uri = URI(url)
        require(uri.scheme.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "В карточку можно добавить обычную ссылку HTTP или HTTPS без учётных данных."
        }
        return url
    }

    fun linksIn(source: String): List<JSONObject> {
        val text = FENCED_CODE.replace(source.take(120_000), "")
        fun link(raw: String, title: String? = null): JSONObject? {
            val url = runCatching { checkedUrl(raw) }.getOrNull() ?: return null
            return JSONObject().put("url", url).put("title", title?.let { short(it, 180) } ?: URI(url).host)
        }
        val named = MARKDOWN_LINK.findAll(text).take(30).mapNotNull { link(it.groupValues[2], it.groupValues[1]) }
        val bare = BARE_LINK.findAll(text).take(30).mapNotNull { link(it.value.trimEnd('.', ',', '!', '?', ')', ';')) }
        return (named + bare).distinctBy { it.optString("url") }.take(40).toList()
    }

    fun openUrl(value: String): JSONObject {
        val url = checkedUrl(value)
        App.instance.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("ok", true)
    }

    private fun fileAt(path: String): File {
        val parts = path.split('/')
        require(path.length in 1..500 && '\\' !in path && ':' !in path && parts.all { it.isNotEmpty() && !it.startsWith('.') }) {
            "Укажите относительный путь к готовому файлу."
        }
        val root = if (parts.first() == "data") Workspace.data else Workspace.root
        val file = File(root, (if (parts.first() == "data") parts.drop(1) else parts).joinToString("/")).canonicalFile
        require(file.toPath().startsWith(root.canonicalFile.toPath()) && file.isFile) { "Файл недоступен: $path" }
        return file
    }

    fun storedUpload(name: String, note: String): JSONObject? {
        if (name.isBlank() || '/' in name) return null
        val path = "data/uploads/$name"
        if (!note.contains(path)) return null
        val file = runCatching { fileAt(path) }.getOrNull() ?: return null
        return fileEntry(file, path, name, "")
    }

    private fun fileEntry(file: File, path: String, name: String, description: String): JSONObject =
        JSONObject().put("path", path).put("name", name.ifEmpty { file.name }).put("description", description)
            .put("bytes", file.length()).put("image", file.extension.lowercase() in IMAGE_TYPES)

    fun build(args: JSONObject): JSONObject {
        val kind = args.getString("type")
        val title = short(args.optString("title"), 180)
        require(title.isNotEmpty()) { "Укажите заголовок карточки." }
        val result = JSONObject().put("id", UUID.randomUUID().toString()).put("type", kind).put("title", title)
        when (kind) {
            "note" -> {
                val noteId = args.optString("noteId").toLongOrNull()
                val text = Vault.scrub(args.optString("text").trim())
                require(text.length <= MAX_TEXT) { "Для длинного документа сохраните его в Notes и укажите noteId." }
                require(noteId != null || text.isNotEmpty()) { "Добавьте Markdown или идентификатор заметки из Notes." }
                if (noteId != null) {
                    require(noteId > 0) { "Недопустимый идентификатор заметки." }
                    noteRpc("get", JSONObject().put("id", noteId))
                    result.put("noteId", noteId)
                }
                if (text.isNotEmpty()) result.put("text", text)
            }
            "links" -> result.put("links", JSONArray(list(args.optJSONArray("links"), "links").map { link ->
                val url = checkedUrl(link.getString("url"))
                JSONObject().put("url", url)
                    .put("title", short(link.optString("title"), 180).ifEmpty { URI(url).host })
                    .put("description", short(link.optString("description"), 360))
            }.distinctBy { it.optString("url") }))
            "files" -> result.put("files", JSONArray(list(args.optJSONArray("files"), "files").map { item ->
                val path = item.getString("path").trim()
                val file = fileAt(path)
                fileEntry(file, path, short(item.optString("name"), 180), short(item.optString("description"), 360))
            }.distinctBy { it.optString("path") }))
            "poll" -> {
                val options = args.getJSONArray("options")
                require(options.length() in 2..8) { "Для опроса нужны от 2 до 8 вариантов." }
                val labels = List(options.length()) { short(options.getString(it), 160) }
                require(labels.all { it.isNotEmpty() } && labels.distinct().size == labels.size) { "Варианты должны быть непустыми и различаться." }
                result.put("options", JSONArray(labels)).put("multiple", args.optBoolean("multiple"))
            }
            "artifact" -> {
                val entry = Artifacts.register(Artifacts.idOf(args.optString("path")), title)
                result.put("artifact", entry.getString("id")).put("path", entry.getString("path"))
            }
            else -> error("Неизвестный тип карточки: $kind")
        }
        return result
    }

    fun noteRpc(method: String, args: JSONObject): JSONObject {
        check(Workspace.resolve(NOTES).isFile) { "Установите «Документы» (Notes) из магазина." }
        return JSONObject(Engine.rpc(NOTES, method, JSONArray().put(args).toString()) ?: error("Заметка недоступна."))
    }

    fun linkedNote(note: JSONObject): JSONObject = JSONObject().put("id", UUID.randomUUID().toString()).put("type", "note")
        .put("title", note.getString("title")).put("noteId", note.getLong("id"))

    fun saveNote(args: JSONObject, noteId: Long? = null): JSONObject {
        val title = args.getString("title").trim()
        val body = args.getString("body")
        require(title.length in 1..180 && body.length <= 262_144) { "Слишком длинное название или содержимое заметки." }
        val values = JSONObject().put("title", title).put("body", body)
        if (noteId != null) values.put("id", noteId).put("rev", args.getInt("rev"))
        return noteRpc("save", values)
    }

    fun action(card: JSONObject, method: String, args: JSONObject): JSONObject = when (method) {
        "openNote" -> {
            require(card.getString("type") == "note")
            val noteId = card.optLong("noteId")
            if (noteId > 0) noteRpc("get", JSONObject().put("id", noteId))
            else JSONObject().put("title", card.getString("title")).put("body", card.optString("text"))
        }
        "editNote" -> {
            require(card.getString("type") == "note")
            saveNote(args, card.getLong("noteId"))
        }
        "openLink" -> openUrl(card.getJSONArray("links").getJSONObject(args.getInt("index")).getString("url"))
        "fileMedia", "openFile", "downloadFile" -> {
            val entries = card.getJSONArray("files")
            val path = args.optString("path")
            val entry = if (path.isEmpty()) entries.getJSONObject(args.getInt("index")) else
                (0 until entries.length()).asSequence().map(entries::getJSONObject).firstOrNull { it.getString("path") == path }
                    ?: error("Файл больше недоступен в этом чате.")
            val file = fileAt(entry.getString("path"))
            val result = JSONObject().put("name", entry.getString("name")).put("bytes", file.length())
            when (method) {
                "fileMedia" -> result.put("image", thumbnail(file))
                "openFile" -> if (file.extension.lowercase() in TEXT_TYPES) {
                    val bytes = ByteArray(minOf(file.length(), 120_000L).toInt())
                    val count = file.inputStream().use { stream ->
                        var offset = 0
                        while (offset < bytes.size) {
                            val read = stream.read(bytes, offset, bytes.size - offset)
                            if (read <= 0) break
                            offset += read
                        }
                        offset
                    }
                    result.put("text", Vault.scrub(String(bytes, 0, count, Charsets.UTF_8))).put("truncated", file.length() > count)
                } else result
                else -> if (!args.optBoolean("browser")) {
                    share(file)
                    result.put("shared", true)
                } else {
                    require(file.length() <= MAX_DOWNLOAD) { "Для сохранения в браузере файл должен быть меньше 5 МБ. Файл остаётся в рабочей папке." }
                    result.put("download", "data:application/octet-stream;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
                }
            }
        }
        "openArtifact" -> {
            require(card.getString("type") == "artifact")
            Artifacts.open(card.getString("artifact"))
            JSONObject().put("opened", true)
        }
        "shareArtifact" -> {
            require(card.getString("type") == "artifact")
            Artifacts.share(card.getString("artifact"))
            JSONObject().put("shared", true)
        }
        else -> error("Неизвестное действие карточки: $method")
    }

    internal fun share(file: File, subject: String? = null) {
        require(file.length() <= MAX_SHARE) { "Для отправки из чата файл должен быть меньше 25 МБ." }
        val app = App.instance
        val base = File(app.cacheDir, "chat-card-exports")
        val expire = System.currentTimeMillis() - FILE_SHARE_LIFETIME
        base.listFiles()?.filter { it.lastModified() < expire }?.forEach { it.deleteRecursively() }
        val copy = File(File(base, UUID.randomUUID().toString()), file.name)
        file.copyTo(copy)
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.assistant-files", copy)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
        val intent = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).apply {
            subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        app.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun thumbnail(file: File): String {
        require(file.extension.lowercase() in IMAGE_TYPES && file.length() in 1..MAX_IMAGE_FILE) { "Формат или размер изображения не поддерживается." }
        val settings = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, settings)
        require(settings.outWidth > 0 && settings.outHeight > 0) { "Не удалось прочитать изображение." }
        settings.inSampleSize = 1
        while (maxOf(settings.outWidth, settings.outHeight) / settings.inSampleSize > 1080) settings.inSampleSize *= 2
        settings.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeFile(file.path, settings) ?: error("Не удалось прочитать изображение.")
        return try {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 86, output)) { "Не удалось подготовить предпросмотр." }
            "data:image/jpeg;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }
}
