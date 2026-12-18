// SPDX-License-Identifier: AGPL-3.0-or-later

// Package legacy brings accounts, places and bookmarks over from a Simple
// APB 0.6 database (SQLite). Passwords carry over (same argon2id format).
// Books are matched to the new library by folder, then by title and author.
// Everything is written through the same newest-wins merge as sync, so the
// import can be run again safely, for instance after a scan finds more
// books.
package legacy

import (
	"context"
	"database/sql"
	"fmt"
	"net/url"
	"path"
	"sort"
	"strings"

	_ "modernc.org/sqlite" // the "sqlite" driver

	"github.com/quip1/simple-apb/server/internal/store"
)

// Report says what the import did.
type Report struct {
	UsersCreated, UsersExisting int
	Places, Bookmarks           int
	Unmatched                   []string // old books with places but no match
}

func (r Report) String() string {
	var b strings.Builder
	fmt.Fprintf(&b, "Accounts created: %d (already here: %d)\n", r.UsersCreated, r.UsersExisting)
	fmt.Fprintf(&b, "Places brought over: %d\nBookmarks brought over: %d\n", r.Places, r.Bookmarks)
	if len(r.Unmatched) > 0 {
		fmt.Fprintf(&b, "Books not found in the new library (%d); scan, then run the import again:\n", len(r.Unmatched))
		for _, t := range r.Unmatched {
			fmt.Fprintf(&b, "  - %s\n", t)
		}
	}
	return b.String()
}

// audioFile tells a single-file book's path from a folder's.
var audioFile = map[string]bool{".m4b": true, ".mp3": true, ".m4a": true, ".flac": true, ".ogg": true, ".opus": true, ".aac": true, ".wav": true, ".wma": true, ".oga": true, ".mka": true}

func norm(s string) string { return strings.Join(strings.Fields(strings.ToLower(s)), " ") }

