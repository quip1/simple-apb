// SPDX-License-Identifier: AGPL-3.0-or-later

// Package library turns a folder of audiobooks into books in the database.
//
// Rules, in the order they apply:
//   - Every .m4b file is a book. Other audio files in one folder are one book
//     together, played in natural name order. Audio files at the top of the
//     library are each a book.
//   - Titles, authors, series and the rest come from the files' tags first,
//     then from folder names (Author/Series/03 - Title), then from an online
//     lookup that only fills what is still empty.
//   - A book keeps its id for life: if its folder moves, the scanner matches
//     it by its files' names and sizes; if it disappears, it's marked missing
//     (not deleted), so places and bookmarks wait for it to come back.
//   - A book whose files changed in the last minute is left for the next
//     scan, so a half-copied folder is never read.
//   - If the library looks empty (an unmounted disk, say), nothing is marked
//     missing.
package library

import (
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/quip1/simple-apb/server/internal/fsutil"
	"github.com/quip1/simple-apb/server/internal/metadata"
	"github.com/quip1/simple-apb/server/internal/store"
)

// Scanner keeps the database in step with the library folder.
type Scanner struct {
	Store     *store.Store
	Root      string // the library folder
	CoverDir  string // where extracted and downloaded covers are kept
	FFprobe   string
	FFmpeg    string
	Providers []metadata.Provider // empty: no online lookups
	Log       *slog.Logger
	Settle    time.Duration // files changed more recently are left for later
	Workers   int

	mu     sync.Mutex // one scan at a time
	status Status
	smu    sync.Mutex
}

// Status reports the last and current scan.
type Status struct {
	Running      bool   `json:"running"`
	LastStarted  int64  `json:"last_started,omitempty"`
	LastFinished int64  `json:"last_finished,omitempty"`
	LastError    string `json:"last_error,omitempty"`
	Books        int    `json:"books"`
	Added        int    `json:"added"`
	Updated      int    `json:"updated"`
	Missing      int    `json:"missing"`
	Skipped      int    `json:"skipped"`
}

// Status returns a copy of the scan status.
func (s *Scanner) Status() Status {
	s.smu.Lock()
	defer s.smu.Unlock()
	return s.status
}

func (s *Scanner) setStatus(f func(*Status)) {
	s.smu.Lock()
	defer s.smu.Unlock()
	f(&s.status)
}

// ErrBusy means a scan is already running.
var ErrBusy = errors.New("a scan is already running")

// candidate is a book found on disk, before probing.
type candidate struct {
	rel    string   // the book's path: a folder, or a .m4b file
	files  []string // relative paths, in play order
	isFile bool
	sig    string
	key    string
	size   int64
	sizes  []int64
	recent bool
}

// Scan brings the database in line with the library, then looks up books
// that haven't been looked up yet. It returns ErrBusy if a scan is running.
func (s *Scanner) Scan(ctx context.Context) error {
	if !s.mu.TryLock() {
		return ErrBusy
	}
	defer s.mu.Unlock()
	s.setStatus(func(st *Status) {
		*st = Status{Running: true, LastStarted: store.NowMS(), LastFinished: st.LastFinished}
	})
	err := s.scan(ctx)
	if err == nil {
		err = s.lookupMetadata(ctx)
	}
	s.setStatus(func(st *Status) {
		st.Running = false
		st.LastFinished = store.NowMS()
		if err != nil {
			st.LastError = err.Error()
		}
	})
	return err
}

