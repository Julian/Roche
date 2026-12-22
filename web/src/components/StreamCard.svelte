<script lang="ts">
  import {
    IN_PROGRESS_MIN_PROGRESS,
    READER_AUTO_READ_THRESHOLD,
    type FeedType,
    type Item,
  } from '../lib/api/types';
  import { player } from '../lib/stores/player.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { isPlayableAudioItem } from '../lib/utils/audio';
  import {
    computeRemainingSeconds,
    formatClockDuration,
    formatDuration,
    formatRelativeAge,
    formatRemainingListeningTime,
    resolveItemAudioArtworkUrl,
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
  import type { ArtworkAspect } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    item: Item;
    mode: 'grid' | 'gallery';
    aspect: ArtworkAspect;
    singleFeedMode?: boolean;
    titleHtml?: string;
    titlePlain?: string;
    faviconCandidates?: readonly string[];
    feedThumbnailUrl?: string | null;
    feedType?: FeedType | null;
    returnTo?: string;
    selected?: boolean;
    onStarChanged?: (id: string, isFavorite: boolean) => void;
    onQueueChanged?: (id: string, inQueue: boolean) => void;
    onTriageRemoved?: (id: string, action?: 'dismiss' | 'restore' | 'finish') => void;
    onTriageRestored?: () => void;
  }

  let {
    item,
    mode,
    aspect,
    singleFeedMode = false,
    titleHtml,
    titlePlain,
    faviconCandidates = [],
    feedThumbnailUrl = null,
    feedType = null,
    returnTo = '/',
    selected = false,
    onStarChanged,
    onQueueChanged,
    onTriageRemoved,
    onTriageRestored,
  }: Props = $props();

  let busyStar = $state(false);
  let busyQueue = $state(false);
  let busyTriage = $state(false);
  let isFavorite = $derived(item.is_favorite);
  let inQueue = $derived(item.in_want_to_read);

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
  let linkedBadge = $derived(linkedFormatBadgeLabel(item, { hasAudio, isVideo }));
  let durationText = $derived(
    isVideo ? formatClockDuration(item.duration) : formatDuration(item.duration),
  );
  let isPlayingThis = $derived(player.isItemPlaying(item.id));
  let isDismissed = $derived(item.status === 'archived' && !item.is_finished);
  let isFinished = $derived(item.is_finished);
  let plainTitle = $derived(titlePlain ?? item.title);
  let feedTitleText = $derived(item.feed_title?.trim() ?? '');
  let effectiveFeedThumbnailUrl = $derived(item.feed_thumbnail_url || feedThumbnailUrl);
  // Only fall back to feed-level artwork for 1:1 podcast show art (avoid cropping square YouTube avatars into 16:9 frames).
  let tileArtworkFeedType = $derived<FeedType | null>(
    feedType === 'podcast' ? 'podcast' : null,
  );
  let artworkUrl = $derived(
    resolveItemAudioArtworkUrl(
      item.thumbnail_url,
      effectiveFeedThumbnailUrl,
      item.entry_kind,
      tileArtworkFeedType,
    ),
  );
  let dateLabel = $derived(formatRelativeAge(item.published_at ?? item.created_at));
  let feedLinkHref = $derived(
    item.feed_id
      ? item.status !== 'unread'
        ? `/?status=all&feed=${encodeURIComponent(item.feed_id)}`
        : `/?feed=${encodeURIComponent(item.feed_id)}`
      : null,
  );

  let hasProgressBar = $derived(
    !isFinished &&
      item.status !== 'archived' &&
      item.read_progress >= IN_PROGRESS_MIN_PROGRESS &&
      item.read_progress < READER_AUTO_READ_THRESHOLD,
  );
  let progressPct = $derived(hasProgressBar ? Math.round(item.read_progress * 100) : 0);
  let remainingText = $derived.by(() => {
    if (!hasProgressBar || !item.duration) return null;
    const rem = computeRemainingSeconds(item.duration, item.read_progress, item.is_finished);
    return formatRemainingListeningTime(rem);
  });

  let sleeveKicker = $derived(
    [feedTitleText, dateLabel].filter(Boolean).join(' · ') || 'Item',
  );
  let sleeveSubtitle = $derived.by(() => {
    const rawAuthor = item.author?.trim() ?? '';
    if (!rawAuthor) return '';
    if (feedTitleText && rawAuthor.toLowerCase() === feedTitleText.toLowerCase()) return '';
    return rawAuthor;
  });

  let queueBtnTitle = $derived(
    hasAudio
      ? inQueue
        ? 'In Want queue (click to remove)'
        : 'Add to Want queue (reading/media backlog)'
      : inQueue
        ? 'In Queue (click to remove)'
        : 'Add to Queue',
  );
  let queueBtnAriaLabel = $derived(
    hasAudio
      ? inQueue
        ? `Remove ${plainTitle} from Want queue`
        : `Add ${plainTitle} to Want queue`
      : inQueue
        ? `Remove ${plainTitle} from Queue`
        : `Add ${plainTitle} to Queue`,
  );

  let galleryAriaLabel = $derived.by(() => {
    const parts: string[] = [plainTitle];
    if (!singleFeedMode && feedTitleText) parts.push(feedTitleText);
    if (dateLabel) parts.push(dateLabel);
    if (durationText) parts.push(durationText);
    if (linkedBadge) parts.push(linkedBadge);
    if (canCastYouTube && smartTube.activeDevice?.name) {
      parts.push(`casts to ${smartTube.activeDevice.name}`);
    } else if (opensExternally) {
      parts.push('opens in new tab');
    }
    return parts.join(' — ');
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
      artworkUrl,
      progress: item.read_progress,
      durationSeconds: item.duration,
      isFinished,
      isArchived: item.status === 'archived',
      triggerEl: e.currentTarget as HTMLElement,
    });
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

