# Decisions

Short records of the choices behind 0.7. Decisions ADR-0001 to ADR-0059 belong to the 0.6 design and live in
git history (tag `v0.6.5`, `docs/DECISIONS.md`).

## ADR-0060 — Rebuild smaller: one server, one Android app

0.6 had grown to about 120,000 lines: a server supporting both SQLite and Postgres, a web app, a Windows
app, an Android app, HLS, TOTP, email, push, social features, moderation, a metadata inbox and a self-updater.
Most of its late bug fixes were about places that were lost or jumped, because four clients each kept and resent
their own places with their own rules. 0.7 keeps what an audiobook server is for: a folder of books, accounts,
streaming, downloads, places and bookmarks on every device, metadata, and a library sorted by author, series
order and read status. Clients: Android only (the owner's choice). Everything else was removed, not ported.

## ADR-0061 — One sync rule: the newest version wins

A place (per user per book) and a bookmark (per id) carry `updated_at`, the time the listener was there, set
on the device. The server and the app keep whichever version is newest, and the server lowers future times to its
own clock so a phone whose clock runs fast can't win forever. This makes sync idempotent and order-free: a lost
reply, a resend, an old phone coming back online or an import run twice all converge. It replaces 0.6's
conflict prompts, event history and "earlier places"; a deliberate rewind is just a newer place. Because the
player only saves when the position actually moved, and stamps the time of the move rather than the time of
sending, a paused device can't overwrite a newer place (the 0.6 ADR-0054 bug can't happen).

## ADR-0062 — SQLite only, one writer connection

Postgres support doubled every migration and test. A home audiobook server's write load is a few rows a
minute, so all writes go through one connection (no `database is locked`), reads through a small read-only pool,
in WAL mode with `synchronous=FULL`. A quick integrity check runs at start-up, and the server writes a backup
(`VACUUM INTO`) every day, keeping 7.

## ADR-0063 — Device tokens without refresh

0.6 used short-lived JWTs with rotating refresh tokens; a reply lost at the wrong moment signed phones out
(ADR-0057). 0.7 hands each device one random token at sign-in and stores its SHA-256. It ends on sign-out,
a password change (other devices) or account deletion. On Android the token is kept in app-private storage, not
the Keystore, which removes a class of device-specific Keystore failures.

## ADR-0064 — Books are matched, never deleted

A book's id is random and stays with the database row. When a folder moves, the scanner matches it by its files'
names and sizes and updates the path. When files disappear, the book is marked missing. If a scan finds no books
at all while books are known, it changes nothing (an unmounted disk), and books whose files changed in the last
minute wait for the next scan (a copy in progress).

## ADR-0065 — Admin on the command line

Accounts are created by `simpleapb user add` (or the first admin from environment variables); there is no
sign-up, approval queue or admin web panel. The same operations exist under `/api/admin` for scripts.

## ADR-0066 — Metadata is fill-only and automatic

Tags win, then folder names, then an online lookup that only fills empty fields: the Audible catalog first (it
knows series order and narrators), then Google Books. A match needs the title to agree and, when the book has an
author, the author too; no match is better than a wrong description. Each book is looked up once
(`simpleapb lookup --again` resets that); lookups are retried only when every provider failed to answer.

## ADR-0067 — The Android app: one module, no DI framework, no codegen

The API is a dozen calls, so the client is hand-written with kotlinx.serialization instead of generated from
OpenAPI; `docs/API.md` is the contract. Four long-lived objects live on `App`. Room is the source of truth for
the screens, so the library, places and downloads all work offline. Dropped from 0.6: Android Auto, widget,
audio effects, QR sign-in, UnifiedPush, multiple accounts, flavours, in-app updates.

## ADR-0068 — Guarding the place when playback starts and seeks

Three ways a place could still be lost or jump, found by reviewing 0.7 against 0.6's worst complaint:

