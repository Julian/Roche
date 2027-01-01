<script lang="ts">
  import { untrack } from 'svelte';
  import type { ConsumptionStatus, EntryDetailRichPayload } from '../../lib/api/types';
  import { formatShortDate } from '../../lib/utils/dates';
  import {
    consumptionStatusLabel,
    entryKindDefaultListSlug,
    entryKindLabel,
    statusBadgeClass,
  } from '../../lib/utils/format';
  import DiaryLogEditForm from '../DiaryLogEditForm.svelte';

  interface Props {
    data: EntryDetailRichPayload;
    isArtist: boolean;
    busy: boolean;
    mergePreviewParam: string;
    onLogSubmit: (payload: {
      status: ConsumptionStatus;
      notes: string | null;
      rankAfter: boolean;
    }) => Promise<boolean>;
    onDeleteLog: (logId: string) => Promise<boolean>;
    onReloadEntry: () => Promise<void>;
    onAddToList: (listSlug: string) => Promise<void>;
    onRemoveFromList: (listSlug: string, listTitle: string) => Promise<void>;
    onMergePreviewSubmit: (query: string) => void;
    onConfirmMerge: (canonicalId: string, canonicalTitle: string) => Promise<boolean>;
  }

  let {
    data,
    isArtist,
    busy,
    mergePreviewParam,
    onLogSubmit,
    onDeleteLog,
    onReloadEntry,
    onAddToList,
    onRemoveFromList,
    onMergePreviewSubmit,
    onConfirmMerge,
  }: Props = $props();

  let logStatus = $state<ConsumptionStatus>('consumed');
  let logNotes = $state('');
  let logRankAfter = $state(true);
  let confirmDeleteLogId = $state<string | null>(null);
  let addListSlug = $state(
    untrack(() => data.available_manual_lists[0]?.slug ?? data.available_manual_lists[0]?.id ?? ''),
  );
  let mergeQuery = $state(untrack(() => mergePreviewParam));
  let confirmMergeId = $state<string | null>(null);

  let entry = $derived(data.detail.entry);
  let rankedAppearances = $derived(
    data.appearances.filter((app) => app.slug.trim().toLowerCase() !== 'starred'),
  );
  let artistNotesLogs = $derived(
    isArtist
      ? data.detail.log_history.filter((l) => Boolean(l.notes && l.notes.trim().length > 0))
      : [],
  );

  let entryId = $derived(data.detail.entry.id);
  let lastEntryId = untrack(() => data.detail.entry.id);
  $effect(() => {
    if (entryId !== lastEntryId) {
      lastEntryId = entryId;
      confirmDeleteLogId = null;
      confirmMergeId = null;
      logNotes = '';
    }
  });

  $effect(() => {
    mergeQuery = mergePreviewParam;
    confirmMergeId = null;
  });

  $effect(() => {
    if (logStatus !== 'consumed') {
      logRankAfter = false;
    }
  });

  $effect(() => {
    const lists = data.available_manual_lists;
    const firstValue = lists[0]?.slug ?? lists[0]?.id ?? '';
    const currentSlug = untrack(() => addListSlug);
    if (!lists.some((col) => (col.slug ?? col.id) === currentSlug)) {
      addListSlug = firstValue;
    }
  });

  async function handleLogFormSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (busy) return;
    const ok = await onLogSubmit({
      status: logStatus,
      notes: logNotes.trim() || null,
      rankAfter: logRankAfter,
    });
    if (ok) {
      logNotes = '';
    }
  }

  async function handleDeleteConfirm(logId: string): Promise<void> {
    if (busy) return;
    const ok = await onDeleteLog(logId);
    if (ok) {
      confirmDeleteLogId = null;
    }
  }

  async function handleAddListFormSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!addListSlug || busy) return;
    await onAddToList(addListSlug);
  }

  function handleMergeSearchSubmit(e: SubmitEvent): void {
    e.preventDefault();
    onMergePreviewSubmit(mergeQuery.trim());
  }

  async function handleMergeConfirmClick(
    canonicalId: string,
    canonicalTitle: string,
  ): Promise<void> {
    if (busy) return;
    const ok = await onConfirmMerge(canonicalId, canonicalTitle);
    if (ok) {
      confirmMergeId = null;
    }
  }
</script>

<aside
  class="entry-rail"
  aria-label={isArtist ? 'Rankings and lists' : 'Rankings, diary, and lists'}
