// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.platform.LocalContext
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
    val offline by repo.offline.collectAsState()
    val phoneBooks by repo.dao.localBooks().collectAsState(initial = emptyList())
    var folder by remember { mutableStateOf(repo.prefs.localFolder) }
    var scanning by remember { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }
    val context = LocalContext.current
    val resyncFailed = stringResource(R.string.resync_failed)
    val scanFailed = stringResource(R.string.folder_scan_failed)

    fun scanFolder() {
        scanning = true
        scope.launch {
            repo.local.scan().onFailure { snack.showSnackbar(scanFailed + " " + (it.message ?: "")) }
            scanning = false
        }
    }

    fun resync() {
        syncing = true
        scope.launch {
            if (repo.resync().isFailure) snack.showSnackbar(resyncFailed)
            lastSync = repo.prefs.lastSync
            syncing = false
        }
    }

    // Android's folder picker: the app may then read that folder (and only it) for good.
    val pickFolder =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri != null) {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                scope.launch {
                    repo.local.forget() // the old folder's books leave first
                    repo.prefs.localFolder = uri.toString()
                    folder = uri.toString()
                    scanFolder()
                }
            }
        }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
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

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.offline_mode), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(
                    checked = offline,
                    enabled = !syncing,
                    onCheckedChange = { on -> if (on) repo.goOffline(auto = false) else resync() },
                )
            }
            Text(stringResource(R.string.offline_mode_note), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()

            Text(stringResource(R.string.phone_folder), style = MaterialTheme.typography.titleMedium)
            Text(folder?.let { folderName(it) } ?: stringResource(R.string.phone_folder_none))
            if (folder != null) {
                Text(
                    stringResource(R.string.phone_folder_found, phoneBooks.size, phoneBooks.count { it.matched }),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickFolder.launch(null) }) {
                    Text(stringResource(if (folder == null) R.string.phone_folder_choose else R.string.phone_folder_change))
                }
                if (folder != null) {
                    OutlinedButton(enabled = !scanning, onClick = ::scanFolder) {
                        Text(stringResource(if (scanning) R.string.phone_folder_scanning else R.string.phone_folder_rescan))
                    }
                    OutlinedButton(onClick = {
                        scope.launch {
                            repo.local.forget()
                            folder = null
                        }
                    }) { Text(stringResource(R.string.phone_folder_forget)) }
                }
            }
            Text(stringResource(R.string.phone_folder_note), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()

            Text(stringResource(R.string.sync), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(
                    R.string.last_sync,
                    if (lastSync == 0L) stringResource(R.string.never) else DateUtils.getRelativeTimeSpanString(lastSync).toString(),
                ),
            )
            Text(if (unsent > 0) pluralStringResource(R.plurals.unsent, unsent, unsent) else stringResource(R.string.all_sent))
            if (offline) {
                Button(enabled = !syncing, onClick = ::resync) {
                    Text(stringResource(if (syncing) R.string.resyncing else R.string.resync))
                }
            } else {
                Button(
                    enabled = signedIn && !syncing,
                    onClick = {
                        syncing = true
                        scope.launch {
                            repo.sync()
                            if (repo.refreshLibrary().isSuccess) repo.local.rematch()
                            lastSync = repo.prefs.lastSync
                            syncing = false
                        }
                    },
                ) { Text(stringResource(R.string.sync_now)) }
            }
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

/** "primary:Audiobooks" → "Audiobooks": the folder's name as people know it. */
private fun folderName(uri: String): String =
    runCatching {
        android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(uri)).substringAfter(':').ifEmpty { uri }
    }.getOrDefault(uri)
