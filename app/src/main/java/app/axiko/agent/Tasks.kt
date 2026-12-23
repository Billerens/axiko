package app.axiko.agent

import app.axiko.core.Pages
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What the agents are doing and what they did lately. A turn of a chat is a task; so is every
 * piece of work a turn hands out to run beside it. The owner sees them on the "Задачи" screen:
 * what goes on now, at which step, and what came of the recent ones — without opening each chat.
 *
 * A task that was running when the app was killed is remembered as interrupted, so it can be
 * taken up again instead of being silently lost.
 */
object Tasks {
    internal data class Scope(val agent: String, val thread: String, val persistent: Boolean)

    class Entry internal constructor(
        val key: String,
        val agent: String,
        val thread: String,
        val title: String,
        /** The task this one is a part of, for work handed out by another. */
        val parent: String?,
        val started: Long = System.currentTimeMillis(),
        internal val scope: Scope,
        internal val root: String = key,
        internal val depth: Int = 0,
        internal val replay: String? = null,
        internal val retryOf: String? = null,
        /** For handed-out work: the tool call of the parent task that started it. */
        internal val call: String? = null,
    ) {
        /** The model it runs on, once it has asked one. */
        @Volatile var model = ""
        /** Its conversation is kept: it can be opened and gone on with. */
        @Volatile var session = false
        @Volatile var step = 0
        @Volatile var note = ""
        @Volatile var state = RUNNING
        @Volatile var ended = 0L
        @Volatile var result = ""

        /**
         * Where the task's time went, by kind ("model", "tool:<name>", "snapshot", "finish"):
         * {n, wall, cpu, app} in milliseconds — wall time, the processor of the agent's own thread,
         * and the processor of the whole app meanwhile (tools that run code do it on other threads).
         */
        val costs = JSONObject()

        /** Measures [work] and adds it to [kind]. */
        fun <T> cost(kind: String, work: () -> T): T {
            val wall = System.currentTimeMillis()
            val cpu = android.os.SystemClock.currentThreadTimeMillis()
            val app = android.os.Process.getElapsedCpuTime()
            try {
                return work()
            } finally {
                add(kind, System.currentTimeMillis() - wall, android.os.SystemClock.currentThreadTimeMillis() - cpu, android.os.Process.getElapsedCpuTime() - app)
            }
        }

        fun add(kind: String, wall: Long, cpu: Long, app: Long) = synchronized(costs) {
            val row = costs.optJSONObject(kind) ?: JSONObject().also { costs.put(kind, it) }
            row.put("n", row.optLong("n") + 1).put("wall", row.optLong("wall") + wall)
                .put("cpu", row.optLong("cpu") + cpu).put("app", row.optLong("app") + app)
        }

        fun json(): JSONObject = JSONObject()
            .put("key", key).put("agent", agent).put("thread", thread).put("title", title).put("parent", parent ?: JSONObject.NULL)
            .put("started", started).put("ended", ended).put("step", step).put("note", note).put("state", state).put("result", result)
            .put("model", model).put("session", session).put("call", call ?: JSONObject.NULL)
            .put("costs", synchronized(costs) { JSONObject(costs.toString()) })

        internal fun stored(): JSONObject = json().put("scopeAgent", scope.agent).put("scopeThread", scope.thread)
            .put("root", root).put("depth", depth).put("replay", replay).put("retryOf", retryOf)
    }

    const val RUNNING = "run"
    const val DONE = "done"
    const val STOPPED = "stopped"
    const val FAILED = "error"
    const val INTERRUPTED = "interrupted"

    private val journal = TaskJournal({ File(Workspace.state, "tasks.json") }) { Pages.broadcast("tasks", "null") }

    internal fun begin(agent: String, thread: String, title: String, parent: Entry?,
                       scope: Scope, replay: String?, call: String? = null) = journal.begin(agent, thread, title, parent, scope, replay, call)
    fun progress(task: Entry, step: Int, note: String) = journal.progress(task, step, note)
    fun end(task: Entry, state: String, result: String) = journal.end(task, state, result).also { tidy() }
    fun list(): JSONArray = journal.list()
    internal fun running(): Boolean = journal.running()
    fun interrupted(): List<Entry> = journal.interrupted()
    fun forget(key: String) = journal.forget(key).also { tidy() }
    internal fun forgetThread(agent: String, thread: String) = journal.forgetThread(agent, thread).also { tidy() }
    internal fun find(scope: Scope, key: String): Entry? = journal.find(scope, key)
    internal fun handedOut(scope: Scope): Map<String, List<JSONObject>> = journal.handedOut(scope)
    internal fun sessions(scope: Scope): JSONObject = journal.sessions(scope)

