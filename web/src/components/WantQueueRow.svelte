<script lang="ts">
  import type { RankedEntryRow } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { podcastEpisodesHref } from '../lib/utils/entryDetail';
  import {
    entryKindLabel,
    extractDisplayHost,
    formatClockDuration,
    formatShortDate,
  } from '../lib/utils/format';
  import { formatQueuedRelativeTime, type QueueSortOption } from '../lib/utils/queueFilter';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { extractYouTubeVideoId, videoExternalHref } from '../lib/utils/video';
  import CreatorLinks from './CreatorLinks.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import RowThumbnail from './RowThumbnail.svelte';

  interface Props {
    row: RankedEntryRow;
    index: number;
    sort: QueueSortOption;
    showPriorityRank: boolean;
    titleHtml?: string;
    titlePlain?: string;
    faviconCandidates?: readonly string[];
    artistLinks: Record<string, string>;
    isReader: boolean;
    isSubscribedFeed?: boolean;
    returnTo: string;
    durationSeconds: number | null;
    inProgressFraction: number;
    inProgressBadge?: string;
    finishedTarget: FinishedRowTarget | null;
    busy: boolean;
    onComplete: (entryId: string, plainTitle: string) => void | Promise<void>;
    onRemove: (entryId: string, plainTitle: string) => void | Promise<void>;
  }

  let {
    row,
    index,
    sort,
    showPriorityRank,
    titleHtml,
    titlePlain,
    faviconCandidates = [],
    artistLinks,
    isReader,
    isSubscribedFeed = false,
    returnTo,
    durationSeconds,
    inProgressFraction,
    inProgressBadge,
    finishedTarget,
    busy,
    onComplete,
    onRemove,
  }: Props = $props();

  let plainTitle = $derived(titlePlain ?? row.entry.title);
  let encodedReturn = $derived(encodeURIComponent(returnTo));
  let isPodcastFeed = $derived(isSubscribedFeed && row.entry.kind === 'podcast');
  let detailsHref = $derived(
    isReader && !isPodcastFeed
      ? `/reader/${encodeURIComponent(row.entry.id)}?return_to=${encodedReturn}`
      : `/entries/${encodeURIComponent(row.entry.id)}?return_to=${encodedReturn}`,
  );
  let extVideoHref = $derived(videoExternalHref(row.entry));
  let ytVideoId = $derived(extractYouTubeVideoId(row.entry.url));
  let canCastTv = $derived(Boolean(smartTube.activeDevice && ytVideoId));
  let opensExternally = $derived(Boolean(extVideoHref));
  let titleHref = $derived(
    isPodcastFeed ? podcastEpisodesHref(row.entry.id) : (extVideoHref ?? detailsHref),
  );
  let effectiveDurationSeconds = $derived(
    durationSeconds ??
      (typeof row.entry.metadata?.duration === 'number'
        ? row.entry.metadata.duration
        : typeof row.entry.metadata?.duration_seconds === 'number'
          ? row.entry.metadata.duration_seconds
          : null),
  );
  let tvCastTarget = $derived({
    url: row.entry.url,
    itemId: isReader ? row.entry.id : null,
    title: plainTitle,
    channel: row.entry.creators[0] ?? null,
    readProgress: inProgressFraction,
    duration: effectiveDurationSeconds,
  });
  let videoDuration = $derived(opensExternally ? formatClockDuration(effectiveDurationSeconds) : null);
  let host = $derived(extractDisplayHost(row.entry.url));
  let showHostFavicon = $derived(
    Boolean(
      host &&
        (isReader ||
          row.entry.kind === 'article' ||
          row.entry.kind === 'paper' ||
          row.entry.kind === 'podcast_episode' ||
          row.entry.kind === 'video'),
    ),
  );
  let queuedTime = $derived(formatQueuedRelativeTime(row.added_at ?? row.entry.created_at));
  let publishedLabel = $derived(
    formatShortDate(row.entry.published_at) ||
      (row.entry.release_year !== null ? String(row.entry.release_year) : ''),
  );
</script>

<li
  class="queue-item-row"
  class:is-finished={Boolean(finishedTarget)}
  class:has-rank={showPriorityRank}
