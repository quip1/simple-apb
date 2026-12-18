// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/library"
	"github.com/quip1/simple-apb/server/internal/store"
	"github.com/quip1/simple-apb/server/internal/testaudio"
)

type env struct {
	t   *testing.T
	srv *httptest.Server
	st  *store.Store
}

func newEnv(t *testing.T) *env {
	t.Helper()
	testaudio.Need(t)
	ctx := context.Background()
	root := t.TempDir()
	testaudio.File(t, filepath.Join(root, "Brandon Sanderson/Mistborn/02 - The Well of Ascension/1.mp3"), 2, nil, nil, false)
	testaudio.File(t, filepath.Join(root, "Brandon Sanderson/Mistborn/01 - The Final Empire/1.mp3"), 2, nil, nil, false)
	testaudio.File(t, filepath.Join(root, "Brandon Sanderson/Elantris/1.mp3"), 2, nil, nil, false)
	testaudio.File(t, filepath.Join(root, "Andy Weir/The Martian/1.mp3"), 2, nil, nil, false)
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "db.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	ffprobe, _ := exec.LookPath("ffprobe")
	ffmpeg, _ := exec.LookPath("ffmpeg")
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	sc := &library.Scanner{Store: st, Root: root, CoverDir: t.TempDir(), FFprobe: ffprobe, FFmpeg: ffmpeg, Log: log, Workers: 2}
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	for _, u := range []struct {
		name  string
		admin bool
	}{{"admin", true}, {"alice", false}, {"bob", false}} {
		h, _ := auth.HashPassword("password-" + u.name)
		if _, err := st.CreateUser(ctx, u.name, h, u.admin); err != nil {
			t.Fatal(err)
		}
	}
	s := &Server{Store: st, Scanner: sc, Limiter: auth.NewLimiter(5, time.Minute), Log: log, Version: "test",
		ScanNow: func() error { go sc.Scan(context.Background()); return nil }}
	srv := httptest.NewServer(s.Handler())
	t.Cleanup(srv.Close)
	return &env{t: t, srv: srv, st: st}
}

// do sends a request and decodes a JSON reply into out (if not nil).
func (e *env) do(method, path, token string, body, out any) int {
	e.t.Helper()
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, e.srv.URL+path, rd)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(resp.Body)
	if out != nil && len(data) > 0 {
		if err := json.Unmarshal(data, out); err != nil {
			e.t.Fatalf("%s %s: decode %q: %v", method, path, data, err)
		}
	}
	return resp.StatusCode
}

func (e *env) login(name string) string {
	e.t.Helper()
	var out struct{ Token string }
	if code := e.do("POST", "/api/login", "", map[string]string{"username": name, "password": "password-" + name, "device": "test"}, &out); code != 200 {
		e.t.Fatalf("login %s: %d", name, code)
	}
	return out.Token
}

type listResp struct {
	Books []struct {
		ID          string
		Title       string
		Author      string
		Series      string
		SeriesIndex *float64 `json:"series_index"`
		Status      string
		Progress    *store.Progress
	}
}

func titles(l listResp) []string {
	var out []string
	for _, b := range l.Books {
		out = append(out, b.Title)
	}
	return out
}

func TestAuth(t *testing.T) {
	e := newEnv(t)
	if code := e.do("GET", "/api/books", "", nil, nil); code != 401 {
		t.Fatalf("no token: %d", code)
	}
	if code := e.do("GET", "/api/books", "nonsense", nil, nil); code != 401 {
		t.Fatalf("bad token: %d", code)
	}
	var errResp struct{ Error apiError }
	if code := e.do("POST", "/api/login", "", map[string]string{"username": "alice", "password": "wrong"}, &errResp); code != 401 || errResp.Error.Code != "invalid_credentials" {
		t.Fatalf("wrong password: %d %+v", code, errResp)
	}
	if code := e.do("POST", "/api/login", "", map[string]string{"username": "nobody", "password": "x"}, nil); code != 401 {
		t.Fatalf("unknown user: %d", code)
	}
	// Usernames ignore case.
	if code := e.do("POST", "/api/login", "", map[string]string{"username": " ALICE ", "password": "password-alice"}, nil); code != 200 {
		t.Fatalf("case-insensitive username: %d", code)
	}
}

