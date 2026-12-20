// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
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

/** What a server call fails with in offline mode: nothing is sent until the user resyncs. */
class OfflineModeException : IOException("offline mode")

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
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The audiobook folder on this phone. */
    val local = LocalLibrary(context, dao, prefs) { localCover(it) }

    private val _offline = MutableStateFlow(prefs.offline)

    /** Offline mode (ADR-0071): no server contact; places wait on the phone for a resync. */
    val offline: StateFlow<Boolean> = _offline.asStateFlow()

    /** In automatic offline mode: whether the server answers again (it's then up to the user to resync). */
    private val _serverBack = MutableStateFlow(false)
    val serverBack: StateFlow<Boolean> = _serverBack.asStateFlow()

    private val _connection =
        MutableStateFlow(
            when {
                prefs.token == null -> Connection.SIGNED_OUT
                prefs.offline -> Connection.OFFLINE
                else -> Connection.UNKNOWN
            },
        )
    val connection: StateFlow<Connection> = _connection.asStateFlow()

    private val _signedIn = MutableStateFlow(prefs.token != null)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    private val serverSide: Flow<Triple<List<BookEntity>, List<PlaceEntity>, List<DownloadEntity>>> =
        combine(dao.books(), dao.places(), dao.downloads()) { b, p, d -> Triple(b, p, d) }

    /**
     * Every book: the server's (present, or downloaded), and the phone
     * folder's. In offline mode only books that can play without the server.
     * Hidden books are marked; the screens leave them out unless asked.
     */
    val library: Flow<List<LibraryItem>> =
        combine(serverSide, dao.localBooks(), dao.hidden(), _offline) { (books, places, downloads), locals, hidden, offline ->
            val p = places.associateBy { it.bookId }
            val d = downloads.associateBy { it.bookId }
            val onPhone = locals.map { it.bookId }.toSet()
            val h = hidden.map { it.bookId }.toSet()
            books.filter { it.present || d[it.id]?.state == "done" || it.id in onPhone }
                .map { LibraryItem(it, p[it.id], d[it.id], onPhone = it.id in onPhone, hidden = it.id in h) }
                .filter { !offline || it.playsOffline }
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

    private suspend fun <T> remote(block: suspend () -> T): Result<T> {
        if (_offline.value) return Result.failure(OfflineModeException())
        val r =
            track(
                try {
                    Result.success(block())
                } catch (e: IOException) {
                    Result.failure(e)
                } catch (e: kotlinx.serialization.SerializationException) {
                    Result.failure(IOException("unexpected answer from the server", e))
                },
            )
        // A call that couldn't get through: if the server doesn't answer
        // within 5 seconds either, the app goes into offline mode by itself.
        val e = r.exceptionOrNull()
        if (e is IOException && e !is ApiException && signedIn.value && !reachable()) goOffline(auto = true)
        return r
    }

    /** Whether the server answers its health check within 5 seconds. */
    suspend fun reachable(): Boolean {
        val server = prefs.server ?: return false
        return withTimeoutOrNull(5_000) { runCatching { api.health(server) }.isSuccess } ?: false
    }

    /**
     * Enters offline mode: from now on nothing goes to the server, places
     * are saved on the phone with the time you were there, and the library
     * shows what can play here. It lasts until [resync].
     */
    fun goOffline(auto: Boolean) {
        if (_offline.value) return
        prefs.offline = true
        prefs.offlineAuto = auto
        _offline.value = true
        _serverBack.value = false
        if (_connection.value != Connection.SIGNED_OUT) _connection.value = Connection.OFFLINE
        background.launch { local.scan() }
    }

    /** In automatic offline mode, checks whether the server is back (only looks; sends nothing). */
    suspend fun checkServerBack() {
        if (_offline.value && prefs.offlineAuto && signedIn.value) _serverBack.value = reachable()
    }

    /**
     * Leaves offline mode: fetches the library, matches the phone folder's
     * books to it, then sends every place and bookmark made offline. The
     * server keeps the newest of each, so a place you made later on another
     * device still wins. If the server can't be reached, it stays offline.
     */
    suspend fun resync(): Result<Unit> {
        if (!signedIn.value) {
            leaveOffline()
            return Result.success(Unit)
        }
        if (!reachable()) return Result.failure(IOException("the server can't be reached"))
        leaveOffline()
        val r = refreshLibrary().onSuccess { local.rematch() }.mapCatching { sync().getOrThrow() }
        if (r.isFailure && !reachable()) goOffline(auto = true)
        return r
    }

    private fun leaveOffline() {
        prefs.offline = false
        prefs.offlineAuto = false
        _offline.value = false
        _serverBack.value = false
    }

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
        leaveOffline() // signing in is going online
        prefs.server = server
        prefs.username = login.user.username
        prefs.token = login.token
        prefs.dataOwner = owner
        _signedIn.value = true
        _connection.value = Connection.ONLINE
        refreshLibrary()
        local.rematch()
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
        sync() // one last try to send what's waiting (not in offline mode)
        if (!_offline.value) runCatching { api.logout() }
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
            val sendable = !LocalBooks.isLocal(bookId)
            dao.upsertPlace(PlaceEntity(bookId, positionMs, finished, now, prefs.deviceName, dirty = sendable))
            if (sendable && !_offline.value) SyncWorker.runSoon(context)
        }

    /**
     * Called as playback starts: syncs (for at most 3 seconds, so offline
     * play starts at once) and returns where to jump if you've listened
     * further on another device since.
     */
    suspend fun reconcileOnPlay(bookId: String, playerPosMs: Long): Long? {
        if (signedIn.value && !_offline.value) withTimeoutOrNull(3_000) { sync() }
        return Resume.jumpTo(dao.place(bookId), playerPosMs, prefs.deviceName)
    }

    /**
     * Marks a book finished (that syncs, like any place) and hides it on
     * this phone: off Home and out of the lists, until unhidden. Runs on its
     * own, so it finishes even if the screen that asked has gone.
     */
    fun finishAndHide(bookId: String, afterStop: Boolean = false) {
        background.launch {
            // The player saves its position as it stops; let that land first,
            // so "finished" is the newest place.
            if (afterStop) kotlinx.coroutines.delay(1_000)
            dao.book(bookId)?.let { setFinished(it, true) }
            dao.hide(HiddenEntity(bookId, now()))
        }
    }

    fun unhide(bookId: String) {
        background.launch { dao.unhide(bookId) }
    }

    suspend fun setFinished(book: BookEntity, finished: Boolean) {
        val pos = if (finished) book.durationMs else (dao.place(book.id)?.positionMs ?: 0).let { if (it >= book.durationMs) 0 else it }
        savePlace(book.id, pos, finished)
    }

    suspend fun addBookmark(bookId: String, positionMs: Long, note: String) {
        dao.upsertBookmark(BookmarkEntity(UUID.randomUUID().toString(), bookId, positionMs, note, false, now(), true))
        if (!_offline.value) SyncWorker.runSoon(context)
    }

    suspend fun deleteBookmark(b: BookmarkEntity) {
        dao.upsertBookmark(b.copy(deleted = true, updatedAt = maxOf(now(), b.updatedAt + 1), dirty = true))
        if (!_offline.value) SyncWorker.runSoon(context)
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

    /**
     * What to play for a book: (address, length) per file, or null if it
     * can't play now. A copy in the phone folder comes first, then
     * downloaded files, then the server (never in offline mode). Positions
     * are book time, so a copy split into other files still lands right.
     */
    suspend fun playback(book: BookEntity): List<Pair<Uri, Long>>? {
        dao.localBook(book.id)?.let { lb -> return lb.files.map { Uri.parse(it.uri) to it.durationMs } }
        if (book.files.isEmpty()) return null
        val local = book.files.indices.map { playableLocalFile(book, it) }
        if (_offline.value && local.any { it == null }) return null
        return book.files.mapIndexed { i, f ->
            (local[i]?.let { Uri.fromFile(it) } ?: Uri.parse(api.fileUrl(book.id, f.index))) to f.durationMs
        }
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
            if (!book.hasCover || _offline.value) return@withContext null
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
