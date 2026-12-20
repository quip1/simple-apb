// SPDX-License-Identifier: AGPL-3.0-or-later
// Everything the app knows and does with its data: the same steps as the
// phone's Repository.kt. Writes go to this computer's state file first; the
// server hears about them on the next sync.
import { backend, type HttpError, type HttpRequest } from "./backend";
import { mergeBookmark, mergePlace } from "./logic/merge";
import { clockOffset, jumpTo, normalizeServer } from "./logic/resume";
import { downloaded, type LibraryItem } from "./logic/sorting";
import { Observable } from "./obs";
import type { ApiBook, ApiBookmark, ApiProgress, Book, Bookmark, Download, Place } from "./types";

/** What's kept on disk (simpleapb-0.7.json in the app's data folder). */
export interface Saved {
  v: 1;
  server: string | null;
  username: string | null;
  token: string | null;
  /** "server|username" whose places these are. */
  dataOwner: string | null;
  clockOffset: number;
  lastSync: number;
  offline: boolean;
  offlineAuto: boolean;
  speed: number;
  sort: string;
  books: Record<string, Book>;
  places: Record<string, Place>;
  bookmarks: Record<string, Bookmark>;
  /** Hidden books (finished and put away) and when. On this computer only. */
  hidden: Record<string, number>;
  /** The book last in the player, to show it again at start. */
  lastBook: string | null;
}

const fresh = (): Saved => ({
  v: 1, server: null, username: null, token: null, dataOwner: null, clockOffset: 0, lastSync: 0,
  offline: false, offlineAuto: false, speed: 1, sort: "author",
  books: {}, places: {}, bookmarks: {}, hidden: {}, lastBook: null,
});

export type Connection = "unknown" | "online" | "offline" | "signed_out";

export type SignInResult =
  | { kind: "ok" }
  | { kind: "bad_address" }
  | { kind: "not_a_server" }
  | { kind: "unreachable" }
  | { kind: "wrong_password" }
  | { kind: "rate_limited" }
  | { kind: "other_account_unsent"; count: number }
  | { kind: "failed"; detail: string };

/** What a server call fails with in offline mode: nothing is sent until the user resyncs. */
export class OfflineModeError extends Error {
  constructor() {
    super("offline mode");
  }
}

const isHttpError = (e: unknown): e is HttpError => typeof e === "object" && e !== null && "kind" in e;
const isNetwork = (e: unknown) => isHttpError(e) && e.kind === "network";

function toBook(a: ApiBook, old?: Book): Book {
  return {
    id: a.id,
    title: a.title,
    author: a.author ?? "",
    narrator: a.narrator ?? "",
    series: a.series ?? "",
    seriesIndex: a.series_index ?? null,
    year: a.year ?? null,
    // The list leaves out descriptions, files and chapters: keep what we had.
    description: a.description || old?.description || "",
    durationMs: a.duration_ms ?? 0,
    addedAt: a.added_at ?? 0,
    authorSort: a.author_sort ?? "",
    titleSort: a.title_sort ?? "",
    hasCover: a.has_cover ?? false,
    files: a.files?.length ? a.files : (old?.files ?? []),
    chapters: a.chapters?.length ? a.chapters : (old?.chapters ?? []),
    present: true,
  };
}

const withTimeout = <T,>(p: Promise<T>, ms: number): Promise<T | undefined> =>
  Promise.race([p, new Promise<undefined>((r) => setTimeout(() => r(undefined), ms))]);

class Repo extends Observable {
  s: Saved = fresh();
  device = "Windows PC";
  connection: Connection = "unknown";
  /** In automatic offline mode: whether the server answers again (it's then up to the user to resync). */
  serverBack = false;
  resyncing = false;
  downloads: Record<string, Download> = {};
  update: string | null = null;

  private saveTimer: ReturnType<typeof setTimeout> | null = null;
  private syncTimer: ReturnType<typeof setTimeout> | null = null;
  private syncing: Promise<void> | null = null;
  private itemsCache: { at: number; items: LibraryItem[] } | null = null;
  private changes = 0;