func TestRateLimit(t *testing.T) {
	e := newEnv(t)
	for range 5 {
		e.do("POST", "/api/login", "", map[string]string{"username": "bob", "password": "wrong"}, nil)
	}
	if code := e.do("POST", "/api/login", "", map[string]string{"username": "bob", "password": "password-bob"}, nil); code != 429 {
		t.Fatalf("not rate limited: %d", code)
	}
	// Another account isn't affected.
	e.login("alice")
}

func TestLibrarySorting(t *testing.T) {
	e := newEnv(t)
	tok := e.login("alice")
	var l listResp
	if code := e.do("GET", "/api/books", tok, nil, &l); code != 200 {
		t.Fatal(code)
	}
	want := []string{"Elantris", "The Final Empire", "The Well of Ascension", "The Martian"}
	if fmt.Sprint(titles(l)) != fmt.Sprint(want) {
		t.Fatalf("author order: %v", titles(l))
	}
	e.do("GET", "/api/books?sort=series", tok, nil, &l)
	if got := titles(l); got[0] != "The Final Empire" || got[1] != "The Well of Ascension" {
		t.Fatalf("series order: %v", got)
	}
	e.do("GET", "/api/books?sort=title", tok, nil, &l)
	if got := titles(l); got[0] != "Elantris" || got[1] != "The Final Empire" || got[2] != "The Martian" {
		t.Fatalf("title order: %v", got)
	}
	if code := e.do("GET", "/api/books?sort=nope", tok, nil, nil); code != 400 {
		t.Fatalf("bad sort: %d", code)
	}

	// Status: listening to one book moves it first; finishing one moves it last.
	ids := map[string]string{}
	for _, b := range l.Books {
		ids[b.Title] = b.ID
	}
	now := time.Now().UnixMilli()
	e.do("POST", "/api/sync", tok, syncReq{Progress: []store.Progress{
		{BookID: ids["The Martian"], PositionMS: 500, UpdatedAt: now - 1000},
		{BookID: ids["Elantris"], PositionMS: 100, Finished: true, UpdatedAt: now - 500},
	}}, nil)
	e.do("GET", "/api/books?sort=status", tok, nil, &l)
	got := titles(l)
	if got[0] != "The Martian" || got[3] != "Elantris" || l.Books[0].Status != "in_progress" || l.Books[3].Status != "finished" {
		t.Fatalf("status order: %v", got)
	}
	// Bob's library shows none of Alice's places.
	e.do("GET", "/api/books?sort=status", e.login("bob"), nil, &l)
	for _, b := range l.Books {
		if b.Progress != nil {
			t.Fatal("bob sees alice's progress")
		}
	}
}

func TestBookAndStreaming(t *testing.T) {
	e := newEnv(t)
	tok := e.login("alice")
	var l listResp
	e.do("GET", "/api/books", tok, nil, &l)
	id := l.Books[0].ID
	var detail struct {
		Book struct {
			Files    []store.File
			Chapters []store.Chapter
		}
	}
	if code := e.do("GET", "/api/books/"+id, tok, nil, &detail); code != 200 || len(detail.Book.Files) != 1 || len(detail.Book.Chapters) != 1 {
		t.Fatalf("detail: %d %+v", code, detail)
	}
	req, _ := http.NewRequest("GET", e.srv.URL+"/api/books/"+id+"/files/0", nil)
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set("Range", "bytes=10-19")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 206 || len(body) != 10 || resp.Header.Get("Content-Type") != "audio/mpeg" {
		t.Fatalf("range: %d %d %s", resp.StatusCode, len(body), resp.Header.Get("Content-Type"))
	}
	if code := e.do("GET", "/api/books/"+id+"/files/5", tok, nil, nil); code != 404 {
		t.Fatalf("bad index: %d", code)
	}
	if code := e.do("GET", "/api/books/nope", tok, nil, nil); code != 404 {
		t.Fatalf("bad id: %d", code)
	}
	if code := e.do("GET", "/api/books/"+id+"/cover", tok, nil, nil); code != 404 {
		t.Fatalf("no cover: %d", code)
	}
}

