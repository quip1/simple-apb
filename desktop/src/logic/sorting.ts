// SPDX-License-Identifier: AGPL-3.0-or-later
import type { Book, Download, Place } from "../types";

/**
 * The library's orders. They match the server's (server/internal/api/sort.go)
 * and the phone's (android/.../data/Sorting.kt), so the list looks the same
 * everywhere, online and offline. Keep the three identical.
 */

export type Status = "in_progress" | "not_started" | "finished";
const statusRank: Record<Status, number> = { in_progress: 0, not_started: 1, finished: 2 };

/** A book in the library list with the user's place and download state. */
export interface LibraryItem {
  book: Book;
  place?: Place;
  download?: Download;
  /** Hidden on this computer (finished and put away). */
  hidden: boolean;
}

export function status(i: LibraryItem): Status {
  if (!i.place) return "not_started";
  if (i.place.finished) return "finished";
  return i.place.positionMs > 0 ? "in_progress" : "not_started";
}

export const downloaded = (i: LibraryItem) => i.download?.state === "done";

export function fraction(i: LibraryItem): number {
  if (i.book.durationMs <= 0 || !i.place) return 0;
  return Math.min(Math.max(i.place.positionMs / i.book.durationMs, 0), 1);
}

export const MODES = ["author", "series", "title", "added", "recent", "status"] as const;
export type Mode = (typeof MODES)[number];

type Cmp = (a: LibraryItem, b: LibraryItem) => number;

// Strings compare by UTF-16 code unit, as Kotlin's String.compareTo does.
const cmp = <T extends string | number | boolean>(x: T, y: T) => (x < y ? -1 : x > y ? 1 : 0);
const chain =
  (...cs: Cmp[]): Cmp =>
  (a, b) => {
    for (const c of cs) {
      const r = c(a, b);
      if (r !== 0) return r;
    }
    return 0;
  };

const index = (i: LibraryItem) => i.book.seriesIndex ?? 1e9;
const groupKey = (i: LibraryItem) => (i.book.series !== "" ? i.book.series.toLowerCase() : i.book.titleSort);
const listened = (i: LibraryItem) => i.place?.updatedAt ?? 0;

/** Author, then each series in order (stand-alone books by title among them), then title. */
export const byAuthor: Cmp = chain(
  (a, b) => cmp(a.book.authorSort, b.book.authorSort),
  (a, b) => cmp(groupKey(a), groupKey(b)),
  (a, b) => cmp(index(a), index(b)),
  (a, b) => cmp(a.book.titleSort, b.book.titleSort),
  (a, b) => cmp(a.book.id, b.book.id),
);

const bySeries: Cmp = chain(
  (a, b) => cmp(a.book.series === "", b.book.series === ""),
  (a, b) => cmp(a.book.series.toLowerCase(), b.book.series.toLowerCase()),
  (a, b) => cmp(index(a), index(b)),
  byAuthor,
);

const orders: Record<Mode, Cmp> = {
  author: byAuthor,
  series: bySeries,
  title: chain((a, b) => cmp(a.book.titleSort, b.book.titleSort), byAuthor),
  added: chain((a, b) => cmp(b.book.addedAt, a.book.addedAt), byAuthor),
  recent: chain((a, b) => cmp(listened(b), listened(a)), (a, b) => cmp(a.book.titleSort, b.book.titleSort), byAuthor),
  status: chain(
    (a, b) => cmp(statusRank[status(a)], statusRank[status(b)]),
    (a, b) => {
      const la = status(a) === "not_started" ? 0 : listened(a);
      const lb = status(b) === "not_started" ? 0 : listened(b);
      return cmp(lb, la);
    },
    byAuthor,
  ),
};

/** Sorts a copy of items (a stable sort). An unknown mode sorts by author. */
export function sortItems(items: LibraryItem[], mode: string): LibraryItem[] {
  return [...items].sort(orders[mode as Mode] ?? byAuthor);
}

/** Books in progress, most recently listened first. */
export function listening(items: LibraryItem[]): LibraryItem[] {
  return items.filter((i) => status(i) === "in_progress").sort((a, b) => cmp(listened(b), listened(a)));
}

/** A titled section of the library (an author or a series) and its books in order. */
export interface Group {
  title: string;
  items: LibraryItem[];
}

function groupBy(items: LibraryItem[], key: (i: LibraryItem) => string): LibraryItem[][] {
  const m = new Map<string, LibraryItem[]>();
  for (const i of items) {
    const k = key(i);
    const g = m.get(k);
    if (g) g.push(i);
    else m.set(k, [i]);
  }
  return [...m.values()];
}

/** One group per author (first-listed name), books in series order. */
export function byAuthorGroups(items: LibraryItem[], unknown: string): Group[] {
  return groupBy(sortItems(items, "author"), (i) => i.book.authorSort).map((g) => ({
    title: g[0].book.author || unknown,
    items: g,
  }));
}

/** One group per series, books in order; books outside a series are left out. */
export function bySeriesGroups(items: LibraryItem[]): Group[] {
  const inSeries = items.filter((i) => i.book.series !== "");
  return groupBy(sortItems(inSeries, "series"), (i) => i.book.series.toLowerCase()).map((g) => ({
    title: g[0].book.series,
    items: g,
  }));
}

/** "3", "2.5": a series position for display. */
export function formatIndex(i: number | null | undefined): string | null {
  if (i === null || i === undefined) return null;
  return String(i);
}
