<script lang="ts">
  import type { RankedEntryRow } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { entryKindLabel } from '../lib/utils/format';
  import type { QueueSortOption } from '../lib/utils/queueFilter';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { deriveWantEntryMeta } from '../lib/utils/wantEntry';
  import {
    aspectForEntryKind,
    isPortraitFocalKind,
    observeGridColumns,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import CreatorLinks from './CreatorLinks.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import QueueEntryActions from './QueueEntryActions.svelte';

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

  let layoutClass = $derived(showLabels ? 'is-grid' : 'is-gallery');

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
    if (opts.canCastTv && smartTube.activeDevice?.name) {
      parts.push(`casts to ${smartTube.activeDevice.name}`);
    } else if (opts.opensExternally) {
      parts.push('opens in new tab');
    }
    return parts.join(' — ');
  }
</script>

<ul
  class={`visual-grid-list want-visual-grid ${layoutClass} is-aspect-${aspect}`}
  class:has-custom-columns={columns !== null}
  style={columns !== null ? `--grid-columns: ${columns}` : undefined}
  data-queue-view="grid"
  data-grid-labels={showLabels ? 'on' : 'off'}
  data-grid-columns={columns ?? undefined}
  data-tile-density={tileDensity}
  use:observeGridColumns={{
    onLayout: onGridLayout,
    key: `${scopeKey ?? ''}:${showLabels}:${aspect}:${columns ?? 'auto'}`,
  }}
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
    {@const itemAspect = aspectForEntryKind(row.entry.kind)}
    {@const isCircularTile = circularArtist && showLabels && row.entry.kind === 'artist'}
    {@const useContain = showLabels && !isCircularTile && itemAspect !== aspect}
    {@const focalTop = isPortraitFocalKind(row.entry.kind)}
    {@const hasGalleryTopOverlay = showPriorityRank || (!finishedTarget && Boolean(inProgressBadge))}
    {@const sleeveKicker = row.entry.release_year
      ? `${entryKindLabel(row.entry.kind)} · ${row.entry.release_year}`
      : entryKindLabel(row.entry.kind)}
    {@const detailsActionHref =
      meta.opensExternally || meta.canCastTv || meta.isPodcastFeed ? meta.detailsHref : null}

    {#if showLabels}
      <li
        class="want-tile visual-grid-tile is-grid"
        class:is-finished={Boolean(finishedTarget)}
        class:is-circular-artist={isCircularTile}
        data-entry-id={row.entry.id}
      >
        <a
          class="visual-grid-art-link"
          href={meta.primaryHref}
          target={meta.opensExternally && !meta.canCastTv ? '_blank' : undefined}
          rel={meta.opensExternally ? 'noopener noreferrer' : undefined}
          tabindex="-1"
          aria-hidden="true"
          onclick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
        >
          <ArtworkTileFrame
            src={dearrowState.thumbnailUrl}
            fallbackSrc={dearrowState.fallbackThumbnailUrl}
            showLabels={true}
            aspect={isCircularTile ? 'square' : aspect}
            fit={useContain ? 'contain' : 'cover'}
            {focalTop}
            circular={isCircularTile}
            title={meta.plainTitle}
          >
            {#snippet overlay()}
              {#if meta.videoDuration}
                <span class="art-overlay-pill want-duration-pill" aria-hidden="true">
                  {meta.videoDuration}
                </span>
              {/if}
              {#if meta.hasProgressBar}
                <div class="art-progress-track" aria-hidden="true">
                  <div class="art-progress-fill" style:width={`${meta.progressPct}%`}></div>
                </div>
              {/if}
            {/snippet}
          </ArtworkTileFrame>
        </a>

        <div class="visual-grid-caption want-caption">
          <a
            class="visual-grid-title want-title-link"
            href={meta.primaryHref}
            target={meta.opensExternally && !meta.canCastTv ? '_blank' : undefined}
            rel={meta.opensExternally ? 'noopener noreferrer' : undefined}
            onclick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
          >
            <MathTitle html={dearrowState.titleHtml} text={meta.plainTitle} />{#if meta.canCastTv}<span
                class="tv-cast-mark"
                aria-hidden="true"><Icons name="tv" /></span
              ><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else if meta.opensExternally}<span
                class="ext-link-mark"
                aria-hidden="true">↗</span
              ><span class="sr-only"> (opens in new tab)</span>{/if}
          </a>

          <div class="visual-grid-meta want-meta-row">
            {#if showPriorityRank}
              <span class="want-rank-num">#{rankNum}</span>
            {/if}
            <span class="visual-grid-meta-text want-meta-text">
              {#if row.entry.creators.length > 0}<CreatorLinks
                  creators={row.entry.creators}
                  {artistLinks}
                />{/if}{#if row.entry.creators.length > 0 && metaDetail}{' · '}{/if}{#if metaDetail}{metaDetail}{:else if row.entry.creators.length === 0}{entryKindLabel(row.entry.kind)}{/if}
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
            <QueueEntryActions
              layout="grid"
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
          </div>
        </div>
      </li>
    {:else}
      <li
        class="want-tile is-gallery"
        class:is-finished={Boolean(finishedTarget)}
        data-entry-id={row.entry.id}
      >
        <div class="visual-gallery-surface want-gallery-surface">
          <ArtworkTileFrame
            src={dearrowState.thumbnailUrl}
            fallbackSrc={dearrowState.fallbackThumbnailUrl}
            showLabels={false}
            {aspect}
            fit="cover"
            {focalTop}
            hasTopOverlay={hasGalleryTopOverlay}
            hasBottomOverlay={Boolean(meta.videoDuration)}
            title={meta.plainTitle}
            titleHtml={dearrowState.titleHtml}
            kicker={sleeveKicker}
            subtitle={creatorText}
          >
            {#snippet overlay()}
              {#if hasGalleryTopOverlay}
                <div class="want-gallery-top-left" aria-hidden="true">
                  {#if showPriorityRank}
                    <span class="art-overlay-pill want-gallery-rank">#{rankNum}</span>
                  {/if}
                  {#if !finishedTarget && inProgressBadge}
                    <span class="art-overlay-pill want-gallery-progress">{inProgressBadge}</span>
                  {/if}
                </div>
              {/if}
              {#if meta.videoDuration}
                <span class="art-overlay-pill want-gallery-duration" aria-hidden="true">
                  {meta.videoDuration}
                </span>
              {/if}
              {#if meta.hasProgressBar}
                <div class="art-progress-track" aria-hidden="true">
                  <div class="art-progress-fill" style:width={`${meta.progressPct}%`}></div>
                </div>
              {/if}
            {/snippet}
          </ArtworkTileFrame>

          <a
            class="visual-gallery-cover-link want-gallery-cover-link"
            href={meta.primaryHref}
            target={meta.opensExternally && !meta.canCastTv ? '_blank' : undefined}
            rel={meta.opensExternally ? 'noopener noreferrer' : undefined}
            aria-label={buildGalleryAriaLabel({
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
            })}
            onclick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
          >
            <span class="sr-only">{meta.plainTitle}</span>
          </a>

          <div class="visual-gallery-actions want-gallery-actions">
            <QueueEntryActions
              layout="gallery"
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
          </div>

          <div class="visual-gallery-scrim" aria-hidden="true">
            <span class="visual-scrim-title">
              <MathTitle html={dearrowState.titleHtml} text={meta.plainTitle} />
            </span>
            <span class="visual-scrim-meta">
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
                {#if creatorText}{creatorText}{/if}{#if creatorText && (row.entry.release_year || meta.videoDuration)}{' · '}{/if}{#if meta.videoDuration}{meta.videoDuration}{:else if row.entry.release_year}{row.entry.release_year}{:else if !creatorText}{entryKindLabel(row.entry.kind)}{/if}
              </span>
            </span>
          </div>
        </div>
      </li>
    {/if}
  {/each}
</ul>

<style>
  ul.want-visual-grid {
    margin-top: 0.7rem;
  }

  .want-tile {
    min-width: 0;
  }

  .want-tile.is-finished .want-title-link {
    color: var(--ink-soft);
  }

  .want-tile.is-circular-artist .want-card-actions {
    justify-content: center;
  }

  .want-tile.is-circular-artist :global(.want-remove-btn) {
    margin-left: 0;
  }

  .want-duration-pill,
  .want-gallery-duration {
    position: absolute;
    right: 0.35rem;
    bottom: 0.4rem;
    z-index: 2;
    pointer-events: none;
  }

  .want-caption {
    gap: 0.18rem;
  }

  .want-rank-num {
    font-family: var(--mono);
    font-size: 0.72rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
    flex-shrink: 0;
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

  .want-tile.is-gallery.is-finished .visual-gallery-scrim {
    opacity: 1;
  }

  .want-tile.is-gallery.is-finished .want-gallery-actions {
    opacity: 1;
    pointer-events: auto;
  }

  .want-gallery-surface:focus-within .want-gallery-top-left,
  .want-gallery-surface:focus-within .want-gallery-duration,
  .want-tile.is-gallery.is-finished .want-gallery-top-left,
  .want-tile.is-gallery.is-finished .want-gallery-duration {
    opacity: 0;
    visibility: hidden;
  }

  @media (hover: hover) {
    .want-gallery-surface:hover .want-gallery-top-left,
    .want-gallery-surface:hover .want-gallery-duration {
      opacity: 0;
      visibility: hidden;
    }
  }
</style>
