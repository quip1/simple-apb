// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.core.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.simpleapb.core.data.account.Account
import org.simpleapb.core.data.account.AccountStore
import org.simpleapb.core.data.account.SecretBox
import org.simpleapb.core.data.account.Tokens
import org.simpleapb.core.data.db.MirrorDb
import org.simpleapb.core.data.db.PlaceRow
import org.simpleapb.core.data.db.ProgressRow
import org.simpleapb.core.data.download.Downloads
import org.simpleapb.core.data.net.ApiFactory
import org.simpleapb.core.data.net.AppInfo
import org.simpleapb.core.data.sync.LocalLibrary
import org.simpleapb.core.data.sync.SyncEngine

/** The device's own record of places (ADR-0059): written first, sent from, never lost. */
@RunWith(RobolectricTestRunner::class)
class PlacesTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var db: MirrorDb
    private lateinit var local: LocalLibrary
    private lateinit var engine: SyncEngine
    private lateinit var account: Account
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val book = "0190c3b4-0000-7000-8000-0000000000b1"

    private class Plain : SecretBox {
        override fun seal(plain: ByteArray) = plain

        override fun open(sealed: ByteArray) = sealed
    }

    private fun summary() = """{"id":"$book","title":"One","authors":[],"narrators":[],"duration_ms":600000,"cover_url":"/api/v1/books/$book/cover",
        "has_cover":false,"source":"distribution","updated_at":"2026-11-01T10:00:00Z"}"""

    private fun progress(pos: Long, ts: String) =
        """{"book_id":"$book","position_ms":$pos,"device_id":"0190c3b4-0000-7000-8000-0000000000d1","client_ts":"$ts",
        "updated_at":"$ts","speed":1.0}"""

    private fun delta(progress: String = "", full: Boolean = false, library: String = "") =
        """{"cursor":"c1","has_more":false,"full":$full,"library":[$library],"progress":[$progress],"bookmarks":[],"collections":[],"tombstones":[]}"""

    private fun json(body: String, code: Int = 200) = MockResponse
        .Builder()
        .code(code)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    @Before
    fun setUp() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        server = MockWebServer()
        server.start()
        val ds = PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("a.preferences_pb") }
        val store = AccountStore(ds, Plain())
        account = Account("acc1", server.url("/").toString().trimEnd('/'), "S", "u1", "sam", "Sam", "user")
        store.add(account, Tokens("a", Long.MAX_VALUE, "r", Long.MAX_VALUE))
        db = Room.inMemoryDatabaseBuilder(context, MirrorDb::class.java).allowMainThreadQueries().build()
        local = LocalLibrary(db.dao())
        engine =
            SyncEngine(context, store, ApiFactory(OkHttpClient(), store, AppInfo("0.6.5", "Test phone")), local, Downloads(context, db.dao()), scope)
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    @Test
    fun aPlaceWithNoOutboxEntryIsStillSent() = runBlocking {
        // Written here, and the outbox lost its copy (or never had one): the record is what counts.
        local.writePlace(account.id, book, 7_000, 1f, null, "2026-11-02T10:00:00Z")
        assertTrue(db.dao().outbox(account.id).isEmpty())
        server.enqueue(json("""{"applied":true,"progress":${progress(7_000, "2026-11-02T10:00:00Z")}}"""))
        server.enqueue(json(delta()))
        assertTrue(engine.sync(account))
        val put = server.takeRequest()
        assertEquals("/api/v1/me/progress/$book", put.url.encodedPath)
        assertTrue(put.body!!.utf8().contains("\"position_ms\":7000"))
        assertNotNull(local.place(book)?.sentAtMs)
    }

    @Test
    fun aPlaceTheServerLostIsSentAgain() = runBlocking {
        // The server took 9 s from this device a while ago, then came back from a backup with 1 s.
        val longAgo = System.currentTimeMillis() - 3_600_000
        db.dao().upsertPlace(PlaceRow(book, account.id, 9_000, 1f, null, "2026-11-02T10:00:00Z", longAgo, longAgo))
        server.enqueue(json(delta(progress(1_000, "2026-11-01T10:00:00Z"))))
        server.enqueue(json("""{"applied":true,"progress":${progress(9_000, "2026-11-02T10:00:00Z")}}"""))
        assertTrue(engine.sync(account))
        server.takeRequest() // the pull
        val put = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull("the lost place must be sent again", put)
        assertTrue(put!!.body!!.utf8().contains("\"position_ms\":9000"))
        assertEquals(9_000L, local.progress(account.id, book)?.positionMs)
        assertNotNull(local.place(book)?.sentAtMs)
    }

    @Test
    fun aSaveBetweenReportsIsNotResentRightAway() = runBlocking {
        // The player saves every few seconds; the server has the last report from moments ago.
        local.writePlace(account.id, book, 9_000, 1f, null, "2026-11-02T10:00:00Z", sent = true)
        local.writePlace(account.id, book, 14_000, 1f, null, "2026-11-02T10:00:05Z", keepSent = true)
        assertNotNull("a save between reports keeps the last report's state", local.place(book)?.sentAtMs)
        assertTrue(local.unsentPlaces(account.id).isEmpty())
        server.enqueue(json(delta(progress(9_000, "2026-11-02T10:00:00Z"))))
        assertTrue(engine.sync(account))
        server.takeRequest()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aPlaceTheServerNeverGotBackAfterASnapshotIsSentAgain() = runBlocking {
        local.writePlace(account.id, book, 4_000, 1f, null, "2026-11-02T10:00:00Z", sent = true)
        server.enqueue(json(delta(full = true, library = summary())))
        server.enqueue(json("""{"applied":true,"progress":${progress(4_000, "2026-11-02T10:00:00Z")}}"""))
        assertTrue(engine.sync(account))
        server.takeRequest()
        val put = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(put)
        assertTrue(put!!.body!!.utf8().contains("\"position_ms\":4000"))
    }

    @Test
    fun anOlderServerPlaceDoesNotTakeOver() = runBlocking {
        db.dao().upsertProgress(listOf(ProgressRow(account.id, book, 1_000, "2026-11-01T10:00:00Z", 1f, null, "web")))
        local.writePlace(account.id, book, 5_000, 1f, null, "2026-11-02T10:00:00Z")
        assertEquals(5_000L, local.progress(account.id, book)?.positionMs)
        assertEquals(5_000L, local.allProgress(account.id)[book]?.positionMs)
        // A newer one from another device does.
        db.dao().upsertProgress(listOf(ProgressRow(account.id, book, 8_000, "2026-11-03T10:00:00Z", 1f, null, "web")))
        assertEquals(8_000L, local.progress(account.id, book)?.positionMs)
        // While this device's place is unsent, the server's answer doesn't replace the mirror's either.
        local.saveProgress(account.id, listOf(serializer(progress(2_000, "2026-11-01T11:00:00Z"))))
        assertEquals(8_000L, db.dao().progress(account.id, book)?.positionMs)
    }

    @Test
    fun signingOutKeepsTheDevicesPlaces() = runBlocking {
        local.writePlace(account.id, book, 3_000, 1f, true, "2026-11-02T10:00:00Z")
        db.dao().forgetAllButPlaces(account.id)
        db.dao().forgetAccount(account.id)
        db.dao().clearForSnapshot(account.id)
        val p = local.place(book)
        assertEquals(3_000L, p?.positionMs)
        assertEquals("2026-11-02T10:00:00Z", p?.finishedAt)
        assertTrue(engine.hasUnsentPlaces(account.id))
    }

    @Test
    fun aConflictIsAskedAboutOnceNotSentForever() = runBlocking {
        local.writePlace(account.id, book, 600_000, 1f, null, "2026-11-02T10:00:00Z")
        server.enqueue(
            json(
                """{"code":"progress_conflict","conflict_id":"0190c3b4-0000-7000-8000-0000000000c1",
                "server":${progress(60_000, "2026-11-02T09:59:00Z")},"incoming":${progress(600_000, "2026-11-02T10:00:00Z")}}""",
                409
            )
        )
        server.enqueue(json(delta()))
        assertTrue(engine.sync(account))
        assertNotNull(db.dao().conflict(account.id, book))
        assertNotNull(local.place(book)?.sentAtMs)
        // The next sync only pulls.
        server.enqueue(json(delta()))
        assertTrue(engine.sync(account))
        server.takeRequest()
        server.takeRequest()
        assertEquals("/api/v1/me/sync", server.takeRequest().url.encodedPath)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    private fun serializer(raw: String) = org.simpleapb.api.infrastructure.Serializer.kotlinxSerializationJson
        .decodeFromString(org.simpleapb.api.model.Progress.serializer(), raw)
}