{#snippet itemActions(variant: 'grid' | 'gallery')}
  {@const btnClass =
    variant === 'gallery' ? 'art-overlay-btn' : 'btn btn-small btn-ghost btn-icon stream-act-btn'}
  {@const detailsClass =
    variant === 'gallery'
      ? 'art-overlay-btn'
      : 'btn btn-small btn-ghost btn-quiet stream-details-link'}
  {#if hasAudio}
    <button
      type="button"
      class={btnClass}
      aria-label={isPlayingThis ? `Pause ${plainTitle}` : `Play ${plainTitle}`}
      aria-pressed={isPlayingThis}
      title={isPlayingThis ? 'Pause' : 'Play'}
      onclick={handlePlay}
    >
      <span aria-hidden="true">{isPlayingThis ? '❚❚' : '▶'}</span>
    </button>
  {/if}
  <button
    type="button"
    class={btnClass}
    class:is-starred={isFavorite}
    aria-label={isFavorite ? `Unstar ${plainTitle}` : `Star ${plainTitle}`}
    aria-pressed={isFavorite}
    disabled={busyStar}
    onclick={toggleStar}
  >
    {isFavorite ? '★' : '☆'}
  </button>
  {#if item.feed_id}
    <button
      type="button"
      class={btnClass}
      class:is-in-queue={inQueue}
      data-item-action="queue"
      title={queueBtnTitle}
      aria-label={queueBtnAriaLabel}
      aria-pressed={inQueue}
      disabled={busyQueue}
      onclick={toggleQueue}
    >
      <span aria-hidden="true">{inQueue ? '✓' : '+'}</span>
    </button>
  {/if}
  {#if canCastYouTube && youtubeVideoId}
    <button
      type="button"
      class={btnClass}
      title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
      aria-label={`Queue ${plainTitle} on TV`}
      onclick={() =>
        void smartTube.queueVideo({
          videoId: youtubeVideoId,
          itemId: item.id,
          title: plainTitle,
          channel: feedTitleText || (item.author?.trim() || null),
        })}
    >
      <Icons name="tv" size={13} />
    </button>
  {/if}
  {#if opensExternally}
    <a
      class={detailsClass}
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
      class={btnClass}
      data-item-action="restore"
      title="Put back to Inbox"
      aria-label={`Put ${plainTitle} back to Inbox`}
      disabled={busyTriage}
      onclick={handleMarkNew}
    >
      <Icons name="restore" size={14} />
    </button>
  {:else if !isFinished && !item.feed_id}
    <button
      type="button"
      class={btnClass}
      data-item-action="done"
      title={isVideo ? 'Mark watched' : 'Mark finished'}
      aria-label={isVideo ? `Mark ${plainTitle} watched` : `Mark ${plainTitle} finished`}
      disabled={busyTriage}
      onclick={handleFinish}
    >
      <span aria-hidden="true">✓</span>
    </button>
  {:else if !isFinished}
    {#if opensExternally}
      <button
        type="button"
        class={btnClass}
        data-item-action="done"
        title="Mark watched"
        aria-label={`Mark ${plainTitle} watched`}
        disabled={busyTriage}
        onclick={handleFinish}
      >
        <span aria-hidden="true">✓</span>
      </button>
    {/if}
    <button
      type="button"
      class={btnClass}
      data-item-action="dismiss"
      title="Dismiss from Inbox"
      aria-label={`Dismiss ${plainTitle}`}
      disabled={busyTriage}
      onclick={handleDismiss}
    >
      <Icons name="dismiss" size={14} />
    </button>
  {/if}
{/snippet}

{#if mode === 'grid'}
  <li
    class="stream-tile visual-grid-tile is-grid"
    class:is-selected={selected}
    class:is-finished={isFinished}
    data-item-id={item.id}
  >
    <a
      class="visual-grid-art-link"
      href={primaryHref}
      target={opensExternally && !canCastYouTube ? '_blank' : undefined}
      rel={opensExternally ? 'noopener noreferrer' : undefined}
      tabindex="-1"
      aria-hidden="true"
      onclick={handleVideoPrimaryClick}
    >
      <ArtworkTileFrame
        src={artworkUrl}
        mode="grid"
        {aspect}
        title={plainTitle}
      >
        {#snippet overlay()}
          {#if durationText}
            <span class="art-overlay-pill stream-duration-pill" aria-hidden="true">
              {durationText}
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

    <div class="stream-caption">
      <a
        class="visual-grid-title stream-title-link"
        href={primaryHref}
        target={opensExternally && !canCastYouTube ? '_blank' : undefined}
        rel={opensExternally ? 'noopener noreferrer' : undefined}
        onclick={handleVideoPrimaryClick}
      >
        <MathTitle html={titleHtml} text={plainTitle} />
        {#if canCastYouTube}
          <span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>
        {:else if opensExternally}
          <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>
        {/if}
      </a>

      <div class="stream-meta-row">
        <div class="stream-meta-info">
          {#if !singleFeedMode && feedTitleText && feedLinkHref}
            <a class="stream-feed-link" href={feedLinkHref}>
              <FeedFavicon title={feedTitleText} candidates={faviconCandidates} size="sm" />
              <span class="stream-feed-name">{feedTitleText}</span>
            </a>
          {/if}
          {#if dateLabel}
            <span class="stream-meta-part">{dateLabel}</span>
          {/if}
          {#if remainingText}
            <span class="stream-meta-part">{remainingText}</span>
          {:else if hasProgressBar}
            <span class="stream-meta-part">{progressPct}%</span>
          {/if}
          {#if isFinished}
            <span class="badge badge-finished">{isVideo ? '✓ Watched' : '✓ Finished'}</span>
          {:else if isDismissed}
            <span class="badge badge-dismissed">Dismissed</span>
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

        <div class="stream-card-actions">
          {@render itemActions('grid')}
        </div>
      </div>
    </div>
  </li>
{:else}
  <li
    class="stream-tile is-gallery"
    class:is-selected={selected}
    class:is-finished={isFinished}
    data-item-id={item.id}
  >
    <div class="visual-gallery-surface stream-gallery-surface">
      <ArtworkTileFrame
        src={artworkUrl}
        mode="gallery"
        {aspect}
        hasBottomOverlay={Boolean(durationText)}
        title={plainTitle}
        {titleHtml}
        kicker={sleeveKicker}
        subtitle={sleeveSubtitle}
      >
        {#snippet overlay()}
          {#if durationText}
            <span class="art-overlay-pill stream-gallery-duration" aria-hidden="true">
              {durationText}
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
        class="visual-gallery-cover-link stream-gallery-cover-link"
        href={primaryHref}
        target={opensExternally && !canCastYouTube ? '_blank' : undefined}
        rel={opensExternally ? 'noopener noreferrer' : undefined}
        aria-label={galleryAriaLabel}
        onclick={handleVideoPrimaryClick}
      >
        <span class="sr-only">{plainTitle}</span>
      </a>

      <div class="stream-gallery-actions">
        {@render itemActions('gallery')}
      </div>

      <div class="visual-gallery-scrim stream-gallery-scrim" aria-hidden="true">
        <span class="visual-scrim-title">
          <MathTitle html={titleHtml} text={plainTitle} />
          {#if canCastYouTube}
            <span class="scrim-tv-mark"><Icons name="tv" size={13} /></span>
          {/if}
        </span>
        <span class="visual-scrim-meta">
          {#if !singleFeedMode && feedTitleText}
            <span class="stream-scrim-part">{feedTitleText}</span>
          {/if}
          {#if dateLabel}
            <span>{#if !singleFeedMode && feedTitleText}· {/if}{dateLabel}</span>
          {/if}
          {#if durationText}
            <span>· {durationText}</span>
          {/if}
          {#if linkedBadge}
            <span>· {linkedBadge}</span>
          {/if}
          {#if isFinished}
            <span>· {isVideo ? 'Watched' : 'Finished'}</span>
          {:else if isDismissed}
            <span>· Dismissed</span>
          {:else if remainingText}
            <span>· {remainingText}</span>
          {/if}
        </span>
      </div>
    </div>
  </li>
{/if}

<style>
  .stream-tile {
    min-width: 0;
  }

  .stream-tile.is-grid.is-selected :global(.art-mode-grid) {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }

  .stream-duration-pill,
  .stream-gallery-duration {
    position: absolute;
    right: 0.35rem;
    bottom: 0.4rem;
    z-index: 2;
    pointer-events: none;
  }

  .stream-caption {
    display: flex;
    flex-direction: column;
    gap: 0.18rem;
    min-width: 0;
  }

  .stream-title-link {
    font-size: 0.94rem;
  }

  .stream-tile.is-finished .stream-title-link {
    color: var(--ink-soft);
  }

  .stream-meta-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.3rem 0.45rem;
    flex-wrap: wrap;
    min-width: 0;
  }

  .stream-meta-info {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.2rem 0.4rem;
    min-width: 0;
    font-size: 0.76rem;
    line-height: 1.3;
    color: var(--ink-faint);
  }

  .stream-feed-link {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    gap: 0.28rem;
    min-width: 0;
    max-width: 100%;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .stream-feed-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .stream-feed-name {
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .stream-meta-part {
    white-space: nowrap;
  }

  .badge-linked {
    color: var(--ink-soft);
    border-color: var(--control-border);
    background: var(--badge-bg);
  }

  .stream-card-actions {
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    max-width: 100%;
    gap: 0.12rem;
    flex-shrink: 0;
  }

  .stream-act-btn {
    padding: 0.14rem 0.3rem;
    min-width: 24px;
    min-height: 24px;
    color: var(--ink-soft);
  }

  .stream-details-link {
    padding: 0.12rem 0.36rem;
    min-height: 24px;
    font-size: 0.72rem;
  }

  /* Gallery tile */
  .stream-tile.is-gallery.is-selected {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
    position: relative;
    z-index: 2;
  }

  .stream-gallery-actions {
    position: absolute;
    top: 0.35rem;
    right: 0.35rem;
    z-index: 3;
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 0.22rem;
    max-width: calc(100% - 0.7rem);
    opacity: 0;
    pointer-events: none;
    transition: opacity 140ms ease;
  }

  .stream-tile.is-gallery.is-selected .stream-gallery-scrim {
    opacity: 1;
  }

  .stream-gallery-surface:focus-within .stream-gallery-actions,
  .stream-tile.is-gallery.is-selected .stream-gallery-actions {
    opacity: 1;
    pointer-events: auto;
  }

  .stream-gallery-surface:focus-within .stream-gallery-duration,
  .stream-tile.is-gallery.is-selected .stream-gallery-duration {
    opacity: 0;
    visibility: hidden;
  }

  @media (hover: hover) {
    .stream-gallery-surface:hover .stream-gallery-actions {
      opacity: 1;
      pointer-events: auto;
    }

    .stream-gallery-surface:hover .stream-gallery-duration {
      opacity: 0;
      visibility: hidden;
    }
  }

  .stream-scrim-part {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .scrim-tv-mark {
    display: inline-flex;
    align-items: center;
    vertical-align: -0.1em;
    margin-left: 0.28em;
    color: #e57068;
  }

  @media (forced-colors: active) {
    .stream-tile.is-grid.is-selected :global(.art-mode-grid),
    .stream-tile.is-gallery.is-selected {
      outline: 2px solid Highlight;
    }
  }

  @media (pointer: coarse) {
    .stream-act-btn {
      min-width: 44px;
      min-height: 44px;
    }
    .stream-details-link {
      min-height: 44px;
    }
  }
</style>
