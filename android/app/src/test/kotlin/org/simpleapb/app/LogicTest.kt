// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.simpleapb.app.data.ApiBookmark
import org.simpleapb.app.data.ApiChapter
import org.simpleapb.app.data.ApiClient
import org.simpleapb.app.data.ApiProgress
import org.simpleapb.app.data.BookEntity
import org.simpleapb.app.data.BookmarkEntity
import org.simpleapb.app.data.LibraryItem
import org.simpleapb.app.data.Merge
import org.simpleapb.app.data.PlaceEntity
import org.simpleapb.app.data.Resume
import org.simpleapb.app.data.Sorting
import org.simpleapb.app.data.Timeline
import org.simpleapb.app.data.indexAt

class LogicTest {
    private fun book(id: String, title: String, author: String, authorSort: String, series: String = "", index: Double? = null, added: Long = 0) =
        BookEntity(
            id, title, author, "", series, index, null, "", 1000, false, added, authorSort,
            title.lowercase().removePrefix("the "), "", "", true,
        )

    private fun item(b: BookEntity, place: PlaceEntity? = null) = LibraryItem(b, place, null)

    private val books =
        listOf(
            item(book("1", "The Well of Ascension", "Brandon Sanderson", "sanderson brandon", "Mistborn", 2.0, added = 3)),
            item(book("2", "Elantris", "Brandon Sanderson", "sanderson brandon", added = 2)),
            item(book("3", "The Final Empire", "Brandon Sanderson", "sanderson brandon", "Mistborn", 1.0, added = 1)),
            item(book("4", "The Martian", "Andy Weir", "weir andy", added = 4)),
            item(book("5", "Secret History", "Brandon Sanderson", "sanderson brandon", "Mistborn", 3.5)),
        )

    private fun titles(l: List<LibraryItem>) = l.map { it.book.title }

    @Test fun authorOrderKeepsSeriesInOrder() {
        assertEquals(
            listOf("Elantris", "The Final Empire", "The Well of Ascension", "Secret History", "The Martian"),
            titles(Sorting.sort(books, Sorting.AUTHOR)),
        )
    }

    @Test fun seriesOrderPutsStandAloneBooksLast() {
        assertEquals(
            listOf("The Final Empire", "The Well of Ascension", "Secret History", "Elantris", "The Martian"),
            titles(Sorting.sort(books, Sorting.SERIES)),
        )
        val groups = Sorting.bySeriesGroups(books)
        assertEquals(1, groups.size)
        assertEquals("Mistborn", groups[0].title)
        assertEquals(3, groups[0].items.size)
    }

    @Test fun statusOrder() {
        val withPlaces =
            books.map {
                when (it.book.id) {
                    "4" -> it.copy(place = PlaceEntity("4", 500, false, 10, "", false))
                    "2" -> it.copy(place = PlaceEntity("2", 1000, true, 20, "", false))
                    "1" -> it.copy(place = PlaceEntity("1", 100, false, 30, "", false))
                    else -> it
                }
            }
        assertEquals(
            listOf("The Well of Ascension", "The Martian", "The Final Empire", "Secret History", "Elantris"),
            titles(Sorting.sort(withPlaces, Sorting.STATUS)),
        )
        assertEquals(listOf("The Well of Ascension", "The Martian"), titles(Sorting.listening(withPlaces)))
    }

    @Test fun authorGroups() {
        val g = Sorting.byAuthorGroups(books, "?")
        assertEquals(listOf("Brandon Sanderson", "Andy Weir"), g.map { it.title })
    }

    @Test fun addedOrderNewestFirst() {
        assertEquals("The Martian", titles(Sorting.sort(books, Sorting.ADDED)).first())
    }

