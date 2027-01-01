<script lang="ts">
  import type { RankedEntryRow } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { entryKindLabel } from '../lib/utils/format';
  import type { QueueSortOption } from '../lib/utils/queueFilter';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { deriveWantEntryMeta } from '../lib/utils/wantEntry';
  import {
    resolveEntryTileFraming,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import CreatorLinks from './CreatorLinks.svelte';
  import QueueEntryActions from './QueueEntryActions.svelte';
  import VisualGridList from './VisualGridList.svelte';
  import VisualGridTile from './VisualGridTile.svelte';

  interface Props {
    rows: RankedEntryRow[];
    scopeKey?: string | null;
    showLabels: boolean;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    onGridLayout?: (layout: ObservedGridLayout) => void;
    aspect: ArtworkAspect;
    circularArtist?: boolean;
    sort: QueueSortOption;
    showPriorityRank: boolean;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    artistLinks: Record<string, string>;
    readerItemIds: ReadonlySet<string>;
    subscribedFeedIds?: ReadonlySet<string>;
    returnTo: string;
    entryDurations?: Record<string, number>;
    inProgressFractionById?: Record<string, number>;
    inProgressBadgeById?: Record<string, string>;
    finishedRows?: Record<string, FinishedRowTarget>;
    busyEntryIds?: Record<string, boolean>;
    onComplete: (entryId: string, plainTitle: string) => void | Promise<void>;
    onRemove: (entryId: string, plainTitle: string) => void | Promise<void>;
  }

  let {
    rows,
    scopeKey = null,
    showLabels,
    columns = null,
    tileDensity = 'regular',
    onGridLayout,
    aspect,
    circularArtist = false,
    sort,
    showPriorityRank,
    titleHtml = {},
    titlePlain = {},
    artistLinks,
    readerItemIds,
    subscribedFeedIds = new Set(),
    returnTo,
    entryDurations = {},
    inProgressFractionById = {},
    inProgressBadgeById = {},
    finishedRows = {},
    busyEntryIds = {},
    onComplete,
    onRemove,
  }: Props = $props();

  function buildGalleryAriaLabel(opts: {
    plainTitle: string;
    creators: string[];
    rankNum: number;
    year: number | null;
    videoDuration: string | null;
    inProgressBadge?: string;
    finishedTarget: FinishedRowTarget | null;
    isVideo: boolean;
    opensExternally: boolean;
    canCastTv: boolean;
  }): string {
    const parts: string[] = [opts.plainTitle];
    if (opts.creators.length > 0) parts.push(opts.creators.join(', '));
    if (opts.year) parts.push(String(opts.year));
    if (opts.videoDuration) parts.push(opts.videoDuration);
    if (showPriorityRank) parts.push(`Priority #${opts.rankNum}`);
    if (opts.finishedTarget) {
      parts.push(opts.isVideo ? 'Watched' : 'Finished');
    } else if (opts.inProgressBadge) {
      parts.push(opts.inProgressBadge);
    }
    if (opts.canCastTv) {
      parts.push(`casts to ${smartTube.activeDeviceLabel}`);
    } else if (opts.opensExternally) {
      parts.push('opens in new tab');
    }
    return parts.join(' — ');
  }
</script>

<VisualGridList
  class="want-visual-grid"
  {showLabels}
  {aspect}
  {columns}
  {tileDensity}
  {scopeKey}
  {onGridLayout}
  data-queue-view="grid"
>
  {#each rows as row, idx (row.entry.id)}
    {@const isReader = readerItemIds.has(row.entry.id)}
    {@const inProgressFraction = inProgressFractionById[row.entry.id] ?? 0}
    {@const inProgressBadge = inProgressBadgeById[row.entry.id]}
    {@const finishedTarget = finishedRows[row.entry.id] ?? null}
    {@const busy = Boolean(busyEntryIds[row.entry.id])}
    {@const dearrowState = dearrow.resolveEntry(row.entry, titlePlain, titleHtml)}
    {@const meta = deriveWantEntryMeta({
      entry: row.entry,
      titlePlain: dearrowState.title,
      castTitle: titlePlain[row.entry.id] ?? row.entry.title,
      isReader,
      subscribedFeedIds,
      returnTo,
      durationSeconds: entryDurations[row.entry.id] ?? null,
      addedAt: row.added_at,
      inProgressFraction,
      isFinished: Boolean(finishedTarget),
      hasActiveTvDevice: Boolean(smartTube.activeDevice),
    })}
    {@const rankNum = row.rank > 0 ? row.rank : idx + 1}
    {@const creatorText = row.entry.creators.join(', ')}
    {@const metaDetail =
      (sort === 'published_desc' && meta.publishedLabel) ||
      (row.entry.release_year ? String(row.entry.release_year) : '') ||
      meta.queuedTime}
    {@const framing = resolveEntryTileFraming({
      entryKind: row.entry.kind,
      gridAspect: aspect,
      showLabels,
      circularArtist,
    })}
    {@const hasGalleryTopOverlay =
      showPriorityRank || (!finishedTarget && Boolean(inProgressBadge))}
    {@const sleeveKicker = row.entry.release_year
      ? `${entryKindLabel(row.entry.kind)} · ${row.entry.release_year}`
      : entryKindLabel(row.entry.kind)}
    {@const detailsActionHref =
      meta.opensExternally || meta.canCastTv || meta.isPodcastFeed ? meta.detailsHref : null}

    {#snippet queueActions(layout: 'grid' | 'gallery')}
      <QueueEntryActions
        {layout}
        entryId={row.entry.id}
        plainTitle={meta.plainTitle}
        castTitle={meta.tvCastTarget.title}
        channel={row.entry.creators[0] ?? null}
        {isReader}
        ytVideoId={meta.ytVideoId}
        canCastTv={meta.canCastTv}
        finishAsWatched={meta.isVideo}
        detailsHref={detailsActionHref}
        {finishedTarget}
        {busy}
        onComplete={() => onComplete(row.entry.id, meta.plainTitle)}
        onRemove={() => onRemove(row.entry.id, meta.plainTitle)}
      />
    {/snippet}

    {#snippet wantTopOverlay()}
      <div class="want-gallery-top-left" aria-hidden="true">
        {#if showPriorityRank}
          <span class="art-overlay-pill want-gallery-rank">#{rankNum}</span>
        {/if}
        {#if !finishedTarget && inProgressBadge}
          <span class="art-overlay-pill want-gallery-progress">{inProgressBadge}</span>
        {/if}
      </div>
    {/snippet}

    <VisualGridTile
      {showLabels}
      classPrefix="want"
      class={finishedTarget ? 'is-finished' : undefined}
      circular={framing.circular}
      href={meta.primaryHref}
      opensExternally={meta.opensExternally}
      onLinkClick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
      title={meta.plainTitle}
      titleHtml={dearrowState.titleHtml}
      canCastTv={meta.canCastTv}
      galleryAriaLabel={
        !showLabels
          ? buildGalleryAriaLabel({
              plainTitle: meta.plainTitle,
              creators: row.entry.creators,
              rankNum,
              year: row.entry.release_year,
              videoDuration: meta.videoDuration,
              inProgressBadge,
              finishedTarget,
              isVideo: meta.isVideo,
              opensExternally: meta.opensExternally,
              canCastTv: meta.canCastTv,
            })
          : undefined
      }
      data-entry-id={row.entry.id}
      artwork={{
        src: dearrowState.thumbnailUrl,
        fallbackSrc: dearrowState.fallbackThumbnailUrl,
        aspect: framing.aspect,
        fit: framing.fit,
        focalTop: framing.focalTop,
        hasTopOverlay: hasGalleryTopOverlay,
        kicker: sleeveKicker,
        subtitle: creatorText,
      }}
      duration={meta.videoDuration}
      progressPct={meta.hasProgressBar ? meta.progressPct : null}
      artworkOverlay={!showLabels && hasGalleryTopOverlay ? wantTopOverlay : undefined}
    >
      {#snippet captionMeta()}
        <div class="visual-grid-meta want-meta-row">
          {#if showPriorityRank}
            <span class="visual-grid-rank-num want-rank-num">#{rankNum}</span>
          {/if}
          <span class="visual-grid-meta-text want-meta-text">
            {#if row.entry.creators.length > 0}
              <CreatorLinks creators={row.entry.creators} {artistLinks} />
            {/if}{#if row.entry.creators.length > 0 && metaDetail}{' · '}{/if}{#if metaDetail}
              {metaDetail}
            {:else if row.entry.creators.length === 0}
              {entryKindLabel(row.entry.kind)}
            {/if}
          </span>
          {#if finishedTarget}
            <span class="badge badge-finished">
              {meta.isVideo ? '✓ Watched' : '✓ Finished'}
            </span>
          {:else if inProgressBadge}
            <span class="badge badge-started">{inProgressBadge}</span>
          {/if}
        </div>

        <div class="want-card-actions">
          {@render queueActions('grid')}
        </div>
      {/snippet}

      {#snippet galleryActions()}
        {@render queueActions('gallery')}
      {/snippet}

      {#snippet scrimMeta()}
        {#if showPriorityRank}
          <span class="visual-scrim-rank">#{rankNum}</span>
        {/if}
        {#if finishedTarget}
          <span class="badge on-dark-status-finished">
            {meta.isVideo ? '✓ Watched' : '✓ Finished'}
          </span>
        {:else if inProgressBadge}
          <span class="badge on-dark-status-started">{inProgressBadge}</span>
        {/if}
        <span class="visual-scrim-sub">
          {#if creatorText}{creatorText}{/if}{#if
            creatorText && (row.entry.release_year || meta.videoDuration)
          }
            {' · '}
          {/if}{#if meta.videoDuration}
            {meta.videoDuration}
          {:else if row.entry.release_year}
            {row.entry.release_year}
          {:else if !creatorText}
            {entryKindLabel(row.entry.kind)}
          {/if}
        </span>
      {/snippet}
    </VisualGridTile>
  {/each}
</VisualGridList>

<style>
  :global(ul.visual-grid-list.want-visual-grid) {
    margin-top: 0.7rem;
  }

  :global(.want-tile.is-finished .want-title-link) {
    color: var(--ink-soft);
  }

  :global(.want-tile.is-circular-artist) .want-card-actions {
    justify-content: center;
  }

  :global(.want-tile.is-circular-artist .want-remove-btn) {
    margin-left: 0;
  }

  :global(.visual-grid-caption.want-caption) {
    gap: 0.18rem;
  }

  .want-card-actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.24rem;
    margin-top: 0.18rem;
    max-width: 100%;
  }

  /* Gallery mode overlays */
  .want-gallery-top-left {
    position: absolute;
    top: 0.35rem;
    left: 0.35rem;
    z-index: 2;
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.22rem;
    max-width: calc(100% - 0.7rem);
    pointer-events: none;
    transition: opacity 140ms ease;
  }

  .want-gallery-progress {
    color: #78abd8;
    border-color: rgba(120, 171, 216, 0.5);
  }

  :global(.want-tile.is-gallery.is-finished .visual-gallery-scrim) {
    opacity: 1;
  }

  :global(.want-tile.is-gallery.is-finished .want-gallery-actions) {
    opacity: 1;
    pointer-events: auto;
  }

  :global(.want-gallery-surface:focus-within) .want-gallery-top-left,
  :global(.want-tile.is-gallery.is-finished) .want-gallery-top-left,
  :global(.want-tile.is-gallery.is-finished .want-gallery-duration) {
    opacity: 0;
    visibility: hidden;
  }

  @media (hover: hover) {
    :global(.want-gallery-surface:hover) .want-gallery-top-left {
      opacity: 0;
      visibility: hidden;
    }
  }
</style>
