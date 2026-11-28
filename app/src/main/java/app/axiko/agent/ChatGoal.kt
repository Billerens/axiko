package app.axiko.agent

import org.json.JSONObject
import java.util.UUID

/** One owner-authored objective. Execution stays in the conversation's ordinary worker. */
internal data class ChatGoal(
    val id: String,
    val objective: String,
    val criterion: String,
    val status: String,
    val progress: String,
    val updatedAt: Long,
) {
    val active: Boolean get() = status == "active"

    fun json(running: Boolean = false): JSONObject = JSONObject()
        .put("id", id).put("objective", objective).put("criterion", criterion)
        .put("status", status).put("progress", progress).put("updatedAt", updatedAt).put("running", running)

    fun revised(payload: JSONObject): ChatGoal {
        val (title, doneWhen) = fields(payload)
        if (title == objective && doneWhen == criterion) return this
        return copy(objective = title, criterion = doneWhen,
            status = if (status == "done") "paused" else status, updatedAt = System.currentTimeMillis())
    }

    fun status(value: String): ChatGoal = copy(status = value, updatedAt = System.currentTimeMillis())

    fun report(note: String, done: Boolean): ChatGoal {
        require(note.isNotBlank()) { "Кратко опишите прогресс или результат проверки цели." }
        return copy(progress = note.trim().take(2_000), status = if (done) "done" else "active",
            updatedAt = System.currentTimeMillis())
    }

    companion object {
        fun create(payload: JSONObject): ChatGoal {
            val (objective, criterion) = fields(payload)
            return ChatGoal(UUID.randomUUID().toString(), objective, criterion, "active", "", System.currentTimeMillis())
        }

        fun read(json: JSONObject): ChatGoal? {
            val id = json.optString("id")
            val objective = json.optString("objective").take(2_000)
            val criterion = json.optString("criterion").take(2_000)
            val status = json.optString("status")
            if (id.isBlank() || objective.isBlank() || criterion.isBlank() || status !in setOf("active", "paused", "done")) return null
            return ChatGoal(id, objective, criterion, status, json.optString("progress").take(2_000), json.optLong("updatedAt"))
        }

        private fun fields(payload: JSONObject): Pair<String, String> {
            val objective = (payload.opt("objective") as? String)?.trim().orEmpty()
            val criterion = (payload.opt("criterion") as? String)?.trim().orEmpty()
            require(objective.length in 1..2_000 && criterion.length in 1..2_000) {
                "Укажите цель и критерий готовности, до 2000 символов каждый."
            }
            return objective to criterion
        }
    }
}
