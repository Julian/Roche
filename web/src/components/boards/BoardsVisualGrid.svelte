<script lang="ts">
  import type { BoardItemView } from '../../lib/api/types';
  import { smartTube } from '../../lib/cast/smarttube.svelte';
  import { resolveBoardStoryPresentation } from '../../lib/utils/boardStoryPresentation';
  import { feedAllItemsHref } from '../../lib/utils/entryDetail';
  import { formatCommentsLabel } from '../../lib/utils/format';
  import { isVideoItem } from '../../lib/utils/video';
  import {
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../../lib/utils/viewMode';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';
  import type { RowMenuAction } from '../../lib/utils/rowActionMenu';
  import RowActionMenu from '../RowActionMenu.svelte';
  import VisualGridList from '../VisualGridList.svelte';
  import VisualGridTile from '../VisualGridTile.svelte';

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
    onFinish?: (story: BoardItemView) => void | Promise<void>;
    onUnfinish?: (story: BoardItemView, triggerEl: HTMLElement | null) => void | Promise<void>;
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
    onFinish,
    onUnfinish,
    onDismiss,
    onRestore,
  }: Props = $props();
</script>

{#snippet storyActions(
  story: BoardItemView,
  displayTitle: string,
  menuActions: readonly RowMenuAction[],
  busy: boolean,
  variant: 'grid' | 'gallery',
)}
  {@const btnClass =
    variant === 'gallery'
      ? 'art-overlay-btn'
      : 'btn btn-small btn-ghost btn-icon visual-grid-act-btn board-act-btn'}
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
  <RowActionMenu
    items={menuActions}
    ariaLabel={`More actions for ${displayTitle}`}
    {variant}
    dataAttr="data-board-action"
    triggerAction="board-more"
    disabled={busy}
    resetKey={`${story.external_id}:${story.is_finished}:${filterView}`}
  />
{/snippet}

<VisualGridList
  id="roche-board-list"
  class="boards-visual-grid"
  {showLabels}
  aspect="landscape"
  {columns}
  {tileDensity}
  {scopeKey}
  {onGridLayout}
  data-boards-view="grid"
