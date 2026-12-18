// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import kotlin.math.abs

/** The rules for not losing your place. Pure functions, unit-tested. */
object Resume {
    /** Differences smaller than this aren't worth a jump. */
    const val THRESHOLD_MS = 2_000L

    /**
     * Playback is starting with the player at [playerPosMs]. If the newest
     * known place for the book was made on another device (you listened
     * there since), returns where to jump; otherwise null. A place this
     * device made is already where the player is, give or take.
     */
    fun jumpTo(place: PlaceEntity?, playerPosMs: Long, myDevice: String): Long? =
        when {
            place == null || place.device == myDevice -> null
            place.finished -> null // finished elsewhere: don't throw this listen to the end
            abs(place.positionMs - playerPosMs) <= THRESHOLD_MS -> null
            else -> place.positionMs
        }

    /**
     * How far the server's clock is ahead of this phone's, from one request:
     * the server's time against the middle of the round trip. Null if the
     * round trip was too slow to say.
     */
    fun clockOffset(serverTime: Long, sentAt: Long, receivedAt: Long): Long? =
        if (serverTime <= 0 || receivedAt < sentAt || receivedAt - sentAt > 5_000) null else serverTime - (sentAt + receivedAt) / 2
}
