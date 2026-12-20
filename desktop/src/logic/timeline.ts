// SPDX-License-Identifier: AGPL-3.0-or-later
import type { ApiChapter } from "../types";

const clamp = (v: number, lo: number, hi: number) => Math.min(Math.max(v, lo), hi);

/**
 * A book's files laid end to end: converts between book time and (file, time
 * in file). The same as android/.../data/Timeline.kt.
 */
export class Timeline {
  readonly offsets: number[];
  readonly total: number;

  constructor(private readonly durations: number[]) {
    let acc = 0;
    this.offsets = durations.map((d) => {
      const o = acc;
      acc += d;
      return o;
    });
    this.total = acc;
  }

  /** The file and the time in it for a book position (clamped to the book). */
  locate(bookMs: number): [number, number] {
    if (this.durations.length === 0) return [0, 0];
    const pos = clamp(bookMs, 0, this.total);
    for (let i = this.durations.length - 1; i >= 0; i--) {
      if (pos >= this.offsets[i]) return [i, Math.min(pos - this.offsets[i], this.durations[i])];
    }
    return [0, 0];
  }

  /**
   * The book position for a time in a file. The time is held inside that
   * file's known length: if the real file runs a little longer, the extra
   * seconds count as the file's end rather than as a point in the next file,
   * which would be ahead of where you really are.
   */
  bookPosition(index: number, inFileMs: number): number {
    if (index < 0 || index >= this.offsets.length) return 0;
    return this.offsets[index] + clamp(inFileMs, 0, this.durations[index]);
  }

  /** Where a skip of deltaMs from a book position lands: a file and a time in it. */
  skip(fromMs: number, deltaMs: number): [number, number] {
    return this.locate(clamp(fromMs + deltaMs, 0, this.total));
  }
}

/** The chapter at a book position, or -1. */
export function chapterAt(chapters: ApiChapter[], posMs: number): number {
  if (chapters.length === 0) return -1;
  let i = -1;
  chapters.forEach((c, j) => {
    if (posMs >= c.start_ms) i = j;
  });
  return Math.max(i, 0);
}
