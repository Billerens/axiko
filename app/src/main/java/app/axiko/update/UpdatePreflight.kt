package app.axiko.update

import android.content.Context
import app.axiko.core.DeskFiles
import app.axiko.core.ScreenSuspicions
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Read-only comparison on a worker, after the downloaded APK has passed verification. */
internal object UpdatePreflight {
    private const val PREFIX = "assets/factory/"

    fun inspect(context: Context, apk: File): JSONArray =
        inspect(Workspace.root, File(context.applicationInfo.sourceDir), apk)

    internal fun inspect(root: File, installed: File, incoming: File): JSONArray {
        val base = File(root.absoluteFile.parentFile!!.canonicalFile, root.name)
        require(root.canonicalFile == base && base.isDirectory)
        val entries = JSONArray()
        ZipFile(installed).use { current ->
            ZipFile(incoming).use { update ->
                // Workspace.installFactory only considers files present in the new factory.
                for (entry in update.entries()) {
                    if (entry.isDirectory || !entry.name.startsWith(PREFIX)) continue
                    val path = entry.name.removePrefix(PREFIX)
                    // The launcher menu is merged separately and the agent's memory belongs to the owner.
                    if (path == "ui/nav.json" || path == "agent/memory.md" || "data" in path.split('/')) continue
                    DeskFiles.path(path)
                    val next = update.getInputStream(entry).use(::digest)
                    val previous = current.getEntry(entry.name)?.let { current.getInputStream(it).use(::digest) }
                    if (next.contentEquals(previous)) continue

                    val local = runCatching { localDigest(base, path) }
                    if (local.isSuccess) {
                        val hash = local.getOrNull() ?: continue
                        // Missing files and untouched copies follow the update. A copy already equal
                        // to the incoming version needs no review, even if it used to be a local edit.
                        if (hash.contentEquals(previous) || hash.contentEquals(next)) continue
                    }
                    val result = JSONObject().put("path", path).put("title", title(path))
                    if (local.isFailure) result.put("unreadable", true)
                    entries.put(result)
                }
            }
        }
        return entries
    }

    private fun localDigest(root: File, path: String): ByteArray? {
        val file = File(root, path)
        require(file.canonicalFile == file)
        val target = file.toPath()
        if (Files.notExists(target, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(target, NOFOLLOW_LINKS))
        return Files.newInputStream(target, READ, NOFOLLOW_LINKS).use(::digest)
    }

    private fun digest(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return digest.digest()
            digest.update(buffer, 0, count)
        }
    }

    private fun title(path: String): String {
        ScreenSuspicions.titles[path]?.let { return it }
        val section = path.substringBeforeLast('/')
        ScreenSuspicions.titles["$section/index.html"]?.let { return it }
        return when (section) {
            "ui/base" -> "Личные данные"
            "ui/button" -> "Кнопка чата"
            "ui/desk" -> "Axiko — ваше пространство"
            "ui/desktop" -> "Рабочий стол"
            "ui/health-rationale" -> "Данные о здоровье"
            "ui/mascot" -> "Маскот"
            "ui/memory" -> "Память"
            "ui/phone" -> "Телефон"
            "ui/screen" -> "Экран"
            "ui/terminal" -> "Терминал"
            "modules/games/ui" -> "Игротека"
            "modules/store/ui" -> "Магазин"
            else -> path
        }
    }
}
