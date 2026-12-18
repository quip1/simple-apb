// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.BuildConfig
import org.simpleapb.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(back: () -> Unit, signIn: () -> Unit) {
    val repo = App.instance.repo
    val scope = rememberCoroutineScope()
    val signedIn by repo.signedIn.collectAsState()
    val unsent by repo.unsentPlaces.collectAsState(initial = 0)
    var lastSync by remember { mutableLongStateOf(repo.prefs.lastSync) }
    var wifiOnly by remember { mutableStateOf(repo.prefs.wifiOnlyDownloads) }
    var syncing by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.account), style = MaterialTheme.typography.titleMedium)
            if (signedIn) {
                Text(stringResource(R.string.signed_in_as, repo.prefs.username ?: "", repo.prefs.server ?: ""))
                OutlinedButton(onClick = { scope.launch { repo.signOut() } }) { Text(stringResource(R.string.sign_out)) }
                Text(stringResource(R.string.sign_out_note), style = MaterialTheme.typography.bodySmall)
            } else {
                Button(onClick = signIn) { Text(stringResource(R.string.sign_in)) }
            }
            HorizontalDivider()

            Text(stringResource(R.string.sync), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(
                    R.string.last_sync,
                    if (lastSync == 0L) stringResource(R.string.never) else DateUtils.getRelativeTimeSpanString(lastSync).toString(),
                ),
            )
            Text(if (unsent > 0) pluralStringResource(R.plurals.unsent, unsent, unsent) else stringResource(R.string.all_sent))
            Button(
                enabled = signedIn && !syncing,
                onClick = {
                    syncing = true
                    scope.launch {
                        repo.sync()
                        repo.refreshLibrary()
                        lastSync = repo.prefs.lastSync
                        syncing = false
                    }
                },
            ) { Text(stringResource(R.string.sync_now)) }
            HorizontalDivider()

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.wifi_only), Modifier.weight(1f))
                Switch(checked = wifiOnly, onCheckedChange = {
                    wifiOnly = it
                    repo.prefs.wifiOnlyDownloads = it
                })
            }
            HorizontalDivider()
            Text(stringResource(R.string.version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall)
        }
    }
}
