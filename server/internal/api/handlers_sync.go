// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"fmt"
	"net/http"

	"github.com/quip1/simple-apb/server/internal/store"
)

type syncReq struct {
	Device    string           `json:"device"`
	Progress  []store.Progress `json:"progress"`
	Bookmarks []store.Bookmark `json:"bookmarks"`
}

// sync is the one way places and bookmarks reach the server. The device
// sends whatever changed since it last heard back (sending more is fine),
// the server keeps the newest version of each, and replies with all of the
// caller's places and bookmarks. The device then keeps the newest of its
// own and the server's.
func (s *Server) sync(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	c := callerFrom(ctx)
	var req syncReq
	if !readJSON(w, r, 8<<20, &req) {
		return
	}
	if len(req.Progress) > 20000 || len(req.Bookmarks) > 20000 {
		writeError(w, http.StatusRequestEntityTooLarge, "too_large", "send at most 20000 places and 20000 bookmarks at a time")
		return
	}
	now := store.NowMS()
	for i := range req.Progress {
		p := &req.Progress[i]
		if err := checkItem(p.BookID, p.PositionMS, p.UpdatedAt); err != nil {
			writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("progress[%d]: %v", i, err))
			return
		}
		// A device whose clock runs fast must not win every argument
		// forever: nothing is newer than now.
		p.UpdatedAt = min(p.UpdatedAt, now)
		if p.Device == "" {
			p.Device = req.Device
		}
	}
	for i := range req.Bookmarks {
		b := &req.Bookmarks[i]
		if err := checkItem(b.BookID, b.PositionMS, b.UpdatedAt); err != nil {
			writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("bookmarks[%d]: %v", i, err))
			return
		}
		if b.ID == "" || len(b.ID) > 64 {
			writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("bookmarks[%d]: id must be 1 to 64 characters", i))
			return
		}
		b.UpdatedAt = min(b.UpdatedAt, now)
	}
	if err := s.Store.ApplySync(ctx, c.user.ID, req.Progress, req.Bookmarks); err != nil {
		s.internalError(w, r, err)
		return
	}
	progress, err := s.Store.ListProgress(ctx, c.user.ID)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	bookmarks, err := s.Store.ListBookmarks(ctx, c.user.ID)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"progress": progress, "bookmarks": bookmarks, "server_time": now})
}

func checkItem(bookID string, pos, updated int64) error {
	switch {
	case bookID == "" || len(bookID) > 64:
		return fmt.Errorf("book_id must be 1 to 64 characters")
	case pos < 0:
		return fmt.Errorf("position_ms must not be negative")
	case updated <= 0:
		return fmt.Errorf("updated_at must be a Unix time in milliseconds")
	}
	return nil
}
