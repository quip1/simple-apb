// SPDX-License-Identifier: AGPL-3.0-or-later
import { render } from "preact";
import { useEffect } from "preact/hooks";
import { backend } from "./backend";
import { useWatch } from "./obs";
import { player } from "./player";
import { repo } from "./repo";
import { t } from "./strings";
import "./style.css";
import { BookView } from "./ui/book";
import { Banners, BookMenu, nav, Toast, type Page } from "./ui/common";
import { Home, Library } from "./ui/library";
import { PlayerBar } from "./ui/playerbar";
import { Settings, SignIn } from "./ui/settings";

function App() {
  useWatch(repo);
  useWatch(nav);
  // Keys: Space plays and pauses, arrows skip (not while typing).
  useEffect(() => {
    const key = (e: KeyboardEvent) => {
      const el = e.target as HTMLElement;
      if (el.closest("input, select, textarea, [contenteditable]") || e.ctrlKey || e.altKey || e.metaKey) return;
      if (e.key === " " && !el.closest("button")) {
        e.preventDefault();
        player.toggle();
      } else if (e.key === "ArrowLeft") player.skip(-10_000);
      else if (e.key === "ArrowRight") player.skip(30_000);
    };
    window.addEventListener("keydown", key);
    return () => window.removeEventListener("keydown", key);
  }, []);

  if (!repo.signedIn) return <SignIn />;
  const page = nav.page;
  const link = (p: Page, label: string) => (
    <button class={page.kind === p.kind || (page.kind === "book" && page.from.kind === p.kind) ? "on" : ""} onClick={() => nav.go(p)}>
      {label}
    </button>
  );
  return (
    <div class="app">
      <nav class="side">
        <div class="brand">{t.appName}</div>
        {link({ kind: "home" }, t.home)}
        {link({ kind: "library" }, t.library)}
        {link({ kind: "settings" }, repo.update ? `${t.settings} •` : t.settings)}
      </nav>
      <main>
        <Banners />
        {page.kind === "home" && <Home />}
        {page.kind === "library" && <Library />}
        {page.kind === "settings" && <Settings />}
        {page.kind === "book" && <BookView id={page.id} />}
      </main>
      <PlayerBar />
      <BookMenu />
      <Toast />
    </div>
  );
}

async function start() {
  await repo.init();
  // Closing the window: save the place and the state file, then quit.
  backend.onClosing(async () => {
    player.savePlace();
    await repo.flush().catch(() => {});
    await backend.quit();
  });
  window.addEventListener("beforeunload", () => {
    player.savePlace();
    void repo.flush();
  });
  const last = repo.s.lastBook ? repo.s.books[repo.s.lastBook] : undefined;
  if (last) player.restore(last);
  render(<App />, document.getElementById("app")!);
  if (repo.signedIn && !repo.s.offline) {
    void repo
      .refreshLibrary()
      .then(() => repo.sync())
      .catch(() => {});
  }
  // A sync every 5 minutes; in automatic offline mode, a look every 30 seconds at whether the server is back.
  setInterval(() => {
    if (repo.signedIn && !repo.s.offline) void repo.sync().catch(() => {});
  }, 5 * 60_000);
  setInterval(() => void repo.checkServerBack(), 30_000);
}

void start();
