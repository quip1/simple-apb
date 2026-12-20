// SPDX-License-Identifier: AGPL-3.0-or-later
// The server's JSON (docs/API.md) and what the app keeps on disk.

export interface ApiFile {
  index: number;
  duration_ms: number;
  size_bytes?: number;
}

export interface ApiChapter {
  title: string;
  start_ms: number;
  end_ms: number;
}

export interface ApiProgress {
  book_id: string;
  position_ms: number;
  finished: boolean;
  updated_at: number;
  device: string;
}

export interface ApiBookmark {
  id: string;
  book_id: string;
  position_ms: number;
  note: string;
  deleted: boolean;
  updated_at: number;
}

export interface ApiBook {
  id: string;
  title: string;
  author?: string;
  narrator?: string;
  series?: string;
  series_index?: number | null;
  year?: number | null;
  description?: string;
  duration_ms?: number;
  added_at?: number;
  author_sort?: string;
  title_sort?: string;
  has_cover?: boolean;
  files?: ApiFile[];
  chapters?: ApiChapter[];
  progress?: ApiProgress | null;
}

/** A book as the app keeps it. */
export interface Book {
  id: string;
  title: string;
  author: string;
  narrator: string;
  series: string;
  seriesIndex: number | null;
  year: number | null;
  description: string;
  durationMs: number;
  addedAt: number;
  authorSort: string;
  titleSort: string;
  hasCover: boolean;
  files: ApiFile[];
  chapters: ApiChapter[];
  /** On the server now (a book gone from it still plays if downloaded). */
  present: boolean;
}

/** The user's place in a book. dirty: not yet confirmed by the server. */
export interface Place {
  bookId: string;
  positionMs: number;
  finished: boolean;
  updatedAt: number;
  device: string;
  dirty: boolean;
}

export interface Bookmark {
  id: string;
  bookId: string;
  positionMs: number;
  note: string;
  deleted: boolean;
  updatedAt: number;
  dirty: boolean;
}

export interface Download {
  state: "running" | "done" | "failed" | "cancelled";
  done: number;
  total: number;
  error?: string | null;
}
