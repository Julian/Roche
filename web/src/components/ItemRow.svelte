<script lang="ts">
  import {
    IN_PROGRESS_MIN_PROGRESS,
    READER_AUTO_READ_THRESHOLD,
    type Item,
  } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { isPlayableAudioItem } from '../lib/utils/audio';
  import {
    clampExcerpt,
    computeRemainingSeconds,
    contentTypeBadge,
    formatClockDuration,
    formatDuration,
    formatRemainingListeningTime,
    formatShortDate,
    resolveItemAudioArtworkUrl,
    safeHttpHref,
  } from '../lib/utils/format';
  import {
    dismissItem,
    finishItem,
    restoreItem,
    toggleItemQueue,
    toggleItemStar,
  } from '../lib/utils/itemActions';
  import {
    extractYouTubeVideoId,
    isVideoItem,
    videoExternalHref,
  } from '../lib/utils/video';
  import { linkedFormatBadgeLabel } from '../lib/utils/simulcast';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import RowThumbnail from './RowThumbnail.svelte';

  export type ItemRowVariant = 'stream' | 'in-progress' | 'compact' | 'queue';

  export interface ItemRowQueueFinish {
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

  let busyStar = $state(false);
  let busyQueue = $state(false);
  let busyAudioQueue = $state(false);
  let busyTriage = $state(false);
  let isFavorite = $derived(item.is_favorite);
  let inQueue = $derived(item.in_want_to_read);
  let inAudioQueue = $derived(audioQueue.has(item.id));

  let readerHref = $derived(
    returnTo
      ? `/reader/${encodeURIComponent(item.id)}?return_to=${encodeURIComponent(returnTo)}`
      : `/reader/${encodeURIComponent(item.id)}`,
  );
  let isVideo = $derived(isVideoItem(item));
  let externalVideoHref = $derived(videoExternalHref(item));
  let youtubeVideoId = $derived(extractYouTubeVideoId(item.url));
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && youtubeVideoId));
  let opensExternally = $derived(Boolean(externalVideoHref));
  let primaryHref = $derived(externalVideoHref ?? readerHref);
  let hasAudio = $derived(isPlayableAudioItem(item));
  let kindBadge = $derived(contentTypeBadge(item.content_type, hasAudio, item.entry_kind));
  let linkedBadge = $derived(linkedFormatBadgeLabel(item, { hasAudio, isVideo }));
  let durationText = $derived(
    isVideo ? formatClockDuration(item.duration) : formatDuration(item.duration),
  );
  let remainingText = $derived.by(() => {
    if (
      !item.duration ||
      item.is_finished ||
      item.status === 'archived' ||
      item.read_progress < IN_PROGRESS_MIN_PROGRESS ||
      item.read_progress >= READER_AUTO_READ_THRESHOLD
    ) {
      return null;
    }
    const rem = computeRemainingSeconds(item.duration, item.read_progress, item.is_finished);
    return formatRemainingListeningTime(rem);
  });
  let fallbackProgressLabel = $derived.by(() => {
    if (
      showProgress ||
      remainingText !== null ||
      item.is_finished ||
      item.status === 'archived' ||
      item.read_progress < IN_PROGRESS_MIN_PROGRESS ||
      item.read_progress >= READER_AUTO_READ_THRESHOLD
    ) {
      return null;
    }
    const pct = Math.round(item.read_progress * 100);
    const verb = hasAudio ? 'played' : isVideo ? 'watched' : 'read';
    return `${pct}% ${verb}`;
  });
  let isPlayingThis = $derived(player.isItemPlaying(item.id));
  let isDismissed = $derived(item.status === 'archived' && !item.is_finished);
  let isFinished = $derived(item.is_finished);
  let effectivePrimary = $derived<'dismiss' | 'done'>(
    compact ? 'done' : item.feed_id ? 'dismiss' : 'done',
  );
  let hasControls = $derived(
    hasAudio ||
      (!compact && canCastYouTube && Boolean(youtubeVideoId) && !finishedRankTarget) ||
      queueMode ||
      opensExternally ||
      isDismissed ||
      !isFinished,
  );
  let plainTitle = $derived(titlePlain ?? item.title);
  let feedTitleText = $derived(item.feed_title?.trim() ?? '');
  let effectiveFeedThumbnailUrl = $derived(item.feed_thumbnail_url ?? feedThumbnailUrl);
  let excerptText = $derived(showExcerpt && !compact ? clampExcerpt(item.summary, 240) : '');
  let authorText = $derived.by(() => {
    if (compact) return '';
    const raw = item.author?.trim() ?? '';
    if (!raw) return '';
    const feedNorm = feedTitleText.toLowerCase();
    if (feedNorm && raw.toLowerCase() === feedNorm) return '';
    return raw.length > 48 ? `${raw.slice(0, 47).trimEnd()}…` : raw;
  });
  let feedLinkHref = $derived(
    item.feed_id
      ? compact || item.status !== 'unread'
        ? `/?status=all&feed=${encodeURIComponent(item.feed_id)}`
        : `/?feed=${encodeURIComponent(item.feed_id)}`
      : null,
  );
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

  async function toggleStar(): Promise<void> {
    if (busyStar) return;
    busyStar = true;
    try {
      await toggleItemStar(
        { id: item.id, is_favorite: isFavorite },
        {
          onOptimistic: (next) => {
            isFavorite = next;
          },
          onSuccess: (next) => onStarChanged?.(item.id, next),
          onRevert: (prev) => {
            isFavorite = prev;
          },
        },
      );
    } finally {
      busyStar = false;
    }
  }

  async function toggleQueue(): Promise<void> {
    if (busyQueue) return;
    busyQueue = true;
    try {
      await toggleItemQueue(
        { ...item, in_want_to_read: inQueue },
        {
          titlePlain: plainTitle,
          onOptimistic: (next) => {
            inQueue = next;
          },
          onChanged: (next) => onQueueChanged?.(item.id, next),
          onRevert: (prev) => {
            inQueue = prev;
          },
        },
      );
    } finally {
      busyQueue = false;
    }
  }

  async function handleDismiss(): Promise<void> {
    if (busyTriage) return;
    busyTriage = true;
    try {
      await dismissItem(item, {
        titlePlain: plainTitle,
        onRemoved: () => onTriageRemoved?.(item.id, 'dismiss'),
        onRestored: () => onTriageRestored?.(),
      });
    } finally {
      busyTriage = false;
    }
  }

  async function handleMarkNew(): Promise<void> {
    if (busyTriage) return;
    busyTriage = true;
    try {
      await restoreItem(item, {
        onRestored: () => onTriageRemoved?.(item.id, 'restore'),
      });
    } finally {
      busyTriage = false;
    }
  }

  async function handleFinish(): Promise<void> {
    if (busyTriage) return;
    busyTriage = true;
    try {
      await finishItem(item, {
        titlePlain: plainTitle,
        queueMode,
        onFinished: () => queueFinish?.onFinished?.(item.id),
        onFinishedRankTarget: (target) => queueFinish?.onRankTarget?.(item.id, target),
        onRemoved: () => onTriageRemoved?.(item.id, 'finish'),
        onRestored: () => onTriageRestored?.(),
      });
    } finally {
      busyTriage = false;
    }
  }

  function handlePlay(e: MouseEvent): void {
    player.playOrToggle({
      itemId: item.id,
      feedId: item.feed_id,
      title: plainTitle,
      titleHtml: titleHtml ?? null,
      feed: feedTitleText || null,
      audioUrl: item.audio_url,
      artworkUrl: resolveItemAudioArtworkUrl(
        item.thumbnail_url,
        effectiveFeedThumbnailUrl,
        item.entry_kind,
      ),
      progress: item.read_progress,
      durationSeconds: item.duration,
      isFinished,
      isArchived: item.status === 'archived',
      triggerEl: e.currentTarget as HTMLElement,
    });
  }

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

  function handleVideoPrimaryClick(e: MouseEvent): void {
    smartTube.handleYouTubeLinkClick(e, {
      url: item.url,
      itemId: item.id,
      title: plainTitle,
      channel: feedTitleText || (item.author?.trim() || null),
      readProgress: item.read_progress,
      duration: item.duration,
    });
  }
