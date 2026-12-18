// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"errors"
	"mime"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/quip1/simple-apb/server/internal/library"
	"github.com/quip1/simple-apb/server/internal/store"
)

// bookItem is a book in the library list, with the caller's place in it.
type bookItem struct {
	store.Book
	AuthorSort string          `json:"author_sort"`
	TitleSort  string          `json:"title_sort"`
	HasCover   bool            `json:"has_cover"`
	Status     string          `json:"status"` // not_started | in_progress | finished
	Progress   *store.Progress `json:"progress"`
}

func newBookItem(b store.Book, p *store.Progress) bookItem {
	it := bookItem{Book: b, AuthorSort: library.SortAuthor(b.Author), TitleSort: library.SortTitle(b.Title),
		HasCover: b.Cover != "", Progress: p, Status: statusOf(p)}
	it.Description = "" // only on the book's own page
	return it
}

func statusOf(p *store.Progress) string {
	switch {
	case p == nil:
		return "not_started"
	case p.Finished:
		return "finished"
	case p.PositionMS > 0:
		return "in_progress"
	default:
		return "not_started"
	}
}

func (s *Server) listBooks(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	mode := r.URL.Query().Get("sort")
	if mode == "" {
		mode = SortAuthor
	}
	if !validSort[mode] {
		writeError(w, http.StatusBadRequest, "bad_request", "sort must be one of author, series, title, added, recent, status")
		return
	}
	books, err := s.Store.ListBooks(ctx)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	progress, err := s.Store.ListProgress(ctx, callerFrom(ctx).user.ID)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	byBook := map[string]*store.Progress{}
	for i := range progress {
		byBook[progress[i].BookID] = &progress[i]
	}
	items := make([]bookItem, 0, len(books))
	for _, b := range books {
		items = append(items, newBookItem(b, byBook[b.ID]))
	}
	sortBooks(items, mode)
	writeJSON(w, http.StatusOK, map[string]any{"books": items, "server_time": store.NowMS()})
}

func (s *Server) findBook(w http.ResponseWriter, r *http.Request) (store.Book, bool) {
	b, err := s.Store.GetBook(r.Context(), r.PathValue("id"))
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "no such book")
		return b, false
	}
	if err != nil {
		s.internalError(w, r, err)
		return b, false
	}
	return b, true
}

func (s *Server) getBook(w http.ResponseWriter, r *http.Request) {
	b, ok := s.findBook(w, r)
	if !ok {
		return
	}
	var p *store.Progress
	all, err := s.Store.ListProgress(r.Context(), callerFrom(r.Context()).user.ID)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	for i := range all {
		if all[i].BookID == b.ID {
			p = &all[i]
		}
	}
	it := newBookItem(b, p)
	it.Description = b.Description
	writeJSON(w, http.StatusOK, map[string]any{"book": it, "missing": b.Missing})
}

// libraryFile resolves a path from the database inside the library folder,
// refusing anything that would step outside it.
func (s *Server) libraryFile(rel string) (string, bool) {
	clean := path.Clean("/" + rel)
	if clean == "/" || strings.Contains(rel, "\x00") {
		return "", false
	}
	return filepath.Join(s.Scanner.Root, filepath.FromSlash(clean)), true
}

func (s *Server) cover(w http.ResponseWriter, r *http.Request) {
	b, ok := s.findBook(w, r)
	if !ok {
		return
	}
	var file string
	switch {
	case strings.HasPrefix(b.Cover, "file:"):
		file, ok = s.libraryFile(strings.TrimPrefix(b.Cover, "file:"))
	case b.Cover == "cache":
		file, ok = s.Scanner.CoverPath(b.ID), true
	default:
		ok = false
	}
	if !ok {
		writeError(w, http.StatusNotFound, "not_found", "this book has no cover")
		return
	}
	w.Header().Set("Cache-Control", "private, max-age=86400")
	serveFile(w, r, file)
}

var audioTypes = map[string]string{
	".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".m4b": "audio/mp4", ".aac": "audio/aac",
	".ogg": "audio/ogg", ".oga": "audio/ogg", ".opus": "audio/ogg", ".flac": "audio/flac",
	".wav": "audio/wav", ".wma": "audio/x-ms-wma", ".mka": "audio/x-matroska",
}

// file streams one audio file of a book, with range requests so players
// can seek and resume a broken download.
func (s *Server) file(w http.ResponseWriter, r *http.Request) {
	b, ok := s.findBook(w, r)
	if !ok {
		return
	}
	idx, err := strconv.Atoi(r.PathValue("index"))
	if err != nil || idx < 0 || idx >= len(b.Files) {
		writeError(w, http.StatusNotFound, "not_found", "no such file")
		return
	}
	file, ok := s.libraryFile(b.Files[idx].Path)
	if !ok {
		writeError(w, http.StatusNotFound, "not_found", "no such file")
		return
	}
	if ct := audioTypes[strings.ToLower(path.Ext(file))]; ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	w.Header().Set("Cache-Control", "private, max-age=3600")
	serveFile(w, r, file)
}

func serveFile(w http.ResponseWriter, r *http.Request, file string) {
	f, err := os.Open(file)
	if err != nil {
		writeError(w, http.StatusNotFound, "not_found", "the file is not on the server right now")
		return
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil || fi.IsDir() {
		writeError(w, http.StatusNotFound, "not_found", "the file is not on the server right now")
		return
	}
	if w.Header().Get("Content-Type") == "" {
		if ct := mime.TypeByExtension(filepath.Ext(file)); ct != "" {
			w.Header().Set("Content-Type", ct)
		}
	}
	http.ServeContent(w, r, fi.Name(), fi.ModTime(), f)
}
