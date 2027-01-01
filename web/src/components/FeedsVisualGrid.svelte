<script lang="ts">
  import type { Feed } from '../lib/api/types';
  import { formatFeedStatsLabel, isActiveFinishedPodcast } from '../lib/utils/feedSort';
  import { extractDisplayHost, feedTypeLabel, formatRelativeAge } from '../lib/utils/format';
  import { feedInboxHref } from '../lib/utils/searchFeeds';
  import {
    formatUnreadBadgeCount,
    hasFeedCoverArt,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import VisualGridList from './VisualGridList.svelte';
  import VisualGridTile from './VisualGridTile.svelte';

  interface Props {
    feeds: Feed[];
    scopeKey?: string | null;
    showLabels: boolean;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    onGridLayout?: (layout: ObservedGridLayout) => void;
    feedFavicons?: Record<string, string[]>;
    highlightedFeedId?: string | null;
    displayLabel: (feed: Feed) => string;
    onOpenEdit: (feed: Feed, triggerEl: HTMLElement | null) => void;
  }

  let {
    feeds,
    scopeKey = null,
    showLabels,
    columns = null,
    tileDensity = 'regular',
    onGridLayout,
    feedFavicons = {},
    highlightedFeedId = null,
    displayLabel,
    onOpenEdit,
  }: Props = $props();

  function buildGalleryAriaLabel(feed: Feed, title: string, statsLabel: string | null): string {
    const parts: string[] = [title, feedTypeLabel(feed.feed_type)];
    if (feed.unread_count > 0) {
      parts.push(`${feed.unread_count} unread`);
    }
    if (!feed.is_active) {
      parts.push('Paused');
    } else {
      if (isActiveFinishedPodcast(feed)) {
        parts.push('Finished');
      }
      if (feed.last_error) {
        parts.push('Feed error');
      }
    }
    if (statsLabel) {
      parts.push(statsLabel);
    }
    return parts.join(' — ');
  }
</script>

<VisualGridList
  class="feeds-visual-grid"
  {showLabels}
  aspect="square"
  {columns}
  {tileDensity}
  {scopeKey}
  {onGridLayout}
  data-feeds-view="grid"
>
  {#each feeds as feed (feed.id)}
    {@const title = displayLabel(feed)}
    {@const href = feedInboxHref(feed)}
    {@const statsLabel = formatFeedStatsLabel(feed)}
    {@const latestAge = feed.latest_entry_at ? formatRelativeAge(feed.latest_entry_at) : ''}
    {@const host = extractDisplayHost(feed.url) ?? feed.url}
    {@const candidates = feedFavicons[feed.id] ?? []}
    {@const useCover = hasFeedCoverArt(feed)}
    {@const hasError = feed.is_active && Boolean(feed.last_error)}
    {@const isFinished = isActiveFinishedPodcast(feed)}
    {@const unreadPillText = formatUnreadBadgeCount(feed.unread_count)}

    {#snippet editButton(variant: 'grid' | 'gallery')}
      <button
        type="button"
        class={variant === 'gallery' ? 'art-overlay-btn' : 'btn btn-small btn-ghost btn-icon'}
        class:feed-tile-settings-btn={variant === 'grid'}
        class:feed-gallery-settings-btn={variant === 'gallery'}
        aria-label={`Edit ${title}`}
        aria-haspopup="dialog"
        title="Feed details & edit"
        onclick={(e) => onOpenEdit(feed, e.currentTarget)}
      >
        <Icons name="more_dots" size={14} />
      </button>
    {/snippet}

    {#snippet feedStatusDot()}
      <span
        class="feed-status-dot"
        class:is-error={hasError}
        class:is-paused-dot={!feed.is_active}
        aria-hidden="true"
      ></span>
    {/snippet}

    <VisualGridTile
      {showLabels}
      classPrefix="feed"
      titleClass="feed-tile-title"
      class={
        [
          !feed.is_active ? 'is-paused' : '',
          feed.id === highlightedFeedId ? 'is-just-subscribed' : '',
        ]
          .filter(Boolean)
          .join(' ') || undefined
      }
      {href}
      {title}
      galleryAriaLabel={!showLabels ? buildGalleryAriaLabel(feed, title, statsLabel) : undefined}
      data-feed-id={feed.id}
      artwork={{
        src: feed.thumbnail_url,
        forceFallback: !useCover,
        aspect: 'square',
        focalTop: feed.feed_type === 'youtube',
      }}
      artworkOverlay={showLabels && (hasError || !feed.is_active) ? feedStatusDot : undefined}
    >
      {#snippet artworkFallback()}
        {#if showLabels}
          <div class="feed-emblem-plate is-grid-plate" aria-hidden="true">
            <FeedFavicon {title} {candidates} size="xl" />
            <span class="feed-emblem-domain">{host}</span>
          </div>
        {:else}
          <div
            class="feed-emblem-plate is-gallery-plate"
            class:has-top-overlay={
              !feed.is_active || isFinished || Boolean(unreadPillText) || hasError
            }
            aria-hidden="true"
          >
            <span class="feed-emblem-kicker">{feedTypeLabel(feed.feed_type)}</span>
            <div class="feed-emblem-center">
              <FeedFavicon {title} {candidates} size="xl" />
              <span class="feed-emblem-title">{title}</span>
            </div>
            <span class="feed-emblem-domain">{host}</span>
          </div>
        {/if}
      {/snippet}

      {#snippet titleTrailing()}
        {@render editButton('grid')}
      {/snippet}

      {#snippet captionMeta()}
        <div class="feed-tile-meta">
          {#if feed.unread_count > 0}
            <span class="list-count-badge feed-tile-unread">{feed.unread_count} new</span>
          {/if}
          {#if !feed.is_active}
            <span class="badge badge-dismissed">Paused</span>
          {:else}
            {#if hasError}
              <span class="badge feed-tile-err-badge">Error</span>
            {/if}
            {#if isFinished}
              <span class="badge badge-finished">Finished</span>
            {:else if !hasError && feed.feed_type !== 'rss'}
              <span class="badge">{feedTypeLabel(feed.feed_type)}</span>
            {/if}
          {/if}
          {#if latestAge}
            <span class="text-ellipsis feed-tile-age">{latestAge}</span>
          {:else if statsLabel}
            <span class="text-ellipsis feed-tile-age">{statsLabel}</span>
          {/if}
        </div>
      {/snippet}

      {#snippet galleryExtra()}
        {#if !feed.is_active || isFinished || unreadPillText}
          <div class="feed-gallery-top-right" aria-hidden="true">
            {#if !feed.is_active}
              <span class="art-overlay-pill feed-gallery-paused">Paused</span>
            {:else if isFinished}
              <span class="art-overlay-pill feed-gallery-finished">Finished</span>
            {/if}
            {#if unreadPillText}
              <span class="art-overlay-pill feed-gallery-unread">
                {unreadPillText}
              </span>
            {/if}
          </div>
        {/if}

        {#if hasError}
          <span
            class="feed-status-dot feed-gallery-status-dot is-error"
            title={`Error: ${feed.last_error}`}
            aria-hidden="true"
          ></span>
        {/if}

        {@render editButton('gallery')}
      {/snippet}

      {#snippet scrimMeta()}
        <span>{feedTypeLabel(feed.feed_type)}</span>
        {#if !feed.is_active}
          <span>· Paused</span>
        {:else}
          {#if isFinished}
            <span>· Finished</span>
          {/if}
          {#if hasError}
            <span class="scrim-error-text">· Error</span>
          {/if}
        {/if}
        {#if statsLabel}
          <span>· {statsLabel}</span>
        {:else if latestAge}
          <span>· {latestAge}</span>
        {/if}
      {/snippet}
    </VisualGridTile>
  {/each}
</VisualGridList>

<style>
  @media (min-width: 601px) {
    :global(
      ul.visual-grid-list.feeds-visual-grid.is-grid:not(.has-custom-columns).is-aspect-square
    ) {
      grid-template-columns: repeat(auto-fill, minmax(9.75rem, 1fr));
    }
  }

  :global(.feed-tile.is-paused .art-frame) {
    border-style: dashed;
  }

  :global(.feed-tile.is-paused .art-img),
  :global(.feed-tile.is-paused .feed-favicon) {
    opacity: 0.58;
    filter: grayscale(0.45);
  }

  /* Asset-aware emblem plates for RSS, arXiv, and artwork-less feeds */
  .feed-emblem-plate {
    position: absolute;
    inset: 0;
    display: flex;
    flex-direction: column;
    align-items: center;
    background: var(--paper-deep);
    padding: 0.7rem;
    text-align: center;
    overflow: hidden;
  }

  .feed-emblem-plate.is-grid-plate {
    justify-content: center;
    gap: 0.5rem;
  }

  .feed-emblem-plate.is-gallery-plate {
    justify-content: space-between;
    gap: 0.35rem;
  }

  .feed-emblem-plate.is-gallery-plate.has-top-overlay {
    padding-top: 1.85rem;
  }

  .feed-emblem-kicker {
    font-family: var(--serif);
    font-size: 0.62rem;
    font-weight: 600;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-soft);
    flex-shrink: 0;
  }

  .feed-emblem-center {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 0.45rem;
    min-width: 0;
    max-width: 100%;
    margin-block: auto;
  }

  .feed-emblem-title {
    font-family: var(--display);
    font-size: 0.88rem;
    line-height: 1.22;
    color: var(--ink);
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
    overflow-wrap: break-word;
    max-width: 100%;
  }

  .feed-emblem-domain {
    font-family: var(--mono);
    font-size: 0.68rem;
    color: var(--ink-faint);
    max-width: 100%;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    flex-shrink: 0;
  }

  /* Grid card caption */
  :global(.visual-grid-caption.feed-caption) {
    gap: 0.18rem;
  }

  .feed-tile-settings-btn {
    padding: 0.12rem 0.28rem;
    min-width: 24px;
    min-height: 24px;
    flex-shrink: 0;
    color: var(--ink-soft);
    margin-top: -0.1rem;
  }

  .feed-tile-meta {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.18rem 0.3rem;
    min-width: 0;
    max-width: 100%;
    overflow: hidden;
    font-size: 0.75rem;
    color: var(--ink-faint);
  }

  .feed-tile-unread {
    padding: 0.04rem 0.34rem;
    font-size: 0.7rem;
    min-width: auto;
    flex-shrink: 0;
  }

  .feed-tile-err-badge {
    color: var(--status-danger);
    border-color: var(--status-danger);
    flex-shrink: 0;
  }

  /* Status indicator dot */
  .feed-status-dot {
    position: absolute;
    top: 0.42rem;
    left: 0.42rem;
    width: 0.58rem;
    height: 0.58rem;
    border-radius: 50%;
    border: 1.5px solid rgba(251, 247, 237, 0.9);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.45);
    z-index: 2;
    pointer-events: none;
  }

  .feed-status-dot.is-error {
    background: #d9413b;
  }

  .feed-status-dot.is-paused-dot {
    background: #a19684;
  }

  /* Gallery mode overlays */
  .feed-gallery-top-right {
    position: absolute;
    top: 0.35rem;
    right: 0.35rem;
    z-index: 3;
    display: inline-flex;
    align-items: center;
    gap: 0.22rem;
    max-width: calc(100% - 0.7rem);
    pointer-events: none;
  }

  .feed-gallery-paused {
    background: rgba(24, 20, 16, 0.96);
    color: #fbf7ed;
    border: 1px solid rgba(251, 247, 237, 0.24);
    font-family: var(--serif);
    text-transform: uppercase;
    letter-spacing: 0.06em;
    font-size: 0.62rem;
  }

  .feed-gallery-finished {
    background: rgba(16, 48, 46, 0.94);
    color: #d7f5f3;
    border: 1px solid rgba(92, 192, 189, 0.48);
    font-family: var(--serif);
    text-transform: uppercase;
    letter-spacing: 0.06em;
    font-size: 0.62rem;
  }

  .feed-gallery-settings-btn {
    position: absolute;
    top: 0.35rem;
    left: 0.35rem;
    z-index: 3;
    opacity: 0;
    pointer-events: none;
  }

  :global(.feed-gallery-surface:focus-within) .feed-gallery-settings-btn {
    opacity: 1;
    pointer-events: auto;
  }

  :global(.feed-gallery-surface:focus-within) .feed-gallery-status-dot {
    opacity: 0;
  }

  @media (hover: hover) {
    :global(.feed-gallery-surface:hover) .feed-gallery-settings-btn {
      opacity: 1;
      pointer-events: auto;
    }

    :global(.feed-gallery-surface:hover) .feed-gallery-status-dot {
      opacity: 0;
    }
  }

  .scrim-error-text {
    color: #f3a19e;
  }

  @media (pointer: coarse) {
    .feed-tile-settings-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    .feed-emblem-plate {
      padding: 0.5rem;
    }

    .feed-emblem-plate.is-gallery-plate {
      justify-content: center;
      padding-top: 1.45rem;
    }

    .feed-emblem-plate.is-gallery-plate.has-top-overlay {
      padding-top: 1.85rem;
    }

    .feed-emblem-kicker {
      display: none;
    }

    .feed-emblem-title {
      font-size: 0.8rem;
    }
  }

  :global(ul.feeds-visual-grid[data-tile-density='micro']) .feed-emblem-plate {
    padding: 0.25rem;
    justify-content: center;
    gap: 0.2rem;
  }

  :global(ul.feeds-visual-grid[data-tile-density='micro'])
    .feed-emblem-plate.is-gallery-plate.has-top-overlay {
    padding-top: 1.15rem;
  }

  :global(ul.feeds-visual-grid[data-tile-density='micro']) .feed-emblem-kicker,
  :global(ul.feeds-visual-grid[data-tile-density='micro']) .feed-emblem-domain {
    display: none;
  }

  :global(ul.feeds-visual-grid[data-tile-density='micro']) .feed-emblem-title {
    font-size: 0.68rem;
    line-height: 1.15;
    -webkit-line-clamp: 1;
    line-clamp: 1;
  }

  :global(ul.feeds-visual-grid[data-tile-density='micro'])
    .feed-emblem-plate
    :global(.feed-favicon) {
    width: 24px;
    height: 24px;
  }

  :global(ul.feeds-visual-grid[data-tile-density='micro'] .feed-gallery-surface:focus-within)
    .feed-gallery-top-right {
    opacity: 0;
  }

  @media (hover: hover) {
    :global(ul.feeds-visual-grid[data-tile-density='micro'] .feed-gallery-surface:hover)
      .feed-gallery-top-right {
      opacity: 0;
    }
  }

  :global(li.feed-tile.is-just-subscribed) {
    outline: 2px solid var(--status-success);
    outline-offset: 2px;
    border-radius: 2px;
  }
</style>
