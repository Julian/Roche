<script lang="ts">
  import {
    IN_PROGRESS_MIN_PROGRESS,
    READER_AUTO_READ_THRESHOLD,
    type RankedEntryRow,
  } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { galleryDensity } from '../lib/stores/galleryDensity.svelte';
  import { podcastEpisodesHref } from '../lib/utils/entryDetail';
  import {
    entryKindLabel,
    formatClockDuration,
    formatShortDate,
  } from '../lib/utils/format';
  import { formatQueuedRelativeTime, type QueueSortOption } from '../lib/utils/queueFilter';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { extractYouTubeVideoId, videoExternalHref } from '../lib/utils/video';
  import {
    aspectForEntryKind,
    isPortraitFocalKind,
    type ArtworkAspect,
  } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import CreatorLinks from './CreatorLinks.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    rows: RankedEntryRow[];
    mode: 'grid' | 'gallery';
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
    mode,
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

  let encodedReturn = $derived(encodeURIComponent(returnTo));

  function effectiveDuration(row: RankedEntryRow): number | null {
    const mapDur = entryDurations[row.entry.id];
    if (typeof mapDur === 'number') return mapDur;
    if (typeof row.entry.metadata?.duration === 'number') return row.entry.metadata.duration;
    if (typeof row.entry.metadata?.duration_seconds === 'number') {
      return row.entry.metadata.duration_seconds;
    }
    return null;
  }

  function buildGalleryAriaLabel(opts: {
    plainTitle: string;
    creators: string[];
    rankNum: number;
    year: number | null;
    videoDuration: string | null;
    inProgressBadge?: string;
    finishedTarget: FinishedRowTarget | null;
    opensExternally: boolean;
    canCastTv: boolean;
  }): string {
    const parts: string[] = [opts.plainTitle];
    if (opts.creators.length > 0) parts.push(opts.creators.join(', '));
    if (opts.year) parts.push(String(opts.year));
    if (opts.videoDuration) parts.push(opts.videoDuration);
    if (showPriorityRank) parts.push(`Priority #${opts.rankNum}`);
    if (opts.finishedTarget) {
      parts.push(opts.opensExternally ? 'Watched' : 'Finished');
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
  class={`visual-grid-list want-visual-grid is-${mode} is-aspect-${aspect}`}
  data-queue-view={mode}
  data-gallery-density={mode === 'gallery' ? galleryDensity.value : undefined}
>
  {#each rows as row, idx (row.entry.id)}
    {@const plainTitle = titlePlain[row.entry.id] ?? row.entry.title}
    {@const isReader = readerItemIds.has(row.entry.id)}
    {@const isPodcastFeed = subscribedFeedIds.has(row.entry.id) && row.entry.kind === 'podcast'}
    {@const detailsHref =
      isReader && !isPodcastFeed
        ? `/reader/${encodeURIComponent(row.entry.id)}?return_to=${encodedReturn}`
        : `/entries/${encodeURIComponent(row.entry.id)}?return_to=${encodedReturn}`}
    {@const extVideoHref = videoExternalHref(row.entry)}
    {@const ytVideoId = extractYouTubeVideoId(row.entry.url)}
    {@const canCastTv = Boolean(smartTube.activeDevice && ytVideoId)}
    {@const opensExternally = Boolean(extVideoHref)}
    {@const primaryHref = isPodcastFeed
      ? podcastEpisodesHref(row.entry.id)
      : (extVideoHref ?? detailsHref)}
    {@const durSecs = effectiveDuration(row)}
    {@const videoDuration = opensExternally ? formatClockDuration(durSecs) : null}
    {@const inProgressFraction = inProgressFractionById[row.entry.id] ?? 0}
    {@const inProgressBadge = inProgressBadgeById[row.entry.id]}
    {@const finishedTarget = finishedRows[row.entry.id] ?? null}
    {@const busy = Boolean(busyEntryIds[row.entry.id])}
    {@const hasProgressBar =
      !finishedTarget &&
      inProgressFraction >= IN_PROGRESS_MIN_PROGRESS &&
      inProgressFraction < READER_AUTO_READ_THRESHOLD}
    {@const progressPct = hasProgressBar ? Math.round(inProgressFraction * 100) : 0}
    {@const rankNum = row.rank > 0 ? row.rank : idx + 1}
    {@const tvCastTarget = {
      url: row.entry.url,
      itemId: isReader ? row.entry.id : null,
      title: plainTitle,
      channel: row.entry.creators[0] ?? null,
      readProgress: inProgressFraction,
      duration: durSecs,
    }}
    {@const creatorText = row.entry.creators.join(', ')}
    {@const queuedTime = formatQueuedRelativeTime(row.added_at ?? row.entry.created_at)}
    {@const publishedLabel =
      formatShortDate(row.entry.published_at) ||
      (row.entry.release_year !== null ? String(row.entry.release_year) : '')}
    {@const metaDetail =
      (sort === 'published_desc' && publishedLabel) ||
      (row.entry.release_year ? String(row.entry.release_year) : '') ||
      queuedTime}
    {@const itemAspect = aspectForEntryKind(row.entry.kind)}
    {@const isCircularTile = circularArtist && mode === 'grid' && row.entry.kind === 'artist'}
    {@const useContain = mode === 'grid' && !isCircularTile && itemAspect !== aspect}
    {@const focalTop = isPortraitFocalKind(row.entry.kind)}
    {@const hasGalleryTopOverlay = showPriorityRank || (!finishedTarget && Boolean(inProgressBadge))}
    {@const sleeveKicker = row.entry.release_year
      ? `${entryKindLabel(row.entry.kind)} · ${row.entry.release_year}`
      : entryKindLabel(row.entry.kind)}

    {#if mode === 'grid'}
      <li
        class="want-tile visual-grid-tile is-grid"
        class:is-finished={Boolean(finishedTarget)}
        class:is-circular-artist={isCircularTile}
        data-entry-id={row.entry.id}
      >
        <a
          class="visual-grid-art-link"
          href={primaryHref}
          target={opensExternally && !canCastTv ? '_blank' : undefined}
          rel={opensExternally ? 'noopener noreferrer' : undefined}
          tabindex="-1"
          aria-hidden="true"
          onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
        >
          <ArtworkTileFrame
            src={row.entry.thumbnail_url}
            mode="grid"
            aspect={isCircularTile ? 'square' : aspect}
            fit={useContain ? 'contain' : 'cover'}
            {focalTop}
            circular={isCircularTile}
            title={plainTitle}
          >
            {#snippet overlay()}
              {#if videoDuration}
                <span class="art-overlay-pill want-duration-pill" aria-hidden="true">
                  {videoDuration}
                </span>
              {/if}
              {#if hasProgressBar}
                <div class="art-progress-track" aria-hidden="true">
                  <div class="art-progress-fill" style:width={`${progressPct}%`}></div>
                </div>
              {/if}
            {/snippet}
          </ArtworkTileFrame>
        </a>

        <div class="want-caption">
          <a
            class="visual-grid-title want-title-link"
            href={primaryHref}
            target={opensExternally && !canCastTv ? '_blank' : undefined}
            rel={opensExternally ? 'noopener noreferrer' : undefined}
            onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
          >
            <MathTitle html={titleHtml[row.entry.id]} text={plainTitle} />{#if canCastTv}<span
                class="tv-cast-mark"
                aria-hidden="true"><Icons name="tv" /></span
              ><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else if opensExternally}<span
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
                {opensExternally ? '✓ Watched' : '✓ Finished'}
              </span>
            {:else if inProgressBadge}
              <span class="badge badge-started">{inProgressBadge}</span>
            {/if}
          </div>

          <div class="want-card-actions">
            <button
              type="button"
              class="btn btn-small want-finish-btn"
              class:btn-primary={Boolean(finishedTarget)}
              class:btn-ghost={!finishedTarget}
              data-queue-action={finishedTarget ? 'rank' : 'finish'}
              title={finishedTarget
                ? 'Rank now'
                : opensExternally
                  ? 'Mark watched'
                  : 'Mark finished'}
              aria-disabled={busy ? 'true' : undefined}
              onclick={() => {
                if (busy) return;
                if (finishedTarget) {
                  router.navigate(
                    `/rank/${encodeURIComponent(finishedTarget.rankSlug)}?focus=${encodeURIComponent(finishedTarget.focusId)}`,
                  );
                } else {
                  void onComplete(row.entry.id, plainTitle);
                }
              }}
            >
              {finishedTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {plainTitle}</span>
            </button>

            {#if canCastTv && ytVideoId && !finishedTarget}
              <button
                type="button"
                class="btn btn-small btn-ghost want-tv-btn"
                title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
                onclick={() =>
                  void smartTube.queueVideo({
                    videoId: ytVideoId,
                    itemId: isReader ? row.entry.id : null,
                    title: plainTitle,
                    channel: row.entry.creators[0] ?? null,
                  })}
              >
                + TV Queue
              </button>
            {/if}

            {#if opensExternally || isPodcastFeed}
              <a
                class="btn btn-small btn-ghost btn-quiet want-details-link"
                href={detailsHref}
                aria-label={`Details for ${plainTitle}`}
              >
                Details
              </a>
            {/if}

            <button
              type="button"
              class="btn btn-small btn-ghost btn-danger-quiet want-remove-btn"
              data-queue-action="dismiss"
              aria-label={finishedTarget
                ? `Dismiss ${plainTitle}`
                : `Remove ${plainTitle} from queue`}
              title={finishedTarget ? 'Dismiss from list' : 'Remove from queue'}
              disabled={busy}
              onclick={() => void onRemove(row.entry.id, plainTitle)}
            >
              <Icons name="dismiss" size={14} />
            </button>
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
            src={row.entry.thumbnail_url}
            mode="gallery"
            {aspect}
            fit="cover"
            {focalTop}
            hasTopOverlay={hasGalleryTopOverlay}
            hasBottomOverlay={Boolean(videoDuration)}
            title={plainTitle}
            titleHtml={titleHtml[row.entry.id]}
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
              {#if videoDuration}
                <span class="art-overlay-pill want-gallery-duration" aria-hidden="true">
                  {videoDuration}
                </span>
              {/if}
              {#if hasProgressBar}
                <div class="art-progress-track" aria-hidden="true">
                  <div class="art-progress-fill" style:width={`${progressPct}%`}></div>
                </div>
              {/if}
            {/snippet}
          </ArtworkTileFrame>

          <a
            class="visual-gallery-cover-link want-gallery-cover-link"
            href={primaryHref}
            target={opensExternally && !canCastTv ? '_blank' : undefined}
            rel={opensExternally ? 'noopener noreferrer' : undefined}
            aria-label={buildGalleryAriaLabel({
              plainTitle,
              creators: row.entry.creators,
              rankNum,
              year: row.entry.release_year,
              videoDuration,
              inProgressBadge,
              finishedTarget,
              opensExternally,
              canCastTv,
            })}
            onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
          >
            <span class="sr-only">{plainTitle}</span>
          </a>

          <div class="want-gallery-actions">
            {#if canCastTv && ytVideoId && !finishedTarget}
              <button
                type="button"
                class="art-overlay-btn"
                title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
                aria-label={`Queue ${plainTitle} on TV`}
                onclick={() =>
                  void smartTube.queueVideo({
                    videoId: ytVideoId,
                    itemId: isReader ? row.entry.id : null,
                    title: plainTitle,
                    channel: row.entry.creators[0] ?? null,
                  })}
              >
                <Icons name="tv" size={13} />
              </button>
            {/if}
            {#if opensExternally || isPodcastFeed}
              <a
                class="art-overlay-btn"
                href={detailsHref}
                aria-label={`Details for ${plainTitle}`}
              >
                Details
              </a>
            {/if}
            <button
              type="button"
              class="art-overlay-btn"
              class:is-rank-ready={Boolean(finishedTarget)}
              data-queue-action={finishedTarget ? 'rank' : 'finish'}
              title={finishedTarget
                ? 'Rank now'
                : opensExternally
                  ? 'Mark watched'
                  : 'Mark finished'}
              aria-disabled={busy ? 'true' : undefined}
              onclick={() => {
                if (busy) return;
                if (finishedTarget) {
                  router.navigate(
                    `/rank/${encodeURIComponent(finishedTarget.rankSlug)}?focus=${encodeURIComponent(finishedTarget.focusId)}`,
                  );
                } else {
                  void onComplete(row.entry.id, plainTitle);
                }
              }}
            >
              {finishedTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {plainTitle}</span>
            </button>
            <button
              type="button"
              class="art-overlay-btn"
              data-queue-action="dismiss"
              aria-label={finishedTarget
                ? `Dismiss ${plainTitle}`
                : `Remove ${plainTitle} from queue`}
              title={finishedTarget ? 'Dismiss from list' : 'Remove from queue'}
              disabled={busy}
              onclick={() => void onRemove(row.entry.id, plainTitle)}
            >
              <Icons name="dismiss" size={13} />
            </button>
          </div>

          <div class="visual-gallery-scrim" aria-hidden="true">
            <span class="visual-scrim-title">
              <MathTitle html={titleHtml[row.entry.id]} text={plainTitle} />
            </span>
            <span class="visual-scrim-meta">
              {#if showPriorityRank}
                <span class="visual-scrim-rank">#{rankNum}</span>
              {/if}
              {#if finishedTarget}
                <span class="badge on-dark-status-finished">
                  {opensExternally ? '✓ Watched' : '✓ Finished'}
                </span>
              {:else if inProgressBadge}
                <span class="badge on-dark-status-started">{inProgressBadge}</span>
              {/if}
              <span class="want-scrim-sub">
                {#if creatorText}{creatorText}{/if}{#if creatorText && (row.entry.release_year || videoDuration)}{' · '}{/if}{#if videoDuration}{videoDuration}{:else if row.entry.release_year}{row.entry.release_year}{:else if !creatorText}{entryKindLabel(row.entry.kind)}{/if}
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

  .want-tile.is-circular-artist .want-caption {
    text-align: center;
    align-items: center;
  }

  .want-tile.is-circular-artist .want-meta-row,
  .want-tile.is-circular-artist .want-card-actions {
    justify-content: center;
  }

  .want-tile.is-circular-artist .want-remove-btn {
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
    display: flex;
    flex-direction: column;
    gap: 0.18rem;
    min-width: 0;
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

  .want-finish-btn,
  .want-tv-btn {
    padding: 0.18rem 0.48rem;
    min-height: 24px;
    font-size: 0.74rem;
  }

  .want-details-link {
    padding: 0.14rem 0.36rem;
    min-height: 24px;
    font-size: 0.72rem;
  }

  .want-remove-btn {
    padding: 0.14rem 0.32rem;
    min-width: 24px;
    min-height: 24px;
    margin-left: auto;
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

  .want-gallery-actions {
    position: absolute;
    top: 0.35rem;
    right: 0.35rem;
    z-index: 3;
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    justify-content: flex-end;
    max-width: calc(100% - 0.7rem);
    gap: 0.22rem;
    opacity: 0;
    pointer-events: none;
    transition: opacity 140ms ease;
  }

  .art-overlay-btn.is-rank-ready {
    background: var(--accent-fill);
    border-color: rgba(251, 247, 237, 0.5);
    color: var(--accent-on-fill);
  }

  .art-overlay-btn.is-rank-ready:hover {
    background: var(--accent-fill-hover);
  }

  .want-tile.is-gallery.is-finished .visual-gallery-scrim {
    opacity: 1;
  }

  .want-gallery-surface:focus-within .want-gallery-actions,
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
    .want-gallery-surface:hover .want-gallery-actions {
      opacity: 1;
      pointer-events: auto;
    }

    .want-gallery-surface:hover .want-gallery-top-left,
    .want-gallery-surface:hover .want-gallery-duration {
      opacity: 0;
      visibility: hidden;
    }
  }

  .want-scrim-sub {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  @media (pointer: coarse) {
    .want-finish-btn,
    .want-tv-btn,
    .want-details-link {
      min-height: 44px;
    }

    .want-remove-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }
</style>
