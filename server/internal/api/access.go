// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"errors"
	"net/http"

	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/store"
)

// Access rules, all of them:
//   - /api/health and /api/login are open.
//   - Everything else needs a signed-in device.
//   - Every signed-in user can see and play every book; places and
//     bookmarks are only ever read and written for the caller's own account.
//   - /api/admin/* needs an admin. The last admin can't be deleted.

type ctxKey struct{}

type caller struct {
	user      store.User
	tokenHash string
}

func callerFrom(ctx context.Context) caller {
	c, _ := ctx.Value(ctxKey{}).(caller)
	return c
}

func (s *Server) authenticate(w http.ResponseWriter, r *http.Request) (caller, bool) {
	tok := bearer(r)
	if tok == "" {
		writeError(w, http.StatusUnauthorized, "unauthorized", "sign in first")
		return caller{}, false
	}
	h := auth.HashToken(tok)
	u, err := s.Store.SessionUser(r.Context(), h)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusUnauthorized, "unauthorized", "this device is signed out")
		return caller{}, false
	}
	if err != nil {
		s.internalError(w, r, err)
		return caller{}, false
	}
	return caller{user: u, tokenHash: h}, true
}

// user wraps a handler that needs a signed-in device.
func (s *Server) user(h http.HandlerFunc) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, ok := s.authenticate(w, r)
		if !ok {
			return
		}
		h(w, r.WithContext(context.WithValue(r.Context(), ctxKey{}, c)))
	})
}

// admin wraps a handler that needs an admin.
func (s *Server) admin(h http.HandlerFunc) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, ok := s.authenticate(w, r)
		if !ok {
			return
		}
		if !c.user.IsAdmin {
			writeError(w, http.StatusForbidden, "forbidden", "only an admin can do that")
			return
		}
		h(w, r.WithContext(context.WithValue(r.Context(), ctxKey{}, c)))
	})
}

// canDeleteUser says whether target may be deleted, given all accounts.
func canDeleteUser(target store.User, all []store.User) bool {
	if !target.IsAdmin {
		return true
	}
	admins := 0
	for _, u := range all {
		if u.IsAdmin {
			admins++
		}
	}
	return admins > 1
}