func (s *Scanner) scan(ctx context.Context) error {
	info, err := os.Stat(s.Root)
	if err != nil {
		return fmt.Errorf("library folder: %w", err)
	}
	if !info.IsDir() {
		return fmt.Errorf("library folder %s is not a folder", s.Root)
	}
	cands, badDirs, err := s.find()
	if err != nil {
		return err
	}
	existing, err := s.Store.AllBooks(ctx)
	if err != nil {
		return err
	}
	byPath := map[string]store.Book{}
	for _, b := range existing {
		byPath[b.Path] = b
	}
	seen := map[string]bool{}
	for _, c := range cands {
		seen[c.rel] = true
	}
	// Books whose path wasn't found this time may have moved.
	movable := map[string][]store.Book{}
	for _, b := range existing {
		if !seen[b.Path] {
			movable[b.ContentKey] = append(movable[b.ContentKey], b)
		}
	}

	present := 0
	for _, b := range existing {
		if !b.Missing {
			present++
		}
	}
	if len(cands) == 0 && present > 0 {
		return fmt.Errorf("found no books in %s but %d are known: is the library mounted? Nothing was changed", s.Root, present)
	}

	type job struct {
		c    candidate
		prev *store.Book
	}
	var jobs []job
	claimed := map[string]bool{}
	var added, updated, skipped int
	for _, c := range cands {
		if c.recent {
			skipped++
			s.Log.Info("book is still being copied, leaving it for the next scan", "path", c.rel)
			if b, ok := byPath[c.rel]; ok {
				claimed[b.ID] = true
			}
			continue
		}
		if b, ok := byPath[c.rel]; ok {
			claimed[b.ID] = true
			if b.Signature == c.sig && !b.Missing {
				continue // unchanged
			}
			b := b
			jobs = append(jobs, job{c, &b})
			updated++
			continue
		}
		var prev *store.Book
		for _, b := range movable[c.key] {
			if !claimed[b.ID] {
				b := b
				prev = &b
				claimed[b.ID] = true
				s.Log.Info("book moved", "from", b.Path, "to", c.rel)
				break
			}
		}
		if prev != nil {
			updated++
		} else {
			added++
		}
		jobs = append(jobs, job{c, prev})
	}

	// Probe and save books in parallel; ffprobe is the slow part.
	workers := max(s.Workers, 1)
	work := make(chan job)
	var wg sync.WaitGroup
	var fmu sync.Mutex
	var failed int
	for range workers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := range work {
				if err := s.importBook(ctx, j.c, j.prev); err != nil {
					s.Log.Warn("could not read book, will try again next scan", "path", j.c.rel, "err", err)
					fmu.Lock()
					failed++
					fmu.Unlock()
				}
			}
		}()
	}
	for _, j := range jobs {
		if ctx.Err() != nil {
			break
		}
		work <- j
	}
	close(work)
	wg.Wait()
	if err := ctx.Err(); err != nil {
		return err
	}

	var gone []string
	for _, b := range existing {
		if b.Missing || claimed[b.ID] || seen[b.Path] || underAny(b.Path, badDirs) {
			continue
		}
		gone = append(gone, b.ID)
		s.Log.Info("book is missing from the library", "path", b.Path)
	}
	if err := s.Store.MarkMissing(ctx, gone); err != nil {
		return err
	}
	s.setStatus(func(st *Status) {
		st.Books = len(cands) - skipped
		st.Added, st.Updated, st.Missing, st.Skipped = added, updated, len(gone), skipped+failed
	})
	s.Log.Info("scan finished", "books", len(cands), "added", added, "updated", updated,
		"missing", len(gone), "skipped", skipped, "failed", failed)
	return nil
}

func underAny(p string, dirs []string) bool {
	for _, d := range dirs {
		if d == "." || p == d || strings.HasPrefix(p, d+"/") {
			return true
		}
	}
	return false
}

