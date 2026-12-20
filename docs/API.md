# Simple APB API (0.7)

JSON over HTTP. Every endpoint except `/api/health` and `/api/login` needs
`Authorization: Bearer <token>`. Times are Unix milliseconds. Errors always
look like:

```json
{"error": {"code": "invalid_credentials", "message": "wrong username or password"}}
```

Clients show their own (translated) text per `code`; `message` is for logs.

| Code | Status | Meaning |
|---|---|---|
| `unauthorized` | 401 | No token, or this device was signed out (password change, account deleted). |
| `forbidden` | 403 | Needs an admin. |
| `invalid_credentials` | 401/403 | Wrong username or password (403 for a wrong *current* password). |
| `rate_limited` | 429 | 5 failed sign-ins for this username from this address: wait 15 minutes. |
| `weak_password` | 400 | Passwords are 8 to 256 characters. |
| `username_taken` | 409 | |
| `last_admin` | 409 | The last admin can't be deleted. |
| `scan_running` | 409 | |
| `not_found` | 404 | |
| `bad_request`, `too_large` | 400, 413 | |
| `internal` | 500 | Logged on the server. |

## Accounts

`POST /api/login` `{"username", "password", "device"}` → `{"token", "user": {"id", "username", "is_admin"}}`.
The token lasts until sign-out, a password change or the account's deletion. There is no refresh step.

`POST /api/logout` → 204. `GET /api/me` → `{"user", "version"}`.

`PUT /api/me/password` `{"current", "new"}` → 204. Signs out every other device.

## Library

`GET /api/books?sort=author|series|title|added|recent|status` → `{"books": [Book], "server_time"}`.
Every account sees every book. Each book carries the caller's place:

```json
{"id": "b7a6b9d01d837ad2", "title": "The Final Empire", "author": "Brandon Sanderson",
 "narrator": "Michael Kramer", "series": "Mistborn", "series_index": 1, "year": 2006,
 "duration_ms": 88000000, "size_bytes": 512000000, "added_at": 0, "updated_at": 0,
 "author_sort": "sanderson brandon", "title_sort": "final empire", "has_cover": true,
 "status": "in_progress",
 "progress": {"book_id": "…", "position_ms": 120000, "finished": false, "updated_at": 0, "device": "Pixel 9"}}
```

Orders (the Android and Windows apps apply the same ones offline):

- `author`: author's last name, then each series in order (stand-alone books by title among them), then title. Default.
- `series`: series by name, books in series order; books outside a series last.
- `title`: ignoring a leading "The", "A", "An".
- `added`: newest first. `recent`: most recently listened first.
- `status`: in progress (most recent first), not started, finished.

`GET /api/books/{id}` → `{"book": Book + "description", "files": [{"index", "duration_ms", "size_bytes"}], "chapters": [{"title", "start_ms", "end_ms"}], "missing": false}`.
Chapters are on the book's timeline (all files end to end). A book whose files have gone from the library is
still returned, with `"missing": true`, so a device with a download can keep using it.

`GET /api/books/{id}/files/{index}` streams one file, with range requests.
`GET /api/books/{id}/cover` returns the cover image, or 404.

## Sync

`POST /api/sync`

```json
{"device": "Pixel 9",
 "progress":  [{"book_id", "position_ms", "finished", "updated_at", "device"}],
 "bookmarks": [{"id", "book_id", "position_ms", "note", "deleted", "updated_at"}]}
```

→ `{"progress": [all of the caller's], "bookmarks": [all, deletions included], "server_time"}`.

The rule: for each place (per book) and each bookmark (per id), **the version with the newest `updated_at` is
kept**; on a tie the server's stays. `updated_at` is when the listener was at that place, set by the device, and
the server lowers any time in the future to its own clock. So sending something twice, late, or out of order
always ends in the same state. Bookmark ids are made by the device (a UUID). A deleted bookmark is kept as
`"deleted": true` for 180 days so every device hears about it.

## Admin

| | |
|---|---|
| `GET /api/admin/users` | `{"users": [...]}` |
| `POST /api/admin/users` `{"username", "password", "is_admin"}` | 201 `{"user"}` |
| `DELETE /api/admin/users/{id}` | 204 |
| `PUT /api/admin/users/{id}/password` `{"password"}` | 204; signs the account out everywhere |
| `GET /api/admin/scan` | scan status |
| `POST /api/admin/scan` | 202; starts a scan |

## Health

`GET /api/health` → `{"ok": true, "version", "server_time"}`. Open; used by the app to check an address.
Also answered at `GET /api/v1/health`, 0.6's address, for 0.6 compose files' healthchecks.
