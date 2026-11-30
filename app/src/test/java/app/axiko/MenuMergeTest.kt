package app.axiko

import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MenuMergeTest {
    private val before = setOf("home", "tasks", "routines", "history", "settings")

    private fun menu(vararg opens: String) = JSONObject().put("items", JSONArray(opens.map { JSONObject().put("title", it).put("open", it) }))

    private fun opens(menu: JSONObject?): List<String>? = menu?.getJSONArray("items")?.let { list ->
        (0 until list.length()).map { list.getJSONObject(it).getString("open") }
    }

    private val factory = menu("home", "tasks", "routines", "artifacts", "history", "settings")

    @Test
    fun `a screen new to the factory menu joins a menu the owner reordered`() {
        val merged = Workspace.mergeMenu(menu("home", "routines", "tasks", "settings"), factory, before)
        assertEquals(listOf("home", "routines", "artifacts", "tasks", "settings"), opens(merged))
    }

    @Test
    fun `it stands before its next neighbour when none before it is kept`() {
        val merged = Workspace.mergeMenu(menu("notes", "history", "settings"), factory, before)
        assertEquals(listOf("notes", "artifacts", "history", "settings"), opens(merged))
    }

    @Test
    fun `it goes to the end of a menu that keeps none of its neighbours`() {
        assertEquals(listOf("notes", "artifacts"), opens(Workspace.mergeMenu(menu("notes"), factory, before)))
    }

    @Test
    fun `an item the owner took away is not offered again`() {
        assertNull(Workspace.mergeMenu(menu("home", "settings"), factory, before + "artifacts"))
    }

    @Test
    fun `a menu that has the item already is left alone`() {
        assertNull(Workspace.mergeMenu(menu("artifacts", "home"), factory, before))
    }

    @Test
    fun `the owner's own items and other fields stay`() {
        val own = menu("home", "settings").put("note", "mine")
        own.getJSONArray("items").put(JSONObject().put("title", "Agent").put("chat", "helper"))
        val merged = Workspace.mergeMenu(own, factory, before)!!
        assertEquals("mine", merged.getString("note"))
        assertEquals("helper", merged.getJSONArray("items").getJSONObject(3).getString("chat"))
        assertEquals("artifacts", merged.getJSONArray("items").getJSONObject(1).getString("open"))
    }

    @Test
    fun `a menu that is not a list of items is left alone`() {
        assertNull(Workspace.mergeMenu(JSONObject().put("items", JSONArray().put("home")), factory, before))
        assertNull(Workspace.mergeMenu(JSONObject(), factory, before))
    }
}
