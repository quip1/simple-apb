// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.R
import org.simpleapb.app.data.LocalBooks
import org.simpleapb.app.data.indexAt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookScreen(id: String, back: () -> Unit, openPlayer: () -> Unit) {
    val app = App.instance
    val repo = app.repo
    val scope = rememberCoroutineScope()
    val book by repo.dao.bookFlow(id).collectAsState(initial = null)
    val place by repo.dao.placeFlow(id).collectAsState(initial = null)
    val download by repo.dao.downloadFlow(id).collectAsState(initial = null)
    val bookmarks by repo.dao.bookmarks(id).collectAsState(initial = emptyList())
    val now by app.player.state.collectAsState()
    val offline by repo.offline.collectAsState()
    val onPhone by produceState(false, id) { value = repo.dao.localBook(id) != null }
    val snack = remember { SnackbarHostState() }
    val cantPlay = stringResource(R.string.cant_play_offline)
    LaunchedEffect(id) { if (!LocalBooks.isLocal(id)) repo.loadBook(id) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
        bottomBar = { MiniPlayer(onOpen = openPlayer) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        val b = book ?: return@Scaffold
        val chapters = remember(b.chaptersJson) { b.chapters }
        val position = if (now.bookId == id) now.positionMs else place?.positionMs ?: 0
        val current = chapters.indexAt(position)

        fun playAt(ms: Long) {
            scope.launch {
                if (app.player.play(b, ms)) openPlayer() else snack.showSnackbar(cantPlay)
            }
        }

        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row {
                        Cover(b, 120.dp)
                        Spacer(Modifier.width(16.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(b.title, style = MaterialTheme.typography.headlineSmall)
                            if (b.author.isNotEmpty()) Text(b.author, style = MaterialTheme.typography.titleMedium)
                            seriesLabel(b)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            if (b.narrator.isNotEmpty()) Text(stringResource(R.string.narrated_by, b.narrator), style = MaterialTheme.typography.bodySmall)
                            Text(
                                listOfNotNull(b.year?.toString(), formatDuration(b.durationMs)).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (onPhone) {
                        Text(stringResource(R.string.on_this_phone), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    } else if (!b.present) {
                        Text(stringResource(R.string.book_unavailable), color = MaterialTheme.colorScheme.error)
                    }
                    val p = place
                    val playLabel =
                        when {
                            p == null || (p.positionMs == 0L && !p.finished) -> R.string.play
                            p.finished -> R.string.listen_again
                            else -> R.string.resume
                        }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { playAt(if (p?.finished == true) 0 else p?.positionMs ?: 0) },
                            enabled = b.files.isNotEmpty() || onPhone,
                        ) {
                            Icon(Icons.Filled.PlayArrow, null)
                            Text(stringResource(playLabel))
                        }
                        val state = download?.state
                        val done = download?.bytesDone ?: 0L
                        val total = download?.bytesTotal ?: 0L
                        when {
                            LocalBooks.isLocal(id) -> {} // only on this phone: nothing to download
                            state == null || state == "failed" ->
                                OutlinedButton(onClick = { scope.launch { repo.download(id) } }, enabled = b.present && !offline) {
                                    Icon(Icons.Filled.Download, null)
                                    Text(stringResource(R.string.download))
                                }
                            state == "done" ->
                                OutlinedButton(onClick = { scope.launch { repo.removeDownload(id) } }) {
                                    Icon(Icons.Filled.Delete, null)
                                    Text(stringResource(R.string.remove_download))
                                }
                            else ->
                                TextButton(onClick = { scope.launch { repo.removeDownload(id) } }) {
                                    Text(
                                        when {
                                            state == "running" && total > 0 -> stringResource(R.string.downloading, (done * 100 / total).toInt())
                                            repo.prefs.wifiOnlyDownloads -> stringResource(R.string.download_waiting_wifi)
                                            else -> stringResource(R.string.download_waiting)
                                        },
                                    )
                                }
                        }
                    }
                    if (download?.state == "failed") {
                        Text(stringResource(R.string.download_failed, download?.error ?: ""), color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { scope.launch { repo.setFinished(b, p?.finished != true) } }) {
                        Text(stringResource(if (p?.finished == true) R.string.mark_unfinished else R.string.mark_finished))
                    }
                    if (b.description.isNotEmpty()) Text(b.description, style = MaterialTheme.typography.bodyMedium)
                }
            }

            item { Section(stringResource(R.string.bookmarks)) }
            if (bookmarks.isEmpty()) {
                item { Text(stringResource(R.string.no_bookmarks), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
            }
            itemsIndexed(bookmarks, key = { _, m -> "m:" + m.id }) { _, m ->
                Row(Modifier.fillMaxWidth().clickable { playAt(m.positionMs) }.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatTime(m.positionMs), style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(12.dp))
                    Text(m.note, Modifier.weight(1f))
                    IconButton(onClick = { scope.launch { repo.deleteBookmark(m) } }) {
                        Icon(Icons.Filled.Delete, stringResource(R.string.delete_bookmark))
                    }
                }
            }

            item { Section(stringResource(R.string.chapters)) }
            if (chapters.isEmpty()) {
                item { Text(stringResource(R.string.book_offline), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
            }
            itemsIndexed(chapters, key = { i, _ -> "c:$i" }) { i, c ->
                Row(Modifier.fillMaxWidth().clickable { playAt(c.startMs) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(
                        c.title,
                        Modifier.weight(1f),
                        color = if (i == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(formatTime(c.endMs - c.startMs), style = MaterialTheme.typography.bodySmall)
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun Section(title: String) {
    Column {
        HorizontalDivider()
        Text(title, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
    }
}
