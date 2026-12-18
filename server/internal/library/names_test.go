// SPDX-License-Identifier: AGPL-3.0-or-later

package library

import (
	"sort"
	"testing"
)

func TestNaturalLess(t *testing.T) {
	in := []string{"Part 10.mp3", "part 2.mp3", "Part 1.mp3", "intro.mp3", "Part 02b.mp3"}
	sort.Slice(in, func(i, j int) bool { return naturalLess(in[i], in[j]) })
	want := []string{"intro.mp3", "Part 1.mp3", "part 2.mp3", "Part 02b.mp3", "Part 10.mp3"}
	for i := range want {
		if in[i] != want[i] {
			t.Fatalf("got %v", in)
		}
	}
}

func TestSplitIndex(t *testing.T) {
	cases := []struct {
		in    string
		idx   float64
		title string
	}{
		{"03 - The Hero of Ages", 3, "The Hero of Ages"},
		{"1. The Final Empire", 1, "The Final Empire"},
		{"Book 2 - The Well of Ascension", 2, "The Well of Ascension"},
		{"Vol. 4: Something", 4, "Something"},
		{"2.5 - Novella", 2.5, "Novella"},
		{"The Way of Kings (Book 1)", 1, "The Way of Kings (Book 1)"},
		{"The Way of Kings", -1, "The Way of Kings"},
		{"1984", -1, "1984"},
	}
	for _, c := range cases {
		idx, title := splitIndex(c.in)
		got := -1.0
		if idx != nil {
			got = *idx
		}
		if got != c.idx || title != c.title {
			t.Errorf("splitIndex(%q) = %v, %q; want %v, %q", c.in, got, title, c.idx, c.title)
		}
	}
}

func TestGuessFromPath(t *testing.T) {
	g := guessFromPath("Brandon Sanderson/Mistborn/02 - The Well of Ascension", false)
	if g.Author != "Brandon Sanderson" || g.Series != "Mistborn" || g.SeriesIndex == nil || *g.SeriesIndex != 2 || g.Title != "The Well of Ascension" {
		t.Fatalf("%+v", g)
	}
	g = guessFromPath("Andy Weir/Project Hail Mary.m4b", true)
	if g.Author != "Andy Weir" || g.Series != "" || g.Title != "Project Hail Mary" {
		t.Fatalf("%+v", g)
	}
	// A genre folder above the author isn't taken for a series without a number.
	g = guessFromPath("Fantasy/Some Author/A Book", false)
	if g.Author != "Some Author" || g.Series != "" {
		t.Fatalf("%+v", g)
	}
	g = guessFromPath("Loose.mp3", true)
	if g.Author != "" || g.Title != "Loose" {
		t.Fatalf("%+v", g)
	}
}

func TestSortAuthor(t *testing.T) {
	cases := map[string]string{
		"Brandon Sanderson":                 "sanderson brandon",
		"Sanderson, Brandon":                "sanderson brandon",
		"J. R. R. Tolkien":                  "tolkien j. r. r.",
		"Martin Luther King Jr.":            "king martin luther jr.",
		"Terry Pratchett & Neil Gaiman":     "pratchett terry",
		"Brandon Sanderson, Michael Kramer": "sanderson brandon",
		"Homer":                             "homer",
		"":                                  "",
	}
	for in, want := range cases {
		if got := SortAuthor(in); got != want {
			t.Errorf("SortAuthor(%q) = %q, want %q", in, got, want)
		}
	}
	if SortTitle("The Way of Kings") != "way of kings" || SortTitle("A") != "a" {
		t.Fatal("SortTitle")
	}
}
