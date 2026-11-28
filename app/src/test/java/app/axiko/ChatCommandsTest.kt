package app.axiko

import app.axiko.agent.ChatCommandRegistry
import app.axiko.agent.SessionUsage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatCommandsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun reservesFactoryNamesAndKeepsTheOwnerToggleWhenAnAgentUpdatesACommand() {
        val workspace = folder.newFolder()
        val moduleRoot = File(workspace, "modules")
        val state = File(workspace, "commands.json")
        val first = ChatCommandRegistry({ state }, { moduleRoot })
        val reserved = listOf("help", "new", "chats", "find", "agent", "model", "stop", "retry", "queue",
            "attach", "changes", "tools", "context", "usage", "summarize", "compact", "goal", "plan", "tasks", "note", "links", "files")

        assertEquals(reserved, entries(first.list()).map { it.getString("name") })
        assertEquals(setOf("help", "chats", "agent", "tools", "summarize", "goal", "note"),
            entries(first.list()).filter { it.getBoolean("suggestions") }.map { it.getString("name") }.toSet())
        for (name in reserved) assertThrows(IllegalArgumentException::class.java) {
            first.register(prompt("/" + name), "agent")
        }

        first.manage("usage", false)
        first.register(prompt("brief"), "agent")
        assertEquals("one", first.suggest("brief", "on").getJSONObject(0).getString("value"))
        first.manage("brief", false)
        first.register(prompt("brief").put("description", "Updated"), "agent")

        val second = ChatCommandRegistry({ state }, { moduleRoot })
        assertFalse(second.available("usage"))
        assertFalse(second.available("brief"))
        assertThrows(IllegalArgumentException::class.java) { second.resolve("brief", "anything") }
        assertThrows(IllegalArgumentException::class.java) { second.register(prompt("brief"), "other") }
        second.manage("brief", true)
        assertEquals("Work with {{input}} literally", second.resolve("brief", "{{input}}").getString("prompt"))
        assertThrows(IllegalArgumentException::class.java) { second.resolve("brief", "x".repeat(12_000)) }
    }

    @Test fun readsHeadlessCommandsAndRequiresTheirOwnInstalledScreenForOpenActions() {
        val workspace = folder.newFolder()
        val moduleRoot = File(workspace, "modules")
        val registry = ChatCommandRegistry({ File(workspace, "commands.json") }, { moduleRoot })
        manifest(moduleRoot, "headless",
            prompt("reading-digest"),
            open("missing"),
            open("escaped", "../notes/ui/index.html"),
            prompt("links"),
        )
        val notes = manifest(moduleRoot, "notes", open("notebook"))
        File(notes, "ui").mkdir()
        File(notes, "ui/index.html").writeText("<title>Notes</title>")
        val file = File(notes, "module.json")
        file.writeText(JSONObject(file.readText()).put("entry", "ui/index.html").toString())

        val commands = entries(registry.list()).filter { !it.getBoolean("builtin") }
        assertEquals(listOf("links", "notebook", "reading-digest"), commands.map { it.getString("name") })
        assertEquals("The headless module", commands.last().getString("moduleTitle"))
        assertEquals("Work with this literally", registry.resolve("reading-digest", "this").getString("prompt"))
        assertEquals("modules/notes/ui/index.html", registry.resolve("notebook", "").getString("path"))
        assertTrue(File(notes, "ui/index.html").delete())
        assertFalse(registry.available("notebook"))
    }

    @Test fun newlyReservedNamePreservesTheExistingLocalCommand() {
        val file = File(folder.newFolder(), "commands.json")
        file.writeText(JSONObject().put("custom", JSONArray().put(prompt("summarize").put("agent", "owner"))).toString())
        val registry = ChatCommandRegistry({ file }, { null })
        val overlapping = entries(registry.list()).filter { it.getString("name") == "summarize" }
        assertEquals(listOf("builtin", "agent"), overlapping.map { it.getString("source") })
        assertFalse(overlapping.last().getBoolean("available"))
        registry.manage("summarize", false, source = "builtin")
        assertEquals("Work with topic literally", registry.resolve("summarize", "topic").getString("prompt"))
        registry.manage("summarize", false, source = "agent")
        assertFalse(registry.available("summarize"))
    }

    @Test fun moduleNameCollisionsAreVisibleAndAreResolvedWithSeparateSourceToggles() {
        val workspace = folder.newFolder()
        val moduleRoot = File(workspace, "modules")
        val state = File(workspace, "commands.json")
        val registry = ChatCommandRegistry({ state }, { moduleRoot })
        manifest(moduleRoot, "first", prompt("explain").removeArguments().put("prompt", "From first"))
        manifest(moduleRoot, "second", prompt("explain").removeArguments().put("prompt", "From second"))
        val commands = entries(registry.list()).filter { it.optString("name") == "explain" }

        assertEquals(listOf("first", "second"), commands.map { it.getString("module") })
        assertTrue(commands.none { it.getBoolean("available") })
        registry.manage("explain", false, "first")

        val reloaded = ChatCommandRegistry({ state }, { moduleRoot })
        assertEquals("From second", reloaded.resolve("explain", "").getString("prompt"))
        reloaded.manage("explain", false, "second")
        assertFalse(reloaded.available("explain"))
    }

    @Test fun usageKeepsUnknownValuesAndReportsSeparateModelTotals() {
        val data = JSONObject()
        SessionUsage.record(data, "one", JSONObject().put("prompt_tokens", 60).put("completion_tokens", 10))
        SessionUsage.record(data, "one", null)
        SessionUsage.record(data, "two", JSONObject().put("prompt_tokens", 10)
            .put("prompt_tokens_details", JSONObject().put("cached_tokens", 0)).put("cost", 0.01))

        assertFalse(SessionUsage.report(null).getBoolean("tracked"))
        val report = SessionUsage.report(data)
        assertTrue(report.getBoolean("tracked"))
        assertEquals(3, report.getInt("calls"))
        assertEquals(70L, report.getLong("input"))
        assertEquals(0L, report.getLong("cached"))
        assertEquals(2, report.getJSONObject("reported").getInt("input"))
        val models = report.getJSONArray("models")
        assertEquals("one", models.getJSONObject(0).getString("model"))
        assertFalse(models.getJSONObject(0).has("cost"))
        assertEquals(0.01, models.getJSONObject(1).getDouble("cost"), 0.0)
    }

    private fun entries(array: JSONArray): List<JSONObject> =
        (0 until array.length()).map(array::getJSONObject)

    private fun prompt(name: String): JSONObject = JSONObject().put("name", name)
        .put("description", "A test command").put("action", "prompt").put("prompt", "Work with {{input}} literally")
        .put("suggestions", JSONArray().put(JSONObject().put("value", "one").put("label", "First")))

    private fun JSONObject.removeArguments(): JSONObject = apply { remove("suggestions") }

    private fun open(name: String, path: String? = null): JSONObject = JSONObject().put("name", name)
        .put("description", "Open a module screen").put("action", "open").put("path", path)

    private fun manifest(root: File, id: String, vararg commands: JSONObject): File {
        val module = File(root, id).apply { mkdirs() }
        File(module, "module.json").writeText(JSONObject().put("id", id).put("title", "The " + id + " module")
            .put("chatCommands", JSONArray(commands.toList())).toString())
        return module
    }
}
