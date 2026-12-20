// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

/** Reading status of a book, from the user's place in it. */
enum class Status { IN_PROGRESS, NOT_STARTED, FINISHED }

/** A book in the library list with the user's place and download state. */
data class LibraryItem(
    val book: BookEntity,
    val place: PlaceEntity?,
    val download: DownloadEntity?,
    /** A copy is in the audiobook folder on this phone. */
    val onPhone: Boolean = false,
    /** Hidden on this phone (finished and put away). */
    val hidden: Boolean = false,
) {
    /** Can play with no server: downloaded, or in the phone folder. */
    val playsOffline: Boolean get() = downloaded || onPhone

    val status: Status
        get() =
            when {
                place == null -> Status.NOT_STARTED
                place.finished -> Status.FINISHED
                place.positionMs > 0 -> Status.IN_PROGRESS
                else -> Status.NOT_STARTED
            }
    val downloaded: Boolean get() = download?.state == "done"
    val fraction: Float
        get() = if (book.durationMs <= 0 || place == null) 0f else (place.positionMs.toFloat() / book.durationMs).coerceIn(0f, 1f)
}

/** A titled section of the library (an author or a series) and its books in order. */
data class Group(val title: String, val items: List<LibraryItem>)

/**
 * The library's orders. They match the server's (server/internal/api/sort.go)
 * and the Windows app's (desktop/src/logic/sorting.ts), so the list looks the
 * same online and offline.
 */
object Sorting {
    const val AUTHOR = "author"
    const val SERIES = "series"
    const val TITLE = "title"
    const val ADDED = "added"
    const val RECENT = "recent"
    const val STATUS = "status"
    val ALL = listOf(AUTHOR, SERIES, TITLE, ADDED, RECENT, STATUS)

    private fun index(i: LibraryItem) = i.book.seriesIndex ?: 1e9

    private fun groupKey(i: LibraryItem) = if (i.book.series.isNotEmpty()) i.book.series.lowercase() else i.book.titleSort

    private fun listened(i: LibraryItem) = i.place?.updatedAt ?: 0L

    /** Author, then each series in order (stand-alone books by title among them), then title. */
    val byAuthor: Comparator<LibraryItem> =
        compareBy<LibraryItem>({ it.book.authorSort }, { groupKey(it) }, { index(it) }, { it.book.titleSort }, { it.book.id })

    private val bySeries: Comparator<LibraryItem> =
        compareBy<LibraryItem>({ it.book.series.isEmpty() }, { it.book.series.lowercase() }, { index(it) })
            .then(byAuthor)

    fun sort(items: List<LibraryItem>, mode: String): List<LibraryItem> =
        when (mode) {
            SERIES -> items.sortedWith(bySeries)
            TITLE -> items.sortedWith(compareBy<LibraryItem> { it.book.titleSort }.then(byAuthor))
            ADDED -> items.sortedWith(compareByDescending<LibraryItem> { it.book.addedAt }.then(byAuthor))
            RECENT -> items.sortedWith(compareByDescending<LibraryItem> { listened(it) }.thenBy { it.book.titleSort }.then(byAuthor))
            STATUS ->
                items.sortedWith(
                    compareBy<LibraryItem> { it.status.ordinal }
                        .thenByDescending { if (it.status == Status.NOT_STARTED) 0L else listened(it) }
                        .then(byAuthor),
                )
            else -> items.sortedWith(byAuthor)
        }

    /** Books in progress, most recently listened first. */
    fun listening(items: List<LibraryItem>): List<LibraryItem> =
        items.filter { it.status == Status.IN_PROGRESS }.sortedByDescending { listened(it) }

    /** One group per author (first-listed name), books in series order. */
    fun byAuthorGroups(items: List<LibraryItem>, unknown: String): List<Group> =
        items.sortedWith(byAuthor)
            .groupBy { it.book.authorSort }
            .map { (_, books) -> Group(books.first().book.author.ifEmpty { unknown }, books) }

    /** One group per series, books in order; books outside a series are left out. */
    fun bySeriesGroups(items: List<LibraryItem>): List<Group> =
        items.filter { it.book.series.isNotEmpty() }
            .sortedWith(bySeries)
            .groupBy { it.book.series.lowercase() }
            .map { (_, books) -> Group(books.first().book.series, books) }

    /** "3", "2.5" — a series position for display. */
    fun formatIndex(i: Double?): String? =
        when {
            i == null -> null
            i == Math.floor(i) -> i.toLong().toString()
            else -> i.toString()
        }
}
