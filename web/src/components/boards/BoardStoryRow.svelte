<script lang="ts">
  import {
    IN_PROGRESS_MIN_PROGRESS,
    READER_AUTO_READ_THRESHOLD,
    type BoardItemView,
  } from '../../lib/api/types';
  import { smartTube } from '../../lib/cast/smarttube.svelte';
  import { boardPreviews } from '../../lib/stores/boardPreviews.svelte';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import { createFallbackImageState } from '../../lib/utils/fallbackImage.svelte';
  import {
    clampExcerpt,
    formatCommentsLabel,
    formatRelativeAge,
    safeHttpHref,
    safeUsableArtworkUrl,
  } from '../../lib/utils/format';
  import { isUnmodifiedPrimaryClick } from '../../lib/utils/video';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';
  import TvCastMark from '../TvCastMark.svelte';

  interface Props {
    story: BoardItemView;
    plainTitle: string;
    faviconCandidates: string[];
    readerHref: string;
    viewMode: 'active' | 'dismissed';
    isLive: boolean;
    isSelected: boolean;
    busy: boolean;
    onOpenStory: (story: BoardItemView, opts?: { wasCast?: boolean }) => void;
    onStar: (story: BoardItemView) => void | Promise<void>;
    onQueue: (story: BoardItemView) => void | Promise<void>;
    onDismiss: (story: BoardItemView) => void | Promise<void>;
    onRestore: (story: BoardItemView) => void | Promise<void>;
  }

  let {
    story,
    plainTitle,
    faviconCandidates,
    readerHref,
    viewMode,
    isLive,
    isSelected,
    busy,
    onOpenStory,
    onStar,
    onQueue,
    onDismiss,
    onRestore,
  }: Props = $props();

  let baseThumb = $derived(boardPreviews.resolve(story.url, story.thumbnail_url));
  let dearrowState = $derived(
    dearrow.resolve({
      url: story.url,
      originalTitle: plainTitle,
      originalThumbnailUrl: baseThumb,
      titleHtml: story.title_html,
    }),
  );
  const thumbImg = createFallbackImageState({
    getSrc: () => dearrowState.thumbnailUrl,
    getFallbackSrc: () => dearrowState.fallbackThumbnailUrl,
    sanitize: safeUsableArtworkUrl,
  });
  let displayTitle = $derived(dearrowState.title);
  let linkedFeedLabel = $derived(story.linked_feed_title?.trim() ?? '');
  let cleanAuthor = $derived(story.author?.trim() ?? '');
  let discHref = $derived(safeHttpHref(story.discussion_url));
  let isInFeed = $derived(Boolean(story.linked_feed_id));
  let storyProgress = $derived(story.linked_read_progress ?? 0);
  let showProgress = $derived(
    !story.is_finished &&
      storyProgress >= IN_PROGRESS_MIN_PROGRESS &&
      storyProgress < READER_AUTO_READ_THRESHOLD,
  );
  let tvLink = $derived(
    smartTube.resolveLink({
      url: story.url,
      itemId: story.linked_entry_id ?? null,
      title: plainTitle,
      channel: linkedFeedLabel || cleanAuthor || story.domain || null,
      readProgress: story.linked_read_progress ?? undefined,
      preferServerResume: Boolean(story.linked_entry_id),
    }),
  );

  function handlePrimaryClick(e: MouseEvent): void {
    if (!isUnmodifiedPrimaryClick(e)) return;
    tvLink.onclick?.(e);
    onOpenStory(story, { wasCast: e.defaultPrevented });
  }
</script>

<li
  class="board-row"
  class:board-seen={Boolean(story.seen_at)}
  class:board-in-feed={isInFeed}
  class:is-kbd-selected={isSelected}
  data-external-id={story.external_id}
  data-live-row={isLive ? '1' : undefined}
  data-in-feed={isInFeed ? '1' : undefined}