// find walks the library and groups audio files into candidate books.
// badDirs lists folders that couldn't be read: books under them are not
// marked missing.
func (s *Scanner) find() ([]candidate, []string, error) {
	dirs := map[string][]string{} // folder -> audio files in it
	var badDirs []string
	err := filepath.WalkDir(s.Root, func(p string, d fs.DirEntry, err error) error {
		rel, rerr := filepath.Rel(s.Root, p)
		if rerr != nil {
			return nil
		}
		rel = filepath.ToSlash(rel)
		if err != nil {
			s.Log.Warn("cannot read part of the library", "path", rel, "err", err)
			if d == nil || d.IsDir() {
				badDirs = append(badDirs, rel)
				if rel == "." {
					return err
				}
				return fs.SkipDir
			}
			return nil
		}
		name := d.Name()
		if rel != "." && (strings.HasPrefix(name, ".") || name == "@eaDir" || name == "#recycle") {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type().IsRegular() && audioExts[ext(name)] {
			dir := path.Dir(rel)
			dirs[dir] = append(dirs[dir], rel)
		}
		return nil
	})
	if err != nil {
		return nil, nil, fmt.Errorf("read library: %w", err)
	}

	now := time.Now()
	var out []candidate
	for dir, files := range dirs {
		sort.Slice(files, func(i, j int) bool { return naturalLess(files[i], files[j]) })
		var group []string
		for _, f := range files {
			if ext(f) == ".m4b" || dir == "." {
				out = append(out, candidate{rel: f, files: []string{f}, isFile: true})
			} else {
				group = append(group, f)
			}
		}
		if len(group) > 0 {
			out = append(out, candidate{rel: dir, files: group})
		}
	}
	keep := out[:0]
	for _, c := range out {
		if err := s.fingerprint(&c, now); err != nil {
			s.Log.Warn("cannot read book files", "path", c.rel, "err", err)
			badDirs = append(badDirs, c.rel)
			continue
		}
		keep = append(keep, c)
	}
	sort.Slice(keep, func(i, j int) bool { return keep[i].rel < keep[j].rel })
	return keep, badDirs, nil
}

// fingerprint fills in a candidate's signature (changes when any file
// changes) and content key (the same wherever the book lives).
func (s *Scanner) fingerprint(c *candidate, now time.Time) error {
	sig, key := sha1.New(), sha1.New()
	for _, f := range c.files {
		fi, err := os.Stat(filepath.Join(s.Root, filepath.FromSlash(f)))
		if err != nil {
			return fmt.Errorf("stat %s: %w", f, err)
		}
		fmt.Fprintf(sig, "%s\x00%d\x00%d\n", f, fi.Size(), fi.ModTime().UnixNano())
		fmt.Fprintf(key, "%s\x00%d\n", path.Base(f), fi.Size())
		c.size += fi.Size()
		c.sizes = append(c.sizes, fi.Size())
		if s.Settle > 0 && now.Sub(fi.ModTime()) < s.Settle {
			c.recent = true
		}
	}
	c.sig = hex.EncodeToString(sig.Sum(nil))
	c.key = hex.EncodeToString(key.Sum(nil))
	return nil
}

// importBook probes a candidate's files and saves it. prev is the book it
// was before (same path, or moved), if any.
func (s *Scanner) importBook(ctx context.Context, c candidate, prev *store.Book) error {
	probes := make([]probe, len(c.files))
	for i, f := range c.files {
		full := filepath.Join(s.Root, filepath.FromSlash(f))
		p, err := probeFile(ctx, s.FFprobe, full)
		if err != nil {
			return err
		}
		if p.Estimated && p.HasAudio {
			ms, err := measureDuration(ctx, s.FFmpeg, full)
			if err != nil {
				return err
			}
			p.DurationMS = ms
		}
		if !p.HasAudio || p.DurationMS <= 0 {
			return fmt.Errorf("%s has no playable audio", f)
		}
		probes[i] = p
	}

	now := store.NowMS()
	b := store.Book{Path: c.rel, Signature: c.sig, ContentKey: c.key, SizeBytes: c.size, AddedAt: now, UpdatedAt: now}
	if prev != nil {
		b.ID, b.AddedAt, b.MetadataCheckedAt = prev.ID, prev.AddedAt, prev.MetadataCheckedAt
	} else {
		id, err := newID()
		if err != nil {
			return err
		}
		b.ID = id
	}

	// Track titles name the chapters only if every file has its own.
	useTags := true
	titles := map[string]bool{}
	for _, p := range probes {
		t := cleanTitle(p.Tags["title"])
		if t == "" || titles[t] {
			useTags = false
		}
		titles[t] = true
	}
	var offset int64
	for i, p := range probes {
		b.Files = append(b.Files, store.File{Index: i, Path: c.files[i], DurationMS: p.DurationMS, SizeBytes: c.sizes[i]})
		if len(p.Chapters) > 0 {
			for _, ch := range p.Chapters {
				b.Chapters = append(b.Chapters, store.Chapter{Title: ch.Title, StartMS: offset + ch.StartMS, EndMS: offset + ch.EndMS})
			}
		} else if len(probes) > 1 {
			title := cleanTitle(p.Tags["title"])
			if !useTags {
				name := path.Base(c.files[i])
				title = cleanTitle(strings.TrimSuffix(name, path.Ext(name)))
			}
			b.Chapters = append(b.Chapters, store.Chapter{Title: title, StartMS: offset, EndMS: offset + p.DurationMS})
		}
		offset += p.DurationMS
	}
	b.DurationMS = offset

	g := merge(guessFromTags(probes[0].Tags, len(probes) == 1), guessFromPath(c.rel, c.isFile))
	b.Title, b.Author, b.Narrator = g.Title, g.Author, g.Narrator
	b.Series, b.SeriesIndex, b.Year, b.Description = g.Series, g.SeriesIndex, g.Year, g.Description
	if b.Title == "" {
		b.Title = path.Base(c.rel)
	}
	if len(b.Chapters) == 0 {
		b.Chapters = []store.Chapter{{Title: b.Title, StartMS: 0, EndMS: b.DurationMS}}
	}
	b.Chapters = tidyChapters(b.Chapters, b.DurationMS)

	// What an earlier online lookup filled in stays, unless the files now
	// say something themselves.
	if prev != nil {
		keepFilled(&b, prev)
	}

	b.Cover = s.findCover(ctx, c, b.ID, probes[0].HasCover)
	if b.Cover == "" && prev != nil && prev.Cover == "cache" {
		b.Cover = "cache"
	}
	return s.Store.SaveBook(ctx, b)
}

func keepFilled(b, prev *store.Book) {
	if b.Author == "" {
		b.Author = prev.Author
	}
	if b.Narrator == "" {
		b.Narrator = prev.Narrator
	}
	if b.Series == "" {
		b.Series, b.SeriesIndex = prev.Series, prev.SeriesIndex
	}
	if b.Year == nil {
		b.Year = prev.Year
	}
	if b.Description == "" {
		b.Description = prev.Description
	}
}

// tidyChapters drops empty or out-of-range chapters and makes them run end
// to end without gaps or overlaps.
func tidyChapters(chs []store.Chapter, total int64) []store.Chapter {
	sort.SliceStable(chs, func(i, j int) bool { return chs[i].StartMS < chs[j].StartMS })
	out := chs[:0]
	for _, c := range chs {
		if c.StartMS < 0 || c.StartMS >= total {
			continue
		}
		if len(out) > 0 && c.StartMS <= out[len(out)-1].StartMS {
			continue
		}
		out = append(out, c)
	}
	for i := range out {
		if i+1 < len(out) {
			out[i].EndMS = out[i+1].StartMS
		} else {
			out[i].EndMS = total
		}
	}
	if len(out) > 0 {
		out[0].StartMS = 0
	}
	return out
}

// findCover picks a cover: an image file next to the book, else the
// picture inside the audio, extracted once into the cover cache.
func (s *Scanner) findCover(ctx context.Context, c candidate, id string, embedded bool) string {
	dir := path.Dir(c.files[0])
	entries, err := os.ReadDir(filepath.Join(s.Root, filepath.FromSlash(dir)))
	if err == nil {
		var images []string
		for _, e := range entries {
			if e.Type().IsRegular() && imageExts[ext(e.Name())] && !strings.HasPrefix(e.Name(), ".") {
				images = append(images, e.Name())
			}
		}
		sort.Slice(images, func(i, j int) bool { return naturalLess(images[i], images[j]) })
		var prefer []string
		if c.isFile {
			stem := strings.TrimSuffix(path.Base(c.rel), path.Ext(c.rel))
			prefer = append(prefer, stem)
		}
		prefer = append(prefer, "cover", "folder", "front", "poster")
		for _, want := range prefer {
			for _, img := range images {
				if strings.EqualFold(strings.TrimSuffix(img, path.Ext(img)), want) {
					return "file:" + path.Join(dir, img)
				}
			}
		}
		// Any picture, but only when the folder is this book's alone.
		if !c.isFile && len(images) > 0 {
			return "file:" + path.Join(dir, images[0])
		}
	}
	if embedded {
		data, err := extractCover(ctx, s.FFmpeg, filepath.Join(s.Root, filepath.FromSlash(c.files[0])))
		if err != nil {
			s.Log.Warn("could not extract cover", "path", c.rel, "err", err)
			return ""
		}
		if err := fsutil.WriteFile(s.CoverPath(id), data); err != nil {
			s.Log.Warn("could not save cover", "path", c.rel, "err", err)
			return ""
		}
		return "cache"
	}
	return ""
}

// CoverPath is where a book's cached cover lives.
func (s *Scanner) CoverPath(id string) string {
	return filepath.Join(s.CoverDir, id+".jpg")
}

func newID() (string, error) {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return "", fmt.Errorf("new id: %w", err)
	}
	return hex.EncodeToString(b), nil
}

