// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

/**
 * The one sync rule, the same as the server's: for each place and bookmark,
 * the version with the newest updatedAt wins. Each function returns what to
 * store locally, or null to keep the local row as it is.
 */
object Merge {
    fun place(local: PlaceEntity?, server: ApiProgress): PlaceEntity? =
        when {
            local == null || server.updatedAt > local.updatedAt ->
                PlaceEntity(server.bookId, server.positionMs, server.finished, server.updatedAt, server.device, dirty = false)
            // The server has exactly what we sent: it's safe now.
            local.dirty && server.updatedAt == local.updatedAt -> local.copy(dirty = false)
            else -> null
        }

    fun bookmark(local: BookmarkEntity?, server: ApiBookmark): BookmarkEntity? =
        when {
            local == null || server.updatedAt > local.updatedAt ->
                BookmarkEntity(server.id, server.bookId, server.positionMs, server.note, server.deleted, server.updatedAt, dirty = false)
            local.dirty && server.updatedAt == local.updatedAt -> local.copy(dirty = false)
            else -> null
        }
}
