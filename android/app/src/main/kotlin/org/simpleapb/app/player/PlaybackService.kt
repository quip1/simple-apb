// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
import org.simpleapb.app.ui.MainActivity

/**
 * Plays books. One ExoPlayer, one media session (notification, lock screen,
 * headset and Bluetooth buttons). Each media item is one file of the book;
 * its mediaId is "bookId/index" and its extras carry the file's offset in the
 * book, so the service can always work out the book position by itself.
 *
 * It saves the place every 10 seconds while playing, and on pause, seek and
 * stop, but only when the position has actually moved.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var ticker: Job? = null
    private var lastSaved: Pair<String, Long>? = null

    override fun onCreate() {
        super.onCreate()
        val app = App.instance
        val dataSource = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(app.http))
        val player =
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .setSeekBackIncrementMs(10_000)
                .setSeekForwardIncrementMs(30_000)
                .build()
        player.setPlaybackSpeed(app.prefs.speed)
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) startTicker() else stopTicker()
                    savePlace()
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
        session = MediaSession.Builder(this, player).setSessionActivity(open).build()
        Sleep.attach(player)
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker =
            scope.launch {
                while (isActive) {
                    delay(10_000)
                    savePlace()
                }
            }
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

        /** (book id, position in the book, book length) for an item and a position in it. */
        fun bookPosition(item: MediaItem, inFileMs: Long): Triple<String, Long, Long>? {
            val bookId = item.mediaId.substringBefore('/', "").ifEmpty { return null }
            val extras = item.mediaMetadata.extras ?: return null
            val total = extras.getLong(EXTRA_TOTAL)
            val pos = (extras.getLong(EXTRA_OFFSET) + inFileMs.coerceAtLeast(0)).coerceAtMost(total)
            return Triple(bookId, pos, total)
        }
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
