# Simple APB

A small, self-hostable audiobook server with Android and Windows apps. Point the server at a folder of
audiobooks; listen on your phone or PC, streamed or downloaded, and pick up where you left off on any device.

- **Server** (`server/`): one Go binary and an SQLite file. Scans your folder, reads tags and chapters, fills
  gaps (series order, descriptions, covers) from online catalogs, streams, and keeps everyone's places and
  bookmarks.
- **Android** (`android/`): library by author, series (in order) and read status; downloads for offline
  listening; lock-screen and headset controls; sleep timer; bookmarks. Places are saved on the phone first and
  synced when there's a connection.
- **Windows** (`desktop/`): the same library, player, downloads and offline mode on a PC, with media keys.
  Installer: `simple-apb-windows-X.Y.Z-setup.exe` on the releases page; it updates itself.

Get started: [docs/SELF-HOSTING.md](docs/SELF-HOSTING.md). How it fits together:
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). API: [docs/API.md](docs/API.md).

## Development

```bash
cd server && go test ./...                     # needs ffmpeg; tests use real audio
cd android && ./gradlew testDebugUnitTest assembleDebug   # needs JDK 21 and the Android SDK
cd desktop && npm ci && npm test && npm run build && (cd src-tauri && cargo test)   # Node 22+, Rust
```

## License

AGPL-3.0 (`LICENSE`), with the additional permission in `LICENSE-EXCEPTION.md`.
