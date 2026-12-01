package app.axiko

import app.axiko.sense.FrameHub
import app.axiko.sense.Strokes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CastTest {
    private fun trace(vararg points: Triple<Int, Int, Long>) =
        points.map { Strokes.Point(it.first.toFloat(), it.second.toFloat(), it.third) }

    @Test
    fun hubKeepsOnlyTheNewestFrame() {
        val hub = FrameHub()
        assertNull(hub.await(-1, 0))
        hub.publish(byteArrayOf(1), 2, 2)
        val second = hub.publish(byteArrayOf(2), 2, 2)
        assertSame(second, hub.await(-1, 0))
        assertNull(hub.await(second.number, 0))
        hub.clear()
        assertNull(hub.latest())
        // Numbers go on after a clearing: a browser that saw frame 2 still gets the next one.
        assertTrue(hub.publish(byteArrayOf(3), 2, 2).number > second.number)
    }

    @Test
    fun hubWakesTheOneWhoWaits() {
        val hub = FrameHub()
        val waiting = CountDownLatch(1)
        var got: FrameHub.Frame? = null
        val reader = Thread {
            waiting.countDown()
            got = hub.await(-1, 5_000)
        }
        reader.start()
        waiting.await(1, TimeUnit.SECONDS)
        Thread.sleep(50)
        val frame = hub.publish(byteArrayOf(7), 4, 4)
        reader.join(2_000)
        assertSame(frame, got)
    }

    @Test
    fun aPointThatStaysIsATapOrALongPress() {
        val tap = Strokes.plan(trace(Triple(100, 200, 0), Triple(102, 201, 40)))
        assertEquals(1, tap.size)
        assertEquals(1, tap[0].points.size)
        assertEquals(60, tap[0].ms)
        val press = Strokes.plan(trace(Triple(100, 200, 0), Triple(101, 200, 900)))
        assertEquals(1, press.size)
        assertEquals(900, press[0].ms)
    }

    @Test
    fun aTraceKeepsItsPauseAndItsPace() {
        // Rests for 600 ms, then moves 300 px in 200 ms.
        val segments = Strokes.plan(trace(
            Triple(100, 100, 0), Triple(100, 100, 600), Triple(200, 100, 700), Triple(400, 100, 800),
        ))
        assertEquals(listOf(600L, 100L, 100L), segments.map { it.ms })
        assertEquals(800L, segments.sumOf { it.ms })
        // Every piece starts where the one before ended.
        segments.zipWithNext().forEach { (before, after) ->
            assertEquals(before.points.last().x, after.points.first().x)
            assertEquals(before.points.last().t, after.points.first().t)
        }
    }

    @Test
    fun aLongTraceIsCutIntoFewPiecesAndAnEndlessOneIsCutShort() {
        val long = (0..1000).map { Strokes.Point(it.toFloat(), 0f, it * 10L) }
        val segments = Strokes.plan(long)
        assertTrue(segments.size <= 24)
        assertEquals(10_000L, segments.sumOf { it.ms })
        val endless = Strokes.plan(listOf(Strokes.Point(0f, 0f, 0), Strokes.Point(500f, 0f, 90_000)))
        assertEquals(Strokes.LONGEST, endless.sumOf { it.ms })
    }

    @Test
    fun aQuickSwipeIsOnePiece() {
        val segments = Strokes.plan(trace(Triple(500, 1500, 0), Triple(500, 1000, 20), Triple(500, 400, 45)))
        assertEquals(1, segments.size)
        assertEquals(3, segments[0].points.size)
        assertEquals(45, segments[0].ms)
    }
}
