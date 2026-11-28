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
