<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { apiErrorMessage } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import { WANT_TO_READ_SLUG, type EntryKind, type QueuesPayload } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { entryKindLabel, entryKindListTitle } from '../lib/utils/format';
  import { computeQueueUnreadDelta } from '../lib/utils/inboxUnread';
  import {
    QUEUE_SORT_OPTIONS,
    type QueueSortOption,
    filterInProgressRows,
    filterQueueRows,
    resolveQueueKindFromQuery,
  } from '../lib/utils/queueFilter';
  import {
    type FinishedRowTarget,
    type QueuePruneScope,
    deduplicateFinishedInProgressRow,
    deduplicateFinishedWantRow,
    pruneQueuePayload,
  } from '../lib/utils/queueState';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import { compareTitlesIgnoringArticles } from '../lib/utils/sort';
  import { addItemToQueue, isVideoItem } from '../lib/utils/video';
  import {
    aspectForEntryKind,
    computeArtworkCoverage,
    countRowKinds,
    defaultQueueViewConfig,
    parseEntryKind,
    queueViewScopeKey,
    resolveCollectionAspect,
  } from '../lib/utils/viewMode';
  import { createScopedViewMode } from '../lib/utils/viewModeController.svelte';
  import { completeWantToastMessage } from '../lib/utils/wantEntry';
  import AudioQueueList from '../components/AudioQueueList.svelte';
  import Icons from '../components/Icons.svelte';
  import InProgressCatalogRow from '../components/InProgressCatalogRow.svelte';
  import ItemRow from '../components/ItemRow.svelte';
  import QuickLogForm from '../components/QuickLogForm.svelte';
  import QuickSaveUrlForm from '../components/QuickSaveUrlForm.svelte';
  import ViewModeControls from '../components/ViewModeControls.svelte';
  import WantQueueRow from '../components/WantQueueRow.svelte';
  import WantQueueVisualGrid from '../components/WantQueueVisualGrid.svelte';

  const queuesFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load queue.',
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

  // Queue sort & filter state (defaults to Recently added, hydrated & normalized from URL)
  const initialQuery = router.route.query;
  const initialKindState = resolveQueueKindFromQuery(initialQuery);
  let sort = $state<QueueSortOption>(parseSortParam(initialQuery.get('sort')));
  let loadedSort = $state<QueueSortOption>(parseSortParam(initialQuery.get('sort')));
  let loadingSort = $state(false);
  let filterQuery = $state(initialQuery.get('q') ?? '');
  let selectedKind = $state<string>(initialKindState.kind);

  let parsedSelectedKind = $derived(selectedKind !== 'all' ? parseEntryKind(selectedKind) : null);
  let baseRows = $derived(data?.queue.rows ?? []);
  let baseKindCounts = $derived(countRowKinds(baseRows));
  let baseRowsForKind = $derived(
    parsedSelectedKind ? baseRows.filter((r) => r.entry.kind === parsedSelectedKind) : baseRows,
  );
  let baseCoverage = $derived(computeArtworkCoverage(baseRowsForKind));
  let homogeneousKind = $derived(baseKindCounts.length === 1 ? baseKindCounts[0]![0] : null);
  let effectiveDominantKind = $derived(parsedSelectedKind ?? homogeneousKind);
  let queueAspect = $derived(
    parsedSelectedKind
      ? aspectForEntryKind(parsedSelectedKind)
      : resolveCollectionAspect(homogeneousKind, baseKindCounts),
  );

  const viewMode = createScopedViewMode({
    getScopeKey: () => queueViewScopeKey(parsedSelectedKind),
    getDefaultConfig: () =>
      defaultQueueViewConfig({
        selectedKind: parsedSelectedKind,
        rows: baseRows,
        baselineCoverage: baseCoverage,
      }),
    getAspect: () => queueAspect,
  });

  function syncUrl(opts?: { resetViewParams?: boolean }): void {
    const sp = new URLSearchParams();
    if (sort !== 'added_desc') sp.set('sort', sort);
    if (filterQuery.trim()) sp.set('q', filterQuery.trim());
    if (selectedKind !== 'all') sp.set('kind', selectedKind);

    if (!opts?.resetViewParams) {
      const emitted = viewMode.emittedQueryParams();
      if (emitted.view) sp.set('view', emitted.view);
      if (emitted.labels) sp.set('labels', emitted.labels);
      if (emitted.cols) sp.set('cols', emitted.cols);
    }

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

  let availableKinds = $derived.by(() => {
    const counts = new Map<EntryKind, number>();
    const seenIds = new Set<string>();
    for (const row of data?.in_progress ?? []) {
      const id = row.source === 'item' ? row.item.id : row.entry.id;
      if (seenIds.has(id)) continue;
      seenIds.add(id);
      const kind: EntryKind =
        row.source === 'item' ? (row.item.entry_kind ?? 'article') : row.entry.kind;
      counts.set(kind, (counts.get(kind) ?? 0) + 1);
    }
    for (const row of data?.queue.rows ?? []) {
      if (seenIds.has(row.entry.id)) continue;
      seenIds.add(row.entry.id);
      counts.set(row.entry.kind, (counts.get(row.entry.kind) ?? 0) + 1);
    }
    return Array.from(counts.entries())
      .map(([kind, count]) => ({ kind, label: entryKindLabel(kind), count }))
      .toSorted((a, b) => b.count - a.count || compareTitlesIgnoringArticles(a.label, b.label));
  });

  let hasActiveFilters = $derived(filterQuery.trim().length > 0 || selectedKind !== 'all');

  let visibleInProgress = $derived.by(() => {
    if (!data) return [];
    return filterInProgressRows(
      data.in_progress,
      filterQuery,
      selectedKind,
      data.title_plain,
      (url, originalTitle) => dearrow.peekTitle(url, originalTitle),
      data.entry_feed_titles,
    );
  });

  let visibleQueueRows = $derived.by(() => {
    if (!data) return [];
    return filterQueueRows(
      data.queue.rows,
      filterQuery,
      selectedKind,
      data.title_plain,
      (url, originalTitle) => dearrow.peekTitle(url, originalTitle),
      data.entry_feed_titles,
    );
  });

  let queuedCountForSelectedKind = $derived.by(() => {
    const rows = data?.queue.rows ?? [];
    if (!parsedSelectedKind) return rows.length;
    return rows.filter((r) => r.entry.kind === parsedSelectedKind).length;
  });

  let canPrioritize = $derived(queuedCountForSelectedKind >= 2);
  let prioritizeHref = $derived(
    parsedSelectedKind
      ? `/rank/queue?want=true&kind=${encodeURIComponent(parsedSelectedKind)}`
      : '/rank/queue?want=true',
  );
  let prioritizeLabel = $derived(
    parsedSelectedKind ? `Prioritize ${entryKindListTitle(parsedSelectedKind)} →` : 'Prioritize →',
  );

  let matchingUniqueCount = $derived.by(() => {
    const ids = new Set<string>();
    for (const row of visibleInProgress) {
      ids.add(row.source === 'item' ? row.item.id : row.entry.id);
    }
    for (const row of visibleQueueRows) {
      ids.add(row.entry.id);
    }
    return ids.size;
  });

  let wantOrInProgressIds = $derived.by(() => {
    const ids = new Set<string>();
    for (const row of data?.in_progress ?? []) {
      ids.add(row.source === 'item' ? row.item.id : row.entry.id);
    }
    for (const row of data?.queue.rows ?? []) {
      ids.add(row.entry.id);
    }
    return ids;
  });

  let extraAudioQueueCount = $derived(
    audioQueue.items.filter((item) => !wantOrInProgressIds.has(item.id)).length,
  );

  let totalQueueBadgeCount = $derived((data?.total_items ?? 0) + extraAudioQueueCount);

  let hasWantContent = $derived(
    Boolean(data && (data.in_progress.length > 0 || data.queue.rows.length > 0)),
  );
  let hasAnyContent = $derived(audioQueue.count > 0 || hasWantContent);
  let showPriorityRank = $derived(sort === 'priority' && loadedSort === 'priority');
  let showKindSelect = $derived(availableKinds.length > 1 || selectedKind !== 'all');
  let showQueuedSectionHeading = $derived(visibleInProgress.length > 0 || audioQueue.count > 0);

  $effect(() => {
    if (!dearrow.enabled || !filterQuery.trim() || !data) return;
    const urls: Array<string | null | undefined> = [];
    for (const row of data.in_progress) {
      urls.push(row.source === 'item' ? row.item.url : row.entry.url);
    }
    for (const row of data.queue.rows) {
      urls.push(row.entry.url);
    }
    dearrow.prefetchUrls(urls);
  });

  $effect(() => {
    const q = router.route.query;
    const nextSort = parseSortParam(q.get('sort'));
    const nextQ = q.get('q') ?? '';
    const resolvedKind = resolveQueueKindFromQuery(q);
    const nextKind = resolvedKind.kind;

    if (untrack(() => sort) !== nextSort) {
      sort = nextSort;
      if (untrack(() => data !== null && loadedSort !== nextSort)) {
        void loadQueues(nextSort, true);
      }
    }
    if (untrack(() => filterQuery).trim() !== nextQ) {
      filterQuery = nextQ;
    }
    if (untrack(() => selectedKind) !== nextKind) {
      selectedKind = nextKind;
    }
    if (resolvedKind.needsCanonicalSync) {
      untrack(() => syncUrl());
    }
  });

  $effect(() => {
    if (
      selectedKind !== 'all' &&
      data !== null &&
      !availableKinds.some((k) => k.kind === selectedKind)
    ) {
      selectedKind = 'all';
      syncUrl({ resetViewParams: true });
    }
  });

  function clearFilters(): void {
    const kindChanged = selectedKind !== 'all';
    filterQuery = '';
    selectedKind = 'all';
    syncUrl({ resetViewParams: kindChanged });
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
        return undefined;
      },
      onFinally: () => {
        loadingSort = false;
      },
    });
  }

  watchDataRevision(
    (trigger) => {
      void audioQueue.load(true);
      if (trigger === 'revision' || Object.keys(finishedRows).length === 0) {
        void loadQueues(sort, true);
      }
    },
    { onRefreshComplete: true },
  );

  onMount(() => {
    router.setTitle('Queue');
    void loadQueues(sort);
    void audioQueue.load(true);
    return viewMode.registerShortcut({
      isEnabled: () => visibleQueueRows.length > 0,
      isModalOpen: () => modals.anyOpen,
    });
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

  async function handleComplete(entryId: string, title: string): Promise<void> {
    if (busyEntryIds[entryId]) return;
    const queueSlug = data?.queue.collection.slug ?? WANT_TO_READ_SLUG;
    const completedEntry = data?.queue.rows.find((r) => r.entry.id === entryId)?.entry ?? null;
    setEntryBusy(entryId, true);
    try {
      const res = await endpoints.catalog.completeWant(queueSlug, entryId, { rank_after: true });
      audioQueue.pruneLocal(entryId);
      if (audioQueue.count > 0 || completedEntry?.kind === 'podcast_episode') {
        void audioQueue.load(true);
      }
      toast.show(completeWantToastMessage(title, isVideoItem(completedEntry)));
      if (res.rank_slug) {
        const focusId = res.logged.entry.id || entryId;
        finishedRows = {
          ...finishedRows,
          [entryId]: { rankSlug: res.rank_slug, focusId },
        };
        if (data) {
          data = deduplicateFinishedWantRow(data, entryId);
        }
      } else if (hasPendingRankRows()) {
        pruneRowLocally(entryId, 'all');
      } else {
        await loadQueues(sort, true);
      }
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to complete item.'), {
        isError: true,
      });
    } finally {
      setEntryBusy(entryId, false);
    }
  }

  async function handleRemove(entryId: string, title: string): Promise<void> {
    if (busyEntryIds[entryId]) return;
    if (entryId in finishedRows) {
      handleDismissFinishedRow(entryId);
      return;
    }
    const queueSlug = data?.queue.collection.slug ?? WANT_TO_READ_SLUG;
    setEntryBusy(entryId, true);
    try {
      await endpoints.catalog.removeWant(queueSlug, entryId);
      toast.show(`Removed '${title}' from Queue`, {
        onUndo: async () => {
          await addItemToQueue(entryId);
          await loadQueues(sort, true);
        },
      });
      if (hasPendingRankRows()) {
        pruneRowLocally(entryId, 'queue_only');
      } else {
        await loadQueues(sort, true);
      }
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to remove from queue.'), {
        isError: true,
      });
    } finally {
      setEntryBusy(entryId, false);
    }
  }