>
  <span class="board-rank-col">{story.rank}</span>

  <button
    type="button"
    class="btn btn-small btn-ghost btn-icon inbox-star-btn"
    class:is-starred={story.is_favorite}
    aria-label={story.is_favorite ? `Unstar ${displayTitle}` : `Star ${displayTitle}`}
    aria-pressed={story.is_favorite}
    disabled={busy}
    onclick={() => void onStar(story)}
  >
    {story.is_favorite ? '★' : '☆'}
  </button>

  {#if thumbImg.hasImage && thumbImg.activeSrc}
    {#key thumbImg.activeSrc}
      {@const expectedSrc = thumbImg.activeSrc}
      <a
        class="board-row-thumb"
        href={readerHref}
        tabindex="-1"
        aria-hidden="true"
        onclick={handlePrimaryClick}
      >
        <img
          src={expectedSrc}
          alt=""
          loading="lazy"
          decoding="async"
          draggable="false"
          referrerpolicy="no-referrer"
          onerror={() => thumbImg.handleError(expectedSrc)}
        />
      </a>
    {/key}
  {/if}

  <div class="board-body">
    <div class="board-title-line">
      <a
        class="board-title"
        href={readerHref}
        onclick={handlePrimaryClick}
      >
        <MathTitle html={dearrowState.titleHtml} text={displayTitle} />{#if tvLink.canCast}<TvCastMark
            deviceName={tvLink.deviceName}
          />{/if}
      </a>
      <button
        type="button"
        class="btn btn-small btn-ghost title-queue-btn"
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
      {#if story.linked_feed_id}
        <a
          class="board-feed-pill"
          href={`/?status=all&feed=${encodeURIComponent(story.linked_feed_id)}`}
          title={`In your subscribed feed: ${linkedFeedLabel || 'Subscribed feed'}`}
        >
          <FeedFavicon
            title={linkedFeedLabel || story.domain || 'Feed'}
            candidates={faviconCandidates}
            size="sm"
          />
          <span class="board-feed-pill-label">{linkedFeedLabel || 'In Feed'}</span>
        </a>
      {/if}
      {#if story.is_finished}
        <span class="badge badge-finished">✓ Finished</span>
      {/if}
    </div>

    <div class="item-byline board-byline">
      {#if story.domain}
        <span class="board-meta-domain">
          {#if !story.linked_feed_id && faviconCandidates.length > 0}
            <FeedFavicon title={story.domain} candidates={faviconCandidates} size="sm" />
          {/if}
          <span>{story.domain}</span>
        </span>
      {/if}
      {#if story.score !== null}
        <span class="board-meta-points">{story.score} pts</span>
      {/if}
      {#if discHref}
        <a
          class="board-comments-link"
          href={discHref}
          target="_blank"
          rel="noopener noreferrer"
        >
          {formatCommentsLabel(story.comment_count)}
        </a>
      {/if}
      {#if showProgress}
        <span class="board-meta-progress">{Math.round(storyProgress * 100)}% read</span>
      {/if}
      {#if cleanAuthor}
        <span>by {cleanAuthor}</span>
      {/if}
      {#if story.published_at}
        <span>{formatRelativeAge(story.published_at)}</span>
      {/if}
      {#if tvLink.canCast}
        <a
          class="meta-details-link"
          href={readerHref}
          aria-label={`Details for ${displayTitle}`}
          onclick={(e) => {
            if (isUnmodifiedPrimaryClick(e)) onOpenStory(story);
          }}
        >
          Details
        </a>
      {/if}
    </div>

    {#if story.summary}
      <p class="board-excerpt">{clampExcerpt(story.summary, 200)}</p>
    {/if}
  </div>

  <div class="inbox-controls inbox-controls-subtle">
    {#if viewMode === 'dismissed'}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        data-board-action="board-restore"
        aria-label={`Restore ${displayTitle}`}
        onclick={() => void onRestore(story)}
      >
        <Icons name="restore" />
        <span>Restore</span>
      </button>
    {:else}
      <button
        type="button"
        class="btn btn-small btn-ghost btn-quiet"
        data-board-action="board-dismiss"
        title="Dismiss story"
        aria-label={`Dismiss ${displayTitle}`}
        onclick={() => void onDismiss(story)}
      >
        <Icons name="dismiss" />
      </button>
    {/if}
  </div>
</li>

<style>
  li.board-row {
    display: flex;
    align-items: flex-start;
    gap: 0.55rem;
    padding: 0.68rem 0.4rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  li.board-row.board-seen .board-title {
    color: var(--ink-soft);
  }

  li.board-row.board-in-feed {
    background: color-mix(in srgb, var(--accent) 4.5%, var(--paper));
    box-shadow: inset 2px 0 0 color-mix(in srgb, var(--accent) 45%, transparent);
  }

  li.board-row.is-kbd-selected,
  li.board-row.board-in-feed.is-kbd-selected {
    background: var(--paper-deep);
    box-shadow: inset 3px 0 0 var(--accent);
  }

  .board-rank-col {
    width: 1.85rem;
    flex-shrink: 0;
    text-align: end;
    font-family: var(--mono);
    font-size: 0.82rem;
    color: var(--ink-faint);
    padding-top: 0.16rem;
    font-variant-numeric: tabular-nums;
  }

  .inbox-star-btn {
    flex-shrink: 0;
    font-size: 1rem;
    color: var(--ink-faint);
  }

  .board-body {
    flex: 1;
    min-width: 0;
  }

  .board-title-line {
    display: block;
    line-height: 1.5;
    overflow-wrap: break-word;
  }

  .board-title-line .badge,
  .board-title-line .board-feed-pill {
    margin-inline-start: 0.35rem;
    vertical-align: middle;
  }

  .board-title {
    font-family: var(--display);
    font-size: 1.03rem;
    color: var(--ink);
    text-decoration: none;
    line-height: 1.5;
    padding-block: 0.25rem;
  }

  .board-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .board-byline {
    gap: 0.28rem 0.5rem;
  }

  .board-meta-domain {
    display: inline-flex;
    align-items: center;
    gap: 0.28rem;
    color: var(--ink-soft);
  }

  .board-row-thumb {
    flex: 0 0 auto;
    align-self: flex-start;
    margin-top: 0.14rem;
    width: 6.5rem;
    aspect-ratio: 16 / 10;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper-deep);
    overflow: hidden;
    text-decoration: none;
  }

  .board-row-thumb img {
    width: 100%;
    height: 100%;
    object-fit: cover;
    object-position: center;
    display: block;
    user-select: none;
    -webkit-user-drag: none;
  }

  .board-meta-points {
    color: var(--ink-soft);
    font-weight: 600;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .item-byline a.board-comments-link {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    padding: 0.04rem 0.46rem;
    border: 1px solid var(--rule);
    border-radius: 2px;
    background-color: var(--paper-deep);
    color: var(--link);
    font-size: 0.78rem;
    font-weight: 600;
    line-height: 1.25;
    text-decoration: none;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .item-byline a.board-comments-link:hover {
    border-color: var(--link);
    background-color: var(--paper);
    color: var(--link-hover);
  }

  @media (pointer: coarse) {
    .item-byline a.board-comments-link {
      min-height: 44px;
      padding: 0.25rem 0.65rem;
    }
  }

  .board-feed-pill {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    min-height: 24px;
    max-width: 14rem;
    padding: 0.08rem 0.42rem 0.08rem 0.24rem;
    border: 1px solid color-mix(in srgb, var(--accent) 32%, var(--rule));
    border-radius: 999px;
    background: var(--paper-deep);
    color: var(--ink);
    font-family: var(--serif);
    font-size: 0.74rem;
    font-weight: 600;
    line-height: 1.25;
    text-decoration: none;
    vertical-align: middle;
  }

  @media (pointer: coarse) {
    .board-feed-pill {
      min-height: 44px;
      padding: 0.25rem 0.65rem 0.25rem 0.45rem;
    }
  }

  .board-feed-pill:hover {
    border-color: var(--accent);
    color: var(--accent);
    background: var(--paper);
  }

  .board-feed-pill-label {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .board-meta-progress {
    color: var(--accent);
    font-weight: 600;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .board-excerpt {
    margin: 0.3rem 0 0;
    font-size: 0.86rem;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
  }

  @media (max-width: 600px) {
    li.board-row {
      display: grid;
      grid-template-columns: 1.55rem auto minmax(0, 1fr);
      gap: 0.35rem 0.5rem;
      align-items: start;
    }
    li.board-row:has(> .board-row-thumb) {
      grid-template-columns: 1.55rem auto 4.5rem minmax(0, 1fr);
    }
    .board-rank-col {
      width: 1.55rem;
      font-size: 0.8rem;
      grid-column: 1;
      grid-row: 1;
    }
    .inbox-star-btn {
      grid-column: 2;
      grid-row: 1;
    }
    .board-row-thumb {
      width: 4.5rem;
      grid-column: 3;
      grid-row: 1;
    }
    li.board-row .board-body {
      grid-column: 3;
      grid-row: 1;
      min-width: 0;
    }
    li.board-row:has(> .board-row-thumb) .board-body {
      grid-column: 4;
    }
    li.board-row .inbox-controls {
      grid-column: 2 / -1;
      grid-row: 2;
      padding-inline-start: 0;
    }
  }
</style>
