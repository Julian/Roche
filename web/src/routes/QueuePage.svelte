<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { EntryKind, QueuesPayload } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { entryKindLabel } from '../lib/utils/format';
  import { compareTitlesIgnoringArticles } from '../lib/utils/sort';
  import { computeQueueUnreadDelta } from '../lib/utils/inboxUnread';
  import {
    QUEUE_SORT_OPTIONS,
    type QueueSortOption,
    filterInProgressRows,
    filterQueueRows,
    sortQueueRows,
  } from '../lib/utils/queueFilter';
  import {
    type FinishedRowTarget,
    type QueuePruneScope,
    deduplicateFinishedInProgressRow,
    deduplicateFinishedWantRow,
    pruneQueuePayload,
  } from '../lib/utils/queueState';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import AudioQueueList from '../components/AudioQueueList.svelte';
  import InProgressCatalogRow from '../components/InProgressCatalogRow.svelte';
  import ItemRow from '../components/ItemRow.svelte';
  import QuickLogForm from '../components/QuickLogForm.svelte';
  import QuickSaveUrlForm from '../components/QuickSaveUrlForm.svelte';
  import WantQueueRow from '../components/WantQueueRow.svelte';

  const queuesFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load queues.',
  });

  let data = $state<QueuesPayload | null>(null);
  let loading = $derived(queuesFetch.loading);
  let errorMsg = $derived(queuesFetch.error);
  let busyEntryIds = $state<Record<string, boolean>>({});
  let finishedRows = $state<Record<string, FinishedRowTarget>>({});
  let queueHeadingEl = $state<HTMLHeadingElement | null>(null);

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

  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data?.subscribed_feed_ids ?? []));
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
      .sort((a, b) => b.count - a.count || compareTitlesIgnoringArticles(a.label, b.label));
  });

  let hasActiveFilters = $derived(
    filterQuery.trim().length > 0 || selectedQueue !== 'all' || selectedKind !== 'all',
  );

  let visibleInProgress = $derived.by(() => {
    if (!data) return [];
    if (selectedQueue !== 'all') return [];
    return filterInProgressRows(data.in_progress, filterQuery, selectedKind, data.title_plain);
  });

  let visibleQueues = $derived.by(() => {
    const useLoadedOrder = loadedSort === sort;
    return queueFilteredSource
      .map((qview) => {
        const filtered = filterQueueRows(qview.rows, filterQuery, selectedKind, data?.title_plain);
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
    const isSortSwitch = background && data !== null && sortMode !== loadedSort;
    loadingSort = isSortSwitch;
    await queuesFetch.run((signal) => endpoints.catalog.queues(sortMode, signal), {
      background,
      preserveError: Boolean(data),
      onSuccess: (payload) => {
        data = payload;
        finishedRows = {};
        loadedSort = sortMode;
      },
      onError: (_err, msg) => {
        if (data) {
          if (isSortSwitch) {
            sort = loadedSort;
            syncUrl();
          }
          toast.show(msg, { isError: true });
          return false;
        }
      },
      onFinally: () => {
        loadingSort = false;
      },
    });
  }

  watchDataRevision(() => {
    void audioQueue.load(true);
    void loadQueues(sort, true);
  });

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
    return unsub;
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
      const res = await endpoints.catalog.completeWant(queueSlug, entryId, { rank_after: true });
      audioQueue.pruneLocal(entryId);
      if (audioQueue.count > 0) {
        void audioQueue.load(true);
      }
      toast.show(`Finished '${title}' & logged to Diary`);
      if (res.rank_slug) {
        const focusId = res.logged.entry.id || entryId;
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
      await endpoints.catalog.removeWant(queueSlug, entryId);
      toast.show(`Removed '${title}' from queue`, {
        onUndo: async () => {
          await endpoints.catalog.toggleEntryQueue(entryId, { queue: queueSlug });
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
</script>

<div class="layout-rail">
  <section class="queue-main" aria-label="Want queues">
    <div class="list-detail-head">
      <div class="list-detail-title-group">
        <h2 bind:this={queueHeadingEl} tabindex="-1">Queue</h2>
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
        <AudioQueueList
          showHeader
          heading="Audio Up Next"
          titleHtml={audioQueue.titleHtml}
          fallbackFocusEl={queueHeadingEl}
        />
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
                use:registerPageSearch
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
                    variant="queue"
                    titleHtml={data.title_html[row.item.id]}
                    titlePlain={data.title_plain[row.item.id]}
                    faviconCandidates={data.favicon_candidates[row.item.id] ?? []}
                    feedThumbnailUrl={row.item.feed_thumbnail_url}
                    returnTo={router.fullPath}
                    queueFinish={{
                      target: finishedRows[row.item.id] ?? null,
                      onFinished: () => {
                        const delta = computeQueueUnreadDelta(row.item, 'finish');
                        if (delta !== 0) refresh.adjustUnread(delta);
                      },
                      onRankTarget: handleInProgressRankTarget,
                      onDismiss: handleDismissFinishedRow,
                    }}
                    onTriageRemoved={(id, action) => {
                      if (action === 'dismiss') {
                        const delta = computeQueueUnreadDelta(row.item, 'dismiss');
                        if (delta !== 0) refresh.adjustUnread(delta);
                      }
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
                      const delta = computeQueueUnreadDelta(row.item, 'restore');
                      if (delta !== 0) refresh.adjustUnread(delta);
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
                    titlePlain={data.title_plain[row.entry.id]}
                    artistLinks={data.artist_links}
                    isReader={readerIds.has(row.entry.id)}
                    isSubscribedFeed={subscribedFeedIds.has(row.entry.id)}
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
                <WantQueueRow
                  {row}
                  index={idx}
                  {sort}
                  showPriorityRank={sort === 'priority' && loadedSort === 'priority'}
                  titleHtml={data.title_html[row.entry.id]}
                  titlePlain={data.title_plain[row.entry.id]}
                  faviconCandidates={data.favicon_candidates[row.entry.id] ?? []}
                  artistLinks={data.artist_links}
                  isReader={readerIds.has(row.entry.id)}
                  isSubscribedFeed={subscribedFeedIds.has(row.entry.id)}
                  returnTo={router.fullPath}
                  durationSeconds={data.entry_durations?.[row.entry.id] ?? null}
                  inProgressFraction={inProgressFractionById[row.entry.id] ?? 0}
                  inProgressBadge={inProgressBadgeById[row.entry.id]}
                  finishedTarget={finishedRows[row.entry.id] ?? null}
                  busy={Boolean(busyEntryIds[row.entry.id])}
                  onComplete={(entryId, plainTitle) =>
                    handleComplete(qview.collection.id, qSlug, entryId, plainTitle)}
                  onRemove={(entryId, plainTitle) =>
                    handleRemove(qview.collection.id, qSlug, entryId, plainTitle)}
                />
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
      <QuickSaveUrlForm
        variant="rail"
        urlId="queue-save-url"
        titleId="queue-save-title"
        showTitle
        onSaved={() => loadQueues(sort, true)}
      />
    </section>

    <section class="rail-block rail-card">
      <details class="editorial-panel rail-editorial-panel" open data-default-open>
        <summary>+ Add to Queue or Log</summary>
        <QuickLogForm
          idPrefix="queue-add"
          defaultKind="movie"
          defaultAction="want"
          actionLabel="Action"
          actionOptions={[
            { value: 'want', label: 'Queue' },
            { value: 'started', label: 'Started (In Progress)' },
            { value: 'consumed', label: 'Finished (Diary)' },
          ]}
          defaultRankAfter={false}
          hideRankWhenDisabled
          titlePlaceholder="e.g. Stalker"
          creatorsPlaceholder="Andrei Tarkovsky"
          yearPlaceholder="1979"
          onSaved={() => loadQueues(sort, true)}
        />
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
