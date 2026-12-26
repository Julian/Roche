<script lang="ts">
  import {
    IN_PROGRESS_MIN_PROGRESS,
    READER_AUTO_READ_THRESHOLD,
    type BoardItemView,
  } from '../../lib/api/types';
  import { smartTube } from '../../lib/cast/smarttube.svelte';
  import { boardPreviews } from '../../lib/stores/boardPreviews.svelte';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import {
    formatCommentsLabel,
    formatRelativeAge,
    safeHttpHref,
  } from '../../lib/utils/format';
  import { isUnmodifiedPrimaryClick } from '../../lib/utils/video';
  import {
    observeGridColumns,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../../lib/utils/viewMode';
  import ArtworkTileFrame from '../ArtworkTileFrame.svelte';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';
  import TvCastMark from '../TvCastMark.svelte';

  interface Props {
    items: BoardItemView[];
    boardId: string;
    scopeKey?: string | null;
    showLabels: boolean;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    onGridLayout?: (layout: ObservedGridLayout) => void;
    storyTitlePlain?: Record<string, string>;
    storyFavicons?: Record<string, string[]>;
    storyReaderHref: (story: BoardItemView, boardId: string) => string;
    filterView: 'active' | 'dismissed';
    liveIds: ReadonlySet<string>;
    selectedIdx: number;
    busyStoryIds: ReadonlySet<string>;
    onOpenStory: (story: BoardItemView, opts?: { wasCast?: boolean }) => void;
    onStar: (story: BoardItemView) => void | Promise<void>;
    onQueue: (story: BoardItemView) => void | Promise<void>;
    onDismiss: (story: BoardItemView) => void | Promise<void>;
    onRestore: (story: BoardItemView) => void | Promise<void>;
  }

  let {
    items,
    boardId,
    scopeKey = null,
    showLabels,
    columns = null,
    tileDensity = 'regular',
    onGridLayout,
    storyTitlePlain = {},
    storyFavicons = {},
    storyReaderHref,
    filterView,
    liveIds,
    selectedIdx,
    busyStoryIds,
    onOpenStory,
    onStar,
    onQueue,
    onDismiss,
    onRestore,
  }: Props = $props();

  let layoutClass = $derived(showLabels ? 'is-grid' : 'is-gallery');

  function handleStoryPrimaryClick(
    e: MouseEvent,
    story: BoardItemView,
    onclick: ((ev: MouseEvent) => void) | undefined,
  ): void {
    if (!isUnmodifiedPrimaryClick(e)) return;
    onclick?.(e);
    onOpenStory(story, { wasCast: e.defaultPrevented });
  }
</script>

{#snippet storyActions(
  story: BoardItemView,
  displayTitle: string,
  discHref: string | null,
  readerHref: string,
  canCastTv: boolean,
  busy: boolean,
  variant: 'grid' | 'gallery',
)}
  {@const btnClass =
    variant === 'gallery' ? 'art-overlay-btn' : 'btn btn-small btn-ghost btn-icon board-act-btn'}
  {#if canCastTv}
    <a
      class={variant === 'gallery' ? 'art-overlay-btn' : 'btn btn-small btn-ghost board-details-btn'}
      href={readerHref}
      aria-label={`Details for ${displayTitle}`}
      onclick={(e) => {
        if (isUnmodifiedPrimaryClick(e)) onOpenStory(story);
      }}
    >
      Details
    </a>
  {/if}
  <button
    type="button"
    class={btnClass}
    class:is-starred={story.is_favorite}
    aria-label={story.is_favorite ? `Unstar ${displayTitle}` : `Star ${displayTitle}`}
    aria-pressed={story.is_favorite}
    disabled={busy}
    onclick={() => void onStar(story)}
  >
    {story.is_favorite ? '★' : '☆'}
  </button>
  <button
    type="button"
    class={btnClass}
    class:is-in-queue={story.in_want_to_read}
    data-board-action={story.in_want_to_read ? 'unqueue' : 'board-queue'}
    title={story.in_want_to_read ? 'In Queue (click to remove)' : 'Add to Queue'}
    aria-label={story.in_want_to_read
      ? `Remove ${displayTitle} from Queue`
      : `Add ${displayTitle} to Queue`}
    aria-pressed={story.in_want_to_read}
    disabled={busy}
    onclick={() => void onQueue(story)}
  >
    <span aria-hidden="true">{story.in_want_to_read ? '✓' : '+'}</span>
  </button>
  {#if variant === 'gallery' && discHref}
    <a
      class={btnClass}
      href={discHref}
      target="_blank"
      rel="noopener noreferrer"
      title={formatCommentsLabel(story.comment_count)}
      aria-label={`Open discussion for ${displayTitle} (${formatCommentsLabel(story.comment_count)})`}
    >
      {story.comment_count ?? '↗'}
    </a>
  {/if}
  {#if filterView === 'dismissed'}
    <button
      type="button"
      class={btnClass}
      data-board-action="board-restore"
      title="Restore story"
      aria-label={`Restore ${displayTitle}`}
      disabled={busy}
      onclick={() => void onRestore(story)}
    >
      <Icons name="restore" size={14} />
    </button>
  {:else}
    <button
      type="button"
      class={btnClass}
      data-board-action="board-dismiss"
      title="Dismiss story"
      aria-label={`Dismiss ${displayTitle}`}
      disabled={busy}
      onclick={() => void onDismiss(story)}
    >
      <Icons name="dismiss" size={14} />
    </button>
  {/if}
{/snippet}

<ul
  id="roche-board-list"
  class={`visual-grid-list boards-visual-grid ${layoutClass} is-aspect-landscape`}
  class:has-custom-columns={columns !== null}
  style={columns !== null ? `--grid-columns: ${columns}` : undefined}
  data-boards-view="grid"
  data-grid-labels={showLabels ? 'on' : 'off'}
  data-grid-columns={columns ?? undefined}
  data-tile-density={tileDensity}
  use:observeGridColumns={{
    onLayout: onGridLayout,
    key: `${scopeKey ?? ''}:${showLabels}:${columns ?? 'auto'}`,
  }}
>
  {#each items as story, idx (story.external_id)}
    {@const plainTitle = storyTitlePlain[story.external_id] ?? story.title}
    {@const favicons = storyFavicons[story.external_id] ?? []}
    {@const baseThumb = boardPreviews.resolve(story.url, story.thumbnail_url)}
    {@const da = dearrow.resolve({
      url: story.url,
      originalTitle: plainTitle,
      originalThumbnailUrl: baseThumb,
      titleHtml: story.title_html,
    })}
    {@const displayTitle = da.title}
    {@const readerHref = storyReaderHref(story, boardId)}
    {@const discHref = safeHttpHref(story.discussion_url)}
    {@const linkedFeedLabel = story.linked_feed_title?.trim() ?? ''}
    {@const tvLink = smartTube.resolveLink({
      url: story.url,
      itemId: story.linked_entry_id ?? null,
      title: plainTitle,
      channel: linkedFeedLabel || story.author?.trim() || story.domain || null,
      readProgress: story.linked_read_progress ?? undefined,
      preferServerResume: Boolean(story.linked_entry_id),
    })}
    {@const canCastTv = tvLink.canCast}
    {@const isInFeed = Boolean(story.linked_feed_id)}
    {@const isLive = liveIds.has(story.external_id)}
    {@const isSelected = idx === selectedIdx}
    {@const busy = busyStoryIds.has(story.external_id)}
    {@const storyProgress = story.linked_read_progress ?? 0}
    {@const showProgress =
      !story.is_finished &&
      storyProgress >= IN_PROGRESS_MIN_PROGRESS &&
      storyProgress < READER_AUTO_READ_THRESHOLD}
    {@const progressPct = showProgress ? Math.round(storyProgress * 100) : 0}
    {@const ageText = story.published_at ? formatRelativeAge(story.published_at) : ''}
    {@const sourceLabel = linkedFeedLabel || story.domain || 'Hacker News'}
    {@const metaParts = [
      story.score !== null ? `${story.score} pts` : null,
      story.comment_count !== null ? formatCommentsLabel(story.comment_count) : null,
      ageText || null,
    ].filter(Boolean)}
    {@const sleeveSubtitle = metaParts.join(' · ')}
    {@const galleryAriaLabel = [
      `#${story.rank}`,
      displayTitle,
      sourceLabel,
      sleeveSubtitle || null,
      canCastTv ? `casts to ${smartTube.activeDeviceLabel}` : null,
    ]
      .filter(Boolean)
      .join(' — ')}

    {#if showLabels}
      <li
        class="board-tile visual-grid-tile is-grid"
        class:board-seen={Boolean(story.seen_at)}
        class:board-in-feed={isInFeed}
        class:is-kbd-selected={isSelected}
        data-external-id={story.external_id}
        data-live-row={isLive ? '1' : undefined}
        data-in-feed={isInFeed ? '1' : undefined}
      >
        <a
          class="visual-grid-art-link"
          href={readerHref}
          tabindex="-1"
          aria-hidden="true"
          onclick={(e) => handleStoryPrimaryClick(e, story, tvLink.onclick)}
        >
          <ArtworkTileFrame
            src={da.thumbnailUrl}
            fallbackSrc={da.fallbackThumbnailUrl}
            showLabels={true}
            aspect="landscape"
            title={displayTitle}
          >
            {#snippet fallback()}
              <div class="board-typographic-plate" aria-hidden="true">
                <div class="board-plate-source">
                  {#if favicons.length > 0}
                    <FeedFavicon title={sourceLabel} candidates={favicons} size="md" />
                  {/if}
                  <span class="board-plate-domain">{sourceLabel}</span>
                </div>
                <span class="board-plate-title">
                  <MathTitle html={da.titleHtml} text={displayTitle} />
                </span>
              </div>
            {/snippet}
            {#snippet overlay()}
              <span class="art-overlay-pill board-rank-pill" aria-hidden="true">
                #{story.rank}
              </span>
              {#if showProgress}
                <div class="art-progress-track" aria-hidden="true">
                  <div class="art-progress-fill" style:width={`${progressPct}%`}></div>
                </div>
              {/if}
            {/snippet}
          </ArtworkTileFrame>
        </a>

        <div class="visual-grid-caption board-tile-caption">
          <a
            class="visual-grid-title board-tile-title"
            href={readerHref}
            onclick={(e) => handleStoryPrimaryClick(e, story, tvLink.onclick)}
          >
            <MathTitle html={da.titleHtml} text={displayTitle} />{#if canCastTv}<TvCastMark
                deviceName={tvLink.deviceName}
              />{/if}
          </a>

          <div class="board-tile-meta-row">
            <div class="board-tile-meta-info">
              {#if story.linked_feed_id}
                <a
                  class="board-tile-feed-link"
                  href={`/?status=all&feed=${encodeURIComponent(story.linked_feed_id)}`}
                  title={`In your subscribed feed: ${linkedFeedLabel || 'Subscribed feed'}`}
                >
                  <FeedFavicon
                    title={linkedFeedLabel || story.domain || 'Feed'}
                    candidates={favicons}
                    size="sm"
                  />
                  <span class="board-tile-domain-text">{linkedFeedLabel || 'In Feed'}</span>
                </a>
              {:else if story.domain}
                <span class="board-tile-domain">
                  {#if favicons.length > 0}
                    <FeedFavicon title={story.domain} candidates={favicons} size="sm" />
                  {/if}
                  <span class="board-tile-domain-text">{story.domain}</span>
                </span>
              {/if}
              {#if story.score !== null}
                <span class="board-tile-points">{story.score} pts</span>
              {/if}
              {#if discHref}
                <a
                  class="board-tile-comments"
                  href={discHref}
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  {formatCommentsLabel(story.comment_count)}
                </a>
              {/if}
              {#if ageText}
                <span class="board-tile-age">{ageText}</span>
              {/if}
              {#if story.is_finished}
                <span class="badge badge-finished">✓ Finished</span>
              {/if}
            </div>

            <div class="board-tile-actions">
              {@render storyActions(story, displayTitle, discHref, readerHref, canCastTv, busy, 'grid')}
            </div>
          </div>
        </div>
      </li>
    {:else}
      <li
        class="board-tile is-gallery"
        class:board-seen={Boolean(story.seen_at)}
        class:board-in-feed={isInFeed}
        class:is-kbd-selected={isSelected}
        data-external-id={story.external_id}
        data-live-row={isLive ? '1' : undefined}
        data-in-feed={isInFeed ? '1' : undefined}
      >
        <div class="visual-gallery-surface board-gallery-surface">
          <ArtworkTileFrame
            src={da.thumbnailUrl}
            fallbackSrc={da.fallbackThumbnailUrl}
            showLabels={false}
            aspect="landscape"
            hasTopOverlay={true}
            title={displayTitle}
            titleHtml={da.titleHtml}
            kicker={`#${story.rank} · ${sourceLabel}`}
            subtitle={sleeveSubtitle}
          >
            {#snippet overlay()}
              <span class="art-overlay-pill board-rank-pill" aria-hidden="true">
                #{story.rank}
              </span>
              {#if showProgress}
                <div class="art-progress-track" aria-hidden="true">
                  <div class="art-progress-fill" style:width={`${progressPct}%`}></div>
                </div>
              {/if}
            {/snippet}
          </ArtworkTileFrame>

          <a
            class="visual-gallery-cover-link"
            href={readerHref}
            aria-label={galleryAriaLabel}
            onclick={(e) => handleStoryPrimaryClick(e, story, tvLink.onclick)}
          >
            <span class="sr-only">{displayTitle}</span>
          </a>

          <div class="visual-gallery-actions board-gallery-actions">
            {@render storyActions(story, displayTitle, discHref, readerHref, canCastTv, busy, 'gallery')}
          </div>

          <div class="visual-gallery-scrim board-gallery-scrim" aria-hidden="true">
            <span class="visual-scrim-title">
              <MathTitle html={da.titleHtml} text={displayTitle} />{#if canCastTv}<TvCastMark
                  variant="scrim"
                />{/if}
            </span>
            <span class="visual-scrim-meta">
              <span class="visual-scrim-sub">{sourceLabel}</span>
              {#if sleeveSubtitle}
                <span>· {sleeveSubtitle}</span>
              {/if}
            </span>
          </div>
        </div>
      </li>
    {/if}
  {/each}
</ul>

<style>
  ul.boards-visual-grid {
    margin-top: 0.75rem;
  }

  @media (min-width: 601px) {
    ul.boards-visual-grid.is-grid:not(.has-custom-columns).is-aspect-landscape {
      grid-template-columns: repeat(auto-fill, minmax(14.5rem, 1fr));
    }
  }

  .board-tile {
    min-width: 0;
  }

  .board-tile.is-grid.is-kbd-selected :global(.art-mode-grid),
  .board-tile.is-gallery.is-kbd-selected {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
    position: relative;
    z-index: 2;
  }

  .board-tile.board-in-feed.is-grid :global(.art-mode-grid) {
    border-color: color-mix(in srgb, var(--accent) 45%, var(--rule));
  }

  .board-tile.board-seen .board-tile-title {
    color: var(--ink-soft);
  }

  .board-rank-pill {
    position: absolute;
    left: 0.35rem;
    top: 0.35rem;
    z-index: 2;
    pointer-events: none;
  }

  .board-typographic-plate {
    position: absolute;
    inset: 0;
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    gap: 0.45rem;
    padding: 2rem 0.8rem 0.75rem;
    background: var(--paper-deep);
    color: var(--ink);
    overflow: hidden;
  }

  .board-plate-source {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    min-width: 0;
  }

  .board-plate-domain {
    font-family: var(--mono);
    font-size: 0.72rem;
    color: var(--ink-soft);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .board-plate-title {
    font-family: var(--display);
    font-size: 0.94rem;
    line-height: 1.26;
    color: var(--ink);
    display: -webkit-box;
    -webkit-line-clamp: 3;
    line-clamp: 3;
    -webkit-box-orient: vertical;
    overflow: hidden;
    overflow-wrap: break-word;
  }

  .board-tile-caption {
    gap: 0.2rem;
  }

  .board-tile-title {
    font-size: 0.94rem;
  }

  .board-tile-meta-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.3rem 0.45rem;
    flex-wrap: wrap;
    min-width: 0;
  }

  .board-tile-meta-info {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.2rem 0.42rem;
    min-width: 0;
    font-size: 0.76rem;
    line-height: 1.3;
    color: var(--ink-faint);
  }

  .board-tile-feed-link,
  .board-tile-domain {
    display: inline-flex;
    align-items: center;
    gap: 0.28rem;
    min-width: 0;
    max-width: 100%;
    color: var(--ink-soft);
  }

  .board-tile-feed-link {
    min-height: 24px;
    text-decoration: none;
    font-weight: 600;
  }

  .board-tile-feed-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .board-tile-domain-text {
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .board-tile-points {
    color: var(--ink-soft);
    font-weight: 600;
    font-variant-numeric: lining-nums tabular-nums;
    white-space: nowrap;
  }

  .board-tile-comments {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    color: var(--link);
    font-weight: 600;
    text-decoration: none;
    white-space: nowrap;
  }

  .board-tile-comments:hover {
    color: var(--link-hover);
    text-decoration: underline;
  }

  .board-tile-age {
    white-space: nowrap;
  }

  .board-tile-actions {
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.12rem;
    flex-shrink: 0;
  }

  .board-act-btn {
    padding: 0.14rem 0.3rem;
    min-width: 24px;
    min-height: 24px;
    color: var(--ink-soft);
  }

  .board-details-btn {
    padding: 0.14rem 0.42rem;
    min-height: 24px;
    font-size: 0.74rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .board-tile.is-gallery.is-kbd-selected .board-gallery-scrim {
    opacity: 1;
  }

  .board-tile.is-gallery.is-kbd-selected .board-gallery-actions {
    opacity: 1;
    pointer-events: auto;
  }

  .board-gallery-surface:focus-within .board-rank-pill,
  .board-tile.is-gallery.is-kbd-selected .board-rank-pill {
    opacity: 0;
    visibility: hidden;
  }

  @media (hover: hover) {
    .board-gallery-surface:hover .board-rank-pill {
      opacity: 0;
      visibility: hidden;
    }
  }

  ul.boards-visual-grid.is-grid[data-tile-density='compact'] .board-tile-meta-info {
    font-size: 0.7rem;
  }

  ul.boards-visual-grid.is-grid[data-tile-density='micro'] .board-tile-meta-info {
    font-size: 0.65rem;
    gap: 0.1rem 0.22rem;
  }

  ul.boards-visual-grid[data-tile-density='micro'] .board-typographic-plate {
    padding: 1.35rem 0.4rem 0.35rem;
    gap: 0.2rem;
  }

  ul.boards-visual-grid[data-tile-density='micro'] .board-plate-title {
    font-size: 0.72rem;
    -webkit-line-clamp: 2;
    line-clamp: 2;
  }

  @media (pointer: coarse) {
    .board-act-btn {
      min-width: 44px;
      min-height: 44px;
    }
    .board-details-btn {
      min-height: 44px;
    }
    .board-tile-comments,
    .board-tile-feed-link {
      min-height: 44px;
    }
  }
</style>
