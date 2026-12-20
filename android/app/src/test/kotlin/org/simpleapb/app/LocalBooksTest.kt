// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.simpleapb.app.data.BookEntity
import org.simpleapb.app.data.DownloadEntity
import org.simpleapb.app.data.LibraryItem
import org.simpleapb.app.data.LocalBooks

class LocalBooksTest {
    private fun e(path: String) = LocalBooks.Entry(path, 100, 1, "content://x/$path")

    private fun server(id: String, title: String, author: String, durationMs: Long = 3_600_000) =
        BookEntity(
            id, title, author, "", "", null, null, "", durationMs, false, 0,
            LocalBooks.sortAuthor(author), LocalBooks.sortTitle(title), "", "", true,
        )

    @Test
    fun groupsLikeTheServer() {
        val books =
            LocalBooks.group(
                listOf(
                    e("Brandon Sanderson/Mistborn/01 - The Final Empire/Part 10.mp3"),
                    e("Brandon Sanderson/Mistborn/01 - The Final Empire/Part 2.mp3"),
                    e("Brandon Sanderson/Mistborn/01 - The Final Empire/cover.jpg"),
                    e("Andy Weir/Project Hail Mary.m4b"),
                    e("Loose.mp3"),
                    e(".trash/Old.mp3"),
                    e("Notes/readme.txt"),
                ),
            )
        assertEquals(listOf("Andy Weir/Project Hail Mary.m4b", "Brandon Sanderson/Mistborn/01 - The Final Empire", "Loose.mp3"), books.map { it.key })
        val folder = books[1]
        assertFalse(folder.isFile)
        // Name order as people number files: Part 2 before Part 10.
        assertEquals(listOf("Part 2.mp3", "Part 10.mp3"), folder.files.map { it.path.substringAfterLast('/') })
        assertEquals("Brandon Sanderson/Mistborn/01 - The Final Empire/cover.jpg", folder.cover?.path)
        assertTrue(books[0].isFile)
    }

    @Test
    fun namesFromPath() {
        val g = LocalBooks.guessFromPath("Brandon Sanderson/Mistborn/02 - The Well of Ascension", isFile = false)
        assertEquals("The Well of Ascension", g.title)
        assertEquals("Brandon Sanderson", g.author)
        assertEquals("Mistborn", g.series)
        assertEquals(2.0, g.seriesIndex!!, 0.0)
        val f = LocalBooks.guessFromPath("Andy Weir/Project Hail Mary (Unabridged).m4b", isFile = true)
        assertEquals("Project Hail Mary", f.title)
        assertEquals("Andy Weir", f.author)
        assertNull(f.seriesIndex)
        assertEquals("sanderson brandon", LocalBooks.sortAuthor("Brandon Sanderson"))
        assertEquals("sanderson brandon", LocalBooks.sortAuthor("Sanderson, Brandon"))
        assertEquals("way of kings", LocalBooks.sortTitle("The Way of Kings"))
    }

    @Test
    fun matchesTheServerCopy() {
        val lib =
            listOf(
                server("s1", "The Way of Kings", "Brandon Sanderson", 45 * 3_600_000L),
                server("s2", "Project Hail Mary", "Andy Weir"),
                server("s3", "Dune", "Frank Herbert"),
                server("s4", "Dune", "Someone Else"),
            )
        // Case, punctuation, a leading article and "Last, First" don't matter.
        assertEquals("s1", LocalBooks.match("Way of Kings!", "Sanderson, Brandon", 45 * 3_600_000L, lib))
        // No author on the phone: only a title that's unique on the server.
        assertEquals("s2", LocalBooks.match("project hail mary", "", 0, lib))
        assertNull(LocalBooks.match("Dune", "", 0, lib))
        assertEquals("s3", LocalBooks.match("Dune", "Frank Herbert", 0, lib))
        // A different author, or a length 10% off (abridged?), is not the same book.
        assertNull(LocalBooks.match("Project Hail Mary", "Someone", 0, lib))
        assertNull(LocalBooks.match("Project Hail Mary", "Andy Weir", 3_240_000, lib))
        // Within 3% is the same recording, read slightly differently.
        assertEquals("s2", LocalBooks.match("Project Hail Mary", "Andy Weir", 3_660_000, lib))
    }

    @Test
    fun localIdsAreStableAndDistinct() {
        val a = LocalBooks.localId("Author/Book")
        assertEquals(a, LocalBooks.localId("Author/Book"))
        assertNotEquals(a, LocalBooks.localId("Author/Book 2"))
        assertTrue(LocalBooks.isLocal(a))
        assertFalse(LocalBooks.isLocal("4f2a9c"))
        assertTrue(a.length <= 64) // the server's id limit, should it ever see one
    }

    @Test
    fun playsOffline() {
        val b = server("s1", "T", "A")
        assertFalse(LibraryItem(b, null, null).playsOffline)
        assertTrue(LibraryItem(b, null, DownloadEntity("s1", "done", 1, 1)).playsOffline)
        assertFalse(LibraryItem(b, null, DownloadEntity("s1", "running", 0, 1)).playsOffline)
        assertTrue(LibraryItem(b, null, null, onPhone = true).playsOffline)
    }
}
