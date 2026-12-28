<script lang="ts">
  import { onDestroy } from 'svelte';
  import {
    IN_PROGRESS_MIN_PROGRESS,
    READER_AUTO_READ_THRESHOLD,
    type Item,
  } from '../lib/api/types';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { player } from '../lib/stores/player.svelte';
  import {
    computeRemainingSeconds,
    formatDuration,
    formatRemainingListeningTime,
  } from '../lib/utils/format';
  import {
    resolvePreferredItemThumbnail,
    resolveSecondaryItemThumbnailFallback,
  } from '../lib/utils/thumbnails';
  import { hitTestListDrop, startPointerReorder } from '../lib/utils/pointerReorder';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import RowThumbnail from './RowThumbnail.svelte';

  interface Props {
    compact?: boolean;
    heading?: string;
    fallbackFocusEl?: HTMLElement | null;
    onClose?: () => void;
  }

  let {
    compact = false,
    heading = 'Audio Up Next',
    fallbackFocusEl = null,
    onClose,
  }: Props = $props();

  let busy = $state(false);
  let draggedItemId = $state<string | null>(null);
  let dropTargetIdx = $state<number | null>(null);
  let listEl = $state<HTMLOListElement | null>(null);
  let reorderAnnouncement = $state('');
  let abortActiveDrag: (() => void) | null = null;
  let dragFromIdx = $derived(
    draggedItemId ? audioQueue.items.findIndex((i) => i.id === draggedItemId) : -1,
  );

  onDestroy(() => {
    abortActiveDrag?.();
  });

  let remainingSummary = $derived(
    formatRemainingListeningTime(audioQueue.remainingDurationSecs),
  );
  let canReorder = $derived(audioQueue.count > 1);
  let isQueuePlaying = $derived(
    Boolean(player.isPlaying && player.track && audioQueue.has(player.track.itemId)),
  );

  function itemDurationLabel(item: Item): string | null {
    if (!item.duration || item.duration <= 0) return null;
    if (
      item.read_progress >= IN_PROGRESS_MIN_PROGRESS &&
      item.read_progress < READER_AUTO_READ_THRESHOLD &&
      !item.is_finished
    ) {
      const rem = computeRemainingSeconds(item.duration, item.read_progress, item.is_finished);
      const remFmt = formatRemainingListeningTime(rem);
      if (remFmt) return remFmt;
    }
    return formatDuration(item.duration);
  }

  function handlePlayEpisode(
    item: Item,
    triggerEl: HTMLElement,
    display?: { titlePlain: string; titleHtml: string | null },
  ): void {
    player.playItem(item, {
      triggerEl,
      titlePlain: display?.titlePlain ?? dearrow.peekTitle(item.url, audioQueue.titlePlain[item.id] ?? item.title),
      titleHtml: display ? display.titleHtml : (audioQueue.titleHtml[item.id] ?? null),
    });
  }

  function handlePlayQueue(triggerEl: HTMLElement): void {
    if (audioQueue.items.length === 0) return;
    const activeId = player.track?.itemId;
    const activeInQueue = activeId
      ? audioQueue.items.find((i) => i.id === activeId)
      : undefined;
    const target = activeInQueue ?? audioQueue.items[0];
    if (!target) return;
    const baseTitle = audioQueue.titlePlain[target.id] ?? target.title;
    const resolvedTitle = dearrow.peekTitle(target.url, baseTitle);
    player.playItem(target, {
      triggerEl,
      titlePlain: resolvedTitle,
      titleHtml: resolvedTitle === baseTitle ? (audioQueue.titleHtml[target.id] ?? null) : null,
    });
  }

  async function handleMove(fromIdx: number, toIdx: number): Promise<void> {
    if (busy || fromIdx === toIdx) return;
    const movedItem = audioQueue.items[fromIdx];
    const movedTitle = movedItem
      ? (audioQueue.titlePlain[movedItem.id] ?? movedItem.title)
      : 'Episode';
    busy = true;
    try {
      await audioQueue.move(fromIdx, toIdx);
      reorderAnnouncement = `Moved ${movedTitle} to position ${toIdx + 1} of ${audioQueue.items.length}.`;
    } finally {
      busy = false;
    }
  }

  async function handleMoveToTop(entryId: string): Promise<void> {
    if (busy) return;
    const movedTitle =
      audioQueue.titlePlain[entryId] ??
      audioQueue.items.find((i) => i.id === entryId)?.title ??
      'Episode';
    busy = true;
    try {
      await audioQueue.moveToTop(entryId);
      reorderAnnouncement = `Moved ${movedTitle} to top of Up Next.`;
    } finally {
      busy = false;
    }
  }

  async function handleMoveToEnd(entryId: string): Promise<void> {
    if (busy) return;
    const movedTitle =
      audioQueue.titlePlain[entryId] ??
      audioQueue.items.find((i) => i.id === entryId)?.title ??
      'Episode';
    busy = true;
    try {
      await audioQueue.moveToEnd(entryId);
      reorderAnnouncement = `Moved ${movedTitle} to end of Up Next.`;
    } finally {
      busy = false;
    }
  }

  async function handleRemove(entryId: string): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await audioQueue.remove(entryId);
    } finally {
      busy = false;
    }
  }

  async function handleClearQueue(): Promise<void> {
    if (busy || audioQueue.count === 0) return;
    const count = audioQueue.count;
    const confirmed = await confirmDialog.ask({
      title: 'Clear Up Next',
      message: `Remove all ${count} ${count === 1 ? 'episode' : 'episodes'} from Up Next?`,
      confirmLabel: 'Clear Queue',
      destructive: true,
      fallbackFocusEl,
    });
    if (!confirmed || busy || audioQueue.count === 0) return;
    busy = true;
    try {
      await audioQueue.clear();
    } finally {
      busy = false;
    }
  }

  function clearPointerDrag(): void {
    draggedItemId = null;
    dropTargetIdx = null;
    abortActiveDrag = null;
  }

  function handleRowPointerDown(e: PointerEvent, itemId: string): void {
    if (!canReorder || busy) return;
    abortActiveDrag?.();
    abortActiveDrag = startPointerReorder(e, {
      handleSelector: '.aq-drag-handle',
      onStart: () => {
        draggedItemId = itemId;
        dropTargetIdx = null;
      },
      onMove: (_clientX, clientY) => {
        if (!listEl) return;
        const currentFromIdx = audioQueue.items.findIndex((i) => i.id === itemId);
        if (currentFromIdx < 0) {
          dropTargetIdx = null;
          return;
        }
        const rows = Array.from(listEl.querySelectorAll<HTMLElement>('.aq-row')).map((el, i) => {
          const r = el.getBoundingClientRect();
          return { idx: i, top: r.top, height: r.height };
        });
        dropTargetIdx = hitTestListDrop(clientY, currentFromIdx, rows);
      },
      onCommit: () => {
        const currentFromIdx = audioQueue.items.findIndex((i) => i.id === itemId);
        const targetIdx = dropTargetIdx;
        clearPointerDrag();
        if (
          currentFromIdx >= 0 &&
          targetIdx !== null &&
          targetIdx >= 0 &&
          targetIdx < audioQueue.items.length &&
          currentFromIdx !== targetIdx
        ) {
          void handleMove(currentFromIdx, targetIdx);
        }
      },
      onCancel: () => {
        clearPointerDrag();
        reorderAnnouncement = 'Reordering cancelled.';
      },
    });
  }
