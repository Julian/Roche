<script lang="ts">
  import type {
    CollectionSummary,
    QueuesPayload,
    RankedEntryRow,
  } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import type { QueueSortOption } from '../lib/utils/queueFilter';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import {
    aspectForEntryKind,
    computeArtworkCoverage,
    countRowKinds,
    defaultWantQueueViewConfig,
    parseEntryKind,
    resolveCollectionAspect,
    resolveDominantListKind,
    wantQueueViewScopeKey,
    type ViewMode,
  } from '../lib/utils/viewMode';
  import type { ScopedViewMode } from '../lib/utils/viewModeController.svelte';
  import ViewModeControls from './ViewModeControls.svelte';
  import WantQueueRow from './WantQueueRow.svelte';
  import WantQueueVisualGrid from './WantQueueVisualGrid.svelte';

  interface QueueUrlSyncOptions {
    fallbackView?: ViewMode;
    dropLabelsParam?: boolean;
    dropColsParam?: boolean;
  }

  interface Props {
    collection: CollectionSummary;
    rows: RankedEntryRow[];
    totalCount: number;
    baseline?: { coverage: number; rows: RankedEntryRow[] };
    isSelectedQueue: boolean;
    selectedKind: string;
    viewMode: ScopedViewMode;
    sort: QueueSortOption;
    showPriorityRank: boolean;
    payload: QueuesPayload;
    readerIds: ReadonlySet<string>;
    subscribedFeedIds: ReadonlySet<string>;
    returnTo: string;
    inProgressFractionById: Record<string, number>;
    inProgressBadgeById: Record<string, string>;
    finishedRows: Record<string, FinishedRowTarget>;
    busyEntryIds: Record<string, boolean>;
    onModeChange: (nextMode: ViewMode) => void;
    onSyncUrl: (opts: QueueUrlSyncOptions) => void;
    onComplete: (
      queueId: string,
      queueSlug: string,
      entryId: string,
      plainTitle: string,
    ) => void | Promise<void>;
    onRemove: (
      queueId: string,
      queueSlug: string,
      entryId: string,
      plainTitle: string,
    ) => void | Promise<void>;
  }

  let {
    collection,
    rows,
    totalCount,
    baseline,
    isSelectedQueue,
    selectedKind,
    viewMode,
    sort,
    showPriorityRank,
    payload,
    readerIds,
    subscribedFeedIds,
    returnTo,
    inProgressFractionById,
    inProgressBadgeById,
    finishedRows,
    busyEntryIds,
    onModeChange,
    onSyncUrl,
    onComplete,
    onRemove,
  }: Props = $props();

  let qSlug = $derived(collection.slug ?? collection.id);
  let baseSlug = $derived(qSlug.startsWith('want:') ? qSlug.slice(5) : qSlug);
  let scopeKey = $derived(wantQueueViewScopeKey(collection.id));
  let baseRows = $derived(baseline?.rows ?? rows);
  let baseCoverage = $derived(baseline?.coverage ?? computeArtworkCoverage(baseRows));
  let defaultConfig = $derived(defaultWantQueueViewConfig(collection, baseRows, baseCoverage));
  let viewConfig = $derived(
    viewMode.resolveFor(scopeKey, defaultConfig, isSelectedQueue ? viewMode.urlOverride : null),
  );
  let dominantKind = $derived.by(() => {
    if (selectedKind !== 'all') {
      return parseEntryKind(selectedKind);
    }
    return resolveDominantListKind({
      ruleJson: collection.rule_json,
      kindCounts: countRowKinds(baseRows),
      slug: collection.slug,
      title: collection.title,
    });
  });
  let aspect = $derived(
    dominantKind
      ? aspectForEntryKind(dominantKind)
      : resolveCollectionAspect(null, countRowKinds(baseRows)),
  );
  let maxColumns = $derived(viewMode.maxColumnsFor(scopeKey, viewConfig.showLabels));
  let customColumns = $derived(viewMode.effectiveCustomColumnsFor(scopeKey, viewConfig));
  let effectiveColumns = $derived(viewMode.effectiveColumnsFor(scopeKey, viewConfig, aspect));
  let tileDensity = $derived(
    viewMode.tileDensityFor(scopeKey, effectiveColumns, viewConfig.showLabels),
  );

  function handleShowLabelsChange(nextShowLabels: boolean): void {
    viewMode.saveShowLabelsFor(scopeKey, defaultConfig, nextShowLabels);
    const isLegacyGallery = router.route.query.get('view')?.trim().toLowerCase() === 'gallery';
    if (isSelectedQueue && (router.route.query.has('labels') || isLegacyGallery)) {
      onSyncUrl({
        fallbackView: isLegacyGallery ? 'grid' : undefined,
        dropLabelsParam: true,
      });
    }
  }

  function handleColumnsChange(nextColumns: number): void {
    viewMode.saveColumnsFor(scopeKey, defaultConfig, viewConfig, aspect, nextColumns);
    if (isSelectedQueue && router.route.query.has('cols')) {
      onSyncUrl({ dropColsParam: true });
    }
  }
