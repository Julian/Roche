<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { apiErrorMessage, buildQuery } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { ListDetailPayload, ListStatusFilter, TierLetter } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { ALL_SEARCHABLE_KINDS, entryKindLabel, parseCsvList } from '../lib/utils/format';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import { matchesSearchTokens, tokenizeSearchQuery } from '../lib/utils/textSearch';
  import {
    aspectForEntryKind,
    computeArtworkCoverage,
    defaultListViewConfig,
    listViewScopeKey,
    parseEntryKind,
    resolveCollectionAspect,
    resolveDominantListKind,
  } from '../lib/utils/viewMode';
  import { createScopedViewMode } from '../lib/utils/viewModeController.svelte';
  import CatalogVisualGrid from '../components/CatalogVisualGrid.svelte';
  import DrawSleeve from '../components/DrawSleeve.svelte';
  import Pagination from '../components/Pagination.svelte';
  import RankedTable from '../components/RankedTable.svelte';
  import ViewModeControls from '../components/ViewModeControls.svelte';

  interface Props {
    slug: string;
  }

  let { slug }: Props = $props();

  const TIERS = ['S', 'A', 'B', 'C', 'D'] as const;
  const STATUS_OPTIONS: ReadonlyArray<{ value: ListStatusFilter; label: string }> = [
    { value: 'engaged', label: 'Started / Finished' },
    { value: 'consumed', label: 'Finished' },
    { value: 'started', label: 'Started' },
    { value: 'all', label: 'All' },
  ];

  const detailFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load list.',
  });

  let data = $state<ListDetailPayload | null>(null);
  let loading = $derived(detailFetch.loading);
  let errorMsg = $derived(detailFetch.error);
  let baselineArtworkCoverage = $state<Record<string, number>>({});

  let localFilter = $state('');
  let addTitle = $state('');
  let addKind = $state('');
  let addCreators = $state('');
  let addYear = $state('');
  let addBusy = $state(false);
  let genBusy = $state(false);

  let pageParam = $derived(
    Math.max(1, Number.parseInt(router.route.query.get('page') ?? '1', 10) || 1),
  );
  let statusParam = $derived.by<ListStatusFilter | ''>(() => {
    const raw = (router.route.query.get('status') ?? '').trim().toLowerCase();
    if (raw === 'engaged' || raw === 'consumed' || raw === 'started' || raw === 'all') {
      return raw;
    }
    if (raw === 'active') return 'engaged';
    if (raw === 'finished') return 'consumed';
    return '';
  });
  let tierParam = $derived((router.route.query.get('tier') ?? '').toUpperCase());
  let kindParam = $derived(router.route.query.get('kind') ?? '');
  let qParam = $derived(router.route.query.get('q') ?? '');

  let isManualList = $derived(
    Boolean(data && !data.is_dynamic && data.view.collection.role === 'list'),
  );
  let isEditableManual = $derived(isManualList && !data?.view.collection.has_generator);
  let isStarredList = $derived(
    (data?.view.collection.slug ?? slug).trim().toLowerCase() === 'starred',
  );
  let isMixedManual = $derived(
    Boolean(
      data && isManualList && data.view.collection.role !== 'want' && data.kind_counts.length > 1,
    ),
  );
  let canRankList = $derived(Boolean(data && !isStarredList && data.can_rank));
  let rankedMode = $derived(Boolean(!isStarredList && (data?.view.comparison_count ?? 0) > 0));
  let activeStatus = $derived<ListStatusFilter>(
    data?.view.is_priority_scope ? 'all' : statusParam || data?.default_status_filter || 'all',
  );
  let isStatusNonDefault = $derived(Boolean(data && activeStatus !== data.default_status_filter));
  let isFiltered = $derived(Boolean(tierParam || kindParam || qParam || isStatusNonDefault));
  let countBadgeText = $derived.by(() => {
    if (!data) return '';
    const loadedStatusNonDefault = data.status_filter !== data.default_status_filter;
    const loadedFiltered = Boolean(tierParam || kindParam || qParam || loadedStatusNonDefault);
    if (
      data.status_filter === 'all' &&
      data.default_status_filter === 'engaged' &&
      !tierParam &&
      !kindParam &&
      !qParam
    ) {
      return String(data.total_matching);
    }
    if (loadedFiltered) {
      const baseTotal =
        data.status_filter === 'all' && !tierParam ? data.all_total : data.full_total;
      if (baseTotal === 0) return String(data.total_matching);
      return `${data.total_matching} of ${baseTotal}`;
    }
    return String(data.full_total);
  });
  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data?.subscribed_feed_ids ?? []));

  let parsedKind = $derived(parseEntryKind(kindParam));
  let rankHref = $derived.by(() => {
    const col = data?.view.collection;
    const canonSlug = col?.slug ?? col?.id ?? slug;
    const qs = buildQuery({
      want: col?.role === 'want' ? true : undefined,
      kind: parsedKind ?? undefined,
    });
    return `/rank/${encodeURIComponent(canonSlug)}${qs}`;
  });
  let dominantKind = $derived.by(() => {
    if (!data) return null;
    const col = data.view.collection;
    return resolveDominantListKind({
      ruleJson: col.rule_json,
      kindCounts: data.kind_counts,
      slug: col.slug,
      title: col.title,
    });
  });
  let effectiveDominantKind = $derived(parsedKind ?? dominantKind);

  let collectionArtworkCoverage = $derived.by(() => {
    if (!data) return 0;
    const colId = data.view.collection.id;
    const coverageKey = parsedKind ? `${colId}:${parsedKind}` : colId;
    if (coverageKey in baselineArtworkCoverage) {
      return baselineArtworkCoverage[coverageKey] ?? 0;
    }
    const matchingRows = parsedKind
      ? data.view.rows.filter((r) => r.entry.kind === parsedKind)
      : data.view.rows;
    return computeArtworkCoverage(matchingRows);
  });

  let collectionAspect = $derived(
    parsedKind
      ? aspectForEntryKind(parsedKind)
      : resolveCollectionAspect(dominantKind, data?.kind_counts),
  );

  const viewMode = createScopedViewMode({
    getScopeKey: () => (data ? listViewScopeKey(data.view.collection.id, parsedKind) : null),
    getDefaultConfig: () => defaultListViewConfig(effectiveDominantKind, collectionArtworkCoverage),
    getAspect: () => collectionAspect,
  });
  let displayedRows = $derived.by(() => {
    if (!data) return [];
    const trimmedLocal = localFilter.trim();
    if (!trimmedLocal || trimmedLocal.toLowerCase() === qParam.trim().toLowerCase()) {
      return data.view.rows;
    }
    const tokens = tokenizeSearchQuery(trimmedLocal);
    if (tokens.length === 0) return [];
    return data.view.rows.filter((r) => {
      const basePlain = data?.title_plain[r.entry.id] ?? r.entry.title;
      const dearrowTitle = dearrow.peekTitle(r.entry.url, basePlain);
      return matchesSearchTokens(
        [
          r.entry.title,
          basePlain,
          dearrowTitle,
          data?.entry_feed_titles?.[r.entry.id],
          r.entry.creators.join(' '),
          r.entry.release_year !== null ? String(r.entry.release_year) : null,
        ],
        tokens,
      );
    });
  });

  let circularArtistGrid = $derived(effectiveDominantKind === 'artist' && viewMode.showLabels);
  let groupByTier = $derived(
    Boolean(
      data &&
      !data.view.is_priority_scope &&
      rankedMode &&
      !tierParam &&
      (data.full_tier_counts.some((c) => c > 0) ||
        displayedRows.some((r) => !r.is_unranked && r.tier !== null)),
    ),
  );
  let tierCountsForDisplay = $derived.by<Partial<Record<TierLetter, number>> | undefined>(() => {
    if (!data || kindParam || qParam || localFilter.trim().length > 0) return undefined;
    if (data.status_filter !== data.default_status_filter) return undefined;
    const [s, a, b, c, d] = data.full_tier_counts;
    return { S: s, A: a, B: b, C: c, D: d };
  });

  function buildListHref(overrides: {
    page?: number | null;
    status?: ListStatusFilter | null;
    tier?: string | null;
    kind?: string | null;
    q?: string | null;
  }): string {
    const canonSlug = data?.view.collection.slug ?? slug;
    const nextPage = overrides.page !== undefined ? overrides.page : pageParam;
    const defaultStatus = data?.default_status_filter;
    const nextStatus = overrides.status !== undefined ? overrides.status : statusParam || null;
    const emittedStatus = nextStatus && nextStatus !== defaultStatus ? nextStatus : undefined;
    const nextTier = overrides.tier !== undefined ? overrides.tier : tierParam;
    const nextKind =
      overrides.kind !== undefined
        ? (parseEntryKind(overrides.kind) ?? overrides.kind)
        : (parsedKind ?? kindParam);
    const kindChanged =
      parseEntryKind(nextKind) !== parsedKind ||
      (nextKind || '').trim().toLowerCase() !== kindParam.trim().toLowerCase();
    const nextQ = overrides.q !== undefined ? overrides.q : qParam;
    const qs = buildQuery({
      page: nextPage && nextPage > 1 ? nextPage : undefined,
      status: emittedStatus,
      tier: nextTier || undefined,
      kind: nextKind || undefined,
      q: nextQ || undefined,
      ...viewMode.emittedQueryParams({ scopeChanged: kindChanged }),
    });
    return `/lists/${encodeURIComponent(canonSlug)}${qs}`;
  }

  async function loadDetail(): Promise<void> {
    const reqParsedKind = parseEntryKind(kindParam);
    const reqHasNarrowingFilters = Boolean(tierParam || qParam || (kindParam && !reqParsedKind));
    const reqPageOne = pageParam === 1;
    await detailFetch.run(
      (signal) =>
        endpoints.catalog.listDetail(
          slug,
          {
            page: pageParam,
            status: statusParam || undefined,
            tier: tierParam || undefined,
            kind: kindParam || undefined,
            q: qParam || undefined,
          },
          signal,
        ),
      {
        onSuccess: (payload) => {
          const colId = payload.view.collection.id;
          const coverageKey = reqParsedKind ? `${colId}:${reqParsedKind}` : colId;
          const isUnfiltered =
            !reqHasNarrowingFilters &&
            reqPageOne &&
            payload.status_filter === payload.default_status_filter;
          const isFallbackAllBaseline =
            !reqHasNarrowingFilters &&
            reqPageOne &&
            payload.status_filter === 'all' &&
            payload.full_total === 0;
          if ((isUnfiltered || isFallbackAllBaseline) && payload.view.rows.length > 0) {
            baselineArtworkCoverage = {
              ...baselineArtworkCoverage,
              [coverageKey]: computeArtworkCoverage(payload.view.rows),
            };
          }
          data = payload;
          router.setTitle(payload.view.collection.title);
        },
      },
    );
  }

  $effect(() => {
    localFilter = qParam;
  });

  $effect(() => {
    if (!dearrow.enabled || (!localFilter.trim() && !qParam.trim()) || !data) return;
    dearrow.prefetchUrls(data.view.rows.map((r) => r.entry.url));
  });

  $effect(() => {
    void slug;
    void pageParam;
    void statusParam;
    void tierParam;
    void kindParam;
    void qParam;
    void refresh.dataRevision;
    untrack(() => {
      void loadDetail();
    });
    return () => detailFetch.abort();
  });

  onMount(() =>
    viewMode.registerShortcut({
      isEnabled: () => Boolean(data && viewMode.scopeKey),
      isModalOpen: () => modals.anyOpen,
    }),
  );

  async function handleAddWork(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const title = addTitle.trim();
    if (!title || addBusy) return;
    addBusy = true;
    try {
      const yr = addYear.trim() ? Number.parseInt(addYear.trim(), 10) : null;
      const res = await endpoints.catalog.resolveAddListEntry(slug, {
        title_or_id: title,
        kind: addKind || null,
        creators: parseCsvList(addCreators),
        release_year: yr && Number.isFinite(yr) ? yr : null,
      });
      addTitle = '';
      addCreators = '';
      addYear = '';
      const cleanEntryTitle = res.title_plain || res.entry.title;
      toast.show(
        res.linked_existing
          ? `Linked '${cleanEntryTitle}' to list`
          : `Added '${cleanEntryTitle}' to list`,
      );
      await loadDetail();
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to add work.'), { isError: true });
    } finally {
      addBusy = false;
    }
  }

  async function handleRemoveEntry(entryId: string, title: string): Promise<void> {
    try {
      await endpoints.catalog.removeListEntry(slug, entryId);
      toast.show(`Removed '${title}' from list`, {
        onUndo: async () => {
          await endpoints.catalog.addListEntry(slug, { entry_id: entryId });
          await loadDetail();
        },
      });
      await loadDetail();
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to remove entry.'), {
        isError: true,
      });
    }
  }

  async function handleToggleGenerator(enabled: boolean): Promise<void> {
    if (genBusy) return;
    genBusy = true;
    try {
      await endpoints.catalog.updateGenerator(slug, { enabled });
      toast.show(enabled ? 'Enabled collection draw' : 'Paused collection draw');
      await loadDetail();
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to update draw.'), {
        isError: true,
      });
    } finally {
      genBusy = false;
    }
  }

  function handleSearchSubmit(e: SubmitEvent): void {
    e.preventDefault();
    router.navigate(buildListHref({ q: localFilter.trim() || null, page: 1 }));
  }
