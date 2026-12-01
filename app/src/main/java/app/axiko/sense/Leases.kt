package app.axiko.sense

/**
 * Who still wants something, and until when. A watcher asks again while it looks; one that
 * stopped asking — a closed page, a lost connection — is forgotten by itself, so nothing has
 * to be told that nobody is looking any more.
 */
class Leases(private val now: () -> Long = System::currentTimeMillis) {
    private val until = HashMap<String, Long>()

    /** Keeps [name] wanted for [ms] more; true when it was not wanted before. */
    @Synchronized
    fun renew(name: String, ms: Long): Boolean {
        val time = now()
        val known = until[name] ?: 0L
        until[name] = maxOf(known, time + ms)
        return known <= time
    }

    /** What is wanted right now. */
    @Synchronized
    fun alive(): Set<String> {
        val time = now()
        until.values.removeAll { it <= time }
        return until.keys.toSet()
    }

    @Synchronized
    fun wanted(name: String): Boolean = (until[name] ?: 0L) > now()

    @Synchronized
    fun drop(name: String) {
        until.remove(name)
    }
}
