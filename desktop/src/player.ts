// SPDX-License-Identifier: AGPL-3.0-or-later
// The player: one <audio> element playing a book's files one after another,
// seen by the screens in book time only (the phone's PlaybackService and
// PlayerConnection). The place rules are the phone's:
//   - saved every 10 seconds while playing, and on pause, a seek you make,
//     the end, and closing the app; only when the position really moved;
//   - nothing is saved as playback starts: first a quick sync, and if you've
//     listened further on another device since, it jumps there (Resume.jumpTo);
//   - a file change inside the book is never saved as a place by itself.
import { backend } from "./backend";
import { chapterAt, Timeline } from "./logic/timeline";
import { Observable } from "./obs";
import { repo } from "./repo";
import type { Book } from "./types";

export type Sleep = { kind: "off" } | { kind: "at"; until: number } | { kind: "chapter"; endMs: number };

class Player extends Observable {
  readonly audio = new Audio();
  book: Book | null = null;
  playing = false;
  buffering = false;
  error = false;
  sleep: Sleep = { kind: "off" };

  private timeline = new Timeline([]);
  private urls: string[] = [];
  private index = 0;
  /** A time in the current file to go to once it has loaded (ms). */
  private pending: number | null = null;
  /** Between changing files and the new one loading, a pause (if the web view sends one) isn't a real pause. */
  private expectPause = false;
  private ticker: ReturnType<typeof setInterval> | null = null;
  private sleepTimer: ReturnType<typeof setTimeout> | null = null;
  private lastSaved: [string, number] | null = null;
  private lastEmit = 0;

  constructor() {
    super();
    const a = this.audio;
    a.preload = "auto";
    a.addEventListener("loadedmetadata", () => {
      // From here on, a pause is a real one.
      this.expectPause = false;
      if (this.pending !== null) {
        a.currentTime = this.pending / 1000;
        this.pending = null;
      }
    });
    a.addEventListener("playing", () => {
      this.buffering = false;
      if (!this.playing) {
        this.playing = true;
        this.startTicker();
      }
      this.emit();
    });
    a.addEventListener("pause", () => {
      // Moving to another file pauses for a moment: not a real pause.
      if (this.expectPause || (this.audio.ended && this.index < this.urls.length - 1)) {
        this.expectPause = false;
        return;
      }
      this.playing = false;
      this.stopTicker();
      this.savePlace();
      this.emit();
    });
    a.addEventListener("waiting", () => {
      this.buffering = true;
      this.emit();
    });
    a.addEventListener("seeked", () => this.emit());
    a.addEventListener("ended", () => {
      if (this.index < this.urls.length - 1) {
        this.loadFile(this.index + 1, 0, true);
      } else {
        this.playing = false;
        this.stopTicker();
        this.savePlace(true);
        this.emit();
      }
    });
    a.addEventListener("error", () => {
      this.error = true;
      this.playing = false;
      this.buffering = false;
      this.stopTicker();
      this.emit();
    });
    a.addEventListener("timeupdate", () => {
      if (this.sleep.kind === "chapter" && this.position() >= this.sleep.endMs) {
        this.setSleep({ kind: "off" });
        this.pause();
      }
      // The screens redraw a few times a second at most.
      const now = performance.now();
      if (now - this.lastEmit > 250) {
        this.lastEmit = now;
        this.emit();
      }
      this.updatePositionState();
    });
    this.setupMediaSession();
  }

  private loadFile(i: number, offsetMs: number, play: boolean): void {
    if (!this.audio.paused && !this.audio.ended) this.expectPause = true;
    this.index = i;
    this.pending = offsetMs > 0 ? offsetMs : null;
    this.error = false;
    this.audio.src = this.urls[i];
    this.audio.playbackRate = repo.s.speed;
    this.audio.load();
    if (play) void this.audio.play().catch(() => {});
  }

