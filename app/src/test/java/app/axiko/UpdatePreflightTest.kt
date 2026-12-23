package app.axiko

import app.axiko.update.UpdatePreflight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

class UpdatePreflightTest {
    @get:Rule val folder = TemporaryFolder()
    private val root by lazy { folder.newFolder("axiko") }

    private fun apk(name: String, factory: Map<String, String>): File = folder.newFile(name).apply {
        ZipOutputStream(outputStream()).use { archive ->
            for ((path, text) in factory) {
                archive.putNextEntry(ZipEntry("assets/factory/$path"))
                archive.write(text.toByteArray())
                archive.closeEntry()
            }
        }
    }

    private fun local(path: String, text: String) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

    @Test fun onlyLocalEditsThatWouldMaskIncomingChangesNeedReview() {
        val settings = "ui/settings/index.html"
        val assistant = "ui/assistant/assistant.js"
        val chat = "ui/chat/index.html"
        val home = "ui/home/index.html"
        val script = "lib/routines.js"
        val current = mapOf(settings to "old", assistant to "old", chat to "same", home to "old", script to "old")
        val incoming = current + mapOf(settings to "new", assistant to "new", home to "new", script to "new")
        val installed = apk("current.apk", current)
        val update = apk("update.apk", incoming)
        local(settings, "old")
        val edited = local(assistant, "my private content")
        local(chat, "locally changed but factory stayed the same")
        local(home, "new")
        local(script, "personal code")

        val report = UpdatePreflight.inspect(root, installed, update)
        val rows = (0 until report.length()).associate { index ->
            val row = report.getJSONObject(index)
            row.getString("path") to row.getString("title")
        }
        assertEquals(mapOf(assistant to "Экран ассистента", script to "Логика рутин"), rows)
        assertFalse(report.toString().contains("my private content"))
        assertEquals("my private content", edited.readText())
        edited.writeText("new")
        assertEquals(1, UpdatePreflight.inspect(root, installed, update).length())
    }

    @Test fun newFactoryPathCanCollideWithAnExistingLocalFileButPersonalDataAndMenuAreExcluded() {
        val collision = "ui/assistant/assistant.css"
        val paths = listOf(collision, "ui/nav.json", "agent/memory.md", "data/private.json", "modules/demo/data/save.json")
        paths.forEach { local(it, "mine") }
        val installed = apk("current.apk", mapOf("ui/home/index.html" to "removed"))
        val update = apk("update.apk", (paths + "ui/chat/index.html").associateWith { "new" })
        val report = UpdatePreflight.inspect(root, installed, update)
        assertEquals(1, report.length())
        assertEquals(collision, report.getJSONObject(0).getString("path"))
        assertFalse(File(root, "ui/chat/index.html").exists())
    }

    @Test fun aDirectoryInPlaceOfAnUpdatedFileCannotBeReportedAsClean() {
        val path = "ui/store/index.html"
        File(root, path).mkdirs()
        val report = UpdatePreflight.inspect(root, apk("old.apk", mapOf(path to "old")), apk("new.apk", mapOf(path to "new")))
        assertTrue(report.getJSONObject(0).getBoolean("unreadable"))
    }

    @Test fun invalidArchiveOrUnsafePathCannotPassAsAnEmptyReport() {
        val installed = apk("old.apk", emptyMap())
        assertThrows(ZipException::class.java) {
            UpdatePreflight.inspect(root, installed, folder.newFile("broken.apk"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdatePreflight.inspect(root, installed, apk("unsafe.apk", mapOf("../outside" to "invalid")))
        }
    }
}