  async init(): Promise<void> {
    const text = await backend.loadState();
    if (text) {
      try {
        this.s = { ...fresh(), ...JSON.parse(text) };
      } catch {
        // A damaged file: keep it out of the way rather than lose it.
        await backend.saveState(JSON.stringify(fresh()));
      }
    }
    this.device = await backend.deviceName();
    this.connection = !this.s.token ? "signed_out" : this.s.offline ? "offline" : "unknown";
    for (const id of await backend.downloaded()) this.downloads[id] = { state: "done", done: 0, total: 0 };
    backend.onDownload((e) => {
      this.downloads[e.id] = { state: e.state, done: e.done, total: e.total, error: e.error };
      if (e.state === "cancelled") delete this.downloads[e.id];
      this.changed(false);
    });
    backend.onUpdate((v) => {
      this.update = v;
      this.emit();
    });
    await this.pushSession();
  }

  get signedIn(): boolean {
    return this.s.token !== null;
  }

  /** Something changed: redraw, and (if it's kept on disk) save soon. */
  changed(persist = true): void {
    this.changes++;
    this.itemsCache = null;
    if (persist) {
      if (this.saveTimer) clearTimeout(this.saveTimer);
      this.saveTimer = setTimeout(() => void this.flush(), 300);
    }
    this.emit();
  }

  /** Writes the state file now. */
  async flush(): Promise<void> {
    if (this.saveTimer) clearTimeout(this.saveTimer);
    this.saveTimer = null;
    await backend.saveState(JSON.stringify(this.s));
  }

  private pushSession(): Promise<void> {
    return backend.setSession(this.s.server, this.s.token, this.s.offline);
  }

  /** The time now on the server's clock (as best we know it), for every place and bookmark. */
  now(): number {
    return Date.now() + this.s.clockOffset;
  }

  // The server.

  private call(req: Omit<HttpRequest, "server" | "token">): Promise<any> {
    if (!this.s.server) return Promise.reject({ kind: "network", message: "no server" } satisfies HttpError);
    return backend.http({ ...req, server: this.s.server, token: this.s.token });
  }

  /** A server call, with what its failure means: signed out, or (if it doesn't answer) offline. */
  private async remote<T>(block: () => Promise<T>): Promise<T> {
    if (this.s.offline) throw new OfflineModeError();
    try {
      const r = await block();
      this.connection = "online";
      this.emit();
      return r;
    } catch (e) {
      if (isHttpError(e) && e.kind === "api" && e.status === 401) {
        // The server ended this device's session (password changed, account
        // removed). Keep every place: they wait for the next sign-in.
        this.s.token = null;
        this.connection = "signed_out";
        await this.pushSession();
        this.changed();
      } else if (isNetwork(e)) {
        this.connection = "offline";
        // If the server doesn't answer within 5 seconds either, the app goes into offline mode by itself.
        if (this.signedIn && !(await this.reachable())) await this.goOffline(true);
        this.emit();
      }
      throw e;
    }
  }

  /** Whether the server answers its health check within 5 seconds. */
  async reachable(): Promise<boolean> {
    const server = this.s.server;
    if (!server) return false;
    const ok = await withTimeout(
      backend.http({ server, method: "GET", path: "/api/health" }).then(
        () => true,
        () => false,
      ),
      5_000,
    );
    return ok === true;
  }

  // Offline mode (ADR-0071).

  /**
   * Enters offline mode: from now on nothing goes to the server, places are
   * saved here with the time you were there, and the library shows what can
   * play here. It lasts until resync.
   */
  async goOffline(auto: boolean): Promise<void> {
    if (this.s.offline) return;
    this.s.offline = true;
    this.s.offlineAuto = auto;
    this.serverBack = false;
    if (this.connection !== "signed_out") this.connection = "offline";
    await this.pushSession();
    this.changed();
  }

  /** In automatic offline mode, checks whether the server is back (only looks; sends nothing). */
  async checkServerBack(): Promise<void> {
    if (this.s.offline && this.s.offlineAuto && this.signedIn) {
      const back = await this.reachable();
      if (back !== this.serverBack) {
        this.serverBack = back;
        this.emit();
      }
    }
  }

  private async leaveOffline(): Promise<void> {
    this.s.offline = false;
    this.s.offlineAuto = false;
    this.serverBack = false;
    await this.pushSession();
    this.changed();
  }

