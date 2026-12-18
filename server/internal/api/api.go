// SPDX-License-Identifier: AGPL-3.0-or-later

// Package api is the server's HTTP interface: JSON under /api, documented
// in docs/API.md. Who may do what is decided in access.go and nowhere else.
package api

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"runtime/debug"
	"strings"
	"time"

	"github.com/quip1/simple-apb/server/internal/auth"
	"github.com/quip1/simple-apb/server/internal/library"
	"github.com/quip1/simple-apb/server/internal/store"
)

// Server holds what the handlers need.
type Server struct {
	Store   *store.Store
	Scanner *library.Scanner
	Limiter *auth.Limiter
	Log     *slog.Logger
	Version string
	// ScanNow starts a background scan; it's how the admin endpoint and the
	// periodic timer share one scanner.
	ScanNow func() error
}

// Handler returns the routes.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", s.root)
	mux.HandleFunc("GET /api/health", s.health)
	// 0.6's address for it: a 0.6 install that updates itself keeps 0.6's
	// compose file, whose healthcheck asks here, and would roll back without it.
	mux.HandleFunc("GET /api/v1/health", s.health)
	mux.HandleFunc("POST /api/login", s.login)
	mux.Handle("POST /api/logout", s.user(s.logout))
	mux.Handle("GET /api/me", s.user(s.me))
	mux.Handle("PUT /api/me/password", s.user(s.changePassword))
	mux.Handle("GET /api/books", s.user(s.listBooks))
	mux.Handle("GET /api/books/{id}", s.user(s.getBook))
	mux.Handle("GET /api/books/{id}/cover", s.user(s.cover))
	mux.Handle("GET /api/books/{id}/files/{index}", s.user(s.file))
	mux.Handle("POST /api/sync", s.user(s.sync))
	mux.Handle("GET /api/admin/users", s.admin(s.listUsers))
	mux.Handle("POST /api/admin/users", s.admin(s.createUser))
	mux.Handle("DELETE /api/admin/users/{id}", s.admin(s.deleteUser))
	mux.Handle("PUT /api/admin/users/{id}/password", s.admin(s.resetPassword))
	mux.Handle("GET /api/admin/scan", s.admin(s.scanStatus))
	mux.Handle("POST /api/admin/scan", s.admin(s.startScan))
	mux.HandleFunc("/api/", func(w http.ResponseWriter, r *http.Request) {
		writeError(w, http.StatusNotFound, "not_found", "no such endpoint")
	})
	return s.recoverAndLog(mux)
}

// apiError is the one error shape: {"error": {"code": ..., "message": ...}}.
// Clients show their own translated text for each code.
type apiError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, code, msg string) {
	writeJSON(w, status, map[string]apiError{"error": {Code: code, Message: msg}})
}

func (s *Server) internalError(w http.ResponseWriter, r *http.Request, err error) {
	s.Log.Error("request failed", "method", r.Method, "path", r.URL.Path, "err", err)
	writeError(w, http.StatusInternalServerError, "internal", "something went wrong on the server")
}

// readJSON decodes a request body of at most limit bytes.
func readJSON(w http.ResponseWriter, r *http.Request, limit int64, v any) bool {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, limit))
	if err := dec.Decode(v); err != nil {
		var tooBig *http.MaxBytesError
		if errors.As(err, &tooBig) {
			writeError(w, http.StatusRequestEntityTooLarge, "too_large", "request body is too large")
		} else {
			writeError(w, http.StatusBadRequest, "bad_request", "request body is not valid JSON: "+err.Error())
		}
		return false
	}
	if _, err := dec.Token(); err != io.EOF {
		writeError(w, http.StatusBadRequest, "bad_request", "request body has more than one JSON value")
		return false
	}
	return true
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *statusWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	return w.ResponseWriter.Write(b)
}

// Unwrap lets http.ResponseController reach the real writer.
func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// recoverAndLog turns a panic into a 500 instead of a dead server, and
// logs each request (no query strings, no bodies: nothing personal).
func (s *Server) recoverAndLog(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w}
		defer func() {
			if v := recover(); v != nil {
				if v == http.ErrAbortHandler {
					panic(v)
				}
				s.Log.Error("panic in handler", "path", r.URL.Path, "panic", fmt.Sprint(v), "stack", string(debug.Stack()))
				if sw.status == 0 {
					writeError(sw, http.StatusInternalServerError, "internal", "something went wrong on the server")
				}
			}
			level := slog.LevelDebug
			if sw.status >= 500 {
				level = slog.LevelWarn
			}
			s.Log.Log(r.Context(), level, "request", "method", r.Method, "path", r.URL.Path,
				"status", sw.status, "ms", time.Since(start).Milliseconds())
		}()
		next.ServeHTTP(sw, r)
	})
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func (s *Server) root(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	fmt.Fprintf(w, "Simple APB server %s is running.\nSign in from the Simple APB app with this address.\n", s.Version)
}

func (s *Server) health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "version": s.Version, "server_time": store.NowMS()})
}

func bearer(r *http.Request) string {
	h := r.Header.Get("Authorization")
	if len(h) > 7 && strings.EqualFold(h[:7], "bearer ") {
		return strings.TrimSpace(h[7:])
	}
	return ""
}
