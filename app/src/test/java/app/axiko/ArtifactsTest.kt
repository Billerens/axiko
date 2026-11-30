package app.axiko

import app.axiko.agent.Artifacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ArtifactsTest {
    @Test
    fun `an artifact is named by its folder, its page or its bare id`() {
        assertEquals("trip", Artifacts.idOf("trip"))
        assertEquals("trip", Artifacts.idOf("artifacts/trip"))
        assertEquals("trip", Artifacts.idOf("/artifacts/trip/index.html"))
    }

    @Test
    fun `a path that is not an artifact's page is refused`() {
        assertThrows(IllegalArgumentException::class.java) { Artifacts.idOf("modules/notes/ui/index.html") }
        assertThrows(IllegalArgumentException::class.java) { Artifacts.idOf("artifacts/trip/other.html") }
        assertThrows(IllegalArgumentException::class.java) { Artifacts.idOf("artifacts/trip/css/index.html") }
    }
}