type syncResp struct {
	Progress  []store.Progress
	Bookmarks []store.Bookmark
}

func TestSyncNewestWins(t *testing.T) {
	e := newEnv(t)
	phone, tablet := e.login("alice"), e.login("alice")
	now := time.Now().UnixMilli()
	var r syncResp

	// The phone listens to minute 10.
	e.do("POST", "/api/sync", phone, syncReq{Device: "phone", Progress: []store.Progress{{BookID: "b1", PositionMS: 600_000, UpdatedAt: now - 60_000}}}, &r)
	// The tablet was offline and sends an older place later: it loses.
	e.do("POST", "/api/sync", tablet, syncReq{Device: "tablet", Progress: []store.Progress{{BookID: "b1", PositionMS: 60_000, UpdatedAt: now - 120_000}}}, &r)
	if len(r.Progress) != 1 || r.Progress[0].PositionMS != 600_000 || r.Progress[0].Device != "phone" {
		t.Fatalf("older place won: %+v", r.Progress)
	}
	// The same send again changes nothing.
	e.do("POST", "/api/sync", tablet, syncReq{Device: "tablet", Progress: []store.Progress{{BookID: "b1", PositionMS: 60_000, UpdatedAt: now - 120_000}}}, &r)
	if r.Progress[0].PositionMS != 600_000 {
		t.Fatal("resend changed the place")
	}
	// A newer place wins, even going backwards (a deliberate rewind).
	e.do("POST", "/api/sync", tablet, syncReq{Device: "tablet", Progress: []store.Progress{{BookID: "b1", PositionMS: 30_000, UpdatedAt: now - 1000}}}, &r)
	if r.Progress[0].PositionMS != 30_000 {
		t.Fatal("newer place lost")
	}
	// A clock far in the future is pulled back to now, so it can't win forever.
	e.do("POST", "/api/sync", phone, syncReq{Device: "phone", Progress: []store.Progress{{BookID: "b1", PositionMS: 1, UpdatedAt: now + 24*3600_000}}}, &r)
	if r.Progress[0].UpdatedAt > time.Now().UnixMilli() {
		t.Fatal("future timestamp kept")
	}
	time.Sleep(5 * time.Millisecond)
	e.do("POST", "/api/sync", tablet, syncReq{Device: "tablet", Progress: []store.Progress{{BookID: "b1", PositionMS: 2, UpdatedAt: time.Now().UnixMilli()}}}, &r)
	if r.Progress[0].PositionMS != 2 {
		t.Fatal("a fast clock blocked later places")
	}

	// Bookmarks: create, edit, delete, and a stale edit can't resurrect it.
	e.do("POST", "/api/sync", phone, syncReq{Bookmarks: []store.Bookmark{{ID: "m1", BookID: "b1", PositionMS: 5, Note: "a", UpdatedAt: now - 3000}}}, &r)
	e.do("POST", "/api/sync", tablet, syncReq{Bookmarks: []store.Bookmark{{ID: "m1", BookID: "b1", PositionMS: 5, Deleted: true, UpdatedAt: now - 2000}}}, &r)
	e.do("POST", "/api/sync", phone, syncReq{Bookmarks: []store.Bookmark{{ID: "m1", BookID: "b1", PositionMS: 5, Note: "stale edit", UpdatedAt: now - 2500}}}, &r)
	if len(r.Bookmarks) != 1 || !r.Bookmarks[0].Deleted {
		t.Fatalf("bookmark: %+v", r.Bookmarks)
	}

	// Another account sees none of it.
	e.do("POST", "/api/sync", e.login("bob"), syncReq{}, &r)
	if len(r.Progress) != 0 || len(r.Bookmarks) != 0 {
		t.Fatal("bob sees alice's data")
	}

	// Bad input is refused whole.
	if code := e.do("POST", "/api/sync", phone, syncReq{Progress: []store.Progress{{BookID: "", UpdatedAt: now}}}, nil); code != 400 {
		t.Fatalf("empty book id: %d", code)
	}
	if code := e.do("POST", "/api/sync", phone, syncReq{Progress: []store.Progress{{BookID: "b", PositionMS: -1, UpdatedAt: now}}}, nil); code != 400 {
		t.Fatalf("negative position: %d", code)
	}
}

