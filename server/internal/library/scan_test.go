// SPDX-License-Identifier: AGPL-3.0-or-later

package library

import (
	"context"
	"io"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"github.com/quip1/simple-apb/server/internal/store"
	"github.com/quip1/simple-apb/server/internal/testaudio"
)

func newTestScanner(t *testing.T, root string) *Scanner {
	t.Helper()
	testaudio.Need(t)
	st, err := store.Open(context.Background(), filepath.Join(t.TempDir(), "db.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	ffprobe, _ := exec.LookPath("ffprobe")
	ffmpeg, _ := exec.LookPath("ffmpeg")
	return &Scanner{Store: st, Root: root, CoverDir: filepath.Join(t.TempDir(), "covers"),
		FFprobe: ffprobe, FFmpeg: ffmpeg, Workers: 2,
		Log: slog.New(slog.NewTextHandler(io.Discard, nil))}
}

// MakeLibrary builds a small library covering each kind of book.
func makeLibrary(t *testing.T) string {
	root := t.TempDir()
	// A folder book in a series, named by folders only, two files.
	testaudio.File(t, filepath.Join(root, "Brandon Sanderson/Mistborn/01 - The Final Empire/Part 2.mp3"), 3, nil, nil, false)
	testaudio.File(t, filepath.Join(root, "Brandon Sanderson/Mistborn/01 - The Final Empire/Part 1.mp3"), 2, nil, nil, false)
	if err := os.WriteFile(filepath.Join(root, "Brandon Sanderson/Mistborn/01 - The Final Empire/cover.jpg"), []byte("\xff\xd8\xff"), 0o644); err != nil {
		t.Fatal(err)
	}
	// The next in the series, tagged.
	testaudio.File(t, filepath.Join(root, "Brandon Sanderson/Mistborn/02 - Well/track.mp3"), 2,
		map[string]string{"album": "The Well of Ascension", "artist": "Brandon Sanderson", "composer": "Michael Kramer", "date": "2007"}, nil, false)
	// A single m4b with chapters, an embedded cover and series tags.
	testaudio.File(t, filepath.Join(root, "Andy Weir/Project Hail Mary.m4b"), 6,
		map[string]string{"title": "Project Hail Mary (Unabridged)", "album_artist": "Andy Weir", "description": "Space."},
		[]string{"Opening", "Middle", "End"}, true)
	// A loose file at the top.
	testaudio.File(t, filepath.Join(root, "Loose Book.mp3"), 1, nil, nil, false)
	// Hidden things are ignored.
	testaudio.File(t, filepath.Join(root, ".trash/Old.mp3"), 1, nil, nil, false)
	return root
}

func booksByTitle(t *testing.T, st *store.Store) map[string]store.Book {
	t.Helper()
	list, err := st.ListBooks(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]store.Book{}
	for _, b := range list {
		full, err := st.GetBook(context.Background(), b.ID)
		if err != nil {
			t.Fatal(err)
		}
		out[b.Title] = full
	}
	return out
}

func TestScan(t *testing.T) {
	ctx := context.Background()
	root := makeLibrary(t)
	sc := newTestScanner(t, root)
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	books := booksByTitle(t, sc.Store)
	if len(books) != 4 {
		t.Fatalf("want 4 books, got %v", keys(books))
	}

	fe := books["The Final Empire"]
	if fe.Author != "Brandon Sanderson" || fe.Series != "Mistborn" || fe.SeriesIndex == nil || *fe.SeriesIndex != 1 {
		t.Errorf("final empire: %+v", fe)
	}
	if len(fe.Files) != 2 || filepath.Base(fe.Files[0].Path) != "Part 1.mp3" {
		t.Errorf("files not in natural order: %+v", fe.Files)
	}
	if len(fe.Chapters) != 2 || fe.Chapters[0].Title != "Part 1" || fe.Chapters[1].StartMS != fe.Files[0].DurationMS {
		t.Errorf("chapters: %+v", fe.Chapters)
	}
	if fe.Cover != "file:Brandon Sanderson/Mistborn/01 - The Final Empire/cover.jpg" {
		t.Errorf("cover: %q", fe.Cover)
	}

	well := books["The Well of Ascension"]
	if well.Narrator != "Michael Kramer" || well.Year == nil || *well.Year != 2007 || well.Series != "Mistborn" || *well.SeriesIndex != 2 {
		t.Errorf("well: %+v", well)
	}

	phm := books["Project Hail Mary"]
	if phm.Author != "Andy Weir" || phm.Description != "Space." || len(phm.Chapters) != 3 || phm.Chapters[1].Title != "Middle" {
		t.Errorf("phm: %+v", phm)
	}
	if phm.Cover != "cache" {
		t.Errorf("phm cover %q", phm.Cover)
	} else if _, err := os.Stat(sc.CoverPath(phm.ID)); err != nil {
		t.Errorf("embedded cover not extracted: %v", err)
	}
	if last := phm.Chapters[2]; last.EndMS != phm.DurationMS {
		t.Errorf("last chapter ends at %d, book at %d", last.EndMS, phm.DurationMS)
	}
	if books["Loose Book"].Path != "Loose Book.mp3" {
		t.Errorf("loose: %+v", books["Loose Book"])
	}

	// A second scan with nothing changed changes nothing.
	before := fe.UpdatedAt
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if st := sc.Status(); st.Added != 0 || st.Updated != 0 || st.Missing != 0 {
		t.Errorf("rescan changed things: %+v", st)
	}
	if got, _ := sc.Store.GetBook(ctx, fe.ID); got.UpdatedAt != before {
		t.Error("unchanged book was rewritten")
	}

	// Moving a folder keeps the book's id.
	if err := os.Rename(filepath.Join(root, "Brandon Sanderson/Mistborn"), filepath.Join(root, "Brandon Sanderson/The Mistborn Saga")); err != nil {
		t.Fatal(err)
	}
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	moved, err := sc.Store.GetBook(ctx, fe.ID)
	if err != nil || moved.Missing || moved.Path != "Brandon Sanderson/The Mistborn Saga/01 - The Final Empire" {
		t.Fatalf("moved book: %+v %v", moved, err)
	}
	if n := len(booksByTitle(t, sc.Store)); n != 4 {
		t.Fatalf("after move: %d books", n)
	}

	// Removing a book marks it missing; bringing it back revives the same id.
	loose := books["Loose Book"]
	if err := os.Rename(filepath.Join(root, "Loose Book.mp3"), filepath.Join(t.TempDir(), "x.mp3")); err != nil {
		t.Fatal(err)
	}
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if got, _ := sc.Store.GetBook(ctx, loose.ID); !got.Missing {
		t.Fatal("removed book not marked missing")
	}
	testaudio.File(t, filepath.Join(root, "Loose Book.mp3"), 1, nil, nil, false)
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if got, _ := sc.Store.GetBook(ctx, loose.ID); got.Missing {
		t.Fatal("returned book still missing")
	}
}

// An empty library (a disk that didn't mount) must not wipe anything.
func TestScanEmptyLibraryChangesNothing(t *testing.T) {
	ctx := context.Background()
	root := t.TempDir()
	testaudio.File(t, filepath.Join(root, "A/Book/1.mp3"), 1, nil, nil, false)
	sc := newTestScanner(t, root)
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if err := os.RemoveAll(filepath.Join(root, "A")); err != nil {
		t.Fatal(err)
	}
	if err := sc.Scan(ctx); err == nil {
		t.Fatal("scan of an empty library should report a problem")
	}
	if list, _ := sc.Store.ListBooks(ctx); len(list) != 1 {
		t.Fatalf("books were marked missing: %d left", len(list))
	}
	sc.Root = filepath.Join(root, "not-there")
	if err := sc.Scan(ctx); err == nil {
		t.Fatal("scan of a missing folder should fail")
	}
}

// A book still being copied is left alone until it settles.
func TestScanWaitsForCopies(t *testing.T) {
	ctx := context.Background()
	root := t.TempDir()
	testaudio.File(t, filepath.Join(root, "A/Book/1.mp3"), 1, nil, nil, false)
	sc := newTestScanner(t, root)
	sc.Settle = time.Hour
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if list, _ := sc.Store.ListBooks(ctx); len(list) != 0 {
		t.Fatal("a fresh file was imported before it settled")
	}
	old := time.Now().Add(-2 * time.Hour)
	if err := os.Chtimes(filepath.Join(root, "A/Book/1.mp3"), old, old); err != nil {
		t.Fatal(err)
	}
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if list, _ := sc.Store.ListBooks(ctx); len(list) != 1 {
		t.Fatal("settled book not imported")
	}
}

// A file that isn't audio is skipped without stopping the scan.
func TestScanSurvivesBadFiles(t *testing.T) {
	ctx := context.Background()
	root := t.TempDir()
	testaudio.File(t, filepath.Join(root, "Good/1.mp3"), 1, nil, nil, false)
	if err := os.MkdirAll(filepath.Join(root, "Bad"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "Bad/1.mp3"), []byte("not audio at all"), 0o644); err != nil {
		t.Fatal(err)
	}
	sc := newTestScanner(t, root)
	if err := sc.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if list, _ := sc.Store.ListBooks(ctx); len(list) != 1 || list[0].Title != "Good" {
		t.Fatalf("got %+v", list)
	}
}

func keys(m map[string]store.Book) []string {
	var out []string
	for k := range m {
		out = append(out, k)
	}
	return out
}

// A variable-bitrate MP3 with no length header makes ffprobe guess, and the
// guess can be minutes out. Every later file's start, and so every place in
// it, depends on the lengths being exact.
func TestScanMeasuresGuessedLengths(t *testing.T) {
	root := t.TempDir()
	testaudio.VBRNoHeader(t, filepath.Join(root, "A/Book/1.mp3"), 20)
	testaudio.VBRNoHeader(t, filepath.Join(root, "A/Book/2.mp3"), 20)
	sc := newTestScanner(t, root)
	if err := sc.Scan(context.Background()); err != nil {
		t.Fatal(err)
	}
	st := sc.Store
	books, err := st.ListBooks(context.Background())
	if err != nil || len(books) != 1 {
		t.Fatalf("books %v %v", books, err)
	}
	b, err := st.GetBook(context.Background(), books[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	for _, f := range b.Files {
		if f.DurationMS < 19_900 || f.DurationMS > 20_100 {
			t.Errorf("%s: length %dms, want about 20000", f.Path, f.DurationMS)
		}
	}
	if b.Chapters[1].StartMS < 19_900 || b.Chapters[1].StartMS > 20_100 {
		t.Errorf("second file starts at %dms, want about 20000", b.Chapters[1].StartMS)
	}
}

func TestParseProgress(t *testing.T) {
	ms, err := parseProgress("out_time_us=1000\nprogress=continue\nout_time_us=600006531\nout_time=00:10:00.006531\nprogress=end\n")
	if err != nil || ms != 600007 {
		t.Fatalf("got %d %v", ms, err)
	}
	if _, err := parseProgress("progress=end\n"); err == nil {
		t.Fatal("want an error with no length")
	}
}
