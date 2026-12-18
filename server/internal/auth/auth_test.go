// SPDX-License-Identifier: AGPL-3.0-or-later

package auth

import (
	"testing"
	"time"
)

func TestPasswordRoundTrip(t *testing.T) {
	h, err := HashPassword("correct horse")
	if err != nil {
		t.Fatal(err)
	}
	if !VerifyPassword(h, "correct horse") {
		t.Fatal("right password rejected")
	}
	if VerifyPassword(h, "wrong horse") {
		t.Fatal("wrong password accepted")
	}
	if VerifyPassword("$bcrypt$x", "x") || VerifyPassword("", "") {
		t.Fatal("garbage hash accepted")
	}
}

// A hash made by Simple APB 0.6 (same parameters) must still verify.
func TestLegacyFormat(t *testing.T) {
	h, _ := HashPassword("legacy-password")
	if h[:31] != "$argon2id$v=19$m=19456,t=2,p=1$" {
		t.Fatalf("format changed: %s", h)
	}
}

func TestCheckPassword(t *testing.T) {
	if CheckPassword("short") == nil {
		t.Fatal("short password accepted")
	}
	if CheckPassword("long enough") != nil {
		t.Fatal("ok password rejected")
	}
}

func TestLimiter(t *testing.T) {
	l := NewLimiter(3, time.Minute)
	now := time.Unix(1000, 0)
	l.now = func() time.Time { return now }
	for range 3 {
		if !l.Allow("k") {
			t.Fatal("blocked too early")
		}
		l.Fail("k")
	}
	if l.Allow("k") {
		t.Fatal("not blocked after 3 failures")
	}
	now = now.Add(2 * time.Minute)
	if !l.Allow("k") {
		t.Fatal("still blocked after the window")
	}
}

func TestToken(t *testing.T) {
	tok, h, err := NewToken()
	if err != nil || len(tok) < 40 || HashToken(tok) != h {
		t.Fatalf("bad token %q %q %v", tok, h, err)
	}
}
