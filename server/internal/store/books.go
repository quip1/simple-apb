// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
)

// Book is one audiobook: a folder of audio files, or a single file.
type Book struct {
	ID                string    `json:"id"`
	Path              string    `json:"-"`
	Title             string    `json:"title"`
	Author            string    `json:"author"`
	Narrator          string    `json:"narrator"`
	Series            string    `json:"series"`
	SeriesIndex       *float64  `json:"series_index"`
	Year              *int      `json:"year"`
	Description       string    `json:"description,omitempty"`
	DurationMS        int64     `json:"duration_ms"`
	SizeBytes         int64     `json:"size_bytes"`
	Signature         string    `json:"-"`
	ContentKey        string    `json:"-"`
	Cover             string    `json:"-"`
	MetadataCheckedAt *int64    `json:"-"`
	Missing           bool      `json:"-"`
	AddedAt           int64     `json:"added_at"`
	UpdatedAt         int64     `json:"updated_at"`
	Files             []File    `json:"files,omitempty"`
	Chapters          []Chapter `json:"chapters,omitempty"`
}

// File is one audio file of a book, in play order.
type File struct {
	Index      int    `json:"index"`
	Path       string `json:"-"`
	DurationMS int64  `json:"duration_ms"`
	SizeBytes  int64  `json:"size_bytes"`
}

// Chapter is a stretch of the book's timeline (all files end to end).
type Chapter struct {
	Title   string `json:"title"`
	StartMS int64  `json:"start_ms"`
	EndMS   int64  `json:"end_ms"`
}

const bookCols = `id, path, title, author, narrator, series, series_index, year, description,
	duration_ms, size_bytes, signature, content_key, cover, metadata_checked_at, missing, added_at, updated_at`

func scanBook(row interface{ Scan(...any) error }) (Book, error) {
	var (
		b   Book
		idx sql.NullFloat64
		yr  sql.NullInt64
		chk sql.NullInt64
	)
	err := row.Scan(&b.ID, &b.Path, &b.Title, &b.Author, &b.Narrator, &b.Series, &idx, &yr, &b.Description,
		&b.DurationMS, &b.SizeBytes, &b.Signature, &b.ContentKey, &b.Cover, &chk, &b.Missing, &b.AddedAt, &b.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return b, ErrNotFound
	}
	if err != nil {
		return b, fmt.Errorf("scan book: %w", err)
	}
	if idx.Valid {
		b.SeriesIndex = &idx.Float64
	}
	if yr.Valid {
		y := int(yr.Int64)
		b.Year = &y
	}
	if chk.Valid {
		b.MetadataCheckedAt = &chk.Int64
	}
	return b, nil
}

func (s *Store) queryBooks(ctx context.Context, where string, args ...any) ([]Book, error) {
	rows, err := s.r.QueryContext(ctx, "SELECT "+bookCols+" FROM books "+where, args...)
	if err != nil {
		return nil, fmt.Errorf("list books: %w", err)
	}
	defer rows.Close()
	var out []Book
	for rows.Next() {
		b, err := scanBook(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, b)
	}
	return out, rows.Err()
}

// ListBooks returns every book that is present in the library, without
// files and chapters.
func (s *Store) ListBooks(ctx context.Context) ([]Book, error) {
	return s.queryBooks(ctx, "WHERE missing = 0")
}

// AllBooks returns every book row, missing ones included (for the scanner).
func (s *Store) AllBooks(ctx context.Context) ([]Book, error) {
	return s.queryBooks(ctx, "")
}

// BooksNeedingMetadata returns present books not yet looked up online.
func (s *Store) BooksNeedingMetadata(ctx context.Context) ([]Book, error) {
	return s.queryBooks(ctx, "WHERE missing = 0 AND metadata_checked_at IS NULL ORDER BY added_at")
}

// GetBook returns a book with its files and chapters. Missing books are
// still returned: a device may hold a download of one.
func (s *Store) GetBook(ctx context.Context, id string) (Book, error) {
	b, err := scanBook(s.r.QueryRowContext(ctx, "SELECT "+bookCols+" FROM books WHERE id = ?", id))
	if err != nil {
		return b, err
	}
	frows, err := s.r.QueryContext(ctx, "SELECT idx, path, duration_ms, size_bytes FROM book_files WHERE book_id = ? ORDER BY idx", id)
	if err != nil {
		return b, fmt.Errorf("book files: %w", err)
	}
	for frows.Next() {
		var f File
		if err := frows.Scan(&f.Index, &f.Path, &f.DurationMS, &f.SizeBytes); err != nil {
			frows.Close()
			return b, fmt.Errorf("scan file: %w", err)
		}
		b.Files = append(b.Files, f)
	}
	frows.Close()
	if err := frows.Err(); err != nil {
		return b, fmt.Errorf("book files: %w", err)
	}
	crows, err := s.r.QueryContext(ctx, "SELECT title, start_ms, end_ms FROM chapters WHERE book_id = ? ORDER BY idx", id)
	if err != nil {
		return b, fmt.Errorf("chapters: %w", err)
	}
	defer crows.Close()
	for crows.Next() {
		var c Chapter
		if err := crows.Scan(&c.Title, &c.StartMS, &c.EndMS); err != nil {
			return b, fmt.Errorf("scan chapter: %w", err)
		}
		b.Chapters = append(b.Chapters, c)
	}
	return b, crows.Err()
}

