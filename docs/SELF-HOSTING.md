# Running a Simple APB server

## With Docker

```bash
git clone https://github.com/quip1/simple-apb && cd simple-apb
LIBRARY=/path/to/audiobooks docker compose -f deploy/docker-compose.yml up -d --build
docker compose -f deploy/docker-compose.yml exec simpleapb simpleapb user add YOURNAME --admin
```

Then install the Android app and sign in with `http://<this machine>:8080`. To reach it from outside your
network, put it behind a reverse proxy with HTTPS.

The library is mounted read-only. The database, extracted covers and daily backups are in `deploy/data`.

## Without Docker

Install ffmpeg and Go, then:

```bash
cd server && go build -o simpleapb ./cmd/simpleapb
SIMPLEAPB_LIBRARY=/path/to/audiobooks SIMPLEAPB_DATA=/var/lib/simpleapb ./simpleapb
```

`simpleapb help` lists the commands and settings.

## Organising books

Any layout works; these help the scanner when tags are missing:

```
Author/Title/...audio files
Author/Series/01 - Title/...audio files
Author/Title.m4b
```

Each `.m4b` is a book. A folder of other audio files (mp3, m4a, flac, ogg, opus…) is one book, played in name
order. A `cover.jpg` (or `folder.jpg`) next to the files is the cover; otherwise the picture inside the audio is
used, then one found online.

## Accounts

```bash
simpleapb user add NAME [--admin]   # asks for the password (or reads SIMPLEAPB_PASSWORD)
simpleapb user passwd NAME          # also signs the account out everywhere
simpleapb user list | rm NAME | admin NAME on|off
```

## Coming from 0.6

0.7 starts with a new database. To bring accounts (with their passwords), places and bookmarks over from a 0.6
SQLite database:

1. Stop the 0.6 server and copy its database file (`simpleapb.db` in its data folder).
2. Start 0.7 with the same library and let the first scan finish (`simpleapb scan` waits for it).
3. `simpleapb import-legacy /path/to/old/simpleapb.db`

It reports books it couldn't match; scan again and rerun the import if needed: running it twice is safe.
A 0.6 server on Postgres has to be dumped to SQLite first (not covered here).

## Backups and updates

A backup is written to `data/backups` every day (last 7 kept); `simpleapb backup FILE` makes one now. To restore,
stop the server and put a backup in place of `data/simpleapb.db`. To update: `git pull` and rebuild. The database
migrates itself; an older server refuses to open a newer database instead of damaging it.
