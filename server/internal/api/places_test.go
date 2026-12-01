// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/quip1/simple-apb/server/internal/store"
)

func TestPlaceHistory(t *testing.T) { forEachDialect(t, testPlaceHistory) }

// A mis-tap moves the place far ahead; the place before it is offered back (ADR-0058).
func testPlaceHistory(t *testing.T, h *harness) {
	ctx := context.Background()
	secret := h.setupInstance()
	adminTok := h.adminLogin(secret)
	daveID, _ := h.approvedUser(adminTok, "dave")
	db := h.srv.App().DB
	bookID, err := store.InsertBook(ctx, db, &store.NewBook{Meta: store.BookMeta{Title: "Long Book", Authors: []string{"A"}},
		FolderPath: h.bookFolder("x/Long Book"), Origin: "scan", Status: "ready", DurationMS: 10 * 3600_000, Checksum: "c-places"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.CreateDistribution(ctx, db, bookID, "user", daveID, "", ""); err != nil {
		t.Fatal(err)
	}
	phoneID := uuid.NewString()
	phone := h.deviceLogin("dave", phoneID, "android")
	path := "/me/progress/" + bookID
	t0 := time.Now().Add(-time.Hour)
	put := func(min, at int) {
		t.Helper()
		body := map[string]any{"position_ms": min * 60_000, "device_id": phoneID, "client_ts": ts(t0.Add(time.Duration(at) * time.Minute)), "speed": 1}
		if r := h.do(nil, "PUT", path, body, bearer(phone)); r.status != 200 || r.body["applied"] != true {
			t.Fatalf("put %d: %s", min, r.raw)
		}
	}
	r := h.do(nil, "GET", path+"/history", nil, bearer(phone))
	expect(t, r, 200, "empty history")
	if items, _ := r.body["items"].([]any); len(items) != 0 {
		t.Fatalf("no writes yet: %s", r.raw)
	}
	put(30, 0)
	put(45, 15)
	put(300, 16) // the mis-tap
	r = h.do(nil, "GET", path+"/history", nil, bearer(phone))
	expect(t, r, 200, "history")
	items, _ := r.body["items"].([]any)
	if len(items) != 1 {
		t.Fatalf("want the place before the jump: %s", r.raw)
	}
	first := items[0].(map[string]any)
	if first["position_ms"].(float64) != 45*60_000 || first["device_name"] != "dave's android" {
		t.Fatalf("earlier place: %s", r.raw)
	}
	// The laptop was offline since before all that and saved 8:00:00: a conflict.
	// Dave keeps the phone's place, and the laptop's is still offered back.
	laptopID := uuid.NewString()
	laptop := h.deviceLogin("dave", laptopID, "windows")
	before := t0.Add(-2 * time.Hour)
	body := map[string]any{"position_ms": 480 * 60_000, "device_id": laptopID, "client_ts": ts(t0.Add(20 * time.Minute)),
		"speed": 1, "last_synced_at": ts(before)}
	r = h.do(nil, "PUT", path, body, bearer(laptop))
	expect(t, r, 409, "conflict")
	body["position_ms"], body["resolution"] = 300*60_000, str(r.body, "conflict_id")
	expect(t, h.do(nil, "PUT", path, body, bearer(laptop)), 200, "keep the phone's place")
	r = h.do(nil, "GET", path+"/history", nil, bearer(phone))
	found := false
	for _, it := range items0(r) {
		if it["position_ms"].(float64) == 480*60_000 {
			found = true
		}
	}
	if !found {
		t.Fatalf("the place that lost the conflict must be offered back: %s", r.raw)
	}

	// Someone who can't see the book can't see its places.
	_, eve := h.approvedUser(adminTok, "eve")
	expect(t, h.do(nil, "GET", path+"/history", nil, bearer(eve)), 404, "another user's book")
}

func items0(r resp) []map[string]any {
	raw, _ := r.body["items"].([]any)
	out := make([]map[string]any, 0, len(raw))
	for _, x := range raw {
		out = append(out, x.(map[string]any))
	}
	return out
}
