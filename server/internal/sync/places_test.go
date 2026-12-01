// SPDX-License-Identifier: AGPL-3.0-or-later

package sync

import (
	"testing"
	"time"
)

func TestEarlierPlaces(t *testing.T) {
	t0 := time.Date(2026, 11, 1, 20, 0, 0, 0, time.UTC)
	at := func(min int) time.Time { return t0.Add(time.Duration(min) * time.Minute) }
	const m = 60_000
	steps := []Step{
		// Phone listens from 10 to 40 minutes, in 15-minute writes.
		{"phone", 10 * m, 25 * m, at(0), at(15)},
		{"phone", 25 * m, 40 * m, at(15), at(30)},
		// A mis-tap jumps to 2 hours in: the place before it must be kept.
		{"phone", 40 * m, 120 * m, at(30), at(30)},
		{"phone", 120 * m, 121 * m, at(30), at(31)},
		// The next day the laptop starts from where it thinks the book is.
		{"laptop", 300 * m, 300 * m, at(1440), at(1440)},
		{"laptop", 300 * m, 330 * m, at(1440), at(1470)},
	}
	got := EarlierPlaces(steps, 330*m, 20)
	want := []int64{121 * m, 40 * m}
	if len(got) != len(want) {
		t.Fatalf("got %+v", got)
	}
	for i, p := range got {
		if p.PositionMS != want[i] {
			t.Fatalf("place %d: got %d, want %d (%+v)", i, p.PositionMS, want[i], got)
		}
	}
	if got[0].DeviceID != "phone" || !got[0].At.Equal(at(31)) {
		t.Fatalf("newest place: %+v", got[0])
	}
	if p := EarlierPlaces(steps, 330*m, 1); len(p) != 1 {
		t.Fatalf("limit: %+v", p)
	}
	// Going backwards a long way is a jump too; a restart at 0:00 isn't offered.
	back := []Step{
		{"phone", 50 * m, 60 * m, at(0), at(10)},
		{"phone", 60 * m, 0, at(10), at(10)},
		{"phone", 0, 5_000, at(10), at(10)},
	}
	if p := EarlierPlaces(back, 5_000, 20); len(p) != 1 || p[0].PositionMS != 60*m {
		t.Fatalf("backwards jump: %+v", p)
	}
	if p := EarlierPlaces(nil, 0, 20); len(p) != 0 {
		t.Fatalf("no history: %+v", p)
	}
}
