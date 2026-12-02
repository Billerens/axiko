package app.axiko.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Terminals of the Linux environment for pages: a shell on a pseudo-terminal, as in any terminal
 * window. The terminal itself is made inside Linux by `script` (util-linux), so the shell gets job
 * control, colours and full-screen programs; Android's own `stty` changes its size from outside.
 *
 * A terminal outlives the page that opened it: what it printed is kept (the last [KEEP] bytes),
 * and a page that comes back — in another browser too — reads it from where it stopped. Pages
 * read by waiting: [read] answers as soon as there is output, or after a while with nothing.
 */
object Terminal {
    private const val KEEP = 512 * 1024
    private const val MAX_SESSIONS = 8
    private const val READ_LIMIT = 256 * 1024
    private val counter = AtomicInteger()
    private val sessions = ConcurrentHashMap<String, Session>()

    private class Session(val id: String, val number: Int, val process: Process, var cols: Int, var rows: Int) {
        val started = System.currentTimeMillis()
        val lock = Object()
        private val kept = ByteArray(KEEP)

        /** How many bytes the terminal has printed since it started. */
        var end = 0L
            private set

        @Volatile var exit: Int? = null
        @Volatile var tty: String? = null
        val input: OutputStream = process.outputStream

        fun append(data: ByteArray, length: Int) = synchronized(lock) {
            for (index in 0 until length) kept[((end + index) % KEEP).toInt()] = data[index]
            end += length
            lock.notifyAll()
        }

        /** The bytes from [from] (clamped to what is still kept), at most [limit]. */
        fun slice(from: Long, limit: Int): Pair<Long, ByteArray> = synchronized(lock) {
            val start = from.coerceIn(maxOf(0L, end - KEEP), end)
            val length = minOf(end - start, limit.toLong()).toInt()
            start to ByteArray(length) { kept[((start + it) % KEEP).toInt()] }
        }

        fun json(): JSONObject = JSONObject().put("id", id).put("number", number).put("started", started)
            .put("cols", cols).put("rows", rows).apply { exit?.let { put("exit", it) } }
    }

    private fun session(id: String): Session = sessions[id] ?: error("Этот терминал уже закрыт")

    fun list(): JSONArray = JSONArray(sessions.values.sortedBy { it.number }.map { it.json() })

    /** Opens a shell of the given size: `{id, number, …}`. */
    fun open(cols: Int, rows: Int): JSONObject {
        if (sessions.size >= MAX_SESSIONS) error("Открыто уже $MAX_SESSIONS терминалов. Закройте ненужный.")
        val width = cols.coerceIn(10, 500)
        val height = rows.coerceIn(4, 300)
        val number = counter.incrementAndGet()
        val id = "t" + java.lang.Long.toString(System.nanoTime() and 0xffffffffL, 36) + number
        val ttyFile = File(Linux.rootfs, "tmp/.axiko-tty-$id")
        ttyFile.delete()
        // `script` gives the shell a terminal; inside it the shell learns its size and says its name.
        val inner = "stty rows $height cols $width; tty > /tmp/.axiko-tty-$id; exec bash -l"
        val process = Linux.process("exec script -qfe -c '$inner' /dev/null").start()
        val made = Session(id, number, process, width, height)
        sessions[id] = made
        Thread({
            val buffer = ByteArray(16 * 1024)
            runCatching {
                process.inputStream.use { stream ->
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read > 0) made.append(buffer, read)
                        if (made.tty == null) findTty(made, ttyFile)
                    }
                }
            }
            made.exit = runCatching { process.waitFor() }.getOrDefault(-1)
            ttyFile.delete()
            synchronized(made.lock) { made.lock.notifyAll() }
            Pages.broadcast("linux.terminals", list().toString())
        }, "terminal-$id").apply { isDaemon = true; start() }
        Pages.broadcast("linux.terminals", list().toString())
        return made.json()
    }

    private fun findTty(session: Session, file: File) {
        val name = runCatching { file.readText().trim() }.getOrNull() ?: return
        if (!name.matches(Regex("/dev/pts/\\d+"))) return
        session.tty = name
        file.delete()
        // A size asked for before the terminal was known.
        resize(session.id, session.cols, session.rows, force = true)
    }

    /** What the page typed: text as the terminal sends it (keys, escapes, pasted text). */
    fun write(id: String, data: String) {
        val target = session(id)
        if (target.exit != null) error("Программа в этом терминале завершилась")
        synchronized(target.input) {
            target.input.write(data.toByteArray(Charsets.UTF_8))
            target.input.flush()
        }
    }

    /**
     * Output from [from] on: `{from, to, data (base64), exit?}`. Waits up to [waitMs] when there
     * is nothing new yet. `from` is where the returned bytes begin: later than asked when the
     * oldest part is no longer kept.
     */
    fun read(id: String, from: Long, waitMs: Long): JSONObject {
        val target = session(id)
        val deadline = System.currentTimeMillis() + waitMs.coerceIn(0, 25_000)
        synchronized(target.lock) {
            while (target.end <= from && target.exit == null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                target.lock.wait(left)
            }
        }
        val (start, bytes) = target.slice(from, READ_LIMIT)
        return JSONObject().put("from", start).put("to", start + bytes.size)
            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .apply { target.exit?.let { if (start + bytes.size >= target.end) put("exit", it) } }
    }

    fun resize(id: String, cols: Int, rows: Int, force: Boolean = false) {
        val target = session(id)
        val width = cols.coerceIn(10, 500)
        val height = rows.coerceIn(4, 300)
        if (!force && width == target.cols && height == target.rows) return
        target.cols = width
        target.rows = height
        val tty = target.tty ?: return
        // The kernel tells the programs on the terminal (SIGWINCH) when its size changes.
        runCatching {
            ProcessBuilder("/system/bin/stty", "-F", tty, "rows", height.toString(), "cols", width.toString())
                .redirectErrorStream(true).start().waitFor()
        }
    }

    fun close(id: String) {
        val target = sessions.remove(id) ?: return
        runCatching { target.input.close() }
        Linux.end(target.process)
        synchronized(target.lock) { target.lock.notifyAll() }
        Pages.broadcast("linux.terminals", list().toString())
    }

    fun closeAll() {
        sessions.keys.toList().forEach(::close)
    }
}
