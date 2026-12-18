// SPDX-License-Identifier: AGPL-3.0-or-later

package legacy

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"

	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/store"
)

// oldSchema is the part of the 0.6 schema the import reads.
const oldSchema = `
CREATE TABLE users (id TEXT PRIMARY KEY, username TEXT NOT NULL, password_hash TEXT, status TEXT NOT NULL, role TEXT NOT NULL);
CREATE TABLE books (id TEXT PRIMARY KEY, title TEXT NOT NULL, folder_path TEXT NOT NULL);
CREATE TABLE authors (id TEXT PRIMARY KEY, name TEXT NOT NULL);
CREATE TABLE book_authors (book_id TEXT, author_id TEXT, position INTEGER NOT NULL DEFAULT 0);
CREATE TABLE progress (id TEXT PRIMARY KEY, user_id TEXT, book_id TEXT, position_ms INTEGER, device_id TEXT,
  client_ts INTEGER, finished_at INTEGER);
CREATE TABLE bookmarks (id TEXT PRIMARY KEY, user_id TEXT, book_id TEXT, position_ms INTEGER, note TEXT,
  created_at INTEGER, updated_at INTEGER, deleted_at INTEGER);
`

func TestImport(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	oldPath := filepath.Join(dir, "old.db")
	old, err := sql.Open("sqlite", oldPath)
	if err != nil {
		t.Fatal(err)
	}
	hash, _ := auth.HashPassword("old-password")
	if _, err := old.Exec(oldSchema); err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{
		`INSERT INTO users VALUES ('u1', 'jacob', '` + hash + `', 'active', 'admin'),
		                          ('u2', 'gone', '` + hash + `', 'deleted', 'user')`,
		`INSERT INTO books VALUES ('o1', 'The Final Empire', 'Sanderson/Mistborn/01'),
		                          ('o2', 'The Martian', 'uploads/xyz'),
		                          ('o3', 'Not Here', 'nowhere')`,
		`INSERT INTO authors VALUES ('a1', 'Andy Weir')`,
		`INSERT INTO book_authors VALUES ('o2', 'a1', 0)`,
		`INSERT INTO progress VALUES ('p1', 'u1', 'o1', 1000, 'd', 5000, NULL),
		                             ('p2', 'u1', 'o2', 2000, 'd', 6000, 7000),
		                             ('p3', 'u1', 'o3', 3000, 'd', 6000, NULL),
		                             ('p4', 'u2', 'o1', 9, 'd', 9, NULL)`,
		`INSERT INTO bookmarks VALUES ('k1', 'u1', 'o1', 500, 'here', 1, 2, NULL),
		                              ('k2', 'u1', 'o1', 600, NULL, 1, 2, 3)`,
	} {
		if _, err := old.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	old.Close()

	st, err := store.Open(ctx, filepath.Join(dir, "new.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	for _, b := range []store.Book{
		{ID: "n1", Path: "Sanderson/Mistborn/01", Title: "The Final Empire", Author: "Brandon Sanderson"},
		{ID: "n2", Path: "Andy Weir/The Martian.m4b", Title: "The Martian", Author: "Andy Weir"},
	} {
		b.Signature, b.ContentKey, b.DurationMS = "s", b.ID, 1
		if err := st.SaveBook(ctx, b); err != nil {
			t.Fatal(err)
		}
	}

	for range 2 { // running it twice is safe
		rep, err := Import(ctx, oldPath, st)
		if err != nil {
			t.Fatal(err)
		}
		if rep.Places != 2 || rep.Bookmarks != 2 || len(rep.Unmatched) != 1 || rep.Unmatched[0] != "Not Here" {
			t.Fatalf("report: %+v", rep)
		}
	}
	u, err := st.UserByName(ctx, "jacob")
	if err != nil || !u.IsAdmin || !auth.VerifyPassword(u.PasswordHash, "old-password") {
		t.Fatalf("account not carried over: %+v %v", u, err)
	}
	if _, err := st.UserByName(ctx, "gone"); err == nil {
		t.Fatal("deleted account imported")
	}
	ps, _ := st.ListProgress(ctx, u.ID)
	got := map[string]store.Progress{}
	for _, p := range ps {
		got[p.BookID] = p
	}
	if got["n1"].PositionMS != 1000 || got["n2"].PositionMS != 2000 || !got["n2"].Finished || got["n1"].UpdatedAt != 5000 {
		t.Fatalf("places: %+v", ps)
	}
	bs, _ := st.ListBookmarks(ctx, u.ID)
	if len(bs) != 2 || bs[0].Note != "here" || bs[0].Deleted || !bs[1].Deleted {
		t.Fatalf("bookmarks: %+v", bs)
	}
}
