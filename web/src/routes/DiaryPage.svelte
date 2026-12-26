<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError, buildQuery } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    ConsumptionLogView,
    DiaryPagePayload,
  } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { filterDiaryLogs } from '../lib/utils/diaryFilter';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import { distinctFeedTitle } from '../lib/utils/textSearch';
  import {
    consumptionStatusLabel,
    entryKindLabel,
    formatMonthDay,
    formatMonthYear,
    statusBadgeClass,
  } from '../lib/utils/format';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import {
    aspectForEntryKind,
    countRowKinds,
    defaultDiaryViewConfig,
    diaryViewScopeKey,
    parseEntryKind,
    resolveCollectionAspect,
    resolveDominantListKind,
    type ViewMode,
  } from '../lib/utils/viewMode';
  import { createScopedViewMode } from '../lib/utils/viewModeController.svelte';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import DiaryLogEditForm from '../components/DiaryLogEditForm.svelte';
  import DiaryVisualGrid from '../components/DiaryVisualGrid.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import Pagination from '../components/Pagination.svelte';
  import QuickLogForm from '../components/QuickLogForm.svelte';
  import RowThumbnail from '../components/RowThumbnail.svelte';
  import TvCastMark from '../components/TvCastMark.svelte';
  import ViewModeControls from '../components/ViewModeControls.svelte';

  const diaryFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load diary.',
  });

  let data = $state<DiaryPagePayload | null>(null);
  let loading = $derived(diaryFetch.loading);
  let errorMsg = $derived(diaryFetch.error);
  let localFilter = $state('');
  let busy = $state(false);

  let yearParam = $derived(router.route.query.get('year') ?? '');
  let statusParam = $derived.by(() => {
    const raw = (router.route.query.get('status') ?? '').trim().toLowerCase();
    if (raw === 'all' || raw === 'started' || raw === 'abandoned') return raw;
    if (raw === 'skipped') return 'abandoned';
    return 'consumed';
  });
  let kindParam = $derived(router.route.query.get('kind') ?? '');
  let normalizedKindParam = $derived(kindParam.trim().toLowerCase());
  let pageParam = $derived(Math.max(1, Number.parseInt(router.route.query.get('page') ?? '1', 10) || 1));

  let diaryAspect = $derived.by(() => {
    const explicitKind = parseEntryKind(normalizedKindParam);
    if (explicitKind) return aspectForEntryKind(explicitKind);
    const kindCounts = data ? countRowKinds(data.entries) : [];
    const dominantKind = resolveDominantListKind({ kindCounts });
    return dominantKind ? aspectForEntryKind(dominantKind) : resolveCollectionAspect(null, kindCounts);
  });

  const viewMode = createScopedViewMode({
    getScopeKey: () => diaryViewScopeKey(normalizedKindParam),
    getDefaultConfig: () => defaultDiaryViewConfig(),
    getAspect: () => diaryAspect,
  });

  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data?.subscribed_feed_ids ?? []));
  let hasActiveFilters = $derived(
    Boolean(yearParam || normalizedKindParam || localFilter.trim() || statusParam !== 'consumed'),
  );

  function clearFilters(): void {
    localFilter = '';
    if (yearParam || normalizedKindParam || statusParam !== 'consumed' || pageParam > 1) {
      router.navigate(buildDiaryHref({ year: null, status: 'consumed', kind: null, page: 1 }));
    }
  }

  let visibleEntries = $derived.by(() => {
    if (!data) return [];
    return filterDiaryLogs(
      data.entries,
      localFilter,
      data.title_plain,
      (url, originalTitle) => dearrow.peekTitle(url, originalTitle),
      data.entry_feed_titles,
    );
  });

  let filteredEntryCount = $derived(visibleEntries.length);

  let monthGroups = $derived.by(() => {
    const groups: Array<{ label: string; entries: ConsumptionLogView[] }> = [];
    for (const log of visibleEntries) {
      const label = formatMonthYear(log.ts);
      const last = groups[groups.length - 1];
      if (last && last.label === label) {
        last.entries.push(log);
      } else {
        groups.push({ label, entries: [log] });
      }
    }
    return groups;
  });

  let maxCadence = $derived(
    Math.max(1, ...(data?.cadence_months ?? []).map(([, cnt]) => cnt)),
  );

  function buildDiaryHref(overrides: {
    year?: string | null;
    status?: string | null;
    kind?: string | null;
    page?: number | null;
    view?: ViewMode | null;
  }): string {
    const nextYear = overrides.year !== undefined ? overrides.year : yearParam;
    const nextStatus = overrides.status !== undefined ? overrides.status : statusParam;
    const nextKind =
      overrides.kind !== undefined
        ? (overrides.kind?.trim().toLowerCase() ?? '')
        : normalizedKindParam;
    const nextPage = overrides.page !== undefined ? overrides.page : 1;
    const kindChanged = nextKind !== normalizedKindParam;
    const emittedView =
      overrides.view !== undefined
        ? overrides.view || undefined
        : kindChanged
          ? undefined
          : viewMode.emittedViewParam;
    const preserveGridParams =
      !kindChanged && (overrides.view === undefined || overrides.view === 'grid');
    const qs = buildQuery({
      year: nextYear || undefined,
      status: nextStatus && nextStatus !== 'consumed' ? nextStatus : undefined,
      kind: nextKind || undefined,
      page: nextPage && nextPage > 1 ? nextPage : undefined,
      view: emittedView,
      labels: preserveGridParams ? viewMode.emittedLabelsParam : undefined,
      cols: preserveGridParams ? viewMode.emittedColsParam : undefined,
    });
    return `/diary${qs}`;
  }

  async function loadDiary(): Promise<void> {
    const parsedYear = /^\d+$/.test(yearParam) ? Number.parseInt(yearParam, 10) : undefined;
    await diaryFetch.run(
      (signal) =>
        endpoints.catalog.diaryPage(
          {
            year: parsedYear,
            status: statusParam || undefined,
            kind: normalizedKindParam || undefined,
            page: pageParam,
          },
          signal,
        ),
      {
        onSuccess: (payload) => {
          data = payload;
          router.setTitle('Diary');
        },
      },
    );
  }

  $effect(() => {
    void yearParam;
    void statusParam;
    void normalizedKindParam;
    void pageParam;
    void refresh.dataRevision;
    untrack(() => {
      void loadDiary();
    });
    return () => diaryFetch.abort();
  });

  onMount(() =>
    viewMode.registerShortcut({
      isEnabled: () => Boolean(data),
      isModalOpen: () => modals.anyOpen,
    }),
  );

  async function handleDeleteLog(logId: string, title: string): Promise<void> {
    if (busy) return;
    const confirmed = await confirmDialog.ask({
      title: 'Delete Diary Entry',
      message: `Delete diary log for '${title}'?`,
      confirmLabel: 'Delete',
      destructive: true,
    });
    if (!confirmed || busy) return;
    busy = true;
    try {
      await endpoints.catalog.deleteDiaryLog(logId);
      toast.show('Deleted diary entry');
      await loadDiary();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to delete entry.', { isError: true });
    } finally {
      busy = false;
    }
  }
