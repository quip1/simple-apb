// SPDX-License-Identifier: AGPL-3.0-or-later
// The same cases as the phone's LogicTest and ResumeTest: the rules must agree.
import { describe, expect, test } from "vitest";
import type { Book, Place } from "../types";
import { mergeBookmark, mergePlace } from "./merge";
import { clockOffset, jumpTo, normalizeServer } from "./resume";
import { byAuthorGroups, bySeriesGroups, formatIndex, listening, sortItems, type LibraryItem } from "./sorting";
import { chapterAt, Timeline } from "./timeline";

function book(id: string, title: string, author: string, authorSort: string, series = "", index: number | null = null, added = 0): Book {
  return {
    id, title, author, narrator: "", series, seriesIndex: index, year: null, description: "", durationMs: 1000,
    addedAt: added, authorSort, titleSort: title.toLowerCase().replace(/^the /, ""), hasCover: false,
    files: [], chapters: [], present: true,
  };
}
const item = (b: Book, place?: Place): LibraryItem => ({ book: b, place, hidden: false });
const place = (bookId: string, pos: number, finished: boolean, updatedAt: number, device = ""): Place =>
  ({ bookId, positionMs: pos, finished, updatedAt, device, dirty: false });

const books = [
  item(book("1", "The Well of Ascension", "Brandon Sanderson", "sanderson brandon", "Mistborn", 2, 3)),
  item(book("2", "Elantris", "Brandon Sanderson", "sanderson brandon", "", null, 2)),
  item(book("3", "The Final Empire", "Brandon Sanderson", "sanderson brandon", "Mistborn", 1, 1)),
  item(book("4", "The Martian", "Andy Weir", "weir andy", "", null, 4)),
  item(book("5", "Secret History", "Brandon Sanderson", "sanderson brandon", "Mistborn", 3.5)),
];
const titles = (l: LibraryItem[]) => l.map((i) => i.book.title);

describe("sorting", () => {
  test("author order keeps series in order", () => {
    expect(titles(sortItems(books, "author"))).toEqual(["Elantris", "The Final Empire", "The Well of Ascension", "Secret History", "The Martian"]);
  });
  test("series order puts stand-alone books last", () => {
    expect(titles(sortItems(books, "series"))).toEqual(["The Final Empire", "The Well of Ascension", "Secret History", "Elantris", "The Martian"]);
    const g = bySeriesGroups(books);
    expect(g.length).toBe(1);
    expect(g[0].title).toBe("Mistborn");
    expect(g[0].items.length).toBe(3);
  });
  test("status order", () => {
    const withPlaces = books.map((i) => {
      const p = { "4": place("4", 500, false, 10), "2": place("2", 1000, true, 20), "1": place("1", 100, false, 30) }[i.book.id];
      return p ? { ...i, place: p } : i;
    });
    expect(titles(sortItems(withPlaces, "status"))).toEqual(["The Well of Ascension", "The Martian", "The Final Empire", "Secret History", "Elantris"]);
    expect(titles(listening(withPlaces))).toEqual(["The Well of Ascension", "The Martian"]);
  });
  test("author groups", () => {
    expect(byAuthorGroups(books, "?").map((g) => g.title)).toEqual(["Brandon Sanderson", "Andy Weir"]);
  });
  test("added order newest first", () => {
    expect(titles(sortItems(books, "added"))[0]).toBe("The Martian");
  });
  test("format index", () => {
    expect(formatIndex(3)).toBe("3");
    expect(formatIndex(2.5)).toBe("2.5");
    expect(formatIndex(null)).toBeNull();
  });
});

describe("merge", () => {
  test("newest wins", () => {
    const local: Place = { bookId: "b", positionMs: 100, finished: false, updatedAt: 50, device: "phone", dirty: true };
    const p = (pos: number, at: number) => ({ book_id: "b", position_ms: pos, finished: false, updated_at: at, device: "" });
    expect(mergePlace(local, p(10, 40))).toBeNull(); // older server copy: keep ours, still unsent
    expect(mergePlace(local, p(100, 50))!.dirty).toBe(false); // the server has exactly ours: sent
    expect(mergePlace(local, p(999, 60))!.positionMs).toBe(999); // newer server copy wins
    expect(mergePlace(undefined, p(10, 1))!.positionMs).toBe(10);

    const mark = { id: "m", bookId: "b", positionMs: 5, note: "", deleted: true, updatedAt: 20, dirty: true };
    expect(mergeBookmark(mark, { id: "m", book_id: "b", position_ms: 5, note: "old", deleted: false, updated_at: 10 })).toBeNull();
    expect(mergeBookmark(mark, { id: "m", book_id: "b", position_ms: 5, note: "", deleted: true, updated_at: 20 })!.deleted).toBe(true);
  });
});

describe("timeline", () => {
  test("book time and files", () => {
    const t = new Timeline([1000, 2000, 500]);
    expect(t.total).toBe(3500);
    expect(t.offsets).toEqual([0, 1000, 3000]);
    expect(t.locate(0)).toEqual([0, 0]);
    expect(t.locate(1000)).toEqual([1, 0]);
    expect(t.locate(2500)).toEqual([1, 1500]);
    expect(t.locate(99999)).toEqual([2, 500]);
    expect(t.bookPosition(1, 1600)).toBe(2600);
    expect(new Timeline([]).locate(10)).toEqual([0, 0]);
    // A file that plays longer than its known length stays in that file.
    expect(t.bookPosition(0, 1500)).toBe(1000);
    expect(t.skip(900, 600)).toEqual([1, 500]);
    expect(t.skip(1100, -700)).toEqual([0, 400]);
    expect(t.skip(3000, 30_000)).toEqual([2, 500]);
    expect(t.skip(100, -10_000)).toEqual([0, 0]);
  });
  test("chapter index", () => {
    const ch = [{ title: "a", start_ms: 0, end_ms: 100 }, { title: "b", start_ms: 100, end_ms: 200 }];
    expect(chapterAt(ch, 0)).toBe(0);
    expect(chapterAt(ch, 150)).toBe(1);
    expect(chapterAt([], 5)).toBe(-1);
  });
});

describe("resume", () => {
  const p = (pos: number, device: string, finished = false) => place("b", pos, finished, 100, device);
  test("jumps to a newer place from another device", () => {
    expect(jumpTo(p(600_000, "tablet"), 60_000, "pc")).toBe(600_000);
  });
  test("never jumps for its own place", () => {
    expect(jumpTo(p(10_000, "pc"), 500_000, "pc")).toBeNull();
  });
  test("ignores tiny differences and missing places", () => {
    expect(jumpTo(p(61_000, "tablet"), 60_000, "pc")).toBeNull();
    expect(jumpTo(undefined, 60_000, "pc")).toBeNull();
  });
  test("doesn't jump to the end of a book finished elsewhere", () => {
    expect(jumpTo(p(999_999, "tablet", true), 60_000, "pc")).toBeNull();
  });
  test("clock offset", () => {
    expect(clockOffset(1_000_300_100, 1_000_000_000, 1_000_000_200)).toBe(300_000);
    expect(clockOffset(1, 0, 10_000)).toBeNull();
    expect(clockOffset(0, 0, 10)).toBeNull();
  });
  test("server address", () => {
    expect(normalizeServer(" 192.168.1.2:8080/ ")).toBe("http://192.168.1.2:8080");
    expect(normalizeServer("https://books.example.org")).toBe("https://books.example.org");
    expect(normalizeServer("")).toBeNull();
    expect(normalizeServer("http://")).toBeNull();
  });
});
