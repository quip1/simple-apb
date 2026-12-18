// SPDX-License-Identifier: AGPL-3.0-or-later

// Package metadata looks books up online to fill in what their files don't
// say: series and position, description, year, narrator, cover. It only
// fills gaps; a book's own tags and folder names always win.
package metadata

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

// Query is what we know about a book.
type Query struct {
	Title  string
	Author string
}

// Result is one provider's answer.
type Result struct {
	Title       string
	Authors     []string
	Narrator    string
	Series      string
	SeriesIndex *float64
	Year        *int
	Description string
	CoverURL    string
	Source      string
}

// Provider searches one catalog.
type Provider interface {
	Name() string
	Search(ctx context.Context, q Query) ([]Result, error)
}

// Client is the HTTP client providers share: short timeouts, small bodies.
var Client = &http.Client{Timeout: 20 * time.Second}

const userAgent = "SimpleAPB/0.7 (+https://github.com/quip1/simple-apb)"

func getJSON(ctx context.Context, url string, limit int64) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, fmt.Errorf("build request: %w", err)
	}
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Accept", "application/json")
	resp, err := Client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("request: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("request: status %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, limit))
}

// FetchCover downloads a cover image (at most 10 MB).
func FetchCover(ctx context.Context, url string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, fmt.Errorf("build request: %w", err)
	}
	req.Header.Set("User-Agent", userAgent)
	resp, err := Client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("fetch cover: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("fetch cover: status %d", resp.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, 10<<20+1))
	if err != nil {
		return nil, fmt.Errorf("fetch cover: %w", err)
	}
	if len(data) > 10<<20 {
		return nil, errors.New("fetch cover: too large")
	}
	if ct := http.DetectContentType(data); ct != "image/jpeg" && ct != "image/png" && ct != "image/webp" {
		return nil, fmt.Errorf("fetch cover: not an image (%s)", ct)
	}
	return data, nil
}

// Lookup asks each provider in turn and returns the first confident match,
// or nil if nobody has the book. It returns an error only when every
// provider failed to answer, so the caller can try again later.
func Lookup(ctx context.Context, providers []Provider, q Query) (*Result, error) {
	if strings.TrimSpace(q.Title) == "" {
		return nil, nil
	}
	var errs []error
	for _, p := range providers {
		results, err := p.Search(ctx, q)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s: %w", p.Name(), err))
			continue
		}
		if best := pick(q, results); best != nil {
			best.Source = p.Name()
			return best, nil
		}
	}
	if len(errs) == len(providers) && len(errs) > 0 {
		return nil, errors.Join(errs...)
	}
	return nil, nil
}

// pick returns the result that matches the query best, if it matches well
// enough to trust. A wrong match would fill a book with someone else's
// description, so this errs towards no match.
func pick(q Query, results []Result) *Result {
	var best *Result
	bestScore := 0.0
	qa := normalize(q.Author)
	for i := range results {
		r := &results[i]
		ts := titleScore(q.Title, r.Title)
		if ts < 0.8 {
			continue
		}
		score := ts
		if qa != "" {
			if !authorMatches(qa, r.Authors) {
				continue
			}
			score++
		} else if ts < 1 {
			continue // with no author to check, only an exact title will do
		}
		if score > bestScore {
			best, bestScore = r, score
		}
	}
	return best
}

func titleScore(a, b string) float64 {
	na, nb := normalize(mainTitle(a)), normalize(mainTitle(b))
	if na == "" || nb == "" {
		return 0
	}
	if na == nb {
		return 1
	}
	if strings.Contains(nb, na) || strings.Contains(na, nb) {
		short, long := len(na), len(nb)
		if short > long {
			short, long = long, short
		}
		if float64(short)/float64(long) >= 0.5 {
			return 0.85
		}
	}
	ta, tb := strings.Fields(na), strings.Fields(nb)
	set := map[string]bool{}
	for _, w := range ta {
		set[w] = true
	}
	inter := 0
	for _, w := range tb {
		if set[w] {
			inter++
		}
	}
	union := len(ta) + len(tb) - inter
	if union == 0 {
		return 0
	}
	return float64(inter) / float64(union)
}

func authorMatches(qa string, authors []string) bool {
	qWords := strings.Fields(qa)
	for _, a := range authors {
		na := normalize(a)
		for _, w := range strings.Fields(na) {
			for _, qw := range qWords {
				if len(w) > 2 && w == qw {
					return true
				}
			}
		}
	}
	return false
}

// mainTitle drops a subtitle: "Mistborn: The Final Empire" -> "Mistborn".
// Only when what's left is long enough to still identify the book.
func mainTitle(s string) string {
	if i := strings.IndexAny(s, ":("); i >= 4 {
		return s[:i]
	}
	return s
}

var reNonWord = regexp.MustCompile(`[^\p{L}\p{N}]+`)

func normalize(s string) string {
	s = norm.NFKD.String(strings.ToLower(s))
	s = strings.Map(func(r rune) rune {
		if unicode.Is(unicode.Mn, r) {
			return -1
		}
		return r
	}, s)
	s = reNonWord.ReplaceAllString(s, " ")
	words := strings.Fields(s)
	out := words[:0]
	for _, w := range words {
		if w != "the" && w != "a" && w != "an" && w != "unabridged" {
			out = append(out, w)
		}
	}
	return strings.Join(out, " ")
}

var reHTML = regexp.MustCompile(`<[^>]*>`)

// plainText strips HTML from a provider's description.
func plainText(s string) string {
	s = strings.NewReplacer("<br>", "\n", "<br/>", "\n", "<br />", "\n", "</p>", "\n\n").Replace(s)
	s = reHTML.ReplaceAllString(s, "")
	s = strings.NewReplacer("&amp;", "&", "&lt;", "<", "&gt;", ">", "&quot;", "\"", "&#39;", "'", "&nbsp;", " ").Replace(s)
	return strings.TrimSpace(s)
}

func parseFloat(s string) *float64 {
	m := regexp.MustCompile(`\d+(?:\.\d+)?`).FindString(s)
	if m == "" {
		return nil
	}
	f, err := strconv.ParseFloat(m, 64)
	if err != nil {
		return nil
	}
	return &f
}

func parseYear(s string) *int {
	if len(s) < 4 {
		return nil
	}
	y, err := strconv.Atoi(s[:4])
	if err != nil || y < 1000 || y > 3000 {
		return nil
	}
	return &y
}