>
  {#each items as story, idx (story.external_id)}
    {@const plainTitle = storyTitlePlain[story.external_id] ?? story.title}
    {@const favicons = storyFavicons[story.external_id] ?? []}
    {@const readerHref = storyReaderHref(story, boardId)}
    {@const isLive = liveIds.has(story.external_id)}
    {@const isSelected = idx === selectedIdx}
    {@const busy = busyStoryIds.has(story.external_id)}
    {@const pres = resolveBoardStoryPresentation({
      story,
      plainTitle,
      readerHref,
      busy,
      includeDiscussion: !showLabels,
      onOpenStory,
      onFinish,
      onUnfinish,
    })}
    {@const galleryAriaLabel = !showLabels
      ? [
          `#${story.rank}`,
          pres.displayTitle,
          pres.meta.sourceLabel,
          pres.meta.sleeveSubtitle || null,
          pres.tvLink.canCast ? `casts to ${smartTube.activeDeviceLabel}` : null,
        ]
          .filter(Boolean)
          .join(' — ')
      : undefined}

    {#snippet boardGridFallback()}
      <div class="board-typographic-plate" aria-hidden="true">
        <div class="board-plate-source">
          {#if favicons.length > 0}
            <FeedFavicon title={pres.meta.sourceLabel} candidates={favicons} size="md" />
          {/if}
          <span class="board-plate-domain">{pres.meta.sourceLabel}</span>
        </div>
        <span class="board-plate-title">
          <MathTitle html={pres.dearrow.titleHtml} text={pres.displayTitle} />
        </span>
      </div>
    {/snippet}

    <VisualGridTile
      {showLabels}
      classPrefix="board"
      class={[
        Boolean(story.seen_at) && 'board-seen',
        pres.meta.isInFeed && 'board-in-feed',
        isSelected && 'is-kbd-selected',
      ]}
      href={readerHref}
      onLinkClick={pres.handlePrimaryClick}
      title={pres.displayTitle}
      titleHtml={pres.dearrow.titleHtml}
      canCastTv={pres.tvLink.canCast}
      tvDeviceName={pres.tvLink.deviceName}
      {galleryAriaLabel}
      data-external-id={story.external_id}
      data-live-row={isLive ? '1' : undefined}
      data-in-feed={pres.meta.isInFeed ? '1' : undefined}
      artwork={{
        src: pres.dearrow.thumbnailUrl,
        fallbackSrc: pres.dearrow.fallbackThumbnailUrl,
        aspect: 'landscape',
        hasTopOverlay: true,
        kicker: `#${story.rank} · ${pres.meta.sourceLabel}`,
        subtitle: pres.meta.sleeveSubtitle,
      }}
      progressPct={pres.meta.showProgress ? pres.meta.progressPct : null}
      artworkFallback={showLabels ? boardGridFallback : undefined}
    >
      {#snippet artworkOverlay()}
        <span class="art-overlay-pill board-rank-pill" aria-hidden="true">#{story.rank}</span>
      {/snippet}

      {#snippet captionMeta()}
        <div class="visual-grid-meta-row board-tile-meta-row">
          <div class="visual-grid-meta-info board-tile-meta-info">
            {#if story.linked_feed_id}
              <a
                class="board-tile-feed-link"
                href={feedAllItemsHref(story.linked_feed_id)}
                title={`In your subscribed feed: ${pres.meta.linkedFeedLabel || 'Subscribed feed'}`}
              >
                <FeedFavicon
                  title={pres.meta.linkedFeedLabel || story.domain || 'Feed'}
                  candidates={favicons}
                  size="sm"
                />
                <span class="text-ellipsis board-tile-domain-text"
                  >{pres.meta.linkedFeedLabel || 'In Feed'}</span
                >
              </a>
            {:else if story.domain}
              <span class="board-tile-domain">
                {#if favicons.length > 0}
                  <FeedFavicon title={story.domain} candidates={favicons} size="sm" />
                {/if}
                <span class="text-ellipsis board-tile-domain-text">{story.domain}</span>
              </span>
            {/if}
            {#if story.score !== null}
              <span class="board-tile-points">{story.score} pts</span>
            {/if}
            {#if pres.meta.discHref}
              <a
                class="board-tile-comments"
                href={pres.meta.discHref}
                target="_blank"
                rel="noopener noreferrer"
              >
                {formatCommentsLabel(story.comment_count)}
              </a>
            {/if}
            {#if pres.meta.ageText}
              <span class="board-tile-age">{pres.meta.ageText}</span>
            {/if}
            {#if story.is_finished}
              <span class="badge badge-finished">
                {isVideoItem({ url: story.url }) ? '✓ Watched' : '✓ Finished'}
              </span>
            {/if}
          </div>

          <div class="visual-grid-card-actions board-tile-actions">
            {@render storyActions(
              story,
              pres.displayTitle,
              pres.menuActions,
              busy,
              'grid',
            )}
          </div>
        </div>
      {/snippet}

      {#snippet galleryActions()}
        {@render storyActions(
          story,
          pres.displayTitle,
          pres.menuActions,
          busy,
          'gallery',
        )}
      {/snippet}

      {#snippet scrimMeta()}
        <span class="visual-scrim-sub">{pres.meta.sourceLabel}</span>
        {#if pres.meta.sleeveSubtitle}
          <span>· {pres.meta.sleeveSubtitle}</span>
        {/if}
      {/snippet}
    </VisualGridTile>
  {/each}
</VisualGridList>

<style>
  :global(ul.visual-grid-list.boards-visual-grid) {
    margin-top: 0.75rem;
  }

  @media (min-width: 601px) {
    :global(
      ul.visual-grid-list.boards-visual-grid.is-grid:not(.has-custom-columns).is-aspect-landscape
    ) {
      grid-template-columns: repeat(auto-fill, minmax(14.5rem, 1fr));
    }
  }

  :global(.board-tile.is-grid.is-kbd-selected .art-mode-grid),
  :global(.board-tile.is-gallery.is-kbd-selected) {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
    position: relative;
    z-index: 2;
  }

  :global(.board-tile.board-in-feed.is-grid .art-mode-grid) {
    border-color: color-mix(in srgb, var(--accent) 45%, var(--rule));
  }

  :global(.board-tile.board-seen .board-title-link) {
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

  :global(.visual-grid-caption.board-caption) {
    gap: 0.2rem;
  }

  :global(.visual-grid-title.board-title-link) {
    font-size: 0.94rem;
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

  :global(.board-tile.is-gallery.is-kbd-selected .board-gallery-scrim) {
    opacity: 1;
  }

  :global(.board-tile.is-gallery.is-kbd-selected .board-gallery-actions) {
    opacity: 1;
    pointer-events: auto;
  }

  :global(.board-gallery-surface:focus-within) .board-rank-pill,
  :global(.board-gallery-surface:has(.popover-trigger.is-open)) .board-rank-pill,
  :global(.board-tile.is-gallery.is-kbd-selected) .board-rank-pill {
    opacity: 0;
    visibility: hidden;
  }

  @media (hover: hover) {
    :global(.board-gallery-surface:hover) .board-rank-pill {
      opacity: 0;
      visibility: hidden;
    }
  }

  :global(ul.boards-visual-grid[data-tile-density='micro']) .board-typographic-plate {
    padding: 1.35rem 0.4rem 0.35rem;
    gap: 0.2rem;
  }

  :global(ul.boards-visual-grid[data-tile-density='micro']) .board-plate-title {
    font-size: 0.72rem;
    -webkit-line-clamp: 2;
    line-clamp: 2;
  }

  @media (pointer: coarse) {
    .board-tile-comments,
    .board-tile-feed-link {
      min-height: 44px;
    }
  }
</style>