  /** The book position now (ms). */
  position(): number {
    if (!this.book) return 0;
    const inFile = this.pending ?? this.audio.currentTime * 1000;
    return this.timeline.bookPosition(this.index, inFile);
  }

  get duration(): number {
    return this.timeline.total || this.book?.durationMs || 0;
  }

  /**
   * Opens a book at startMs (book time) and plays. Returns false if it can't
   * play now (offline and not downloaded, or its files aren't known).
   */
  async play(book: Book, startMs: number): Promise<boolean> {
    if (this.book?.id === book.id && this.urls.length > 0 && !this.error) {
      this.seekTo(startMs);
      await this.audio.play().catch(() => {});
      return true;
    }
    if (book.files.length === 0 && !repo.s.offline) book = await repo.loadBook(book.id).catch(() => book);
    const files = repo.playback(book);
    if (!files || files.length === 0) return false;
    // Leaving another book: its place first.
    if (this.book) {
      this.savePlace();
      this.audio.pause();
    }
    this.book = book;
    this.urls = files.map((f) => f.url);
    this.timeline = new Timeline(files.map((f) => f.durationMs));
    this.lastSaved = null;
    repo.s.lastBook = book.id;
    repo.changed();
    const start = startMs >= this.timeline.total - 1_000 ? 0 : startMs;
    const [i, off] = this.timeline.locate(start);
    this.loadFile(i, off, true);
    this.updateMetadata();
    this.emit();
    return true;
  }

  /** Shows the last book in the player at start, without playing. */
  restore(book: Book): void {
    const files = repo.playback(book);
    if (!files || files.length === 0) return;
    this.book = book;
    this.urls = files.map((f) => f.url);
    this.timeline = new Timeline(files.map((f) => f.durationMs));
    const place = repo.s.places[book.id];
    const start = place && !place.finished ? place.positionMs : 0;
    const [i, off] = this.timeline.locate(start);
    this.lastSaved = [book.id, start];
    this.loadFile(i, off, false);
    this.updateMetadata();
    this.emit();
  }

  toggle(): void {
    if (this.playing) this.pause();
    else this.resume();
  }

  resume(): void {
    if (!this.book) return;
    if (this.error) {
      // Try the file again (the server may be back).
      const pos = this.position();
      const [i, off] = this.timeline.locate(pos);
      this.loadFile(i, off, true);
      return;
    }
    void this.audio.play().catch(() => {});
  }

  pause(): void {
    this.audio.pause();
  }

  /** Goes to a book position (a seek you make: saved as your place). */
  seekTo(bookMs: number): void {
    if (!this.book) return;
    const [i, off] = this.timeline.locate(bookMs);
    if (i === this.index) {
      if (this.pending !== null) this.pending = off;
      else this.audio.currentTime = off / 1000;
    } else {
      this.loadFile(i, off, this.playing);
    }
    this.savePlace();
    this.emit();
  }

  skip(deltaMs: number): void {
    this.seekTo(Math.max(0, this.position() + deltaMs));
  }

  get chapters() {
    return this.book?.chapters ?? [];
  }

  chapterIndex(): number {
    return chapterAt(this.chapters, this.position());
  }

  previousChapter(): void {
    const ch = this.chapters;
    const pos = this.position();
    const i = chapterAt(ch, pos);
    if (i < 0) return;
    // Like a CD player: back to this chapter's start, or the one before if we're at the start.
    const target = i > 0 && pos - ch[i].start_ms < 3_000 ? ch[i - 1] : ch[i];
    this.seekTo(target.start_ms);
  }

  nextChapter(): void {
    const ch = this.chapters;
    const next = ch[chapterAt(ch, this.position()) + 1];
    if (next) this.seekTo(next.start_ms);
  }

  setSpeed(s: number): void {
    repo.s.speed = s;
    repo.changed();
    this.audio.playbackRate = s;
    this.emit();
  }

