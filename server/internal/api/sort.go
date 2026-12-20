// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"cmp"
	"slices"
	"strings"
)

// Sort orders for GET /api/books. The apps apply the same rules to their
// offline copies (android/.../data/Sorting.kt, desktop/src/logic/sorting.ts);
// keep the three in step.
const (
	SortAuthor = "author" // by author's last name, then each series in order, then title
	SortSeries = "series" // series by name, books in series order; books outside a series last
	SortTitle  = "title"
	SortAdded  = "added"  // newest first
	SortRecent = "recent" // most recently listened first, then the rest by title
	SortStatus = "status" // in progress (most recent first), not started (by author), finished
)

var validSort = map[string]bool{SortAuthor: true, SortSeries: true, SortTitle: true, SortAdded: true, SortRecent: true, SortStatus: true}

// seriesIndex orders books with no position after numbered ones.
func seriesIndex(b bookItem) float64 {
	if b.SeriesIndex == nil {
		return 1e9
	}
	return *b.SeriesIndex
}

// byAuthor: author, then the series (or the title for a stand-alone book),
// then position in the series, then title.
func byAuthor(a, b bookItem) int {
	return cmp.Or(
		cmp.Compare(a.AuthorSort, b.AuthorSort),
		cmp.Compare(groupKey(a), groupKey(b)),
		cmp.Compare(seriesIndex(a), seriesIndex(b)),
		cmp.Compare(a.TitleSort, b.TitleSort),
		cmp.Compare(a.ID, b.ID),
	)
}

func groupKey(b bookItem) string {
	if b.Series != "" {
		return strings.ToLower(b.Series)
	}
	return b.TitleSort
}

func lastListened(b bookItem) int64 {
	if b.Progress == nil {
		return 0
	}
	return b.Progress.UpdatedAt
}

var statusRank = map[string]int{"in_progress": 0, "not_started": 1, "finished": 2}

func sortBooks(items []bookItem, mode string) {
	slices.SortStableFunc(items, func(a, b bookItem) int {
		switch mode {
		case SortSeries:
			aNo, bNo := a.Series == "", b.Series == ""
			if aNo != bNo {
				if aNo {
					return 1
				}
				return -1
			}
			return cmp.Or(
				cmp.Compare(strings.ToLower(a.Series), strings.ToLower(b.Series)),
				cmp.Compare(seriesIndex(a), seriesIndex(b)),
				byAuthor(a, b),
			)
		case SortTitle:
			return cmp.Or(cmp.Compare(a.TitleSort, b.TitleSort), byAuthor(a, b))
		case SortAdded:
			return cmp.Or(cmp.Compare(b.AddedAt, a.AddedAt), byAuthor(a, b))
		case SortRecent:
			return cmp.Or(cmp.Compare(lastListened(b), lastListened(a)), cmp.Compare(a.TitleSort, b.TitleSort), byAuthor(a, b))
		case SortStatus:
			if c := cmp.Compare(statusRank[a.Status], statusRank[b.Status]); c != 0 {
				return c
			}
			if a.Status != "not_started" {
				if c := cmp.Compare(lastListened(b), lastListened(a)); c != 0 {
					return c
				}
			}
			return byAuthor(a, b)
		default:
			return byAuthor(a, b)
		}
	})
}
