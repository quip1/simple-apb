// SPDX-License-Identifier: AGPL-3.0-or-later

package metadata

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

const audibleJSON = `{"products":[
 {"title":"Mistborn","authors":[{"name":"Someone Else"}],"series":[{"title":"Wrong","sequence":"9"}]},
 {"title":"The Final Empire","subtitle":"Mistborn, Book 1","authors":[{"name":"Brandon Sanderson"}],
  "narrators":[{"name":"Michael Kramer"}],"publisher_summary":"<p>For a thousand years &amp; more.</p>",
  "release_date":"2009-03-24","series":[{"title":"Mistborn","sequence":"1"}],
  "product_images":{"500":"https://example.invalid/500.jpg","1024":"https://example.invalid/1024.jpg"}}]}`

const googleJSON = `{"items":[{"volumeInfo":{"title":"Elantris","authors":["Brandon Sanderson"],
 "publishedDate":"2005-04-21","description":"A city.","imageLinks":{"thumbnail":"http://books.google.com/x&edge=curl"}}}]}`

func fakeServer(t *testing.T, body string, status int) *httptest.Server {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestAudible(t *testing.T) {
	a := &Audible{BaseURL: fakeServer(t, audibleJSON, 200).URL}
	res, err := Lookup(context.Background(), []Provider{a}, Query{Title: "The Final Empire", Author: "Brandon Sanderson"})
	if err != nil || res == nil {
		t.Fatalf("%v %v", res, err)
	}
	if res.Series != "Mistborn" || *res.SeriesIndex != 1 || res.Narrator != "Michael Kramer" ||
		res.Description != "For a thousand years & more." || *res.Year != 2009 || res.CoverURL != "https://example.invalid/1024.jpg" {
		t.Fatalf("%+v", res)
	}
}

func TestNoMatchForWrongAuthor(t *testing.T) {
	a := &Audible{BaseURL: fakeServer(t, audibleJSON, 200).URL}
	res, err := Lookup(context.Background(), []Provider{a}, Query{Title: "The Final Empire", Author: "Jane Austen"})
	if err != nil || res != nil {
		t.Fatalf("wrong author matched: %+v %v", res, err)
	}
	// Without an author, only an exact title will do.
	res, _ = Lookup(context.Background(), []Provider{a}, Query{Title: "Final Empire Something"})
	if res != nil {
		t.Fatalf("loose title matched: %+v", res)
	}
}

func TestFallbackAndErrors(t *testing.T) {
	down := &Audible{BaseURL: fakeServer(t, "oops", 500).URL}
	g := &GoogleBooks{BaseURL: fakeServer(t, googleJSON, 200).URL}
	res, err := Lookup(context.Background(), []Provider{down, g}, Query{Title: "Elantris", Author: "Sanderson"})
	if err != nil || res == nil || res.Source != "googlebooks" || res.CoverURL != "https://books.google.com/x" {
		t.Fatalf("%+v %v", res, err)
	}
	// Every provider down is an error (try again later), not "no match".
	if _, err := Lookup(context.Background(), []Provider{down}, Query{Title: "Elantris"}); err == nil {
		t.Fatal("expected an error when all providers fail")
	}
}

func TestTitleScore(t *testing.T) {
	if titleScore("The Way of Kings", "Way of Kings") != 1 {
		t.Fatal("articles should not matter")
	}
	if titleScore("Mistborn: The Final Empire", "Mistborn") != 1 {
		t.Fatal("subtitle should not matter")
	}
	if titleScore("Dune", "Children of Dune") >= 0.8 {
		t.Fatal("different books matched")
	}
}