// lookupMetadata fills gaps from the online providers, one book at a time
// and gently (one request a second at most). A book is marked as looked up
// whether or not a match was found; it's retried only if every provider
// failed to answer.
func (s *Scanner) lookupMetadata(ctx context.Context) error {
	if len(s.Providers) == 0 {
		return nil
	}
	books, err := s.Store.BooksNeedingMetadata(ctx)
	if err != nil {
		return err
	}
	failures := 0
	for _, b := range books {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		res, err := metadata.Lookup(ctx, s.Providers, metadata.Query{Title: b.Title, Author: b.Author})
		if err != nil {
			s.Log.Warn("metadata lookup failed, will retry next scan", "book", b.Title, "err", err)
			failures++
			if failures >= 3 {
				s.Log.Warn("metadata providers unreachable, stopping lookups until the next scan")
				return nil
			}
			continue
		}
		failures = 0
		if res != nil {
			s.applyMetadata(ctx, &b, res)
		}
		if err := s.Store.SaveMetadata(ctx, b); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(time.Second):
		}
	}
	return nil
}

// applyMetadata fills b's empty fields from res.
func (s *Scanner) applyMetadata(ctx context.Context, b *store.Book, res *metadata.Result) {
	if b.Author == "" && len(res.Authors) > 0 {
		b.Author = strings.Join(res.Authors, ", ")
	}
	if b.Narrator == "" {
		b.Narrator = res.Narrator
	}
	if b.Series == "" && res.Series != "" {
		b.Series, b.SeriesIndex = res.Series, res.SeriesIndex
	} else if b.SeriesIndex == nil && res.SeriesIndex != nil && strings.EqualFold(b.Series, res.Series) {
		b.SeriesIndex = res.SeriesIndex
	}
	if b.Year == nil {
		b.Year = res.Year
	}
	if b.Description == "" {
		b.Description = res.Description
	}
	if b.Cover == "" && res.CoverURL != "" {
		data, err := metadata.FetchCover(ctx, res.CoverURL)
		if err != nil {
			s.Log.Warn("could not download cover", "book", b.Title, "err", err)
		} else if err := fsutil.WriteFile(s.CoverPath(b.ID), data); err != nil {
			s.Log.Warn("could not save cover", "book", b.Title, "err", err)
		} else {
			b.Cover = "cache"
		}
	}
	s.Log.Info("filled in book details", "book", b.Title, "source", res.Source)
}
