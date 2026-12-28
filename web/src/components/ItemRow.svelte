<script lang="ts">
  import type { FeedType, Item } from '../lib/api/types';
  import type { FeedAffinity } from '../lib/utils/feedAffinity';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import {
    clampExcerpt,
    contentTypeBadge,
    formatShortDate,
    safeHttpHref,
  } from '../lib/utils/format';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { createStreamItemController } from '../lib/utils/streamItem.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import {
    rebroadcastBadgeLabel,
    rebroadcastBadgeTitle,
  } from '../lib/utils/rebroadcast';
  import MathTitle from './MathTitle.svelte';
  import RowThumbnail from './RowThumbnail.svelte';
  import TvCastMark from './TvCastMark.svelte';

  type ItemRowVariant = 'stream' | 'in-progress' | 'compact' | 'queue';

  interface ItemRowQueueFinish {
    target: FinishedRowTarget | null;
    onFinished?: (id: string) => void;
    onRankTarget?: (id: string, target: FinishedRowTarget | null) => void;
    onDismiss?: (id: string) => void;
  }

  interface Props {
    item: Item;
    variant?: ItemRowVariant;
    titleHtml?: string;
    titlePlain?: string;
    faviconCandidates?: readonly string[];
    feedThumbnailUrl?: string | null;
    feedType?: FeedType | null;
    feedAffinity?: FeedAffinity | null;
    returnTo?: string;
    selected?: boolean;
    tagIdByLowerName?: Record<string, string>;
    queueFinish?: ItemRowQueueFinish;
    onStarChanged?: (id: string, isFavorite: boolean) => void;
    onQueueChanged?: (id: string, inQueue: boolean) => void;
    onTriageRemoved?: (id: string, action?: 'dismiss' | 'restore' | 'finish') => void;
    onTriageRestored?: () => void;
  }

  let {
    item,
    variant = 'stream',
    titleHtml,
    titlePlain,
    faviconCandidates = [],
    feedThumbnailUrl = null,
    feedType = null,
    feedAffinity = null,
    returnTo = '/',
    selected = false,
    tagIdByLowerName = {},
    queueFinish,
    onStarChanged,
    onQueueChanged,
    onTriageRemoved,
    onTriageRestored,
  }: Props = $props();

  let compact = $derived(variant === 'compact');
  let queueMode = $derived(variant === 'queue');
  let showProgress = $derived(variant === 'in-progress' || variant === 'queue');
  let showExcerpt = $derived(variant === 'stream');
  let finishedRankTarget = $derived(queueFinish?.target ?? null);

  const ctrl = createStreamItemController({
    get item() {
      return item;
    },
    get titleHtml() {
      return titleHtml;
    },
    get titlePlain() {
      return titlePlain;
    },
    get feedThumbnailUrl() {
      return feedThumbnailUrl;
    },
    get feedType() {
      return feedType;
    },
    get returnTo() {
      return returnTo;
    },
    get compact() {
      return compact;
    },
    get queueMode() {
      return queueMode;
    },
    get onFinished() {
      return queueFinish?.onFinished;
    },
    get onRankTarget() {
      return queueFinish?.onRankTarget;
    },
    get onStarChanged() {
      return onStarChanged;
    },
    get onQueueChanged() {
      return onQueueChanged;
    },
    get onTriageRemoved() {
      return onTriageRemoved;
    },
    get onTriageRestored() {
      return onTriageRestored;
    },
  });

  let busyAudioQueue = $state(false);
  let inAudioQueue = $derived(audioQueue.has(item.id));
  let rebBadge = $derived(rebroadcastBadgeLabel(item));
  let activeAffinity = $derived(
    variant === 'stream' &&
      !ctrl.isFinished &&
      !ctrl.isDismissed &&
      !finishedRankTarget &&
      feedAffinity &&
      feedAffinity.intensity > 0
      ? feedAffinity
      : null,
  );
  let affinityTier = $derived(activeAffinity?.tier ?? 'none');
  let feedLinkTitle = $derived(feedAffinity?.summary ?? undefined);
  let kindBadge = $derived(contentTypeBadge(item.content_type, ctrl.hasAudio, item.entry_kind));
  let fallbackProgressLabel = $derived.by(() => {
    if (showProgress || ctrl.remainingText !== null || !ctrl.hasInProgress) {
      return null;
    }
    const verb = ctrl.hasAudio ? 'played' : ctrl.isVideo ? 'watched' : 'read';
    return `${ctrl.progressPct}% ${verb}`;
  });
  let effectivePrimary = $derived<'dismiss' | 'done'>(
    compact ? 'done' : item.feed_id ? 'dismiss' : 'done',
  );
  let hasControls = $derived(
    ctrl.hasAudio ||
      (!compact && ctrl.canCastYouTube && Boolean(ctrl.youtubeVideoId) && !finishedRankTarget) ||
      queueMode ||
      ctrl.opensExternally ||
      ctrl.canCastYouTube ||
      ctrl.isDismissed ||
      !ctrl.isFinished,
  );
  let excerptText = $derived(showExcerpt && !compact ? clampExcerpt(item.summary, 240) : '');
  let authorText = $derived.by(() => {
    if (compact) return '';
    const raw = item.author?.trim() ?? '';
    if (!raw) return '';
    const feedNorm = ctrl.feedTitleText.toLowerCase();
    if (feedNorm && raw.toLowerCase() === feedNorm) return '';
    return raw.length > 48 ? `${raw.slice(0, 47).trimEnd()}…` : raw;
  });
  let discussionLinks = $derived.by(() => {
    if (compact || !item.discussions.length) return [];
    const seen = new Set<string>();
    const out: Array<{ href: string; label: string }> = [];
    for (const d of item.discussions) {
      const href = safeHttpHref(d.url);
      if (!href || seen.has(href)) continue;
      seen.add(href);
      out.push({ href, label: d.label?.trim() || d.source });
    }
    return out;
  });

  async function handlePlayNext(): Promise<void> {
    if (busyAudioQueue) return;
    busyAudioQueue = true;
    try {
      await audioQueue.add(item.id, 'next', player.track?.itemId ?? null);
    } finally {
      busyAudioQueue = false;
    }
  }

  async function handleToggleAudioQueue(): Promise<void> {
    if (busyAudioQueue) return;
    busyAudioQueue = true;
    try {
      if (inAudioQueue) {
        await audioQueue.remove(item.id);
      } else {
        await audioQueue.add(item.id, 'end', player.track?.itemId ?? null);
      }
    } finally {
      busyAudioQueue = false;
    }
  }
