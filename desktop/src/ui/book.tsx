// SPDX-License-Identifier: AGPL-3.0-or-later
import { useEffect } from "preact/hooks";
import { backend } from "../backend";
import { status } from "../logic/sorting";
import { chapterAt } from "../logic/timeline";
import { useWatch } from "../obs";
import { player } from "../player";
import { repo } from "../repo";
import { t } from "../strings";
import { Cover, finishAndHide, fmt, fmtLength, nav, resume, seriesLine, toasts } from "./common";

export function BookView({ id }: { id: string }) {
  useWatch(repo);
  useWatch(player);
  // Fresh details (files, chapters, description) when online.
  useEffect(() => {
    if (repo.signedIn && !repo.s.offline) void repo.loadBook(id).catch(() => {});
  }, [id]);
  const item = repo.item(id);
  if (!item) return <p class="empty">{t.libraryEmpty}</p>;
  const b = item.book;
  const st = status(item);
  const dl = item.download;
  const place = item.place;
  const here = player.book?.id === b.id;
  const pos = here ? player.position() : (place?.positionMs ?? 0);
  const current = chapterAt(b.chapters, pos);
  const marks = repo.bookmarksOf(b.id);

  const playAt = async (ms: number) => {
    if (!(await player.play(b, ms))) toasts.show(t.cantPlayOffline);
  };

  return (
    <section class="book">
      <button class="link back" onClick={() => nav.go(nav.page.kind === "book" ? nav.page.from : { kind: "home" })}>
        ← {t.back}
      </button>
      <div class="book-head">
        <Cover book={b} size={220} />
        <div class="book-info">
          <h1>{b.title}</h1>
          <div class="sub big">{b.author || t.unknownAuthor}</div>
          {seriesLine(b) && <div class="sub">{seriesLine(b)}</div>}
          {b.narrator && <div class="sub">{t.narratedBy(b.narrator)}</div>}
          <div class="muted">{[b.year, b.durationMs > 0 ? fmtLength(b.durationMs) : null].filter(Boolean).join(" · ")}</div>
          {!b.present && <p class="note">{t.bookUnavailable}</p>}
          <div class="actions">
            <button class="primary" onClick={() => void resume(b)}>
              {st === "in_progress" ? `${t.resume} · ${fmt(place?.positionMs ?? 0)}` : st === "finished" ? t.listenAgain : t.play}
            </button>
            {backend.native && dl?.state === "running" && (
              <button onClick={() => void repo.removeDownload(b.id)}>
                {t.downloading(dl.total > 0 ? Math.floor((dl.done / dl.total) * 100) : 0)} · {t.cancelDownload}
              </button>
            )}
            {backend.native && dl?.state === "done" && <button onClick={() => void repo.removeDownload(b.id)}>{t.removeDownload}</button>}
            {backend.native && !repo.s.offline && (!dl || dl.state === "failed") && b.present && (
              <button onClick={() => void repo.download(b.id)}>{t.download}</button>
            )}
            <button onClick={() => repo.setFinished(b, st !== "finished")}>{st === "finished" ? t.markUnfinished : t.markFinished}</button>
            {item.hidden ? (
              <button onClick={() => repo.unhide(b.id)}>{t.unhide}</button>
            ) : (
              <button onClick={() => finishAndHide(b.id)}>{t.finishAndHide}</button>
            )}
          </div>
          {dl?.state === "failed" && <p class="note">{t.downloadFailed(dl.error ?? "")}</p>}
        </div>
      </div>
      {b.description && <p class="description">{b.description}</p>}

      <h2>{t.bookmarks}</h2>
      {marks.length === 0 ? (
        <p class="muted">{t.noBookmarks}</p>
      ) : (
        <ul class="list">
          {marks.map((m) => (
            <li key={m.id}>
              <button class="link" onClick={() => void playAt(m.positionMs)}>
                <span class="time">{fmt(m.positionMs)}</span> {m.note}
              </button>
              <button class="icon" aria-label={t.deleteBookmark} title={t.deleteBookmark} onClick={() => repo.deleteBookmark(m)}>
                ✕
              </button>
            </li>
          ))}
        </ul>
      )}

      <h2>{t.chapters}</h2>
      {b.chapters.length === 0 ? (
        <p class="muted">{t.bookOffline}</p>
      ) : (
        <ul class="list">
          {b.chapters.map((c, i) => (
            <li key={i} class={i === current && (here || st === "in_progress") ? "current" : ""}>
              <button class="link" onClick={() => void playAt(c.start_ms)}>
                <span class="time">{fmt(c.start_ms)}</span> {c.title}
              </button>
              <span class="muted">{fmt(c.end_ms - c.start_ms)}</span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