- **Resuming on a stale phone.** If you listened on another device and then pressed play here before this
  phone had synced, the player started from this phone's older place and, ten seconds later, saved over the
  newer one. Now the player never saves at the moment playback starts; it first syncs (for at most 3 seconds,
  so offline play isn't held up) and, if the newest place was made on another device, jumps there
  (`data/Resume.kt`, `PlaybackService.reconcile`). This only happens when you press play, never to a paused
  player, so nothing moves on its own (0.6's "follow" did, ADR-0051).
- **Inexact seeking.** Variable-bitrate MP3s without a seek table make ExoPlayer estimate seek positions, which
  can be minutes off in a long file, and the wrong spot would then be saved. MP3s are now index-seeked (exact,
  slightly slower on the first long seek).
- **A phone clock that's wrong.** Each sync measures the server's clock against the middle of the round trip and
  stamps places with the corrected time, so a slow clock doesn't make a phone's places lose.

## ADR-0069 — Nothing jumps the place forward

A second review, this time of every way the position could move ahead without the listener asking:

- **Guessed file lengths.** ffprobe guesses the length of a variable-bitrate MP3 (or raw AAC) with no length
  header from its opening bitrate, and the guess can be off by many minutes: a 10-minute test file read as 19.
  A book's timeline puts each file after the lengths of those before it, so one bad guess moved every later
  place, chapter and the progress bar, and crossing into the next file leapt ahead. When ffprobe says it
  guessed, the scanner now measures the file exactly by reading its packets without decoding
  (`library.measureDuration`, about a second an hour).
- **"Next" from outside the app.** Media3 maps the notification's, a car's or a Bluetooth headset's "next" to
  the next media item, which is the next *file*: in a folder of MP3s, up to an hour ahead. A single-button
  headset's double press is "next" too, so a fumbled pause did it. Now "next" and "previous" are skips of 30 s
  forward and 10 s back in book time (`BookPlayer`), and a headset's play/pause button only plays and pauses.
- **Positions past a file's end.** If a file plays a little longer than its known length, the extra time is
  counted as that file's end rather than as a point inside the next file (`Timeline.bookPosition`).
- **Saves out of order.** Two saves a moment apart (a pause just after a seek) could finish in the wrong
  order and leave the older position as the newest; place saves now run one at a time.

Skips in the app and from outside now cross from one file to the next in book time, rather than stopping at
the end of the current file.

## ADR-0070 — 0.6 updates itself to 0.7

0.6's server updater (Admin → Updates → Update now) pins the new version, pulls its image and restarts it with
0.6's compose file, rolling back if the healthcheck fails; 0.6's Android app installs the newest release's
`simple-apb-android-X.Y.Z.apk`. So a release reaches every 0.6 install, and 0.7 has to start well in 0.6's
setup without anyone reading anything:

- The image runs as uid 10001, like 0.6, so it can read 0.6's files.
- With no 0.7 database in `/data` (0.6's compose file doesn't mount it) and a 0.6 database at
  `/config/simpleapb.db`, the data folder is `/config/simpleapb-0.7`: on 0.6's volume, beside the old file,
  which is only ever read. Going back to 0.6 still works.
- On a first start with no accounts, that database is imported: accounts at once, so phones can sign in, and
  again after the first scan for places and bookmarks (the import matches them to scanned books and is safe to
  repeat).
- `GET /api/v1/health`, 0.6's healthcheck address, answers too, so the updater doesn't roll back.
- The APK keeps the app id and is signed with 0.6's key (`release.yml` refuses to publish an unsigned one).

The 0.7 compose file uses a named volume for `/data` (a bind-mount folder Docker creates belongs to root, and
the server isn't root).

## ADR-0071 — Offline mode, the phone's own folder, and hiding books

Asked for by Jacob: a way to use the app with no server, and to put finished books away.

- **Offline mode is a state, not a guess.** On by the Settings switch, or by itself when a call fails and the
  server's health check doesn't answer within 5 s (connect timeout lowered to 5 s to match). While on, nothing
  goes to the server; leaving it is always the user's choice (Resync), even when the server is back, so places
  made offline go up when the user says so. The merge rule doesn't change: the server keeps the newest place,
  so a later place from another device still wins at resync.
- **The phone folder** is picked with Android's folder picker (read-only access to that folder only, no storage
  permission) and read with `DocumentsContract` and `MediaMetadataRetriever`: no new dependency. Grouping and
  names follow the server's scanner. A copy of a server book is matched by normalised title and author with
  lengths within 3%; an abridged copy or another edition is left unmatched rather than given the wrong place.
  Unmatched books keep places on the phone under a `local-…` id that is never sent. Moving a place to a server
  id on a later match keeps the newer one (the sync rule, applied on the phone).
- **Hidden** is per phone (a Room table, not synced): hiding is about this phone's lists, and needs no server
  or API change. The "finished" part is an ordinary place and syncs.
- Known limit: lengths of phone-only multi-file MP3 books come from Android's reader, which can guess for VBR files
  without a header (ADR-0069); a matched copy is checked against the server's exact length instead.

## ADR-0072 — A Windows app again, small

Asked for by Jacob: a supported Windows listening app with downloads and offline mode, like the phone. It
supersedes ADR-0060's "one Android app" for clients; it doesn't bring back anything else 0.6's desktop app did.

- **Tauri 2, as in 0.6.** Same identifier (`org.simpleapb.desktop`), product name, per-user NSIS installer and
  updater key, so a 0.6 Windows install updates itself to it through `latest.json` on the newest release.
- **The Rust side is a shell, not the app.** It keeps one state file (written temp → fsync → rename), carries
  API calls (no cross-origin access for the web view), downloads books (`.part` files resumed with range
  requests, kept only at the exact size the server gives), and serves audio and covers on a `media:` address:
  from disk when downloaded, else from the server in ≤ 4 MB pieces with the device token, never in offline mode.
- **The app is the web code** (`desktop/src`), and its rules are the phone's, ported and tested with the same
  cases: the merge (`logic/merge.ts`, the sync rule), the orders (`logic/sorting.ts`, identical to `sort.go`
  and `Sorting.kt`), book time over files (`logic/timeline.ts`) and the start-of-play rules (`logic/resume.ts`,
  ADR-0068/0069). Playback is the web view's `<audio>`, one file at a time, positions always in book time.
- **Offline mode works as on the phone** (ADR-0071): the switch, or by itself when a call fails and the health
  check doesn't answer within 5 s; resync is the user's. API calls give up after 5 s to connect or 10 s of
  silence, so a hung server counts too. There's no local-folder reading: offline means downloaded books.
- **Hidden** is per computer, like per phone.
- **New dependencies, each for one job:** `tauri` + `tauri-build` (the shell), `tauri-plugin-updater` (0.6
  installs update themselves), `tauri-plugin-single-instance` (one window, one player), `reqwest` + `tokio` +
  `futures-util` (HTTP and downloads), `serde`/`serde_json`; on the web side `preact` (screens, 4 kB) and
  `@tauri-apps/api` (calling the shell); for building and testing `vite`, `typescript`, `vitest`,
  `@tauri-apps/cli`. No UI kit, no state library, no router.

## Open questions for Jacob

| # | Question | Current choice |
|---|---|---|
| Q14 | Bring back Android Auto? (Media3 `MediaLibraryService`; moderate work) | No, until asked |
| Q15 | The Audible catalog API is public but unofficial. Keep it as the first provider? | Yes, `SIMPLEAPB_AUDIBLE_REGION` selects the store |
| Q13 | Keep the AGPL §7 linking exception (no app links the Cast SDK)? | Keep for now |