// SaveBook inserts or replaces a book with its files and chapters, in one
// transaction. Missing is cleared: the scanner only saves books it found.
func (s *Store) SaveBook(ctx context.Context, b Book) error {
	return s.tx(ctx, func(tx *sql.Tx) error {
		// A book that moved may collide with a stale row at its new path.
		if _, err := tx.ExecContext(ctx, "DELETE FROM books WHERE path = ? AND id <> ?", b.Path, b.ID); err != nil {
			return fmt.Errorf("clear path: %w", err)
		}
		_, err := tx.ExecContext(ctx, `INSERT INTO books (`+bookCols+`)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
			ON CONFLICT (id) DO UPDATE SET path = excluded.path, title = excluded.title, author = excluded.author,
				narrator = excluded.narrator, series = excluded.series, series_index = excluded.series_index,
				year = excluded.year, description = excluded.description, duration_ms = excluded.duration_ms,
				size_bytes = excluded.size_bytes, signature = excluded.signature, content_key = excluded.content_key,
				cover = excluded.cover, metadata_checked_at = excluded.metadata_checked_at, missing = 0,
				updated_at = excluded.updated_at`,
			b.ID, b.Path, b.Title, b.Author, b.Narrator, b.Series, b.SeriesIndex, b.Year, b.Description,
			b.DurationMS, b.SizeBytes, b.Signature, b.ContentKey, b.Cover, b.MetadataCheckedAt, b.AddedAt, b.UpdatedAt)
		if err != nil {
			return fmt.Errorf("save book %s: %w", b.Path, err)
		}
		if _, err := tx.ExecContext(ctx, "DELETE FROM book_files WHERE book_id = ?", b.ID); err != nil {
			return fmt.Errorf("clear files: %w", err)
		}
		for _, f := range b.Files {
			if _, err := tx.ExecContext(ctx, "INSERT INTO book_files (book_id, idx, path, duration_ms, size_bytes) VALUES (?, ?, ?, ?, ?)",
				b.ID, f.Index, f.Path, f.DurationMS, f.SizeBytes); err != nil {
				return fmt.Errorf("save file: %w", err)
			}
		}
		if _, err := tx.ExecContext(ctx, "DELETE FROM chapters WHERE book_id = ?", b.ID); err != nil {
			return fmt.Errorf("clear chapters: %w", err)
		}
		for i, c := range b.Chapters {
			if _, err := tx.ExecContext(ctx, "INSERT INTO chapters (book_id, idx, title, start_ms, end_ms) VALUES (?, ?, ?, ?, ?)",
				b.ID, i, c.Title, c.StartMS, c.EndMS); err != nil {
				return fmt.Errorf("save chapter: %w", err)
			}
		}
		return nil
	})
}

// SaveMetadata stores what an online lookup filled in (the caller has
// already merged it fill-only) and marks the book as looked up.
func (s *Store) SaveMetadata(ctx context.Context, b Book) error {
	_, err := s.w.ExecContext(ctx, `UPDATE books SET author = ?, narrator = ?, series = ?, series_index = ?,
		year = ?, description = ?, cover = ?, metadata_checked_at = ?, updated_at = ? WHERE id = ?`,
		b.Author, b.Narrator, b.Series, b.SeriesIndex, b.Year, b.Description, b.Cover, NowMS(), NowMS(), b.ID)
	if err != nil {
		return fmt.Errorf("save metadata: %w", err)
	}
	return nil
}

// ResetMetadataChecks makes every book eligible for a new online lookup.
func (s *Store) ResetMetadataChecks(ctx context.Context) error {
	if _, err := s.w.ExecContext(ctx, "UPDATE books SET metadata_checked_at = NULL"); err != nil {
		return fmt.Errorf("reset metadata checks: %w", err)
	}
	return nil
}

// MarkMissing flags books whose files are gone. They stay in the database
// so a place or bookmark survives until the files come back.
func (s *Store) MarkMissing(ctx context.Context, ids []string) error {
	if len(ids) == 0 {
		return nil
	}
	return s.tx(ctx, func(tx *sql.Tx) error {
		for _, id := range ids {
			if _, err := tx.ExecContext(ctx, "UPDATE books SET missing = 1, updated_at = ? WHERE id = ?", NowMS(), id); err != nil {
				return fmt.Errorf("mark missing: %w", err)
			}
		}
		return nil
	})
}

// BookIDByPath finds a book by its library path (for the legacy import).
func (s *Store) BookIDByPath(ctx context.Context, path string) (string, error) {
	var id string
	err := s.r.QueryRowContext(ctx, "SELECT id FROM books WHERE path = ?", strings.Trim(path, "/")).Scan(&id)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}
	if err != nil {
		return "", fmt.Errorf("book by path: %w", err)
	}
	return id, nil
}
