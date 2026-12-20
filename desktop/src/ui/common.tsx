// SPDX-License-Identifier: AGPL-3.0-or-later
import { useEffect, useState } from "preact/hooks";
import { backend } from "../backend";
import { downloaded, formatIndex, fraction, status, type LibraryItem } from "../logic/sorting";
import { Observable, useWatch } from "../obs";
import { player } from "../player";
import { repo } from "../repo";
import { t } from "../strings";
import type { Book } from "../types";

/** 1:02:03 or 2:03. */
export function fmt(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = String(s % 60).padStart(2, "0");
  return h > 0 ? `${h}:${String(m).padStart(2, "0")}:${sec}` : `${m}:${sec}`;
}

/** "12 h 5 min" for book lengths. */
export function fmtLength(ms: number): string {
  const min = Math.round(ms / 60_000);
  const h = Math.floor(min / 60);
  return h > 0 ? `${h} h ${min % 60} min` : `${min} min`;
}

// Where the app is: a page, or a book's details.
export type Page = { kind: "home" } | { kind: "library" } | { kind: "settings" } | { kind: "book"; id: string; from: Page };

class Nav extends Observable {
  page: Page = { kind: "home" };
  go(p: Page) {
    this.page = p;
    this.emit();
    document.querySelector("main")?.scrollTo(0, 0);
  }
  openBook(id: string) {
    this.go({ kind: "book", id, from: this.page.kind === "book" ? this.page.from : this.page });
  }
}
export const nav = new Nav();

// Short messages at the bottom of the window.
class Toasts extends Observable {
  text: string | null = null;
  private timer: ReturnType<typeof setTimeout> | null = null;
  show(text: string) {
    this.text = text;
    if (this.timer) clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      this.text = null;
      this.emit();
    }, 4_000);
    this.emit();
  }
}
export const toasts = new Toasts();

export function Toast() {
  useWatch(toasts);
  return toasts.text ? <div class="toast" role="status">{toasts.text}</div> : null;
}

export function Cover({ book, size }: { book: Book; size: number }) {
  const [failed, setFailed] = useState(false);
  useEffect(() => setFailed(false), [book.id]);
  const letter = (book.title.trim()[0] ?? "?").toUpperCase();
  if (!book.hasCover || failed) {
    return (
      <div class="cover placeholder" style={{ width: `${size}px`, height: `${size}px`, fontSize: `${Math.round(size / 2.5)}px` }} aria-hidden="true">
        {letter}
      </div>
    );
  }
  return (
    <img
      class="cover"
      src={backend.coverUrl(book.id)}
      width={size}
      height={size}
      alt=""
      loading="lazy"
      onError={() => setFailed(true)}
    />
  );
}

/** Starts a book where you left it (or from the start if finished). */
export async function resume(book: Book): Promise<void> {
  const place = repo.s.places[book.id];
  const start = place && !place.finished ? place.positionMs : 0;
  if (!(await player.play(book, start))) toasts.show(t.cantPlayOffline);
}

// The right-click menu for a book (the phone's long-press menu).
class Menu extends Observable {
  at: { x: number; y: number; id: string } | null = null;
  open(e: MouseEvent, id: string) {
    e.preventDefault();
    this.at = { x: e.clientX, y: e.clientY, id };
    this.emit();
  }
  close() {
    this.at = null;
    this.emit();
  }
}
export const menu = new Menu();

