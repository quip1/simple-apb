// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * The audiobook folder on this phone (chosen in Settings). Reads it through
 * Android's document access, so no storage permission is needed and the
 * files are only ever read. Each book is matched to the server's copy when
 * there is one (LocalBooks.match): its place is then the server book's.
 */
class LocalLibrary(
    private val context: Context,
    private val dao: BookDao,
    private val prefs: Prefs,
    private val coverFile: (String) -> File,
) {
    private val lock = Mutex()

    /** What the last scan found: books, and how many are copies of server books. */
    data class Found(val books: Int, val matched: Int)

    /**
     * Reads the folder again. Books whose files haven't changed keep what
     * was read before; a folder that looks empty (a card not mounted, a
     * revoked permission) changes nothing, like the server's scanner.
     */
    suspend fun scan(): Result<Found> =
        lock.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    val tree = prefs.localFolder?.let(Uri::parse) ?: return@runCatching Found(0, 0)
                    val entries = walk(tree)
                    val candidates = LocalBooks.group(entries)
                    val old = dao.allLocalBooks().associateBy { it.key }
                    if (candidates.isEmpty() && old.isNotEmpty()) throw IOException("the folder looks empty; nothing changed")
                    val read =
                        candidates.mapNotNull { c ->
                            old[c.key]?.takeIf { it.signature == c.signature } ?: read(c)
                        }
                    dao.upsertLocal(read)
                    dao.deleteLocalExcept(read.map { it.key })
                    rematchLocked()
                }
            }
        }

    /** Matches the folder's books against the server books the phone knows (after a refresh, say). */
    suspend fun rematch(): Found = lock.withLock { withContext(Dispatchers.IO) { rematchLocked() } }

    private suspend fun rematchLocked(): Found {
        val server = dao.serverBooks()
        val locals = dao.allLocalBooks()
        val updated =
            locals.map { lb ->
                val localId = LocalBooks.localId(lb.key)
                val match = LocalBooks.match(lb.title, lb.author, lb.durationMs, server)
                val id = match ?: localId
                if (match != null) {
                    // It was phone-only until now: its place and bookmarks go with it.
                    if (lb.bookId != match) dao.moveLocalData(lb.bookId, match)
                    dao.deleteBook(localId)
                    copyCover(localId, match)
                } else {
                    dao.upsert(listOf(entityFor(lb, localId)))
                }
                lb.copy(bookId = id, matched = match != null)
            }
        dao.upsertLocal(updated)
        dao.deleteLocalBooksExcept(updated.filterNot { it.matched }.map { it.bookId })
        return Found(updated.size, updated.count { it.matched })
    }

    /** Forgets the folder: its books leave the library (places stay, should it come back). */
    suspend fun forget() =
        lock.withLock {
            prefs.localFolder?.let { uri ->
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            prefs.localFolder = null
            dao.clearLocalBooks()
            dao.deleteLocalBooksExcept(emptyList())
        }

    // Reading the folder.

    private fun walk(tree: Uri): List<LocalBooks.Entry> {
        val out = mutableListOf<LocalBooks.Entry>()
        val cols =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )

        fun visit(docId: String, prefix: String, depth: Int) {
            if (depth > 8) return
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cursor = context.contentResolver.query(children, cols, null, null, null) ?: throw IOException("can't read the folder")
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith('.')) continue
                    val path = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        visit(id, path, depth + 1)
                    } else {
                        out += LocalBooks.Entry(path, c.getLong(3), c.getLong(4), DocumentsContract.buildDocumentUriUsingTree(tree, id).toString())
                    }
                }
            }
        }
        visit(DocumentsContract.getTreeDocumentId(tree), "", 0)
        return out
    }

    /** Reads a book's tags and lengths. Null if a file can't be played. */
    private fun read(c: LocalBooks.Candidate): LocalBookEntity? {
        val files = mutableListOf<LocalFile>()
        var tags = emptyMap<Int, String>()
        var picture: ByteArray? = null
        for ((i, f) in c.files.withIndex()) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, Uri.parse(f.uri))
                val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return null
                if (ms <= 0) return null
                if (i == 0) {
                    tags =
                        listOf(
                            MediaMetadataRetriever.METADATA_KEY_TITLE,
                            MediaMetadataRetriever.METADATA_KEY_ALBUM,
                            MediaMetadataRetriever.METADATA_KEY_ARTIST,
                            MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
                            MediaMetadataRetriever.METADATA_KEY_AUTHOR,
                            MediaMetadataRetriever.METADATA_KEY_COMPOSER,
                        ).mapNotNull { k -> r.extractMetadata(k)?.trim()?.takeIf { it.isNotEmpty() }?.let { k to it } }.toMap()
                    if (c.cover == null) picture = r.embeddedPicture
                }
                files += LocalFile(f.uri, ms, f.path.substringAfterLast('/'))
            } catch (e: RuntimeException) {
                return null // not audio the phone can read
            } finally {
                r.release()
            }
        }
        val guess = LocalBooks.guessFromPath(c.key, c.isFile)
        // As the server does: tags first, the folder names fill the gaps.
        val tagTitle =
            if (c.files.size == 1) {
                tags[MediaMetadataRetriever.METADATA_KEY_TITLE] ?: tags[MediaMetadataRetriever.METADATA_KEY_ALBUM]
            } else {
                tags[MediaMetadataRetriever.METADATA_KEY_ALBUM]
            }
        val author =
            tags[MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST] ?: tags[MediaMetadataRetriever.METADATA_KEY_ARTIST]
                ?: tags[MediaMetadataRetriever.METADATA_KEY_AUTHOR] ?: guess.author
        val entity =
            LocalBookEntity(
                key = c.key,
                bookId = LocalBooks.localId(c.key),
                matched = false,
                signature = c.signature,
                title = tagTitle?.let(LocalBooks::cleanTitle)?.ifEmpty { null } ?: guess.title,
                author = author,
                narrator = tags[MediaMetadataRetriever.METADATA_KEY_COMPOSER] ?: "",
                series = guess.series,
                seriesIndex = guess.seriesIndex,
                durationMs = files.sumOf { it.durationMs },
                filesJson = json.encodeToString(files),
            )
        saveCover(entity.bookId, c.cover, picture)
        return entity
    }

    private fun saveCover(id: String, image: LocalBooks.Entry?, embedded: ByteArray?) {
        val f = coverFile(id)
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "cover.tmp")
            when {
                image != null -> context.contentResolver.openInputStream(Uri.parse(image.uri))?.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                embedded != null -> tmp.writeBytes(embedded)
                else -> return
            }
            tmp.renameTo(f)
        }
    }

    /** A matched copy shows its folder cover until the server's has been fetched. */
    private fun copyCover(from: String, to: String) {
        val src = coverFile(from)
        val dst = coverFile(to)
        if (src.isFile && !dst.isFile) runCatching { dst.parentFile?.mkdirs(); src.copyTo(dst) }
    }

    /** A phone-only book as the library shows it. */
    private fun entityFor(lb: LocalBookEntity, id: String): BookEntity {
        val files = lb.files
        val offsets = files.runningFold(0L) { acc, f -> acc + f.durationMs }
        val chapters =
            if (files.size > 1) {
                files.mapIndexed { i, f ->
                    ApiChapter(LocalBooks.splitIndex(f.name.substringBeforeLast('.')).second, offsets[i], offsets[i + 1])
                }
            } else {
                emptyList()
            }
        return BookEntity(
            id = id,
            title = lb.title,
            author = lb.author,
            narrator = lb.narrator,
            series = lb.series,
            seriesIndex = lb.seriesIndex,
            year = null,
            description = "",
            durationMs = lb.durationMs,
            hasCover = false,
            addedAt = 0,
            authorSort = LocalBooks.sortAuthor(lb.author),
            titleSort = LocalBooks.sortTitle(lb.title),
            filesJson = json.encodeToString(files.mapIndexed { i, f -> ApiFile(i, f.durationMs) }),
            chaptersJson = json.encodeToString(chapters),
            present = false,
        )
    }
}
