// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"database/sql"
	"fmt"
)

// migrations are applied in order; PRAGMA user_version records how many ran.
// Never edit one that has shipped: add a new one.
var migrations = []string{
	// 1: the whole schema.
	`
CREATE TABLE users (
    id            INTEGER PRIMARY KEY,
    username      TEXT    NOT NULL UNIQUE COLLATE NOCASE,
    password_hash TEXT    NOT NULL,
    is_admin      INTEGER NOT NULL DEFAULT 0,
    created_at    INTEGER NOT NULL
);

CREATE TABLE sessions (
    token_hash   TEXT    PRIMARY KEY,
    user_id      INTEGER NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    device       TEXT    NOT NULL DEFAULT '',
    created_at   INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL
);
CREATE INDEX sessions_user ON sessions (user_id);

-- One row per book. A book keeps its id for life, even if its folder moves
-- (the scanner matches it by content) or disappears (missing = 1), so
-- places and bookmarks are never orphaned.
CREATE TABLE books (
    id                  TEXT    PRIMARY KEY,
    path                TEXT    NOT NULL UNIQUE,   -- relative to the library, '/'-separated
    title               TEXT    NOT NULL,
    author              TEXT    NOT NULL DEFAULT '',
    narrator            TEXT    NOT NULL DEFAULT '',
    series              TEXT    NOT NULL DEFAULT '',
    series_index        REAL,
    year                INTEGER,
    description         TEXT    NOT NULL DEFAULT '',
    duration_ms         INTEGER NOT NULL,
    size_bytes          INTEGER NOT NULL,
    signature           TEXT    NOT NULL,          -- changes when any file changes
    content_key         TEXT    NOT NULL,          -- same wherever the folder lives
    cover               TEXT    NOT NULL DEFAULT '',  -- '' | 'file:<rel path>' | 'cache'
    metadata_checked_at INTEGER,
    missing             INTEGER NOT NULL DEFAULT 0,
    added_at            INTEGER NOT NULL,
    updated_at          INTEGER NOT NULL
);
CREATE INDEX books_content_key ON books (content_key);

CREATE TABLE book_files (
    book_id     TEXT    NOT NULL REFERENCES books (id) ON DELETE CASCADE,
    idx         INTEGER NOT NULL,
    path        TEXT    NOT NULL,
    duration_ms INTEGER NOT NULL,
    size_bytes  INTEGER NOT NULL,
    PRIMARY KEY (book_id, idx)
);

CREATE TABLE chapters (
    book_id  TEXT    NOT NULL REFERENCES books (id) ON DELETE CASCADE,
    idx      INTEGER NOT NULL,
    title    TEXT    NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms   INTEGER NOT NULL,
    PRIMARY KEY (book_id, idx)
);

-- Where each user is in each book. updated_at is when the device moved
-- there (never later than the server clock); the newest wins.
CREATE TABLE progress (
    user_id     INTEGER NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    book_id     TEXT    NOT NULL,
    position_ms INTEGER NOT NULL,
    finished    INTEGER NOT NULL DEFAULT 0,
    updated_at  INTEGER NOT NULL,
    device      TEXT    NOT NULL DEFAULT '',
    PRIMARY KEY (user_id, book_id)
);

-- Bookmarks have ids made by the device, so creating one twice is
-- harmless; deleted = 1 is a tombstone so other devices learn of it.
CREATE TABLE bookmarks (
    user_id     INTEGER NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    id          TEXT    NOT NULL,
    book_id     TEXT    NOT NULL,
    position_ms INTEGER NOT NULL,
    note        TEXT    NOT NULL DEFAULT '',
    deleted     INTEGER NOT NULL DEFAULT 0,
    updated_at  INTEGER NOT NULL,
    PRIMARY KEY (user_id, id)
);
`,
}

func migrate(ctx context.Context, db *sql.DB) error {
	var version int
	if err := db.QueryRowContext(ctx, "PRAGMA user_version").Scan(&version); err != nil {
		return fmt.Errorf("read schema version: %w", err)
	}
	if version > len(migrations) {
		return fmt.Errorf("database schema %d is newer than this server (%d): run a newer server", version, len(migrations))
	}
	for i := version; i < len(migrations); i++ {
		tx, err := db.BeginTx(ctx, nil)
		if err != nil {
			return fmt.Errorf("begin migration %d: %w", i+1, err)
		}
		if _, err := tx.ExecContext(ctx, migrations[i]); err != nil {
			_ = tx.Rollback()
			return fmt.Errorf("migration %d: %w", i+1, err)
		}
		if _, err := tx.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version = %d", i+1)); err != nil {
			_ = tx.Rollback()
			return fmt.Errorf("record migration %d: %w", i+1, err)
		}
		if err := tx.Commit(); err != nil {
			return fmt.Errorf("commit migration %d: %w", i+1, err)
		}
	}
	return nil
}