>
  {#if showPriorityRank}
    <span class="queue-rank-num">{row.rank > 0 ? row.rank : index + 1}</span>
  {/if}
  <RowThumbnail
    src={row.entry.thumbnail_url}
    title={plainTitle}
    href={titleHref}
    target={opensExternally && !canCastTv ? '_blank' : undefined}
    rel={opensExternally ? 'noopener noreferrer' : undefined}
    onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
  />
  <div class="queue-item-content">
    <div class="queue-item-main">
      <div class="queue-item-title">
        <a
          href={titleHref}
          target={opensExternally && !canCastTv ? '_blank' : undefined}
          rel={opensExternally ? 'noopener noreferrer' : undefined}
          onclick={(e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget)}
        >
          <MathTitle html={titleHtml} text={plainTitle} />{#if canCastTv}<span
              class="tv-cast-mark"
              aria-hidden="true"><Icons name="tv" /></span
            ><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else if opensExternally}<span
              class="ext-link-mark"
              aria-hidden="true">↗</span
            ><span class="sr-only"> (opens in new tab)</span>{/if}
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
            <CreatorLinks creators={row.entry.creators} {artistLinks} />
          </span>
        {/if}
        {#if videoDuration}
          <span>{videoDuration}</span>
        {/if}
        {#if host}
          {#if showHostFavicon}
            <span class="queue-host-source">
              <FeedFavicon title={host} candidates={faviconCandidates} size="sm" />
              <span>{host}</span>
            </span>
          {:else}
            <span>{host}</span>
          {/if}
        {/if}
        <span>{entryKindLabel(row.entry.kind)}</span>
        {#if queuedTime && (sort === 'priority' || (sort === 'published_desc' && publishedLabel))}
          <span>{queuedTime}</span>
        {/if}
        {#if finishedTarget}
          <span class="badge badge-finished">
            {opensExternally ? '✓ Watched' : '✓ Finished'}
          </span>
        {:else if inProgressBadge}
          <span class="badge badge-started">{inProgressBadge}</span>
        {/if}
        {#if opensExternally || isPodcastFeed}
          <a
            class="queue-meta-link"
            href={detailsHref}
            aria-label={`Details for ${plainTitle}`}
          >
            Details
          </a>
        {/if}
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
              title: plainTitle,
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
        class="btn btn-small btn-ghost btn-danger-quiet"
        data-queue-action="dismiss"
        aria-label={finishedTarget
          ? `Dismiss ${plainTitle}`
          : `Remove ${plainTitle} from queue`}
        title={finishedTarget ? 'Dismiss from list' : 'Remove from queue'}
        disabled={busy}
        onclick={() => void onRemove(row.entry.id, plainTitle)}
      >
        <Icons name="dismiss" />
      </button>
    </div>
  </div>
</li>

<style>
  li.queue-item-row {
    --row-thumb-width: 9.5rem;
    display: flex;
    align-items: stretch;
    gap: 0.75rem;
    padding: 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .queue-item-content {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    justify-content: space-between;
    gap: 0.45rem 1rem;
    flex: 1 1 0;
    min-width: 0;
    padding-block: 0.68rem;
  }

  .queue-item-main {
    flex: 1 1 12rem;
    min-width: 0;
  }

  .queue-rank-num {
    width: 1.6rem;
    flex-shrink: 0;
    align-self: flex-start;
    padding-top: 0.88rem;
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

  .queue-host-source {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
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
    gap: 0.35rem;
    margin-left: auto;
  }

  @media (max-width: 600px) {
    li.queue-item-row {
      --row-thumb-width: 5.5rem;
      --row-thumb-placeholder-size: 1.5rem;
      display: grid;
      grid-template-columns: var(--row-thumb-width) minmax(0, 1fr);
      gap: 0 0.55rem;
    }

    li.queue-item-row.has-rank {
      grid-template-columns: auto var(--row-thumb-width) minmax(0, 1fr);
    }

    .queue-item-content {
      display: contents;
    }

    .queue-item-main {
      padding-block: 0.6rem;
    }

    .queue-rank-num {
      padding-top: 0.8rem;
    }

    .inbox-controls {
      grid-column: 1 / -1;
      width: 100%;
      margin-left: 0;
      justify-content: flex-start;
      padding: 0.35rem 0 0.55rem;
      border-top: 1px solid var(--rule-soft);
    }
  }
</style>
