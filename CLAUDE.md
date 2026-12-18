# CLAUDE.md

Simple APB — a small self-hostable audiobook server (Go) and Android app. Owner: Jacob.

## Scope

0.7 is a deliberate rebuild for reliability (docs/DECISIONS.md, ADR-0060). It supersedes the scope of the old
build brief (`.local/BRIEF.md`). In scope: library folder scanning, metadata (tags → folder names → fill-only
online lookup), accounts, streaming, downloads, places and bookmarks synced across devices, sorting by author /
series order / read status. Anything else: ask, or log it under "Open questions" in `docs/DECISIONS.md`.

## Rules

- Simplicity is the feature. Prefer removing code to adding options. No new dependency without a reason in
  DECISIONS.md.
- **The sync rule is sacred:** places and bookmarks merge by newest `updated_at`, on the server
  (`internal/store/sync.go`) and on the phone (`data/Merge.kt`). Never add a code path that writes a place
  another way.
- Books are never deleted, only marked missing. A scan that finds nothing changes nothing.
- API changes: update `docs/API.md` in the same commit, and both clients' code (`internal/api`, `data/ApiClient.kt`).
- Library orders live in `server/internal/api/sort.go` and `android/.../data/Sorting.kt`; keep them identical.
- Permission rules live only in `server/internal/api/access.go`.
- Every file write in the server: `internal/fsutil` (temp → fsync → rename → fsync dir).
- Schema: append a migration to `internal/store/migrate.go`; never edit a shipped one.
- Every user-facing Android string goes in `res/values/strings.xml`.
- Keep `docs/ARCHITECTURE.md`, `docs/DECISIONS.md`, `docs/API.md`, `CHANGELOG.md` current.
- Public repo (AGPL-3.0): never commit secrets, tokens, personal hostnames or Jacob's LAN details.

## Commands

- Server: `cd server && gofmt -l . && go vet ./... && go test ./...` (needs ffmpeg)
- Android: `cd android && ./gradlew testDebugUnitTest assembleDebug`

## Conventions

- Go: gofmt, wrapped errors, no panics in handlers, `slog` without PII.
- Kotlin: official style, StateFlow/Flow from Room into Compose.
- Conventional Commits. New source files start with `SPDX-License-Identifier: AGPL-3.0-or-later`.
