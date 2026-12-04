// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.core.data.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.simpleapb.api.infrastructure.Serializer
import org.simpleapb.api.model.BookSummary
import org.simpleapb.api.model.Progress
import org.simpleapb.api.model.ProgressConflict
import org.simpleapb.api.model.ProgressUpdate
import org.simpleapb.api.model.SyncDelta
import org.simpleapb.api.model.Tombstone
import org.simpleapb.core.data.account.Account
import org.simpleapb.core.data.account.AccountStore
import org.simpleapb.core.data.db.ConflictRow
import org.simpleapb.core.data.db.OutboxRow
import org.simpleapb.core.data.db.PlaceRow
import org.simpleapb.core.data.db.SyncStateRow
import org.simpleapb.core.data.download.Downloads
import org.simpleapb.core.data.net.Api
import org.simpleapb.core.data.net.ApiFactory
import org.simpleapb.core.data.net.AppScope
import org.simpleapb.core.data.net.millis
import retrofit2.Response

/**
 * The sync engine (brief §6.8, §7.5): sends the outbox in order, then pulls
 * everything that changed since the stored cursor into the mirror. It runs
 * from WorkManager (on reconnect and every 15 minutes) and right away when
 * the app opens or a live hint arrives.
 */
@Singleton
class SyncEngine
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val accounts: AccountStore,
    private val apis: ApiFactory,
    private val local: LocalLibrary,
    private val downloads: Downloads,
    @AppScope private val scope: CoroutineScope
) {
    private val lock = Mutex()
    private val dao get() = local.dao

    private val _changes = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** An account's data changed (account id): open screens reload. */
    val changes: SharedFlow<String> = _changes

    private val _conflicts = MutableSharedFlow<ConflictRow>(extraBufferCapacity = 8)

    /** A queued position write met a far-away position from another device. */
    val conflicts: SharedFlow<ConflictRow> = _conflicts

    private val _newBooks = MutableSharedFlow<Pair<String, List<BookSummary>>>(extraBufferCapacity = 8)

    /**
     * Books that appeared in an account's library since the last sync (not
     * on a first or full snapshot): the push fallback tells about them.
     */
    val newBooks: SharedFlow<Pair<String, List<BookSummary>>> = _newBooks

    @Volatile private var lastOwnWrite = 0L

    init {
        // A server answering again (or offline mode turned off) sends what waited at once (ADR-0059).
        apis.reach?.let { reach ->
            scope.launch {
                reach.back.collect { id -> accounts.current().accounts.firstOrNull { it.id == id }?.let(::syncSoon) }
            }
        }
    }

    /** This device just wrote something: the server's hint about it is an echo. */
    fun wrote() {
        lastOwnWrite = System.currentTimeMillis()
    }

    fun isEcho(now: Long = System.currentTimeMillis()) = now - lastOwnWrite < ECHO_MS

    /** Sync every signed-in account; false when some server was out of reach. */
    suspend fun syncAll(): Boolean {
        // Offline mode: nothing to retry now; turning it off syncs.
        if (apis.reach?.manual?.value == true) return true
        var ok = true
        for (a in accounts.current().accounts) ok = sync(a) && ok
        return ok
    }

    /** Sends the outbox, then pulls changes. False when the server was out of reach. */
    suspend fun sync(account: Account): Boolean = lock.withLock {
        val api = apis.forAccount(account)
        try {
            flush(account, api) && pull(account, api)
        } catch (_: IOException) {
            false
        }
    }

    /** Runs a sync now, in the app's process (app opened, live hint). */
    fun syncSoon(account: Account) {
        scope.launch { if (!sync(account)) requestSync() }
    }

    private suspend fun flush(account: Account, api: Api): Boolean {
        requeueOwnPlaces(account)
        for (row in dao.outbox(account.id)) {
            when (send(account, api, row)) {
                Sent.DONE -> dao.deleteOutbox(row.seq)
                Sent.RETRY -> {
                    // A server error: try again later. A place is never given up on
                    // (ADR-0056); other writes are, so they can't block the queue forever.
                    if (row.kind != LocalLibrary.KIND_PROGRESS && row.attempts + 1 >= MAX_ATTEMPTS) {
                        dao.deleteOutbox(row.seq)
                    } else {
                        dao.bumpOutbox(row.seq)
                    }
                    return false
                }
            }
        }
        return true
    }

    /**
     * Every place this device has that the server doesn't goes out, even if
     * its outbox entry was lost (ADR-0059): the device's record is the truth,
     * the outbox only carries it.
     */
    private suspend fun requeueOwnPlaces(account: Account) {
        val queued = dao.pendingProgressKeys(account.id).toSet()
        for (p in local.unsentOwnPlaces(account.id)) {
            if ("progress:${p.bookId}" in queued) continue
            if (runCatching { UUID.fromString(p.bookId) }.isFailure) continue
            local.queueProgress(account.id, p.bookId, resend(account, p))
        }
    }

    private suspend fun resend(account: Account, p: PlaceRow) = ProgressUpdate(
        positionMs = p.positionMs,
        deviceId = UUID.fromString(accounts.deviceId()),
        clientTs = p.clientTs,
        speed = p.speed,
        finished = p.finishedAt != null,
        lastSyncedAt = local.syncedAt(account.id, p.bookId)
    )

    /**
     * The server says it has an older place than one it already took from
     * this device: it lost it (restored from a backup, say). Send it again.
     */
    private suspend fun healLostPlaces(account: Account, incoming: List<Progress>) {
        for (s in incoming) {
            val own = local.place(s.bookId.toString())?.takeIf { it.accountId == account.id && it.sentAtMs != null } ?: continue
            // Saved in the last minute: the player's next report is on its way anyway.
            if (System.currentTimeMillis() - own.writtenAtMs < HEAL_SETTLE_MS) continue
            if (millis(own.clientTs) <= millis(s.clientTs) + HEAL_SLACK_MS) continue
            if (kotlin.math.abs(own.positionMs - s.positionMs) < HEAL_MIN_MS && (own.finishedAt != null) == (s.finishedAt != null)) continue
            local.placeUnsent(own.bookId)
        }
    }

    /** After a full snapshot: a place the server has no record of at all, for a book still in the library, goes again. */
    private suspend fun healMissingPlaces(account: Account) {
        val known = dao.allProgress(account.id).map { it.bookId }.toSet()
        for (own in local.ownPlaces(account.id)) {
            if (own.sentAtMs == null || own.bookId in known) continue
            // A book only opened, never listened to, isn't a place to restore.
            if (own.positionMs <= 0 && own.finishedAt == null) continue
            if (dao.book(account.id, own.bookId) == null) continue
            local.placeUnsent(own.bookId)
        }
    }

    private enum class Sent { DONE, RETRY }

    private fun <T> outcome(res: Response<T>): Sent = when {
        res.isSuccessful -> Sent.DONE
        res.code() >= 500 || res.code() == 429 -> Sent.RETRY
        else -> Sent.DONE // refused for good (gone, forbidden…): drop it
    }

    private suspend fun send(account: Account, api: Api, row: OutboxRow): Sent {
        wrote()
        return when (row.kind) {
            LocalLibrary.KIND_PROGRESS -> {
                val q = local.decodeProgress(row.payload) ?: return Sent.DONE
                val id = runCatching { UUID.fromString(q.bookId) }.getOrNull() ?: return Sent.DONE
                // The last sync time is the one stored now: other devices' writes since then are what conflict.
                val res = api.progress.putProgress(id, q.update)
                if (res.code() == 409) {
                    val raw = runCatching { res.errorBody()?.string() }.getOrNull().orEmpty()
                    val c = runCatching { Serializer.kotlinxSerializationJson.decodeFromString(ProgressConflict.serializer(), raw) }.getOrNull()
                    if (c != null) {
                        val row2 = ConflictRow(account.id, q.bookId, c.conflictId, c.server.positionMs, c.server.deviceName)
                        dao.upsertConflict(row2)
                        _conflicts.tryEmit(row2)
                    }
                    // The server has seen it (and keeps it among Earlier places); the prompt decides.
                    local.placeSent(q.bookId, q.update.clientTs)
                    return Sent.DONE
                }
                // Signed out on the server for now (a token refresh follows): keep the place.
                val sent = if (res.code() == 401) Sent.RETRY else outcome(res)
                if (sent == Sent.DONE) local.placeSent(q.bookId, q.update.clientTs)
                res.body()?.let { local.saveProgress(account.id, listOf(it.progress), sending = row.seq) }
                if (res.isSuccessful) local.markSynced(account.id, q.bookId)
                sent
            }
            LocalLibrary.KIND_BOOKMARK_CREATE -> {
                val b = local.decodeBookmark(row.payload) ?: return Sent.DONE
                outcome(api.progress.createBookmark(b))
            }
            LocalLibrary.KIND_BOOKMARK_DELETE -> {
                val id = runCatching { UUID.fromString(row.payload) }.getOrNull() ?: return Sent.DONE
                outcome(api.progress.deleteBookmark(id))
            }
            else -> Sent.DONE
        }
    }

    private suspend fun pull(account: Account, api: Api): Boolean {
        var cursor = dao.syncState(account.id)?.cursor
        var changed = false
        var pages = 0
        var snapshot = cursor == null
        while (pages++ < MAX_PAGES) {
            val res = api.progress.getSyncDelta(since = cursor, limit = PAGE)
            if (res.code() == 410) {
                // The change log was pruned past our cursor: start over with a snapshot.
                cursor = null
                snapshot = true
                continue
            }
            val d = res.body() ?: return res.code() < 500
            if (d.full == true && pages == 1) {
                dao.clearForSnapshot(account.id)
                snapshot = true
            }
            if (!snapshot) {
                val fresh = d.library.filter { dao.book(account.id, it.id.toString()) == null }
                if (fresh.isNotEmpty()) _newBooks.tryEmit(account.id to fresh)
            }
            if (apply(account, d)) changed = true
            cursor = d.cursor
            dao.upsertSyncState(SyncStateRow(account.id, cursor, System.currentTimeMillis()))
            if (!d.hasMore) break
        }
        if (snapshot) healMissingPlaces(account)
        if (changed) _changes.tryEmit(account.id)
        // A lost place found on the way goes out now, not at the next sync.
        if (local.unsentOwnPlaces(account.id).isNotEmpty()) {
            requeueOwnPlaces(account)
            return flushOnly(account, api)
        }
        return true
    }

    private suspend fun flushOnly(account: Account, api: Api): Boolean {
        for (row in dao.outbox(account.id)) {
            if (row.kind != LocalLibrary.KIND_PROGRESS) continue
            if (send(account, api, row) == Sent.DONE) dao.deleteOutbox(row.seq) else return false
        }
        return true
    }

    private suspend fun apply(account: Account, d: SyncDelta): Boolean {
        val a = account.id
        local.saveBooks(a, d.library)
        healLostPlaces(account, d.progress)
        local.saveProgress(a, d.progress)
        local.saveBookmarks(a, d.bookmarks)
        local.saveCollections(a, d.collections)
        for (t in d.tombstones) {
            when (t.entity) {
                Tombstone.Entity.LIBRARY_ENTRY -> {
                    // No longer visible (removed, taken down…): its download goes too.
                    dao.deleteBook(a, t.id)
                    dao.deleteDetail(a, t.id)
                    downloads.remove(a, t.id)
                }
                Tombstone.Entity.PROGRESS -> {
                    dao.deleteProgress(a, t.id)
                    dao.deleteSentPlace(t.id)
                }
                Tombstone.Entity.BOOKMARK -> dao.deleteBookmark(a, t.id)
                Tombstone.Entity.COLLECTION -> dao.deleteCollection(a, t.id)
            }
        }
        return d.library.isNotEmpty() ||
            d.progress.isNotEmpty() ||
            d.bookmarks.isNotEmpty() ||
            d.collections.isNotEmpty() ||
            d.tombstones.isNotEmpty()
    }

    // ── scheduling ──

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Every 15 minutes while connected, and once now (brief §7.5). */
    fun schedule() {
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniquePeriodicWork(
            PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
        )
        requestSync()
    }

    /** A sync as soon as a network is available (after an offline write, or a failed attempt). */
    fun requestSync() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONCE,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(online)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
        )
    }

    /** Signed out: forget the account's mirror, outbox and downloads. */
    suspend fun forget(accountId: String) {
        downloads.removeAll(accountId)
        dao.forgetAccount(accountId)
    }

    /** Places saved on this device that the server hasn't got yet. */
    suspend fun hasUnsentPlaces(accountId: String): Boolean =
        dao.pendingProgressKeys(accountId).isNotEmpty() || local.unsentOwnPlaces(accountId).isNotEmpty()

    /** Forgets the account here but keeps its unsent places for the next sign-in (ADR-0057). */
    suspend fun forgetAllButPlaces(accountId: String) {
        downloads.removeAll(accountId)
        dao.forgetAllButPlaces(accountId)
    }

    fun now(): String = Instant.now().toString()

    private companion object {
        const val PAGE = 200
        const val MAX_PAGES = 1_000
        const val MAX_ATTEMPTS = 8
        const val ECHO_MS = 1_500L
        const val HEAL_SLACK_MS = 1_000L
        const val HEAL_MIN_MS = 2_000L
        const val HEAL_SETTLE_MS = 60_000L
        const val PERIODIC = "sync-periodic"
        const val ONCE = "sync-now"
    }
}

@HiltWorker
class SyncWorker
@AssistedInject
constructor(@Assisted context: Context, @Assisted params: WorkerParameters, private val engine: SyncEngine) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (engine.syncAll()) Result.success() else Result.retry()
}
