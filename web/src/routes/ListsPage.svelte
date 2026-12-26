<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError, buildQuery } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { CollectionSummary, ListsOverviewPayload } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import {
    ALL_SEARCHABLE_KINDS,
    entryKindLabel,
    isDynamicCollection,
  } from '../lib/utils/format';
  import { compareTitlesIgnoringArticles } from '../lib/utils/sort';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import { createDiscardGuard, registerUnsavedSurface } from '../lib/utils/unsavedChanges';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import Icons from '../components/Icons.svelte';
  import ListPreviewStrip from '../components/ListPreviewStrip.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import RowThumbnail from '../components/RowThumbnail.svelte';
  import TvCastMark from '../components/TvCastMark.svelte';

  const VIEW_KEY = 'roche_lists_view_v1';

  const overviewFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load lists.',
  });

  let data = $state<ListsOverviewPayload | null>(null);
  let loading = $derived(overviewFetch.loading);
  let errorMsg = $derived(overviewFetch.error);

  let viewMode = $state<'previews' | 'compact'>('previews');
  let showNewListForm = $state(false);
  let newListTitle = $state('');
  let newListSummary = $state('');
  let createBusy = $state(false);
  let newListDirty = $derived(
    showNewListForm && (newListTitle.trim().length > 0 || newListSummary.trim().length > 0),
  );

  const newListDiscardGuard = createDiscardGuard({
    isOpen: () => showNewListForm,
    isDirty: () => newListDirty,
    isBusy: () => createBusy,
    onConfirmDiscard: () => {
      newListTitle = '';
      newListSummary = '';
      showNewListForm = false;
    },
  });

  $effect(() => {
    if (!newListDirty) return;
    return registerUnsavedSurface(
      () => newListDirty,
      () => {
        newListTitle = '';
        newListSummary = '';
        showNewListForm = false;
      },
    );
  });

  let searchQ = $state('');
  let searchKind = $state('');

  let qParam = $derived(router.route.query.get('q') ?? '');
  let kindParam = $derived(router.route.query.get('kind') ?? '');
  let dynamicIds = $derived(new Set(data?.dynamic_collection_ids ?? []));
  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data?.subscribed_feed_ids ?? []));

  let manualLists = $derived.by(() => {
    if (!data) return [];
    return data.collections
      .filter((c) => !isDynamicCollection(c, dynamicIds))
      .sort(
        (a, b) =>
          b.comparison_count - a.comparison_count ||
          b.member_count - a.member_count ||
          compareTitlesIgnoringArticles(a.title, b.title),
      );
  });

  let mediaActive = $derived.by(() => {
    if (!data) return [];
    return data.collections
      .filter((c) => isDynamicCollection(c, dynamicIds) && c.member_count > 0)
      .sort(
        (a, b) =>
          b.comparison_count - a.comparison_count ||
          b.member_count - a.member_count ||
          compareTitlesIgnoringArticles(a.title, b.title),
      );
  });

  let mediaEmpty = $derived.by(() => {
    if (!data) return [];
    return data.collections
      .filter((c) => isDynamicCollection(c, dynamicIds) && c.member_count === 0)
      .sort((a, b) => compareTitlesIgnoringArticles(a.title, b.title));
  });

  let totalActiveLists = $derived(
    (data?.collections ?? []).filter((c) => {
      if (c.member_count > 0) return true;
      const gen = data?.generators[c.id];
      return Boolean(gen && (gen.enabled || gen.consumed_count + gen.abandoned_count > 0));
    }).length,
  );
  let totalEntries = $derived(
    (data?.collections ?? [])
      .filter((c) => isDynamicCollection(c, dynamicIds))
      .reduce((acc, c) => acc + c.member_count, 0),
  );
  let totalRanked = $derived(
    (data?.collections ?? []).filter((c) => c.comparison_count > 0).length,
  );

  async function loadOverview(): Promise<void> {
    await overviewFetch.run(
      (signal) =>
        endpoints.catalog.listsOverview(
          { q: qParam || undefined, kind: kindParam || undefined },
          signal,
        ),
      {
        onSuccess: (payload) => {
          data = payload;
        },
      },
    );
  }

  onMount(() => {
    router.setTitle('Lists');
    try {
      const saved = localStorage.getItem(VIEW_KEY);
      if (saved === 'compact' || saved === 'previews') viewMode = saved;
    } catch {
      // Ignore
    }
  });

  $effect(() => {
    void refresh.dataRevision;
    searchQ = qParam;
    searchKind = kindParam;
    untrack(() => {
      void loadOverview();
    });
    return () => overviewFetch.abort();
  });

  function setDensity(next: 'previews' | 'compact'): void {
    viewMode = next;
    try {
      localStorage.setItem(VIEW_KEY, next);
    } catch {
      // Ignore
    }
  }

  async function handleCreateList(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const title = newListTitle.trim();
    if (!title || createBusy) return;
    createBusy = true;
    try {
      const created = await endpoints.catalog.createList({
        title,
        summary: newListSummary.trim() || null,
      });
      newListTitle = '';
      newListSummary = '';
      showNewListForm = false;
      toast.show(`Created list '${created.title}'`);
      router.navigate(`/lists/${encodeURIComponent(created.slug ?? created.id)}`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to create list.', {
        isError: true,
      });
    } finally {
      createBusy = false;
    }
  }

  function handleSearchSubmit(e: SubmitEvent): void {
    e.preventDefault();
    const qs = buildQuery({ q: searchQ.trim() || undefined, kind: searchKind || undefined });
    router.navigate(`/lists${qs}`);
  }
