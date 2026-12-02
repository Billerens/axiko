package app.axiko.agent

import android.util.Log
import app.axiko.App
import app.axiko.core.Engine
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The long-term memory (lib/memory.js) in the owner's chats: notes that may help go beside the
 * owner's message before the agent answers, and a chat that has gone quiet is read for what is
 * worth keeping. Both are the owner's settings: `memory.recall`, `memory.recall.count`,
 * `memory.remember`, `memory.remember.after` (minutes).
 */
object MemoryHints {
    /** Opens the notes put beside a message; what follows it is not shown to the owner. */
    const val OPEN = "[Из памяти — может пригодиться, владелец этого не писал:\n"

    private const val TAG = "MemoryHints"
    private const val RECALL_MS = 10_000L
    private const val REFLECT_MS = 300_000L
    private const val DEFAULT_AFTER = 10L
    private const val LINES = 60
    private const val LINE_MAX = 2_000

    private val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "memory-reflect").apply { isDaemon = true } }
    private val waiting = ConcurrentHashMap<String, ScheduledFuture<*>>()

    /** The note to put beside the owner's message, or null; [seen] keeps what this chat was already given. */
    fun recall(agent: String, text: String, seen: MutableSet<Long>): String? {
        if (App.prefs.getString("memory.recall", "on") == "off" || text.isBlank()) return null
        return try {
            val args = JSONArray().put(text.take(4_000)).put(agent).put(JSONArray(seen.toList()))
            val raw = Engine.call("__rpc", "lib/memory", "recall", args.toString(), timeoutMs = RECALL_MS) as String? ?: return null
            val found = JSONObject(raw)
            val ids = found.optJSONArray("ids") ?: return null
            for (i in 0 until ids.length()) seen.add(ids.optLong(i))
            found.optString("text").takeIf { it.isNotBlank() }?.let { "$OPEN$it]" }
        } catch (error: Exception) {
            Log.w(TAG, "recall: ${error.message}")
            null
        }
    }

    /** The owner wrote again: the chat is not quiet any more. */
    fun busy(key: String) {
        waiting.remove(key)?.cancel(false)
    }

    /**
     * The chat went quiet: unless the owner writes again within the setting's minutes, its new
     * messages are read for what is worth keeping. [messages] are the conversation as the API keeps it.
     */
    fun idle(key: String, agent: String, messages: List<JSONObject>) {
        busy(key)
        if (App.prefs.getString("memory.remember", "off") != "on") return
        val minutes = (App.prefs.getString("memory.remember.after", null)?.toLongOrNull() ?: DEFAULT_AFTER).coerceIn(1, 24 * 60)
        val lines = lines(messages)
        if (lines.length() == 0) return
        waiting[key] = timer.schedule({
            waiting.remove(key)
            try {
                Engine.call("__rpc", "lib/memory", "reflect", JSONArray().put(agent).put(key).put(lines).toString(), timeoutMs = REFLECT_MS)
            } catch (error: Exception) {
                Log.w(TAG, "reflect: ${error.message}")
            }
        }, minutes, TimeUnit.MINUTES)
    }

    /** The latest words of the owner and the agent, with their places in the conversation. */
    private fun lines(messages: List<JSONObject>): JSONArray {
        val out = JSONArray()
        val from = (messages.size - LINES).coerceAtLeast(0)
        for (i in from until messages.size) {
            val message = messages[i]
            val content = message.opt("content") as? String ?: continue
            val line = when (message.optString("role")) {
                "user" -> "Владелец: " + Conversation.spoken(content)
                "assistant" -> if (content.isBlank()) continue else "Агент: $content"
                else -> continue
            }
            out.put(JSONObject().put("i", i).put("line", line.take(LINE_MAX)))
        }
        return out
    }
}
