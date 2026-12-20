// SPDX-License-Identifier: AGPL-3.0-or-later
import { useMemo, useState } from "preact/hooks";
import { byAuthorGroups, bySeriesGroups, downloaded, fraction, listening, MODES, sortItems, type Group, type LibraryItem } from "../logic/sorting";
import { useWatch } from "../obs";
import { repo } from "../repo";
import { t } from "../strings";
import { BookRow, Cover, fmt, menu, nav, resume, seriesLine } from "./common";

/** Home: what you're listening to, newest first (hidden books left out). */
export function Home() {
  useWatch(repo);
  const items = listening(repo.items().filter((i) => !i.hidden));
  if (items.length === 0) {
    const empty = repo.s.offline ? t.offlineEmpty : repo.items().length === 0 ? t.libraryEmpty : t.nothingListening;
    return (
      <section>
        <h1>{t.home}</h1>
        <p class="empty">{empty}</p>
      </section>
    );
  }
  const [first, ...rest] = items;
  return (
    <section>
      <h1>{t.continueListening}</h1>
      <Hero item={first} />
      {rest.length > 0 && (
        <>
          <h2>{t.alsoListening}</h2>
          <div class="cards">
            {rest.map((i) => (
              <Card key={i.book.id} item={i} />
            ))}
          </div>
        </>
      )}
    </section>
  );
}

function Hero({ item }: { item: LibraryItem }) {
  const b = item.book;
  const left = Math.max(0, b.durationMs - (item.place?.positionMs ?? 0));
  return (
    <div class="hero" onContextMenu={(e) => menu.open(e as unknown as MouseEvent, b.id)}>
      <button class="cover-button" onClick={() => void resume(b)} aria-label={`${t.resume} ${b.title}`}>
        <Cover book={b} size={180} />
        <span class="play-overlay" aria-hidden="true">▶</span>
      </button>
      <div class="hero-text">
        <h2 class="link" onClick={() => nav.openBook(b.id)}>
          {b.title}
        </h2>
        <div class="sub">{[b.author, seriesLine(b)].filter(Boolean).join(" · ")}</div>
        <div class="bar wide">
          <div style={{ width: `${fraction(item) * 100}%` }} />
        </div>
        <div class="muted">{t.timeLeft(fmt(left))}</div>
        <button class="primary" onClick={() => void resume(b)}>
          {t.resume}
        </button>
      </div>
    </div>
  );
}

function Card({ item }: { item: LibraryItem }) {
  const b = item.book;
  return (
    <div class="card" onContextMenu={(e) => menu.open(e as unknown as MouseEvent, b.id)}>
      <button class="cover-button" onClick={() => void resume(b)} aria-label={`${t.resume} ${b.title}`}>
        <Cover book={b} size={140} />
        <span class="play-overlay" aria-hidden="true">▶</span>
      </button>
      <div class="bar">
        <div style={{ width: `${fraction(item) * 100}%` }} />
      </div>
      <div class="title link" onClick={() => nav.openBook(b.id)}>
        {b.title}
      </div>
      <div class="sub">{b.author}</div>
    </div>
  );
}

type Tab = "authors" | "series" | "all";

/** The library: by author, by series, or everything in a chosen order. */
export function Library() {
  useWatch(repo);
  const [tab, setTab] = useState<Tab>("authors");
  const [onlyDownloaded, setOnlyDownloaded] = useState(false);
  const [showHidden, setShowHidden] = useState(false);
  const [query, setQuery] = useState("");
  const all = repo.items();
  const items = useMemo(() => {
    const q = query.trim().toLowerCase();
    return all.filter(
      (i) =>
        i.hidden === showHidden &&
        (!onlyDownloaded || downloaded(i)) &&
        (q === "" || [i.book.title, i.book.author, i.book.series, i.book.narrator].some((s) => s.toLowerCase().includes(q))),
    );
  }, [all, showHidden, onlyDownloaded, query]);
  const groups: Group[] | null = useMemo(
    () => (tab === "authors" ? byAuthorGroups(items, t.unknownAuthor) : tab === "series" ? bySeriesGroups(items) : null),
    [items, tab],
  );
  const sorted = useMemo(() => (tab === "all" ? sortItems(items, repo.s.sort) : []), [items, tab, repo.s.sort]);

  const empty = repo.s.offline
    ? t.offlineEmpty
    : showHidden
      ? t.nothingHidden
      : onlyDownloaded
        ? t.nothingDownloaded
        : all.length === 0
          ? t.libraryEmpty
          : t.nothingFound;

  return (
    <section>
      <h1>{t.library}</h1>
      <div class="toolbar">
        <div class="tabs" role="tablist">
          {(
            [
              ["authors", t.tabAuthors],
              ["series", t.tabSeries],
              ["all", t.tabAll],
            ] as [Tab, string][]
          ).map(([k, label]) => (
            <button key={k} role="tab" aria-selected={tab === k} class={tab === k ? "on" : ""} onClick={() => setTab(k)}>
              {label}
            </button>
          ))}
        </div>
        <input
          type="search"
          placeholder={t.search}
          aria-label={t.search}
          value={query}
          onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
        />
        {tab === "all" && (
          <label class="select">
            {t.sort}{" "}
            <select
              value={repo.s.sort}
              onChange={(e) => {
                repo.s.sort = (e.target as HTMLSelectElement).value;
                repo.changed();
              }}
            >
              {MODES.map((m) => (
                <option key={m} value={m}>
                  {t.sortNames[m]}
                </option>
              ))}
            </select>
          </label>
        )}
        {!repo.s.offline && (
          <button class={`chip ${onlyDownloaded ? "on" : ""}`} aria-pressed={onlyDownloaded} onClick={() => setOnlyDownloaded(!onlyDownloaded)}>
            {t.downloadedOnly}
          </button>
        )}
        <button class={`chip ${showHidden ? "on" : ""}`} aria-pressed={showHidden} onClick={() => setShowHidden(!showHidden)}>
          {t.hiddenBooks}
        </button>
      </div>
      {items.length === 0 || (groups && groups.length === 0) ? (
        <p class="empty">{empty}</p>
      ) : groups ? (
        groups.map((g) => (
          <div class="group" key={g.title}>
            <h2>{g.title}</h2>
            {g.items.map((i) => (
              <BookRow key={i.book.id} item={i} />
            ))}
          </div>
        ))
      ) : (
        sorted.map((i) => <BookRow key={i.book.id} item={i} />)
      )}
    </section>
  );
}
