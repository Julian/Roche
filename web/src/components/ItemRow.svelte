<script lang="ts">
  import { api, ApiError } from '../lib/api/client';
  import type { Item } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { isPlayableAudioItem } from '../lib/utils/audio';
  import {
    clampExcerpt,
    computeRemainingSeconds,
    contentTypeBadge,
    formatClockDuration,
    formatDuration,
    formatRemainingListeningTime,
    formatShortDate,
    safeHttpHref,
  } from '../lib/utils/format';
  import {
    addItemToQueue,
    extractYouTubeVideoId,
    isVideoItem,
    removeItemFromQueue,
    videoExternalHref,
  } from '../lib/utils/video';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';

  interface Props {
    item: Item;
    titleHtml?: string;
    feedThumbnailUrl?: string | null;
    returnTo?: string;
    selected?: boolean;
    compact?: boolean;
    showProgress?: boolean;
    showExcerpt?: boolean;
    tagIdByLowerName?: Record<string, string>;
    primaryMode?: 'auto' | 'dismiss' | 'done';
    queueMode?: boolean;
    finishedRankTarget?: FinishedRowTarget | null;
    onStarChanged?: (id: string, isFavorite: boolean) => void;
    onQueueChanged?: (id: string, inQueue: boolean) => void;
    onFinished?: (id: string) => void;
    onFinishedRankTarget?: (id: string, target: FinishedRowTarget | null) => void;
    onDismissFinished?: (id: string) => void;
    onTriageRemoved?: (id: string, action?: 'dismiss' | 'restore' | 'finish') => void;
    onTriageRestored?: () => void;
  }

  let {
    item,
    titleHtml,
    feedThumbnailUrl = null,
    returnTo = '/',
    selected = false,
    compact = false,
    showProgress = false,
    showExcerpt = true,
    tagIdByLowerName = {},
    primaryMode = 'auto',
    queueMode = false,
    finishedRankTarget = null,
    onStarChanged,
    onQueueChanged,
    onFinished,
    onFinishedRankTarget,
    onDismissFinished,
    onTriageRemoved,
    onTriageRestored,
  }: Props = $props();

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
  let durationText = $derived(
    isVideo ? formatClockDuration(item.duration) : formatDuration(item.duration),
  );
  let remainingText = $derived.by(() => {
    if (
      !item.duration ||
      item.is_finished ||
      item.status === 'archived' ||
      item.read_progress < 0.03 ||
      item.read_progress >= 0.98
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
      item.read_progress < 0.03 ||
      item.read_progress >= 0.98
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
    primaryMode === 'auto' ? (item.feed_id ? 'dismiss' : 'done') : primaryMode,
  );
  let excerptText = $derived(showExcerpt && !compact ? clampExcerpt(item.summary, 240) : '');
  let authorText = $derived.by(() => {
    if (compact) return '';
    const raw = item.author?.trim();
    if (!raw) return '';
    const feedNorm = item.feed_title?.trim().toLowerCase() ?? '';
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
    const prev = isFavorite;
    const next = !prev;
    isFavorite = next;
    busyStar = true;
    try {
      await api.patch(`/api/v1/items/${encodeURIComponent(item.id)}`, { is_favorite: next });
      onStarChanged?.(item.id, next);
    } catch (err) {
      isFavorite = prev;
      toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', { isError: true });
    } finally {
      busyStar = false;
    }
  }

  async function toggleQueue(): Promise<void> {
    if (busyQueue) return;
    const prev = inQueue;
    const next = !prev;
    inQueue = next;
    busyQueue = true;
    try {
      const shortTitle = clampExcerpt(item.title, 48);
      if (next) {
        await addItemToQueue(item.id, item);
        toast.show(
          isVideo ? `Added '${shortTitle}' to Video Queue` : `Added '${shortTitle}' to Queue`,
          {
            onUndo: async () => {
              await removeItemFromQueue(item.id, item);
              inQueue = false;
              onQueueChanged?.(item.id, false);
            },
          },
        );
      } else {
        await removeItemFromQueue(item.id, item);
        toast.show(`Removed '${shortTitle}' from Queue`, {
          onUndo: async () => {
            await addItemToQueue(item.id, item);
            inQueue = true;
            onQueueChanged?.(item.id, true);
          },
        });
      }
      onQueueChanged?.(item.id, next);
    } catch (err) {
      inQueue = prev;
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', {
        isError: true,
      });
    } finally {
      busyQueue = false;
    }
  }

  async function handleDismiss(): Promise<void> {
    if (busyTriage) return;
    busyTriage = true;
    try {
      const shortTitle = clampExcerpt(item.title, 48);
      await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/dismiss`);
      audioQueue.pruneLocal(item.id);
      onTriageRemoved?.(item.id, 'dismiss');
      toast.show(`Dismissed '${shortTitle}'`, {
        onUndo: async () => {
          await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/mark-new`);
          void audioQueue.load(true);
          onTriageRestored?.();
        },
      });
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to dismiss item.', {
        isError: true,
      });
    } finally {
      busyTriage = false;
    }
  }

  async function handleMarkNew(): Promise<void> {
    if (busyTriage) return;
    busyTriage = true;
    try {
      await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/mark-new`);
      onTriageRemoved?.(item.id, 'restore');
      toast.show('Put back to Inbox');
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to restore item.', {
        isError: true,
      });
    } finally {
      busyTriage = false;
    }
  }

  async function handleFinish(): Promise<void> {
    if (busyTriage) return;
    busyTriage = true;
    try {
      const shortTitle = clampExcerpt(item.title, 48);
      const res = await api.post<{ rank_slug?: string | null }>(
        `/api/v1/items/${encodeURIComponent(item.id)}/finish`,
        {},
      );
      audioQueue.pruneLocal(item.id);
      onFinished?.(item.id);
      if (queueMode && res.rank_slug) {
        onFinishedRankTarget?.(item.id, { rankSlug: res.rank_slug, focusId: item.id });
      } else {
        onTriageRemoved?.(item.id, 'finish');
      }
      toast.show(
        isVideo
          ? `Marked '${shortTitle}' watched & logged to Diary`
          : `Marked '${shortTitle}' finished & logged to Diary`,
        {
          onUndo: async () => {
            await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/unfinish`, { requeue: true });
            void audioQueue.load(true);
            onFinishedRankTarget?.(item.id, null);
            onTriageRestored?.();
          },
        },
      );
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to finish item.', {
        isError: true,
      });
    } finally {
      busyTriage = false;
    }
  }

  function handlePlay(e: MouseEvent): void {
    player.playOrToggle({
      itemId: item.id,
      feedId: item.feed_id,
      title: item.title,
      feed: item.feed_title,
      audioUrl: item.audio_url,
      artworkUrl: item.thumbnail_url ?? feedThumbnailUrl,
      progress: item.read_progress,
      durationSeconds: item.duration,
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
      title: item.title,
      channel: item.feed_title ?? item.author,
      readProgress: item.read_progress,
      duration: item.duration,
    });
  }
