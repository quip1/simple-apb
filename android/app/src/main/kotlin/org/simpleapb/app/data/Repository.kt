// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import okhttp3.Request
import org.simpleapb.app.sync.DownloadWorker
import org.simpleapb.app.sync.SyncWorker

/** Whether the server answered the last time we asked. */
enum class Connection { UNKNOWN, ONLINE, OFFLINE, SIGNED_OUT }

/**
 * Everything the app knows and does with its data. Writes always go to the
 * phone's database first; the server hears about them on the next sync.
 */
class Repository(
    private val context: Context,
    val prefs: Prefs,
    val api: ApiClient,
    db: AppDb,
) {
    val dao = db.dao()
    private val syncLock = Mutex()

    private val _connection = MutableStateFlow(if (prefs.token == null) Connection.SIGNED_OUT else Connection.UNKNOWN)
    val connection: StateFlow<Connection> = _connection.asStateFlow()

    private val _signedIn = MutableStateFlow(prefs.token != null)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    val library: Flow<List<LibraryItem>> =
        combine(dao.books(), dao.places(), dao.downloads()) { books, places, downloads ->
            val p = places.associateBy { it.bookId }
            val d = downloads.associateBy { it.bookId }
            books.filter { it.present || d[it.id]?.state == "done" }
                .map { LibraryItem(it, p[it.id], d[it.id]) }
        }

    val unsentPlaces: Flow<Int> = dao.dirtyPlaceCount()

    /**
     * The time now on the server's clock (as best we know it), used for
     * every place and bookmark so a phone whose clock is off doesn't lose
     * arguments it should win, or win ones it should lose.
     */
    fun now(): Long = System.currentTimeMillis() + prefs.clockOffset

    /** Records the outcome of a server call. */
    private fun <T> track(result: Result<T>): Result<T> {
        val e = result.exceptionOrNull()
        _connection.value =
            when {
                e == null -> Connection.ONLINE
                e is ApiException && e.status == 401 -> {
                    // The server ended this device's session (password changed,
                    // account removed). Keep every place: they wait for the next sign-in.
                    prefs.token = null
                    _signedIn.value = false
                    Connection.SIGNED_OUT
                }
                e is IOException -> Connection.OFFLINE
                else -> _connection.value
            }
        return result
    }

    private suspend fun <T> remote(block: suspend () -> T): Result<T> =
        track(
            try {
                Result.success(block())
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: kotlinx.serialization.SerializationException) {
                Result.failure(IOException("unexpected answer from the server", e))
            },
        )

    /**
     * Signs in. If the phone holds another account's data, that is cleared
     * first, unless it has places not yet sent: then [SignInResult.OtherAccountUnsent]
     * is returned and nothing changes until the caller passes discardOther.
     */
    suspend fun signIn(serverInput: String, username: String, password: String, discardOther: Boolean = false): SignInResult {
        val server = ApiClient.normalizeServer(serverInput) ?: return SignInResult.BadAddress
        try {
            api.health(server)
        } catch (e: IOException) {
            return SignInResult.Unreachable(e.message ?: "")
        } catch (e: kotlinx.serialization.SerializationException) {
            return SignInResult.NotAServer
        }
        val owner = "$server|${username.trim().lowercase()}"
        if (prefs.dataOwner != null && prefs.dataOwner != owner) {
            val unsent = dao.dirtyPlaces().size + dao.dirtyBookmarks().size
            if (unsent > 0 && !discardOther) return SignInResult.OtherAccountUnsent(unsent)
        }
        val login =
            try {
                api.login(server, username.trim(), password, prefs.deviceName)
            } catch (e: ApiException) {
                return when (e.code) {
                    "invalid_credentials" -> SignInResult.WrongPassword
                    "rate_limited" -> SignInResult.RateLimited
                    else -> SignInResult.Failed(e.message ?: e.code)
                }
            } catch (e: IOException) {
                return SignInResult.Unreachable(e.message ?: "")
            }
        if (prefs.dataOwner != null && prefs.dataOwner != owner) clearLocal()
        prefs.server = server
        prefs.username = login.user.username
        prefs.token = login.token
        prefs.dataOwner = owner
        _signedIn.value = true
        _connection.value = Connection.ONLINE
        refreshLibrary()
        SyncWorker.runNow(context)
        return SignInResult.Ok
    }

    private suspend fun clearLocal() {
        dao.clearPlaces()
        dao.clearBookmarks()
        dao.clearBooks()
        withContext(Dispatchers.IO) { downloadsDir().deleteRecursively() }
        dao.clearDownloads()
        prefs.lastSync = 0
    }

    /** Signs this device out. Places and downloads stay for the next sign-in. */
    suspend fun signOut() {
        sync() // one last try to send what's waiting
        runCatching { api.logout() }
        prefs.token = null
        _signedIn.value = false
        _connection.value = Connection.SIGNED_OUT
    }

    /** Fetches the library list (with this account's places) from the server. */
    suspend fun refreshLibrary(): Result<Unit> =
        remote {
            val books = api.books()
            val old = books.associate { it.id to dao.book(it.id) }
            dao.upsert(books.map { it.toEntity(old[it.id]) })
            dao.markAbsentExcept(books.map { it.id })
            dao.applyServer(books.mapNotNull { it.progress }, emptyList())
        }

    /** Fetches one book's details (files, chapters, description) and keeps them. */
    suspend fun loadBook(id: String): Result<BookEntity> =
        remote {
            val r = api.book(id)
            val e = r.book.toEntity(dao.book(id)).copy(present = !r.missing)
            dao.upsert(listOf(e))
            e
        }

    /** Sends places and bookmarks changed here, then takes the server's newer ones. */
    suspend fun sync(): Result<Unit> =
        syncLock.withLock {
            if (prefs.token == null) return Result.failure(IOException("signed out"))
            remote {
                val places = dao.dirtyPlaces()
                val marks = dao.dirtyBookmarks()
                val sentAt = System.currentTimeMillis()
                val resp =
                    api.sync(
                        SyncRequest(
                            device = prefs.deviceName,
                            progress = places.map { ApiProgress(it.bookId, it.positionMs, it.finished, it.updatedAt, it.device) },
                            bookmarks = marks.map { ApiBookmark(it.id, it.bookId, it.positionMs, it.note, it.deleted, it.updatedAt) },
                        ),
                    )
                Resume.clockOffset(resp.serverTime, sentAt, System.currentTimeMillis())?.let { prefs.clockOffset = it }
                dao.applyServer(resp.progress, resp.bookmarks)
                prefs.lastSync = System.currentTimeMillis()
            }
        }

    /**
     * Records a place. Called by the player whenever the position has really
     * moved; the time is when the listener was there, not when it's sent.
     */
    // One place save at a time, so two saves close together (a pause right
    // after a seek) can't land in the wrong order and leave the older position.
    private val placeLock = Mutex()

    suspend fun savePlace(bookId: String, positionMs: Long, finished: Boolean): Unit =
        placeLock.withLock {
            val old = dao.place(bookId)
            if (old != null && old.positionMs == positionMs && old.finished == finished) return@withLock
            // Never write a time older than the stored one (a clock that jumped back).
            val now = maxOf(now(), (old?.updatedAt ?: 0) + 1)
            dao.upsertPlace(PlaceEntity(bookId, positionMs, finished, now, prefs.deviceName, dirty = true))
            SyncWorker.runSoon(context)
        }

    /**
     * Called as playback starts: syncs (for at most 3 seconds, so offline
     * play starts at once) and returns where to jump if you've listened
     * further on another device since.
     */
    suspend fun reconcileOnPlay(bookId: String, playerPosMs: Long): Long? {
        if (signedIn.value) withTimeoutOrNull(3_000) { sync() }
        return Resume.jumpTo(dao.place(bookId), playerPosMs, prefs.deviceName)
    }

    suspend fun setFinished(book: BookEntity, finished: Boolean) {
        val pos = if (finished) book.durationMs else (dao.place(book.id)?.positionMs ?: 0).let { if (it >= book.durationMs) 0 else it }
        savePlace(book.id, pos, finished)
    }

    suspend fun addBookmark(bookId: String, positionMs: Long, note: String) {
        dao.upsertBookmark(BookmarkEntity(UUID.randomUUID().toString(), bookId, positionMs, note, false, now(), true))
        SyncWorker.runSoon(context)
    }

    suspend fun deleteBookmark(b: BookmarkEntity) {
        dao.upsertBookmark(b.copy(deleted = true, updatedAt = maxOf(now(), b.updatedAt + 1), dirty = true))
        SyncWorker.runSoon(context)
    }

    // Downloads.

    fun downloadsDir() = File(context.filesDir, "books")

    fun bookDir(id: String) = File(downloadsDir(), id)

    fun localFile(id: String, index: Int) = File(bookDir(id), "$index.audio")

    fun localCover(id: String) = File(bookDir(id), "cover.img")

    /** A downloaded file, if it's complete and the size the server expects. */
    fun playableLocalFile(book: BookEntity, index: Int): File? {
        val f = localFile(book.id, index)
        val want = book.files.getOrNull(index)?.sizeBytes ?: return null
        return f.takeIf { it.isFile && (want == 0L || it.length() == want) }
    }

    suspend fun download(id: String) {
        dao.putDownload(DownloadEntity(id, "queued", 0, 0))
        DownloadWorker.enqueue(context, id, prefs.wifiOnlyDownloads)
    }

    suspend fun removeDownload(id: String) {
        DownloadWorker.cancel(context, id)
        dao.deleteDownload(id)
        withContext(Dispatchers.IO) { bookDir(id).deleteRecursively() }
    }

    /**
     * Keeps a copy of the cover on the phone for the lock screen and offline
     * use. Returns the file, or null if there's none.
     */
    suspend fun ensureCover(book: BookEntity): File? =
        withContext(Dispatchers.IO) {
            val f = localCover(book.id)
            if (f.isFile && f.length() > 0) return@withContext f
            if (!book.hasCover) return@withContext null
            runCatching {
                val app = context.applicationContext as org.simpleapb.app.App
                app.http.newCall(Request.Builder().url(api.coverUrl(book.id)).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    f.parentFile?.mkdirs()
                    val tmp = File(f.parentFile, "cover.tmp")
                    tmp.outputStream().use { out -> resp.body.byteStream().copyTo(out) }
                    tmp.renameTo(f)
                    f
                }
            }.getOrNull()
        }
}

sealed interface SignInResult {
    data object Ok : SignInResult

    data object BadAddress : SignInResult

    data object NotAServer : SignInResult

    data class Unreachable(val detail: String) : SignInResult

    data object WrongPassword : SignInResult

    data object RateLimited : SignInResult

    data class OtherAccountUnsent(val count: Int) : SignInResult

    data class Failed(val detail: String) : SignInResult
}

fun ApiBook.toEntity(old: BookEntity?): BookEntity =
    BookEntity(
        id = id,
        title = title,
        author = author,
        narrator = narrator,
        series = series,
        seriesIndex = seriesIndex,
        year = year,
        // The list leaves out descriptions, files and chapters: keep what we had.
        description = description.ifEmpty { old?.description ?: "" },
        durationMs = durationMs,
        hasCover = hasCover,
        addedAt = addedAt,
        authorSort = authorSort,
        titleSort = titleSort,
        filesJson = if (files.isNotEmpty()) json.encodeToString(files) else old?.filesJson ?: "",
        chaptersJson = if (chapters.isNotEmpty()) json.encodeToString(chapters) else old?.chaptersJson ?: "",
        present = true,
    )