>
  {#if rankedAppearances.length > 0}
    <section class="rail-block rail-card" aria-labelledby="rail-heading-rankings">
      <h3 id="rail-heading-rankings" class="mt-0">Rankings</h3>
      <ul class="rail-simple-list">
        {#each rankedAppearances as app (app.slug)}
          {@const canRankApp = app.rank !== null ? app.total >= 2 : app.total >= 1}
          {@const defaultKindSlug = entryKindDefaultListSlug(entry.kind)}
          {@const includeKindParam = defaultKindSlug === null || app.slug !== defaultKindSlug}
          <li class="ranking-app-row">
            <div>
              <a href={`/lists/${encodeURIComponent(app.slug)}`}>{app.title}</a>
              <div class="text-faint ranking-sub byline-tabular">
                {#if app.rank !== null}
                  #{app.rank} of {app.total}
                {:else if app.total > 0}
                  Unranked · {app.total} in list
                {:else}
                  Not yet ranked
                {/if}
              </div>
            </div>
            <div class="flex-row flex-center">
              {#if app.tier}
                <span class="tier-pill tier-{app.tier}">
                  <span class="sr-only">Tier</span>{app.tier}
                </span>
              {/if}
              {#if canRankApp}
                <a
                  class="btn btn-small btn-ghost"
                  aria-label={`Rank in ${app.title}`}
                  href={`/rank/${encodeURIComponent(app.slug)}?focus=${encodeURIComponent(entry.id)}${includeKindParam ? `&kind=${encodeURIComponent(entry.kind)}` : ''}`}
                >
                  Rank
                </a>
              {/if}
            </div>
          </li>
        {/each}
      </ul>
    </section>
  {/if}

  {#if !isArtist}
    <section class="rail-block rail-card" aria-labelledby="rail-heading-diary">
      <h3 id="rail-heading-diary" class="mt-0">Diary ({data.detail.total_log_count})</h3>
      {#if data.detail.log_history.length > 0}
        <ul class="rail-simple-list mb-md">
          {#each data.detail.log_history as log (log.id)}
            {@const logStatusText = consumptionStatusLabel(log.status)}
            {@const logDateText = formatShortDate(log.ts)}
            <li class="log-hist-row">
              <div class="flex-row flex-center">
                <span class="badge {statusBadgeClass(log.status)}">{logStatusText}</span>
                <span class="text-faint">{logDateText}</span>
                {#if confirmDeleteLogId === log.id}
                  <span class="inline-confirm ml-auto">
                    <button
                      type="button"
                      class="btn btn-small btn-primary"
                      disabled={busy}
                      onclick={() => void handleDeleteConfirm(log.id)}
                    >
                      Delete
                    </button>
                    <button
                      type="button"
                      class="btn btn-small btn-ghost"
                      disabled={busy}
                      onclick={() => {
                        confirmDeleteLogId = null;
                      }}
                    >
                      Cancel
                    </button>
                  </span>
                {:else}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost btn-danger-quiet ml-auto"
                    disabled={busy}
                    aria-label={`Delete ${logStatusText} log from ${logDateText}`}
                    onclick={() => {
                      confirmDeleteLogId = log.id;
                    }}
                  >
                    <span aria-hidden="true">×</span>
                  </button>
                {/if}
              </div>
              {#if log.notes}
                <p class="log-notes">{log.notes}</p>
              {/if}
              <DiaryLogEditForm
                logId={log.id}
                status={log.status}
                ts={log.ts}
                notes={log.notes}
                idPrefix="log"
                summarySrText={`${logStatusText} log from ${logDateText}`}
                disabled={busy}
                onSaved={onReloadEntry}
              />
            </li>
          {/each}
        </ul>
      {/if}

      <form class="rail-form" onsubmit={handleLogFormSubmit}>
        <div class="field">
          <label for="entry-log-status">Log Activity</label>
          <select id="entry-log-status" bind:value={logStatus}>
            <option value="consumed">Finished</option>
            <option value="started">Started</option>
            <option value="abandoned">Skipped</option>
          </select>
        </div>
        <div class="field">
          <label for="entry-log-notes">Notes (optional)</label>
          <textarea id="entry-log-notes" class="textarea-compact" bind:value={logNotes}></textarea>
        </div>
        <div class="field field-check">
          <input
            id="entry-log-rank"
            type="checkbox"
            bind:checked={logRankAfter}
            disabled={logStatus !== 'consumed'}
          />
          <label for="entry-log-rank">Rank immediately</label>
        </div>
        <button type="submit" class="btn btn-primary btn-small" disabled={busy}>Log</button>
      </form>
    </section>
  {:else if artistNotesLogs.length > 0}
    <section class="rail-block rail-card" aria-labelledby="rail-heading-notes">
      <h3 id="rail-heading-notes" class="mt-0">Notes</h3>
      <ul class="rail-simple-list">
        {#each artistNotesLogs as log (log.id)}
          <li class="log-hist-row">
            <div class="text-faint ranking-sub">{formatShortDate(log.ts)}</div>
            <p class="log-notes">{log.notes}</p>
          </li>
        {/each}
      </ul>
    </section>
  {/if}

  <section class="rail-block rail-card" aria-labelledby="rail-heading-lists">
    <h3 id="rail-heading-lists" class="mt-0">Lists</h3>
    {#if data.parent_lists.length > 0}
      <ul class="rail-simple-list mb-md">
        {#each data.parent_lists as pl (pl.id)}
          <li class="ranking-app-row">
            <a href={`/lists/${encodeURIComponent(pl.slug)}`}>{pl.title}</a>
            {#if pl.is_editable_manual}
              <button
                type="button"
                class="btn btn-small btn-ghost btn-danger-quiet"
                disabled={busy}
                aria-label={`Remove from ${pl.title}`}
                onclick={() => void onRemoveFromList(pl.slug, pl.title)}
              >
                <span aria-hidden="true">×</span>
              </button>
            {/if}
          </li>
        {/each}
      </ul>
    {:else}
      <p class="meta mb-sm">Not in any custom lists.</p>
    {/if}

    {#if data.available_manual_lists.length > 0}
      <form class="flex-row" onsubmit={handleAddListFormSubmit}>
        <label for="entry-add-list-select" class="sr-only">Add to list</label>
        <select id="entry-add-list-select" class="flex-1" bind:value={addListSlug}>
          {#each data.available_manual_lists as col (col.id)}
            <option value={col.slug ?? col.id}>{col.title}</option>
          {/each}
        </select>
        <button type="submit" class="btn btn-small btn-ghost" disabled={busy}>Add</button>
      </form>
    {/if}
  </section>

  <div class="rail-block rail-utility-block">
    <details
      class="editorial-panel rail-editorial-panel rail-merge-panel"
      open={Boolean(mergePreviewParam)}
    >
      <summary>Merge Duplicate…</summary>
      <form class="rail-form" onsubmit={handleMergeSearchSubmit}>
        <div class="field">
          <label for="merge-target-q">Canonical Entry Title or ID</label>
          <input
            id="merge-target-q"
            type="text"
            placeholder="Search target work…"
            bind:value={mergeQuery}
          />
        </div>
        <button type="submit" class="btn btn-small btn-ghost">Preview Merge</button>
      </form>

      {#if data.merge_preview_error}
        <div class="notice notice-error mt-sm" role="alert">{data.merge_preview_error}</div>
      {:else if data.merge_preview}
        {@const target = data.merge_preview}
        {@const targetPlainTitle = data.child_title_plain[target.entry.id] ?? target.entry.title}
        <div class="merge-preview-box mt-sm">
          <p class="meta mb-sm">
            Merge into <strong>{targetPlainTitle}</strong> ({entryKindLabel(target.entry.kind)},
            {target.total_log_count} logs)
          </p>
          {#if confirmMergeId === target.entry.id}
            <p class="meta mb-sm">This cannot be undone. Proceed with merge?</p>
            <div class="flex-row">
              <button
                type="button"
                class="btn btn-primary btn-small"
                disabled={busy}
                onclick={() => void handleMergeConfirmClick(target.entry.id, targetPlainTitle)}
              >
                Yes, Merge
              </button>
              <button
                type="button"
                class="btn btn-ghost btn-small"
                disabled={busy}
                onclick={() => {
                  confirmMergeId = null;
                }}
              >
                Cancel
              </button>
            </div>
          {:else}
            <button
              type="button"
              class="btn btn-primary btn-small"
              disabled={busy}
              onclick={() => {
                confirmMergeId = target.entry.id;
              }}
            >
              Confirm Merge
            </button>
          {/if}
        </div>
      {/if}
    </details>
  </div>
</aside>

<style>
  .byline-tabular {
    font-variant-numeric: lining-nums tabular-nums;
    font-feature-settings:
      'lnum' 1,
      'tnum' 1;
  }

  .rail-simple-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .ranking-app-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    padding: 0.42rem 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.88rem;
  }

  .ranking-app-row a {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
  }

  .ranking-app-row:last-child {
    border-bottom: none;
  }

  .ranking-sub {
    font-size: 0.76rem;
  }

  .log-hist-row {
    padding: 0.5rem 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.84rem;
  }

  .log-hist-row:last-child {
    border-bottom: none;
    padding-bottom: 0;
  }

  .log-notes {
    margin: 0.3rem 0 0;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
  }

  .inline-confirm {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }

  .rail-utility-block {
    padding: 0.25rem 0.15rem;
  }

  .rail-merge-panel :global(summary) {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    font-size: 0.78rem;
    color: var(--ink-faint);
  }

  .ml-auto {
    margin-left: auto;
  }

  .merge-preview-box {
    background: var(--paper);
    border: 1px solid var(--rule);
    padding: 0.65rem;
    border-radius: 2px;
  }

  @media (pointer: coarse) {
    .rail-merge-panel :global(summary) {
      min-height: 44px;
    }
  }

  @media (min-width: 601px) and (max-width: 960px) {
    .entry-rail {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(17.5rem, 1fr));
      gap: 1.15rem;
      align-items: start;
    }
    .entry-rail > .rail-block {
      margin-bottom: 0;
    }
  }
</style>