</script>

<li
  class="inbox-row js-kbd-row"
  class:is-selected={selected}
  class:is-compact={compact}
  class:is-finished={Boolean(finishedRankTarget)}
  data-item-id={item.id}
>
  {#if !compact}
    <button
      type="button"
      class="btn btn-small btn-ghost btn-icon inbox-star-btn"
      class:is-starred={isFavorite}
      aria-label={isFavorite ? `Unstar ${item.title}` : `Star ${item.title}`}
      aria-pressed={isFavorite}
      disabled={busyStar}
      onclick={toggleStar}
    >
      {isFavorite ? '★' : '☆'}
    </button>
  {/if}

  {#if !compact && item.thumbnail_url}
    <a
      href={primaryHref}
      class="inbox-thumb-link"
      target={opensExternally && !canCastYouTube ? '_blank' : undefined}
      rel={opensExternally ? 'noopener noreferrer' : undefined}
      tabindex="-1"
      aria-hidden="true"
      onclick={handleVideoPrimaryClick}
    >
      <img
        class="inbox-thumb"
        class:inbox-thumb-video={isVideo}
        src={item.thumbnail_url}
        alt=""
        loading="lazy"
        referrerpolicy="no-referrer"
      />
    </a>
  {/if}

  <div class="inbox-body">
    <div class="inbox-title-line">
      <a
        href={primaryHref}
        class="inbox-title js-kbd-open"
        target={opensExternally && !canCastYouTube ? '_blank' : undefined}
        rel={opensExternally ? 'noopener noreferrer' : undefined}
        onclick={handleVideoPrimaryClick}
      >
        {#if titleHtml}
          {@html titleHtml}
        {:else}
          {item.title}
        {/if}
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
          title={inQueue ? 'In Queue (click to remove)' : 'Add to Queue'}
          aria-label={inQueue ? `Remove ${item.title} from Queue` : `Add ${item.title} to Queue`}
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
    </div>

    <div class="item-byline">
      {#if item.feed_title && feedLinkHref}
        <a
          class="feed-byline-link"
          href={feedLinkHref}
        >
          <FeedFavicon
            title={item.feed_title}
            url={item.feed_url ?? item.url}
            imageUrl={feedThumbnailUrl}
            size="sm"
          />
          <span>{item.feed_title}</span>
        </a>
      {/if}
      {#if authorText}
        <span class="byline-item byline-author">{authorText}</span>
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
          aria-label={`Details for ${item.title}`}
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
          aria-label={`${disc.label} discussion for ${item.title} (opens in new tab)`}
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
            aria-label={`Play ${item.title} next`}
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
              ? `Remove ${item.title} from Up Next`
              : `Add ${item.title} to Up Next`}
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
            title: item.title,
            channel: item.feed_title ?? item.author,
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
          {finishedRankTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {item.title}</span>
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-ghost btn-danger-quiet"
        data-item-action="dismiss"
        data-queue-action="dismiss"
        title={finishedRankTarget ? 'Dismiss from list' : 'Dismiss from In Progress'}
        aria-label={`Dismiss ${item.title}`}
        disabled={busyTriage}
        onclick={() => {
          if (finishedRankTarget) {
            onDismissFinished?.(item.id);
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
          aria-label={`Details for ${item.title}`}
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
          aria-label={`Put ${item.title} back to Inbox`}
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
          <span aria-hidden="true">✓</span> Done<span class="sr-only">: {item.title}</span>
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
            <span aria-hidden="true">✓</span> Done<span class="sr-only">: {item.title}</span>
          </button>
        {/if}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-quiet"
          data-item-action="dismiss"
          title="Dismiss from Inbox"
          aria-label={`Dismiss ${item.title}`}
          disabled={busyTriage}
          onclick={handleDismiss}
        >
          <Icons name="dismiss" />
        </button>
      {/if}
    {/if}
  </div>
</li>

<style>
  li.inbox-row {
    display: flex;
    align-items: flex-start;
    flex-wrap: wrap;
    gap: 0.45rem 0.65rem;
    padding: 0.72rem 0.5rem;
    border-bottom: 1px solid var(--rule-soft);
    border-radius: 2px;
    transition: background 120ms ease;
  }

  li.inbox-row:hover {
    background: color-mix(in srgb, var(--paper-deep) 55%, transparent);
  }

  li.inbox-row.is-compact {
    gap: 0.35rem 0.55rem;
    padding: 0.55rem 0.25rem;
  }

  li.inbox-row.is-compact:hover {
    background: transparent;
  }

  li.inbox-row.is-compact .inbox-body {
    flex: 1 1 8rem;
  }

  li.inbox-row.is-selected {
    background: var(--paper-deep);
    box-shadow: inset 2.5px 0 0 var(--accent);
  }

  @media (forced-colors: active) {
    li.inbox-row.is-selected {
      outline: 2px solid Highlight;
    }
  }

  .inbox-star-btn {
    flex-shrink: 0;
    margin-top: 0.05rem;
    font-size: 1rem;
    color: var(--ink-faint);
  }

  .inbox-thumb-link {
    flex-shrink: 0;
    text-decoration: none;
  }

  .inbox-thumb {
    width: 3.2rem;
    height: 3.2rem;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    display: block;
  }

  .inbox-thumb-video {
    width: 5rem;
    height: 2.85rem;
  }

  .inbox-body {
    flex: 1 1 14rem;
    min-width: 0;
  }

  .inbox-title-line {
    display: block;
    line-height: 1.5;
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
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.32rem;
    flex-shrink: 0;
    margin-left: auto;
  }

  @media (pointer: coarse) {
    .inbox-controls .btn {
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    li.inbox-row {
      flex-wrap: wrap;
      gap: 0.35rem 0.55rem;
    }
    .inbox-body {
      flex: 1 1 0;
      min-width: 0;
    }
    .inbox-controls {
      flex-basis: 100%;
      margin-left: 0;
      padding-left: 1.75rem;
    }
    li.inbox-row.is-compact .inbox-controls {
      padding-left: 0;
    }
  }
</style>
