// SPDX-License-Identifier: AGPL-3.0-or-later
package org.simpleapb.app.local

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.simpleapb.app.ui.AppViewModel
import org.simpleapb.app.ui.FormColumn
import org.simpleapb.app.ui.RadioGroup
import org.simpleapb.app.ui.ScreenHeader
import org.simpleapb.app.ui.Section
import org.simpleapb.app.ui.TouchTarget
import org.simpleapb.app.update.UpdateBanner
import org.simpleapb.app.update.UpdateSection
import org.simpleapb.core.ui.AppTheme
import org.simpleapb.core.ui.R as UiR

/*
 * The app with no server signed in (ADR-0059): the same app, with the
 * books in folders on this device. A server can be connected at any time,
 * and signing out of the last one comes back here.
 */

/** Home with no server: the books on this device, and the way to a server. */
@Composable
fun DeviceHome(onBook: (String) -> Unit, onFolders: () -> Unit, onConnect: () -> Unit) {
    val vm: LocalViewModel = hiltViewModel()
    val books by vm.books.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val trees by vm.trees.collectAsStateWithLifecycle()
    FormColumn {
        ScreenHeader(stringResource(UiR.string.app_device_home_title)) {
            IconButton(onClick = vm::rescan, modifier = Modifier.heightIn(min = TouchTarget)) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(UiR.string.app_local_rescan))
            }
        }
        // Updates reach phones that never connect to a server too (ADR-0052).
        UpdateBanner()
        if (books.isEmpty()) {
            Text(stringResource(if (trees.isEmpty()) UiR.string.app_local_empty else UiR.string.app_local_empty_folders))
            Button(onClick = onFolders, modifier = Modifier.fillMaxWidth().heightIn(min = TouchTarget)) {
                Text(stringResource(UiR.string.app_local_add))
            }
        }
        // Started books first, then the rest by title.
        books.sortedByDescending { (progress[it.id] ?: 0) in 1..99 }.forEach { b ->
            LocalBookRow(b, progress[b.id] ?: 0) { onBook(b.id) }
            HorizontalDivider()
        }
        ConnectServer(onConnect)
    }
}

/** The library with no server: every book on this device, with a search. */
@Composable
fun DeviceLibrary(onBook: (String) -> Unit, onFolders: () -> Unit) {
    val vm: LocalViewModel = hiltViewModel()
    val books by vm.books.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    FormColumn {
        ScreenHeader(stringResource(UiR.string.nav_library))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(UiR.string.app_device_library_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        val q = query.trim()
        val shown = books.filter { b ->
            q.isEmpty() || b.title.contains(q, ignoreCase = true) || b.row.author?.contains(q, ignoreCase = true) == true
        }
        when {
            books.isEmpty() -> {
                Text(stringResource(UiR.string.app_local_empty))
                Button(onClick = onFolders, modifier = Modifier.fillMaxWidth().heightIn(min = TouchTarget)) {
                    Text(stringResource(UiR.string.app_local_add))
                }
            }
            shown.isEmpty() -> Text(stringResource(UiR.string.app_device_no_match))
            else ->
                shown.forEach { b ->
                    LocalBookRow(b, progress[b.id] ?: 0) { onBook(b.id) }
                    HorizontalDivider()
                }
        }
    }
}

/** Settings with no server: folders, playback, the theme, a server, updates. */
@Composable
fun DeviceSettings(app: AppViewModel, onFolders: () -> Unit, onPlayback: () -> Unit, onConnect: () -> Unit) {
    val theme by app.theme.collectAsStateWithLifecycle()
    FormColumn {
        ScreenHeader(stringResource(UiR.string.nav_settings))
        Section(stringResource(UiR.string.app_local_title)) {
            OutlinedButton(onClick = onFolders, modifier = Modifier.fillMaxWidth().heightIn(min = TouchTarget)) {
                Text(stringResource(UiR.string.app_local_folders))
            }
            OutlinedButton(onClick = onPlayback, modifier = Modifier.fillMaxWidth().heightIn(min = TouchTarget)) {
                Text(stringResource(UiR.string.app_settings_playback_title))
            }
        }
        Section(stringResource(UiR.string.settings_appearance)) {
            Text(stringResource(UiR.string.settings_theme), style = MaterialTheme.typography.labelLarge)
            RadioGroup(theme ?: AppTheme.DARK, AppTheme.entries, {
                stringResource(if (it == AppTheme.EINK) UiR.string.settings_theme_eink else UiR.string.settings_theme_dark)
            }) {
                app.setTheme(it)
            }
        }
        ConnectServer(onConnect)
        UpdateSection()
    }
}

@Composable
private fun ConnectServer(onConnect: () -> Unit) {
    Section(stringResource(UiR.string.app_local_server)) {
        Text(stringResource(UiR.string.app_local_server_help))
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth().heightIn(min = TouchTarget)) {
            Text(stringResource(UiR.string.app_welcome_connect))
        }
    }
}
