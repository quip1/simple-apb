// SPDX-License-Identifier: AGPL-3.0-or-later

// Package auth handles passwords (argon2id, the same PHC format as Simple APB
// 0.6 so imported accounts keep their passwords), device tokens and the login
// rate limiter.
//
// A device token is 32 random bytes handed out once at sign-in. The server
// keeps only its SHA-256. It never expires on its own: it ends when the device
// signs out, the password changes or the account is deleted. There is no
// refresh step, so there is nothing to lose half-way through.
package auth

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"golang.org/x/crypto/argon2"
)

const (
	argonMemoryKiB = 19 * 1024
	argonTime      = 2
	argonThreads   = 1
	argonKeyLen    = 32
	argonSaltLen   = 16

	// MinPasswordLength is the shortest password accepted.
	MinPasswordLength = 8
	maxPasswordBytes  = 256
)

// ErrWeakPassword is returned for passwords outside the length limits.
var ErrWeakPassword = fmt.Errorf("password must be %d to %d characters", MinPasswordLength, maxPasswordBytes)

// CheckPassword applies the (deliberately small) password policy.
func CheckPassword(pw string) error {
	if utf8.RuneCountInString(pw) < MinPasswordLength || len(pw) > maxPasswordBytes {
		return ErrWeakPassword
	}
	return nil
}

// HashPassword returns a PHC-format argon2id hash.
func HashPassword(pw string) (string, error) {
	salt := make([]byte, argonSaltLen)
	if _, err := rand.Read(salt); err != nil {
		return "", fmt.Errorf("read salt: %w", err)
	}
	key := argon2.IDKey([]byte(pw), salt, argonTime, argonMemoryKiB, argonThreads, argonKeyLen)
	enc := base64.RawStdEncoding
	return fmt.Sprintf("$argon2id$v=%d$m=%d,t=%d,p=%d$%s$%s",
		argon2.Version, argonMemoryKiB, argonTime, argonThreads,
		enc.EncodeToString(salt), enc.EncodeToString(key)), nil
}

// VerifyPassword checks pw against a PHC argon2id hash in constant time.
func VerifyPassword(hash, pw string) bool {
	parts := strings.Split(hash, "$")
	if len(parts) != 6 || parts[1] != "argon2id" {
		return false
	}
	var (
		version    int
		mem, iters uint32
		threads    uint8
	)
	if _, err := fmt.Sscanf(parts[2], "v=%d", &version); err != nil || version != argon2.Version {
		return false
	}
	if _, err := fmt.Sscanf(parts[3], "m=%d,t=%d,p=%d", &mem, &iters, &threads); err != nil {
		return false
	}
	// Refuse absurd parameters from a tampered or foreign hash.
	if mem == 0 || mem > 1<<20 || iters == 0 || iters > 16 || threads == 0 {
		return false
	}
	enc := base64.RawStdEncoding
	salt, err := enc.DecodeString(parts[4])
	if err != nil {
		return false
	}
	want, err := enc.DecodeString(parts[5])
	if err != nil || len(want) == 0 {
		return false
	}
	got := argon2.IDKey([]byte(pw), salt, iters, mem, threads, uint32(len(want)))
	return subtle.ConstantTimeCompare(got, want) == 1
}

// DummyHash is verified against when a username doesn't exist, so the time a
// login takes doesn't reveal which usernames exist.
var DummyHash = sync.OnceValue(func() string {
	h, _ := HashPassword("not-a-real-password-only-for-timing")
	return h
})

// NewToken returns a fresh device token and the hash to store for it.
func NewToken() (token, hash string, err error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", "", fmt.Errorf("read token: %w", err)
	}
	token = base64.RawURLEncoding.EncodeToString(b)
	return token, HashToken(token), nil
}

// HashToken is how a token is looked up: only its SHA-256 is stored.
func HashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

// ErrLimited means too many failed sign-ins; try again later.
var ErrLimited = errors.New("too many failed sign-ins, try again later")

// Limiter counts failed sign-ins per key (username and client address) and
// blocks a key for a while after too many. It lives in memory: a restart
// forgets it, which is fine for a home server.
type Limiter struct {
	mu      sync.Mutex
	max     int
	window  time.Duration
	entries map[string]*limitEntry
	now     func() time.Time
}

type limitEntry struct {
	fails int
	first time.Time
}

// NewLimiter allows max failures per key in each window.
func NewLimiter(max int, window time.Duration) *Limiter {
	return &Limiter{max: max, window: window, entries: map[string]*limitEntry{}, now: time.Now}
}

// Allow reports whether key may try to sign in now.
func (l *Limiter) Allow(key string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	e, ok := l.entries[key]
	if !ok {
		return true
	}
	if l.now().Sub(e.first) > l.window {
		delete(l.entries, key)
		return true
	}
	return e.fails < l.max
}

// Fail records a failed attempt.
func (l *Limiter) Fail(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	e, ok := l.entries[key]
	if !ok || now.Sub(e.first) > l.window {
		e = &limitEntry{first: now}
		l.entries[key] = e
	}
	e.fails++
	if len(l.entries) > 10000 { // bound memory under a flood
		for k, v := range l.entries {
			if now.Sub(v.first) > l.window {
				delete(l.entries, k)
			}
		}
	}
}

// Reset forgets a key after a successful sign-in.
func (l *Limiter) Reset(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.entries, key)
}
