// SPDX-License-Identifier: AGPL-3.0-or-later

package metadata

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
)

// Audible searches Audible's public catalog, which knows audiobook series
// and their order, narrators and covers.
type Audible struct {
	// BaseURL is the catalog for a region, e.g. https://api.audible.com.
	BaseURL string
}

var audibleHosts = map[string]string{
	"us": "api.audible.com", "uk": "api.audible.co.uk", "ca": "api.audible.ca",
	"au": "api.audible.com.au", "de": "api.audible.de", "fr": "api.audible.fr",
	"it": "api.audible.it", "es": "api.audible.es", "in": "api.audible.in", "jp": "api.audible.co.jp",
}

// AudibleRegion returns the provider for a region code ("us", "uk", ...).
func AudibleRegion(region string) (*Audible, error) {
	h, ok := audibleHosts[region]
	if !ok {
		return nil, fmt.Errorf("unknown Audible region %q", region)
	}
	return &Audible{BaseURL: "https://" + h}, nil
}

// Name implements Provider.
func (a *Audible) Name() string { return "audible" }

type audibleResp struct {
	Products []struct {
		Title            string                  `json:"title"`
		Authors          []struct{ Name string } `json:"authors"`
		Narrators        []struct{ Name string } `json:"narrators"`
		PublisherSummary string                  `json:"publisher_summary"`
		ReleaseDate      string                  `json:"release_date"`
		Series           []struct {
			Title    string `json:"title"`
			Sequence string `json:"sequence"`
		} `json:"series"`
		ProductImages map[string]string `json:"product_images"`
	} `json:"products"`
}

// Search implements Provider.
func (a *Audible) Search(ctx context.Context, q Query) ([]Result, error) {
	v := url.Values{}
	v.Set("num_results", "10")
	v.Set("products_sort_by", "Relevance")
	v.Set("title", mainTitle(q.Title))
	if q.Author != "" {
		v.Set("author", q.Author)
	}
	v.Set("response_groups", "contributors,media,product_desc,product_attrs,series")
	v.Set("image_sizes", "500,1024")
	data, err := getJSON(ctx, a.BaseURL+"/1.0/catalog/products?"+v.Encode(), 4<<20)
	if err != nil {
		return nil, err
	}
	var resp audibleResp
	if err := json.Unmarshal(data, &resp); err != nil {
		return nil, fmt.Errorf("read audible response: %w", err)
	}
	out := make([]Result, 0, len(resp.Products))
	for _, p := range resp.Products {
		r := Result{Title: p.Title, Description: plainText(p.PublisherSummary), Year: parseYear(p.ReleaseDate)}
		for _, au := range p.Authors {
			r.Authors = append(r.Authors, au.Name)
		}
		if len(p.Narrators) > 0 {
			r.Narrator = p.Narrators[0].Name
		}
		if len(p.Series) > 0 {
			r.Series = p.Series[0].Title
			r.SeriesIndex = parseFloat(p.Series[0].Sequence)
		}
		if u := p.ProductImages["1024"]; u != "" {
			r.CoverURL = u
		} else {
			r.CoverURL = p.ProductImages["500"]
		}
		out = append(out, r)
	}
	return out, nil
}