  /**
   * Leaves offline mode: fetches the library, then sends every place and
   * bookmark made offline. The server keeps the newest of each, so a place
   * made later on another device still wins. If the server can't be
   * reached, it stays offline.
   */
  async resync(): Promise<boolean> {
    if (!this.signedIn) {
      await this.leaveOffline();
      return true;
    }
    this.resyncing = true;
    this.emit();
    try {
      if (!(await this.reachable())) return false;
      await this.leaveOffline();
      try {
        await this.refreshLibrary();
        await this.sync();
        return true;
      } catch {
        if (!(await this.reachable())) await this.goOffline(true);
        return false;
      }
    } finally {
      this.resyncing = false;
      this.emit();
    }
  }

  // Accounts.

  private unsentCount(): number {
    return (
      Object.values(this.s.places).filter((p) => p.dirty).length + Object.values(this.s.bookmarks).filter((b) => b.dirty).length
    );
  }

  /**
   * Signs in. If this computer holds another account's data, that is cleared
   * first, unless it has places not yet sent: then other_account_unsent is
   * returned and nothing changes until the caller passes discardOther.
   */
  async signIn(serverInput: string, username: string, password: string, discardOther = false): Promise<SignInResult> {
    const server = normalizeServer(serverInput);
    if (!server) return { kind: "bad_address" };
    try {
      const h = await backend.http({ server, method: "GET", path: "/api/health" });
      if (!h || typeof h !== "object" || !("ok" in h)) return { kind: "not_a_server" };
    } catch (e) {
      if (isHttpError(e) && e.kind === "api") return { kind: "not_a_server" };
      return { kind: "unreachable" };
    }
    const owner = `${server}|${username.trim().toLowerCase()}`;
    const other = this.s.dataOwner !== null && this.s.dataOwner !== owner;
    if (other) {
      const unsent = this.unsentCount();
      if (unsent > 0 && !discardOther) return { kind: "other_account_unsent", count: unsent };
    }
    let login: { token: string; user: { username: string } };
    try {
      login = await backend.http({
        server,
        method: "POST",
        path: "/api/login",
        body: { username: username.trim(), password, device: this.device },
      });
    } catch (e) {
      if (isHttpError(e) && e.kind === "api") {
        if (e.code === "invalid_credentials") return { kind: "wrong_password" };
        if (e.code === "rate_limited") return { kind: "rate_limited" };
        return { kind: "failed", detail: e.message || e.code };
      }
      return { kind: "unreachable" };
    }
    if (other) await this.clearLocal();
    // Signing in is going online.
    this.s.offline = false;
    this.s.offlineAuto = false;
    this.serverBack = false;
    this.s.server = server;
    this.s.username = login.user.username;
    this.s.token = login.token;
    this.s.dataOwner = owner;
    this.connection = "online";
    await this.pushSession();
    this.changed();
    await this.flush();
    await this.refreshLibrary().catch(() => {});
    void this.sync().catch(() => {});
    return { kind: "ok" };
  }

  private async clearLocal(): Promise<void> {
    for (const id of Object.keys(this.downloads)) await backend.removeDownload(id).catch(() => {});
    this.downloads = {};
    this.s.places = {};
    this.s.bookmarks = {};
    this.s.books = {};
    this.s.hidden = {};
    this.s.lastBook = null;
    this.s.lastSync = 0;
  }

  /** Signs this computer out. Places and downloads stay for the next sign-in. */
  async signOut(): Promise<void> {
    await this.sync().catch(() => {}); // one last try to send what's waiting (not in offline mode)
    if (!this.s.offline) await this.call({ method: "POST", path: "/api/logout" }).catch(() => {});
    this.s.token = null;
    this.connection = "signed_out";
    await this.pushSession();
    this.changed();
    await this.flush();
  }

  // The library.

  /** Fetches the library list (with this account's places) from the server. */
  async refreshLibrary(): Promise<void> {
    await this.remote(async () => {
      const r: { books: ApiBook[] } = await this.call({ method: "GET", path: "/api/books" });
      const seen = new Set<string>();
      for (const a of r.books) {
        seen.add(a.id);
        this.s.books[a.id] = toBook(a, this.s.books[a.id]);
      }
      for (const b of Object.values(this.s.books)) if (!seen.has(b.id)) b.present = false;
      this.applyServer(
        r.books.flatMap((b) => (b.progress ? [b.progress] : [])),
        [],
      );
      this.changed();
    });
  }

