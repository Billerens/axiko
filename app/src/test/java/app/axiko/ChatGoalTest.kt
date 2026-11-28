package app.axiko

import app.axiko.agent.ChatGoal
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatGoalTest {
    private fun definition(objective: String = "Ship the feature", criterion: String = "Emulator checks pass") =
        JSONObject().put("objective", objective).put("criterion", criterion)

    @Test fun progressAndCompletionSurviveStorageWithoutRememberingAnActiveWorker() {
        val goal = ChatGoal.create(definition()).report("Emulator checks pass", done = true)
        val restored = ChatGoal.read(JSONObject(goal.json(running = true).toString()))
        assertEquals(goal, restored)
        assertFalse(restored!!.json().getBoolean("running"))
        assertEquals("done", restored.status)
        assertEquals("Emulator checks pass", restored.progress)
    }

    @Test fun editingWhilePausedKeepsThePauseAndEditingADoneGoalReopensItPaused() {
        val goal = ChatGoal.create(definition()).status("paused")
        val edited = goal.revised(definition(criterion = "Emulator and web checks pass"))
        assertEquals(goal.id, edited.id)
        assertEquals("paused", edited.status)
        assertEquals("paused", edited.status("done").revised(definition("Ship the follow-up")).status)
        assertThrows(IllegalArgumentException::class.java) { edited.report(" ", done = true) }
        assertThrows(IllegalArgumentException::class.java) { ChatGoal.create(definition(criterion = "")) }
    }
}
