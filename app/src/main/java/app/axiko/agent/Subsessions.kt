package app.axiko.agent

import app.axiko.core.Workspace
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The conversations of handed-out work. A piece of a task runs in a conversation of its own;
 * what was said and done there is kept under the key of its task. The owner can open it while it
 * runs and afterwards, and the agent that handed the work out can have it gone on with from where
 * it stopped instead of starting anew.
 */
internal object Subsessions {
    private val running = ConcurrentHashMap<String, Conversation>()
    private val KEY = Regex("t[0-9a-f-]{8,64}")

    private fun dir() = File(Workspace.state, "subsessions")

    fun valid(key: String): Boolean = KEY.matches(key)

    private fun file(key: String): File {
        require(valid(key)) { "Неверный ключ субсессии" }
        return File(dir(), "$key.json")
    }

    fun enter(key: String, chat: Conversation) {
        running[key] = chat
    }

    fun leave(key: String) {
        running.remove(key)
    }

    /** The conversation while its work goes on. */
    fun live(key: String): Conversation? = running[key]

    /** What was kept of a conversation: `{agent, title, messages, outcomes, marks, contextFold}`. */
    fun stored(key: String): JSONObject? =
        if (valid(key)) runCatching { JSONObject(file(key).readText()) }.getOrNull() else null

    fun write(key: String, state: String): Boolean = runCatching { writeChatState(file(key), state, sync = false) }.isSuccess

    fun keep(keys: Set<String>) {
        dir().listFiles()?.forEach { file ->
            val key = file.name.removeSuffix(".json")
            if (file.name.endsWith(".json") && key !in keys && !running.containsKey(key)) file.delete()
        }
    }
}