</script>

<div class="layout-rail">
  <section class="queue-main" aria-label="Queue">
    <div class="list-detail-head">
      <div class="list-detail-title-group">
        <h2 bind:this={queueHeadingEl} tabindex="-1">Queue</h2>
        {#if data || audioQueue.count > 0}
          <span class="list-count-badge">
            {#if hasActiveFilters && data}
              {matchingUniqueCount} of {data.total_items}
            {:else}
              {totalQueueBadgeCount}
            {/if}
          </span>
        {/if}
      </div>

      {#if data && (visibleQueueRows.length > 0 || canPrioritize)}
        <div class="list-detail-head-actions">
          {#if visibleQueueRows.length > 0}
            <ViewModeControls
              mode={viewMode.mode}
              showLabels={viewMode.showLabels}
              columns={viewMode.effectiveColumns}
              maxColumns={viewMode.maxColumns}
              onModeChange={viewMode.setMode}
              onShowLabelsChange={viewMode.setShowLabels}
              onColumnsChange={viewMode.setColumns}
              ariaLabel="Queue view mode"
            />
          {/if}
          {#if canPrioritize}
            <a class="btn btn-primary btn-small queue-prioritize-link" href={prioritizeHref}>
              {prioritizeLabel}
            </a>
          {/if}
        </div>
      {/if}
    </div>

    {#if audioQueue.count > 0 || Boolean(audioQueue.error)}
      <section class="queue-section" aria-label="Audio Up Next">
        <AudioQueueList heading="Audio Up Next" fallbackFocusEl={queueHeadingEl} />
      </section>
    {/if}

    {#if errorMsg}
      <div class="notice notice-error" role="alert">{errorMsg}</div>
    {:else if loading && !data && audioQueue.count === 0 && !audioQueue.error}
      <p class="empty">Loading queue…</p>
    {:else if data && !hasAnyContent && !audioQueue.error}
      <p class="empty">
        Your queue is empty. Save a URL, upload an EPUB or PDF, add a book, movie, or album on the
        right, or use Play Next / Add to Up Next from any podcast episode’s ⋯ menu.
      </p>
    {:else if data && hasWantContent}
      <div class="queue-controls-bar">
        <div class="queue-filter-search">
          <div class="search-kbd-wrap queue-filter-input-wrap">
            <label for="queue-filter-input" class="sr-only">Filter queued items</label>
            <input
              id="queue-filter-input"
              type="search"
              placeholder="Filter queue by title, author, feed, or site…"
              bind:value={filterQuery}
              oninput={() => syncUrl()}
              {@attach registerPageSearch}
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

        {#if showKindSelect || queuedCountForSelectedKind > 0}
          <div class="queue-toolbar-controls">
            {#if showKindSelect}
              <div class="queue-select-control">
                <label for="queue-kind">Type</label>
                <select
                  id="queue-kind"
                  value={selectedKind}
                  onchange={(e) => {
                    selectedKind = e.currentTarget.value;
                    syncUrl({ resetViewParams: true });
                  }}
                >
                  <option value="all">All types</option>
                  {#each availableKinds as kindOpt (kindOpt.kind)}
                    <option value={kindOpt.kind}>{kindOpt.label} ({kindOpt.count})</option>
                  {/each}
                </select>
              </div>
            {/if}

            {#if queuedCountForSelectedKind > 0}
              <div class="queue-select-control">
                <label for="queue-sort">Sort</label>
                <select
                  id="queue-sort"
                  value={sort}
                  onchange={(e) => {
                    const next = e.currentTarget.value as QueueSortOption;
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
        {/if}
      </div>

      <div class:is-reloading={loadingSort || loading} aria-busy={loadingSort || loading}>
        {#if hasActiveFilters && visibleQueueRows.length === 0 && visibleInProgress.length === 0}
          <div class="empty-filter queue-empty-filter">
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
                {#each
                  visibleInProgress as row (row.source === 'item' ? row.item.id : row.entry.id)
                }
                  {#if row.source === 'item'}
                    <ItemRow
                      item={row.item}
                      variant="queue"
                      titleHtml={data.title_html[row.item.id]}
                      titlePlain={data.title_plain[row.item.id]}
                      faviconCandidates={data.favicon_candidates[row.item.id] ?? []}
                      foundInLinks={data.found_in_by_entry_id?.[row.item.id] ?? []}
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
                      feedTitle={data.entry_feed_titles?.[row.entry.id]}
                      foundInLinks={data.found_in_by_entry_id?.[row.entry.id] ?? []}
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

          {#if visibleQueueRows.length > 0}
            <section class="queue-section" aria-label="Queued items">
              {#if showQueuedSectionHeading}
                <div class="section-head">
                  <h3>
                    Queued
                    <span class="list-count-badge">
                      {#if visibleQueueRows.length !== queuedCountForSelectedKind}
                        {visibleQueueRows.length} of {queuedCountForSelectedKind}
                      {:else}
                        {visibleQueueRows.length}
                      {/if}
                    </span>
                  </h3>
                </div>
              {/if}

              {#if viewMode.mode === 'list'}
                <ol class="queue-list">
                  {#each visibleQueueRows as row, idx (row.entry.id)}
                    <WantQueueRow
                      {row}
                      index={idx}
                      {sort}
                      {showPriorityRank}
                      titleHtml={data.title_html[row.entry.id]}
                      titlePlain={data.title_plain[row.entry.id]}
                      feedTitle={data.entry_feed_titles?.[row.entry.id]}
                      faviconCandidates={data.favicon_candidates[row.entry.id] ?? []}
                      foundInLinks={data.found_in_by_entry_id?.[row.entry.id] ?? []}
                      artistLinks={data.artist_links}
                      isReader={readerIds.has(row.entry.id)}
                      isSubscribedFeed={subscribedFeedIds.has(row.entry.id)}
                      returnTo={router.fullPath}
                      durationSeconds={data.entry_durations?.[row.entry.id] ?? null}
                      inProgressFraction={inProgressFractionById[row.entry.id] ?? 0}
                      inProgressBadge={inProgressBadgeById[row.entry.id]}
                      finishedTarget={finishedRows[row.entry.id] ?? null}
                      busy={Boolean(busyEntryIds[row.entry.id])}
                      onComplete={handleComplete}
                      onRemove={handleRemove}
                    />
                  {/each}
                </ol>
              {:else}
                <WantQueueVisualGrid
                  rows={visibleQueueRows}
                  scopeKey={viewMode.scopeKey}
                  showLabels={viewMode.showLabels}
                  columns={viewMode.effectiveCustomColumns}
                  tileDensity={viewMode.tileDensity}
                  onGridLayout={viewMode.recordGridLayout}
                  aspect={queueAspect}
                  circularArtist={effectiveDominantKind === 'artist'}
                  {sort}
                  {showPriorityRank}
                  titleHtml={data.title_html}
                  titlePlain={data.title_plain}
                  artistLinks={data.artist_links}
                  readerItemIds={readerIds}
                  {subscribedFeedIds}
                  returnTo={router.fullPath}
                  entryDurations={data.entry_durations}
                  {inProgressFractionById}
                  {inProgressBadgeById}
                  {finishedRows}
                  {busyEntryIds}
                  onComplete={handleComplete}
                  onRemove={handleRemove}
                />
              {/if}
            </section>
          {/if}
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
      <h3 class="mt-0">Upload EPUB or PDF</h3>
      <p class="rail-upload-hint">
        Add DRM-free EPUB books or PDF documents directly to your library.
      </p>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        onclick={() => modals.openQuickLog('upload')}
      >
        <Icons name="upload" size={14} />
        <span>Upload EPUB / PDF…</span>
      </button>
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
          wantRankKind={
            parsedSelectedKind && queuedCountForSelectedKind >= 1 ? parsedSelectedKind : null
          }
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
  .list-detail-head-actions {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    flex-wrap: wrap;
    max-width: 100%;
  }

  .queue-controls-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 0.75rem;
    margin: 0.35rem 0 1.2rem;
  }

  .queue-filter-search {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    flex: 1 1 13rem;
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
    padding: 0.3rem 1.75rem 0.3rem 0.6rem;
    font-size: 0.85rem;
  }

  .queue-toolbar-controls {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem 0.65rem;
    max-width: 100%;
  }

  .queue-select-control {
    display: inline-flex;
    align-items: center;
    gap: 0.38rem;
    min-width: 0;
    max-width: 100%;
  }

  .queue-select-control label {
    font-size: 0.74rem;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--ink-soft);
    white-space: nowrap;
  }

  .queue-select-control select {
    padding: 0.28rem 0.5rem;
    font-size: 0.84rem;
    min-width: 0;
    max-width: 100%;
  }

  .queue-prioritize-link {
    white-space: nowrap;
  }

  .queue-section {
    margin-bottom: 1.75rem;
  }

  ol.queue-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .rail-upload-hint {
    margin: 0 0 0.65rem;
    font-size: 0.84rem;
    line-height: 1.45;
    color: var(--ink-soft);
  }

  @media (pointer: coarse) {
    .queue-filter-search input,
    .queue-select-control select {
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    .queue-filter-search {
      flex: 1 1 100%;
    }

    .queue-filter-search input {
      padding-right: 0.6rem;
    }

    .queue-toolbar-controls {
      width: 100%;
    }

    .queue-select-control {
      flex: 1 1 10rem;
      min-width: 0;
    }

    .queue-select-control select {
      flex: 1 1 auto;
      min-width: 0;
      width: 100%;
    }
  }
</style>
