<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { api, ApiError } from '../lib/api/client';
  import type { EntryKind, ItemDetail, QueuesPayload, QuickLogResponse } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    LOGGABLE_KINDS,
    entryKindLabel,
    extractDisplayHost,
    formatClockDuration,
    formatShortDate,
    normalizeUrlInput,
    parseCsvList,
  } from '../lib/utils/format';
  import { extractYouTubeVideoId, videoExternalHref } from '../lib/utils/video';
  import {
    QUEUE_SORT_OPTIONS,
    type QueueSortOption,
    filterInProgressRows,
    filterQueueRows,
    formatQueuedRelativeTime,
    sortQueueRows,
  } from '../lib/utils/queueFilter';
  import {
    type FinishedRowTarget,
    type QueuePruneScope,
    deduplicateFinishedInProgressRow,
    deduplicateFinishedWantRow,
    pruneQueuePayload,
  } from '../lib/utils/queueState';
  import AudioQueueList from '../components/AudioQueueList.svelte';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import Icons from '../components/Icons.svelte';
  import InProgressCatalogRow from '../components/InProgressCatalogRow.svelte';
  import ItemRow from '../components/ItemRow.svelte';
  import MathTitle from '../components/MathTitle.svelte';

  let data = $state<QueuesPayload | null>(null);
  let loading = $state(true);
  let errorMsg = $state<string | null>(null);
  let busy = $state(false);
  let busyEntryIds = $state<Record<string, boolean>>({});
  let finishedRows = $state<Record<string, FinishedRowTarget>>({});
  let loadController: AbortController | null = null;

  function parseSortParam(raw: string | null): QueueSortOption {
    if (
      raw === 'added_desc' ||
      raw === 'priority' ||
      raw === 'published_desc' ||
      raw === 'title_asc'
    ) {
      return raw;
    }
    return 'added_desc';
  }

  // Queue sort & filter state (defaults to Recently added, hydrated from URL)
  const initialQuery = router.route.query;
  let sort = $state<QueueSortOption>(parseSortParam(initialQuery.get('sort')));
  let loadedSort = $state<QueueSortOption>(parseSortParam(initialQuery.get('sort')));
  let loadingSort = $state(false);
  let filterQuery = $state(initialQuery.get('q') ?? '');
  let selectedQueue = $state<string>(initialQuery.get('queue') || 'all');
  let selectedKind = $state<string>(initialQuery.get('kind') || 'all');

  function syncUrl(): void {
    const sp = new URLSearchParams();
    if (sort !== 'added_desc') sp.set('sort', sort);
    if (filterQuery.trim()) sp.set('q', filterQuery.trim());
    if (selectedQueue !== 'all') sp.set('queue', selectedQueue);
    if (selectedKind !== 'all') sp.set('kind', selectedKind);
    router.replaceSearch(sp);
  }

  // Quick Save URL form
  let saveUrl = $state('');
  let saveTitle = $state('');

  // Quick Add to Queue form
  let addTitle = $state('');
  let addKind = $state<EntryKind>('movie');
  let addCreators = $state('');
  let addYear = $state('');
  let addAction = $state<'want' | 'started' | 'consumed'>('want');
  let addRankAfter = $state(false);

  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let inProgressBadgeById = $derived.by(() => {
    const map: Record<string, string> = {};
    for (const row of data?.in_progress ?? []) {
      if (row.source === 'item') {
        map[row.item.id] = `${Math.round(row.item.read_progress * 100)}%`;
      } else {
        map[row.entry.id] = 'Started';
      }
    }
    return map;
  });
  let inProgressFractionById = $derived.by(() => {
    const map: Record<string, number> = {};
    for (const row of data?.in_progress ?? []) {
      if (row.source === 'item') {
        map[row.item.id] = row.item.read_progress;
      }
    }
    return map;
  });

  let totalQueuedItems = $derived(
    (data?.queues ?? []).reduce((sum, q) => sum + q.rows.length, 0),
  );

  let queueFilteredSource = $derived.by(() => {
    if (!data) return [];
    if (selectedQueue === 'all') return data.queues;
    return data.queues.filter((q) => q.collection.id === selectedQueue);
  });

  let availableKinds = $derived.by(() => {
    const counts = new Map<EntryKind, number>();
    const seenIds = new Set<string>();
    if (selectedQueue === 'all') {
      for (const row of data?.in_progress ?? []) {
        const id = row.source === 'item' ? row.item.id : row.entry.id;
        if (seenIds.has(id)) continue;
        seenIds.add(id);
        const kind: EntryKind =
          row.source === 'item' ? (row.item.entry_kind ?? 'article') : row.entry.kind;
        counts.set(kind, (counts.get(kind) ?? 0) + 1);
      }
    }
    for (const q of queueFilteredSource) {
      for (const row of q.rows) {
        if (seenIds.has(row.entry.id)) continue;
        seenIds.add(row.entry.id);
        counts.set(row.entry.kind, (counts.get(row.entry.kind) ?? 0) + 1);
      }
    }
    return Array.from(counts.entries())
      .map(([kind, count]) => ({ kind, label: entryKindLabel(kind), count }))
      .sort((a, b) => b.count - a.count || a.label.localeCompare(b.label));
  });

  let hasActiveFilters = $derived(
    filterQuery.trim().length > 0 || selectedQueue !== 'all' || selectedKind !== 'all',
  );

  let visibleInProgress = $derived.by(() => {
    if (!data) return [];
    if (selectedQueue !== 'all') return [];
    return filterInProgressRows(data.in_progress, filterQuery, selectedKind);
  });

  let visibleQueues = $derived.by(() => {
    const useLoadedOrder =
      loadedSort === sort || (sort === 'priority' && loadedSort !== 'priority');
    return queueFilteredSource
      .map((qview) => {
        const filtered = filterQueueRows(qview.rows, filterQuery, selectedKind);
        const sorted = useLoadedOrder ? filtered : sortQueueRows(filtered, sort);
        return {
          ...qview,
          rows: sorted,
          totalCount: qview.rows.length,
        };
      })
      .filter((qview) => qview.rows.length > 0);
  });

  let matchingUniqueCount = $derived.by(() => {
    const ids = new Set<string>();
    for (const row of visibleInProgress) {
      ids.add(row.source === 'item' ? row.item.id : row.entry.id);
    }
    for (const qview of visibleQueues) {
      for (const row of qview.rows) {
        ids.add(row.entry.id);
      }
    }
    return ids.size;
  });

  let wantOrInProgressIds = $derived.by(() => {
    const ids = new Set<string>();
    for (const row of data?.in_progress ?? []) {
      ids.add(row.source === 'item' ? row.item.id : row.entry.id);
    }
    for (const qview of data?.queues ?? []) {
      for (const row of qview.rows) {
        ids.add(row.entry.id);
      }
    }
    return ids;
  });

  let extraAudioQueueCount = $derived(
    audioQueue.items.filter((item) => !wantOrInProgressIds.has(item.id)).length,
  );

  let totalQueueBadgeCount = $derived((data?.total_items ?? 0) + extraAudioQueueCount);

  let hasWantContent = $derived(
    Boolean(data && (data.in_progress.length > 0 || data.queues.length > 0)),
  );
  let hasAnyContent = $derived(audioQueue.count > 0 || hasWantContent);

  $effect(() => {
    const q = router.route.query;
    const nextSort = parseSortParam(q.get('sort'));
    const nextQ = q.get('q') ?? '';
    const nextQueue = q.get('queue') || 'all';
    const nextKind = q.get('kind') || 'all';

    if (untrack(() => sort) !== nextSort) {
      sort = nextSort;
      if (untrack(() => data !== null && loadedSort !== nextSort)) {
        void loadQueues(nextSort, true);
      }
    }
    if (untrack(() => filterQuery).trim() !== nextQ) {
      filterQuery = nextQ;
    }
    if (untrack(() => selectedQueue) !== nextQueue) {
      selectedQueue = nextQueue;
    }
    if (untrack(() => selectedKind) !== nextKind) {
      selectedKind = nextKind;
    }
  });

  $effect(() => {
    if (
      selectedQueue !== 'all' &&
      data &&
      !data.queues.some((q) => q.collection.id === selectedQueue)
    ) {
      selectedQueue = 'all';
      syncUrl();
    }
  });

  $effect(() => {
    if (
      selectedKind !== 'all' &&
      availableKinds.length > 0 &&
      !availableKinds.some((k) => k.kind === selectedKind)
    ) {
      selectedKind = 'all';
      syncUrl();
    }
  });

  function clearFilters(): void {
    filterQuery = '';
    selectedQueue = 'all';
    selectedKind = 'all';
    syncUrl();
  }

  async function loadQueues(sortMode: QueueSortOption = sort, background = false): Promise<void> {
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    const isSortSwitch = background && data !== null && sortMode !== loadedSort;
    if (!background) {
      loading = true;
    }
    loadingSort = isSortSwitch;
    if (!data) {
      errorMsg = null;
    }
    try {
      const payload = await api.get<QueuesPayload>(
        `/api/v1/catalog/queues?sort=${encodeURIComponent(sortMode)}`,
        controller.signal,
      );
      if (controller.signal.aborted) return;
      data = payload;
      finishedRows = {};
      loadedSort = sortMode;
      errorMsg = null;
    } catch (err) {
      if (controller.signal.aborted || (err instanceof DOMException && err.name === 'AbortError')) {
        return;
      }
      const msg = err instanceof ApiError ? err.message : 'Unable to load queues.';
      if (data) {
        if (isSortSwitch) {
          sort = loadedSort;
          syncUrl();
        }
        toast.show(msg, { isError: true });
      } else {
        errorMsg = msg;
      }
    } finally {
      if (loadController === controller && !controller.signal.aborted) {
        loading = false;
        loadingSort = false;
      }
    }
  }

  onMount(() => {
    router.setTitle('Queue');
    void loadQueues(sort);
    void audioQueue.load(true);
    const unsub = refresh.onRefreshComplete(() => {
      void audioQueue.load(true);
      if (Object.keys(finishedRows).length === 0) {
        void loadQueues(sort, true);
      }
    });
    return () => {
      unsub();
      loadController?.abort();
    };
  });

  function hasPendingRankRows(): boolean {
    return Object.keys(finishedRows).length > 0;
  }

  function clearFinishedEntry(entryId: string): void {
    if (!(entryId in finishedRows)) return;
    const next = { ...finishedRows };
    delete next[entryId];
    finishedRows = next;
  }

  function setEntryBusy(entryId: string, nextBusy: boolean): void {
    if (nextBusy) {
      busyEntryIds = { ...busyEntryIds, [entryId]: true };
    } else if (entryId in busyEntryIds) {
      const next = { ...busyEntryIds };
      delete next[entryId];
      busyEntryIds = next;
    }
  }

  function pruneRowLocally(entryId: string, scope: QueuePruneScope): void {
    if (scope === 'all') {
      clearFinishedEntry(entryId);
    }
    if (!data) return;
    data = pruneQueuePayload(data, entryId, scope);
  }

  function handleInProgressRankTarget(entryId: string, target: FinishedRowTarget | null): void {
    if (target) {
      finishedRows = { ...finishedRows, [entryId]: target };
      if (data) {
        data = deduplicateFinishedInProgressRow(data, entryId);
      }
    } else {
      clearFinishedEntry(entryId);
    }
  }

  function handleDismissFinishedRow(entryId: string): void {
    pruneRowLocally(entryId, 'all');
  }

  async function handleComplete(
    queueId: string,
    queueSlug: string,
    entryId: string,
    title: string,
  ): Promise<void> {
    if (busyEntryIds[entryId]) return;
    setEntryBusy(entryId, true);
    try {
      const res = await api.post<{ logged?: { entry?: { id?: string } }; rank_slug: string | null }>(
        `/api/v1/catalog/want/${encodeURIComponent(queueSlug)}/complete/${encodeURIComponent(entryId)}`,
        { rank_after: true },
      );
      audioQueue.pruneLocal(entryId);
      toast.show(`Finished '${title}' & logged to Diary`);
      if (res.rank_slug) {
        const focusId = res.logged?.entry?.id || entryId;
        finishedRows = {
          ...finishedRows,
          [entryId]: { rankSlug: res.rank_slug, focusId },
        };
        if (data) {
          data = deduplicateFinishedWantRow(data, entryId, queueId);
        }
      } else if (hasPendingRankRows()) {
        pruneRowLocally(entryId, 'all');
      } else {
        await loadQueues(sort, true);
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to complete item.', {
        isError: true,
      });
    } finally {
      setEntryBusy(entryId, false);
    }
  }

  async function handleRemove(
    queueId: string,
    queueSlug: string,
    entryId: string,
    title: string,
  ): Promise<void> {
    if (busyEntryIds[entryId]) return;
    if (entryId in finishedRows) {
      handleDismissFinishedRow(entryId);
      return;
    }
    setEntryBusy(entryId, true);
    try {
      await api.delete(
        `/api/v1/catalog/want/${encodeURIComponent(queueSlug)}/${encodeURIComponent(entryId)}`,
      );
      toast.show(`Removed '${title}' from queue`, {
        onUndo: async () => {
          await api.post(
            `/api/v1/catalog/entries/${encodeURIComponent(entryId)}/queue-toggle`,
            { queue: queueSlug },
          );
          await loadQueues(sort, true);
        },
      });
      if (hasPendingRankRows()) {
        pruneRowLocally(entryId, { queueId });
      } else {
        await loadQueues(sort, true);
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to remove from queue.', {
        isError: true,
      });
    } finally {
      setEntryBusy(entryId, false);
    }
  }

  async function handleSaveUrl(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const url = normalizeUrlInput(saveUrl);
    if (!url || busy) return;
    busy = true;
    try {
      const saved = await api.post<ItemDetail>('/api/v1/items/save', {
        url,
        title: saveTitle.trim() || null,
      });
      saveUrl = '';
      saveTitle = '';
      toast.show(`Saved '${saved.title}' to Queue`);
      await loadQueues(sort, true);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to save URL.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleAddWork(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const title = addTitle.trim();
    if (!title || busy) return;
    busy = true;
    try {
      const yr = addYear.trim() ? Number.parseInt(addYear.trim(), 10) : null;
      const res = await api.post<QuickLogResponse>('/api/v1/catalog/quick-log', {
        title,
        kind: addKind,
        action: addAction,
        creators: parseCsvList(addCreators),
        release_year: yr && Number.isFinite(yr) ? yr : null,
        rank_after: addAction !== 'started' && addRankAfter,
      });
      addTitle = '';
      addCreators = '';
      addYear = '';
      toast.show(
        res.action === 'want'
          ? `Added '${res.entry.title}' to ${res.queue_title ?? 'Queue'}`
          : res.action === 'started'
            ? `Started '${res.entry.title}'`
            : `Logged '${res.entry.title}' to Diary`,
      );
      if (res.rank_slug) {
        const wantQ = res.rank_want ? 'want=true&' : '';
        router.navigate(
          `/rank/${encodeURIComponent(res.rank_slug)}?${wantQ}focus=${encodeURIComponent(res.entry.id)}`,
        );
      } else {
        await loadQueues(sort, true);
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to save item.', { isError: true });
    } finally {
      busy = false;
    }
  }
</script>

<div class="layout-rail">
  <section class="queue-main" aria-label="Want queues">
    <div class="list-detail-head">
      <div class="list-detail-title-group">
        <h2>Queue</h2>
        {#if data || audioQueue.count > 0}
          <span class="list-count-badge">
            {#if hasActiveFilters && data}
              {matchingUniqueCount} of {totalQueueBadgeCount}
            {:else}
              {totalQueueBadgeCount}
            {/if}
          </span>
        {/if}
      </div>
    </div>

    {#if audioQueue.count > 0 || Boolean(audioQueue.error)}
      <section class="queue-section" aria-label="Audio Up Next">
        <AudioQueueList showHeader heading="Audio Up Next" />
      </section>
    {/if}

    {#if errorMsg}
      <div class="notice notice-error" role="alert">{errorMsg}</div>
    {:else if loading && !data && audioQueue.count === 0 && !audioQueue.error}
      <p class="empty">Loading queue…</p>
    {:else if data && !hasAnyContent && !audioQueue.error}
      <p class="empty">
        All queues are empty. Save a URL, add a book, movie, or album on the right, or use Play Next / + Up Next on any podcast episode.
      </p>
    {:else if data && hasWantContent}
      {#if hasWantContent}
        <div class="queue-controls">
          <div class="queue-controls-bar">
            <div class="queue-filter-search">
              <div class="search-kbd-wrap queue-filter-input-wrap">
                <label for="queue-filter-input" class="sr-only">Filter queued items</label>
                <input
                  id="queue-filter-input"
                  type="search"
                  placeholder="Filter queue by title, author, or site…"
                  bind:value={filterQuery}
                  oninput={syncUrl}
                />
                {#if !filterQuery}
                  <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
                {/if}
              </div>
              {#if filterQuery.trim().length > 0}
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  aria-label="Clear search filter"
                  onclick={() => {
                    filterQuery = '';
                    syncUrl();
                  }}
                >
                  Clear
                </button>
              {/if}
            </div>

            {#if data.queues.length > 0}
              <div class="queue-sort-control">
                <label for="queue-sort">Sort</label>
                <select
                  id="queue-sort"
                  value={sort}
                  onchange={(e) => {
                    const next = (e.currentTarget as HTMLSelectElement).value as QueueSortOption;
                    sort = next;
                    syncUrl();
                    void loadQueues(next, true);
                  }}
                >
                  {#each QUEUE_SORT_OPTIONS as opt (opt.value)}
                    <option value={opt.value}>{opt.label}</option>
                  {/each}
                </select>
              </div>
            {/if}
          </div>

          {#if data.queues.length > 1}
            <div class="pill-bar queue-pill-strip" role="group" aria-label="Filter by queue">
              <button
                type="button"
                class="pill"
                class:is-active={selectedQueue === 'all'}
                aria-pressed={selectedQueue === 'all'}
                onclick={() => {
                  selectedQueue = 'all';
                  syncUrl();
                }}
              >
                All ({totalQueuedItems})
              </button>
              {#each data.queues as qview (qview.collection.id)}
                <button
                  type="button"
                  class="pill"
                  class:is-active={selectedQueue === qview.collection.id}
                  aria-pressed={selectedQueue === qview.collection.id}
                  onclick={() => {
                    selectedQueue = selectedQueue === qview.collection.id ? 'all' : qview.collection.id;
                    syncUrl();
                  }}
                >
                  {qview.collection.title} ({qview.rows.length})
                </button>
              {/each}
            </div>
          {/if}

          {#if availableKinds.length > 1}
            <div class="pill-bar queue-pill-strip" role="group" aria-label="Filter by media type">
              <button
                type="button"
                class="pill"
                class:is-active={selectedKind === 'all'}
                aria-pressed={selectedKind === 'all'}
                onclick={() => {
                  selectedKind = 'all';
                  syncUrl();
                }}
              >
                All types
              </button>
              {#each availableKinds as kindOpt (kindOpt.kind)}
                <button
                  type="button"
                  class="pill"
                  class:is-active={selectedKind === kindOpt.kind}
                  aria-pressed={selectedKind === kindOpt.kind}
                  onclick={() => {
                    selectedKind = selectedKind === kindOpt.kind ? 'all' : kindOpt.kind;
                    syncUrl();
                  }}
                >
                  {kindOpt.label} ({kindOpt.count})
                </button>
              {/each}
            </div>
          {/if}
        </div>
      {/if}

      <div class:is-reloading={loadingSort || loading} aria-busy={loadingSort || loading}>
      {#if hasActiveFilters && visibleQueues.length === 0 && visibleInProgress.length === 0}
        <div class="queue-empty-filter">
          <p class="empty mt-0 mb-sm">No queued items match your current filters.</p>
          <button type="button" class="btn btn-small btn-ghost" onclick={clearFilters}>
            Clear filters
          </button>
        </div>
      {:else}
        {#if visibleInProgress.length > 0}
          <section class="queue-section" aria-label="In Progress">
            <div class="section-head">
              <h3>
                In Progress
                <span class="list-count-badge">{visibleInProgress.length}</span>
              </h3>
            </div>

            <ul class="inbox-list">
              {#each visibleInProgress as row (row.source === 'item' ? row.item.id : row.entry.id)}
                {#if row.source === 'item'}
                  <ItemRow
                    item={row.item}
                    titleHtml={data.title_html[row.item.id]}
                    returnTo={router.fullPath}
                    showProgress
                    showExcerpt={false}
                    queueMode
                    finishedRankTarget={finishedRows[row.item.id] ?? null}
                    onFinished={() => {
                      if (row.item.feed_id) refresh.adjustUnread(-1);
                    }}
                    onFinishedRankTarget={handleInProgressRankTarget}
                    onDismissFinished={handleDismissFinishedRow}
                    onTriageRemoved={(id, action) => {
                      if (action === 'dismiss' && row.item.feed_id) refresh.adjustUnread(-1);
                      if (hasPendingRankRows()) {
                        pruneRowLocally(
                          id,
                          action === 'finish' || !row.item.feed_id ? 'all' : 'in_progress_only',
                        );
                      } else {
                        void loadQueues(sort, true);
                      }
                    }}
                    onTriageRestored={() => {
                      if (row.item.feed_id) refresh.adjustUnread(1);
                      void loadQueues(sort, true);
                    }}
                    onQueueChanged={() => {
                      if (!hasPendingRankRows()) {
                        void loadQueues(sort, true);
                      }
                    }}
                  />
                {:else}
                  <InProgressCatalogRow
                    entry={row.entry}
                    ts={row.ts}
                    notes={row.notes}
                    titleHtml={data.title_html[row.entry.id]}
                    artistLinks={data.artist_links}
                    isReader={readerIds.has(row.entry.id)}
                    returnTo={router.fullPath}
                    queueMode
                    finishedRankTarget={finishedRows[row.entry.id] ?? null}
                    onFinishedRankTarget={handleInProgressRankTarget}
                    onDismissFinished={handleDismissFinishedRow}
                    onResolved={(resolvedId, outcome) => {
                      if (hasPendingRankRows()) {
                        pruneRowLocally(
                          resolvedId,
                          outcome === 'consumed' ? 'all' : 'in_progress_only',
                        );
                      } else {
                        void loadQueues(sort, true);
                      }
                    }}
                  />
                {/if}
              {/each}
            </ul>
          </section>
        {/if}

        {#each visibleQueues as qview (qview.collection.id)}
          {@const qSlug = qview.collection.slug ?? qview.collection.id}
          {@const baseSlug = qSlug.startsWith('want:') ? qSlug.slice(5) : qSlug}
          <section class="queue-section">
            <div class="section-head">
              <h3>
                {qview.collection.title}
                <span class="list-count-badge">
                  {#if qview.rows.length !== qview.totalCount}
                    {qview.rows.length} of {qview.totalCount}
                  {:else}
                    {qview.rows.length}
                  {/if}
                </span>
              </h3>
              {#if qview.totalCount >= 2}
                <a
                  class="section-action"
                  href={`/rank/${encodeURIComponent(baseSlug)}?want=true`}
                >
                  Rank Queue →
                </a>
              {/if}
            </div>

            <ol class="queue-list">
              {#each qview.rows as row, idx (row.entry.id)}
                {@const isReader = readerIds.has(row.entry.id)}
                {@const encodedReturn = encodeURIComponent(router.fullPath)}
                {@const detailsHref = isReader
                  ? `/reader/${encodeURIComponent(row.entry.id)}?return_to=${encodedReturn}`
                  : `/entries/${encodeURIComponent(row.entry.id)}?return_to=${encodedReturn}`}
                {@const extVideoHref = videoExternalHref(row.entry)}
                {@const ytVideoId = extractYouTubeVideoId(row.entry.url)}
                {@const canCastTv = Boolean(smartTube.activeDevice && ytVideoId)}
                {@const opensExternally = Boolean(extVideoHref)}
                {@const titleHref = extVideoHref ?? detailsHref}
                {@const durationSeconds =
                  data.entry_durations?.[row.entry.id] ??
                  (typeof row.entry.metadata?.duration === 'number'
                    ? row.entry.metadata.duration
                    : typeof row.entry.metadata?.duration_seconds === 'number'
                      ? row.entry.metadata.duration_seconds
                      : null)}
                {@const progressFrac = inProgressFractionById[row.entry.id] ?? 0}
                {@const tvCastTarget = {
                  url: row.entry.url,
                  itemId: isReader ? row.entry.id : null,
                  title: row.entry.title,
                  channel: row.entry.creators[0] ?? null,
                  readProgress: progressFrac,
                  duration: durationSeconds,
                }}
                {@const videoDuration = opensExternally ? formatClockDuration(durationSeconds) : null}
                {@const host = extractDisplayHost(row.entry.url)}
                {@const queuedTime = formatQueuedRelativeTime(row.added_at ?? row.entry.created_at)}
                {@const publishedLabel =
                  formatShortDate(row.entry.published_at) ||
                  (row.entry.release_year !== null ? String(row.entry.release_year) : '')}
                {@const finishedTarget = finishedRows[row.entry.id] ?? null}
                {@const isRowBusy = Boolean(busyEntryIds[row.entry.id])}
                <li class="queue-item-row" class:is-finished={Boolean(finishedTarget)}>
                  <div class="queue-item-left">
                    {#if sort === 'priority' && loadedSort === 'priority'}
                      <span class="queue-rank-num">{row.rank > 0 ? row.rank : idx + 1}</span>
                    {/if}
                    {#if opensExternally && row.entry.thumbnail_url}
                      <a
                        href={titleHref}
                        target={canCastTv ? undefined : '_blank'}
                        rel="noopener noreferrer"
                        class="queue-thumb-link"
                        tabindex="-1"
                        aria-hidden="true"
                        onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
                      >
                        <img
                          class="queue-thumb"
                          src={row.entry.thumbnail_url}
                          alt=""
                          loading="lazy"
                          referrerpolicy="no-referrer"
                        />
                      </a>
                    {/if}
                    <div class="queue-item-main">
                      <div class="queue-item-title">
                        <a
                          href={titleHref}
                          target={opensExternally && !canCastTv ? '_blank' : undefined}
                          rel={opensExternally ? 'noopener noreferrer' : undefined}
                          onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
                        >
                          <MathTitle html={data.title_html[row.entry.id]} text={row.entry.title} />{#if canCastTv}<span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else if opensExternally}<span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>{/if}
                        </a>
                      </div>
                      <div class="queue-item-meta">
                        {#if sort === 'published_desc' && publishedLabel}
                          <span class="queue-added-time">{publishedLabel}</span>
                        {:else if queuedTime && sort !== 'priority'}
                          <span class="queue-added-time">{queuedTime}</span>
                        {/if}
                        {#if row.entry.creators.length > 0}
                          <span>
                            <CreatorLinks creators={row.entry.creators} artistLinks={data.artist_links} />
                          </span>
                        {/if}
                        {#if videoDuration}
                          <span>{videoDuration}</span>
                        {/if}
                        {#if host}
                          <span>{host}</span>
                        {/if}
                        <span>{entryKindLabel(row.entry.kind)}</span>
                        {#if queuedTime && (sort === 'priority' || (sort === 'published_desc' && publishedLabel))}
                          <span>{queuedTime}</span>
                        {/if}
                        {#if finishedTarget}
                          <span class="badge badge-finished">
                            {opensExternally ? '✓ Watched' : '✓ Finished'}
                          </span>
                        {:else if inProgressBadgeById[row.entry.id]}
                          <span class="badge badge-started">{inProgressBadgeById[row.entry.id]}</span>
                        {/if}
                        {#if opensExternally}
                          <a
                            class="queue-meta-link"
                            href={detailsHref}
                            aria-label={`Details for ${row.entry.title}`}
                          >
                            Details
                          </a>
                        {/if}
                      </div>
                    </div>
                  </div>

                  <div class="inbox-controls">
                    {#if canCastTv && ytVideoId && !finishedTarget}
                      <button
                        type="button"
                        class="btn btn-small btn-ghost"
                        title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
                        onclick={() =>
                          void smartTube.queueVideo({
                            videoId: ytVideoId,
                            itemId: isReader ? row.entry.id : null,
                            title: row.entry.title,
                            channel: row.entry.creators[0] ?? null,
                          })}
                      >
                        + TV Queue
                      </button>
                    {/if}
                    <button
                      type="button"
                      class="btn btn-small"
                      class:btn-primary={Boolean(finishedTarget)}
                      class:btn-ghost={!finishedTarget}
                      data-queue-action={finishedTarget ? 'rank' : 'finish'}
                      title={finishedTarget
                        ? 'Rank now'
                        : opensExternally
                          ? 'Mark watched'
                          : 'Mark finished'}
                      aria-disabled={isRowBusy ? 'true' : undefined}
                      onclick={() => {
                        if (isRowBusy) return;
                        if (finishedTarget) {
                          router.navigate(
                            `/rank/${encodeURIComponent(finishedTarget.rankSlug)}?focus=${encodeURIComponent(finishedTarget.focusId)}`,
                          );
                        } else {
                          void handleComplete(qview.collection.id, qSlug, row.entry.id, row.entry.title);
                        }
                      }}
                    >
                      {finishedTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {row.entry.title}</span>
                    </button>
                    <button
                      type="button"
                      class="btn btn-small btn-ghost btn-danger-quiet"
                      data-queue-action="dismiss"
                      aria-label={finishedTarget
                        ? `Dismiss ${row.entry.title}`
                        : `Remove ${row.entry.title} from queue`}
                      title={finishedTarget ? 'Dismiss from list' : 'Remove from queue'}
                      disabled={isRowBusy}
                      onclick={() => void handleRemove(qview.collection.id, qSlug, row.entry.id, row.entry.title)}
                    >
                      <Icons name="dismiss" />
                    </button>
                  </div>
                </li>
              {/each}
            </ol>
          </section>
        {/each}
      {/if}
      </div>
    {/if}
  </section>

  <aside class="queue-rail" aria-label="Add to queue">
    <section class="rail-block rail-card">
      <h3 class="mt-0">Quick Save URL</h3>
      <form class="rail-form" onsubmit={handleSaveUrl}>
        <div class="field">
          <label for="queue-save-url">URL</label>
          <input
            id="queue-save-url"
            type="text"
            required
            placeholder="https://example.org/essay"
            bind:value={saveUrl}
          />
        </div>
        <div class="field">
          <label for="queue-save-title">Title (optional)</label>
          <input id="queue-save-title" type="text" placeholder="Auto-detected" bind:value={saveTitle} />
        </div>
        <button type="submit" class="btn btn-primary btn-small" disabled={busy}>Save to Queue</button>
      </form>
    </section>

    <section class="rail-block rail-card">
      <details class="editorial-panel rail-editorial-panel" open data-default-open>
        <summary>+ Add to Queue or Log</summary>
        <form class="rail-form" onsubmit={handleAddWork}>
          <div class="field">
            <label for="queue-add-title">Title</label>
            <input id="queue-add-title" type="text" required placeholder="e.g. Stalker" bind:value={addTitle} />
          </div>
          <div class="field">
            <label for="queue-add-kind">Type</label>
            <select id="queue-add-kind" bind:value={addKind}>
              {#each LOGGABLE_KINDS as k (k.value)}
                <option value={k.value}>{k.label}</option>
              {/each}
            </select>
          </div>
          <div class="field">
            <label for="queue-add-action">Action</label>
            <select id="queue-add-action" bind:value={addAction}>
              <option value="want">Queue</option>
              <option value="started">Started (In Progress)</option>
              <option value="consumed">Finished (Diary)</option>
            </select>
          </div>
          <div class="field">
            <label for="queue-add-creators">Creators</label>
            <input id="queue-add-creators" type="text" placeholder="Andrei Tarkovsky" bind:value={addCreators} />
          </div>
          <div class="field">
            <label for="queue-add-year">Year</label>
            <input id="queue-add-year" type="number" min="1000" max="2100" placeholder="1979" bind:value={addYear} />
          </div>
          {#if addAction !== 'started'}
            <div class="field field-check">
              <input id="queue-add-rank" type="checkbox" bind:checked={addRankAfter} />
              <label for="queue-add-rank">Rank immediately</label>
            </div>
          {/if}
          <button type="submit" class="btn btn-primary btn-small" disabled={busy}>Save</button>
        </form>
      </details>
    </section>
  </aside>
</div>

<style>
  .queue-controls {
    margin: 0.35rem 0 1.25rem;
  }

  .queue-controls-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.6rem 0.9rem;
    margin-bottom: 0.65rem;
  }

  .queue-filter-search {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    flex: 1 1 14rem;
    min-width: 0;
  }

  .queue-filter-input-wrap {
    flex: 1 1 auto;
    min-width: 0;
  }

  .queue-filter-search input {
    flex: 1 1 auto;
    min-width: 0;
    width: 100%;
    padding: 0.32rem 1.75rem 0.32rem 0.6rem;
    font-size: 0.86rem;
  }

  .queue-sort-control {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    flex-shrink: 0;
  }

  .queue-sort-control label {
    font-size: 0.75rem;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--ink-soft);
    white-space: nowrap;
  }

  .queue-sort-control select {
    padding: 0.3rem 0.55rem;
    font-size: 0.84rem;
  }

  .queue-pill-strip {
    margin: 0.35rem 0 0;
  }

  .queue-empty-filter {
    padding: 1.5rem 1.25rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    margin: 0.5rem 0 1.5rem;
  }

  .queue-section {
    margin-bottom: 1.75rem;
  }

  ol.queue-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  li.queue-item-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.6rem 1rem;
    padding: 0.68rem 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .queue-item-left {
    display: flex;
    align-items: baseline;
    gap: 0.65rem;
    flex: 1 1 0;
    min-width: 0;
  }

  .queue-thumb-link {
    flex-shrink: 0;
    align-self: center;
    text-decoration: none;
  }

  .queue-thumb {
    width: 4.8rem;
    height: 2.7rem;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    display: block;
  }

  .queue-item-main {
    flex: 1 1 0;
    min-width: 0;
  }

  .queue-rank-num {
    width: 1.6rem;
    flex-shrink: 0;
    text-align: right;
    font-family: var(--mono);
    font-size: 0.8rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
  }

  .queue-item-title {
    overflow-wrap: break-word;
  }

  .queue-item-title a {
    font-family: var(--display);
    font-size: 1.03rem;
    color: var(--ink);
    text-decoration: none;
  }

  .queue-item-title a:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .queue-item-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.25rem 0.6rem;
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-top: 0.14rem;
  }

  .queue-added-time {
    color: var(--ink-soft);
    font-variant-numeric: lining-nums tabular-nums;
  }

  .queue-meta-link {
    font-size: 0.76rem;
    color: var(--link);
    text-decoration: none;
  }

  .queue-meta-link:hover {
    color: var(--link-hover);
    text-decoration: underline;
  }

  li.queue-item-row.is-finished .queue-item-title a {
    color: var(--ink-soft);
  }

  .inbox-controls {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    flex-shrink: 0;
    flex-wrap: wrap;
  }

  @media (max-width: 640px) {
    li.queue-item-row {
      flex-direction: column;
      align-items: stretch;
      gap: 0.5rem;
    }

    .inbox-controls {
      width: 100%;
      justify-content: flex-start;
    }
  }

  @media (max-width: 600px) {
    .queue-filter-search {
      flex-basis: 100%;
    }

    .queue-sort-control {
      width: 100%;
      justify-content: space-between;
    }

    .queue-sort-control select {
      flex: 1;
      min-width: 0;
    }
  }
</style>
