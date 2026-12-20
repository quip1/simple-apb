// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.data.BookEntity
import org.simpleapb.app.data.Timeline
import org.simpleapb.app.data.indexAt

/** What the screens show about playback, in book time. */
data class NowPlaying(
    val bookId: String? = null,
    val title: String = "",
    val author: String = "",
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val error: String? = null,
)

/**
 * The screens' handle on the player service: a MediaController plus the
 * book's timeline, so screens think in book time and never in files.
 */
class PlayerConnection(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var controller: MediaController? = null
    private val _state = MutableStateFlow(NowPlaying())
    val state: StateFlow<NowPlaying> = _state.asStateFlow()

    /** The book currently loaded (for chapters). */
    var book: BookEntity? = null
        private set

    init {
        scope.launch {
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            controller = MediaController.Builder(context, token).buildAsync().await()
            controller?.addListener(
                object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        _state.value = _state.value.copy(error = error.errorCodeName)
                    }
                },
            )
            while (isActive) {
                refresh()
                delay(500)
            }
        }
    }

    private fun refresh() {
        val c = controller ?: return
        val item = c.currentMediaItem
        val pos = item?.let { PlaybackService.bookPosition(it, c.currentPosition) }
        if (pos != null && book?.id != pos.first) {
            // The service kept playing after the app was closed and reopened.
            scope.launch { book = App.instance.repo.dao.book(pos.first) }
        }
        _state.value =
            NowPlaying(
                bookId = pos?.first,
                title = item?.mediaMetadata?.title?.toString() ?: "",
                author = item?.mediaMetadata?.artist?.toString() ?: "",
                playing = c.isPlaying,
                buffering = c.playbackState == Player.STATE_BUFFERING,
                positionMs = pos?.second ?: 0,
                durationMs = pos?.third ?: 0,
                speed = c.playbackParameters.speed,
                error = if (c.playerError != null) _state.value.error else null,
            )
    }

    /** Book position right now (for the sleep timer). */
    fun positionNow(): Long? {
        val c = controller ?: return null
        return c.currentMediaItem?.let { PlaybackService.bookPosition(it, c.currentPosition)?.second }
    }

    /**
     * Opens a book at startMs (book time) and plays. The files come from
     * [org.simpleapb.app.data.Repository.playback]: the phone folder's copy,
     * downloads, or the server. Returns false if the book can't play now
     * (offline and not on the phone).
     */
    suspend fun play(b: BookEntity, startMs: Long): Boolean {
        val c = controller ?: return false
        if (state.value.bookId == b.id && c.mediaItemCount > 0) {
            seekTo(startMs)
            c.play()
            return true
        }
        val repo = App.instance.repo
        val files = repo.playback(b) ?: return false
        if (files.isEmpty()) return false
        val cover = repo.ensureCover(b)
        val timeline = Timeline(files.map { it.second })
        val items =
            files.mapIndexed { i, (uri, durationMs) ->
                MediaItem.Builder()
                    .setMediaId("${b.id}/$i")
                    .setUri(uri)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(b.title)
                            .setArtist(b.author)
                            .setAlbumTitle(b.series.ifEmpty { null })
                            .setArtworkUri(cover?.let { Uri.fromFile(it) })
                            .setExtras(
                                Bundle().apply {
                                    putLong(PlaybackService.EXTRA_OFFSET, timeline.offsets[i])
                                    putLong(PlaybackService.EXTRA_TOTAL, timeline.total)
                                    putLong(PlaybackService.EXTRA_FILE, durationMs)
                                },
                            )
                            .build(),
                    )
                    .build()
            }
        val start = if (startMs >= timeline.total - 1_000) 0 else startMs
        val (index, offset) = timeline.locate(start)
        book = b
        c.setMediaItems(items, index, offset)
        c.prepare()
        c.play()
        return true
    }

    fun toggle() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    fun seekTo(bookMs: Long) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        // The loaded files' own lengths: a phone-folder copy may be split differently from the server's.
        val (index, offset) = PlaybackService.timelineOf(c).locate(bookMs)
        c.seekTo(index, offset)
    }

    fun skip(deltaMs: Long) {
        val pos = positionNow() ?: return
        seekTo((pos + deltaMs).coerceAtLeast(0))
    }

    fun previousChapter() {
        val chapters = book?.chapters ?: return
        val pos = positionNow() ?: return
        val i = chapters.indexAt(pos)
        // Like a CD player: back to this chapter's start, or the one before if we're at the start.
        val target = if (i > 0 && pos - chapters[i].startMs < 3_000) chapters[i - 1] else chapters.getOrNull(i)
        target?.let { seekTo(it.startMs) }
    }

    fun nextChapter() {
        val chapters = book?.chapters ?: return
        val pos = positionNow() ?: return
        chapters.getOrNull(chapters.indexAt(pos) + 1)?.let { seekTo(it.startMs) }
    }

    fun setSpeed(speed: Float) {
        App.instance.prefs.speed = speed
        controller?.setPlaybackSpeed(speed)
    }

    fun sleepMinutes(min: Int) = Sleep.minutes(min)

    fun sleepAtChapterEnd() {
        val chapters = book?.chapters ?: return
        val pos = positionNow() ?: return
        val ch = chapters.getOrNull(chapters.indexAt(pos)) ?: return
        Sleep.atChapterEnd(ch.endMs) { positionNow() }
    }

    fun stop() {
        controller?.stop()
        controller?.clearMediaItems()
    }
}
