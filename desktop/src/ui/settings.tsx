// SPDX-License-Identifier: AGPL-3.0-or-later
import { useState } from "preact/hooks";
import pkg from "../../package.json";
import { backend } from "../backend";
import { useWatch } from "../obs";
import { player } from "../player";
import { repo, type SignInResult } from "../repo";
import { t } from "../strings";
import { toasts } from "./common";

export function Settings() {
  useWatch(repo);
  const s = repo.s;
  const [busy, setBusy] = useState(false);
  const [updating, setUpdating] = useState(false);
  const unsent = repo.unsentPlaces;

  const toggleOffline = async () => {
    if (s.offline) {
      if (!(await repo.resync())) toasts.show(t.resyncFailed);
    } else {
      await repo.goOffline(false);
    }
  };

  return (
    <section class="settings">
      <h1>{t.settings}</h1>

      {repo.update && (
        <div class="panel good">
          <p>{t.updateReady(repo.update)}</p>
          <button
            class="primary"
            disabled={updating}
            onClick={async () => {
              setUpdating(true);
              player.savePlace();
              await repo.flush();
              try {
                await backend.installUpdate();
              } catch (e) {
                toasts.show(t.updateFailed(String(e)));
                setUpdating(false);
              }
            }}
          >
            {updating ? t.updating : t.updateNow}
          </button>
        </div>
      )}

      <h2>{t.account}</h2>
      {repo.signedIn && <p>{t.signedInAs(s.username ?? "", s.server ?? "")}</p>}
      <p class="muted">{t.deviceName(repo.device)}</p>
      <button
        onClick={async () => {
          player.stop();
          await repo.signOut();
        }}
      >
        {t.signOut}
      </button>
      <p class="muted small">{t.signOutNote}</p>

      <h2>{t.sync}</h2>
      <p>{s.lastSync ? t.lastSync(new Date(s.lastSync).toLocaleString()) : t.lastSync(t.never)}</p>
      <p class="muted">{unsent > 0 ? t.unsent(unsent) : t.allSent}</p>
      {!s.offline && (
        <button
          disabled={busy}
          onClick={async () => {
            setBusy(true);
            await repo.refreshLibrary().catch(() => {});
            await repo.sync().catch(() => {});
            setBusy(false);
          }}
        >
          {t.syncNow}
        </button>
      )}

      <h2>{t.offlineMode}</h2>
      <label class="switch">
        <input type="checkbox" checked={s.offline} disabled={repo.resyncing} onChange={() => void toggleOffline()} />
        {t.offlineMode}
      </label>
      <p class="muted small">{t.offlineModeNote}</p>
      {s.offline && (
        <button class="primary" disabled={repo.resyncing} onClick={() => void toggleOffline()}>
          {repo.resyncing ? t.resyncing : t.resync}
        </button>
      )}

      <h2>{t.appName}</h2>
      <p class="muted">{t.version(pkg.version)}</p>
      <p class="muted small">{t.keys}</p>
    </section>
  );
}

export function SignIn() {
  const [server, setServer] = useState(repo.s.server ?? "");
  const [username, setUsername] = useState(repo.s.username ?? "");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [unsent, setUnsent] = useState<number | null>(null);

  const submit = async (discardOther = false) => {
    setBusy(true);
    setError(null);
    const r: SignInResult = await repo.signIn(server, username, password, discardOther);
    setBusy(false);
    switch (r.kind) {
      case "ok":
        return;
      case "bad_address":
        return setError(t.errBadAddress);
      case "not_a_server":
        return setError(t.errNotServer);
      case "unreachable":
        return setError(t.errUnreachable);
      case "wrong_password":
        return setError(t.errWrongPassword);
      case "rate_limited":
        return setError(t.errRateLimited);
      case "other_account_unsent":
        return setUnsent(r.count);
      case "failed":
        return setError(t.errFailed(r.detail));
    }
  };

  return (
    <div class="signin">
      <form
        onSubmit={(e) => {
          e.preventDefault();
          void submit();
        }}
      >
        <h1>{t.appName}</h1>
        <p class="muted">{t.signInIntro}</p>
        {repo.connection === "signed_out" && repo.s.dataOwner && <p class="note">{t.signedOutBanner}</p>}
        <label>
          {t.serverAddress}
          <input value={server} placeholder={t.serverAddressHint} onInput={(e) => setServer((e.target as HTMLInputElement).value)} autoFocus={!server} required />
        </label>
        <label>
          {t.username}
          <input value={username} autoComplete="username" onInput={(e) => setUsername((e.target as HTMLInputElement).value)} required />
        </label>
        <label>
          {t.password}
          <input
            type="password"
            value={password}
            autoComplete="current-password"
            autoFocus={!!server}
            onInput={(e) => setPassword((e.target as HTMLInputElement).value)}
            required
          />
        </label>
        {error && (
          <p class="error" role="alert">
            {error}
          </p>
        )}
        {unsent !== null ? (
          <div class="panel warn">
            <strong>{t.otherAccountTitle}</strong>
            <p>{t.otherAccountBody(unsent)}</p>
            <button type="button" onClick={() => setUnsent(null)}>
              {t.cancel}
            </button>{" "}
            <button
              type="button"
              class="danger"
              onClick={() => {
                setUnsent(null);
                void submit(true);
              }}
            >
              {t.signInAnyway}
            </button>
          </div>
        ) : (
          <button class="primary" type="submit" disabled={busy}>
            {t.signIn}
          </button>
        )}
      </form>
    </div>
  );
}