</script>

{#snippet listRow(col: CollectionSummary, showMeta: boolean)}
  {@const slug = col.slug ?? col.id}
  {@const thumbs = data?.previews[col.id] ?? []}
  {@const gen = showMeta ? data?.generators[col.id] : undefined}
  <li class="list-row">
    <div class="list-row-main">
      <div class="list-row-head">
        <a class="list-row-title" href={`/lists/${encodeURIComponent(slug)}`}>
          {col.title}
        </a>
        <span class="list-count-badge">
          {#if gen && gen.total_pool > 0}
            {Math.min(gen.consumed_count + gen.abandoned_count, gen.total_pool)} / {gen.total_pool}
          {:else}
            {col.member_count}
          {/if}
        </span>
        {#if gen?.enabled}
          <span class="badge">Draw Active</span>
        {/if}
      </div>
      {#if showMeta && col.summary}
        <p class="list-row-summary">{col.summary}</p>
      {/if}
      {#if viewMode === 'previews' && thumbs.length > 0}
        <ListPreviewStrip {thumbs} />
      {/if}
    </div>
    <div class="list-row-actions">
      {#if col.member_count >= 2}
        <a class="btn btn-small btn-ghost" href={`/rank/${encodeURIComponent(slug)}`}>
          Rank{col.comparison_count > 0 ? ` · ${col.comparison_count}` : ''}
        </a>
      {/if}
    </div>
  </li>
{/snippet}

<div class="layout-rail">
  <section class="lists-main" id="roche-lists-main" data-lists-view={viewMode} aria-label="Lists">
    <div class="lists-top-bar">
      <h2>Lists</h2>
      <div class="segmented-switch view-mode-switch" role="group" aria-label="Display density">
        <button
          type="button"
          class="segmented-btn view-mode-btn"
          class:is-active={viewMode === 'previews'}
          aria-pressed={viewMode === 'previews'}
          onclick={() => setDensity('previews')}
        >
          <Icons name="previews_view" />
          <span>Previews</span>
        </button>
        <button
          type="button"
          class="segmented-btn view-mode-btn"
          class:is-active={viewMode === 'compact'}
          aria-pressed={viewMode === 'compact'}
          onclick={() => setDensity('compact')}
        >
          <Icons name="compact_view" />
          <span>Compact</span>
        </button>
      </div>
    </div>

    {#if errorMsg}
      <div class="notice notice-error" role="alert">{errorMsg}</div>
    {/if}

    {#if data?.invalid_kind}
      <div class="notice notice-error" role="alert">
        Unknown entry kind filter '{data.invalid_kind}'
      </div>
    {/if}

    {#if data?.search_entries}
      <section class="catalog-search-block" aria-label="Catalog search results">
        <div class="section-head mt-0">
          <h3>
            Catalog Matches ({data.search_entries.length}{data.search_truncated ? '+' : ''})
          </h3>
          <a class="section-action" href="/lists">Clear search</a>
        </div>
        {#if data.search_entries.length === 0}
          <p class="empty">No matching catalog works found.</p>
        {:else}
          <ul class="catalog-search-list">
            {#each data.search_entries as entry (entry.id)}
              {@const entryHref = resolveCatalogEntryHref(entry, {
                subscribedFeedIds,
                readerItemIds: readerIds,
                returnTo: router.fullPath,
              })}
              {@const dearrowState = dearrow.resolveEntry(entry, data.title_plain, data.title_html)}
              {@const hasReader = readerIds.has(entry.id)}
              {@const tvLink = smartTube.resolveLink({
                url: entry.url,
                kind: entry.kind,
                itemId: hasReader ? entry.id : null,
                title: data.title_plain[entry.id] ?? entry.title,
                channel: entry.creators[0] ?? null,
                preferServerResume: hasReader,
              })}
              <li class="catalog-search-row">
                <RowThumbnail
                  src={dearrowState.thumbnailUrl}
                  fallbackSrc={dearrowState.fallbackThumbnailUrl}
                  title={dearrowState.title}
                  href={entryHref}
                  onclick={tvLink.onclick}
                />
                <div class="catalog-search-body">
                  <a class="entry-link" href={entryHref} onclick={tvLink.onclick}>
                    <MathTitle html={dearrowState.titleHtml} text={dearrowState.title} />{#if tvLink.canCast}<TvCastMark
                        deviceName={tvLink.deviceName}
                      />{/if}
                  </a>
                  <span class="badge">{entryKindLabel(entry.kind)}</span>
                  {#if entry.creators.length > 0 || entry.release_year || tvLink.canCast}
                    <div class="entry-sub">
                      <CreatorLinks creators={entry.creators} artistLinks={data.artist_links} />
                      {#if entry.release_year}
                        {#if entry.creators.length > 0} · {/if}{entry.release_year}
                      {/if}
                      {#if tvLink.canCast}
                        {#if entry.creators.length > 0 || entry.release_year} · {/if}<a
                          class="meta-details-link"
                          href={entryHref}
                          aria-label={`Details for ${dearrowState.title}`}
                        >
                          Details
                        </a>
                      {/if}
                    </div>
                  {/if}
                </div>
              </li>
            {/each}
          </ul>
        {/if}
      </section>
    {/if}

    <div class="section-head">
      <h3>Your Lists</h3>
      <button
        type="button"
        class="btn btn-small btn-ghost js-new-list-toggle"
        aria-expanded={showNewListForm}
        onclick={() => {
          if (showNewListForm) {
            void newListDiscardGuard.requestClose();
          } else {
            showNewListForm = true;
          }
        }}
      >
        + New List
      </button>
    </div>

    {#if showNewListForm}
      <form class="new-list-form" data-list-form="create" onsubmit={handleCreateList}>
        <div class="field">
          <label for="list-title">List Title</label>
          <input
            id="list-title"
            name="title"
            type="text"
            required
            placeholder="e.g. Favorite Essays"
            bind:value={newListTitle}
          />
        </div>
        <div class="field">
          <label for="list-summary">Summary (optional)</label>
          <input
            id="list-summary"
            name="summary"
            type="text"
            placeholder="What belongs here?"
            bind:value={newListSummary}
          />
        </div>
        <div class="flex-row">
          <button type="submit" class="btn btn-primary btn-small" disabled={createBusy}>
            {createBusy ? 'Creating…' : 'Create List'}
          </button>
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => void newListDiscardGuard.requestClose()}
          >
            Cancel
          </button>
        </div>
      </form>
    {/if}

    {#if loading && !data}
      <p class="empty">Loading lists…</p>
    {:else if manualLists.length === 0}
      <p class="empty">No custom lists yet. Use + New List to start one.</p>
    {:else}
      <ul class="lists-active-list">
        {#each manualLists as col (col.id)}
          {@render listRow(col, true)}
        {/each}
      </ul>
    {/if}

    {#if mediaActive.length > 0 || mediaEmpty.length > 0}
      <div class="section-head">
        <h3>By Media Type</h3>
        <span class="section-action">{mediaActive.length} active · {mediaEmpty.length} empty</span>
      </div>

      {#if mediaActive.length > 0}
        <ul class="lists-active-list">
          {#each mediaActive as col (col.id)}
            {@render listRow(col, false)}
          {/each}
        </ul>
      {/if}

      {#if mediaEmpty.length > 0}
        <ul class="lists-empty-tiles">
          {#each mediaEmpty as col (col.id)}
            {@const slug = col.slug ?? col.id}
            <li>
              <a class="empty-tile" href={`/lists/${encodeURIComponent(slug)}`}>
                <span>{col.title}</span>
                <span class="text-faint">0</span>
              </a>
            </li>
          {/each}
        </ul>
      {/if}
    {/if}
  </section>

  <aside class="lists-rail" aria-label="Catalog search and stats">
    <section class="rail-block rail-card">
      <h3 class="mt-0">Search Catalog</h3>
      <form class="rail-form" onsubmit={handleSearchSubmit}>
        <div class="field">
          <label for="catalog-search-q">Title or Creator</label>
          <div class="search-kbd-wrap w-full">
            <input
              id="catalog-search-q"
              class="w-full"
              type="search"
              placeholder="e.g. Design"
              bind:value={searchQ}
              use:registerPageSearch
            />
            {#if !searchQ}
              <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
            {/if}
          </div>
        </div>
        <div class="field">
          <label for="catalog-search-kind">Type</label>
          <select id="catalog-search-kind" bind:value={searchKind}>
            <option value="">All types</option>
            {#each ALL_SEARCHABLE_KINDS as k (k.value)}
              <option value={k.value}>{k.label}</option>
            {/each}
          </select>
        </div>
        <div class="flex-row">
          <button type="submit" class="btn btn-primary btn-small">Search</button>
          {#if qParam || kindParam}
            <a class="btn btn-small btn-ghost" href="/lists">Reset</a>
          {/if}
        </div>
      </form>
    </section>

    <section class="rail-block rail-card">
      <h3 class="mt-0">Library</h3>
      <dl class="stats-dl">
        <div><dt>Active lists</dt><dd>{totalActiveLists}</dd></div>
        <div><dt>Catalog works</dt><dd>{totalEntries}</dd></div>
        <div><dt>Ranked lists</dt><dd>{totalRanked}</dd></div>
      </dl>
    </section>
  </aside>
</div>

<style>
  .lists-top-bar {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 0.75rem;
    flex-wrap: wrap;
    margin-bottom: 0.75rem;
  }

  .lists-top-bar h2 {
    margin: 0;
  }

  .new-list-form {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.85rem 1rem;
    margin: 0.5rem 0 1rem;
    display: flex;
    flex-direction: column;
    gap: 0.6rem;
  }

  ul.lists-active-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  li.list-row {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 0.75rem;
    padding: 0.72rem 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .list-row-main {
    flex: 1;
    min-width: 0;
  }

  .list-row-head {
    display: flex;
    align-items: baseline;
    gap: 0.45rem;
    flex-wrap: wrap;
  }

  .list-row-title {
    font-family: var(--display);
    font-size: 1.08rem;
    color: var(--ink);
    text-decoration: none;
  }

  .list-row-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .list-row-summary {
    margin: 0.2rem 0 0;
    font-size: 0.84rem;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
  }

  .lists-empty-tiles {
    list-style: none;
    padding: 0;
    margin: 0.75rem 0 0;
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(9.5rem, 1fr));
    gap: 0.45rem;
  }

  .empty-tile {
    display: flex;
    justify-content: space-between;
    align-items: center;
    padding: 0.42rem 0.65rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    text-decoration: none;
    color: var(--ink-soft);
    font-size: 0.84rem;
  }

  .empty-tile:hover {
    border-color: var(--control-border);
    color: var(--ink);
  }

  .catalog-search-block {
    margin-bottom: 1.5rem;
  }

  .catalog-search-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .catalog-search-list li.catalog-search-row {
    --row-thumb-width: 3.75rem;
    --row-thumb-placeholder-size: 1.2rem;
    display: flex;
    align-items: stretch;
    gap: 0.65rem;
    padding: 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .catalog-search-body {
    flex: 1 1 0;
    min-width: 0;
    padding-block: 0.5rem;
  }

  .entry-link {
    font-family: var(--display);
    font-size: 1rem;
    color: var(--ink);
    text-decoration: none;
    margin-right: 0.4rem;
  }

  .entry-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .entry-sub {
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .stats-dl {
    margin: 0;
    font-size: 0.88rem;
  }

  .stats-dl > div {
    display: flex;
    justify-content: space-between;
    padding: 0.3rem 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .stats-dl dt {
    color: var(--ink-soft);
  }

  .stats-dl dd {
    margin: 0;
    font-family: var(--mono);
    color: var(--ink);
  }
</style>