    @Test fun mergeNewestWins() {
        val local = PlaceEntity("b", 100, false, 50, "phone", dirty = true)
        // Older server copy: keep ours, still unsent.
        assertNull(Merge.place(local, ApiProgress("b", 10, false, 40)))
        // Server has exactly ours: now it's sent.
        assertFalse(Merge.place(local, ApiProgress("b", 100, false, 50))!!.dirty)
        // Newer server copy wins.
        assertEquals(999, Merge.place(local, ApiProgress("b", 999, false, 60))!!.positionMs)
        // Nothing local: take the server's.
        assertEquals(10, Merge.place(null, ApiProgress("b", 10, false, 1))!!.positionMs)

        val mark = BookmarkEntity("m", "b", 5, "", deleted = true, updatedAt = 20, dirty = true)
        assertNull(Merge.bookmark(mark, ApiBookmark("m", "b", 5, "old", false, 10)))
        assertTrue(Merge.bookmark(mark, ApiBookmark("m", "b", 5, "", true, 20))!!.deleted)
    }

    @Test fun timeline() {
        val t = Timeline(listOf(1000, 2000, 500))
        assertEquals(3500, t.total)
        assertEquals(listOf(0L, 1000L, 3000L), t.offsets)
        assertEquals(0 to 0L, t.locate(0))
        assertEquals(1 to 0L, t.locate(1000))
        assertEquals(1 to 1500L, t.locate(2500))
        assertEquals(2 to 500L, t.locate(99999))
        assertEquals(2600, t.bookPosition(1, 1600))
        assertEquals(0 to 0L, Timeline(emptyList()).locate(10))
        // A file that plays longer than its known length stays in that file.
        assertEquals(1000, t.bookPosition(0, 1500))
        // Skips cross files in book time and stop at the ends.
        assertEquals(1 to 500L, t.skip(900, 600))
        assertEquals(0 to 400L, t.skip(1100, -700))
        assertEquals(2 to 500L, t.skip(3000, 30_000))
        assertEquals(0 to 0L, t.skip(100, -10_000))
    }

    @Test fun chapterIndex() {
        val ch = listOf(ApiChapter("a", 0, 100), ApiChapter("b", 100, 200))
        assertEquals(0, ch.indexAt(0))
        assertEquals(1, ch.indexAt(150))
        assertEquals(-1, emptyList<ApiChapter>().indexAt(5))
    }

    @Test fun serverAddress() {
        assertEquals("http://192.168.1.2:8080", ApiClient.normalizeServer(" 192.168.1.2:8080/ "))
        assertEquals("https://books.example.org", ApiClient.normalizeServer("https://books.example.org"))
        assertNull(ApiClient.normalizeServer(""))
        assertNull(ApiClient.normalizeServer("http://"))
    }

    @Test fun formatIndex() {
        assertEquals("3", Sorting.formatIndex(3.0))
        assertEquals("2.5", Sorting.formatIndex(2.5))
        assertNull(Sorting.formatIndex(null))
    }
}

class ResumeTest {
    private fun place(pos: Long, device: String, finished: Boolean = false) = PlaceEntity("b", pos, finished, 100, device, false)

    @Test fun jumpsToANewerPlaceFromAnotherDevice() {
        assertEquals(600_000L, Resume.jumpTo(place(600_000, "tablet"), 60_000, "phone"))
    }

    @Test fun neverJumpsForItsOwnPlace() {
        // Includes a deliberate rewind made on this phone.
        assertNull(Resume.jumpTo(place(10_000, "phone"), 500_000, "phone"))
    }

    @Test fun ignoresTinyDifferencesAndMissingPlaces() {
        assertNull(Resume.jumpTo(place(61_000, "tablet"), 60_000, "phone"))
        assertNull(Resume.jumpTo(null, 60_000, "phone"))
    }

    @Test fun doesNotJumpToTheEndOfABookFinishedElsewhere() {
        assertNull(Resume.jumpTo(place(999_999, "tablet", finished = true), 60_000, "phone"))
    }

    @Test fun clockOffset() {
        // Server is 5 minutes ahead; 200 ms round trip.
        assertEquals(300_000L, Resume.clockOffset(1_000_300_100, 1_000_000_000, 1_000_000_200))
        assertNull(Resume.clockOffset(1, 0, 10_000)) // too slow to trust
        assertNull(Resume.clockOffset(0, 0, 10))
    }
}
