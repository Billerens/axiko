package app.axiko

import app.axiko.agent.Models
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ChatModelWindowTest {
    private fun model(provider: String, model: String, context: Int? = null) =
        JSONObject().put("provider", provider).put("model", model).apply { context?.let { put("context", it) } }

    private val roles = JSONObject()
        .put("main", model("p1", "big", 1_000_000))
        .put("agent:helper", model("p1", "small", 32_000))
        .put("tts", model("p2", "big"))

    @Test
    fun `a chat's model takes the window the owner stated for it in a role`() {
        assertEquals(32_000, Models.withKnownWindow(model("p1", "small"), roles).getInt("context"))
        assertEquals(1_000_000, Models.withKnownWindow(model("p1", "big"), roles).getInt("context"))
    }

    @Test
    fun `the window the chat names itself stays`() {
        val picked = model("p1", "small", 64_000)
        assertSame(picked, Models.withKnownWindow(picked, roles))
    }

    @Test
    fun `a model no role states a window for is left as it is`() {
        val other = model("p2", "big")
        assertSame(other, Models.withKnownWindow(other, roles))
        val unknown = model("p1", "new")
        assertSame(unknown, Models.withKnownWindow(unknown, roles))
    }
}
