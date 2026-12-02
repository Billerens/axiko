package app.axiko.sense

import android.os.Environment
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.URLEncoder

/**
 * The phone's shared storage (what a file manager shows: Download, DCIM, Documents…) for the
 * panel in the browser. Paths are relative to the storage's root, "" being the root itself; a
 * path never leaves it. Files go to the computer and come from it by the LAN route
 * `/__axiko/phone-file` (see Lan): [serve] streams one down, [receive] takes one up in parts.
 *
 * Without the "all files" access the list answers `{allowed: false}` and nothing is read.
 */
object PhoneFiles {
    /** Parts of an upload come in pieces no larger than this; the browser cuts them so. */
    const val PART = 8 * 1024 * 1024

    private const val PARTIAL = ".axiko-part"

    fun allowed(): Boolean = Environment.isExternalStorageManager()

    private fun root(): File = Environment.getExternalStorageDirectory().canonicalFile

    /** The file a browser's path names; refuses one outside the shared storage. */
    fun resolve(path: String): File {
        val clean = path.replace('\\', '/').trim('/')
        val parts = clean.split('/').filter { it.isNotEmpty() }
        require(parts.none { it == "." || it == ".." }) { "Недопустимый путь" }
        val base = root()
        val file = if (parts.isEmpty()) base else File(base, parts.joinToString("/"))
        val canonical = file.canonicalFile
        require(canonical == base || canonical.path.startsWith(base.path + File.separator)) { "Недопустимый путь" }
        return canonical
    }

    private fun relative(file: File): String = file.canonicalFile.path.removePrefix(root().path).trim('/')

    private fun entry(file: File): JSONObject = JSONObject()
        .put("name", file.name)
        .put("path", relative(file))
        .put("dir", file.isDirectory)
        .put("size", if (file.isFile) file.length() else 0)
        .put("time", file.lastModified())
        .put("type", if (file.isFile) type(file.name) else JSONObject.NULL)

    private fun type(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    /** (path, hidden?) — `{allowed, path, entries: [{name, path, dir, size, time, type}]}`, folders first. */
    fun list(path: String, hidden: Boolean): JSONObject {
        if (!allowed()) return JSONObject().put("allowed", false).put("path", "").put("entries", JSONArray())
        val dir = resolve(path)
        require(dir.isDirectory) { "Папки уже нет" }
        val files = (dir.listFiles() ?: emptyArray())
            .filter { hidden || !it.name.startsWith('.') }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
        return JSONObject().put("allowed", true).put("path", relative(dir))
            .put("entries", JSONArray().apply { files.forEach { put(entry(it)) } })
    }

    /** (path) — a new folder; returns it. */
    fun mkdir(path: String): JSONObject {
        require(allowed()) { "Нет доступа к файлам телефона" }
        val dir = resolve(path)
        require(dir != root()) { "Недопустимый путь" }
        if (!dir.isDirectory) require(dir.mkdirs()) { "Не удалось создать папку" }
        return entry(dir)
    }

    /** (path) — deletes a file or an empty folder. */
    fun remove(path: String): Boolean {
        require(allowed()) { "Нет доступа к файлам телефона" }
        val file = resolve(path)
        require(file != root()) { "Недопустимый путь" }
        if (!file.exists()) return false
        require(file.isFile || (file.list()?.isEmpty() == true)) { "Папка не пуста" }
        return file.delete()
    }

    /** (path, name) — a new name in the same folder; returns the entry. */
    fun rename(path: String, name: String): JSONObject {
        require(allowed()) { "Нет доступа к файлам телефона" }
        require(name.isNotBlank() && !name.contains('/') && !name.contains('\\') && name != "." && name != "..") { "Недопустимое имя" }
        val file = resolve(path)
        require(file != root() && file.exists()) { "Файла уже нет" }
        val target = File(file.parentFile, name.trim())
        require(!target.exists()) { "Такое имя уже есть" }
        require(file.renameTo(target)) { "Не удалось переименовать" }
        return entry(target)
    }

    /** Sends one file down to the browser; `inline` shows a picture or a PDF instead of saving it. */
    fun serve(out: OutputStream, path: String, inline: Boolean) {
        val file = runCatching { if (allowed()) resolve(path) else null }.getOrNull()
        if (file == null || !file.isFile) {
            val body = "{\"error\":\"not_found\"}".toByteArray()
            out.write(("HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(body)
            out.flush()
            return
        }
        val name = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val ascii = file.name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: ${type(file.name)}\r\nContent-Length: ${file.length()}\r\n" +
            "Content-Disposition: ${if (inline) "inline" else "attachment"}; filename=\"$ascii\"; filename*=UTF-8''$name\r\n" +
            "X-Content-Type-Options: nosniff\r\nContent-Security-Policy: sandbox\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        try {
            FileInputStream(file).use { it.copyTo(out, 64 * 1024) }
            out.flush()
        } catch (gone: IOException) {
            // The browser stopped the download.
        }
    }

    /**
     * One part of an upload into `path` (the folder and the file's name): parts come in order from
     * `offset` 0, the last with `last`. The file appears under its name only when whole; a name
     * already taken gets a number. Returns `{received}` for a part, the entry for the last.
     */
    fun receive(path: String, offset: Long, last: Boolean, body: ByteArray): JSONObject {
        require(allowed()) { "Нет доступа к файлам телефона" }
        require(body.size <= PART) { "Слишком большая часть файла" }
        val target = resolve(path)
        val folder = target.parentFile ?: error("Недопустимый путь")
        require(target != root() && target.name.isNotBlank()) { "Недопустимый путь" }
        if (!folder.isDirectory) require(folder.mkdirs()) { "Не удалось создать папку" }
        val part = File(folder, "." + target.name + PARTIAL)
        if (offset == 0L) part.delete()
        require(part.length() == offset) { "Загрузка прервалась. Отправьте файл ещё раз." }
        FileOutputStream(part, true).use { it.write(body) }
        if (!last) return JSONObject().put("received", part.length())
        val free = free(folder, target.name)
        require(part.renameTo(free)) { "Не удалось сохранить файл" }
        return entry(free)
    }

    /** The name itself, or "name (2).ext" and so on when it is taken. */
    private fun free(folder: File, name: String): File {
        var file = File(folder, name)
        if (!file.exists()) return file
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var number = 2
        while (file.exists()) {
            file = File(folder, name.substring(0, dot) + " ($number)" + name.substring(dot))
            number++
        }
        return file
    }
}