  setSleep(s: Sleep): void {
    if (this.sleepTimer) clearTimeout(this.sleepTimer);
    this.sleepTimer = null;
    this.sleep = s;
    if (s.kind === "at") {
      this.sleepTimer = setTimeout(() => {
        this.sleep = { kind: "off" };
        this.pause();
        this.emit();
      }, s.until - Date.now());
    }
    this.emit();
  }

  sleepMinutes(min: number): void {
    this.setSleep({ kind: "at", until: Date.now() + min * 60_000 });
  }

  sleepAtChapterEnd(): void {
    const ch = this.chapters[this.chapterIndex()];
    if (ch) this.setSleep({ kind: "chapter", endMs: ch.end_ms });
  }

  /** Stops and closes the book (its place is saved). */
  stop(): void {
    this.savePlace();
    this.audio.pause();
    this.stopTicker();
    this.audio.removeAttribute("src");
    this.audio.load();
    this.book = null;
    this.urls = [];
    this.timeline = new Timeline([]);
    this.playing = false;
    this.setSleep({ kind: "off" });
    repo.s.lastBook = null;
    repo.changed();
    navigator.mediaSession.metadata = null;
    this.emit();
  }

  private startTicker(): void {
    this.stopTicker();
    const book = this.book;
    if (!book) return;
    void (async () => {
      const target = await repo.reconcileOnPlay(book.id, this.position());
      if (target !== null && this.book?.id === book.id) {
        this.lastSaved = [book.id, target];
        const [i, off] = this.timeline.locate(target);
        if (i === this.index) this.audio.currentTime = off / 1000;
        else this.loadFile(i, off, true);
      }
    })();
    this.ticker = setInterval(() => this.savePlace(), 10_000);
  }

  private stopTicker(): void {
    if (this.ticker) clearInterval(this.ticker);
    this.ticker = null;
  }

  /** Saves the place if it has moved since the last save. */
  savePlace(ended = false): void {
    const b = this.book;
    if (!b || this.error) return;
    const total = this.duration;
    const pos = this.position();
    const finished = ended || (total > 0 && pos >= total - 1_000);
    const place = Math.round(finished ? total : pos);
    if (this.lastSaved && this.lastSaved[0] === b.id && this.lastSaved[1] === place) return;
    this.lastSaved = [b.id, place];
    repo.savePlace(b.id, place, finished);
  }

  // Windows' media controls (keyboard media keys, the volume flyout).
  // Like the phone: "next" and "previous" skip 30 seconds and 10 back, never a whole file.
  private setupMediaSession(): void {
    const ms = navigator.mediaSession;
    if (!ms) return;
    ms.setActionHandler("play", () => this.resume());
    ms.setActionHandler("pause", () => this.pause());
    ms.setActionHandler("seekbackward", () => this.skip(-10_000));
    ms.setActionHandler("seekforward", () => this.skip(30_000));
    ms.setActionHandler("previoustrack", () => this.skip(-10_000));
    ms.setActionHandler("nexttrack", () => this.skip(30_000));
    try {
      ms.setActionHandler("seekto", (d) => d.seekTime !== undefined && this.seekTo(d.seekTime * 1000));
    } catch {
      // Not offered here.
    }
  }

  private updateMetadata(): void {
    const b = this.book;
    if (!b || !navigator.mediaSession) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: b.title,
      artist: b.author,
      album: b.series,
      artwork: b.hasCover ? [{ src: backend.coverUrl(b.id) }] : [],
    });
  }

  private updatePositionState(): void {
    const total = this.duration / 1000;
    if (!navigator.mediaSession?.setPositionState || total <= 0) return;
    try {
      navigator.mediaSession.setPositionState({
        duration: total,
        position: Math.min(this.position() / 1000, total),
        playbackRate: this.audio.playbackRate || 1,
      });
    } catch {
      // A moment between files where the numbers don't fit: skip it.
    }
  }
}

export const player = new Player();
