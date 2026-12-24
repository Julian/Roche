<script lang="ts">
  import type { FeedType, Item } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { formatRelativeAge } from '../lib/utils/format';
  import { createStreamItemController } from '../lib/utils/streamItem.svelte';
  import type { ArtworkAspect } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    item: Item;
    showLabels: boolean;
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
    showLabels,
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

  let dateLabel = $derived(formatRelativeAge(item.published_at ?? item.created_at));
  let sleeveKicker = $derived(
    [ctrl.feedTitleText, dateLabel].filter(Boolean).join(' · ') || 'Item',
  );
  let sleeveSubtitle = $derived.by(() => {
    const rawAuthor = item.author?.trim() ?? '';
    if (!rawAuthor) return '';
    if (ctrl.feedTitleText && rawAuthor.toLowerCase() === ctrl.feedTitleText.toLowerCase()) {
      return '';
    }
    return rawAuthor;
  });

  let galleryAriaLabel = $derived.by(() => {
    const parts: string[] = [ctrl.plainTitle];
    if (!singleFeedMode && ctrl.feedTitleText) parts.push(ctrl.feedTitleText);
    if (dateLabel) parts.push(dateLabel);
    if (ctrl.durationText) parts.push(ctrl.durationText);
    if (ctrl.linkedBadge) parts.push(ctrl.linkedBadge);
    if (ctrl.canCastYouTube && smartTube.activeDevice?.name) {
      parts.push(`casts to ${smartTube.activeDevice.name}`);
    } else if (ctrl.opensExternally) {
      parts.push('opens in new tab');
    }
    return parts.join(' — ');
  });
</script>