</script>

<section class="queue-section" data-want-queue-id={collection.id}>
  <div class="section-head queue-section-head">
    <h3>
      {collection.title}
      <span class="list-count-badge">
        {#if rows.length !== totalCount}
          {rows.length} of {totalCount}
        {:else}
          {rows.length}
        {/if}
      </span>
    </h3>
    <div class="queue-section-actions">
      <ViewModeControls
        mode={viewConfig.mode}
        showLabels={viewConfig.showLabels}
        columns={effectiveColumns}
        {maxColumns}
        {onModeChange}
        onShowLabelsChange={handleShowLabelsChange}
        onColumnsChange={handleColumnsChange}
        ariaLabel={`${collection.title} view mode`}
      />
      {#if totalCount >= 2}
        <a
          class="section-action"
          href={`/rank/${encodeURIComponent(baseSlug)}?want=true`}
        >
          Rank Queue →
        </a>
      {/if}
    </div>
  </div>

  {#if viewConfig.mode === 'list'}
    <ol class="queue-list">
      {#each rows as row, idx (row.entry.id)}
        <WantQueueRow
          {row}
          index={idx}
          {sort}
          {showPriorityRank}
          titleHtml={payload.title_html[row.entry.id]}
          titlePlain={payload.title_plain[row.entry.id]}
          feedTitle={payload.entry_feed_titles?.[row.entry.id]}
          faviconCandidates={payload.favicon_candidates[row.entry.id] ?? []}
          foundInLinks={payload.found_in_by_entry_id?.[row.entry.id] ?? []}
          artistLinks={payload.artist_links}
          isReader={readerIds.has(row.entry.id)}
          isSubscribedFeed={subscribedFeedIds.has(row.entry.id)}
          {returnTo}
          durationSeconds={payload.entry_durations?.[row.entry.id] ?? null}
          inProgressFraction={inProgressFractionById[row.entry.id] ?? 0}
          inProgressBadge={inProgressBadgeById[row.entry.id]}
          finishedTarget={finishedRows[row.entry.id] ?? null}
          busy={Boolean(busyEntryIds[row.entry.id])}
          onComplete={(entryId, plainTitle) =>
            onComplete(collection.id, qSlug, entryId, plainTitle)}
          onRemove={(entryId, plainTitle) =>
            onRemove(collection.id, qSlug, entryId, plainTitle)}
        />
      {/each}
    </ol>
  {:else}
    <WantQueueVisualGrid
      {rows}
      {scopeKey}
      showLabels={viewConfig.showLabels}
      columns={customColumns}
      {tileDensity}
      onGridLayout={(layout) =>
        viewMode.recordGridLayoutFor(scopeKey, viewConfig, aspect, layout)}
      {aspect}
      circularArtist={dominantKind === 'artist'}
      {sort}
      {showPriorityRank}
      titleHtml={payload.title_html}
      titlePlain={payload.title_plain}
      artistLinks={payload.artist_links}
      readerItemIds={readerIds}
      {subscribedFeedIds}
      {returnTo}
      entryDurations={payload.entry_durations}
      {inProgressFractionById}
      {inProgressBadgeById}
      {finishedRows}
      {busyEntryIds}
      onComplete={(entryId, plainTitle) =>
        onComplete(collection.id, qSlug, entryId, plainTitle)}
      onRemove={(entryId, plainTitle) =>
        onRemove(collection.id, qSlug, entryId, plainTitle)}
    />
  {/if}
</section>

<style>
  .queue-section {
    margin-bottom: 1.75rem;
  }

  .queue-section-head {
    align-items: center;
  }

  .queue-section-actions {
    display: flex;
    align-items: center;
    gap: 0.65rem;
    flex-wrap: wrap;
    max-width: 100%;
  }

  ol.queue-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }
</style>
