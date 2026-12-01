// SPDX-License-Identifier: AGPL-3.0-or-later

package sync

import "time"

// Step is one accepted progress write (a progress_events row): the device
// moved from FromMS to ToMS between StartedAt and EndedAt (its clock).
type Step struct {
	DeviceID           string
	FromMS, ToMS       int64
	StartedAt, EndedAt time.Time
}

// Place is where a stretch of listening ended.
type Place struct {
	PositionMS int64
	DeviceID   string
	At         time.Time
}

const (
	// placeGap: a pause longer than this ends a stretch of listening.
	placeGap = 30 * time.Minute
	// placeSlack: moves smaller than this are never a jump, and places
	// closer than this to each other (or to the current one) are one place.
	placeSlack int64 = 60_000
	// placeMinMS: a place this close to the start isn't worth going back to.
	placeMinMS int64 = 10_000
	// maxSpeed bounds how far plain listening can move in a given time.
	maxSpeed = 4
)

// EarlierPlaces turns accepted writes (oldest first) into the places a user
// might want to go back to, newest first (ADR-0058). Each stretch of
// listening on one device gives one place: where it ended. A stretch ends
// when another device writes, after a long pause, or at a jump: a move
// further than listening could explain, or backwards by more than a minute.
// Places within a minute of current (or of a newer place) are left out.
func EarlierPlaces(steps []Step, current int64, limit int) []Place {
	var ends []Place
	for i, s := range steps {
		if i > 0 && startsStretch(steps[i-1], s) {
			p := steps[i-1]
			ends = append(ends, Place{PositionMS: p.ToMS, DeviceID: p.DeviceID, At: p.EndedAt})
		}
	}
	if n := len(steps); n > 0 {
		p := steps[n-1]
		ends = append(ends, Place{PositionMS: p.ToMS, DeviceID: p.DeviceID, At: p.EndedAt})
	}
	var out []Place
	for i := len(ends) - 1; i >= 0 && len(out) < limit; i-- {
		e := ends[i]
		if e.PositionMS < placeMinMS || near(e.PositionMS, current) {
			continue
		}
		dup := false
		for _, o := range out {
			if near(o.PositionMS, e.PositionMS) {
				dup = true
				break
			}
		}
		if !dup {
			out = append(out, e)
		}
	}
	return out
}

func startsStretch(prev, s Step) bool {
	if s.DeviceID != prev.DeviceID || s.StartedAt.Sub(prev.EndedAt) > placeGap {
		return true
	}
	if !near(s.FromMS, prev.ToMS) {
		return true
	}
	moved := s.ToMS - s.FromMS
	elapsed := max(s.EndedAt.Sub(s.StartedAt).Milliseconds(), 0)
	return moved < -placeSlack || moved > elapsed*maxSpeed+placeSlack
}

func near(a, b int64) bool {
	d := a - b
	return d < placeSlack && d > -placeSlack
}
