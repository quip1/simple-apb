// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import kotlin.math.abs

/**
 * Books in a folder on the phone, worked out the same way the server does
 * (server/internal/library): each .m4b is a book, a folder of other audio
 * files is one book (files in name order), files at the folder's top are a
 * book each. Names follow "Author/Series/03 - Title" when tags say nothing.
 */
object LocalBooks {
    val audioExts = setOf("mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "flac", "wav", "wma", "mka")
    val imageExts = setOf("jpg", "jpeg", "png", "webp")

    /** A file found in the folder. path is relative to the folder, with "/". */
    data class Entry(val path: String, val size: Long, val modified: Long, val uri: String)

    /** One book's files, in play order. key is its path in the folder. */
    data class Candidate(val key: String, val isFile: Boolean, val files: List<Entry>, val cover: Entry?) {
        /** Changes when any of its files does: no need to read the tags again otherwise. */
        val signature: String get() = files.joinToString("|") { "${it.path}:${it.size}:${it.modified}" }
    }

    fun ext(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    private fun dir(path: String) = if ('/' in path) path.substringBeforeLast('/') else ""

    private fun hidden(path: String) = path.split('/').any { it.startsWith('.') }

    fun group(entries: List<Entry>): List<Candidate> {
        val visible = entries.filterNot { hidden(it.path) }
        val audio = visible.filter { ext(it.path) in audioExts }
        val images = visible.filter { ext(it.path) in imageExts }.groupBy { dir(it.path) }
        fun coverIn(d: String): Entry? {
            val imgs = images[d] ?: return null
            return imgs.firstOrNull { it.path.substringAfterLast('/').substringBeforeLast('.').lowercase() in setOf("cover", "folder") }
                ?: imgs.singleOrNull()
        }
        val out = mutableListOf<Candidate>()
        // .m4b files, and any audio at the top of the folder, are books by themselves.
        val single = audio.filter { ext(it.path) == "m4b" || dir(it.path) == "" }
        for (e in single) out += Candidate(e.path, isFile = true, files = listOf(e), cover = coverIn(dir(e.path)).takeIf { dir(e.path) != "" })
        // Every other folder of audio is one book.
        (audio - single.toSet()).groupBy { dir(it.path) }.forEach { (d, files) ->
            out += Candidate(d, isFile = false, files = files.sortedWith { a, b -> naturalCompare(a.path, b.path) }, cover = coverIn(d))
        }
        return out.sortedWith { a, b -> naturalCompare(a.key, b.key) }
    }

    /** "Part 2" before "Part 10", ignoring case: the order people number files in. */
    fun naturalCompare(x: String, y: String): Int {
        var a = x.lowercase()
        var b = y.lowercase()
        while (a.isNotEmpty() && b.isNotEmpty()) {
            if (a[0].isDigit() && b[0].isDigit()) {
                val na = a.takeWhile { it.isDigit() }
                val nb = b.takeWhile { it.isDigit() }
                val ta = na.trimStart('0')
                val tb = nb.trimStart('0')
                if (ta.length != tb.length) return ta.length - tb.length
                if (ta != tb) return ta.compareTo(tb)
                a = a.drop(na.length)
                b = b.drop(nb.length)
                continue
            }
            if (a[0] != b[0]) return a[0].compareTo(b[0])
            a = a.drop(1)
            b = b.drop(1)
        }
        return a.length - b.length
    }

    // Names, as server/internal/library/names.go reads them.

    private val unabridged = Regex("""(?i)\s*[(\[]\s*(un)?abridged\s*[)\]]\s*""")
    private val leadingIndex = Regex("""^(\d{1,4}(?:\.\d+)?)\s*(?:[-–—._)]\s*|\s+)(.+)$""")
    private val bookIndex = Regex("""(?i)^(?:book|vol(?:ume)?\.?|part|#)\s*(\d{1,4}(?:\.\d+)?)\s*[-–—:._)]?\s*(.*)$""")
    private val trailingIndex = Regex("""(?i)^(.*?)[\s,(\[-]*(?:book|vol(?:ume)?\.?|#)\s*(\d{1,4}(?:\.\d+)?)[)\]]?\s*$""")
    private val spaces = Regex("""\s+""")

    fun cleanTitle(s: String): String = unabridged.replace(s, " ").replace('_', ' ').replace(spaces, " ").trim()

    /** "03 - The Hero of Ages" → (3.0, "The Hero of Ages"). */
    fun splitIndex(raw: String): Pair<Double?, String> {
        val name = cleanTitle(raw)
        for (re in listOf(bookIndex, leadingIndex)) {
            val m = re.find(name) ?: continue
            val f = m.groupValues[1].toDoubleOrNull() ?: continue
            return f to m.groupValues[2].trim().ifEmpty { name }
        }
        trailingIndex.find(name)?.let { m ->
            if (m.groupValues[1].isNotBlank()) m.groupValues[2].toDoubleOrNull()?.let { return it to name }
        }
        return null to name
    }

    data class Guess(val title: String, val author: String = "", val series: String = "", val seriesIndex: Double? = null)

    /** What a book's place in the folder says about it. */
    fun guessFromPath(key: String, isFile: Boolean): Guess {
        var name = key.substringAfterLast('/')
        if (isFile) name = name.substringBeforeLast('.')
        val (idx, title) = splitIndex(name)
        val parents = if ('/' in key) key.substringBeforeLast('/').split('/') else emptyList()
        return when {
            parents.size >= 2 && idx != null -> Guess(title, cleanTitle(parents[parents.size - 2]), cleanTitle(parents.last()), idx)
            parents.isNotEmpty() -> Guess(title, cleanTitle(parents.last()))
            else -> Guess(title)
        }
    }

    /** As server SortTitle: lower case, leading "the", "a", "an" dropped. */
    fun sortTitle(title: String): String {
        val t = title.trim().lowercase()
        for (art in listOf("the ", "a ", "an ")) if (t.startsWith(art) && t.length > art.length) return t.drop(art.length)
        return t
    }

    /** As server SortAuthor: the first author, last name first. */
    fun sortAuthor(author: String): String {
        var a = author.trim()
        for (sep in listOf(";", " & ", " and ", "/")) {
            val i = a.indexOf(sep)
            if (i > 0) a = a.substring(0, i)
        }
        val comma = a.indexOf(',')
        if (comma > 0) {
            val before = a.substring(0, comma).trim()
            if (before.none { it.isWhitespace() }) return (before + " " + a.substring(comma + 1).trim()).lowercase()
            a = a.substring(0, comma)
        }
        val words = a.split(spaces).filter { it.isNotEmpty() }.toMutableList()
        if (words.size < 2) return a.lowercase()
        var last = words.last()
        val l = last.lowercase().removeSuffix(".")
        if (l in setOf("jr", "sr", "ii", "iii") && words.size > 2) {
            last = words[words.size - 2]
            words.removeAt(words.size - 2)
        } else {
            words.removeAt(words.size - 1)
        }
        return (last + " " + words.joinToString(" ")).lowercase()
    }

    // Matching a phone book to the server's copy.

    /** Letters and digits only, lower case, and the leading article dropped: "The Way of Kings!" → "way of kings". */
    fun normalize(s: String): String =
        sortTitle(cleanTitle(s)).filter { it.isLetterOrDigit() || it.isWhitespace() }.replace(spaces, " ").trim()

    private fun sameAuthor(a: String, b: String) = a.isNotBlank() && b.isNotBlank() && normalize(sortAuthor(a)) == normalize(sortAuthor(b))

    /**
     * The server book this phone book is a copy of, or null. The title must
     * be the same; the author too when both are known, and when the phone
     * doesn't know it the title must be unique on the server. The lengths
     * must agree within 3%: an abridged copy or another edition would put
     * every place at the wrong point of the story.
     */
    fun match(title: String, author: String, durationMs: Long, server: List<BookEntity>): String? {
        val t = normalize(title)
        if (t.isEmpty()) return null
        val sameTitle = server.filter { normalize(it.title) == t }
        val candidates =
            if (author.isNotBlank()) {
                sameTitle.filter { sameAuthor(it.author, author) }
            } else {
                sameTitle.takeIf { it.size == 1 } ?: emptyList()
            }
        val fits =
            candidates.filter {
                durationMs <= 0 || it.durationMs <= 0 || abs(it.durationMs - durationMs) <= it.durationMs * 0.03
            }
        return fits.singleOrNull()?.id
    }

    /** The id a phone-only book is known by: stable while it stays at the same path. */
    fun localId(key: String): String =
        LOCAL_PREFIX + java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    const val LOCAL_PREFIX = "local-"

    fun isLocal(bookId: String) = bookId.startsWith(LOCAL_PREFIX)
}
