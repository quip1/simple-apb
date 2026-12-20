// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.R
import org.simpleapb.app.data.LibraryItem
import org.simpleapb.app.data.LocalBooks

/**
 * The front page: the books you're in the middle of, one tap from playing.
 * The most recent gets a big card; the rest are a grid of covers.
 */
@Composable
fun HomeTab(listening: List<LibraryItem>, empty: String, openBook: (String) -> Unit, openPlayer: () -> Unit) {
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val cantPlay = stringResource(R.string.cant_play_offline)

    // Resumes a book from its place. A book never opened on this phone has no
    // file list yet, so fetch it first; if that's impossible (offline), say so.
    fun resume(item: LibraryItem) {
        scope.launch {
            val repo = App.instance.repo
            val online = !repo.offline.value && !LocalBooks.isLocal(item.book.id)
            val book = (if (online) repo.loadBook(item.book.id).getOrNull() else null) ?: repo.dao.book(item.book.id) ?: return@launch
            val place = repo.dao.place(book.id)
            if (App.instance.player.play(book, place?.positionMs ?: 0)) openPlayer() else snack.showSnackbar(cantPlay)
        }
    }

    if (listening.isEmpty()) {
        Text(empty, Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge)
        return
    }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(112.dp),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { Heading(stringResource(R.string.continue_listening)) }
            item(span = { GridItemSpan(maxLineSpan) }) {
                ContinueCard(listening.first(), onResume = { resume(listening.first()) }, onDetails = { openBook(listening.first().book.id) })
            }
            if (listening.size > 1) {
                item(span = { GridItemSpan(maxLineSpan) }) { Heading(stringResource(R.string.also_listening)) }
                items(listening.drop(1), key = { it.book.id }) { item ->
                    CoverTile(item, onResume = { resume(item) }, onDetails = { openBook(item.book.id) })
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ContinueCard(item: LibraryItem, onResume: () -> Unit, onDetails: () -> Unit) {
    val b = item.book
    val left = b.durationMs - (item.place?.positionMs ?: 0)
    var menu by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().bookClicks(onDetails) { menu = true }) {
        BookMenu(item, menu) { menu = false }
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(b, 120.dp)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(b.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (b.author.isNotEmpty()) Text(b.author, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                seriesLabel(b)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                LinearProgressIndicator(progress = { item.fraction }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                Text(stringResource(R.string.time_left, formatDuration(left.coerceAtLeast(0))), style = MaterialTheme.typography.labelMedium)
                Button(onClick = onResume) {
                    Icon(Icons.Filled.PlayArrow, null)
                    Text(stringResource(R.string.resume))
                }
            }
        }
    }
}

@Composable
private fun CoverTile(item: LibraryItem, onResume: () -> Unit, onDetails: () -> Unit) {
    val b = item.book
    val resumeLabel = stringResource(R.string.resume_book, b.title)
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.bookClicks(onResume) { menu = true }) {
        BookMenu(item, menu) { menu = false }
        Box {
            Cover(b, 112.dp, Modifier.fillMaxWidth().aspectRatio(1f))
            FilledIconButton(
                onClick = onResume,
                shape = CircleShape,
                modifier = Modifier.align(Alignment.Center).size(44.dp),
            ) { Icon(Icons.Filled.PlayArrow, resumeLabel) }
            IconButton(onClick = onDetails, modifier = Modifier.align(Alignment.TopEnd).size(36.dp)) {
                Icon(Icons.Filled.Info, stringResource(R.string.book_details, b.title), tint = MaterialTheme.colorScheme.inverseOnSurface)
            }
        }
        LinearProgressIndicator(progress = { item.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        Text(b.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}
