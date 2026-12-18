// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

/** A book's files laid end to end: converts between book time and (file, time in file). */
class Timeline(durations: List<Long>) {
    val offsets: List<Long> = durations.runningFold(0L) { acc, d -> acc + d }.dropLast(1)
    val total: Long = durations.sum()
    private val durations = durations

    /** The file and the time in it for a book position (clamped to the book). */
    fun locate(bookMs: Long): Pair<Int, Long> {
        if (durations.isEmpty()) return 0 to 0L
        val pos = bookMs.coerceIn(0, total)
        for (i in durations.indices.reversed()) {
            if (pos >= offsets[i]) return i to (pos - offsets[i]).coerceAtMost(durations[i])
        }
        return 0 to 0L
    }

    /**
     * The book position for a time in a file. The time is held inside that
     * file's known length: if the real file runs a little longer, the extra
     * seconds count as the file's end rather than as a point in the next file,
     * which would be ahead of where you really are.
     */
    fun bookPosition(index: Int, inFileMs: Long): Long =
        if (index !in offsets.indices) 0 else offsets[index] + inFileMs.coerceIn(0, durations[index])

    /** Where a skip of deltaMs from a book position lands: a file and a time in it. */
    fun skip(fromMs: Long, deltaMs: Long): Pair<Int, Long> = locate((fromMs + deltaMs).coerceIn(0, total))
}

/** The chapter at a book position, or -1. */
fun List<ApiChapter>.indexAt(posMs: Long): Int = indexOfLast { posMs >= it.startMs }.coerceAtLeast(if (isEmpty()) -1 else 0)