export function BookMenu() {
  useWatch(menu);
  useWatch(repo);
  useEffect(() => {
    const close = () => menu.close();
    window.addEventListener("click", close);
    window.addEventListener("blur", close);
    window.addEventListener("keydown", close);
    return () => {
      window.removeEventListener("click", close);
      window.removeEventListener("blur", close);
      window.removeEventListener("keydown", close);
    };
  }, []);
  const at = menu.at;
  if (!at) return null;
  const item = repo.item(at.id);
  if (!item) return null;
  const b = item.book;
  const dl = item.download?.state;
  const finished = item.place?.finished ?? false;
  const style = { left: `${Math.min(at.x, window.innerWidth - 240)}px`, top: `${Math.min(at.y, window.innerHeight - 260)}px` };
  const act = (f: () => void) => () => {
    menu.close();
    f();
  };
  return (
    <div class="menu" style={style} role="menu">
      <button role="menuitem" onClick={act(() => void resume(b))}>
        {status(item) === "in_progress" ? t.resume : t.play}
      </button>
      <button role="menuitem" onClick={act(() => nav.openBook(b.id))}>
        {t.details}
      </button>
      {backend.native && !repo.s.offline && dl !== "done" && dl !== "running" && (
        <button role="menuitem" onClick={act(() => void repo.download(b.id))}>
          {t.download}
        </button>
      )}
      {backend.native && (dl === "done" || dl === "running") && (
        <button role="menuitem" onClick={act(() => void repo.removeDownload(b.id))}>
          {dl === "running" ? t.cancelDownload : t.removeDownload}
        </button>
      )}
      <button role="menuitem" onClick={act(() => repo.setFinished(b, !finished))}>
        {finished ? t.markUnfinished : t.markFinished}
      </button>
      {item.hidden ? (
        <button role="menuitem" onClick={act(() => repo.unhide(b.id))}>
          {t.unhide}
        </button>
      ) : (
        <button role="menuitem" onClick={act(() => finishAndHide(b.id))}>
          {t.finishAndHide}
        </button>
      )}
    </div>
  );
}

/** Marks a book finished and hides it; stops it first if it's playing. */
export function finishAndHide(id: string) {
  const playing = player.book?.id === id;
  if (playing) player.stop();
  repo.finishAndHide(id, playing);
}

export function seriesLine(b: Book): string | null {
  if (!b.series) return null;
  const n = formatIndex(b.seriesIndex);
  return n ? t.seriesNumber(b.series, n) : b.series;
}

export function BookRow({ item }: { item: LibraryItem }) {
  const b = item.book;
  const st = status(item);
  const series = seriesLine(b);
  return (
    <div
      class="row"
      tabIndex={0}
      role="button"
      onClick={() => nav.openBook(b.id)}
      onDblClick={() => void resume(b)}
      onKeyDown={(e) => e.key === "Enter" && nav.openBook(b.id)}
      onContextMenu={(e) => menu.open(e as unknown as MouseEvent, b.id)}
    >
      <Cover book={b} size={48} />
      <div class="row-text">
        <div class="title">{b.title}</div>
        <div class="sub">
          {[b.author || t.unknownAuthor, series].filter(Boolean).join(" · ")}
        </div>
        {st === "in_progress" && (
          <div class="bar">
            <div style={{ width: `${fraction(item) * 100}%` }} />
          </div>
        )}
      </div>
      <div class="row-badges">
        {st === "finished" && <span class="badge">{t.finished}</span>}
        {downloaded(item) && <span class="badge" title={t.downloadedBadge}>⤓</span>}
        {b.durationMs > 0 && <span class="muted">{fmtLength(b.durationMs)}</span>}
      </div>
    </div>
  );
}

/** The bars across the top: offline mode, or signed out by the server. */
export function Banners() {
  useWatch(repo);
  const s = repo.s;
  const resync = async () => {
    if (!(await repo.resync())) toasts.show(t.resyncFailed);
  };
  if (repo.connection === "signed_out") return <div class="banner warn">{t.signedOutBanner}</div>;
  if (s.offline) {
    const text = repo.resyncing
      ? t.resyncing
      : s.offlineAuto
        ? repo.serverBack
          ? t.offlineServerBack
          : t.offlineAutoBanner
        : t.offlineModeBanner;
    return (
      <button class={`banner ${repo.serverBack ? "good" : "warn"}`} onClick={() => void resync()} disabled={repo.resyncing}>
        {text}
      </button>
    );
  }
  return null;
}
