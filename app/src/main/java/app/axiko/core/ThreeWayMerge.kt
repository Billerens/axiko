package app.axiko.core

/**
 * A line merge of two versions that grew from one base, the way version control merges branches:
 * what the owner changed and what the factory changed are both kept. A stretch both of them
 * changed differently is a conflict; it keeps the local lines and is listed for a model to resolve.
 */
internal object ThreeWayMerge {
    private const val MAX_CELLS = 4_000_000L

    /** The lines of [base] from [from] until [to] replaced with [lines]. */
    private data class Change(val from: Int, val to: Int, val lines: List<String>)

    /** One stretch both sides changed: the base lines and what each side made of them. */
    internal data class Conflict(val base: String, val local: String, val factory: String)

    /** The merged lines, with a [Conflict] in place of every stretch both sides changed differently. */
    internal data class Result(val parts: List<Any>) {
        val conflicts: List<Conflict> get() = parts.filterIsInstance<Conflict>()

        /** The text with every conflict resolved by [resolve]; an empty resolution leaves no line. */
        fun text(resolve: (Int, Conflict) -> String): String {
            var index = 0
            val lines = ArrayList<String>()
            for (part in parts) {
                if (part is Conflict) resolve(index++, part).takeIf(String::isNotEmpty)?.let { lines.addAll(it.split('\n')) }
                else lines.add(part as String)
            }
            return lines.joinToString("\n")
        }
    }

    /** Texts are compared by lines; a text ending with a newline has an empty last line. */
    fun merge(base: String, local: String, factory: String): Result {
        val origin = base.split('\n')
        val mine = changes(origin, local.split('\n'))
        val theirs = changes(origin, factory.split('\n'))
        val all = (mine.map { true to it } + theirs.map { false to it }).sortedWith(compareBy({ it.second.from }, { it.second.to }))
        val parts = ArrayList<Any>()
        var cursor = 0
        var index = 0
        while (index < all.size) {
            // A group of changes that touch each other, taken together.
            var end = index + 1
            var from = all[index].second.from
            var to = all[index].second.to
            while (end < all.size && overlaps(from, to, all[end].second)) {
                to = maxOf(to, all[end].second.to)
                end++
            }
            val group = all.subList(index, end)
            for (line in origin.subList(cursor, from)) parts.add(line)
            val ours = group.filter { it.first }.map { it.second }
            val factorySide = group.filter { !it.first }.map { it.second }
            val localLines = apply(origin, from, to, ours)
            val factoryLines = apply(origin, from, to, factorySide)
            when {
                factorySide.isEmpty() || localLines == factoryLines -> parts.addAll(localLines)
                ours.isEmpty() -> parts.addAll(factoryLines)
                else -> parts.add(Conflict(
                    origin.subList(from, to).joinToString("\n"),
                    localLines.joinToString("\n"),
                    factoryLines.joinToString("\n"),
                ))
            }
            cursor = to
            index = end
        }
        for (line in origin.subList(cursor, origin.size)) parts.add(line)
        return Result(parts)
    }

    /**
     * Two changes clash when their base lines overlap, when one inserts inside the other's stretch,
     * or when both start at one place. Changes that only meet at an edge are kept side by side.
     */
    private fun overlaps(from: Int, to: Int, next: Change): Boolean =
        if (from == to || next.from == next.to) next.from == from || (next.from in (from + 1) until to)
        else next.from < to

    /** The base lines from [from] until [to] with one side's [changes] made to them. */
    private fun apply(origin: List<String>, from: Int, to: Int, changes: List<Change>): List<String> {
        val out = ArrayList<String>()
        var cursor = from
        for (change in changes) {
            out.addAll(origin.subList(cursor, change.from))
            out.addAll(change.lines)
            cursor = change.to
        }
        out.addAll(origin.subList(cursor, to))
        return out
    }

    /** What turned [old] into [now], as base ranges and their new lines. */
    private fun changes(old: List<String>, now: List<String>): List<Change> {
        var head = 0
        while (head < old.size && head < now.size && old[head] == now[head]) head++
        var tail = 0
        while (tail < old.size - head && tail < now.size - head && old[old.size - 1 - tail] == now[now.size - 1 - tail]) tail++
        val a = old.subList(head, old.size - tail)
        val b = now.subList(head, now.size - tail)
        if (a.isEmpty() && b.isEmpty()) return emptyList()
        if (a.isEmpty() || b.isEmpty() || a.size.toLong() * b.size > MAX_CELLS) {
            return listOf(Change(head, head + a.size, b.toList()))
        }
        val common = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
            }
        }
        val out = ArrayList<Change>()
        var i = 0
        var j = 0
        var start = -1
        var added = ArrayList<String>()
        fun close() {
            if (start >= 0) out.add(Change(head + start, head + i, added))
            start = -1
            added = ArrayList()
        }
        while (i < a.size || j < b.size) {
            when {
                i < a.size && j < b.size && a[i] == b[j] -> { close(); i++; j++ }
                i < a.size && (j == b.size || common[i + 1][j] >= common[i][j + 1]) -> { if (start < 0) start = i; i++ }
                else -> { if (start < 0) start = i; added.add(b[j]); j++ }
            }
        }
        close()
        return out
    }
}
