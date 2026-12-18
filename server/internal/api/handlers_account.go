// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"errors"
	"net/http"
	"strconv"
	"strings"

	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/library"
	"github.com/quip1/simple-apb/server/internal/store"
)

type loginReq struct {
	Username string `json:"username"`
	Password string `json:"password"`
	Device   string `json:"device"`
}

func (s *Server) login(w http.ResponseWriter, r *http.Request) {
	var req loginReq
	if !readJSON(w, r, 16<<10, &req) {
		return
	}
	key := strings.ToLower(strings.TrimSpace(req.Username)) + "|" + clientIP(r)
	if !s.Limiter.Allow(key) {
		writeError(w, http.StatusTooManyRequests, "rate_limited", "too many failed sign-ins, wait 15 minutes")
		return
	}
	u, err := s.Store.UserByName(r.Context(), req.Username)
	if err != nil && !errors.Is(err, store.ErrNotFound) {
		s.internalError(w, r, err)
		return
	}
	hash := u.PasswordHash
	if err != nil {
		hash = auth.DummyHash()
	}
	if !auth.VerifyPassword(hash, req.Password) || err != nil {
		s.Limiter.Fail(key)
		writeError(w, http.StatusUnauthorized, "invalid_credentials", "wrong username or password")
		return
	}
	s.Limiter.Reset(key)
	tok, h, err := auth.NewToken()
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	if err := s.Store.CreateSession(r.Context(), u.ID, h, req.Device); err != nil {
		s.internalError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"token": tok, "user": u})
}

func (s *Server) logout(w http.ResponseWriter, r *http.Request) {
	if err := s.Store.DeleteSession(r.Context(), callerFrom(r.Context()).tokenHash); err != nil {
		s.internalError(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) me(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"user": callerFrom(r.Context()).user, "version": s.Version})
}

type passwordReq struct {
	Current string `json:"current"`
	New     string `json:"new"`
}

// changePassword sets a new password and signs out every other device.
func (s *Server) changePassword(w http.ResponseWriter, r *http.Request) {
	c := callerFrom(r.Context())
	var req passwordReq
	if !readJSON(w, r, 16<<10, &req) {
		return
	}
	if !auth.VerifyPassword(c.user.PasswordHash, req.Current) {
		writeError(w, http.StatusForbidden, "invalid_credentials", "the current password is wrong")
		return
	}
	if err := auth.CheckPassword(req.New); err != nil {
		writeError(w, http.StatusBadRequest, "weak_password", err.Error())
		return
	}
	hash, err := auth.HashPassword(req.New)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	if err := s.Store.SetPassword(r.Context(), c.user.ID, hash, c.tokenHash); err != nil {
		s.internalError(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) listUsers(w http.ResponseWriter, r *http.Request) {
	users, err := s.Store.ListUsers(r.Context())
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	if users == nil {
		users = []store.User{}
	}
	writeJSON(w, http.StatusOK, map[string]any{"users": users})
}

type createUserReq struct {
	Username string `json:"username"`
	Password string `json:"password"`
	IsAdmin  bool   `json:"is_admin"`
}

func (s *Server) createUser(w http.ResponseWriter, r *http.Request) {
	var req createUserReq
	if !readJSON(w, r, 16<<10, &req) {
		return
	}
	if err := auth.CheckPassword(req.Password); err != nil {
		writeError(w, http.StatusBadRequest, "weak_password", err.Error())
		return
	}
	hash, err := auth.HashPassword(req.Password)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	u, err := s.Store.CreateUser(r.Context(), req.Username, hash, req.IsAdmin)
	switch {
	case errors.Is(err, store.ErrUsernameTaken):
		writeError(w, http.StatusConflict, "username_taken", err.Error())
	case err != nil && strings.Contains(err.Error(), "username must"):
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
	case err != nil:
		s.internalError(w, r, err)
	default:
		writeJSON(w, http.StatusCreated, map[string]any{"user": u})
	}
}

func (s *Server) targetUser(w http.ResponseWriter, r *http.Request) (store.User, bool) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil {
		writeError(w, http.StatusNotFound, "not_found", "no such user")
		return store.User{}, false
	}
	u, err := s.Store.UserByID(r.Context(), id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "no such user")
		return u, false
	}
	if err != nil {
		s.internalError(w, r, err)
		return u, false
	}
	return u, true
}

func (s *Server) deleteUser(w http.ResponseWriter, r *http.Request) {
	u, ok := s.targetUser(w, r)
	if !ok {
		return
	}
	all, err := s.Store.ListUsers(r.Context())
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	if !canDeleteUser(u, all) {
		writeError(w, http.StatusConflict, "last_admin", "the last admin can't be deleted")
		return
	}
	if err := s.Store.DeleteUser(r.Context(), u.ID); err != nil {
		s.internalError(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// resetPassword sets a user's password and signs all their devices out.
func (s *Server) resetPassword(w http.ResponseWriter, r *http.Request) {
	u, ok := s.targetUser(w, r)
	if !ok {
		return
	}
	var req struct {
		Password string `json:"password"`
	}
	if !readJSON(w, r, 16<<10, &req) {
		return
	}
	if err := auth.CheckPassword(req.Password); err != nil {
		writeError(w, http.StatusBadRequest, "weak_password", err.Error())
		return
	}
	hash, err := auth.HashPassword(req.Password)
	if err != nil {
		s.internalError(w, r, err)
		return
	}
	if err := s.Store.SetPassword(r.Context(), u.ID, hash, ""); err != nil {
		s.internalError(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) scanStatus(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, s.Scanner.Status())
}

func (s *Server) startScan(w http.ResponseWriter, r *http.Request) {
	if err := s.ScanNow(); err != nil {
		if errors.Is(err, library.ErrBusy) {
			writeError(w, http.StatusConflict, "scan_running", err.Error())
			return
		}
		s.internalError(w, r, err)
		return
	}
	writeJSON(w, http.StatusAccepted, s.Scanner.Status())
}