</script>

<div class="audio-queue-shell" class:is-compact={compact}>
  <div class="aq-header">
    <div class="aq-header-left">
      <h3 class="aq-heading">{heading}</h3>
      <span class="list-count-badge">{audioQueue.count}</span>
      {#if remainingSummary}
        <span class="aq-remaining">{remainingSummary}</span>
      {/if}
    </div>

    <div class="aq-header-actions">
      {#if audioQueue.count > 0}
        <button
          type="button"
          class="btn btn-small btn-primary"
          onclick={(e) => handlePlayQueue(e.currentTarget as HTMLElement)}
        >
          <span aria-hidden="true">{isQueuePlaying ? '❚❚' : '▶'}</span>
          {isQueuePlaying ? 'Pause' : 'Play'}
        </button>
        <button
          type="button"
          class="btn btn-small btn-ghost btn-danger-quiet"
          disabled={busy}
          onclick={() => void handleClearQueue()}
        >
          Clear
        </button>
      {/if}

      {#if onClose}
        <button
          type="button"
          class="btn btn-small btn-ghost aq-close-btn"
          aria-label="Close Up Next"
          title="Close Up Next"
          onclick={onClose}
        >
          ×
        </button>
      {/if}
    </div>
  </div>

  {#if audioQueue.error}
    <div class="notice notice-error aq-notice" role="alert">
      <span>{audioQueue.error}</span>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        onclick={() => void audioQueue.load(true)}
      >
        Retry
      </button>
    </div>
  {:else if audioQueue.loading && !audioQueue.loaded}
    <p class="empty aq-empty">Loading Up Next…</p>
  {:else if audioQueue.count === 0}
    <p class="empty aq-empty">
      Up Next is empty. Use <strong>Play Next</strong> or <strong>Add to Up Next</strong> from any episode’s ⋯ menu.
    </p>
  {:else}
    <p class="sr-only" role="status" aria-live="polite">{reorderAnnouncement}</p>
    <ol bind:this={listEl} class="audio-queue-list" aria-label="Ordered Up Next audio queue">
      {#each audioQueue.items as item, idx (item.id)}
        {@const isLoaded = player.isItemLoaded(item.id)}
        {@const isPlaying = player.isItemPlaying(item.id)}
        {@const baseTitle = audioQueue.titlePlain[item.id] ?? item.title}
        {@const baseThumb = resolvePreferredItemThumbnail(item, {
          includePodcastFeedFallback: true,
        })}
        {@const da = dearrow.resolve({
          url: item.url,
          originalTitle: baseTitle,
          originalThumbnailUrl: baseThumb,
          titleHtml: audioQueue.titleHtml[item.id],
        })}
        {@const plainTitle = da.title}
        {@const plainFeed = item.feed_title?.trim() ?? ''}
        {@const itemTitleHtml = da.titleHtml ?? null}
        {@const fallbackThumb =
          da.fallbackThumbnailUrl ??
          resolveSecondaryItemThumbnailFallback(item, da.thumbnailUrl, {
            includePodcastFeedFallback: true,
          })}
        {@const durLabel = itemDurationLabel(item)}
        {@const isDragging = draggedItemId === item.id}
        {@const isDropBefore =
          dropTargetIdx === idx && dragFromIdx >= 0 && dragFromIdx > idx}
        {@const isDropAfter =
          dropTargetIdx === idx && dragFromIdx >= 0 && dragFromIdx < idx}
        <li
          class="aq-row"
          class:is-current={isLoaded}
          class:is-dragging={isDragging}
          class:is-drop-before={isDropBefore}
          class:is-drop-after={isDropAfter}
          onpointerdown={(e) => handleRowPointerDown(e, item.id)}
        >
          {#if canReorder}
            <span class="aq-drag-handle" aria-hidden="true" title="Drag to reorder">
              <Icons name="grip" size={12} />
            </span>
          {/if}

          <span class="aq-pos" aria-hidden="true">
            {#if isPlaying}
              ▶
            {:else if isLoaded}
              ❚❚
            {:else}
              {idx + 1}
            {/if}
          </span>

          <button
            type="button"
            class="aq-episode-btn"
            aria-current={isLoaded ? 'true' : undefined}
            aria-label={isPlaying
              ? `Pause ${plainTitle}`
              : `Play ${plainTitle}${plainFeed ? ` from ${plainFeed}` : ''}`}
            onclick={(e) =>
              handlePlayEpisode(item, e.currentTarget as HTMLElement, {
                titlePlain: plainTitle,
                titleHtml: itemTitleHtml,
              })}
          >
            <RowThumbnail
              src={da.thumbnailUrl}
              fallbackSrc={fallbackThumb}
              title={plainTitle}
              surface={compact ? (isLoaded ? 'paper' : 'deep') : isLoaded ? 'deep' : 'paper'}
            />
            <span class="aq-episode-text">
              <span class="aq-episode-title">
                <MathTitle html={itemTitleHtml} text={plainTitle} />
              </span>
              <span class="aq-episode-meta">
                {#if plainFeed}
                  <span class="aq-episode-feed-wrap">
                    <FeedFavicon
                      title={plainFeed}
                      candidates={audioQueue.faviconCandidates[item.id] ?? []}
                      size="sm"
                    />
                    <span class="aq-episode-feed">{plainFeed}</span>
                  </span>
                {/if}
                {#if plainFeed && durLabel}
                  <span aria-hidden="true">·</span>
                {/if}
                {#if durLabel}
                  <span class="aq-episode-dur">{durLabel}</span>
                {/if}
                {#if isLoaded}
                  <span class="aq-now-badge">{isPlaying ? 'Playing' : 'Paused'}</span>
                {/if}
              </span>
            </span>
          </button>

          <div class="aq-row-actions">
            {#if canReorder}
              {#if idx > 0}
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-quiet aq-action-btn"
                  title="Move to top"
                  aria-label={`Move ${plainTitle} to top of Up Next`}
                  disabled={busy}
                  onclick={() => void handleMoveToTop(item.id)}
                >
                  <span aria-hidden="true">⤒</span>
                </button>
              {/if}
              <button
                type="button"
                class="btn btn-small btn-ghost btn-quiet aq-action-btn"
                title="Move up"
                aria-label={`Move ${plainTitle} up`}
                disabled={busy || idx === 0}
                onclick={() => void handleMove(idx, idx - 1)}
              >
                <span aria-hidden="true">↑</span>
              </button>
              <button
                type="button"
                class="btn btn-small btn-ghost btn-quiet aq-action-btn"
                title="Move down"
                aria-label={`Move ${plainTitle} down`}
                disabled={busy || idx === audioQueue.items.length - 1}
                onclick={() => void handleMove(idx, idx + 1)}
              >
                <span aria-hidden="true">↓</span>
              </button>
              {#if idx < audioQueue.items.length - 1}
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-quiet aq-action-btn"
                  title="Move to end"
                  aria-label={`Move ${plainTitle} to end of Up Next`}
                  disabled={busy}
                  onclick={() => void handleMoveToEnd(item.id)}
                >
                  <span aria-hidden="true">⤓</span>
                </button>
              {/if}
            {/if}
            <button
              type="button"
              class="btn btn-small btn-ghost btn-danger-quiet aq-action-btn"
              title="Remove from Up Next"
              aria-label={`Remove ${plainTitle} from Up Next`}
              disabled={busy}
              onclick={() => void handleRemove(item.id)}
            >
              <Icons name="dismiss" />
            </button>
          </div>
        </li>
      {/each}
    </ol>
  {/if}
</div>

<style>
  .audio-queue-shell {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.85rem 1rem;
  }

  .audio-queue-shell.is-compact {
    background: var(--paper);
    border: none;
    padding: 0;
  }

  .aq-header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 0.75rem;
    padding-bottom: 0.55rem;
    margin-bottom: 0.45rem;
    border-bottom: 1px solid var(--rule);
  }

  .aq-header-left {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem;
    min-width: 0;
  }

  .aq-heading {
    font-family: var(--serif);
    font-weight: 600;
    font-size: 0.78rem;
    letter-spacing: 0.12em;
    text-transform: uppercase;
    color: var(--ink-soft);
    margin: 0;
  }

  .aq-remaining {
    font-family: var(--mono);
    font-size: 0.75rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink-faint);
    white-space: nowrap;
  }

  .aq-header-actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .aq-close-btn {
    font-size: 1rem;
    line-height: 1;
    padding: 0.2rem 0.48rem;
  }

  .aq-notice {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    margin: 0.4rem 0 0;
  }

  .aq-empty {
    padding: 0.8rem 0;
    font-size: 0.86rem;
  }

  ol.audio-queue-list {
    list-style: none;
    padding: 0;
    margin: 0;
    display: flex;
    flex-direction: column;
  }

  .aq-row {
    --row-thumb-width: 3.6rem;
    --row-thumb-placeholder-size: 1.25rem;
    display: flex;
    align-items: stretch;
    gap: 0.4rem;
    padding: 0 0.25rem;
    border-bottom: 1px solid var(--rule-soft);
    border-left: 2px solid transparent;
    border-top: 2px solid transparent;
    transition: background 120ms ease, border-color 120ms ease, opacity 120ms ease;
  }

  .audio-queue-shell.is-compact .aq-row {
    --row-thumb-width: 3rem;
    --row-thumb-placeholder-size: 1.1rem;
  }

  .aq-row:last-child {
    border-bottom: 2px solid transparent;
  }

  .aq-row.is-current {
    background: var(--paper);
    border-left-color: var(--accent);
  }

  .audio-queue-shell.is-compact .aq-row.is-current {
    background: var(--paper-deep);
  }

  .aq-row.is-dragging {
    opacity: 0.45;
  }

  .aq-row.is-drop-before {
    border-top-color: var(--accent);
  }

  .aq-row.is-drop-after {
    border-bottom-color: var(--accent);
  }

  .aq-drag-handle {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    align-self: center;
    color: var(--ink-faint);
    cursor: grab;
    touch-action: none;
    flex-shrink: 0;
    padding: 0.1rem;
  }

  .aq-drag-handle:active {
    cursor: grabbing;
  }

  .aq-pos {
    align-self: center;
    width: 1.35rem;
    text-align: right;
    font-family: var(--mono);
    font-size: 0.75rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink-faint);
    flex-shrink: 0;
  }

  .aq-row.is-current .aq-pos {
    color: var(--accent);
    font-weight: 700;
  }

  .aq-episode-btn {
    flex: 1 1 0;
    min-width: 0;
    display: flex;
    align-items: stretch;
    gap: 0.55rem;
    padding: 0 0.35rem 0 0;
    background: transparent;
    border: none;
    border-radius: 2px;
    color: var(--ink);
    font-family: var(--serif);
    text-align: left;
    cursor: pointer;
  }

  .aq-episode-btn:hover {
    background: color-mix(in srgb, var(--paper) 65%, transparent);
  }

  .audio-queue-shell.is-compact .aq-episode-btn:hover {
    background: var(--paper-deep);
  }

  .aq-episode-btn:hover .aq-episode-title {
    color: var(--accent);
  }

  .aq-episode-btn:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  .aq-episode-text {
    display: flex;
    flex-direction: column;
    justify-content: center;
    gap: 0.12rem;
    min-width: 0;
    flex: 1;
    padding-block: 0.66rem;
  }

  .audio-queue-shell.is-compact .aq-episode-text {
    padding-block: 0.5rem;
  }

  .aq-episode-title {
    font-family: var(--display);
    font-size: 0.94rem;
    line-height: 1.28;
    color: var(--ink);
    overflow: hidden;
    text-overflow: ellipsis;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow-wrap: break-word;
  }

  .audio-queue-shell.is-compact .aq-episode-title {
    font-size: 0.88rem;
    -webkit-line-clamp: 1;
    line-clamp: 1;
  }

  .aq-row.is-current .aq-episode-title {
    font-weight: 600;
  }

  .aq-episode-meta {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.15rem 0.4rem;
    font-size: 0.76rem;
    color: var(--ink-faint);
    min-width: 0;
  }

  .aq-episode-feed-wrap {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    min-width: 0;
    max-width: 15.5rem;
  }

  .aq-episode-feed {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    min-width: 0;
  }

  .aq-episode-dur {
    font-family: var(--mono);
    font-size: 0.72rem;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }

  .aq-now-badge {
    font-family: var(--mono);
    font-size: 0.67rem;
    letter-spacing: 0.05em;
    text-transform: uppercase;
    color: var(--accent);
    font-weight: 600;
  }

  .aq-row-actions {
    display: inline-flex;
    align-items: center;
    align-self: center;
    gap: 0.15rem;
    flex-shrink: 0;
    padding-block: 0.38rem;
  }

  .aq-action-btn {
    min-width: 26px;
    min-height: 26px;
    padding: 0.15rem 0.34rem;
    font-family: var(--mono);
    font-size: 0.78rem;
    line-height: 1;
  }

  @media (pointer: coarse) {
    .aq-header-actions .btn,
    .aq-episode-btn,
    .aq-action-btn,
    .aq-close-btn {
      min-height: 44px;
    }
    .aq-action-btn,
    .aq-close-btn {
      min-width: 44px;
    }
    .aq-drag-handle {
      min-width: 36px;
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    .audio-queue-shell:not(.is-compact) {
      padding: 0.7rem 0.75rem;
    }
    .aq-row {
      --row-thumb-width: 3rem;
      --row-thumb-placeholder-size: 1.1rem;
      flex-wrap: wrap;
      row-gap: 0;
    }
    .aq-row-actions {
      width: 100%;
      justify-content: flex-end;
      padding: 0.3rem 0 0.38rem 1.75rem;
      border-top: 1px solid var(--rule-soft);
    }
  }
</style>