</script>

<li
  class="inbox-row"
  class:is-selected={selected}
  class:is-compact={compact}
  class:is-finished={Boolean(finishedRankTarget)}
  data-item-id={item.id}
>
  {#if !compact}
    <RowThumbnail
      src={item.thumbnail_url}
      title={plainTitle}
      href={primaryHref}
      target={opensExternally && !canCastYouTube ? '_blank' : undefined}
      rel={opensExternally ? 'noopener noreferrer' : undefined}
      surface={selected ? 'paper' : 'deep'}
      onclick={handleVideoPrimaryClick}
    />
  {/if}

  <div class="inbox-content">
    <div class="inbox-body" class:has-star={!compact}>
      {#if !compact}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-icon inbox-star-btn"
          class:is-starred={isFavorite}
          aria-label={isFavorite ? `Unstar ${plainTitle}` : `Star ${plainTitle}`}
          aria-pressed={isFavorite}
          disabled={busyStar}
          onclick={toggleStar}
        >
          {isFavorite ? '★' : '☆'}
        </button>
      {/if}

      <div class="inbox-title-line">
      <a
        href={primaryHref}
        class="inbox-title"
        target={opensExternally && !canCastYouTube ? '_blank' : undefined}
        rel={opensExternally ? 'noopener noreferrer' : undefined}
        onclick={handleVideoPrimaryClick}
      >
        <MathTitle html={titleHtml} text={titlePlain ?? item.title} />
        {#if canCastYouTube}
          <span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>
        {:else if opensExternally}
          <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>
        {/if}
      </a>
      {#if !compact && item.feed_id && !finishedRankTarget}
        <button
          type="button"
          class="btn btn-small btn-ghost title-queue-btn"
          class:is-in-queue={inQueue}
          data-item-action="queue"
          title={hasAudio
            ? inQueue
              ? 'In Want queue (click to remove)'
              : 'Add to Want queue (reading/media backlog)'
            : inQueue
              ? 'In Queue (click to remove)'
              : 'Add to Queue'}
          aria-label={hasAudio
            ? inQueue
              ? `Remove ${plainTitle} from Want queue`
              : `Add ${plainTitle} to Want queue`
            : inQueue
              ? `Remove ${plainTitle} from Queue`
              : `Add ${plainTitle} to Queue`}
          aria-pressed={inQueue}
          disabled={busyQueue}
          onclick={toggleQueue}
        >
          <span aria-hidden="true">{inQueue ? '✓' : '+'}</span>
        </button>
      {/if}
      {#if isFinished || finishedRankTarget}
        <span class="badge badge-finished">{isVideo ? '✓ Watched' : '✓ Finished'}</span>
      {:else if isDismissed}
        <span class="badge badge-dismissed">Dismissed</span>
      {/if}
      {#if kindBadge}
        <span class="badge badge-kind">{kindBadge}</span>
      {/if}
      {#if linkedBadge}
        <span
          class="badge badge-linked"
          title={item.linked_count > 0
            ? `Linked across ${item.linked_count + 1} sources`
            : undefined}
        >
          {linkedBadge}
        </span>
      {/if}
    </div>

    <div class="item-byline">
      {#if feedTitleText && feedLinkHref}
        <a
          class="feed-byline-link"
          href={feedLinkHref}
        >
          <FeedFavicon
            title={feedTitleText}
            candidates={faviconCandidates}
            size="sm"
          />
          <span>{feedTitleText}</span>
        </a>
      {/if}
      {#if authorText}
        <span class="byline-item">{authorText}</span>
      {/if}
      {#if durationText}
        <span class="byline-item">{durationText}</span>
      {/if}
      {#if remainingText}
        <span class="byline-item">{remainingText}</span>
      {/if}
      {#if fallbackProgressLabel}
        <span class="byline-item">{fallbackProgressLabel}</span>
      {/if}
      {#if item.published_at || item.created_at}
        <span class="byline-item">{formatShortDate(item.published_at ?? item.created_at)}</span>
      {/if}
      {#if queueMode && opensExternally}
        <a
          class="byline-discussion-link"
          href={readerHref}
          data-item-action="details"
          aria-label={`Details for ${plainTitle}`}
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
          aria-label={`${disc.label} discussion for ${plainTitle} (opens in new tab)`}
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
    {#if hasAudio}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        aria-pressed={isPlayingThis}
        onclick={handlePlay}
      >
        <span aria-hidden="true">{isPlayingThis ? '❚❚' : '▶'}</span>
        {isPlayingThis ? 'Pause' : 'Play'}
      </button>
      {#if !compact && !finishedRankTarget}
        {#if !isFinished && !isDismissed}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            title="Play next in Up Next"
            aria-label={`Play ${plainTitle} next`}
            disabled={busyAudioQueue}
            onclick={() => void handlePlayNext()}
          >
            Play Next
          </button>
        {/if}
        {#if (!isFinished && !isDismissed) || inAudioQueue}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            class:is-in-queue={inAudioQueue}
            title={inAudioQueue ? 'Remove from Up Next' : 'Add to Up Next'}
            aria-label={inAudioQueue
              ? `Remove ${plainTitle} from Up Next`
              : `Add ${plainTitle} to Up Next`}
            aria-pressed={inAudioQueue}
            disabled={busyAudioQueue}
            onclick={() => void handleToggleAudioQueue()}
          >
            {inAudioQueue ? '✓ Up Next' : '+ Up Next'}
          </button>
        {/if}
      {/if}
    {/if}

    {#if !compact && canCastYouTube && youtubeVideoId && !finishedRankTarget}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
        onclick={() =>
          void smartTube.queueVideo({
            videoId: youtubeVideoId,
            itemId: item.id,
            title: plainTitle,
            channel: feedTitleText || (item.author?.trim() || null),
          })}
      >
        + TV Queue
      </button>
    {/if}

    {#if queueMode}
      {#if finishedRankTarget || !isFinished}
        <button
          type="button"
          class="btn btn-small"
          class:btn-primary={Boolean(finishedRankTarget)}
          class:btn-ghost={!finishedRankTarget}
          data-item-action={finishedRankTarget ? 'rank' : 'done'}
          data-queue-action={finishedRankTarget ? 'rank' : 'finish'}
          title={finishedRankTarget ? 'Rank now' : isVideo ? 'Mark watched' : 'Mark finished'}
          aria-disabled={busyTriage ? 'true' : undefined}
          onclick={() => {
            if (busyTriage) return;
            if (finishedRankTarget) {
              router.navigate(
                `/rank/${encodeURIComponent(finishedRankTarget.rankSlug)}?focus=${encodeURIComponent(finishedRankTarget.focusId)}`,
              );
            } else {
              void handleFinish();
            }
          }}
        >
          {finishedRankTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {plainTitle}</span>
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-ghost btn-danger-quiet"
        data-item-action="dismiss"
        data-queue-action="dismiss"
        title={finishedRankTarget ? 'Dismiss from list' : 'Dismiss from In Progress'}
        aria-label={`Dismiss ${plainTitle}`}
        disabled={busyTriage}
        onclick={() => {
          if (finishedRankTarget) {
            queueFinish?.onDismiss?.(item.id);
          } else {
            void handleDismiss();
          }
        }}
      >
        <Icons name="dismiss" />
      </button>
    {:else}
      {#if opensExternally}
        <a
          class="btn btn-small btn-ghost btn-quiet"
          href={readerHref}
          data-item-action="details"
          aria-label={`Details for ${plainTitle}`}
        >
          Details
        </a>
      {/if}

      {#if isDismissed}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          data-item-action="restore"
          title="Put back to Inbox"
          aria-label={`Put ${plainTitle} back to Inbox`}
          disabled={busyTriage}
          onclick={handleMarkNew}
        >
          <Icons name="restore" />
          <span>Inbox</span>
        </button>
      {:else if !isFinished && effectivePrimary === 'done'}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-quiet"
          data-item-action="done"
          title={isVideo ? 'Mark watched' : 'Mark finished'}
          disabled={busyTriage}
          onclick={handleFinish}
        >
          <span aria-hidden="true">✓</span> Done<span class="sr-only">: {plainTitle}</span>
        </button>
      {:else if !isFinished}
        {#if opensExternally}
          <button
            type="button"
            class="btn btn-small btn-ghost btn-quiet"
            data-item-action="done"
            title="Mark watched"
            disabled={busyTriage}
            onclick={handleFinish}
          >
            <span aria-hidden="true">✓</span> Done<span class="sr-only">: {plainTitle}</span>
          </button>
        {/if}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-quiet"
          data-item-action="dismiss"
          title="Dismiss from Inbox"
          aria-label={`Dismiss ${plainTitle}`}
          disabled={busyTriage}
          onclick={handleDismiss}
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
    --row-thumb-width: 9.5rem;
    position: relative;
    display: flex;
    align-items: stretch;
    gap: 0.75rem;
    padding: 0 0.5rem 0 0;
    border-bottom: 1px solid var(--rule-soft);
    border-radius: 2px;
    transition: background 120ms ease;
  }

  li.inbox-row:hover {
    background: color-mix(in srgb, var(--paper-deep) 55%, transparent);
  }

  li.inbox-row.is-compact {
    gap: 0.55rem;
    padding: 0 0.25rem;
  }

  li.inbox-row.is-compact:hover {
    background: transparent;
  }

  .inbox-content {
    flex: 1 1 0;
    min-width: 0;
    display: flex;
    align-items: flex-start;
    flex-wrap: wrap;
    gap: 0.45rem 0.65rem;
    padding-block: 0.72rem;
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

  @media (forced-colors: active) {
    li.inbox-row.is-selected {
      outline: 2px solid Highlight;
    }
  }

  .inbox-star-btn {
    flex-shrink: 0;
    font-size: 1rem;
    color: var(--ink-faint);
  }

  .inbox-body {
    flex: 1 1 14rem;
    min-width: 0;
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

  .badge-linked {
    color: var(--ink-soft);
    border-color: var(--control-border);
    background: var(--badge-bg);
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

  .inbox-controls {
    margin-left: auto;
  }

  @media (pointer: coarse) {
    .inbox-controls .btn {
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    li.inbox-row:not(.is-compact) {
      --row-thumb-width: 5.5rem;
      --row-thumb-placeholder-size: 1.5rem;
      display: grid;
      grid-template-columns: var(--row-thumb-width) minmax(0, 1fr);
      gap: 0 0.5rem;
      padding: 0 0.25rem 0 0;
    }
    li.inbox-row:not(.is-compact) .inbox-content {
      display: contents;
    }
    li.inbox-row:not(.is-compact) .inbox-body {
      padding-block: 0.6rem;
      min-width: 0;
    }
    li.inbox-row:not(.is-compact) .inbox-body.has-star {
      column-gap: 0.35rem;
    }
    li.inbox-row:not(.is-compact) .inbox-controls {
      grid-column: 1 / -1;
      margin-left: 0;
      padding: 0.35rem 0 0.55rem 0.25rem;
      border-top: 1px solid var(--rule-soft);
    }
    li.inbox-row.is-compact .inbox-controls {
      flex-basis: 100%;
      margin-left: 0;
    }
  }
</style>