  /** Fetches one book's details (files, chapters, description) and keeps them. */
  async loadBook(id: string): Promise<Book> {
    return this.remote(async () => {
      const r: { book: ApiBook; missing?: boolean } = await this.call({ method: "GET", path: `/api/books/${id}` });
      const b = { ...toBook(r.book, this.s.books[id]), present: !r.missing };
      this.s.books[id] = b;
      this.changed();
      return b;
    });
  }

  private applyServer(progress: ApiProgress[], bookmarks: ApiBookmark[]): void {
    for (const p of progress) {
      const m = mergePlace(this.s.places[p.book_id], p);
      if (m) this.s.places[p.book_id] = m;
    }
    for (const b of bookmarks) {
      const m = mergeBookmark(this.s.bookmarks[b.id], b);
      if (m) this.s.bookmarks[b.id] = m;
    }
  }

  /** Sends places and bookmarks changed here, then takes the server's newer ones. One at a time. */
  sync(): Promise<void> {
    if (!this.signedIn) return Promise.reject(new Error("signed out"));
    const run = async () => {
      await this.remote(async () => {
        const places = Object.values(this.s.places).filter((p) => p.dirty);
        const marks = Object.values(this.s.bookmarks).filter((b) => b.dirty);
        const sentAt = Date.now();
        const resp: { progress?: ApiProgress[]; bookmarks?: ApiBookmark[]; server_time?: number } = await this.call({
          method: "POST",
          path: "/api/sync",
          body: {
            device: this.device,
            progress: places.map((p) => ({
              book_id: p.bookId, position_ms: p.positionMs, finished: p.finished, updated_at: p.updatedAt, device: p.device,
            })),
            bookmarks: marks.map((b) => ({
              id: b.id, book_id: b.bookId, position_ms: b.positionMs, note: b.note, deleted: b.deleted, updated_at: b.updatedAt,
            })),
          },
        });
        const off = clockOffset(resp.server_time ?? 0, sentAt, Date.now());
        if (off !== null) this.s.clockOffset = off;
        this.applyServer(resp.progress ?? [], resp.bookmarks ?? []);
        this.s.lastSync = Date.now();
        this.changed();
      });
    };
    const p = (this.syncing ?? Promise.resolve()).catch(() => {}).then(run);
    const done: Promise<void> = p.then(
      () => {},
      () => {},
    );
    this.syncing = done;
    void done.then(() => {
      if (this.syncing === done) this.syncing = null;
    });
    return p;
  }

  /** A sync a few seconds from now, so a burst of changes goes in one. */
  syncSoon(): void {
    if (!this.signedIn || this.s.offline) return;
    if (this.syncTimer) clearTimeout(this.syncTimer);
    this.syncTimer = setTimeout(() => void this.sync().catch(() => {}), 3_000);
  }

  get unsentPlaces(): number {
    return Object.values(this.s.places).filter((p) => p.dirty).length;
  }

  /** Every book that can be shown: the server's (present, or downloaded). In offline mode only downloaded ones. */
  items(): LibraryItem[] {
    if (this.itemsCache?.at === this.changes) return this.itemsCache.items;
    const out: LibraryItem[] = [];
    for (const b of Object.values(this.s.books)) {
      const item: LibraryItem = { book: b, place: this.s.places[b.id], download: this.downloads[b.id], hidden: b.id in this.s.hidden };
      if (!b.present && !downloaded(item)) continue;
      if (this.s.offline && !downloaded(item)) continue;
      out.push(item);
    }
    this.itemsCache = { at: this.changes, items: out };
    return out;
  }

  item(id: string): LibraryItem | undefined {
    const b = this.s.books[id];
    if (!b) return undefined;
    return { book: b, place: this.s.places[id], download: this.downloads[id], hidden: id in this.s.hidden };
  }

  // Places and bookmarks.

