// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.player

import android.app.PendingIntent
import android.content.Intent
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.data.Timeline
import org.simpleapb.app.ui.MainActivity

/**
 * Plays books. One ExoPlayer, one media session (notification, lock screen,
 * headset and Bluetooth buttons). Each media item is one file of the book;
 * its mediaId is "bookId/index" and its extras carry the file's offset in the
 * book, so the service can always work out the book position by itself.
 *
 * It saves the place every 10 seconds while playing, and on pause, seek and
 * stop, but only when the position has actually moved.
 *
 * Nothing outside the app can jump a whole file: "next" and "previous" from
 * the notification, a car or a headset skip 30 seconds forward and 10 back in
 * book time, and a headset's single button only plays and pauses (Media3
 * would otherwise take a double press as "next").
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var ticker: Job? = null
    private var lastSaved: Pair<String, Long>? = null

    override fun onCreate() {
        super.onCreate()
        val app = App.instance
        val dataSource = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(app.http))
        // Exact seeking. Variable-bitrate MP3s without a seek table otherwise
        // get an estimated jump that can land minutes off in a long file,
        // and that wrong spot would then be saved as the place.
        val extractors =
            DefaultExtractorsFactory()
                .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
                .setConstantBitrateSeekingEnabled(true)
        val exo =
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource, extractors))
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .setSeekBackIncrementMs(10_000)
                .setSeekForwardIncrementMs(30_000)
                .build()
        exo.setPlaybackSpeed(app.prefs.speed)
        val player = BookPlayer(exo)
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    // No save as playback starts: the player may still be at an
                    // old place that the newer one from another device should
                    // replace (see startTicker).
                    if (isPlaying) {
                        startTicker()
                    } else {
                        stopTicker()
                        savePlace()
                    }
                }

                override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) savePlace()
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) savePlace(ended = true)
                }
            },
        )
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        session =
            MediaSession.Builder(this, player)
                .setSessionActivity(open)
                .setCallback(
                    object : MediaSession.Callback {
                        override fun onMediaButtonEvent(
                            session: MediaSession,
                            controllerInfo: MediaSession.ControllerInfo,
                            intent: Intent,
                        ): Boolean {
                            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
                            if (key.keyCode != KeyEvent.KEYCODE_HEADSETHOOK && key.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return false
                            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                                if (player.isPlaying) player.pause() else resumePlayback(player)
                            }
                            return true
                        }
                    },
                ).build()
        Sleep.attach(player)
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker =
            scope.launch {
                reconcile()
                while (isActive) {
                    delay(10_000)
                    savePlace()
                }
            }
    }

    /** Jumps to a newer place from another device before this one saves anything. */
    private suspend fun reconcile() {
        val player = session?.player ?: return
        val item = player.currentMediaItem ?: return
        val (bookId, pos, _) = bookPosition(item, player.currentPosition) ?: return
        val target = App.instance.repo.reconcileOnPlay(bookId, pos) ?: return
        val now = player.currentMediaItem ?: return
        if (now.mediaId.substringBefore('/') != bookId) return // the book changed meanwhile
        val (index, inFile) = timelineOf(player).locate(target)
        lastSaved = bookId to target
        player.seekTo(index, inFile)
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun savePlace(ended: Boolean = false) {
        val player = session?.player ?: return
        val item = player.currentMediaItem ?: return
        val (bookId, pos, total) = bookPosition(item, player.currentPosition) ?: return
        val finished = ended || (total > 0 && pos >= total - 1_000)
        val place = if (finished) total else pos
        if (lastSaved == bookId to place) return
        lastSaved = bookId to place
        scope.launch { App.instance.repo.savePlace(bookId, place, finished) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            savePlace()
            stopSelf()
        }
    }

    override fun onDestroy() {
        savePlace()
        Sleep.detach()
        session?.run {
            player.release()
            release()
        }
        session = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OFFSET = "offset_ms"
        const val EXTRA_TOTAL = "total_ms"
        const val EXTRA_FILE = "file_ms"

        /** (book id, position in the book, book length) for an item and a position in it. */
        fun bookPosition(item: MediaItem, inFileMs: Long): Triple<String, Long, Long>? {
            val bookId = item.mediaId.substringBefore('/', "").ifEmpty { return null }
            val extras = item.mediaMetadata.extras ?: return null
            val total = extras.getLong(EXTRA_TOTAL)
            // Held inside this file's length, like Timeline.bookPosition.
            val inFile = inFileMs.coerceIn(0, extras.getLong(EXTRA_FILE, Long.MAX_VALUE))
            val pos = (extras.getLong(EXTRA_OFFSET) + inFile).coerceAtMost(total)
            return Triple(bookId, pos, total)
        }

        /** The loaded book's files as a timeline, from the items' extras. */
        fun timelineOf(player: Player): Timeline =
            Timeline((0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata.extras?.getLong(EXTRA_FILE) ?: 0L })

        private fun resumePlayback(player: Player) {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }
}

/**
 * The player as the outside world sees it. Every skip is in book time, so it
 * crosses from one file to the next properly, and "next" and "previous" are
 * skips rather than jumps to the next file, which in a folder of MP3s could
 * be an hour ahead.
 */
@OptIn(UnstableApi::class)
private class BookPlayer(player: Player) : ForwardingPlayer(player) {
    private val extra =
        Player.Commands.Builder().addAll(
            COMMAND_SEEK_TO_NEXT,
            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            COMMAND_SEEK_TO_PREVIOUS,
            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            COMMAND_SEEK_FORWARD,
            COMMAND_SEEK_BACK,
        ).build()

    private fun loaded() = mediaItemCount > 0

    override fun getAvailableCommands(): Player.Commands =
        if (!loaded()) super.getAvailableCommands() else super.getAvailableCommands().buildUpon().addAll(extra).build()

    override fun isCommandAvailable(command: Int): Boolean = (loaded() && extra.contains(command)) || super.isCommandAvailable(command)

    override fun seekForward() = skip(seekForwardIncrement)

    override fun seekBack() = skip(-seekBackIncrement)

    override fun seekToNext() = skip(seekForwardIncrement)

    override fun seekToNextMediaItem() = skip(seekForwardIncrement)

    override fun seekToPrevious() = skip(-seekBackIncrement)

    override fun seekToPreviousMediaItem() = skip(-seekBackIncrement)

    private fun skip(deltaMs: Long) {
        val item = currentMediaItem ?: return
        val (_, pos, _) = PlaybackService.bookPosition(item, currentPosition) ?: return
        val (index, inFile) = PlaybackService.timelineOf(this).skip(pos, deltaMs)
        seekTo(index, inFile)
    }
}

/** The sleep timer. Lives with the service's player so it works with the app closed. */
object Sleep {
    private var player: Player? = null
    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** When the timer will pause (epoch ms), 0 for none, -1 for "end of chapter". */
    val endsAt = kotlinx.coroutines.flow.MutableStateFlow(0L)

    fun attach(p: Player) {
        player = p
    }

    fun detach() {
        cancel()
        player = null
    }

    fun minutes(min: Int) {
        cancel()
        val end = System.currentTimeMillis() + min * 60_000L
        endsAt.value = end
        job =
            scope.launch {
                while (isActive && System.currentTimeMillis() < end) delay(1_000)
                pauseNow()
            }
    }

    /** Pauses when the book reaches chapterEndMs (book time, via [position]). */
    fun atChapterEnd(chapterEndMs: Long, position: () -> Long?) {
        cancel()
        endsAt.value = -1
        job =
            scope.launch {
                while (isActive) {
                    val pos = position() ?: break
                    if (pos >= chapterEndMs - 300) break
                    delay(250)
                }
                pauseNow()
            }
    }

    private fun pauseNow() {
        player?.pause()
        endsAt.value = 0
        job = null
    }

    fun cancel() {
        job?.cancel()
        job = null
        endsAt.value = 0
    }
}
