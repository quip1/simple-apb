// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.simpleapb.core.data.net.OfflineModeException
import org.simpleapb.core.data.net.Reach
import org.simpleapb.core.data.net.Reachability

/** Offline mode (ADR-0059): knowing when a server answers, and the "Go offline" switch. */
@RunWith(RobolectricTestRunner::class)
class ReachabilityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var server: MockWebServer
    private val up = AtomicBoolean(true)
    private lateinit var reach: Reachability
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val prefs = context.getSharedPreferences("reach-test", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        reach = Reachability(OkHttpClient(), prefs, scope, probe = { up.get() })
        http = OkHttpClient.Builder().addInterceptor(reach.interceptor("acc1", "http://example.invalid")).build()
    }

    @After
    fun tearDown() = server.close()

    private fun get(code: Int = 200): Int {
        server.enqueue(MockResponse.Builder().code(code).build())
        return http.newCall(Request.Builder().url(server.url("/x")).build()).execute().use { it.code }
    }

    private suspend fun until(what: String, ok: () -> Boolean) {
        repeat(100) {
            if (ok()) return
            delay(20)
        }
        fail(what)
    }

    @Test
    fun aFailureCountsOnlyWhenTheProbeAgrees() = runBlocking {
        get()
        assertTrue(reach.servers.value["acc1"] is Reach.Online)
        // A 502 from a proxy, but the server answers its health check: still online.
        get(502)
        delay(200)
        assertFalse(reach.offline("acc1"))
        // Now it really is down.
        up.set(false)
        get(503)
        until("unreachable") { reach.offline("acc1") }
        val r = reach.servers.value["acc1"] as Reach.Unreachable
        assertTrue(r.lastSeenMs != null)
        // It answers again: back online, and the sync engine is told.
        val back = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { reach.back.first() } }
        up.set(true)
        reach.retryNow()
        assertEquals("acc1", back.await())
        assertFalse(reach.offline("acc1"))
    }

    @Test
    fun offlineModeSendsNothing() = runBlocking {
        reach.setManual(true)
        assertTrue(reach.offline("acc1"))
        try {
            get()
            fail("a request went out in offline mode")
        } catch (_: OfflineModeException) {
        }
        assertEquals(0, server.requestCount)
        val back = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { reach.back.first() } }
        reach.setManual(false)
        assertEquals("acc1", back.await())
        assertEquals(200, get())
    }
}
