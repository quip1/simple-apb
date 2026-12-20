// SPDX-License-Identifier: AGPL-3.0-or-later
import { useEffect, useRef, useState } from "preact/hooks";
import { useWatch } from "../obs";
import { player } from "../player";
import { repo } from "../repo";
import { t } from "../strings";
import { Cover, fmt, nav, toasts } from "./common";

const SPEEDS = [0.75, 1, 1.1, 1.25, 1.5, 1.75, 2, 2.5, 3];
const SLEEP_MINUTES = [5, 10, 15, 30, 45, 60, 90];

/** The player along the bottom of the window. */
export function PlayerBar() {
  useWatch(player);
  const b = player.book;
  const [dragging, setDragging] = useState<number | null>(null);
  const [popup, setPopup] = useState<"speed" | "sleep" | "bookmark" | null>(null);
  if (!b) return null;
  const total = player.duration;
  const pos = dragging ?? player.position();
  const ch = player.chapters[player.chapterIndex()];
  const sleep = player.sleep;
  const sleepLabel =
    sleep.kind === "at" ? t.sleepLeft(fmt(sleep.until - Date.now())) : sleep.kind === "chapter" ? t.sleepAtChapterEnd : t.sleep;

  return (
    <footer class="player">
      <button class="now" onClick={() => nav.openBook(b.id)} title={b.title}>
        <Cover book={b} size={56} />
        <span class="now-text">
          <span class="title">{b.title}</span>
          <span class="sub">{ch ? ch.title : b.author}</span>
        </span>
      </button>
      <div class="controls">
        <div class="buttons">
          <button class="icon" onClick={() => player.previousChapter()} title={t.previousChapter} aria-label={t.previousChapter} disabled={player.chapters.length === 0}>
            ⏮
          </button>
          <button class="icon" onClick={() => player.skip(-10_000)} title={t.back10} aria-label={t.back10}>
            ↺10
          </button>
          <button class="icon play" onClick={() => player.toggle()} title={player.playing ? t.pause : t.play} aria-label={player.playing ? t.pause : t.play}>
            {player.playing ? "❚❚" : "▶"}
          </button>
          <button class="icon" onClick={() => player.skip(30_000)} title={t.forward30} aria-label={t.forward30}>
            30↻
          </button>
          <button class="icon" onClick={() => player.nextChapter()} title={t.nextChapter} aria-label={t.nextChapter} disabled={player.chapters.length === 0}>
            ⏭
          </button>
        </div>
        <div class="seek">
          <span class="time">{fmt(pos)}</span>
          <input
            type="range"
            min={0}
            max={Math.max(total, 1)}
            step={1000}
            value={pos}
            aria-label={t.appName}
            onInput={(e) => setDragging(Number((e.target as HTMLInputElement).value))}
            onChange={(e) => {
              player.seekTo(Number((e.target as HTMLInputElement).value));
              setDragging(null);
            }}
          />
          <span class="time">-{fmt(total - pos)}</span>
        </div>
        {player.error && <div class="note">{t.playbackError}</div>}
        {player.buffering && player.playing && <div class="muted small">…</div>}
      </div>
      <div class="extras">
        <Popup open={popup === "speed"} onClose={() => setPopup(null)}>
          {SPEEDS.map((s) => (
            <button
              key={s}
              class={repo.s.speed === s ? "on" : ""}
              onClick={() => {
                player.setSpeed(s);
                setPopup(null);
              }}
            >
              {t.speedValue(s)}
            </button>
          ))}
        </Popup>
        <button onClick={() => setPopup(popup === "speed" ? null : "speed")} title={t.speed}>
          {t.speedValue(repo.s.speed)}
        </button>
        <Popup open={popup === "sleep"} onClose={() => setPopup(null)}>
          {SLEEP_MINUTES.map((m) => (
            <button
              key={m}
              onClick={() => {
                player.sleepMinutes(m);
                setPopup(null);
              }}
            >
              {t.sleepMinutes(m)}
            </button>
          ))}
          {player.chapters.length > 0 && (
            <button
              onClick={() => {
                player.sleepAtChapterEnd();
                setPopup(null);
              }}
            >
              {t.sleepChapterEnd}
            </button>
          )}
          {sleep.kind !== "off" && (
            <button
              onClick={() => {
                player.setSleep({ kind: "off" });
                setPopup(null);
              }}
            >
              {t.sleepOff}
            </button>
          )}
        </Popup>
        <button class={sleep.kind !== "off" ? "on" : ""} onClick={() => setPopup(popup === "sleep" ? null : "sleep")} title={t.sleep}>
          ☾ {sleep.kind !== "off" ? sleepLabel : ""}
        </button>
        <Popup open={popup === "bookmark"} onClose={() => setPopup(null)}>
          <BookmarkForm onDone={() => setPopup(null)} />
        </Popup>
        <button onClick={() => setPopup(popup === "bookmark" ? null : "bookmark")} title={t.addBookmark} aria-label={t.addBookmark}>
          🔖
        </button>
      </div>
    </footer>
  );
}

function Popup({ open, onClose, children }: { open: boolean; onClose: () => void; children: preact.ComponentChildren }) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!open) return;
    const away = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node) && !(e.target as Element).closest?.(".extras > button")) onClose();
    };
    const esc = (e: KeyboardEvent) => e.key === "Escape" && onClose();
    window.addEventListener("mousedown", away);
    window.addEventListener("keydown", esc);
    return () => {
      window.removeEventListener("mousedown", away);
      window.removeEventListener("keydown", esc);
    };
  }, [open]);
  if (!open) return null;
  return (
    <div class="popup" ref={ref}>
      {children}
    </div>
  );
}

function BookmarkForm({ onDone }: { onDone: () => void }) {
  const [note, setNote] = useState("");
  // The place is taken when the form opens: that's the moment you meant.
  const [at] = useState(() => player.position());
  const save = () => {
    if (!player.book) return;
    repo.addBookmark(player.book.id, at, note.trim());
    toasts.show(t.bookmarkAdded);
    onDone();
  };
  return (
    <form
      class="bookmark-form"
      onSubmit={(e) => {
        e.preventDefault();
        save();
      }}
    >
      <div class="muted">{fmt(at)}</div>
      <input autoFocus placeholder={t.bookmarkNote} value={note} onInput={(e) => setNote((e.target as HTMLInputElement).value)} />
      <button class="primary" type="submit">
        {t.save}
      </button>
    </form>
  );
}