</script>

{#if errorMsg}
  <div class="notice notice-error" role="alert">{errorMsg}</div>
{:else if loading && !data}
  <p class="empty">Loading list…</p>
{:else if data}
  {@const col = data.view.collection}
  {@const showComparisons = !isStarredList && data.view.comparison_count > 0}
  <div class="layout-rail">
    <section class="lists-main" aria-label="List entries">
      {#if !isStarredList}
        <div class="list-detail-crumb">
          <a class="reader-back-link" href="/lists">← All Lists</a>
        </div>
      {/if}

      <div class="list-detail-head">
        <div class="list-detail-title-group">
          <h2>{col.title}</h2>
          <span class="list-count-badge">
            {countBadgeText}
          </span>
        </div>

        <div class="list-detail-head-actions">
          <ViewModeControls
            mode={viewMode.mode}
            showLabels={viewMode.showLabels}
            columns={viewMode.effectiveColumns}
            maxColumns={viewMode.maxColumns}
            onModeChange={viewMode.setMode}
            onShowLabelsChange={viewMode.setShowLabels}
            onColumnsChange={viewMode.setColumns}
            ariaLabel="List view mode"
          />
          {#if canRankList}
            <a class="btn btn-primary btn-small" href={rankHref}>Rank</a>
          {/if}
        </div>
      </div>

      {#if col.summary || showComparisons}
        <p class="lede">
          {#if col.summary}{col.summary}{/if}
          {#if col.summary && showComparisons}·{/if}
          {#if showComparisons}
            {data.view.comparison_count} comparison{data.view.comparison_count === 1 ? '' : 's'}
          {/if}
        </p>
      {/if}

      {#if col.role !== 'want'}
        <nav class="pill-bar" aria-label="Filter by status">
          {#each STATUS_OPTIONS as opt (opt.value)}
            {@const clearsTier = opt.value === 'all' && data.default_status_filter === 'engaged'}
            <a
              class="pill"
              class:is-active={activeStatus === opt.value}
              aria-current={activeStatus === opt.value ? 'true' : undefined}
              href={buildListHref({
                status: opt.value,
                tier: clearsTier ? null : undefined,
                page: 1,
              })}
            >
              {#if opt.value === 'engaged' && data.default_status_filter === 'engaged'}
                {opt.label} ({data.full_total})
              {:else if opt.value === 'all' && data.default_status_filter === 'engaged'}
                {opt.label} ({data.all_total})
              {:else}
                {opt.label}
              {/if}
            </a>
          {/each}
        </nav>
      {/if}

      <div class="list-toolbar">
        {#if rankedMode}
          {@const snapStatusForTier =
            data.default_status_filter === 'engaged' && activeStatus === 'all' ? null : undefined}
          <nav class="pill-bar mt-0 mb-0" aria-label="Filter by tier">
            <a
              class="pill"
              class:is-active={!tierParam}
              aria-current={!tierParam ? 'true' : undefined}
              href={buildListHref({ tier: null, page: 1 })}
            >
              All tiers
            </a>
            {#each TIERS as t, idx (t)}
              {#if (data.full_tier_counts[idx] ?? 0) > 0 || tierParam === t}
                <a
                  class="pill tier-{t}"
                  class:is-active={tierParam === t}
                  aria-current={tierParam === t ? 'true' : undefined}
                  href={buildListHref({
                    status: snapStatusForTier,
                    tier: tierParam === t ? null : t,
                    page: 1,
                  })}
                >
                  {t} ({data.full_tier_counts[idx]})
                </a>
              {/if}
            {/each}
          </nav>
        {/if}

        <form class="list-search-form search-kbd-wrap" onsubmit={handleSearchSubmit}>
          <label for="roche-list-search" class="sr-only">Filter works in list</label>
          <input
            id="roche-list-search"
            type="search"
            placeholder="Filter list…"
            bind:value={localFilter}
            {@attach registerPageSearch}
          />
          {#if !localFilter}
            <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
          {/if}
        </form>
      </div>

      {#if data.kind_counts.length > 1 || Boolean(kindParam)}
        <nav class="pill-bar" aria-label="Filter by media type">
          <a
            class="pill"
            class:is-active={!kindParam}
            aria-current={!kindParam ? 'true' : undefined}
            href={buildListHref({ kind: null, page: 1 })}
          >
            All types
          </a>
          {#each data.kind_counts as [kind, count] (kind)}
            <a
              class="pill"
              class:is-active={parsedKind === kind}
              aria-current={parsedKind === kind ? 'true' : undefined}
              href={buildListHref({ kind: parsedKind === kind ? null : kind, page: 1 })}
            >
              {entryKindLabel(kind)} ({count})
            </a>
          {/each}
        </nav>
      {/if}

      <div class:is-reloading={loading} aria-busy={loading}>
        <Pagination
          page={data.page_num}
          totalPages={data.total_pages}
          ariaLabel="Pagination (top)"
          hrefForPage={(p) => buildListHref({ page: p })}
        />

        {#if displayedRows.length === 0}
          {#if data.all_total === 0}
            <p class="empty">No works in this list yet.</p>
          {:else if
            data.status_filter === 'engaged' &&
            data.full_total === 0 &&
            !tierParam &&
            !kindParam &&
            !qParam
          }
            <div class="empty-filter">
              <p class="empty mt-0 mb-sm">
                No started or finished works yet ({data.all_total} in list).
              </p>
              <a
                class="btn btn-small btn-ghost"
                href={buildListHref({ status: 'all', tier: null, page: 1 })}
              >
                Show all ({data.all_total})
              </a>
            </div>
          {:else}
            <div class="empty-filter">
              <p class="empty mt-0 mb-sm">No entries match the current filter.</p>
              {#if isFiltered || localFilter.trim().length > 0}
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  onclick={() => {
                    localFilter = '';
                    if (isFiltered) {
                      router.navigate(
                        buildListHref({ status: null, tier: null, kind: null, q: null, page: 1 }),
                      );
                    }
                  }}
                >
                  Clear filters
                </button>
              {/if}
            </div>
          {/if}
        {:else if viewMode.mode === 'list'}
          <RankedTable
            rows={displayedRows}
            {rankedMode}
            artistLinks={data.artist_links}
            readerItemIds={readerIds}
            {subscribedFeedIds}
            titleHtml={data.title_html}
            titlePlain={data.title_plain}
            entryFeedTitles={data.entry_feed_titles}
            showRemove={isEditableManual}
            onRemove={handleRemoveEntry}
          />
        {:else}
          <CatalogVisualGrid
            rows={displayedRows}
            scopeKey={viewMode.scopeKey}
            showLabels={viewMode.showLabels}
            columns={viewMode.effectiveCustomColumns}
            tileDensity={viewMode.tileDensity}
            onGridLayout={viewMode.recordGridLayout}
            {rankedMode}
            {groupByTier}
            tierCounts={tierCountsForDisplay}
            aspect={collectionAspect}
            circularPortrait={circularArtistGrid}
            artistLinks={data.artist_links}
            readerItemIds={readerIds}
            {subscribedFeedIds}
            titleHtml={data.title_html}
            titlePlain={data.title_plain}
            entryFeedTitles={data.entry_feed_titles}
            showRemove={isEditableManual}
            onRemove={handleRemoveEntry}
          />
        {/if}

        <Pagination
          page={data.page_num}
          totalPages={data.total_pages}
          ariaLabel="Pagination (bottom)"
          hrefForPage={(p) => buildListHref({ page: p })}
        />
      </div>
    </section>

    <aside class="lists-rail" aria-label="List summary and actions">
      {#if data.generator?.enabled}
        <DrawSleeve
          generator={data.generator}
          externalLinks={data.generator_external_links}
          tags={data.generator_tags}
          artistLinks={data.artist_links}
          readerItemIds={readerIds}
          {subscribedFeedIds}
          returnTo={router.fullPath}
          titleHtml={data.title_html}
          titlePlain={data.title_plain}
          onUpdated={loadDetail}
        />
      {/if}

      {#if rankedMode}
        <section class="rail-block rail-card">
          <h3 class="mt-0">Tier Distribution</h3>
          <div class="tier-bars">
            {#each TIERS as t, idx (t)}
              {@const cnt = data.full_tier_counts[idx] ?? 0}
              {@const snapStatus =
                data.default_status_filter === 'engaged' && activeStatus === 'all'
                  ? null
                  : undefined}
              <a
                class="tier-bar-row"
                href={buildListHref({
                  status: snapStatus,
                  tier: tierParam === t ? null : t,
                  page: 1,
                })}
              >
                <span class="tier-pill tier-{t}">{t}</span>
                <progress value={cnt} max={Math.max(1, data.full_total)}></progress>
                <span class="tier-bar-cnt">{cnt}</span>
              </a>
            {/each}
          </div>
        </section>
      {:else if !isStarredList && !data.generator}
        <section class="rail-block rail-card">
          <h3 class="mt-0">Ranking</h3>
          {#if canRankList}
            <p class="meta mb-sm">Compare works side-by-side to establish S–D tiers.</p>
            <a class="btn btn-primary btn-small" href={rankHref}>Start Ranking</a>
          {:else if isMixedManual && !parsedKind}
            <p class="meta mb-0">Filter by a media type to rank works in this mixed list.</p>
          {:else if parsedKind}
            <p class="meta mb-0">Need at least 2 works of this type to rank.</p>
          {:else}
            <p class="meta mb-0">
              {data.default_status_filter === 'engaged'
                ? 'Start or finish at least 2 works to rank.'
                : 'Add at least 2 entries to rank.'}
            </p>
          {/if}
        </section>
      {/if}

      {#if data.generator}
        <section class="rail-block rail-card">
          <h3 class="mt-0">Collection Draw</h3>
          <p class="meta mb-sm">
            {data.generator.enabled
              ? 'Random draw workflow is active on Home.'
              : 'Random draw workflow is paused.'}
          </p>
          <button
            type="button"
            class="btn btn-small btn-ghost"
            disabled={genBusy}
            onclick={() => void handleToggleGenerator(!data!.generator!.enabled)}
          >
            {data.generator.enabled ? 'Pause Draw' : 'Enable Draw'}
          </button>
        </section>
      {/if}

      {#if isEditableManual}
        <section class="rail-block rail-card">
          <details
            class="editorial-panel rail-editorial-panel"
            open={data.full_total === 0}
            data-default-open={data.full_total === 0 ? '' : undefined}
          >
            <summary>+ Add Work to List</summary>
            <form class="rail-form" data-list-form="add" onsubmit={handleAddWork}>
              <div class="field">
                <label for="add-title">Title or Existing Entry ID</label>
                <input
                  id="add-title"
                  name="title_or_id"
                  type="text"
                  required
                  placeholder="e.g. Stalker"
                  bind:value={addTitle}
                />
              </div>
              <div class="field">
                <label for="add-kind">Type (Auto matches existing)</label>
                <select id="add-kind" name="kind" bind:value={addKind}>
                  <option value="">Auto</option>
                  {#each ALL_SEARCHABLE_KINDS as k (k.value)}
                    <option value={k.value}>{k.label}</option>
                  {/each}
                </select>
              </div>
              <div class="field">
                <label for="add-creators">Creators (comma-separated)</label>
                <input
                  id="add-creators"
                  name="creators"
                  type="text"
                  placeholder="Andrei Tarkovsky"
                  bind:value={addCreators}
                />
              </div>
              <div class="field">
                <label for="add-year">Year</label>
                <input
                  id="add-year"
                  name="release_year"
                  type="number"
                  min="1000"
                  max="2100"
                  placeholder="1979"
                  bind:value={addYear}
                />
              </div>
              <button type="submit" class="btn btn-primary btn-small" disabled={addBusy}>
                {addBusy ? 'Adding…' : 'Add to List'}
              </button>
            </form>
          </details>
        </section>
      {/if}
    </aside>
  </div>
{/if}

<style>
  .list-detail-head-actions {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    flex-wrap: wrap;
  }

  .list-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem;
    margin-bottom: 0.85rem;
  }

  .list-search-form {
    margin: 0;
  }

  .list-search-form input {
    width: 12.5rem;
    padding-block: 0.28rem;
    padding-left: 0.55rem;
    font-size: 0.84rem;
  }

  .tier-bars {
    display: flex;
    flex-direction: column;
    gap: 0.45rem;
  }

  .tier-bar-row {
    display: grid;
    grid-template-columns: 1.7rem minmax(0, 1fr) 2rem;
    align-items: center;
    gap: 0.55rem;
    text-decoration: none;
    color: var(--ink-soft);
    font-size: 0.82rem;
  }

  .tier-bar-row progress {
    width: 100%;
    height: 6px;
    accent-color: var(--accent);
  }

  .tier-bar-cnt {
    font-family: var(--mono);
    text-align: right;
    color: var(--ink-faint);
  }
</style>