    /** The kept conversations of tasks the journal no longer remembers are dropped with them. */
    private fun tidy() {
        runCatching { Subsessions.keep(journal.keys()) }
    }
    internal fun inChat(scope: Scope, idle: Boolean): JSONArray = journal.inChat(scope, idle)
    internal fun retry(scope: Scope, key: String): Entry? = journal.retry(scope, key)
}

/** Keeps the task tree and saves only the rows associated with durable work. */
internal class TaskJournal(private val file: () -> File, private val changed: () -> Unit = {}) {
    private val live = LinkedHashMap<String, Entry>()
    private val recent = ArrayList<Entry>()
    private var loaded = false

    @Synchronized
    fun running(): Boolean = live.isNotEmpty()

    private fun read(saved: JSONObject): Entry? {
        fun optional(key: String): String? = (saved.opt(key) as? String)?.takeIf(String::isNotBlank)
        val parent = optional("parent")
        // Old journals never retained child reports and stored no owning chat for live children.
        if (parent != null && !saved.has("scopeThread")) return null
        val key = saved.getString("key")
        val agent = saved.getString("agent")
        val thread = saved.optString("thread")
        return Entry(key, agent, thread, saved.optString("title"), parent, saved.optLong("started"),
            Scope(saved.optString("scopeAgent", agent), saved.optString("scopeThread", thread), true),
            saved.optString("root", key), saved.optInt("depth"),
            optional("replay"), optional("retryOf"), optional("call")).apply {
            model = saved.optString("model")
            session = saved.optBoolean("session")
            step = saved.optInt("step")
            note = saved.optString("note")
            state = saved.optString("state", Tasks.DONE)
            ended = saved.optLong("ended")
            result = saved.optString("result")
            saved.optJSONObject("costs")?.let { stored -> stored.keys().forEach { costs.put(it, stored.get(it)) } }
        }
    }

    /** Reads what was saved. Whatever was still running then did not finish: the app was killed under it. */
    private fun load() {
        if (loaded) return
        loaded = true
        val saved = runCatching { JSONObject(file().readText()) }.getOrNull() ?: return
        val all = saved.optJSONArray("tasks") ?: return
        for (i in 0 until all.length()) {
            val task = runCatching { read(all.getJSONObject(i)) }.getOrNull() ?: continue
            if (task.state == Tasks.RUNNING) {
                task.state = Tasks.INTERRUPTED
                task.ended = saved.optLong("saved", task.started)
            }
            recent.add(task)
        }
        trim()
    }

    private fun save() {
        val all = JSONArray()
        (live.values + recent).filter { it.scope.persistent }.forEach { all.put(it.stored()) }
        runCatching { writeChatState(file(), JSONObject().put("saved", System.currentTimeMillis()).put("tasks", all)) }
    }

    private fun trim() {
        var roots = 0
        var children = 0
        recent.removeAll { if (it.parent == null) ++roots > KEEP_ROOTS else ++children > KEEP_CHILDREN }
        val rootKeys = (live.values + recent).filter { it.parent == null }.mapTo(HashSet()) { it.key }
        recent.removeAll { it.parent != null && it.root !in rootKeys }
    }

    private fun freshKey() = "t" + java.util.UUID.randomUUID().toString()

    @Synchronized
    fun begin(agent: String, thread: String, title: String, parent: Entry?, scope: Scope, replay: String?, call: String? = null): Entry {
        load()
        val key = freshKey()
        val task = Entry(key, agent, thread, title.lineSequence().firstOrNull().orEmpty().take(120), parent?.key,
            scope = scope, root = parent?.root ?: key, depth = (parent?.depth ?: -1) + 1,
            replay = replay?.takeIf { parent != null && it.length <= MAX_REPLAY }, call = call.takeIf { parent != null })
        // Resuming moves the former root out of the global interrupted list and keeps its reports.
        if (parent == null) recent.filter {
            it.parent == null && it.scope == scope && it.state == Tasks.INTERRUPTED
        }.forEach { it.state = Tasks.STOPPED }
        live[task.key] = task
        save()
        changed()
        return task
    }

    fun progress(task: Entry, step: Int, note: String) {
        task.step = step
        task.note = note.take(140)
        changed()
    }

    @Synchronized
    fun end(task: Entry, state: String, result: String) {
        task.state = state
        task.result = result.take(if (task.parent == null) 400 else MAX_REPORT)
        task.ended = System.currentTimeMillis()
        if (live.remove(task.key) == null) return
        recent.add(0, task)
        trim()
        save()
        changed()
    }

    @Synchronized
    fun retry(scope: Scope, key: String): Entry? {
        load()
        val failed = recent.firstOrNull { it.key == key && it.scope == scope && retryable(it) } ?: return null
        if ((live.values + recent).any { it.retryOf == key && it.state != Tasks.STOPPED }) return null
        val retry = Entry(freshKey(), failed.agent, failed.thread, failed.title, failed.parent,
            scope = scope, root = failed.root, depth = failed.depth, replay = failed.replay, retryOf = failed.key, call = failed.call)
        live[retry.key] = retry
        save()
        changed()
        return retry
    }

