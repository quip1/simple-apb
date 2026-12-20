// SPDX-License-Identifier: AGPL-3.0-or-later
// What the app asks of the computer: files, the network, downloads. In the
// app that's the Rust shell (src-tauri/src/lib.rs). In an ordinary browser
// (working on the screens with `npm run dev`) a stand-in uses localStorage
// and the dev server's /api pass-through, and can't download.
import type { Download } from "./types";

export type HttpError =
  | { kind: "network"; message: string }
  | { kind: "api"; status: number; code: string; message: string };

export interface HttpRequest {
  server: string;
  token?: string | null;
  method: "GET" | "POST" | "PUT" | "DELETE";
  path: string;
  body?: unknown;
}

export interface DownloadEvent extends Download {
  id: string;
}

export interface Backend {
  /** True in the real app; false in the browser stand-in. */
  readonly native: boolean;
  loadState(): Promise<string | null>;
  saveState(text: string): Promise<void>;
  deviceName(): Promise<string>;
  /** Resolves with the JSON answer; rejects with an HttpError. */
  http(req: HttpRequest): Promise<any>;
  setSession(server: string | null, token: string | null, offline: boolean): Promise<void>;
  /** Address of one of a book's audio files (downloaded, or via the server). */
  fileUrl(bookId: string, index: number): string;
  coverUrl(bookId: string): string;
  downloaded(): Promise<string[]>;
  download(id: string, files: { index: number; size: number }[]): Promise<void>;
  cancelDownload(id: string): Promise<void>;
  removeDownload(id: string): Promise<void>;
  onDownload(f: (e: DownloadEvent) => void): void;
  /** An update to the app is ready to install. */
  onUpdate(f: (version: string) => void): void;
  installUpdate(): Promise<void>;
  /** The window is closing: save, then call quit. */
  onClosing(f: () => void): void;
  quit(): Promise<void>;
}

async function tauriBackend(): Promise<Backend> {
  const { invoke } = await import("@tauri-apps/api/core");
  const { listen } = await import("@tauri-apps/api/event");
  // WebView2 serves custom schemes as http://<scheme>.localhost; others as <scheme>://localhost.
  const media = navigator.userAgent.includes("Windows") ? "http://media.localhost" : "media://localhost";
  return {
    native: true,
    loadState: () => invoke("load_state"),
    saveState: (text) => invoke("save_state", { text }),
    deviceName: () => invoke("device_name"),
    http: (req) => invoke("http", { req: { ...req, token: req.token ?? null, body: req.body ?? null } }),
    setSession: (server, token, offline) => invoke("set_session", { server, token, offline }),
    fileUrl: (id, i) => `${media}/file/${id}/${i}`,
    coverUrl: (id) => `${media}/cover/${id}`,
    downloaded: () => invoke("downloaded"),
    download: (id, files) => invoke("download", { id, files }),
    cancelDownload: (id) => invoke("cancel_download", { id }),
    removeDownload: (id) => invoke("remove_download", { id }),
    onDownload: (f) => void listen<DownloadEvent>("download", (e) => f(e.payload)),
    onUpdate: (f) => void listen<{ version: string }>("update", (e) => f(e.payload.version)),
    installUpdate: () => invoke("install_update"),
    onClosing: (f) => void listen("closing", () => f()),
    quit: () => invoke("quit"),
  };
}

function browserBackend(): Backend {
  const KEY = "simpleapb-0.7";
  return {
    native: false,
    loadState: async () => localStorage.getItem(KEY),
    saveState: async (text) => localStorage.setItem(KEY, text),
    deviceName: async () => "Browser",
    async http(req) {
      // The dev server passes /api to the real server: the address is ignored.
      let resp: Response;
      try {
        resp = await fetch(req.path, {
          method: req.method,
          headers: { ...(req.token ? { authorization: `Bearer ${req.token}` } : {}), "content-type": "application/json" },
          body: req.body === undefined ? undefined : JSON.stringify(req.body),
          signal: AbortSignal.timeout(10_000),
        });
      } catch (e) {
        throw { kind: "network", message: String(e) } satisfies HttpError;
      }
      const text = await resp.text();
      if (!resp.ok) {
        let code = `http_${resp.status}`;
        let message = `HTTP ${resp.status}`;
        try {
          const j = JSON.parse(text);
          code = j.error?.code || code;
          message = j.error?.message || message;
        } catch {
          // Not JSON: the proxy's own error (the server isn't running).
          if (resp.status >= 500) throw { kind: "network", message } satisfies HttpError;
        }
        throw { kind: "api", status: resp.status, code, message } satisfies HttpError;
      }
      return text ? JSON.parse(text) : null;
    },
    async setSession(_server, token) {
      document.cookie = token ? `apb_token=${encodeURIComponent(token)}; path=/` : "apb_token=; path=/; max-age=0";
    },
    fileUrl: (id, i) => `/api/books/${id}/files/${i}`,
    coverUrl: (id) => `/api/books/${id}/cover`,
    downloaded: async () => [],
    download: async () => {
      throw new Error("downloads need the app");
    },
    cancelDownload: async () => {},
    removeDownload: async () => {},
    onDownload: () => {},
    onUpdate: () => {},
    installUpdate: async () => {},
    onClosing: () => {},
    quit: async () => {},
  };
}

export const backend: Backend = "__TAURI_INTERNALS__" in window ? await tauriBackend() : browserBackend();
