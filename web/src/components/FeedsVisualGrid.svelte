<script lang="ts">
  import type { Feed } from '../lib/api/types';
  import { formatFeedStatsLabel } from '../lib/utils/feedSort';
  import { extractDisplayHost, feedTypeLabel, formatRelativeAge } from '../lib/utils/format';
  import { formatUnreadBadgeCount, hasFeedCoverArt } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';

  interface Props {
    feeds: Feed[];
    mode: 'grid' | 'gallery';
    feedFavicons?: Record<string, string[]>;
    displayLabel: (feed: Feed) => string;
    onOpenEdit: (feed: Feed, triggerEl: HTMLElement | null) => void;
  }

  let {
    feeds,
    mode,
    feedFavicons = {},
    displayLabel,
    onOpenEdit,
  }: Props = $props();

  function streamHref(feed: Feed): string {
    return `/?status=${feed.unread_count > 0 ? 'new' : 'all'}&feed=${encodeURIComponent(feed.id)}`;
  }

  function buildGalleryAriaLabel(
    feed: Feed,
    title: string,
    statsLabel: string | null,
  ): string {
    const parts: string[] = [title, feedTypeLabel(feed.feed_type)];
    if (feed.unread_count > 0) {
      parts.push(`${feed.unread_count} unread`);
    }
    if (!feed.is_active) {
      parts.push('Paused');
    } else if (feed.last_error) {
      parts.push('Feed error');
    }
    if (statsLabel) {
      parts.push(statsLabel);
    }
    return parts.join(' — ');
  }
</script>

