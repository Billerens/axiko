package app.axiko

import app.axiko.agent.awaitSpecializedCompletion
import app.axiko.agent.SpecializedCompletion
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpecializedJobWaitTest {
    @Test
    fun expiredWaitIntervalsDoNotResumeTheAgentBeforeCompletion() {
        val intervals = 8
        var waits = 0
        val done = object : CountDownLatch(1) {
            override fun await(timeout: Long, unit: TimeUnit): Boolean {
                if (++waits == intervals) countDown()
                return super.await(0, TimeUnit.MILLISECONDS)
            }
        }

        assertEquals(SpecializedCompletion.DONE, awaitSpecializedCompletion(done, 60_000) { false })
        assertEquals(intervals, waits)
        assertEquals(0L, done.count)
    }

    @Test
    fun stopReturnsPromptlyWhileTheJobIsStillRunning() {
        val executor = Executors.newSingleThreadExecutor()
        val done = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val stopped = AtomicBoolean(false)
        try {
            val completion = executor.submit<SpecializedCompletion> {
                awaitSpecializedCompletion(done, 60_000) {
                    entered.countDown()
                    stopped.get()
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            stopped.set(true)
            assertEquals(SpecializedCompletion.INTERRUPTED, completion.get(2, TimeUnit.SECONDS))
            assertEquals(1L, done.count)
        } finally {
            done.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun deadlineReturnsWithoutCancellingTheJob() {
        val done = CountDownLatch(1)

        assertEquals(SpecializedCompletion.EXPIRED, awaitSpecializedCompletion(done, 20) { false })
        assertEquals(1L, done.count)
        done.countDown()
        assertEquals(SpecializedCompletion.DONE, awaitSpecializedCompletion(done, 20) { false })
    }
}