</script>

<li
  class="inbox-row media-list-row"
  class:is-selected={selected}
  class:is-compact={compact}
  class:is-finished={Boolean(finishedRankTarget)}
  class:has-feed-affinity={activeAffinity !== null}
  data-item-id={item.id}
  data-feed-affinity={affinityTier !== 'none' ? affinityTier : undefined}
  style:--affinity-strength={activeAffinity ? activeAffinity.intensity.toFixed(3) : undefined}
>
  <RowThumbnail
    src={ctrl.rowThumbnailUrl}
    fallbackSrc={ctrl.rowThumbnailFallbackUrl}
    title={ctrl.plainTitle}
    href={ctrl.primaryHref}
    target={ctrl.opensExternally && !ctrl.canCastYouTube ? '_blank' : undefined}
    rel={ctrl.opensExternally ? 'noopener noreferrer' : undefined}
    surface={compact || selected ? 'paper' : 'deep'}
    onclick={ctrl.handleVideoPrimaryClick}
  />

  <div class="media-list-row-content inbox-content">
    <div class="media-list-row-body inbox-body" class:has-star={!compact}>
      {#if !compact}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-icon inbox-star-btn"
          class:is-starred={ctrl.isFavorite}
          aria-label={ctrl.isFavorite ? `Unstar ${ctrl.plainTitle}` : `Star ${ctrl.plainTitle}`}
          aria-pressed={ctrl.isFavorite}
          disabled={ctrl.busyStar}
          onclick={ctrl.toggleStar}
        >
          {ctrl.isFavorite ? '★' : '☆'}
        </button>
      {/if}

      <div class="inbox-title-line">
      <a
        href={ctrl.primaryHref}
        class="inbox-title"
        target={ctrl.opensExternally && !ctrl.canCastYouTube ? '_blank' : undefined}
        rel={ctrl.opensExternally ? 'noopener noreferrer' : undefined}
        onclick={ctrl.handleVideoPrimaryClick}
      >
        <MathTitle html={ctrl.displayTitleHtml} text={ctrl.plainTitle} />
        {#if ctrl.canCastYouTube}
          <TvCastMark />
        {:else if ctrl.opensExternally}
          <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>
        {/if}
      </a>
      {#if !compact && item.feed_id && !finishedRankTarget}
        <button
          type="button"
          class="btn btn-small btn-ghost title-queue-btn"
          class:is-in-queue={ctrl.inQueue}
          data-item-action="queue"
          title={ctrl.queueBtnTitle}
          aria-label={ctrl.queueBtnAriaLabel}
          aria-pressed={ctrl.inQueue}
          disabled={ctrl.busyQueue}
          onclick={ctrl.toggleQueue}
        >
          <span aria-hidden="true">{ctrl.inQueue ? '✓' : '+'}</span>
        </button>
      {/if}
      {#if ctrl.isFinished || finishedRankTarget}
        <span class="badge badge-finished">{ctrl.isVideo ? '✓ Watched' : '✓ Finished'}</span>
      {:else if ctrl.isDismissed}
        <span class="badge badge-dismissed">Dismissed</span>
      {/if}
      {#if kindBadge}
        <span class="badge badge-kind">{kindBadge}</span>
      {/if}
      {#if ctrl.linkedBadge}
        <span
          class="badge badge-linked"
          title={item.linked_count > 0
            ? `Linked across ${item.linked_count + 1} sources`
            : undefined}
        >
          {ctrl.linkedBadge}
        </span>
      {/if}
      {#if rebBadge}
        <span
          class={item.is_updated_rebroadcast
            ? 'badge badge-rebroadcast-updated'
            : 'badge badge-rebroadcast'}
          title={rebroadcastBadgeTitle(item)}
        >
          {rebBadge}
        </span>
      {/if}
    </div>

    <div class="item-byline">
      {#if ctrl.feedTitleText && ctrl.feedLinkHref}
        <a
          class="feed-byline-link"
          class:is-affinity-warm={affinityTier === 'warm'}
          class:is-affinity-high={affinityTier === 'high'}
          href={ctrl.feedLinkHref}
          title={feedLinkTitle}
        >
          <FeedFavicon
            title={ctrl.feedTitleText}
            candidates={faviconCandidates}
            size="sm"
          />
          <span>{ctrl.feedTitleText}</span>
        </a>
      {/if}
      {#if authorText}
        <span class="byline-item">{authorText}</span>
      {/if}
      {#if ctrl.durationText}
        <span class="byline-item">{ctrl.durationText}</span>
      {/if}
      {#if ctrl.remainingText}
        <span class="byline-item">{ctrl.remainingText}</span>
      {/if}
      {#if fallbackProgressLabel}
        <span class="byline-item">{fallbackProgressLabel}</span>
      {/if}
      {#if item.published_at || item.created_at}
        <span class="byline-item">{formatShortDate(item.published_at ?? item.created_at)}</span>
      {/if}
      {#if queueMode && (ctrl.opensExternally || ctrl.canCastYouTube)}
        <a
          class="byline-discussion-link"
          href={ctrl.readerHref}
          data-item-action="details"
          aria-label={`Details for ${ctrl.plainTitle}`}
        >
          Details
        </a>
      {/if}
      {#each discussionLinks as disc (disc.href)}
        <a
          class="byline-discussion-link"
          href={disc.href}
          target="_blank"
          rel="noopener noreferrer"
          aria-label={`${disc.label} discussion for ${ctrl.plainTitle} (opens in new tab)`}
        >
          {disc.label}<span class="ext-link-mark" aria-hidden="true">↗</span>
        </a>
      {/each}
      {#each item.tag_names as tagName (tagName)}
        {@const tid = tagIdByLowerName[tagName.toLowerCase()]}
        {#if tid}
          <a class="tag-pill" href={`/?status=all&tag=${encodeURIComponent(tid)}`}>#{tagName}</a>
        {:else}
          <span class="tag-pill">#{tagName}</span>
        {/if}
      {/each}
    </div>

    {#if showProgress && item.read_progress > 0}
      <div class="item-progress-row">
        <progress value={Math.round(item.read_progress * 100)} max="100"></progress>
        <span class="text-faint">{Math.round(item.read_progress * 100)}%</span>
      </div>
    {/if}

    {#if excerptText}
      <p class="inbox-excerpt">{excerptText}</p>
    {/if}
    </div>

    {#if hasControls}
      <div class="inbox-controls" class:inbox-controls-subtle={!queueMode && !finishedRankTarget}>
    {#if ctrl.hasAudio}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        aria-pressed={ctrl.isPlayingThis}
        onclick={ctrl.handlePlay}
      >
        <span aria-hidden="true">{ctrl.isPlayingThis ? '❚❚' : '▶'}</span>
        {ctrl.isPlayingThis ? 'Pause' : 'Play'}
      </button>
      {#if !compact && !finishedRankTarget}
        {#if !ctrl.isFinished && !ctrl.isDismissed}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            title="Play next in Up Next"
            aria-label={`Play Next: ${ctrl.plainTitle}`}
            disabled={busyAudioQueue}
            onclick={() => void handlePlayNext()}
          >
            Play Next
          </button>
        {/if}
        {#if (!ctrl.isFinished && !ctrl.isDismissed) || inAudioQueue}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            class:is-in-queue={inAudioQueue}
            title={inAudioQueue ? 'Remove from Up Next' : 'Add to Up Next'}
            aria-label={inAudioQueue
              ? `Remove ${ctrl.plainTitle} from Up Next`
              : `Add ${ctrl.plainTitle} to Up Next`}
            aria-pressed={inAudioQueue}
            disabled={busyAudioQueue}
            onclick={() => void handleToggleAudioQueue()}
          >
            {inAudioQueue ? '✓ Up Next' : '+ Up Next'}
          </button>
        {/if}
      {/if}
    {/if}

    {#if !compact && ctrl.canCastYouTube && ctrl.youtubeVideoId && !finishedRankTarget}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
        onclick={ctrl.handleQueueOnTv}
      >
        + TV Queue
      </button>
    {/if}

    {#if queueMode}
      {#if finishedRankTarget || !ctrl.isFinished}
        <button
          type="button"
          class="btn btn-small"
          class:btn-primary={Boolean(finishedRankTarget)}
          class:btn-ghost={!finishedRankTarget}
          data-item-action={finishedRankTarget ? 'rank' : 'done'}
          data-queue-action={finishedRankTarget ? 'rank' : 'finish'}
          title={finishedRankTarget ? 'Rank now' : ctrl.isVideo ? 'Mark watched' : 'Mark finished'}
          aria-disabled={ctrl.busyTriage ? 'true' : undefined}
          onclick={() => {
            if (ctrl.busyTriage) return;
            if (finishedRankTarget) {
              router.navigate(
                `/rank/${encodeURIComponent(finishedRankTarget.rankSlug)}?focus=${encodeURIComponent(finishedRankTarget.focusId)}`,
              );
            } else {
              void ctrl.handleFinish();
            }
          }}
        >
          {finishedRankTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {ctrl.plainTitle}</span>
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-ghost btn-danger-quiet"
        data-item-action="dismiss"
        data-queue-action="dismiss"
        title={finishedRankTarget ? 'Dismiss from list' : 'Dismiss from In Progress'}
        aria-label={`Dismiss ${ctrl.plainTitle}`}
        disabled={ctrl.busyTriage}
        onclick={() => {
          if (finishedRankTarget) {
            queueFinish?.onDismiss?.(item.id);
          } else {
            void ctrl.handleDismiss();
          }
        }}
      >
        <Icons name="dismiss" />
      </button>
    {:else}
      {#if ctrl.opensExternally || ctrl.canCastYouTube}
        <a
          class="btn btn-small btn-ghost btn-quiet"
          href={ctrl.readerHref}
          data-item-action="details"
          aria-label={`Details for ${ctrl.plainTitle}`}
        >
          Details
        </a>
      {/if}

      {#if ctrl.isDismissed}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          data-item-action="restore"
          title="Put back to Inbox"
          aria-label={`Put ${ctrl.plainTitle} back to Inbox`}
          disabled={ctrl.busyTriage}
          onclick={ctrl.handleMarkNew}
        >
          <Icons name="restore" />
          <span>Inbox</span>
        </button>
      {:else if !ctrl.isFinished && effectivePrimary === 'done'}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-quiet"
          data-item-action="done"
          title={ctrl.isVideo ? 'Mark watched' : 'Mark finished'}
          disabled={ctrl.busyTriage}
          onclick={ctrl.handleFinish}
        >
          <span aria-hidden="true">✓</span> Done<span class="sr-only">: {ctrl.plainTitle}</span>
        </button>
      {:else if !ctrl.isFinished}
        {#if ctrl.isVideo}
          <button
            type="button"
            class="btn btn-small btn-ghost btn-quiet"
            data-item-action="done"
            title="Mark watched"
            disabled={ctrl.busyTriage}
            onclick={ctrl.handleFinish}
          >
            <span aria-hidden="true">✓</span> Done<span class="sr-only">: {ctrl.plainTitle}</span>
          </button>
        {/if}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-quiet"
          data-item-action="dismiss"
          title="Dismiss from Inbox"
          aria-label={`Dismiss ${ctrl.plainTitle}`}
          disabled={ctrl.busyTriage}
          onclick={ctrl.handleDismiss}
        >
          <Icons name="dismiss" />
        </button>
      {/if}
    {/if}
      </div>
    {/if}
  </div>
</li>

<style>
  li.inbox-row {
    position: relative;
  }

  li.inbox-row.is-compact {
    --row-thumb-width: 2.9rem;
    --row-thumb-placeholder-size: 1.05rem;
    gap: 0.55rem;
    padding: 0 0.25rem 0 0;
  }

  li.inbox-row.is-compact:hover {
    background: transparent;
  }

  li.inbox-row.is-compact .inbox-content {
    gap: 0.35rem 0.55rem;
    padding-block: 0.55rem;
  }

  li.inbox-row.is-compact .inbox-body {
    flex: 1 1 8rem;
  }

  li.inbox-row.is-selected {
    background: var(--paper-deep);
  }

  li.inbox-row.is-selected::before {
    content: "";
    position: absolute;
    left: 0;
    top: 0;
    bottom: 0;
    width: 3px;
    background: var(--accent);
    z-index: 2;
    pointer-events: none;
  }

  li.inbox-row.has-feed-affinity {
    --affinity-wash: color-mix(
      in srgb,
      var(--tier-S) calc(2.5% + var(--affinity-strength, 0) * 3.5%),
      transparent
    );
    background-image: linear-gradient(
      90deg,
      var(--affinity-wash) 0%,
      var(--affinity-wash) calc(var(--row-thumb-width, 9.5rem) + 1rem),
      transparent calc(var(--row-thumb-width, 9.5rem) + 46%)
    );
  }

  li.inbox-row.has-feed-affinity:not(.is-selected):hover {
    background-color: color-mix(in srgb, var(--paper-deep) 55%, transparent);
    background-image: linear-gradient(
      90deg,
      var(--affinity-wash) 0%,
      var(--affinity-wash) calc(var(--row-thumb-width, 9.5rem) + 1rem),
      transparent calc(var(--row-thumb-width, 9.5rem) + 46%)
    );
  }

  li.inbox-row.has-feed-affinity.is-selected {
    background-image: none;
  }

  li.inbox-row.has-feed-affinity:not(.is-selected)::after {
    content: "";
    position: absolute;
    left: 0;
    top: 0.45rem;
    bottom: 0.45rem;
    width: 2px;
    border-radius: 1px;
    background: color-mix(
      in srgb,
      var(--tier-S) calc(24% + var(--affinity-strength, 0) * 52%),
      transparent
    );
    box-shadow: 1px 0 0 color-mix(in srgb, var(--paper) 65%, transparent);
    z-index: 2;
    pointer-events: none;
  }

  @media (forced-colors: active) {
    li.inbox-row.is-selected {
      outline: 2px solid Highlight;
    }
    li.inbox-row.has-feed-affinity {
      background-image: none;
    }
    li.inbox-row.has-feed-affinity:not(.is-selected)::after {
      background: LinkText;
      box-shadow: none;
    }
  }

  .inbox-body.has-star {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
    column-gap: 0.45rem;
    align-items: start;
  }

  .inbox-body.has-star > .inbox-star-btn {
    grid-column: 1;
    grid-row: 1;
    align-self: center;
  }

  .inbox-body.has-star > .inbox-title-line {
    grid-column: 2;
    grid-row: 1;
    align-self: center;
  }

  .inbox-body.has-star > .item-byline,
  .inbox-body.has-star > .item-progress-row,
  .inbox-body.has-star > .inbox-excerpt {
    grid-column: 2;
  }

  .inbox-title-line {
    display: block;
    line-height: 1.5;
    overflow-wrap: break-word;
  }

  .inbox-title-line .badge {
    margin-left: 0.35rem;
    vertical-align: middle;
  }

  .inbox-title {
    font-family: var(--display);
    font-size: 1.03rem;
    color: var(--ink);
    text-decoration: none;
    line-height: 1.5;
    padding-block: 0.25rem;
  }

  li.inbox-row.is-finished .inbox-title {
    color: var(--ink-soft);
  }

  .inbox-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .feed-byline-link {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    gap: 0.32rem;
    color: var(--ink-soft);
    font-weight: 500;
    text-decoration: none;
  }

  .feed-byline-link.is-affinity-warm {
    color: var(--ink);
    font-weight: 600;
  }

  .feed-byline-link.is-affinity-high {
    color: var(--tier-S);
    font-weight: 600;
  }

  .feed-byline-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .byline-discussion-link {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    font-size: 0.76rem;
    color: var(--link);
    text-decoration: none;
  }

  .byline-discussion-link:hover {
    color: var(--link-hover);
    text-decoration: underline;
  }

  .tag-pill {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    font-size: 0.74rem;
    color: var(--link);
    text-decoration: none;
  }

  .tag-pill:hover {
    text-decoration: underline;
  }

  .item-progress-row {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    margin-top: 0.35rem;
    font-size: 0.74rem;
  }

  .item-progress-row progress {
    width: 7rem;
    height: 4px;
    accent-color: var(--accent);
  }

  .inbox-excerpt {
    margin: 0.34rem 0 0;
    font-size: 0.86rem;
    color: var(--ink-soft);
    line-height: 1.45;
    max-width: var(--prose-measure);
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  @media (pointer: coarse) {
    .inbox-controls .btn {
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    li.inbox-row:not(.is-compact) {
      gap: 0 0.5rem;
    }
    li.inbox-row:not(.is-compact) .inbox-body.has-star {
      column-gap: 0.35rem;
    }
    li.inbox-row.is-compact .inbox-controls {
      flex-basis: 100%;
      margin-left: 0;
    }
  }
</style>