</script>

<div class="layout-rail">
  <section class="diary-main" aria-label="Diary log">
    <div class="list-detail-head">
      <div class="list-detail-title-group">
        <h2>Diary</h2>
        {#if data}
          <span class="list-count-badge">
            {#if localFilter.trim()}
              {filteredEntryCount} of {data.total_for_filter}
            {:else}
              {data.total_for_filter}
            {/if}
          </span>
        {/if}
      </div>

      <ViewModeControls
        mode={viewMode.mode}
        showLabels={viewMode.showLabels}
        columns={viewMode.effectiveColumns}
        maxColumns={viewMode.maxColumns}
        onModeChange={viewMode.setMode}
        onShowLabelsChange={viewMode.setShowLabels}
        onColumnsChange={viewMode.setColumns}
        ariaLabel="Diary view mode"
      />
    </div>

    <div class="diary-toolbar">
      <nav class="pill-bar diary-toolbar-pills mt-0 mb-0" aria-label="Filter by status">
        {#each [
          { key: 'consumed', label: 'Finished' },
          { key: 'started', label: 'Started' },
          { key: 'abandoned', label: 'Skipped' },
          { key: 'all', label: 'All' },
        ] as st (st.key)}
          <a
            class="pill"
            class:is-active={statusParam === st.key}
            href={buildDiaryHref({ status: st.key, page: 1 })}
          >
            {st.label}
          </a>
        {/each}
      </nav>

      <div class="diary-search-wrap search-kbd-wrap">
        <label for="roche-diary-search" class="sr-only">Filter diary entries</label>
        <input
          id="roche-diary-search"
          type="search"
          placeholder="Filter page by title, author, feed, or notes…"
          bind:value={localFilter}
          use:registerPageSearch
        />
        {#if !localFilter}
          <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
        {/if}
      </div>
    </div>

    {#if data && (data.non_song_kind_counts.length > 0 || data.has_songs)}
      <nav class="pill-bar" aria-label="Filter by media type">
        <a
          class="pill"
          class:is-active={!normalizedKindParam}
          href={buildDiaryHref({ kind: null, page: 1 })}
        >
          Diary{data.has_songs ? ' (excl. songs)' : ''}
        </a>
        {#each data.non_song_kind_counts as [kind, count] (kind)}
          <a
            class="pill"
            class:is-active={normalizedKindParam === kind}
            href={buildDiaryHref({ kind: normalizedKindParam === kind ? null : kind, page: 1 })}
          >
            {entryKindLabel(kind)} ({count})
          </a>
        {/each}
        {#if data.has_songs}
          <a
            class="pill"
            class:is-active={normalizedKindParam === 'song'}
            href={buildDiaryHref({ kind: 'song', page: 1 })}
          >
            Songs
          </a>
          <a
            class="pill"
            class:is-active={normalizedKindParam === 'all'}
            href={buildDiaryHref({ kind: 'all', page: 1 })}
          >
            All (incl. songs)
          </a>
        {/if}
      </nav>
    {/if}

    {#if errorMsg}
      <div class="notice notice-error" role="alert">{errorMsg}</div>
    {:else if loading && !data}
      <p class="empty">Loading diary…</p>
    {:else if data}
      <div class:is-reloading={loading} aria-busy={loading}>
      <Pagination
        page={data.page_num}
        totalPages={data.total_pages}
        ariaLabel="Diary pagination (top)"
        hrefForPage={(p) => buildDiaryHref({ page: p })}
      />

      {#if data.total_all_years === 0 && !hasActiveFilters}
        <p class="empty">
          No diary entries yet. Log a book, movie, album, or finished item using Quick Log.
        </p>
      {:else if monthGroups.length === 0}
        <div class="diary-empty-filter">
          {#if localFilter.trim() && data.total_pages > 1}
            <p class="empty mt-0 mb-sm">
              No diary logs on page {data.page_num} of {data.total_pages} match “{localFilter.trim()}”.
            </p>
          {:else}
            <p class="empty mt-0 mb-sm">No diary logs match the current filters.</p>
          {/if}
          <div class="flex-row flex-center">
            {#if localFilter.trim() && data.total_pages > 1}
              <a
                class="btn btn-small btn-primary"
                href={`/search?q=${encodeURIComponent(localFilter.trim())}`}
              >
                Search all diary logs
              </a>
            {/if}
            {#if hasActiveFilters}
              <button type="button" class="btn btn-small btn-ghost" onclick={clearFilters}>
                Clear filters
              </button>
            {/if}
          </div>
        </div>
      {:else if viewMode.mode === 'list'}
        {#each monthGroups as group, idx (`${idx}-${group.label}`)}
          <h3>{group.label}</h3>
          <ul class="diary-list">
            {#each group.entries as log (log.id)}
              {@const tier = data.diary_tiers[log.entry.id]}
              {@const dearrowState = dearrow.resolve({
                url: log.entry.url,
                originalTitle: data.title_plain[log.entry.id] ?? log.entry.title,
                originalThumbnailUrl: log.entry.thumbnail_url,
                titleHtml: data.title_html[log.entry.id],
              })}
              {@const plainTitle = dearrowState.title}
              {@const feedTitle = distinctFeedTitle(
                data.entry_feed_titles?.[log.entry.id],
                log.entry.creators,
              )}
              {@const entryHref = resolveCatalogEntryHref(log.entry, {
                subscribedFeedIds,
                readerItemIds: readerIds,
                returnTo: router.fullPath,
              })}
              {@const hasReader = readerIds.has(log.entry.id)}
              {@const tvLink = smartTube.resolveLink({
                url: log.entry.url,
                kind: log.entry.kind,
                itemId: hasReader ? log.entry.id : null,
                title: data.title_plain[log.entry.id] ?? log.entry.title,
                channel: log.entry.creators[0] ?? feedTitle ?? null,
                preferServerResume: hasReader,
              })}
              <li class="diary-entry-row">
                <span class="diary-date">{formatMonthDay(log.ts)}</span>

                <RowThumbnail
                  src={dearrowState.thumbnailUrl}
                  fallbackSrc={dearrowState.fallbackThumbnailUrl}
                  title={plainTitle}
                  href={entryHref}
                  onclick={tvLink.onclick}
                  class="diary-thumb-slot"
                />

                <div class="diary-body">
                  <div class="diary-title-line">
                    <a
                      class="diary-title"
                      href={entryHref}
                      onclick={tvLink.onclick}
                    >
                      <MathTitle html={dearrowState.titleHtml} text={plainTitle} />{#if tvLink.canCast}<TvCastMark
                          deviceName={tvLink.deviceName}
                        />{/if}
                    </a>
                    {#if log.status !== 'consumed'}
                      <span class="badge {statusBadgeClass(log.status)}">{consumptionStatusLabel(log.status)}</span>
                    {:else if tier}
                      <span class="tier-pill tier-{tier}">{tier}</span>
                    {/if}
                  </div>
                  <div class="diary-meta">
                    {#if log.entry.creators.length > 0}
                      <CreatorLinks creators={log.entry.creators} artistLinks={data.artist_links} />
                      ·
                    {/if}
                    {#if feedTitle}
                      <span>{feedTitle}</span>
                      ·
                    {/if}
                    <span>{entryKindLabel(log.entry.kind)}</span>
                    {#if tvLink.canCast}
                      · <a
                        class="meta-details-link diary-details-link"
                        href={entryHref}
                        aria-label={`Details for ${plainTitle}`}
                      >
                        Details
                      </a>
                    {/if}
                  </div>
                  {#if log.notes}
                    <p class="diary-notes">{log.notes}</p>
                  {/if}
                  <DiaryLogEditForm
                    logId={log.id}
                    status={log.status}
                    ts={log.ts}
                    notes={log.notes}
                    idPrefix="de"
                    grid
                    disabled={busy}
                    onSaved={() => loadDiary()}
                  />
                </div>

                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-danger-quiet diary-delete-btn"
                  aria-label={`Delete diary log for ${plainTitle}`}
                  onclick={() => void handleDeleteLog(log.id, plainTitle)}
                >
                  ×
                </button>
              </li>
            {/each}
          </ul>
        {/each}
      {:else}
        <DiaryVisualGrid
          {monthGroups}
          scopeKey={viewMode.scopeKey}
          showLabels={viewMode.showLabels}
          columns={viewMode.effectiveCustomColumns}
          tileDensity={viewMode.tileDensity}
          onGridLayout={viewMode.recordGridLayout}
          kindParam={normalizedKindParam}
          circularArtist={normalizedKindParam === 'artist' && viewMode.showLabels}
          pageKindCounts={countRowKinds(data.entries)}
          diaryTiers={data.diary_tiers}
          artistLinks={data.artist_links}
          readerItemIds={readerIds}
          {subscribedFeedIds}
          titleHtml={data.title_html}
          titlePlain={data.title_plain}
          entryFeedTitles={data.entry_feed_titles}
          returnTo={router.fullPath}
        />
      {/if}

      <Pagination
        page={data.page_num}
        totalPages={data.total_pages}
        ariaLabel="Diary pagination (bottom)"
        hrefForPage={(p) => buildDiaryHref({ page: p })}
      />
      </div>
    {/if}
  </section>

  <aside class="diary-rail" aria-label="Diary stats and quick log">
    {#if data && data.cadence_year && data.cadence_months.length > 0}
      <section class="rail-block rail-card">
        <h3 class="mt-0">{data.cadence_year} Pace</h3>
        <div class="pace-bars">
          {#each data.cadence_months as [monthLabel, cnt] (monthLabel)}
            <div class="pace-row">
              <span class="pace-month">{monthLabel}</span>
              <progress value={cnt} max={maxCadence}></progress>
              <span class="pace-cnt">{cnt}</span>
            </div>
          {/each}
        </div>
      </section>
    {/if}

    {#if data && data.year_counts.length > 0}
      <section class="rail-block rail-card">
        <h3 class="mt-0">By Year</h3>
        <ul class="year-list">
          <li>
            <a href={buildDiaryHref({ year: null, page: 1 })} class:is-active={!yearParam}>
              <span>All years</span>
              <span class="text-faint">{data.total_all_years}</span>
            </a>
          </li>
          {#each data.year_counts as [yr, cnt] (yr)}
            <li>
              <a
                href={buildDiaryHref({ year: String(yr), page: 1 })}
                class:is-active={yearParam === String(yr)}
              >
                <span>{yr}</span>
                <span class="text-faint">{cnt}</span>
              </a>
            </li>
          {/each}
        </ul>
      </section>
    {/if}

    <section class="rail-block rail-card">
      <h3 class="mt-0">Quick Log</h3>
      <QuickLogForm
        idPrefix="diary-ql"
        fixedAction="consumed"
        showNotes
        submitLabel="Log Finished"
        disabled={busy}
        onSaved={() => loadDiary()}
      />
    </section>
  </aside>
</div>

<style>
  .diary-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem;
    margin-bottom: 0.85rem;
  }

  .diary-search-wrap {
    flex: 0 1 21rem;
    min-width: min(12rem, 100%);
  }

  .diary-search-wrap input {
    width: 100%;
    min-width: 0;
    padding-block: 0.28rem;
    padding-left: 0.55rem;
    font-size: 0.84rem;
  }

  .diary-empty-filter {
    padding: 1.25rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    margin: 0.5rem 0 1.25rem;
  }

  ul.diary-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  li.diary-entry-row {
    --row-thumb-width: 8.5rem;
    display: flex;
    align-items: stretch;
    gap: 0.7rem;
    padding: 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .diary-date {
    width: 3.8rem;
    flex-shrink: 0;
    font-family: var(--mono);
    font-size: 0.78rem;
    color: var(--ink-faint);
    padding-block: 0.77rem 0.62rem;
  }

  li.diary-entry-row:has(:global(.log-edit-details[open])) :global(.diary-thumb-slot) {
    max-height: 8.5rem;
  }

  li.diary-entry-row:has(:global(.log-edit-details[open]))
    :global(.diary-thumb-slot .row-thumb-placeholder) {
    border-bottom: 1px solid var(--rule-soft);
  }

  .diary-body {
    flex: 1;
    min-width: 0;
    padding-block: 0.62rem;
  }

  .diary-delete-btn {
    align-self: flex-start;
    margin-block: 0.62rem;
  }

  @media (max-width: 600px) {
    li.diary-entry-row {
      --row-thumb-width: 4.75rem;
      --row-thumb-placeholder-size: 1.45rem;
      display: grid;
      grid-template-columns: var(--row-thumb-width) minmax(0, 1fr) auto;
      grid-template-rows: auto 1fr;
      gap: 0 0.55rem;
    }

    li.diary-entry-row :global(.diary-thumb-slot) {
      grid-column: 1;
      grid-row: 1 / span 2;
    }

    .diary-date {
      grid-column: 2;
      grid-row: 1;
      width: auto;
      padding: 0.55rem 0 0;
      align-self: center;
    }

    .diary-delete-btn {
      grid-column: 3;
      grid-row: 1;
      margin: 0.35rem 0 0;
      align-self: center;
    }

    .diary-body {
      grid-column: 2 / -1;
      grid-row: 2;
      padding: 0.15rem 0 0.62rem;
    }
  }

  .diary-title-line {
    display: flex;
    align-items: baseline;
    flex-wrap: wrap;
    gap: 0.45rem;
  }

  .diary-title {
    font-family: var(--display);
    font-size: 1.02rem;
    color: var(--ink);
    text-decoration: none;
    overflow-wrap: break-word;
  }

  .diary-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .diary-meta {
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-top: 0.12rem;
  }

  .diary-details-link {
    color: var(--link);
  }

  .diary-details-link:hover {
    color: var(--link-hover);
  }

  .diary-notes {
    margin: 0.3rem 0 0;
    font-size: 0.86rem;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
  }

  .pace-bars {
    display: flex;
    flex-direction: column;
    gap: 0.4rem;
  }

  .pace-row {
    display: grid;
    grid-template-columns: 2.3rem minmax(0, 1fr) 2rem;
    align-items: center;
    gap: 0.5rem;
    font-size: 0.8rem;
  }

  .pace-row progress {
    width: 100%;
    height: 6px;
    accent-color: var(--accent);
  }

  .pace-month {
    color: var(--ink-soft);
  }

  .pace-cnt {
    font-family: var(--mono);
    text-align: right;
    color: var(--ink-faint);
  }

  .year-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .year-list a {
    display: flex;
    justify-content: space-between;
    padding: 0.3rem 0.4rem;
    border-radius: 2px;
    text-decoration: none;
    color: var(--ink-soft);
    font-size: 0.86rem;
  }

  .year-list a:hover,
  .year-list a.is-active {
    background: var(--paper);
    color: var(--accent);
    font-weight: 600;
  }
</style>
