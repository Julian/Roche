<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError, buildQuery } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { ListDetailPayload, ListStatusFilter, TierLetter } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    ALL_SEARCHABLE_KINDS,
    entryKindLabel,
    parseCsvList,
  } from '../lib/utils/format';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import {
    aspectForEntryKind,
    clearSavedViewMode,
    computeArtworkCoverage,
    defaultListViewMode,
    listViewScopeKey,
    parseEntryKind,
    parseViewMode,
    readSavedViewMode,
    registerViewModeShortcut,
    resolveCollectionAspect,
    resolveDominantListKind,
    resolveEmittedViewParam,
    resolveViewMode,
    writeSavedViewMode,
    type ViewMode,
  } from '../lib/utils/viewMode';
  import CatalogVisualGrid from '../components/CatalogVisualGrid.svelte';
  import DrawSleeve from '../components/DrawSleeve.svelte';
  import GalleryDensitySwitch from '../components/GalleryDensitySwitch.svelte';
  import Pagination from '../components/Pagination.svelte';
  import RankedTable from '../components/RankedTable.svelte';
  import ViewModeSwitch from '../components/ViewModeSwitch.svelte';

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
  let savedViewOverrides = $state<Record<string, ViewMode | null>>({});

  let localFilter = $state('');
  let addTitle = $state('');
  let addKind = $state('');
  let addCreators = $state('');
  let addYear = $state('');
  let addBusy = $state(false);
  let genBusy = $state(false);

  let pageParam = $derived(Math.max(1, Number.parseInt(router.route.query.get('page') ?? '1', 10) || 1));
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
  let viewParam = $derived(parseViewMode(router.route.query.get('view')));

  let isManualList = $derived(
    Boolean(data && !data.is_dynamic && data.view.collection.role === 'list'),
  );
  let isEditableManual = $derived(isManualList && !data?.view.collection.has_generator);
  let rankedMode = $derived((data?.view.comparison_count ?? 0) > 0);
  let activeStatus = $derived<ListStatusFilter>(
    data?.view.is_priority_scope
      ? 'all'
      : statusParam || data?.default_status_filter || 'all',
  );
  let isStatusNonDefault = $derived(
    Boolean(data && activeStatus !== data.default_status_filter),
  );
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

  let defaultViewMode = $derived(
    defaultListViewMode(effectiveDominantKind, collectionArtworkCoverage),
  );
  let viewScopeKey = $derived(
    data ? listViewScopeKey(data.view.collection.id, parsedKind) : null,
  );
  let savedViewMode = $derived.by(() => {
    if (!viewScopeKey) return null;
    if (viewScopeKey in savedViewOverrides) {
      return savedViewOverrides[viewScopeKey] ?? null;
    }
    return readSavedViewMode(viewScopeKey);
  });
  let activeViewMode = $derived(
    resolveViewMode({
      urlParam: viewParam,
      savedMode: savedViewMode,
      defaultMode: defaultViewMode,
    }),
  );
  let displayedRows = $derived.by(() => {
    if (!data) return [];
    const q = localFilter.trim().toLowerCase();
    if (!q || q === qParam.trim().toLowerCase()) return data.view.rows;
    return data.view.rows.filter((r) =>
      `${r.entry.title} ${data?.title_plain[r.entry.id] ?? ''} ${r.entry.creators.join(' ')} ${r.entry.release_year ?? ''}`
        .toLowerCase()
        .includes(q),
    );
  });

  let collectionAspect = $derived(
    parsedKind
      ? aspectForEntryKind(parsedKind)
      : resolveCollectionAspect(dominantKind, data?.kind_counts),
  );
  let circularArtistGrid = $derived(
    effectiveDominantKind === 'artist' && activeViewMode === 'grid',
  );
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
    view?: ViewMode | null;
  }): string {
    const canonSlug = data?.view.collection.slug ?? slug;
    const nextPage = overrides.page !== undefined ? overrides.page : pageParam;
    const defaultStatus = data?.default_status_filter;
    const nextStatus = overrides.status !== undefined ? overrides.status : statusParam || null;
    const emittedStatus =
      nextStatus && nextStatus !== defaultStatus ? nextStatus : undefined;
    const nextTier = overrides.tier !== undefined ? overrides.tier : tierParam;
    const nextKind =
      overrides.kind !== undefined
        ? (parseEntryKind(overrides.kind) ?? overrides.kind)
        : (parsedKind ?? kindParam);
    const kindChanged =
      parseEntryKind(nextKind) !== parsedKind ||
      (nextKind || '').trim().toLowerCase() !== kindParam.trim().toLowerCase();
    const nextQ = overrides.q !== undefined ? overrides.q : qParam;
    const emittedView =
      overrides.view !== undefined
        ? overrides.view || undefined
        : kindChanged
          ? undefined
          : resolveEmittedViewParam({
              mode: activeViewMode,
              defaultMode: defaultViewMode,
              savedMode: savedViewMode,
            });
    const qs = buildQuery({
      page: nextPage && nextPage > 1 ? nextPage : undefined,
      status: emittedStatus,
      tier: nextTier || undefined,
      kind: nextKind || undefined,
      q: nextQ || undefined,
      view: emittedView,
    });
    return `/lists/${encodeURIComponent(canonSlug)}${qs}`;
  }

  function handleViewModeChange(nextMode: ViewMode): void {
    if (!viewScopeKey) return;
    if (nextMode === defaultViewMode) {
      clearSavedViewMode(viewScopeKey);
      savedViewOverrides = { ...savedViewOverrides, [viewScopeKey]: null };
    } else {
      writeSavedViewMode(viewScopeKey, nextMode);
      savedViewOverrides = { ...savedViewOverrides, [viewScopeKey]: nextMode };
    }
    const sp = new URLSearchParams(router.route.query);
    const emitted = resolveEmittedViewParam({
      mode: nextMode,
      defaultMode: defaultViewMode,
      savedMode: nextMode === defaultViewMode ? null : nextMode,
    });
    if (emitted) {
      sp.set('view', emitted);
    } else {
      sp.delete('view');
    }
    router.replaceSearch(sp);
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
    registerViewModeShortcut({
      getCurrentMode: () => activeViewMode,
      onCycle: handleViewModeChange,
      isEnabled: () => Boolean(data && viewScopeKey),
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
      toast.show(err instanceof ApiError ? err.message : 'Unable to add work.', { isError: true });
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
      toast.show(err instanceof ApiError ? err.message : 'Unable to remove entry.', {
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
      toast.show(err instanceof ApiError ? err.message : 'Unable to update draw.', {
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
  {@const canonicalSlug = col.slug ?? col.id}
  <div class="layout-rail">
    <section class="lists-main" aria-label="List entries">
      {#if canonicalSlug !== 'starred'}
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
          <div class="view-mode-controls">
            {#if activeViewMode === 'gallery'}
              <GalleryDensitySwitch />
            {/if}
            <ViewModeSwitch
              mode={activeViewMode}
              onChange={handleViewModeChange}
              ariaLabel="List view mode"
            />
          </div>
          {#if data.full_total >= 2}
            <a
              class="btn btn-primary btn-small"
              href={`/rank/${encodeURIComponent(canonicalSlug)}${col.role === 'want' ? '?want=true' : ''}`}
            >
              Rank
            </a>
          {/if}
        </div>
      </div>

      {#if col.summary || data.view.comparison_count > 0}
        <p class="lede">
          {#if col.summary}{col.summary}{/if}
          {#if col.summary && data.view.comparison_count > 0} · {/if}
          {#if data.view.comparison_count > 0}
            {data.view.comparison_count} comparison{data.view.comparison_count === 1 ? '' : 's'}
          {/if}
        </p>
      {/if}

      {#if col.role !== 'want'}
        <div class="pill-bar" role="group" aria-label="Filter by status">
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
        </div>
      {/if}

      <div class="list-toolbar">
        {#if rankedMode}
          {@const snapStatusForTier =
            data.default_status_filter === 'engaged' && activeStatus === 'all' ? null : undefined}
          <div class="pill-bar mt-0 mb-0" role="group" aria-label="Filter by tier">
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
          </div>
        {/if}

        <form class="list-search-form search-kbd-wrap" onsubmit={handleSearchSubmit}>
          <label for="roche-list-search" class="sr-only">Filter works in list</label>
          <input
            id="roche-list-search"
            type="search"
            placeholder="Filter list…"
            bind:value={localFilter}
            use:registerPageSearch
          />
          {#if !localFilter}
            <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
          {/if}
        </form>
      </div>

      {#if data.kind_counts.length > 1 || Boolean(kindParam)}
        <div class="pill-bar" role="group" aria-label="Filter by media type">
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
        </div>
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
        {:else if data.status_filter === 'engaged' && data.full_total === 0 && !tierParam && !kindParam && !qParam}
          <div class="list-empty-filter">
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
          <div class="list-empty-filter">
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
      {:else if activeViewMode === 'list'}
        <RankedTable
          rows={displayedRows}
          {rankedMode}
          artistLinks={data.artist_links}
          readerItemIds={readerIds}
          {subscribedFeedIds}
          titleHtml={data.title_html}
          titlePlain={data.title_plain}
          showRemove={isEditableManual}
          onRemove={handleRemoveEntry}
        />
      {:else}
        <CatalogVisualGrid
          rows={displayedRows}
          mode={activeViewMode}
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
          {subscribedFeedIds}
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
      {:else if !data.generator}
        <section class="rail-block rail-card">
          <h3 class="mt-0">Ranking</h3>
          {#if data.full_total >= 2}
            <p class="meta mb-sm">Compare works side-by-side to establish S–D tiers.</p>
            <a
              class="btn btn-primary btn-small"
              href={`/rank/${encodeURIComponent(canonicalSlug)}${col.role === 'want' ? '?want=true' : ''}`}
            >
              Start Ranking
            </a>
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

  .list-empty-filter {
    padding: 1.25rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    margin: 0.5rem 0 1.25rem;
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
