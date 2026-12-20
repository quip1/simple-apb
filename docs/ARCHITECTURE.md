# Architecture (0.7)

Three programs: a Go server that owns the library, and an Android app and a Windows app that play it, online or off.

## Server (`server/`)

One binary, one SQLite file, ffmpeg's `ffprobe` and `ffmpeg` on the path.

| Package | Does |
|---|---|
| `cmd/simpleapb` | `serve` and the admin commands (`user`, `scan`, `backup`, `lookup`, `import-legacy`); settings from `SIMPLEAPB_*` variables; scan timer, daily backup |
| `internal/store` | All SQL. One writer connection plus a read-only pool, WAL, `synchronous=FULL`; schema in `migrate.go` |
| `internal/library` | The scanner: finds books, reads tags with ffprobe, folder-name fallback, covers, move detection, missing books |
| `internal/metadata` | Fill-only online lookup: Audible catalog, then Google Books |
| `internal/api` | HTTP handlers; `access.go` holds every permission rule |
| `internal/auth` | argon2id passwords, device tokens, sign-in rate limiter |
| `internal/legacy` | One-shot import from a 0.6 database |
| `internal/fsutil` | The one way files are written: temp, fsync, rename, fsync dir |

### Data

`users`, `sessions` (token hashes), `books` + `book_files` + `chapters` (rebuilt by the scanner), and the two
things that are precious: `progress` (one row per user per book) and `bookmarks`. Books are never deleted,
only marked `missing`, so a place survives a disk that didn't mount or a folder being reorganised.

### Scanning

Walk the library → group audio files into books (`.m4b` = one book; a folder of other audio = one book) →
skip books whose files are unchanged (size + mtime signature) or changed in the last minute → ffprobe the rest
(and, where ffprobe only guessed a file's length, measure it exactly; ADR-0069) → tags, then folder names (`Author/Series/03 - Title`) → save → mark books not found as missing (unless the
whole library looks empty) → look up books not yet looked up, one a second.

## Android (`android/`)

One module, package `org.simpleapb.app`.

| Path | Does |
|---|---|
| `data/Repository.kt` | Everything the screens do with data. Writes go to Room first, then a sync is scheduled |
| `data/Db.kt` | Room: books (with files/chapters as JSON), places, bookmarks, downloads, phone-folder books, hidden books |
| `data/LocalBooks.kt` | The phone folder's rules: files → books and names (as the server's scanner), matching a copy to a server book |
| `data/LocalLibrary.kt` | Reads the phone's audiobook folder (Storage Access Framework, read-only), tags and lengths, covers |
| `data/Merge.kt` | The sync rule (newest `updatedAt` wins), mirrored from the server |
| `data/Sorting.kt` | Library orders and groups, mirrored from `server/internal/api/sort.go` |
| `data/ApiClient.kt` | OkHttp + kotlinx.serialization; `AuthInterceptor` adds the token to requests to the server only |
| `sync/SyncWorker.kt` | WorkManager: sends unsent places/bookmarks, retries with backoff, every 30 min too |
| `sync/DownloadWorker.kt` | Resumable downloads to `filesDir/books/<id>/`, size-checked before use |
| `player/PlaybackService.kt` | Media3 `MediaSessionService`: one ExoPlayer, notification, lock screen, headset; saves places; "next"/"previous" from outside are 30 s / 10 s skips in book time (ADR-0069) |
| `player/PlayerConnection.kt` | The screens' `MediaController`, in book time; sleep timer |
| `ui/` | Compose screens: sign-in, library (Home / Authors / Series / All), book, player, settings |

### Places

When playback starts, the player first syncs (up to 3 s) and jumps to the newest place if another device made
it; it doesn't save at that moment (ADR-0068). It then saves the position every 10 s while playing and on pause,
seek and stop, only when it has moved, stamped with the time the listener was there (on the server's clock, as
measured at each sync). Each save marks the row unsent; `SyncWorker` sends unsent rows,
and the server's reply is merged with the same rule. A newer save made during a sync stays unsent. Signing out,
or being signed out by the server, keeps every unsent row for the next sign-in.

### Offline mode (ADR-0071)

Chosen in Settings, or entered by itself when a server call fails and the server then doesn't answer its health
check within 5 s. In offline mode no call reaches the server: places and bookmarks are saved as always (unsent,
stamped with the time you were there), sync and downloads wait, and the library shows only what plays here:
downloaded books and books in the phone's audiobook folder. It lasts until the user resyncs (banner or Settings):
refresh the library, match the phone folder's books to it, then sync; the server keeps the newest of each place.
In automatic offline mode the app looks every 30 s whether the server answers, to offer the resync.

A book in the phone folder that is a copy of a server book (same title, same author, length within 3%) shares
the server book's id, so its place is that book's place. Others get a `local-…` id; their places stay on the
phone and are never sent. If a later match is found, its place and bookmarks move to the server id, the newer
place winning as everywhere. Playback prefers the phone folder's copy, then downloads, then the server.

Hiding is per phone: long-press → "Mark finished and hide" marks the book finished (a place, synced) and hides it
from Home and the lists; the Hidden filter shows hidden books, where long-press unhides.

## Windows (`desktop/`, ADR-0072)

A Tauri 2 app: a small Rust shell (`src-tauri/`) around web code (`src/`, Preact + TypeScript) shown in
Windows' WebView2. The web code is the app; the shell does only what a web page can't.

| Path | Does |
|---|---|
| `src-tauri/src/lib.rs` | Commands the web code calls; window close waits for the place to be saved; checks for updates at start |
| `src-tauri/src/store.rs` | The state file `simpleapb-0.7.json` in the app's data folder, written temp → fsync → rename; download folders |
| `src-tauri/src/net.rs` | Carries API calls to the server (5 s to connect, 10 s of silence, 30 s in all) |
| `src-tauri/src/downloads.rs` | `books/<id>/<index>.audio`: `.part` files resumed with range requests, size-checked, `done.json` when complete |
| `src-tauri/src/media.rs` | The `media:` address for `<audio>` and covers: from disk if downloaded, else from the server in ≤ 4 MB ranges with the token; covers kept for offline |
| `src/repo.ts` | Everything the screens do with data (the phone's `Repository.kt`): sign-in, library, places, sync, offline mode, downloads |
| `src/player.ts` | One `<audio>` element over the book's files, in book time; place saving as on the phone; Windows media keys via Media Session |
| `src/logic/merge.ts` | The sync rule, mirrored from the server |
| `src/logic/sorting.ts` | Library orders and groups, identical to `sort.go` and `Sorting.kt` |
| `src/logic/timeline.ts`, `resume.ts` | Book time over files; whether to jump at the start of play; server clock offset; address tidying |
| `src/ui/` | Screens: sign-in, Home, Library (Authors / Series / All), book, player bar, settings |
| `src/strings.ts` | Every word the app shows |

Places follow the phone's rules exactly ("Places" above): no save as playback starts, a sync of up to 3 s and a
jump if another device has a newer place, then saves every 10 s and on pause, seek, end and closing the window.
Moving from one file to the next is never saved as a place by itself. Offline mode is the phone's (above),
without the phone folder: offline, the library shows downloaded books. Hidden books are per computer.
Right-click on a book is the phone's long-press menu.

Updates: the app checks `latest.json` on the newest GitHub release at start and offers the update in Settings;
the installer is signed with the updater key from 0.6, so 0.6 installs update themselves too.
