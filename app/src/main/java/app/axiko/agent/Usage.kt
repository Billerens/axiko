package app.axiko.agent

import app.axiko.App
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

/**
 * What the models cost: tokens and money per day and per who asked (an agent or a role).
 * Agents that work in the background spend unseen, so there is a daily limit to stop at.
 */
object Usage {
    private const val KEEP_DAYS = 60
    private val file: File get() = File(Workspace.state, "usage.json")
    private val ephemeral = WeakHashMap<Conversation, JSONObject>()

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun load(): JSONObject = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    /** The daily limit in dollars; 0 means none. */
    val budget: Double get() = App.prefs.getString("budget.daily", "0")?.replace(',', '.')?.toDoubleOrNull() ?: 0.0

    /**
     * Adds one answer's usage as the provider reported it. Money is known only when the
     * provider says it (OpenRouter does); tokens always.
     */
    @Synchronized
    fun record(who: String, model: String, usage: JSONObject?, session: Conversation? = null) {
        if (session != null) runCatching { recordSession(session, model, usage) }
        usage ?: return
        val all = load()
        val day = all.optJSONObject(today()) ?: JSONObject().also { all.put(today(), it) }
        val entry = day.optJSONObject(who) ?: JSONObject().also { day.put(who, it) }
        val cached = usage.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens") ?: 0
        entry.put("calls", entry.optInt("calls") + 1)
        entry.put("input", entry.optLong("input") + usage.optLong("prompt_tokens"))
        entry.put("output", entry.optLong("output") + usage.optLong("completion_tokens"))
        entry.put("cached", entry.optLong("cached") + cached)
        entry.put("cost", entry.optDouble("cost", 0.0) + usage.optDouble("cost", 0.0))
        entry.put("model", model)
        val days = all.keys().asSequence().toList().sorted()
        days.dropLast(KEEP_DAYS).forEach { all.remove(it) }
        runCatching { file.writeText(all.toString()) }
    }

    @Synchronized
    internal fun session(chat: Conversation): JSONObject {
        val data = if (!chat.persists) ephemeral[chat] else runCatching {
            sessionFile(chat.id, chat.thread)?.let(::loadSession)
        }.getOrNull()
        return SessionUsage.report(data)
    }

    @Synchronized
    internal fun forget(agent: String, thread: String) {
        sessionFile(agent, thread)?.delete()
    }

    private fun recordSession(chat: Conversation, model: String, usage: JSONObject?) {
        if (!chat.persists) {
            SessionUsage.record(ephemeral.getOrPut(chat) { JSONObject() }, model, usage)
            return
        }
        val stats = sessionFile(chat.id, chat.thread) ?: return
        val data = loadSession(stats) ?: JSONObject()
        SessionUsage.record(data, model, usage)
        writeChatState(stats, data)
    }

    private fun loadSession(file: File): JSONObject? =
        if (file.isFile) JSONObject(file.readText()) else null

    private fun sessionFile(agent: String, thread: String): File? {
        if (!Threads.validId(thread) || agent.isBlank() || agent.length > 160 || agent == "." || agent == ".." ||
            agent.any { it in "/\\:\u0000" }
        ) return null
        return File(File(File(Workspace.state, "usage-sessions"), agent), thread + ".json")
    }

    @Synchronized
    fun spentToday(): Double {
        val day = load().optJSONObject(today()) ?: return 0.0
        return day.keys().asSequence().sumOf { day.getJSONObject(it).optDouble("cost", 0.0) }
    }

    /** Refuses a request once today's spending has reached the limit. */
    fun guard() {
        val limit = budget
        if (limit > 0 && spentToday() >= limit) {
            throw LlmError(
                "Дневной лимит трат исчерпан: потрачено \$${"%.2f".format(Locale.US, spentToday())} из \$${"%.2f".format(Locale.US, limit)}. " +
                    "Лимит меняется в разделе «Расход» в «Настройки».",
            )
        }
    }

    /** `{budget, days: [{day, cost, input, output, cached, who: {...}}]}` for the last [days], newest first. */
    @Synchronized
    fun summary(days: Int): JSONObject {
        val all = load()
        val list = org.json.JSONArray()
        for (day in all.keys().asSequence().toList().sortedDescending().take(days)) {
            val who = all.getJSONObject(day)
            val total = JSONObject().put("day", day).put("who", who)
            for (field in listOf("input", "output", "cached", "calls")) {
                total.put(field, who.keys().asSequence().sumOf { who.getJSONObject(it).optLong(field) })
            }
            total.put("cost", who.keys().asSequence().sumOf { who.getJSONObject(it).optDouble("cost", 0.0) })
            list.put(total)
        }
        return JSONObject().put("budget", budget).put("days", list)
    }
}

/** Totals preserve which measurements were actually reported, including when a session mixes models. */
internal object SessionUsage {
    private data class Measurement(val name: String, val value: Number)

    fun record(data: JSONObject, model: String, usage: JSONObject?) {
        val measurements = buildList {
            token(usage, "prompt_tokens")?.let { add(Measurement("input", it)) }
            token(usage, "completion_tokens")?.let { add(Measurement("output", it)) }
            token(usage?.optJSONObject("prompt_tokens_details"), "cached_tokens")?.let { add(Measurement("cached", it)) }
            usage?.optDouble("cost", Double.NaN)?.takeIf { it.isFinite() && it >= 0 }?.let { add(Measurement("cost", it)) }
        }
        val models = data.optJSONObject("models") ?: JSONObject().also { data.put("models", it) }
        val modelEntry = models.optJSONObject(model) ?: JSONObject().also { models.put(model, it) }
        accumulate(data, measurements)
        accumulate(modelEntry, measurements)
    }

    fun report(data: JSONObject?): JSONObject {
        val result = if (data == null) JSONObject() else JSONObject(data.toString())
        val models = result.optJSONObject("models")
        val list = if (models == null) emptyList() else models.keys().asSequence().map { model ->
            models.getJSONObject(model).put("model", model)
        }.sortedByDescending { it.optLong("calls") }.toList()
        return result.put("tracked", data != null).put("calls", result.optLong("calls")).put("models", JSONArray(list))
    }

    private fun accumulate(entry: JSONObject, measurements: List<Measurement>) {
        entry.put("calls", entry.optLong("calls") + 1)
        if (measurements.isEmpty()) return
        val reported = entry.optJSONObject("reported") ?: JSONObject().also { entry.put("reported", it) }
        for ((name, value) in measurements) {
            val total = if (value is Double) entry.optDouble(name, 0.0) + value else entry.optLong(name) + value.toLong()
            entry.put(name, total)
            reported.put(name, reported.optLong(name) + 1)
        }
    }

    private fun token(value: JSONObject?, name: String): Long? =
        value?.optLong(name, -1)?.takeIf { it >= 0 }
}
