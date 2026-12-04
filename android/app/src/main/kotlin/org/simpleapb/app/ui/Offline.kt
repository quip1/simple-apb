// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.app.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import org.simpleapb.core.data.account.Account
import org.simpleapb.core.data.db.MirrorDao
import org.simpleapb.core.data.net.Reach
import org.simpleapb.core.data.net.Reachability
import org.simpleapb.core.ui.LocalEink
import org.simpleapb.core.ui.R as UiR

/** Whether the active server can be used now (ADR-0059). */
sealed interface Connection {
    data object Online : Connection

    /** The user turned offline mode on. */
    data object OfflineMode : Connection

    /** The server doesn't answer; it last did at [lastSeenMs], if ever. */
    data class Unreachable(val lastSeenMs: Long?) : Connection

    val offline get() = this != Online
}

/** The active server's [Connection], for screens that show only books on this device when offline. */
val LocalConnection = compositionLocalOf<Connection> { Connection.Online }

@HiltViewModel
class OfflineViewModel
@Inject
constructor(private val reach: Reachability, private val dao: MirrorDao) : ViewModel() {
    val manual: StateFlow<Boolean> = reach.manual
    val servers: StateFlow<Map<String, Reach>> = reach.servers

    /** When the account last synced (ms), for "last reached" after the app restarted. */
    suspend fun lastSync(accountId: String): Long? = dao.syncState(accountId)?.lastSyncAt?.takeIf { it > 0 }

    fun setOfflineMode(on: Boolean) = reach.setManual(on)

    fun retry() = reach.retryNow()
}

/** The active account's connection, as it changes. */
@Composable
fun rememberConnection(account: Account?): Connection {
    val vm: OfflineViewModel = hiltViewModel()
    val manual by vm.manual.collectAsStateWithLifecycle()
    val servers by vm.servers.collectAsStateWithLifecycle()
    return when {
        account == null -> Connection.Online
        manual -> Connection.OfflineMode
        else -> (servers[account.id] as? Reach.Unreachable)?.let { Connection.Unreachable(it.lastSeenMs) } ?: Connection.Online
    }
}

/**
 * The bar at the top of every screen while offline (ADR-0059): which
 * server can't be reached and when it last was, or that offline mode is
 * on, with the way back. Screen readers announce it when it appears.
 */
@Composable
fun OfflineBar(account: Account, connection: Connection) {
    if (!connection.offline) return
    val vm: OfflineViewModel = hiltViewModel()
    val eink = LocalEink.current
    Surface(
        color = if (eink) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (eink) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.CloudOff, contentDescription = null)
                Column(Modifier.weight(1f)) {
                    when (connection) {
                        Connection.OfflineMode -> Text(stringResource(UiR.string.app_offline_bar_manual), style = MaterialTheme.typography.bodyMedium)
                        is Connection.Unreachable -> {
                            Text(
                                stringResource(UiR.string.app_offline_bar_unreachable, account.serverName),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            // This run's last answer, or the last sync before it.
                            val synced by produceState<Long?>(null, account.id) { value = vm.lastSync(account.id) }
                            Text(lastSeenText(connection.lastSeenMs ?: synced), style = MaterialTheme.typography.bodySmall)
                        }
                        Connection.Online -> Unit
                    }
                }
                if (connection == Connection.OfflineMode) {
                    TextButton(onClick = { vm.setOfflineMode(false) }, modifier = Modifier.heightIn(min = TouchTarget)) {
                        Text(stringResource(UiR.string.app_offline_go_online))
                    }
                } else {
                    TextButton(onClick = vm::retry, modifier = Modifier.heightIn(min = TouchTarget)) {
                        Text(stringResource(UiR.string.app_offline_retry))
                    }
                }
            }
            if (eink) HorizontalDivider(thickness = 2.dp)
        }
    }
}

@Composable
private fun lastSeenText(ms: Long?): String = when {
    ms == null -> stringResource(UiR.string.app_offline_never_seen)
    System.currentTimeMillis() - ms < DateUtils.MINUTE_IN_MILLIS -> stringResource(UiR.string.app_offline_last_seen_now)
    else -> stringResource(UiR.string.app_offline_last_seen, DateUtils.getRelativeTimeSpanString(ms).toString())
}

/** The offline mode switch, for Settings. */
@Composable
fun OfflineModeSwitch() {
    val vm: OfflineViewModel = hiltViewModel()
    val manual by vm.manual.collectAsStateWithLifecycle()
    SwitchRow(
        stringResource(UiR.string.app_offline_setting),
        manual,
        vm::setOfflineMode,
        help = stringResource(UiR.string.app_offline_setting_help)
    )
}

/** What a server-only action says when the server can't be used now. */
@Composable
fun needsServerText(connection: Connection): String = stringResource(
    if (connection == Connection.OfflineMode) UiR.string.app_offline_needs_server_manual else UiR.string.app_offline_needs_server
)

/** "Showing what's saved here" on a screen, unless the offline bar already says so. */
@Composable
fun OfflineNotice(showingSaved: Boolean) {
    if (showingSaved && !LocalConnection.current.offline) Notice(stringResource(UiR.string.app_offline_notice), error = false)
}
