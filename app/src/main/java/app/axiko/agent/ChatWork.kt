package app.axiko.agent

import org.json.JSONArray
import org.json.JSONObject

/** Work controls shared by the main chat and a bound on-screen assistant conversation. */
internal object ChatWork {
    fun call(operation: String, args: JSONArray, chat: Conversation, browserVoice: String? = null): Any =
        when (operation) {
            "state" -> chat.workState()
            "goal" -> chat.workGoal(args.getString(0), args.optJSONObject(1) ?: JSONObject(), browserVoice)
            "summarize" -> chat.summarize(args.optString(0))
            "compact" -> chat.compactNow()
            "tasks" -> chat.commandTasks()
            "task.retry" -> chat.retrySubtask(args.getString(0))
            else -> throw IllegalArgumentException("Неизвестное действие в чате.")
        }
}
