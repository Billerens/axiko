package app.axiko.agent

import app.axiko.App
import java.util.concurrent.Callable
import kotlin.math.ceil
import kotlin.math.pow
import org.json.JSONObject

/** The retry count excludes the first model request. The local cap is independent of Retry-After. */
internal class RetryPolicy private constructor(
    val limit: Int,
    private val initialMs: Long,
    private val multiplier: Double,
    private val maxMs: Long,
    private val automatic: Boolean,
) {
    fun allows(attempt: Int): Boolean = limit == UNLIMITED || attempt < limit

    fun delayMs(attempt: Int, retryAfterMs: Long): Long {
        val local = ceil((initialMs * multiplier.pow(attempt.coerceAtLeast(0))).coerceAtMost(maxMs.toDouble())).toLong()
        return maxOf(local, retryAfterMs)
    }

    fun nextDelay(error: LlmError?, attempt: Int, waitedMs: Long): Long? {
        if (error == null || !allows(attempt)) return null
        val retryable = if (automatic) error.retryInRoutine else error.retryable
        if (!retryable) return null
        val delay = delayMs(attempt, error.retryAfterMs)
        // An unattended invocation has no Stop button. Never shorten the provider's Retry-After.
        if (automatic && delay > 300_000L - waitedMs) return null
        return delay
    }

    companion object {
        const val UNLIMITED = -1

        fun configured(automatic: Boolean = false): RetryPolicy = read(
            App.prefs.getString("chat.retryLimit", null),
            App.prefs.getString("chat.retryInitialDelaySec", null),
            App.prefs.getString("chat.retryBackoffMultiplier", null),
            App.prefs.getString("chat.retryMaxDelaySec", null),
            automatic,
        )

        fun read(limit: String?, initialSec: String?, factor: String?, maxSec: String?, automatic: Boolean = false): RetryPolicy {
            val count = when {
                limit?.trim() == "unlimited" -> if (automatic) 10 else UNLIMITED
                else -> limit?.trim()?.toIntOrNull()?.coerceIn(0, 10) ?: if (automatic) 5 else 2
            }
            val initial = (initialSec?.trim()?.toIntOrNull()?.coerceIn(1, 300) ?: if (automatic) 2 else 1) * 1_000L
            val multiplier = factor?.trim()?.toDoubleOrNull()?.takeIf(Double::isFinite)?.coerceIn(1.0, 5.0)
                ?: if (automatic) 3.0 else 2.0
            val max = (maxSec?.trim()?.toIntOrNull()?.coerceIn(1, 3_600) ?: 60) * 1_000L
            return RetryPolicy(count, initial, multiplier, maxOf(initial, max), automatic)
        }

        fun nextAttempt(attempt: Int): Int = attempt.coerceAtMost(Int.MAX_VALUE - 1) + 1
    }
}

/** Automatic routines can call the agent, think(), or a model directly from synchronous script code. */
internal class RoutineRequests(private val enabled: Callable<Boolean>) {
    val policy = RetryPolicy.configured(automatic = true)

    fun checkEnabled() {
        if (!enabled.call()) throw LlmError("Рутина отключена или изменена")
    }

    /** Only the provider request is repeated. Earlier statements of a script may have side effects. */
    fun complete(request: () -> JSONObject): JSONObject {
        var attempt = 0
        var waitedMs = 0L
        while (true) {
            try {
                val response = request()
                val choice = response.optJSONArray("choices")?.optJSONObject(0)
                val message = choice?.optJSONObject("message")
                val hasText = message != null && !message.isNull("content") && message.optString("content").isNotBlank()
                val hasTools = (message?.optJSONArray("tool_calls")?.length() ?: 0) > 0
                if (hasText || hasTools) return response
                throw LlmError("Пустой ответ модели", retryable = choice?.optString("finish_reason") != "length")
            } catch (error: LlmError) {
                val delay = policy.nextDelay(error, attempt, waitedMs) ?: throw error
                Thread.sleep(delay)
                waitedMs += delay
                attempt++
                checkEnabled()
            }
        }
    }

    fun run(task: Runnable) {
        current.set(this)
        try {
            task.run()
        } finally {
            current.remove()
        }
    }

    companion object {
        private val current = ThreadLocal<RoutineRequests>()
        fun active(): RoutineRequests? = current.get()
    }
}

/** Sleeps without polling the connection. Stop wakes the current wait, even for a huge Retry-After. */
internal class RetryWaiter(private val nowMs: () -> Long) {
    private val lock = Object()

    fun remaining(delayMs: Long, startedAtMs: Long): Long =
        (delayMs - (nowMs() - startedAtMs).coerceAtLeast(0)).coerceAtLeast(0)

    fun wake() = synchronized(lock) { lock.notifyAll() }

    fun await(delayMs: Long, startedAtMs: Long, cancelled: () -> Boolean): Boolean = synchronized(lock) {
        while (!cancelled()) {
            val left = remaining(delayMs, startedAtMs)
            if (left == 0L) return true
            // Bound each wait to avoid overflowing a platform timer and to recheck after sleep.
            lock.wait(left.coerceAtMost(60_000L))
        }
        false
    }
}
