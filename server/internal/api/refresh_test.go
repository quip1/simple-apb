// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"testing"
	"time"
)

func TestRefreshLostReply(t *testing.T) { forEachDialect(t, testRefreshLostReply) }

// A phone whose refresh reply never arrived asks again with the old token.
// It must get the same new tokens, not lose its session (ADR-0057). Once the
// new tokens have been used, the old one is a stolen copy again.
func testRefreshLostReply(t *testing.T, h *harness) {
	secret := h.setupInstance()
	adminTok := h.adminLogin(secret)
	h.approvedUser(adminTok, "carol")
	r := h.do(nil, "POST", "/auth/login", map[string]any{"username": "carol", "password": "marble-canyon-whistle",
		"device": map[string]any{"device_id": "7b0f6a52-3c1e-4f43-9a0e-2d2b8f1c9e10", "device_name": "carol's phone",
			"platform": "android", "app_version": "1"}}, nil)
	expect(t, r, 200, "login")
	old := str(r.body, "tokens", "refresh_token")
	refresh := func(tok string) resp {
		t.Helper()
		return h.do(nil, "POST", "/auth/refresh", map[string]any{"refresh_token": tok}, nil)
	}

	// The reply to this refresh is "lost": the phone never sees these tokens.
	r = refresh(old)
	expect(t, r, 200, "first refresh")
	lost := str(r.body, "refresh_token")

	// An hour later it tries again with the old token and gets the same pair.
	h.srv.App().Auth.Now = func() time.Time { return time.Now().Add(time.Hour) }
	r = refresh(old)
	expect(t, r, 200, "retry after a lost reply")
	if str(r.body, "refresh_token") != lost {
		t.Fatal("a repeated refresh must hand over the same new refresh token")
	}
	h.srv.App().Auth.Now = nil
	access := str(r.body, "access_token")
	expect(t, h.do(nil, "GET", "/me", nil, bearer(access)), 200, "new access works")

	// The new tokens are now in use: the old token is a replay and revokes.
	h.srv.App().Auth.Now = func() time.Time { return time.Now().Add(2 * time.Hour) }
	expect(t, refresh(old), 401, "old token after the new ones were used")
	h.srv.App().Auth.Now = nil
	expect(t, h.do(nil, "GET", "/me", nil, bearer(access)), 401, "session revoked after replay")
	expect(t, refresh(lost), 401, "new refresh dead too")
}
