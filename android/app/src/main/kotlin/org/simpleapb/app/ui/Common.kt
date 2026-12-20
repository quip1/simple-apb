// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import org.simpleapb.app.App
import org.simpleapb.app.R
import org.simpleapb.app.data.BookEntity
import org.simpleapb.app.data.LibraryItem
import org.simpleapb.app.data.Sorting
import org.simpleapb.app.data.Status

/** "1:02:03" or "2:03". */
fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** "5 h 20 min" */
fun formatDuration(ms: Long): String {
    val min = ms / 60_000
    return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
}

@Composable
fun Cover(book: BookEntity, size: Dp, modifier: Modifier = Modifier) {
    val repo = App.instance.repo
    val local = repo.localCover(book.id)
    val offline by repo.offline.collectAsState()
    Box(
        modifier.size(size).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.Headphones, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
        if (local.isFile || (book.hasCover && !offline)) {
            AsyncImage(
                model = if (local.isFile) local else runCatching { repo.api.coverUrl(book.id) }.getOrNull(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
fun seriesLabel(book: BookEntity): String? {
    if (book.series.isEmpty()) return null
    val idx = Sorting.formatIndex(book.seriesIndex) ?: return book.series
    return stringResource(R.string.series_number, book.series, idx)
}

/** The long-press menu of a book: mark finished and hide it, or bring a hidden one back. */
@Composable
fun BookMenu(item: LibraryItem, expanded: Boolean, onDismiss: () -> Unit) {
    val repo = App.instance.repo
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (item.hidden) {
            DropdownMenuItem(text = { Text(stringResource(R.string.unhide)) }, onClick = {
                repo.unhide(item.book.id)
                onDismiss()
            })
        } else {
            DropdownMenuItem(text = { Text(stringResource(R.string.finish_and_hide)) }, onClick = {
                // Stop it first if it's playing, or the player's next save would unfinish it.
                val player = App.instance.player
                val playing = player.state.value.bookId == item.book.id
                if (playing) player.stop()
                repo.finishAndHide(item.book.id, afterStop = playing)
                onDismiss()
            })
        }
    }
}

/** Tap, and long press for the book's menu. */
@Composable
fun Modifier.bookClicks(onClick: () -> Unit, onLongClick: () -> Unit): Modifier {
    val haptics = LocalHapticFeedback.current
    return combinedClickable(onClick = onClick, onLongClick = {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        onLongClick()
    })
}

@Composable
fun BookRow(item: LibraryItem, showAuthor: Boolean = true, onClick: () -> Unit) {
    val b = item.book
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().bookClicks(onClick) { menu = true }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BookMenu(item, menu) { menu = false }
        Cover(b, 56.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(b.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val sub = listOfNotNull(b.author.takeIf { showAuthor && it.isNotEmpty() }, seriesLabel(b)).joinToString(" · ")
            if (sub.isNotEmpty()) {
                Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            when (item.status) {
                Status.IN_PROGRESS ->
                    LinearProgressIndicator(
                        progress = { item.fraction },
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    )
                Status.FINISHED ->
                    Text(
                        stringResource(R.string.finished),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                Status.NOT_STARTED ->
                    Text(formatDuration(b.durationMs), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (item.status == Status.FINISHED) {
            Icon(Icons.Filled.CheckCircle, stringResource(R.string.finished), Modifier.padding(start = 8.dp), MaterialTheme.colorScheme.primary)
        }
        if (item.downloaded) {
            Icon(Icons.Filled.DownloadDone, stringResource(R.string.downloaded_only), Modifier.padding(start = 8.dp))
        } else if (item.onPhone) {
            Icon(Icons.Filled.PhoneAndroid, stringResource(R.string.on_this_phone), Modifier.padding(start = 8.dp))
        }
    }
}

/** The bar at the bottom of the library and book pages while a book is loaded. */
@Composable
fun MiniPlayer(onOpen: () -> Unit) {
    val player = App.instance.player
    val s by player.state.collectAsState()
    if (s.bookId == null) return
    val book = player.book
    Surface(tonalElevation = 3.dp) {
        Column {
            LinearProgressIndicator(
                progress = { if (s.durationMs > 0) s.positionMs.toFloat() / s.durationMs else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (book != null) Cover(book, 44.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(s.author, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                IconButton(onClick = { player.toggle() }) {
                    if (s.playing) {
                        Icon(Icons.Filled.Pause, stringResource(R.string.pause))
                    } else {
                        Icon(Icons.Filled.PlayArrow, stringResource(R.string.play))
                    }
                }
            }
        }
    }
}