<ul class={`feeds-visual-grid is-${mode}`} data-feeds-view={mode}>
  {#each feeds as feed (feed.id)}
    {@const title = displayLabel(feed)}
    {@const href = streamHref(feed)}
    {@const statsLabel = formatFeedStatsLabel(feed)}
    {@const latestAge = feed.latest_entry_at ? formatRelativeAge(feed.latest_entry_at) : ''}
    {@const host = extractDisplayHost(feed.url) ?? feed.url}
    {@const candidates = feedFavicons[feed.id] ?? []}
    {@const useCover = hasFeedCoverArt(feed)}
    {@const hasError = feed.is_active && Boolean(feed.last_error)}
    {@const unreadPillText = formatUnreadBadgeCount(feed.unread_count)}

    {#if mode === 'grid'}
      <li class="feed-tile visual-grid-tile is-grid" class:is-paused={!feed.is_active} data-feed-id={feed.id}>
        <a class="visual-grid-art-link" {href} tabindex="-1" aria-hidden="true">
          <ArtworkTileFrame
            src={feed.thumbnail_url}
            forceFallback={!useCover}
            mode="grid"
            aspect="square"
            focalTop={feed.feed_type === 'youtube'}
            {title}
          >
            {#snippet fallback()}
              <div class="feed-emblem-plate is-grid-plate" aria-hidden="true">
                <FeedFavicon {title} {candidates} size="xl" />
                <span class="feed-emblem-domain">{host}</span>
              </div>
            {/snippet}
            {#snippet overlay()}
              {#if hasError || !feed.is_active}
                <span
                  class="feed-status-dot"
                  class:is-error={hasError}
                  class:is-paused-dot={!feed.is_active}
                  aria-hidden="true"
                ></span>
              {/if}
            {/snippet}
          </ArtworkTileFrame>
        </a>

        <div class="feed-tile-caption">
          <div class="feed-tile-title-row">
            <a class="visual-grid-title feed-tile-title" {href}>{title}</a>
            <button
              type="button"
              class="btn btn-small btn-ghost btn-icon feed-tile-settings-btn"
              aria-label={`Edit ${title}`}
              aria-haspopup="dialog"
              title="Feed details & edit"
              onclick={(e) => onOpenEdit(feed, e.currentTarget as HTMLElement)}
            >
              <Icons name="more_dots" size={14} />
            </button>
          </div>

          <div class="feed-tile-meta">
            {#if feed.unread_count > 0}
              <span class="list-count-badge feed-tile-unread">{feed.unread_count} new</span>
            {/if}
            {#if !feed.is_active}
              <span class="badge badge-dismissed">Paused</span>
            {:else if hasError}
              <span class="badge feed-tile-err-badge">Error</span>
            {:else if feed.feed_type !== 'rss'}
              <span class="badge">{feedTypeLabel(feed.feed_type)}</span>
            {/if}
            {#if latestAge}
              <span class="feed-tile-age">{latestAge}</span>
            {:else if statsLabel}
              <span class="feed-tile-age">{statsLabel}</span>
            {/if}
          </div>
        </div>
      </li>
    {:else}
      <li class="feed-tile is-gallery" class:is-paused={!feed.is_active} data-feed-id={feed.id}>
        <div class="visual-gallery-surface feed-gallery-surface">
          <ArtworkTileFrame
            src={feed.thumbnail_url}
            forceFallback={!useCover}
            mode="gallery"
            aspect="square"
            focalTop={feed.feed_type === 'youtube'}
            {title}
          >
            {#snippet fallback()}
              <div class="feed-emblem-plate is-gallery-plate" aria-hidden="true">
                <span class="feed-emblem-kicker">{feedTypeLabel(feed.feed_type)}</span>
                <div class="feed-emblem-center">
                  <FeedFavicon {title} {candidates} size="xl" />
                  <span class="feed-emblem-title">{title}</span>
                </div>
                <span class="feed-emblem-domain">{host}</span>
              </div>
            {/snippet}
          </ArtworkTileFrame>

          <a
            class="visual-gallery-cover-link feed-gallery-cover-link"
            {href}
            aria-label={buildGalleryAriaLabel(feed, title, statsLabel)}
          >
            <span class="sr-only">{title}</span>
          </a>

          {#if !feed.is_active || unreadPillText}
            <div class="feed-gallery-top-right" aria-hidden="true">
              {#if !feed.is_active}
                <span class="art-overlay-pill feed-gallery-paused">Paused</span>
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

          <button
            type="button"
            class="art-overlay-btn feed-gallery-settings-btn"
            aria-label={`Edit ${title}`}
            aria-haspopup="dialog"
            title="Feed details & edit"
            onclick={(e) => onOpenEdit(feed, e.currentTarget as HTMLElement)}
          >
            <Icons name="more_dots" size={14} />
          </button>

          <div class="visual-gallery-scrim" aria-hidden="true">
            <span class="visual-scrim-title">{title}</span>
            <span class="visual-scrim-meta">
              <span>{feedTypeLabel(feed.feed_type)}</span>
              {#if !feed.is_active}
                <span>· Paused</span>
              {:else if hasError}
                <span class="scrim-error-text">· Error</span>
              {/if}
              {#if statsLabel}
                <span>· {statsLabel}</span>
              {:else if latestAge}
                <span>· {latestAge}</span>
              {/if}
            </span>
          </div>
        </div>
      </li>
    {/if}
  {/each}
</ul>

<style>
  ul.feeds-visual-grid {
    list-style: none;
    padding: 0;
    margin: 0;
    display: grid;
  }

  ul.feeds-visual-grid.is-grid {
    gap: 1.05rem 0.95rem;
    grid-template-columns: repeat(auto-fill, minmax(9.75rem, 1fr));
  }

  ul.feeds-visual-grid.is-gallery {
    gap: 3px;
    grid-template-columns: repeat(auto-fill, minmax(9.25rem, 1fr));
  }

  .feed-tile {
    min-width: 0;
  }

  .feed-tile.is-paused :global(.art-frame) {
    border-style: dashed;
  }

  .feed-tile.is-paused :global(.art-img),
  .feed-tile.is-paused :global(.feed-favicon) {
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
  .feed-tile-caption {
    display: flex;
    flex-direction: column;
    gap: 0.18rem;
    min-width: 0;
  }

  .feed-tile-title-row {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 0.25rem;
    min-width: 0;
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

  .feed-tile-age {
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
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

  .feed-gallery-settings-btn {
    position: absolute;
    top: 0.35rem;
    left: 0.35rem;
    z-index: 3;
    opacity: 0;
    pointer-events: none;
  }

  .feed-gallery-surface:focus-within .feed-gallery-settings-btn {
    opacity: 1;
    pointer-events: auto;
  }

  .feed-gallery-surface:focus-within .feed-gallery-status-dot {
    opacity: 0;
  }

  @media (hover: hover) {
    .feed-gallery-surface:hover .feed-gallery-settings-btn {
      opacity: 1;
      pointer-events: auto;
    }

    .feed-gallery-surface:hover .feed-gallery-status-dot {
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
    ul.feeds-visual-grid.is-grid {
      gap: 0.85rem 0.72rem;
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    ul.feeds-visual-grid.is-gallery {
      grid-template-columns: repeat(3, minmax(0, 1fr));
    }

    .feed-emblem-plate {
      padding: 0.5rem;
    }

    .feed-emblem-plate.is-gallery-plate {
      justify-content: center;
      padding-top: 1.45rem;
    }

    .feed-emblem-kicker {
      display: none;
    }

    .feed-emblem-title {
      font-size: 0.8rem;
    }
  }

  @media (max-width: 360px) {
    ul.feeds-visual-grid.is-gallery {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
