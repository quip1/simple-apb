// SPDX-License-Identifier: AGPL-3.0-or-later
import { useEffect, useState } from "preact/hooks";

/** Something screens can watch: emit() redraws every screen that uses it. */
export class Observable {
  private listeners = new Set<() => void>();

  subscribe(f: () => void): () => void {
    this.listeners.add(f);
    return () => this.listeners.delete(f);
  }

  emit(): void {
    for (const f of this.listeners) f();
  }
}

/** Redraws the calling component whenever o emits. */
export function useWatch(o: Observable): void {
  const [, set] = useState(0);
  useEffect(() => o.subscribe(() => set((n) => n + 1)), [o]);
}
