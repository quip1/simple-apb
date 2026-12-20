// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.R
import org.simpleapb.app.data.Connection
import org.simpleapb.app.data.Group
import org.simpleapb.app.data.LibraryItem
import org.simpleapb.app.data.Sorting

private val sortLabels =
    mapOf(
        Sorting.AUTHOR to R.string.sort_author,
        Sorting.SERIES to R.string.sort_series,
        Sorting.TITLE to R.string.sort_title,
        Sorting.ADDED to R.string.sort_added,
        Sorting.RECENT to R.string.sort_recent,
        Sorting.STATUS to R.string.sort_status,
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    openBook: (String) -> Unit,
    openPlayer: () -> Unit,
    openSettings: () -> Unit,
    signIn: () -> Unit,
) {
    val repo = App.instance.repo
    val scope = rememberCoroutineScope()
    val all by repo.library.collectAsState(initial = null)
    val connection by repo.connection.collectAsState()
    val offline by repo.offline.collectAsState()
    val serverBack by repo.serverBack.collectAsState()
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var resyncing by remember { mutableStateOf(false) }
    val resyncFailed = stringResource(R.string.resync_failed)
    val snack = remember { SnackbarHostState() }

    fun resync() {
        if (resyncing) return
        resyncing = true
        scope.launch {
            if (repo.resync().isFailure) snack.showSnackbar(resyncFailed)
            resyncing = false
        }
    }

    // In automatic offline mode, look every 30 s whether the server is back,
    // to offer a resync. Looking sends nothing; only the user's resync does.
    LaunchedEffect(offline) {
        while (offline) {
            repo.checkServerBack()
            delay(30_000)
        }
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var downloadedOnly by rememberSaveable { mutableStateOf(false) }
    var sort by remember { mutableStateOf(repo.prefs.librarySort) }
    var sortMenu by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.library)) },
                actions = {
                    IconButton(onClick = openSettings) { Icon(Icons.Filled.Settings, stringResource(R.string.settings)) }
                },
            )
        },
        bottomBar = { MiniPlayer(onOpen = openPlayer) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            when {
                offline && resyncing -> Banner(stringResource(R.string.resyncing))
                offline && serverBack -> Banner(stringResource(R.string.offline_server_back), onClick = ::resync)
                offline && repo.prefs.offlineAuto -> Banner(stringResource(R.string.offline_auto_banner))
                offline -> Banner(stringResource(R.string.offline_mode_banner), onClick = ::resync)
                connection == Connection.OFFLINE -> Banner(stringResource(R.string.offline_banner))
                connection == Connection.SIGNED_OUT -> Banner(stringResource(R.string.signed_out_banner), onClick = signIn)
            }
            PrimaryTabRow(selectedTabIndex = tab) {
                listOf(R.string.tab_home, R.string.tab_authors, R.string.tab_series, R.string.tab_all).forEachIndexed { i, label ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(stringResource(label)) })
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = downloadedOnly,
                    onClick = { downloadedOnly = !downloadedOnly },
                    label = { Text(stringResource(R.string.downloaded_only)) },
                )
                Box(Modifier.width(8.dp))
                FilterChip(
                    selected = showHidden,
                    onClick = { showHidden = !showHidden },
                    label = { Text(stringResource(R.string.hidden_books)) },
                )
                Box(Modifier.weight(1f))
                if (tab == 3) {
                    Box {
                        FilterChip(
                            selected = false,
                            onClick = { sortMenu = true },
                            label = { Text(stringResource(sortLabels[sort] ?: R.string.sort)) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, stringResource(R.string.sort)) },
                        )
                        DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                            Sorting.ALL.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(sortLabels.getValue(mode))) },
                                    onClick = {
                                        sort = mode
                                        repo.prefs.librarySort = mode
                                        sortMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    scope.launch {
                        if (offline) {
                            repo.local.scan() // offline: only the phone folder is read again
                        } else {
                            repo.local.scan()
                            if (repo.refreshLibrary().isSuccess) repo.local.rematch()
                            repo.sync()
                        }
                        refreshing = false
                    }
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                val items = all
                if (items != null) {
                    // Hidden books only under the Hidden filter; "Downloaded" means playable without the server.
                    val shown = items.filter { it.hidden == showHidden && (!downloadedOnly || it.playsOffline) }
                    val unknown = stringResource(R.string.unknown_author)
                    val empty =
                        stringResource(
                            when {
                                offline && items.isEmpty() -> R.string.offline_empty
                                showHidden && shown.isEmpty() -> R.string.nothing_hidden
                                items.isEmpty() -> R.string.library_empty
                                downloadedOnly && shown.isEmpty() -> R.string.nothing_downloaded
                                else -> R.string.nothing_listening
                            },
                        )
                    when (tab) {
                        0 -> HomeTab(Sorting.listening(shown), empty, openBook, openPlayer)
                        1 -> Grouped(Sorting.byAuthorGroups(shown, unknown), empty, showAuthor = false, openBook)
                        2 -> Grouped(Sorting.bySeriesGroups(shown), empty, showAuthor = true, openBook)
                        else -> Flat(Sorting.sort(shown, sort), empty, openBook)
                    }
                }
            }
        }
    }
}

@Composable
private fun Banner(text: String, onClick: (() -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(
            text,
            Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun Empty(text: String) {
    // A LazyColumn so pull-to-refresh still works on an empty page.
    LazyColumn(Modifier.fillMaxSize()) {
        item { Text(text, Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge) }
    }
}

@Composable
private fun Flat(items: List<LibraryItem>, empty: String, openBook: (String) -> Unit) {
    if (items.isEmpty()) return Empty(empty)
    LazyColumn(Modifier.fillMaxSize()) {
        items(items, key = { it.book.id }) { BookRow(it) { openBook(it.book.id) } }
    }
}

@Composable
private fun Grouped(groups: List<Group>, empty: String, showAuthor: Boolean, openBook: (String) -> Unit) {
    if (groups.isEmpty()) return Empty(empty)
    LazyColumn(Modifier.fillMaxSize()) {
        groups.forEach { g ->
            item(key = "h:" + g.title) {
                Text(
                    g.title,
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            items(g.items, key = { g.title + "/" + it.book.id }) { BookRow(it, showAuthor) { openBook(it.book.id) } }
        }
    }
}
