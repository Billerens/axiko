package app.axiko

import app.axiko.agent.TranscriptFold
import app.axiko.agent.STEER_NOTE
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class TranscriptFoldTest {
    private fun message(role: String, text: String) = JSONObject().put("role", role).put("content", text)

    @Test fun checkpointChangesModelContextWithoutRewritingOriginalTurns() {
        val history = listOf(
            message("user", "Older request"), message("assistant", "Older response"),
            message("user", "New request"), message("assistant", "New response"),
        )
        val originals = history.map(JSONObject::toString)
        val boundary = TranscriptFold.boundary(history, 0, manual = true, keepWeight = 0) { 1 }!!
        val checkpoint = TranscriptFold.read(TranscriptFold(boundary, "What happened earlier").json(), history)!!

        assertEquals(2, boundary)
        assertEquals(
            listOf(TranscriptFold.NOTE + "\nWhat happened earlier", "New request", "New response"),
            checkpoint.modelMessages(history).map { it.getString("content") },
        )
        assertEquals(originals, history.map(JSONObject::toString))
    }

    @Test fun invalidAndEmptyCheckpointsLeaveTheTranscriptAvailable() {
        val history = listOf(
            message("user", "Older request"), message("assistant", "Older response"),
            message("user", "New request"),
        )
        assertNull(TranscriptFold.read(null, history))
        assertNull(TranscriptFold.read(JSONObject().put("cut", 1).put("summary", "Wrong boundary"), history))
        assertNull(TranscriptFold.read(JSONObject().put("cut", 9).put("summary", "Out of range"), history))
        assertNull(TranscriptFold.read(JSONObject().put("cut", 2).put("summary", ""), history))
        assertThrows(IllegalArgumentException::class.java) { TranscriptFold(2, "") }
        assertEquals(listOf("Older request", "Older response", "New request"), history.map { it.getString("content") })
    }

    @Test fun automaticFoldingPreservesWholeRecentTurnsAndIgnoresLegacySummaryAsATurnStart() {
        val history = listOf(
            message("user", TranscriptFold.NOTE + "\nLegacy summary"),
            message("user", "First available request"),
            message("assistant", ""), message("tool", "Earlier tool result"),
            message("user", "Second request"), message("assistant", "Second response"),
            message("user", "Third request"), message("assistant", "Third response"),
        )
        assertEquals(4, TranscriptFold.boundary(history, 0, manual = false, keepWeight = 4) { 1 })
        assertNull(TranscriptFold.boundary(history, 0, manual = false, keepWeight = 7) { 1 })
        assertEquals(6, TranscriptFold.boundary(history, 4, manual = true, keepWeight = 0) { 1 })
        assertNull(TranscriptFold.boundary(history, 6, manual = true, keepWeight = 0) { 1 })
    }

    @Test fun manualCompactionRetainsTheWholeNewestTurnWhenTheOwnerSteeredIt() {
        val history = listOf(
            message("user", "Earlier request"), message("assistant", "Earlier answer"),
            message("user", "Current request"), message("assistant", ""),
            message("tool", "Tool result needed to retry the current turn"),
            message("user", "Owner correction" + STEER_NOTE),
        )
        val cut = TranscriptFold.boundary(history, 0, manual = true, keepWeight = 0) { 1 }
        assertEquals(2, cut)
        assertNull(TranscriptFold.boundary(history, 2, manual = true, keepWeight = 0) { 1 })
    }
}
