package app.axiko.sense

import kotlin.math.abs
import kotlin.math.max

/**
 * A touch traced somewhere else, cut into pieces the phone can play back. One piece moves at an
 * even speed, so the trace is cut by time: a finger that rested before it moved, or sped up before
 * it let go, does the same on the phone.
 */
object Strokes {
    class Point(val x: Float, val y: Float, val t: Long)

    /** A piece of the touch: its points, the first being where the piece before ended, and how long it takes. */
    class Segment(val points: List<Point>, val ms: Long)

    /** The longest touch played back; what is traced beyond it is dropped. */
    const val LONGEST = 20_000L
    private const val TAP = 60L

    /**
     * [trace] is the touch as it went, with times from its start. [slice] is how long one piece
     * lasts at least, [most] how many pieces there may be; [still] is how far a finger may wander
     * and still be resting.
     */
    fun plan(trace: List<Point>, slice: Long = 80, most: Int = 24, still: Float = 6f): List<Segment> {
        if (trace.isEmpty()) return emptyList()
        val points = ArrayList<Point>()
        for (point in trace) {
            val t = point.t.coerceIn(points.lastOrNull()?.t ?: 0L, LONGEST)
            points.add(Point(point.x, point.y, t))
            if (point.t >= LONGEST) break
        }
        val first = points.first()
        val total = points.last().t - first.t
        if (points.all { abs(it.x - first.x) <= still && abs(it.y - first.y) <= still }) {
            return listOf(Segment(listOf(first), max(total, TAP)))
        }
        val step = max(slice, (total + most - 1) / most)
        val segments = ArrayList<Segment>()
        var piece = arrayListOf(first)
        for (point in points.drop(1)) {
            piece.add(point)
            if (point.t - piece.first().t >= step) {
                segments.add(Segment(piece, point.t - piece.first().t))
                piece = arrayListOf(point)
            }
        }
        // What is left is shorter than a piece; a swipe quicker than one piece is all of it.
        if (piece.size > 1) segments.add(Segment(piece, max(piece.last().t - piece.first().t, 1L)))
        return segments
    }
}
