// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.R
import org.simpleapb.app.data.indexAt
import org.simpleapb.app.player.Sleep

private val speeds = listOf(0.75f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(back: () -> Unit) {
    val app = App.instance
    val player = app.player
    val s by player.state.collectAsState()
    val sleepEnds by Sleep.endsAt.collectAsState()
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var speedMenu by remember { mutableStateOf(false) }
    var sleepMenu by remember { mutableStateOf(false) }
    var bookmarkDialog by remember { mutableStateOf<Long?>(null) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val addedText = stringResource(R.string.bookmark_added)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.now_playing)) },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        val book = player.book
        if (s.bookId == null || book == null) return@Scaffold
        val chapters = book.chapters
        val ci = chapters.indexAt(s.positionMs)
        val ch = chapters.getOrNull(ci)
        val chStart = ch?.startMs ?: 0
        val chEnd = ch?.endMs ?: s.durationMs
        val chLen = (chEnd - chStart).coerceAtLeast(1)

        Column(
            Modifier.padding(pad).fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Cover(book, 240.dp)
            Text(s.title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(s.author, style = MaterialTheme.typography.bodyMedium)
            if (ch != null) Text(ch.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

            // The slider covers the current chapter; the line under it, the whole book.
            val inChapter = dragging ?: ((s.positionMs - chStart).toFloat() / chLen)
            Slider(
                value = inChapter.coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { player.seekTo(chStart + (it * chLen).toLong()) }
                    dragging = null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth()) {
                Text(formatTime((inChapter * chLen).toLong()), style = MaterialTheme.typography.labelMedium)
                Box(Modifier.weight(1f))
                Text("-" + formatTime(chLen - (inChapter * chLen).toLong()), style = MaterialTheme.typography.labelMedium)
            }
            Text(
                stringResource(R.string.time_left, formatDuration(((s.durationMs - s.positionMs) / s.speed).toLong())),
                style = MaterialTheme.typography.labelMedium,
            )

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(onClick = { player.previousChapter() }) { Icon(Icons.Filled.SkipPrevious, stringResource(R.string.previous_chapter)) }
                IconButton(onClick = { player.skip(-10_000) }) { Icon(Icons.Filled.Replay10, stringResource(R.string.back_10), Modifier.size(32.dp)) }
                FilledIconButton(onClick = { player.toggle() }, modifier = Modifier.size(72.dp)) {
                    if (s.playing) {
                        Icon(Icons.Filled.Pause, stringResource(R.string.pause), Modifier.size(40.dp))
                    } else {
                        Icon(Icons.Filled.PlayArrow, stringResource(R.string.play), Modifier.size(40.dp))
                    }
                }
                IconButton(onClick = { player.skip(30_000) }) { Icon(Icons.Filled.Forward30, stringResource(R.string.forward_30), Modifier.size(32.dp)) }
                IconButton(onClick = { player.nextChapter() }) { Icon(Icons.Filled.SkipNext, stringResource(R.string.next_chapter)) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    TextButton(onClick = { speedMenu = true }) { Text(stringResource(R.string.speed_value, fmtSpeed(s.speed))) }
                    DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
                        speeds.forEach { sp ->
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.speed_value, fmtSpeed(sp))) },
                                onClick = {
                                    player.setSpeed(sp)
                                    speedMenu = false
                                },
                            )
                        }
                    }
                }
                Box {
                    TextButton(onClick = { sleepMenu = true }) {
                        Icon(Icons.Filled.Bedtime, null)
                        Text(
                            when {
                                sleepEnds == -1L -> stringResource(R.string.sleep_at_chapter_end)
                                sleepEnds > 0 -> stringResource(R.string.sleep_left, formatTime(sleepEnds - System.currentTimeMillis()))
                                else -> stringResource(R.string.sleep)
                            },
                        )
                    }
                    DropdownMenu(expanded = sleepMenu, onDismissRequest = { sleepMenu = false }) {
                        listOf(15, 30, 45, 60).forEach { m ->
                            DropdownMenuItem(text = { Text(pluralStringResource(R.plurals.sleep_minutes, m, m)) }, onClick = {
                                player.sleepMinutes(m)
                                sleepMenu = false
                            })
                        }
                        DropdownMenuItem(text = { Text(stringResource(R.string.sleep_chapter_end)) }, onClick = {
                            player.sleepAtChapterEnd()
                            sleepMenu = false
                        })
                        DropdownMenuItem(text = { Text(stringResource(R.string.sleep_off)) }, onClick = {
                            Sleep.cancel()
                            sleepMenu = false
                        })
                    }
                }
                IconButton(onClick = { bookmarkDialog = s.positionMs }) {
                    Icon(Icons.Filled.BookmarkAdd, stringResource(R.string.add_bookmark))
                }
            }
            s.error?.let { Text(stringResource(R.string.playback_error, it), color = MaterialTheme.colorScheme.error) }
        }
    }

    bookmarkDialog?.let { pos ->
        var note by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { bookmarkDialog = null },
            title = { Text(stringResource(R.string.add_bookmark) + " · " + formatTime(pos)) },
            text = { OutlinedTextField(note, { note = it }, label = { Text(stringResource(R.string.bookmark_note)) }) },
            confirmButton = {
                TextButton(onClick = {
                    val id = s.bookId
                    bookmarkDialog = null
                    if (id != null) {
                        scope.launch {
                            app.repo.addBookmark(id, pos, note.trim())
                            snack.showSnackbar(addedText)
                        }
                    }
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { bookmarkDialog = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private fun fmtSpeed(s: Float): String = if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString()
