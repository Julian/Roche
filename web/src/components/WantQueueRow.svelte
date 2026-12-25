<script lang="ts">
  import type { RankedEntryRow } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { entryKindLabel, extractDisplayHost } from '../lib/utils/format';
  import type { QueueSortOption } from '../lib/utils/queueFilter';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { distinctFeedTitle } from '../lib/utils/textSearch';
  import { deriveWantEntryMeta } from '../lib/utils/wantEntry';
  import CreatorLinks from './CreatorLinks.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import QueueEntryActions from './QueueEntryActions.svelte';
  import RowThumbnail from './RowThumbnail.svelte';

  interface Props {
    row: RankedEntryRow;
    index: number;
    sort: QueueSortOption;
    showPriorityRank: boolean;
    titleHtml?: string;
    titlePlain?: string;
    feedTitle?: string;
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
    feedTitle,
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

  let dearrowState = $derived(
    dearrow.resolve({
      url: row.entry.url,
      originalTitle: titlePlain ?? row.entry.title,
      originalThumbnailUrl: row.entry.thumbnail_url,
      titleHtml,
    }),
  );
  let meta = $derived(
    deriveWantEntryMeta({
      entry: row.entry,
      titlePlain: dearrowState.title,
      castTitle: titlePlain ?? row.entry.title,
      isReader,
      isSubscribedFeed,
      returnTo,
      durationSeconds,
      addedAt: row.added_at,
      inProgressFraction,
      isFinished: Boolean(finishedTarget),
      hasActiveTvDevice: Boolean(smartTube.activeDevice),
    }),
  );
  let host = $derived(extractDisplayHost(row.entry.url));
  let sourceLabel = $derived(distinctFeedTitle(feedTitle, row.entry.creators) ?? host);
  let showSourceFavicon = $derived(
    Boolean(
      sourceLabel &&
        (isReader ||
          row.entry.kind === 'article' ||
          row.entry.kind === 'paper' ||
          row.entry.kind === 'podcast_episode' ||
          row.entry.kind === 'video'),
    ),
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
    src={dearrowState.thumbnailUrl}
    fallbackSrc={dearrowState.fallbackThumbnailUrl}
    title={meta.plainTitle}
    href={meta.primaryHref}
    target={meta.opensExternally && !meta.canCastTv ? '_blank' : undefined}
    rel={meta.opensExternally ? 'noopener noreferrer' : undefined}
    onclick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
  />
  <div class="queue-item-content">
    <div class="queue-item-main">
      <div class="queue-item-title">
        <a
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
      </div>
      <div class="queue-item-meta">
        {#if sort === 'published_desc' && meta.publishedLabel}
          <span class="queue-added-time">{meta.publishedLabel}</span>
        {:else if meta.queuedTime && sort !== 'priority'}
          <span class="queue-added-time">{meta.queuedTime}</span>
        {/if}
        {#if row.entry.creators.length > 0}
          <span>
            <CreatorLinks creators={row.entry.creators} {artistLinks} />
          </span>
        {/if}
        {#if meta.videoDuration}
          <span>{meta.videoDuration}</span>
        {/if}
        {#if sourceLabel}
          {#if showSourceFavicon}
            <span class="queue-host-source">
              <FeedFavicon title={sourceLabel} candidates={faviconCandidates} size="sm" />
              <span>{sourceLabel}</span>
            </span>
          {:else}
            <span>{sourceLabel}</span>
          {/if}
        {/if}
        <span>{entryKindLabel(row.entry.kind)}</span>
        {#if meta.queuedTime && (sort === 'priority' || (sort === 'published_desc' && meta.publishedLabel))}
          <span>{meta.queuedTime}</span>
        {/if}
        {#if finishedTarget}
          <span class="badge badge-finished">
            {meta.isVideo ? '✓ Watched' : '✓ Finished'}
          </span>
        {:else if inProgressBadge}
          <span class="badge badge-started">{inProgressBadge}</span>
        {/if}
        {#if meta.opensExternally || meta.canCastTv || meta.isPodcastFeed}
          <a
            class="queue-meta-link"
            href={meta.detailsHref}
            aria-label={`Details for ${meta.plainTitle}`}
          >
            Details
          </a>
        {/if}
      </div>
    </div>

    <div class="inbox-controls">
      <QueueEntryActions
        layout="row"
        entryId={row.entry.id}
        plainTitle={meta.plainTitle}
        castTitle={meta.tvCastTarget.title}
        channel={row.entry.creators[0] ?? null}
        {isReader}
        ytVideoId={meta.ytVideoId}
        canCastTv={meta.canCastTv}
        finishAsWatched={meta.isVideo}
        {finishedTarget}
        {busy}
        onComplete={() => onComplete(row.entry.id, meta.plainTitle)}
        onRemove={() => onRemove(row.entry.id, meta.plainTitle)}
      />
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