    @Synchronized
    fun inChat(scope: Scope, idle: Boolean): JSONArray {
        load()
        val entries = (live.values + recent).filter { it.scope == scope }
        val superseded = entries.filter { it.state != Tasks.STOPPED }.mapNotNullTo(HashSet()) { it.retryOf }
        val children = entries.groupBy { it.parent }
        val out = JSONArray()
        val visited = HashSet<String>()
        fun add(task: Entry, depth: Int) {
            if (!visited.add(task.key)) return
            out.put(task.json().put("depth", depth).put("retryOf", task.retryOf)
                .put("canRetry", idle && retryable(task) && task.key !in superseded))
            children[task.key].orEmpty().sortedBy { it.started }.forEach { add(it, depth + 1) }
        }
        children[null].orEmpty().sortedWith(compareByDescending<Entry> { it.state == Tasks.RUNNING }.thenByDescending { it.started })
            .forEach { add(it, 0) }
        entries.filter { it.key !in visited }.forEach { add(it, it.depth) }
        return out
    }

    @Synchronized
    fun find(scope: Scope, key: String): Entry? {
        load()
        return (live.values + recent).firstOrNull { it.key == key && it.scope == scope }
    }

    @Synchronized
    fun keys(): Set<String> {
        load()
        return (live.values + recent).mapTo(HashSet()) { it.key }
    }

    /** How many kept conversations of handed-out work the chat has, and how many of them are going on. */
    @Synchronized
    fun sessions(scope: Scope): JSONObject {
        load()
        val kept = (live.values + recent).filter { it.scope == scope && it.session }
        return JSONObject().put("total", kept.size).put("running", kept.count { it.state == Tasks.RUNNING })
    }

    /**
     * The work each tool call of the chat handed out, by the call: `{key, name, note, state, model}`
     * in the order it began. A piece that was taken up again is shown by its latest run.
     */
    @Synchronized
    fun handedOut(scope: Scope): Map<String, List<JSONObject>> {
        load()
        val entries = (live.values + recent).filter { it.scope == scope && it.call != null }
        val superseded = (live.values + recent).filter { it.scope == scope && it.state != Tasks.STOPPED }.mapNotNullTo(HashSet()) { it.retryOf }
        return entries.filter { it.key !in superseded }.sortedBy { it.started }.groupBy({ it.call!! }) { task ->
            val running = task.state == Tasks.RUNNING
            val said = if (running) (if (task.step > 0) "шаг ${task.step}" else "") else task.result.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            JSONObject().put("key", if (task.session) task.key else JSONObject.NULL).put("name", task.title)
                .put("note", said.take(120)).put("model", task.model)
                .put("state", if (running) "run" else if (task.state == Tasks.DONE) "ok" else "error")
        }
    }

    private fun retryable(task: Entry) = task.replay != null && task.parent != null &&
        (task.state == Tasks.FAILED || task.state == Tasks.INTERRUPTED)

    /** Running first (parts right after their task), then the interrupted and the recent ones. */
    @Synchronized
    fun list(): JSONArray {
        load()
        val out = JSONArray()
        val children = live.values.groupBy { it.parent }
        fun add(task: Entry) {
            out.put(task.json())
            children[task.key].orEmpty().forEach(::add)
        }
        live.values.filter { it.parent == null || !live.containsKey(it.parent) }.forEach(::add)
        recent.filter { it.parent == null }.forEach { out.put(it.json()) }
        return out
    }

    @Synchronized
    fun interrupted(): List<Entry> {
        load()
        return recent.filter { it.parent == null && it.state == Tasks.INTERRUPTED }
    }

    @Synchronized
    fun forget(key: String) {
        load()
        val removedRoots = recent.filter { it.parent == null && (it.key == key || key == "*" && it.state != Tasks.INTERRUPTED) }
            .mapTo(HashSet()) { it.key }
        if (recent.removeAll { it.key == key || it.root in removedRoots }) save()
        changed()
    }

    @Synchronized
    fun forgetThread(agent: String, thread: String) {
        load()
        val scope = Scope(agent, thread, true)
        val running = live.values.removeAll { it.scope == scope }
        val completed = recent.removeAll { it.scope == scope }
        if (running || completed) {
            save()
            changed()
        }
    }

    private companion object {
        const val KEEP_ROOTS = 40
        const val KEEP_CHILDREN = 160
        const val MAX_REPLAY = 32_000
        const val MAX_REPORT = 16_000
    }
}

private typealias Entry = Tasks.Entry
private typealias Scope = Tasks.Scope
