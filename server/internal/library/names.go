// SPDX-License-Identifier: AGPL-3.0-or-later

package library

import (
	"path"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

// Audio files the scanner picks up. .m4b files are each a book on their own;
// the others in one folder make up one book together.
var audioExts = map[string]bool{
	".mp3": true, ".m4a": true, ".m4b": true, ".aac": true, ".ogg": true, ".oga": true,
	".opus": true, ".flac": true, ".wav": true, ".wma": true, ".mka": true,
}

var imageExts = map[string]bool{".jpg": true, ".jpeg": true, ".png": true, ".webp": true}

func ext(name string) string { return strings.ToLower(path.Ext(name)) }

// naturalLess orders "2.mp3" before "10.mp3", ignoring case.
func naturalLess(a, b string) bool {
	a, b = strings.ToLower(a), strings.ToLower(b)
	for a != "" && b != "" {
		ad, bd := isDigit(a[0]), isDigit(b[0])
		if ad && bd {
			na, ra := leadingDigits(a)
			nb, rb := leadingDigits(b)
			ta, tb := strings.TrimLeft(na, "0"), strings.TrimLeft(nb, "0")
			if len(ta) != len(tb) {
				return len(ta) < len(tb)
			}
			if ta != tb {
				return ta < tb
			}
			a, b = ra, rb
			continue
		}
		if a[0] != b[0] {
			return a[0] < b[0]
		}
		a, b = a[1:], b[1:]
	}
	return len(a) < len(b)
}

func isDigit(c byte) bool { return c >= '0' && c <= '9' }

func leadingDigits(s string) (string, string) {
	i := 0
	for i < len(s) && isDigit(s[i]) {
		i++
	}
	return s[:i], s[i:]
}

var (
	reUnabridged = regexp.MustCompile(`(?i)\s*[\(\[]\s*(un)?abridged\s*[\)\]]\s*`)
	// "03 - Title", "3. Title", "03_Title", "3) Title"
	reLeadingIndex = regexp.MustCompile(`^(\d{1,4}(?:\.\d+)?)\s*(?:[-–—._)]\s*|\s+)(.+)$`)
	// "Book 3 - Title", "Vol. 3: Title", "#3 Title"
	reBookIndex = regexp.MustCompile(`(?i)^(?:book|vol(?:ume)?\.?|part|#)\s*(\d{1,4}(?:\.\d+)?)\s*[-–—:._)]?\s*(.*)$`)
	// "Title (Book 3)", "Title, Book 3", "Series 3"
	reTrailingIndex = regexp.MustCompile(`(?i)^(.*?)[\s,(\[-]*(?:book|vol(?:ume)?\.?|#)\s*(\d{1,4}(?:\.\d+)?)[\)\]]?\s*$`)
	reNumber        = regexp.MustCompile(`\d+(?:\.\d+)?`)
	reSpaces        = regexp.MustCompile(`\s+`)
)

// cleanTitle tidies a tag or a file name into a title.
func cleanTitle(s string) string {
	s = reUnabridged.ReplaceAllString(s, " ")
	s = strings.ReplaceAll(s, "_", " ")
	return strings.TrimSpace(reSpaces.ReplaceAllString(s, " "))
}

// splitIndex takes a series position off a folder or file name:
// "03 - The Hero of Ages" gives (3, "The Hero of Ages").
func splitIndex(name string) (*float64, string) {
	name = cleanTitle(name)
	for _, re := range []*regexp.Regexp{reBookIndex, reLeadingIndex} {
		if m := re.FindStringSubmatch(name); m != nil {
			if f, err := strconv.ParseFloat(m[1], 64); err == nil {
				rest := strings.TrimSpace(m[2])
				if rest == "" {
					rest = name
				}
				return &f, rest
			}
		}
	}
	if m := reTrailingIndex.FindStringSubmatch(name); m != nil && strings.TrimSpace(m[1]) != "" {
		if f, err := strconv.ParseFloat(m[2], 64); err == nil {
			return &f, name
		}
	}
	return nil, name
}

// parseIndex reads a series position from a tag such as "3", "3.5" or
// "Book 3".
func parseIndex(s string) *float64 {
	m := reNumber.FindString(s)
	if m == "" {
		return nil
	}
	f, err := strconv.ParseFloat(m, 64)
	if err != nil || f < 0 || f > 10000 {
		return nil
	}
	return &f
}

// parseYear reads a year from a date tag such as "2010-08-31".
func parseYear(s string) *int {
	s = strings.TrimSpace(s)
	if len(s) < 4 {
		return nil
	}
	y, err := strconv.Atoi(s[:4])
	if err != nil || y < 1000 || y > 3000 {
		return nil
	}
	return &y
}

// SortTitle is a title as it's filed: "The Way of Kings" under W.
func SortTitle(title string) string {
	t := strings.ToLower(strings.TrimSpace(title))
	for _, art := range []string{"the ", "a ", "an "} {
		if strings.HasPrefix(t, art) && len(t) > len(art) {
			return t[len(art):]
		}
	}
	return t
}

// SortAuthor files an author under their last name: "Brandon Sanderson"
// gives "sanderson brandon". Only the first of several authors counts, and
// a name already written "Last, First" is kept as it is.
func SortAuthor(author string) string {
	a := strings.TrimSpace(author)
	for _, sep := range []string{";", " & ", " and ", "/"} {
		if i := strings.Index(a, sep); i > 0 {
			a = a[:i]
		}
	}
	if i := strings.Index(a, ","); i > 0 {
		// "Sanderson, Brandon" or "Brandon Sanderson, Michael Kramer"?
		// One word before the comma means Last, First.
		if !strings.ContainsFunc(strings.TrimSpace(a[:i]), unicode.IsSpace) {
			return strings.ToLower(strings.TrimSpace(a[:i]) + " " + strings.TrimSpace(a[i+1:]))
		}
		a = a[:i]
	}
	words := strings.Fields(a)
	if len(words) < 2 {
		return strings.ToLower(a)
	}
	last := words[len(words)-1]
	// "Jr." and friends belong with the name before them.
	if l := strings.ToLower(strings.TrimSuffix(last, ".")); (l == "jr" || l == "sr" || l == "ii" || l == "iii") && len(words) > 2 {
		last = words[len(words)-2]
		words = append(words[:len(words)-2], words[len(words)-1])
	} else {
		words = words[:len(words)-1]
	}
	return strings.ToLower(last + " " + strings.Join(words, " "))
}

// firstTag returns the first non-empty tag among keys.
func firstTag(tags map[string]string, keys ...string) string {
	for _, k := range keys {
		if v := strings.TrimSpace(tags[k]); v != "" {
			return v
		}
	}
	return ""
}

// guess is what the scanner can tell from tags and folder names.
type guess struct {
	Title, Author, Narrator, Series, Description string
	SeriesIndex                                  *float64
	Year                                         *int
}

// guessFromPath reads Author/Series/NN - Title style paths. rel is the
// book's path relative to the library: a folder, or a .m4b file.
func guessFromPath(rel string, isFile bool) guess {
	name := path.Base(rel)
	if isFile {
		name = strings.TrimSuffix(name, path.Ext(name))
	}
	idx, title := splitIndex(name)
	g := guess{Title: title, SeriesIndex: idx}
	parents := strings.Split(path.Dir(rel), "/")
	if path.Dir(rel) == "." {
		parents = nil
	}
	switch {
	case len(parents) >= 2 && idx != nil:
		// Author/Series/03 - Title
		g.Author = cleanTitle(parents[len(parents)-2])
		g.Series = cleanTitle(parents[len(parents)-1])
	case len(parents) >= 1:
		// Author/Title
		g.Author = cleanTitle(parents[len(parents)-1])
	}
	if g.Series == "" {
		g.SeriesIndex = nil
	}
	return g
}

// guessFromTags reads the usual audiobook tags.
func guessFromTags(tags map[string]string, singleFile bool) guess {
	g := guess{
		Author:      firstTag(tags, "album_artist", "albumartist", "artist", "author", "writer"),
		Narrator:    firstTag(tags, "narrator", "narratedby", "composer", "performer"),
		Series:      cleanTitle(firstTag(tags, "series", "mvnm", "movementname", "show")),
		Description: firstTag(tags, "description", "synopsis", "desc", "comment", "lyrics"),
		Year:        parseYear(firstTag(tags, "date", "year", "originaldate", "original_year", "tdrl", "release_date")),
	}
	if singleFile {
		g.Title = cleanTitle(firstTag(tags, "album", "title"))
	} else {
		g.Title = cleanTitle(firstTag(tags, "album"))
	}
	if g.Series != "" {
		g.SeriesIndex = parseIndex(firstTag(tags, "series-part", "series_part", "seriespart", "mvin", "movement", "series_index", "episode_sort"))
	}
	return g
}

// merge prefers tags, then the path.
func merge(tags, fromPath guess) guess {
	g := tags
	if g.Title == "" {
		g.Title = fromPath.Title
	}
	if g.Author == "" {
		g.Author = fromPath.Author
	}
	if g.Series == "" && fromPath.Series != "" {
		g.Series, g.SeriesIndex = fromPath.Series, fromPath.SeriesIndex
	}
	if g.Series != "" && g.SeriesIndex == nil && fromPath.SeriesIndex != nil {
		g.SeriesIndex = fromPath.SeriesIndex
	}
	return g
}
