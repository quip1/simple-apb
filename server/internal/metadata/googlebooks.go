// SPDX-License-Identifier: AGPL-3.0-or-later

package metadata

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"strings"
)

// GoogleBooks searches the Google Books catalog (no key needed for light use).
type GoogleBooks struct {
	BaseURL string // https://www.googleapis.com
}

// Name implements Provider.
func (g *GoogleBooks) Name() string { return "googlebooks" }

type googleResp struct {
	Items []struct {
		VolumeInfo struct {
			Title         string            `json:"title"`
			Authors       []string          `json:"authors"`
			PublishedDate string            `json:"publishedDate"`
			Description   string            `json:"description"`
			ImageLinks    map[string]string `json:"imageLinks"`
		} `json:"volumeInfo"`
	} `json:"items"`
}

// Search implements Provider.
func (g *GoogleBooks) Search(ctx context.Context, q Query) ([]Result, error) {
	query := "intitle:" + mainTitle(q.Title)
	if q.Author != "" {
		query += " inauthor:" + q.Author
	}
	u := g.BaseURL + "/books/v1/volumes?maxResults=10&printType=books&q=" + url.QueryEscape(query)
	data, err := getJSON(ctx, u, 4<<20)
	if err != nil {
		return nil, err
	}
	var resp googleResp
	if err := json.Unmarshal(data, &resp); err != nil {
		return nil, fmt.Errorf("read google books response: %w", err)
	}
	out := make([]Result, 0, len(resp.Items))
	for _, it := range resp.Items {
		vi := it.VolumeInfo
		r := Result{Title: vi.Title, Authors: vi.Authors, Description: plainText(vi.Description), Year: parseYear(vi.PublishedDate)}
		cover := vi.ImageLinks["thumbnail"]
		if cover == "" {
			cover = vi.ImageLinks["smallThumbnail"]
		}
		if cover != "" {
			cover = strings.Replace(cover, "http://", "https://", 1)
			cover = strings.Replace(cover, "&edge=curl", "", 1)
		}
		r.CoverURL = cover
		out = append(out, r)
	}
	return out, nil
}
