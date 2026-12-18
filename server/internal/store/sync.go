// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"database/sql"
	"fmt"
)

// Progress is where a user is in a book.
type Progress struct {
	BookID     string `json:"book_id"`
	PositionMS int64  `json:"position_ms"`
	Finished   bool   `json:"finished"`
	UpdatedAt  int64  `json:"updated_at"`
	Device     string `json:"device"`
}

// Bookmark is a saved spot in a book. Deleted bookmarks are kept as
// tombstones so every device hears about the deletion.
type Bookmark struct {
	ID         string `json:"id"`
	BookID     string `json:"book_id"`
	PositionMS int64  `json:"position_ms"`
	Note       string `json:"note"`
	Deleted    bool   `json:"deleted"`
	UpdatedAt  int64  `json:"updated_at"`
}

// ApplySync merges a device's changes, keeping the newest version of each
// place and bookmark (by updated_at; on a tie the server's copy stays).
// Applying the same changes twice, late, or in any order gives the same
// result, which is what makes offline sync safe.
func (s *Store) ApplySync(ctx context.Context, userID int64, progress []Progress, bookmarks []Bookmark) error {
	return s.tx(ctx, func(tx *sql.Tx) error {
		for _, p := range progress {
			_, err := tx.ExecContext(ctx, `INSERT INTO progress (user_id, book_id, position_ms, finished, updated_at, device)
				VALUES (?, ?, ?, ?, ?, ?)
				ON CONFLICT (user_id, book_id) DO UPDATE SET position_ms = excluded.position_ms,
					finished = excluded.finished, updated_at = excluded.updated_at, device = excluded.device
				WHERE excluded.updated_at > progress.updated_at`,
				userID, p.BookID, p.PositionMS, p.Finished, p.UpdatedAt, truncate(p.Device, 100))
			if err != nil {
				return fmt.Errorf("apply progress: %w", err)
			}
		}
		for _, b := range bookmarks {
			_, err := tx.ExecContext(ctx, `INSERT INTO bookmarks (user_id, id, book_id, position_ms, note, deleted, updated_at)
				VALUES (?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT (user_id, id) DO UPDATE SET book_id = excluded.book_id, position_ms = excluded.position_ms,
					note = excluded.note, deleted = excluded.deleted, updated_at = excluded.updated_at
				WHERE excluded.updated_at > bookmarks.updated_at`,
				userID, b.ID, b.BookID, b.PositionMS, truncate(b.Note, 1000), b.Deleted, b.UpdatedAt)
			if err != nil {
				return fmt.Errorf("apply bookmark: %w", err)
			}
		}
		return nil
	})
}

// ListProgress returns every place the user has.
func (s *Store) ListProgress(ctx context.Context, userID int64) ([]Progress, error) {
	rows, err := s.r.QueryContext(ctx,
		"SELECT book_id, position_ms, finished, updated_at, device FROM progress WHERE user_id = ?", userID)
	if err != nil {
		return nil, fmt.Errorf("list progress: %w", err)
	}
	defer rows.Close()
	out := []Progress{}
	for rows.Next() {
		var p Progress
		if err := rows.Scan(&p.BookID, &p.PositionMS, &p.Finished, &p.UpdatedAt, &p.Device); err != nil {
			return nil, fmt.Errorf("scan progress: %w", err)
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// ListBookmarks returns every bookmark the user has, tombstones included.
func (s *Store) ListBookmarks(ctx context.Context, userID int64) ([]Bookmark, error) {
	rows, err := s.r.QueryContext(ctx,
		"SELECT id, book_id, position_ms, note, deleted, updated_at FROM bookmarks WHERE user_id = ? ORDER BY book_id, position_ms", userID)
	if err != nil {
		return nil, fmt.Errorf("list bookmarks: %w", err)
	}
	defer rows.Close()
	out := []Bookmark{}
	for rows.Next() {
		var b Bookmark
		if err := rows.Scan(&b.ID, &b.BookID, &b.PositionMS, &b.Note, &b.Deleted, &b.UpdatedAt); err != nil {
			return nil, fmt.Errorf("scan bookmark: %w", err)
		}
		out = append(out, b)
	}
	return out, rows.Err()
}

// PruneTombstones forgets bookmark deletions older than before (Unix ms).
// A device offline for longer than that may bring a deleted bookmark back,
// which is the harmless direction to fail in.
func (s *Store) PruneTombstones(ctx context.Context, before int64) error {
	if _, err := s.w.ExecContext(ctx, "DELETE FROM bookmarks WHERE deleted = 1 AND updated_at < ?", before); err != nil {
		return fmt.Errorf("prune tombstones: %w", err)
	}
	return nil
}