func TestPasswordChangeSignsOutOthers(t *testing.T) {
	e := newEnv(t)
	a, b := e.login("alice"), e.login("alice")
	if code := e.do("PUT", "/api/me/password", a, passwordReq{Current: "wrong", New: "new-password"}, nil); code != 403 {
		t.Fatalf("wrong current: %d", code)
	}
	if code := e.do("PUT", "/api/me/password", a, passwordReq{Current: "password-alice", New: "short"}, nil); code != 400 {
		t.Fatalf("weak: %d", code)
	}
	if code := e.do("PUT", "/api/me/password", a, passwordReq{Current: "password-alice", New: "new-password"}, nil); code != 204 {
		t.Fatalf("change: %d", code)
	}
	if code := e.do("GET", "/api/me", a, nil, nil); code != 200 {
		t.Fatal("this device was signed out")
	}
	if code := e.do("GET", "/api/me", b, nil, nil); code != 401 {
		t.Fatal("other device still signed in")
	}
	if code := e.do("POST", "/api/logout", a, nil, nil); code != 204 {
		t.Fatal("logout")
	}
	if code := e.do("GET", "/api/me", a, nil, nil); code != 401 {
		t.Fatal("still signed in after logout")
	}
}

func TestAdmin(t *testing.T) {
	e := newEnv(t)
	user, admin := e.login("alice"), e.login("admin")
	if code := e.do("GET", "/api/admin/users", user, nil, nil); code != 403 {
		t.Fatalf("user reached admin: %d", code)
	}
	var created struct{ User store.User }
	if code := e.do("POST", "/api/admin/users", admin, createUserReq{Username: "carol", Password: "password-carol"}, &created); code != 201 {
		t.Fatalf("create: %d", code)
	}
	if code := e.do("POST", "/api/admin/users", admin, createUserReq{Username: "Carol", Password: "password-carol"}, nil); code != 409 {
		t.Fatalf("duplicate: %d", code)
	}
	e.login("carol")
	if code := e.do("PUT", fmt.Sprintf("/api/admin/users/%d/password", created.User.ID), admin, map[string]string{"password": "brand-new-pw"}, nil); code != 204 {
		t.Fatalf("reset: %d", code)
	}
	if code := e.do("DELETE", fmt.Sprintf("/api/admin/users/%d", created.User.ID), admin, nil, nil); code != 204 {
		t.Fatalf("delete: %d", code)
	}
	var users struct{ Users []store.User }
	e.do("GET", "/api/admin/users", admin, nil, &users)
	var adminID int64
	for _, u := range users.Users {
		if u.IsAdmin {
			adminID = u.ID
		}
	}
	if code := e.do("DELETE", fmt.Sprintf("/api/admin/users/%d", adminID), admin, nil, nil); code != 409 {
		t.Fatalf("deleted the last admin: %d", code)
	}
	var st library.Status
	if code := e.do("GET", "/api/admin/scan", admin, nil, &st); code != 200 || st.Books != 4 {
		t.Fatalf("scan status: %d %+v", code, st)
	}
}

func TestUnknownEndpointAndPanics(t *testing.T) {
	e := newEnv(t)
	var errResp struct{ Error apiError }
	if code := e.do("GET", "/api/nope", "", nil, &errResp); code != 404 || errResp.Error.Code != "not_found" {
		t.Fatalf("%d %+v", code, errResp)
	}
	s := &Server{Log: slog.New(slog.NewTextHandler(io.Discard, nil))}
	h := s.recoverAndLog(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { panic("boom") }))
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
	if rec.Code != 500 {
		t.Fatalf("panic gave %d", rec.Code)
	}
}