{#snippet itemActions(variant: 'grid' | 'gallery')}
  {@const btnClass =
    variant === 'gallery' ? 'art-overlay-btn' : 'btn btn-small btn-ghost btn-icon stream-act-btn'}
  {@const detailsClass =
    variant === 'gallery'
      ? 'art-overlay-btn'
      : 'btn btn-small btn-ghost btn-quiet stream-details-link'}
  {#if ctrl.hasAudio}
    <button
      type="button"
      class={btnClass}
      aria-label={ctrl.isPlayingThis ? `Pause ${ctrl.plainTitle}` : `Play ${ctrl.plainTitle}`}
      aria-pressed={ctrl.isPlayingThis}
      title={ctrl.isPlayingThis ? 'Pause' : 'Play'}
      onclick={ctrl.handlePlay}
    >
      <span aria-hidden="true">{ctrl.isPlayingThis ? '❚❚' : '▶'}</span>
    </button>
  {/if}
  <button
    type="button"
    class={btnClass}
    class:is-starred={ctrl.isFavorite}
    aria-label={ctrl.isFavorite ? `Unstar ${ctrl.plainTitle}` : `Star ${ctrl.plainTitle}`}
    aria-pressed={ctrl.isFavorite}
    disabled={ctrl.busyStar}
    onclick={ctrl.toggleStar}
  >
    {ctrl.isFavorite ? '★' : '☆'}
  </button>
  {#if item.feed_id}
    <button
      type="button"
      class={btnClass}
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
  {#if ctrl.canCastYouTube && ctrl.youtubeVideoId}
    <button
      type="button"
      class={btnClass}
      title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
      aria-label={`Queue ${ctrl.plainTitle} on TV`}
      onclick={ctrl.handleQueueOnTv}
    >
      <Icons name="tv" size={13} />
    </button>
  {/if}
  {#if ctrl.opensExternally || ctrl.canCastYouTube}
    <a
      class={detailsClass}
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
      class={btnClass}
      data-item-action="restore"
      title="Put back to Inbox"
      aria-label={`Put ${ctrl.plainTitle} back to Inbox`}
      disabled={ctrl.busyTriage}
      onclick={ctrl.handleMarkNew}
    >
      <Icons name="restore" size={14} />
    </button>
  {:else if !ctrl.isFinished && !item.feed_id}
    <button
      type="button"
      class={btnClass}
      data-item-action="done"
      title={ctrl.isVideo ? 'Mark watched' : 'Mark finished'}
      aria-label={ctrl.isVideo ? `Mark ${ctrl.plainTitle} watched` : `Mark ${ctrl.plainTitle} finished`}
      disabled={ctrl.busyTriage}
      onclick={ctrl.handleFinish}
    >
      <span aria-hidden="true">✓</span>
    </button>
  {:else if !ctrl.isFinished}
    {#if ctrl.isVideo}
      <button
        type="button"
        class={btnClass}
        data-item-action="done"
        title="Mark watched"
        aria-label={`Mark ${ctrl.plainTitle} watched`}
        disabled={ctrl.busyTriage}
        onclick={ctrl.handleFinish}
      >
        <span aria-hidden="true">✓</span>
      </button>
    {/if}
    <button
      type="button"
      class={btnClass}
      data-item-action="dismiss"
      title="Dismiss from Inbox"
      aria-label={`Dismiss ${ctrl.plainTitle}`}
      disabled={ctrl.busyTriage}
      onclick={ctrl.handleDismiss}
    >
      <Icons name="dismiss" size={14} />
    </button>
  {/if}
{/snippet}

{#if showLabels}
  <li
    class="stream-tile visual-grid-tile is-grid"
    class:is-selected={selected}
    class:is-finished={ctrl.isFinished}
    data-item-id={item.id}
  >
    <a
      class="visual-grid-art-link"
      href={ctrl.primaryHref}
      target={ctrl.opensExternally && !ctrl.canCastYouTube ? '_blank' : undefined}
      rel={ctrl.opensExternally ? 'noopener noreferrer' : undefined}
      tabindex="-1"
      aria-hidden="true"
      onclick={ctrl.handleVideoPrimaryClick}
    >
      <ArtworkTileFrame
        src={ctrl.tileArtworkUrl}
        fallbackSrc={ctrl.tileArtworkFallbackUrl}
        showLabels={true}
        {aspect}
        title={ctrl.plainTitle}
      >
        {#snippet overlay()}
          {#if ctrl.durationText}
            <span class="art-overlay-pill stream-duration-pill" aria-hidden="true">
              {ctrl.durationText}
            </span>
          {/if}
          {#if ctrl.hasInProgress}
            <div class="art-progress-track" aria-hidden="true">
              <div class="art-progress-fill" style:width={`${ctrl.progressPct}%`}></div>
            </div>
          {/if}
        {/snippet}
      </ArtworkTileFrame>
    </a>

    <div class="visual-grid-caption stream-caption">
      <a
        class="visual-grid-title stream-title-link"
        href={ctrl.primaryHref}
        target={ctrl.opensExternally && !ctrl.canCastYouTube ? '_blank' : undefined}
        rel={ctrl.opensExternally ? 'noopener noreferrer' : undefined}
        onclick={ctrl.handleVideoPrimaryClick}
      >
        <MathTitle html={ctrl.displayTitleHtml} text={ctrl.plainTitle} />
        {#if ctrl.canCastYouTube}
          <span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>
        {:else if ctrl.opensExternally}
          <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>
        {/if}
      </a>

      <div class="stream-meta-row">
        <div class="stream-meta-info">
          {#if !singleFeedMode && ctrl.feedTitleText && ctrl.feedLinkHref}
            <a class="stream-feed-link" href={ctrl.feedLinkHref}>
              <FeedFavicon title={ctrl.feedTitleText} candidates={faviconCandidates} size="sm" />
              <span class="stream-feed-name">{ctrl.feedTitleText}</span>
            </a>
          {/if}
          {#if dateLabel}
            <span class="stream-meta-part">{dateLabel}</span>
          {/if}
          {#if ctrl.remainingText}
            <span class="stream-meta-part">{ctrl.remainingText}</span>
          {:else if ctrl.hasInProgress}
            <span class="stream-meta-part">{ctrl.progressPct}%</span>
          {/if}
          {#if ctrl.isFinished}
            <span class="badge badge-finished">{ctrl.isVideo ? '✓ Watched' : '✓ Finished'}</span>
          {:else if ctrl.isDismissed}
            <span class="badge badge-dismissed">Dismissed</span>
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
    class:is-finished={ctrl.isFinished}
    data-item-id={item.id}
  >
    <div class="visual-gallery-surface stream-gallery-surface">
      <ArtworkTileFrame
        src={ctrl.tileArtworkUrl}
        fallbackSrc={ctrl.tileArtworkFallbackUrl}
        showLabels={false}
        {aspect}
        hasBottomOverlay={Boolean(ctrl.durationText)}
        title={ctrl.plainTitle}
        titleHtml={ctrl.displayTitleHtml}
        kicker={sleeveKicker}
        subtitle={sleeveSubtitle}
      >
        {#snippet overlay()}
          {#if ctrl.durationText}
            <span class="art-overlay-pill stream-gallery-duration" aria-hidden="true">
              {ctrl.durationText}
            </span>
          {/if}
          {#if ctrl.hasInProgress}
            <div class="art-progress-track" aria-hidden="true">
              <div class="art-progress-fill" style:width={`${ctrl.progressPct}%`}></div>
            </div>
          {/if}
        {/snippet}
      </ArtworkTileFrame>

      <a
        class="visual-gallery-cover-link stream-gallery-cover-link"
        href={ctrl.primaryHref}
        target={ctrl.opensExternally && !ctrl.canCastYouTube ? '_blank' : undefined}
        rel={ctrl.opensExternally ? 'noopener noreferrer' : undefined}
        aria-label={galleryAriaLabel}
        onclick={ctrl.handleVideoPrimaryClick}
      >
        <span class="sr-only">{ctrl.plainTitle}</span>
      </a>

      <div class="visual-gallery-actions stream-gallery-actions">
        {@render itemActions('gallery')}
      </div>

      <div class="visual-gallery-scrim stream-gallery-scrim" aria-hidden="true">
        <span class="visual-scrim-title">
          <MathTitle html={ctrl.displayTitleHtml} text={ctrl.plainTitle} />
          {#if ctrl.canCastYouTube}
            <span class="scrim-tv-mark"><Icons name="tv" size={13} /></span>
          {/if}
        </span>
        <span class="visual-scrim-meta">
          {#if !singleFeedMode && ctrl.feedTitleText}
            <span class="visual-scrim-sub">{ctrl.feedTitleText}</span>
          {/if}
          {#if dateLabel}
            <span>{#if !singleFeedMode && ctrl.feedTitleText}· {/if}{dateLabel}</span>
          {/if}
          {#if ctrl.durationText}
            <span>· {ctrl.durationText}</span>
          {/if}
          {#if ctrl.linkedBadge}
            <span>· {ctrl.linkedBadge}</span>
          {/if}
          {#if ctrl.isFinished}
            <span>· {ctrl.isVideo ? 'Watched' : 'Finished'}</span>
          {:else if ctrl.isDismissed}
            <span>· Dismissed</span>
          {:else if ctrl.remainingText}
            <span>· {ctrl.remainingText}</span>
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
    gap: 0.18rem;
  }

  .stream-title-link {
    font-size: 0.94rem;
  }

  :global(ul.visual-grid-list.is-grid[data-tile-density="compact"]) .stream-title-link {
    font-size: 0.82rem;
  }

  :global(ul.visual-grid-list.is-grid[data-tile-density="micro"]) .stream-title-link {
    font-size: 0.74rem;
  }

  :global(ul.visual-grid-list.is-grid[data-tile-density="micro"]) .stream-meta-info {
    font-size: 0.65rem;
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

  .stream-tile.is-gallery.is-selected .stream-gallery-scrim {
    opacity: 1;
  }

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
    .stream-gallery-surface:hover .stream-gallery-duration {
      opacity: 0;
      visibility: hidden;
    }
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
