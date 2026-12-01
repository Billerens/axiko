package app.axiko.sense

/**
 * The latest picture of the screen and those who wait for the next one. Only the newest frame is
 * kept: a browser that reads slowly skips frames instead of falling behind.
 */
class FrameHub(private val now: () -> Long = System::currentTimeMillis) {
    class Frame(val number: Long, val bytes: ByteArray, val width: Int, val height: Int, val at: Long)

    private val lock = Object()
    private var latest: Frame? = null
    private var count = 0L

    fun publish(bytes: ByteArray, width: Int, height: Int): Frame = synchronized(lock) {
        Frame(++count, bytes, width, height, now()).also {
            latest = it
            lock.notifyAll()
        }
    }

    fun latest(): Frame? = synchronized(lock) { latest }

    /** Forgets the picture: what was on the screen is not shown to whoever comes next. */
    fun clear() = synchronized(lock) { latest = null }

    /** Wakes everyone who waits, with nothing new: they look around and decide whether to go on. */
    fun nudge() = synchronized(lock) { lock.notifyAll() }

    /** A frame newer than number [after], waited for up to [ms]; null when none came or on a nudge. */
    fun await(after: Long, ms: Long): Frame? = synchronized(lock) {
        latest?.takeIf { it.number > after }?.let { return it }
        if (ms > 0) lock.wait(ms)
        latest?.takeIf { it.number > after }
    }
}
