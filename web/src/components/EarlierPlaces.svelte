<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<script lang="ts">
  // Earlier places in a book (ADR-0058): where each stretch of listening
  // ended, newest first, so a place that jumped somewhere wrong can be undone.
  import { api, type Schemas } from "../api/client";
  import { ago, clock } from "../lib/format";
  import { t, tError } from "../lib/i18n";
  import { live } from "../lib/live.svelte";
  import Alert from "./Alert.svelte";
  import Button from "./Button.svelte";

  let { bookId, onjump }: { bookId: string; onjump: (ms: number) => void } = $props();

  let items = $state<Schemas["EarlierPlace"][]>([]);
  let error = $state("");
  let loaded = $state(false);

  async function load(id: string) {
    const { data, error: err } = await api.GET("/me/progress/{bookId}/history", { params: { path: { bookId: id } } });
    loaded = true;
    if (err) error = tError(err.code, err.message);
    else {
      error = "";
      items = data?.items ?? [];
    }
  }

  $effect(() => {
    void live.tick;
    void load(bookId);
  });
</script>

<div class="stack">
  <p class="muted">{t("earlier.intro")}</p>
  {#if error}<Alert kind="error">{error}</Alert>{/if}
  {#if items.length}
    <ul>
      {#each items as p (p.saved_at + p.position_ms)}
        <li class="row">
          <Button variant="secondary" onclick={() => onjump(p.position_ms)}>
            {t("earlier.go_back", { time: clock(p.position_ms) })}
          </Button>
          <span class="muted">
            {p.device_name
              ? t("places.saved_on", { device: p.device_name, when: ago(p.saved_at) })
              : t("places.saved", { when: ago(p.saved_at) })}
          </span>
        </li>
      {/each}
    </ul>
  {:else if loaded && !error}
    <p class="muted">{t("earlier.none")}</p>
  {/if}
</div>

<style>
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: 0.5rem;
  }
  .row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem 1rem;
  }
</style>
