package app.axiko

import app.axiko.agent.TaskJournal
import app.axiko.agent.Tasks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TaskJournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun handedOutWorkIsListedUnderTheCallThatStartedItAndSurvivesARestart() {
        val file = File(folder.root, "tasks.json")
        val chat = Tasks.Scope("axiko", "original", true)
        val journal = TaskJournal({ file })
        val root = journal.begin("axiko", "original", "Build the screen", null, chat, null)
        val first = journal.begin("axiko", "", "Layout", root, chat, "Draw the layout.", call = "call-1")
        val second = journal.begin("designer", "", "Icons", root, chat, "Draw the icons.", call = "call-1")
        first.session = true
        first.model = "big-model"
        second.session = true
        journal.progress(second, 3, "fs_write icons.svg")
        journal.end(first, Tasks.FAILED, "The provider refused the request.\nMore.")

        assertEquals(2, journal.sessions(chat).getInt("total"))
        assertEquals(1, journal.sessions(chat).getInt("running"))
        val parts = journal.handedOut(chat).getValue("call-1")
        assertEquals(listOf("Layout", "Icons"), parts.map { it.getString("name") })
        assertEquals(listOf("error", "run"), parts.map { it.getString("state") })
        assertEquals("The provider refused the request.", parts[0].getString("note"))
        assertEquals("big-model", parts[0].getString("model"))
        assertEquals(first.key, parts[0].getString("key"))
        assertEquals(first.key, journal.find(chat, first.key)?.key)
        assertNull(journal.find(Tasks.Scope("axiko", "another", true), first.key))

        // A piece taken up again is shown by its latest run, under the same call.
        journal.end(second, Tasks.DONE, "Icons are drawn.")
        journal.end(root, Tasks.DONE, "Done.")
        val retry = journal.retry(chat, first.key)!!
        val now = journal.handedOut(chat).getValue("call-1")
        assertEquals(listOf("Icons", "Layout"), now.map { it.getString("name") })
        assertEquals(listOf("ok", "run"), now.map { it.getString("state") })
        assertEquals("call-1", retry.json().getString("call"))

        val reopened = TaskJournal({ file })
        assertEquals(2, reopened.handedOut(chat).getValue("call-1").size)
        assertTrue(reopened.keys().contains(first.key))
        assertTrue(row(reopened.inChat(chat, idle = true), first.key).getBoolean("session"))
        assertEquals("big-model", row(reopened.inChat(chat, idle = true), first.key).getString("model"))
    }

    @Test fun aSavedSubtaskCanBeRetriedOnlyByItsOwningChat() {
        val file = File(folder.root, "tasks.json")
        val origin = Tasks.Scope("axiko", "original", true)
        val another = Tasks.Scope("axiko", "another", true)
        val initial = TaskJournal({ file })
        val root = initial.begin("axiko", "original", "Organize a report", null, origin, null)
        val first = initial.begin("designer", "", "Prepare the figures", root, origin, "Use the figures from the data table.")
        val report = "A detailed result. ".repeat(60)
        initial.end(first, Tasks.FAILED, report)
        initial.end(root, Tasks.DONE, "Report assembled.")

        val reopened = TaskJournal({ file })
        assertEquals(1, reopened.list().length())
        assertEquals(0, reopened.inChat(another, idle = true).length())
        assertNull(reopened.retry(another, first.key))
        assertFalse(row(reopened.inChat(origin, idle = false), first.key).getBoolean("canRetry"))
        val failed = row(reopened.inChat(origin, idle = true), first.key)
        assertEquals(root.key, failed.getString("parent"))
        assertEquals(1, failed.getInt("depth"))
        assertEquals(report, failed.getString("result"))
        assertTrue(failed.getBoolean("canRetry"))
        assertFalse(failed.has("replay"))

        val retry = requireNotNull(reopened.retry(origin, first.key))
        assertEquals("designer", retry.agent)
        assertEquals(first.replay, retry.replay)
        assertEquals(first.parent, retry.parent)
        assertEquals(first.key, retry.retryOf)
        assertNull(reopened.retry(origin, first.key))
        reopened.end(retry, Tasks.DONE, "Figures finished.")
        assertFalse(row(reopened.inChat(origin, idle = true), first.key).getBoolean("canRetry"))
        assertEquals("Figures finished.", row(reopened.inChat(origin, idle = true), retry.key).getString("result"))
    }

    @Test fun reopeningMarksLiveWorkInterruptedAndDoesNotSaveTemporaryDialogs() {
        val file = File(folder.root, "tasks.json")
        val saved = Tasks.Scope("axiko", "saved", true)
        val ephemeral = Tasks.Scope("axiko", "temporary", false)
        val initial = TaskJournal({ file })
        val root = initial.begin("axiko", "saved", "Write an article", null, saved, null)
        val child = initial.begin("researcher", "", "Check the facts", root, saved, "Find two sources.")
        val privateRoot = initial.begin("axiko", "temporary", "Temporary conversation", null, ephemeral, null)
        val privateChild = initial.begin("researcher", "", "Private title", privateRoot, ephemeral, "Private instruction")
        initial.end(privateChild, Tasks.DONE, "Private report")
        initial.end(privateRoot, Tasks.DONE, "Private finish")
        assertEquals(2, initial.inChat(ephemeral, idle = true).length())
        assertFalse(file.readText().contains("Private"))

        val reopened = TaskJournal({ file })
        assertEquals(listOf(root.key), reopened.interrupted().map { it.key })
        assertEquals(Tasks.INTERRUPTED, row(reopened.inChat(saved, idle = true), child.key).getString("state"))
        assertNotNull(reopened.retry(saved, child.key))
        assertEquals(0, reopened.inChat(ephemeral, idle = true).length())
    }

    @Test fun forgettingTheChatDiscardsItsJournalAndRejectsALateCompletion() {
        val file = File(folder.root, "tasks.json")
        val scope = Tasks.Scope("axiko", "deleted", true)
        val journal = TaskJournal({ file })
        val root = journal.begin("axiko", "deleted", "Write an article", null, scope, null)
        val child = journal.begin("researcher", "", "Check the facts", root, scope, "Find two sources.")
        journal.forgetThread("axiko", "deleted")
        journal.end(child, Tasks.DONE, "Late result.")
        journal.end(root, Tasks.DONE, "Finished.")
        assertEquals(0, journal.inChat(scope, idle = true).length())
        assertEquals(0, TaskJournal({ file }).inChat(scope, idle = true).length())
    }

    private fun row(array: JSONArray, key: String): JSONObject =
        (0 until array.length()).map(array::getJSONObject).first { it.getString("key") == key }
}