// Import reads the old database at oldPath (never writing to it).
func Import(ctx context.Context, oldPath string, st *store.Store) (Report, error) {
	var rep Report
	old, err := sql.Open("sqlite", "file:"+oldPath+"?mode=ro&_pragma="+url.QueryEscape("query_only(1)"))
	if err != nil {
		return rep, fmt.Errorf("open old database: %w", err)
	}
	defer old.Close()
	if err := old.PingContext(ctx); err != nil {
		return rep, fmt.Errorf("open old database: %w", err)
	}

	// Accounts.
	userMap := map[string]int64{}
	rows, err := old.QueryContext(ctx, `SELECT id, username, password_hash, role FROM users
		WHERE status IN ('active', 'restricted') AND password_hash IS NOT NULL`)
	if err != nil {
		return rep, fmt.Errorf("read old accounts (is this a Simple APB 0.6 database?): %w", err)
	}
	type oldUser struct{ id, name, hash, role string }
	var users []oldUser
	for rows.Next() {
		var u oldUser
		if err := rows.Scan(&u.id, &u.name, &u.hash, &u.role); err != nil {
			rows.Close()
			return rep, fmt.Errorf("read old account: %w", err)
		}
		users = append(users, u)
	}
	rows.Close()
	for _, u := range users {
		if existing, err := st.UserByName(ctx, u.name); err == nil {
			userMap[u.id] = existing.ID
			rep.UsersExisting++
			continue
		}
		nu, err := st.CreateUser(ctx, u.name, u.hash, u.role == "admin")
		if err != nil {
			return rep, fmt.Errorf("create %s: %w", u.name, err)
		}
		userMap[u.id] = nu.ID
		rep.UsersCreated++
	}

	// Books: old id -> new id.
	newBooks, err := st.ListBooks(ctx)
	if err != nil {
		return rep, err
	}
	byPath := map[string]string{}
	byDir := map[string][]string{}
	byTitle := map[string][]string{}
	for _, b := range newBooks {
		byPath[b.Path] = b.ID
		dir := b.Path
		if audioFile[strings.ToLower(path.Ext(b.Path))] {
			dir = path.Dir(b.Path)
		}
		byDir[dir] = append(byDir[dir], b.ID)
		byTitle[norm(b.Title)+"|"+norm(b.Author)] = append(byTitle[norm(b.Title)+"|"+norm(b.Author)], b.ID)
		byTitle[norm(b.Title)] = append(byTitle[norm(b.Title)], b.ID)
	}
	bookMap := map[string]string{}
	oldTitles := map[string]string{}
	brows, err := old.QueryContext(ctx, `SELECT b.id, b.folder_path, b.title,
		COALESCE((SELECT a.name FROM book_authors ba JOIN authors a ON a.id = ba.author_id
		          WHERE ba.book_id = b.id ORDER BY ba.position LIMIT 1), '')
		FROM books b`)
	if err != nil {
		return rep, fmt.Errorf("read old books: %w", err)
	}
	for brows.Next() {
		var id, folder, title, author string
		if err := brows.Scan(&id, &folder, &title, &author); err != nil {
			brows.Close()
			return rep, fmt.Errorf("read old book: %w", err)
		}
		oldTitles[id] = title
		folder = strings.Trim(folder, "/")
		switch {
		case byPath[folder] != "":
			bookMap[id] = byPath[folder]
		case len(byDir[folder]) == 1:
			bookMap[id] = byDir[folder][0]
		case len(byTitle[norm(title)+"|"+norm(author)]) == 1:
			bookMap[id] = byTitle[norm(title)+"|"+norm(author)][0]
		case author == "" && len(byTitle[norm(title)]) == 1:
			bookMap[id] = byTitle[norm(title)][0]
		}
	}
	brows.Close()

	// Places and bookmarks, per account.
	progress := map[int64][]store.Progress{}
	bookmarks := map[int64][]store.Bookmark{}
	unmatched := map[string]bool{}
	prows, err := old.QueryContext(ctx, `SELECT user_id, book_id, position_ms, finished_at IS NOT NULL, client_ts FROM progress`)
	if err != nil {
		return rep, fmt.Errorf("read old places: %w", err)
	}
	for prows.Next() {
		var uid, bid string
		var p store.Progress
		if err := prows.Scan(&uid, &bid, &p.PositionMS, &p.Finished, &p.UpdatedAt); err != nil {
			prows.Close()
			return rep, fmt.Errorf("read old place: %w", err)
		}
		nu, ok := userMap[uid]
		if !ok {
			continue
		}
		nb, ok := bookMap[bid]
		if !ok {
			unmatched[oldTitles[bid]] = true
			continue
		}
		p.BookID, p.Device = nb, "Simple APB 0.6"
		progress[nu] = append(progress[nu], p)
	}
	prows.Close()
	krows, err := old.QueryContext(ctx, `SELECT id, user_id, book_id, position_ms, COALESCE(note, ''),
		deleted_at IS NOT NULL, COALESCE(deleted_at, updated_at) FROM bookmarks`)
	if err != nil {
		return rep, fmt.Errorf("read old bookmarks: %w", err)
	}
	for krows.Next() {
		var uid, bid string
		var b store.Bookmark
		if err := krows.Scan(&b.ID, &uid, &bid, &b.PositionMS, &b.Note, &b.Deleted, &b.UpdatedAt); err != nil {
			krows.Close()
			return rep, fmt.Errorf("read old bookmark: %w", err)
		}
		nu, ok := userMap[uid]
		if !ok {
			continue
		}
		nb, ok := bookMap[bid]
		if !ok {
			if !b.Deleted {
				unmatched[oldTitles[bid]] = true
			}
			continue
		}
		b.BookID = nb
		bookmarks[nu] = append(bookmarks[nu], b)
	}
	krows.Close()

	for _, uid := range userMap {
		if len(progress[uid]) == 0 && len(bookmarks[uid]) == 0 {
			continue
		}
		if err := st.ApplySync(ctx, uid, progress[uid], bookmarks[uid]); err != nil {
			return rep, err
		}
		rep.Places += len(progress[uid])
		rep.Bookmarks += len(bookmarks[uid])
	}
	for t := range unmatched {
		rep.Unmatched = append(rep.Unmatched, t)
	}
	sort.Strings(rep.Unmatched)
	return rep, nil
}
