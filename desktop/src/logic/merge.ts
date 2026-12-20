// SPDX-License-Identifier: AGPL-3.0-or-later
import type { ApiBookmark, ApiProgress, Bookmark, Place } from "../types";

/**
 * The one sync rule, the same as the server's (server/internal/store/sync.go)
 * and the phone's (android/.../data/Merge.kt): for each place and bookmark,
 * the version with the newest updatedAt wins. Each function returns what to
 * store, or null to keep the local one as it is.
 */
export function mergePlace(local: Place | undefined, server: ApiProgress): Place | null {
  if (!local || server.updated_at > local.updatedAt) {
    return {
      bookId: server.book_id,
      positionMs: server.position_ms,
      finished: server.finished,
      updatedAt: server.updated_at,
      device: server.device ?? "",
      dirty: false,
    };
  }
  // The server has exactly what we sent: it's safe now.
  if (local.dirty && server.updated_at === local.updatedAt) return { ...local, dirty: false };
  return null;
}

export function mergeBookmark(local: Bookmark | undefined, server: ApiBookmark): Bookmark | null {
  if (!local || server.updated_at > local.updatedAt) {
    return {
      id: server.id,
      bookId: server.book_id,
      positionMs: server.position_ms,
      note: server.note ?? "",
      deleted: server.deleted,
      updatedAt: server.updated_at,
      dirty: false,
    };
  }
  if (local.dirty && server.updated_at === local.updatedAt) return { ...local, dirty: false };
  return null;
}