  /**
   * Records a place. Called by the player whenever the position has really
   * moved; the time is when the listener was there, not when it's sent.
   */
  savePlace(bookId: string, positionMs: number, finished: boolean): void {
    const old = this.s.places[bookId];
    positionMs = Math.round(positionMs);
    if (old && old.positionMs === positionMs && old.finished === finished) return;
    // Never write a time older than the stored one (a clock that jumped back).
    const at = Math.max(this.now(), (old?.updatedAt ?? 0) + 1);
    this.s.places[bookId] = { bookId, positionMs, finished, updatedAt: at, device: this.device, dirty: true };
    this.changed();
    this.syncSoon();
  }

  /**
   * Called as playback starts: syncs (for at most 3 seconds, so offline play
   * starts at once) and returns where to jump if you've listened further on
   * another device since.
   */
  async reconcileOnPlay(bookId: string, playerPosMs: number): Promise<number | null> {
    if (this.signedIn && !this.s.offline) await withTimeout(this.sync().catch(() => {}), 3_000);
    return jumpTo(this.s.places[bookId], playerPosMs, this.device);
  }

  setFinished(book: Book, finished: boolean): void {
    let pos = book.durationMs;
    if (!finished) {
      pos = this.s.places[book.id]?.positionMs ?? 0;
      if (pos >= book.durationMs) pos = 0;
    }
    this.savePlace(book.id, pos, finished);
  }

  /**
   * Marks a book finished (that syncs, like any place) and hides it on this
   * computer: off Home and out of the lists, until unhidden.
   */
  finishAndHide(bookId: string, afterStop = false): void {
    const go = () => {
      const b = this.s.books[bookId];
      if (b) this.setFinished(b, true);
      this.s.hidden[bookId] = this.now();
      this.changed();
    };
    // The player saves its position as it stops; let that land first, so "finished" is the newest place.
    if (afterStop) setTimeout(go, 1_000);
    else go();
  }

  unhide(bookId: string): void {
    delete this.s.hidden[bookId];
    this.changed();
  }

  bookmarksOf(bookId: string): Bookmark[] {
    return Object.values(this.s.bookmarks)
      .filter((b) => b.bookId === bookId && !b.deleted)
      .sort((a, b) => a.positionMs - b.positionMs);
  }

  addBookmark(bookId: string, positionMs: number, note: string): void {
    const id = crypto.randomUUID();
    this.s.bookmarks[id] = { id, bookId, positionMs: Math.round(positionMs), note, deleted: false, updatedAt: this.now(), dirty: true };
    this.changed();
    this.syncSoon();
  }

  deleteBookmark(b: Bookmark): void {
    this.s.bookmarks[b.id] = { ...b, deleted: true, updatedAt: Math.max(this.now(), b.updatedAt + 1), dirty: true };
    this.changed();
    this.syncSoon();
  }

  // Downloads and playback.

  async download(id: string): Promise<void> {
    let b = this.s.books[id];
    if (!b) return;
    if (b.files.length === 0) b = await this.loadBook(id);
    this.downloads[id] = { state: "running", done: 0, total: b.files.reduce((n, f) => n + (f.size_bytes ?? 0), 0) };
    this.changed(false);
    try {
      await backend.download(id, b.files.map((f) => ({ index: f.index, size: f.size_bytes ?? 0 })));
    } catch (e) {
      this.downloads[id] = { state: "failed", done: 0, total: 0, error: String(e) };
      this.changed(false);
    }
  }

  async cancelDownload(id: string): Promise<void> {
    await backend.cancelDownload(id);
  }

  async removeDownload(id: string): Promise<void> {
    await backend.removeDownload(id);
    delete this.downloads[id];
    this.changed(false);
  }

  /**
   * What to play for a book: (address, length) per file, or null if it can't
   * play now. A downloaded copy is served from disk by the shell, the rest
   * from the server (never in offline mode).
   */
  playback(book: Book): { url: string; durationMs: number }[] | null {
    if (book.files.length === 0) return null;
    if (this.s.offline && this.downloads[book.id]?.state !== "done") return null;
    return book.files.map((f) => ({ url: backend.fileUrl(book.id, f.index), durationMs: f.duration_ms }));
  }
}

export const repo = new Repo();
