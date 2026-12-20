// SPDX-License-Identifier: AGPL-3.0-or-later
import type { Place } from "../types";

/** The rules for not losing your place (android/.../data/Resume.kt). */

/** Differences smaller than this aren't worth a jump. */
export const THRESHOLD_MS = 2_000;

/**
 * Playback is starting with the player at playerPosMs. If the newest known
 * place for the book was made on another device (you listened there since),
 * returns where to jump; otherwise null.
 */
export function jumpTo(place: Place | undefined, playerPosMs: number, myDevice: string): number | null {
  if (!place || place.device === myDevice) return null;
  if (place.finished) return null; // finished elsewhere: don't throw this listen to the end
  if (Math.abs(place.positionMs - playerPosMs) <= THRESHOLD_MS) return null;
  return place.positionMs;
}

/**
 * How far the server's clock is ahead of this computer's, from one request:
 * the server's time against the middle of the round trip. Null if the round
 * trip was too slow to say.
 */
export function clockOffset(serverTime: number, sentAt: number, receivedAt: number): number | null {
  if (serverTime <= 0 || receivedAt < sentAt || receivedAt - sentAt > 5_000) return null;
  return serverTime - Math.floor((sentAt + receivedAt) / 2);
}

/** Tidies a typed server address: adds http:// if there's no scheme, drops a trailing slash. */
export function normalizeServer(input: string): string | null {
  let s = input.trim();
  if (!/^https?:\/\//i.test(s)) s = `http://${s}`;
  if (s.replace(/^https?:\/\//i, "").replace(/\/+$/, "").replace(/^\/+/, "") === "") return null;
  try {
    const u = new URL(s);
    if (!u.hostname) return null;
    return u.toString().replace(/\/+$/, "");
  } catch {
    return null;
  }
}
