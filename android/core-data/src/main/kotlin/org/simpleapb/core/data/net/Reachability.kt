// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.core.data.net

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import androidx.core.content.edit
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request

/** Whether a server answers, as this device last saw it (ADR-0059). */
sealed interface Reach {
    /** Nothing has been asked of it yet. */
    data object Unknown : Reach

    data class Online(val atMs: Long) : Reach

    /** It stopped answering at [sinceMs]; it last answered at [lastSeenMs], if ever. */
    data class Unreachable(val sinceMs: Long, val lastSeenMs: Long?) : Reach
}

/** Offline mode is on: no request leaves the device. Callers see it as "offline". */
class OfflineModeException : IOException("offline mode")

/**
 * Offline mode (ADR-0059). Every signed-in request passes through
 * [interceptor], so the app always knows which servers answer:
 * - a failed request (or a 502–504 from a proxy in front of a stopped
 *   server) is checked with one quick `/health` probe before the server
 *   counts as unreachable, so one dropped stream doesn't flip the app;
 * - while a server is unreachable it is probed every 15 s, backing off to
 *   a minute, and at once when the phone gets a network. The first answer
 *   brings it back, and [back] tells the sync engine to send what waited;
 * - [manual] is the "Go offline" switch: requests fail at once, without
 *   touching the network, until it is turned off.
 */
class Reachability(
    private val base: OkHttpClient,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    /** Probes a server's health; true when it answered. Replaced in tests. */
    private val probe: (serverUrl: String) -> Boolean = { url -> httpProbe(base, url) }
) {
    private val _manual = MutableStateFlow(prefs.getBoolean(MANUAL, false))

    /** The user turned offline mode on. */
    val manual: StateFlow<Boolean> = _manual.asStateFlow()

    private val _servers = MutableStateFlow<Map<String, Reach>>(emptyMap())

    /** Each account's server, by account id. */
    val servers: StateFlow<Map<String, Reach>> = _servers.asStateFlow()

    private val _back = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** An account's server answers again, or offline mode was turned off (account id). */
    val back: SharedFlow<String> = _back

    private val urls = ConcurrentHashMap<String, String>()
    private val checking = ConcurrentHashMap<String, Job>()

    /** Whether requests to this account's server can't go out now. */
    fun offline(accountId: String): Boolean = _manual.value || _servers.value[accountId] is Reach.Unreachable

    fun setManual(on: Boolean) {
        prefs.edit { putBoolean(MANUAL, on) }
        _manual.value = on
        if (!on) {
            urls.keys.forEach { id ->
                _servers.update { it - id }
                _back.tryEmit(id)
            }
        }
    }

    /** Checks every unreachable server now (a network came back, "Try again"). */
    fun retryNow() {
        if (_manual.value) return
        _servers.value.filterValues { it is Reach.Unreachable }.keys.forEach { check(it, restart = true) }
    }

    /** Signed out: the account's state goes. */
    fun forget(accountId: String) {
        urls.remove(accountId)
        checking.remove(accountId)?.cancel()
        _servers.update { it - accountId }
    }

    /** Watches the network: a new one probes the unreachable servers at once. */
    fun watchNetwork(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = retryNow()
                }
            )
        }
    }

    /** The interceptor for an account's signed-in client. */
    fun interceptor(accountId: String, serverUrl: String): Interceptor {
        urls[accountId] = serverUrl
        return Interceptor { chain ->
            if (_manual.value) throw OfflineModeException()
            val res =
                try {
                    chain.proceed(chain.request())
                } catch (e: IOException) {
                    if (!chain.call().isCanceled()) failed(accountId)
                    throw e
                }
            if (res.code in GATEWAY_DOWN) failed(accountId) else reached(accountId)
            res
        }
    }

    /** The server answered. */
    fun reached(accountId: String) {
        val before = _servers.value[accountId]
        _servers.update { it + (accountId to Reach.Online(now())) }
        if (before is Reach.Unreachable) {
            checking.remove(accountId)?.cancel()
            _back.tryEmit(accountId)
        }
    }

    /** A request failed: confirm with a probe before calling the server unreachable. */
    fun failed(accountId: String) {
        if (_servers.value[accountId] is Reach.Unreachable) return
        check(accountId, restart = false)
    }

    private fun check(accountId: String, restart: Boolean) {
        val url = urls[accountId] ?: return
        if (checking[accountId]?.isActive == true && !restart) return
        checking.remove(accountId)?.cancel()
        checking[accountId] =
            scope.launch(Dispatchers.IO) {
                var wait = FIRST_RETRY_MS
                while (isActive && !_manual.value) {
                    if (probe(url)) {
                        reached(accountId)
                        return@launch
                    }
                    markUnreachable(accountId)
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
                }
            }
    }

    private fun markUnreachable(accountId: String) {
        _servers.update { m ->
            when (val p = m[accountId]) {
                is Reach.Unreachable -> m
                is Reach.Online -> m + (accountId to Reach.Unreachable(now(), p.atMs))
                else -> m + (accountId to Reach.Unreachable(now(), null))
            }
        }
    }

    companion object {
        private const val MANUAL = "offline_mode"
        private const val FIRST_RETRY_MS = 15_000L
        private const val MAX_RETRY_MS = 60_000L
        private val GATEWAY_DOWN = 502..504

        fun open(context: Context, base: OkHttpClient, scope: CoroutineScope): Reachability =
            Reachability(base, context.getSharedPreferences("reachability", Context.MODE_PRIVATE), scope)

        private fun httpProbe(base: OkHttpClient, serverUrl: String): Boolean = try {
            base
                .newBuilder()
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
                .newCall(Request.Builder().url(ServerUrl.api(serverUrl) + "health").build())
                .execute()
                .use { it.code !in GATEWAY_DOWN }
        } catch (_: IOException) {
            false
        }
    }
}
