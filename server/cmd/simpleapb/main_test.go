// SPDX-License-Identifier: AGPL-3.0-or-later

package main

import (
	"context"
	"database/sql"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"testing"

	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/store"
	"github.com/quip1/simple-apb/server/internal/testaudio"
)

// A 0.6 server that updated itself to 0.7 starts with an empty database and
// the old one still mounted: accounts come over at once, places after the
// first scan.
func TestFirstStartImportsLegacy(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	lib := filepath.Join(dir, "library")
	testaudio.File(t, filepath.Join(lib, "Sanderson/Mistborn/01/1.mp3"), 2, nil, nil, false)

	oldPath := filepath.Join(dir, "config", "simpleapb.db")
	for _, d := range []string{"config", "data"} {
		if err := os.MkdirAll(filepath.Join(dir, d), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	old, err := sql.Open("sqlite", oldPath)
	if err != nil {
		t.Fatal(err)
	}
	hash, _ := auth.HashPassword("old-password")
	for _, q := range []string{
		`CREATE TABLE users (id TEXT PRIMARY KEY, username TEXT NOT NULL, password_hash TEXT, status TEXT NOT NULL, role TEXT NOT NULL)`,
		`CREATE TABLE books (id TEXT PRIMARY KEY, title TEXT NOT NULL, folder_path TEXT NOT NULL)`,
		`CREATE TABLE authors (id TEXT PRIMARY KEY, name TEXT NOT NULL)`,
		`CREATE TABLE book_authors (book_id TEXT, author_id TEXT, position INTEGER NOT NULL DEFAULT 0)`,
		`CREATE TABLE progress (id TEXT PRIMARY KEY, user_id TEXT, book_id TEXT, position_ms INTEGER, device_id TEXT, client_ts INTEGER, finished_at INTEGER)`,
		`CREATE TABLE bookmarks (id TEXT PRIMARY KEY, user_id TEXT, book_id TEXT, position_ms INTEGER, note TEXT, created_at INTEGER, updated_at INTEGER, deleted_at INTEGER)`,
		`INSERT INTO users VALUES ('u1', 'jacob', '` + hash + `', 'active', 'admin')`,
		`INSERT INTO books VALUES ('o1', 'The Final Empire', 'Sanderson/Mistborn/01')`,
		`INSERT INTO progress VALUES ('p1', 'u1', 'o1', 1000, 'd', 5000, NULL)`,
	} {
		if _, err := old.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	old.Close()

	st, err := store.Open(ctx, filepath.Join(dir, "data", "simpleapb.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	cfg := config{Library: lib, Data: filepath.Join(dir, "data"), LegacyDB: oldPath}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))

	if !legacyToImport(ctx, cfg, st, log) {
		t.Fatal("want an import on first start")
	}
	importLegacy(ctx, cfg, st, log)
	u, err := st.UserByName(ctx, "jacob")
	if err != nil || !auth.VerifyPassword(u.PasswordHash, "old-password") {
		t.Fatalf("account not imported: %v", err)
	}

	sc, err := newScanner(cfg, st, log)
	if err != nil {
		t.Fatal(err)
	}
	sc.Settle = 0 // the test's audio was written a moment ago
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	importLegacy(ctx, cfg, st, log)
	places, err := st.ListProgress(ctx, u.ID)
	if err != nil || len(places) != 1 || places[0].PositionMS != 1000 {
		t.Fatalf("places %+v %v", places, err)
	}

	if legacyToImport(ctx, cfg, st, log) {
		t.Fatal("a server with accounts must not import again")
	}
}

func TestChooseData(t *testing.T) {
	dir := t.TempDir()
	data, cfgDir := filepath.Join(dir, "data"), filepath.Join(dir, "config")
	legacy := filepath.Join(cfgDir, "simpleapb.db")
	if got := chooseData(data, legacy); got != data {
		t.Errorf("fresh install: %s", got)
	}
	_ = os.MkdirAll(cfgDir, 0o755)
	_ = os.WriteFile(legacy, nil, 0o644)
	if got := chooseData(data, legacy); got != filepath.Join(cfgDir, "simpleapb-0.7") {
		t.Errorf("0.6 layout: %s", got)
	}
	_ = os.MkdirAll(data, 0o755)
	_ = os.WriteFile(filepath.Join(data, "simpleapb.db"), nil, 0o644)
	if got := chooseData(data, legacy); got != data {
		t.Errorf("0.7 database present: %s", got)
	}
}
