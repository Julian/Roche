<script lang="ts">
  import { tick } from 'svelte';
  import type { Item } from '../lib/api/types';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { player } from '../lib/stores/player.svelte';
  import {
    computeRemainingSeconds,
    formatDuration,
    formatRemainingListeningTime,
    safeHttpHref,
    stripMathDelimiters,
  } from '../lib/utils/format';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    compact?: boolean;
    showHeader?: boolean;
    heading?: string;
    titleHtml?: Record<string, string>;
    onClose?: () => void;
    onAfterPlay?: () => void;
  }

  let {
    compact = false,
    showHeader = true,
    heading = 'Audio Up Next',
    titleHtml,
    onClose,
    onAfterPlay,
  }: Props = $props();

  let confirmingClear = $state(false);
  let busy = $state(false);
  let dragFromIdx = $state<number | null>(null);
  let dropTargetIdx = $state<number | null>(null);
  let failedThumbs = $state<Set<string>>(new Set());
  let clearBtnEl = $state<HTMLButtonElement | null>(null);
  let cancelClearBtnEl = $state<HTMLButtonElement | null>(null);

  let remainingSummary = $derived(
    formatRemainingListeningTime(audioQueue.remainingDurationSecs),
  );
  let canReorder = $derived(audioQueue.count > 1);
  let isQueuePlaying = $derived(
    Boolean(player.isPlaying && player.track && audioQueue.has(player.track.itemId)),
  );

  $effect(() => {
    if (audioQueue.count === 0) {
      confirmingClear = false;
    }
  });

  function openClearConfirm(): void {
    confirmingClear = true;
    void tick().then(() => {
      cancelClearBtnEl?.focus();
    });
  }

  function cancelClear(restoreFocus = false): void {
    confirmingClear = false;
    if (restoreFocus) {
      void tick().then(() => {
        clearBtnEl?.focus();
      });
    }
  }

  function handleShellKeyDown(e: KeyboardEvent): void {
    if (confirmingClear && e.key === 'Escape') {
      e.preventDefault();
      e.stopPropagation();
      cancelClear(true);
    }
  }

  function markThumbFailed(url: string): void {
    if (failedThumbs.has(url)) return;
    failedThumbs = new Set([...failedThumbs, url]);
  }

  function itemDurationLabel(item: Item): string | null {
    if (!item.duration || item.duration <= 0) return null;
    if (item.read_progress >= 0.03 && item.read_progress < 0.98 && !item.is_finished) {
      const rem = computeRemainingSeconds(item.duration, item.read_progress, item.is_finished);
      const remFmt = formatRemainingListeningTime(rem);
      if (remFmt) return remFmt;
    }
    return formatDuration(item.duration);
  }

  function resolveTitleHtml(itemId: string): string | null {
    return titleHtml?.[itemId] ?? audioQueue.titleHtml[itemId] ?? null;
  }

  function handlePlayEpisode(item: Item, triggerEl: HTMLElement): void {
    player.playItem(item, { triggerEl, titleHtml: resolveTitleHtml(item.id) });
    onAfterPlay?.();
  }

  function handlePlayQueue(triggerEl: HTMLElement): void {
    if (audioQueue.items.length === 0) return;
    const activeId = player.track?.itemId;
    const activeInQueue = activeId
      ? audioQueue.items.find((i) => i.id === activeId)
      : undefined;
    const target = activeInQueue ?? audioQueue.items[0];
    if (!target) return;
    player.playItem(target, { triggerEl, titleHtml: resolveTitleHtml(target.id) });
    onAfterPlay?.();
  }

  async function handleMove(fromIdx: number, toIdx: number): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await audioQueue.move(fromIdx, toIdx);
    } finally {
      busy = false;
    }
  }

  async function handleMoveToTop(entryId: string): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await audioQueue.moveToTop(entryId);
    } finally {
      busy = false;
    }
  }

  async function handleMoveToEnd(entryId: string): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await audioQueue.moveToEnd(entryId);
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

  async function handleConfirmClear(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      const ok = await audioQueue.clear();
      if (ok) {
        confirmingClear = false;
      }
    } finally {
      busy = false;
    }
  }

  function handleDragStart(e: DragEvent, idx: number): void {
    if (!canReorder) return;
    dragFromIdx = idx;
    dropTargetIdx = idx;
    if (e.dataTransfer) {
      e.dataTransfer.effectAllowed = 'move';
      e.dataTransfer.setData('text/plain', String(idx));
    }
  }

  function handleDragOver(e: DragEvent, idx: number): void {
    if (!canReorder || dragFromIdx === null) return;
    e.preventDefault();
    if (e.dataTransfer) {
      e.dataTransfer.dropEffect = 'move';
    }
    if (dropTargetIdx !== idx) {
      dropTargetIdx = idx;
    }
  }

  function handleDragLeave(idx: number): void {
    if (dropTargetIdx === idx) {
      dropTargetIdx = null;
    }
  }

  function handleDrop(e: DragEvent, targetIdx: number): void {
    if (!canReorder) return;
    e.preventDefault();
    const fromIdx = dragFromIdx;
    dragFromIdx = null;
    dropTargetIdx = null;
    if (fromIdx === null || fromIdx === targetIdx) return;
    void handleMove(fromIdx, targetIdx);
  }

  function handleDragEnd(): void {
    dragFromIdx = null;
    dropTargetIdx = null;
  }
</script>

<!-- svelte-ignore a11y_no_static_element_interactions -->
<div class="audio-queue-shell" class:is-compact={compact} onkeydown={handleShellKeyDown}>
  {#if showHeader}
    <div class="aq-header">
      <div class="aq-header-left">
        <h3 class="aq-heading">{heading}</h3>
        <span class="list-count-badge">{audioQueue.count}</span>
        {#if remainingSummary}
          <span class="aq-remaining">{remainingSummary}</span>
        {/if}
      </div>

      <div class="aq-header-actions">
        {#if audioQueue.count > 0 && !confirmingClear}
          <button
            type="button"
            class="btn btn-small btn-primary"
            onclick={(e) => handlePlayQueue(e.currentTarget as HTMLElement)}
          >
            <span aria-hidden="true">{isQueuePlaying ? '❚❚' : '▶'}</span>
            {isQueuePlaying ? 'Pause' : 'Play'}
          </button>
          <button
            bind:this={clearBtnEl}
            type="button"
            class="btn btn-small btn-ghost btn-danger-quiet"
            disabled={busy}
            onclick={openClearConfirm}
          >
            Clear
          </button>
        {:else if confirmingClear}
          <div class="aq-clear-confirm" role="group" aria-label="Confirm clear Up Next">
            <span class="aq-clear-prompt">Clear all {audioQueue.count}?</span>
            <button
              type="button"
              class="btn btn-small btn-danger"
              disabled={busy}
              onclick={() => void handleConfirmClear()}
            >
              Clear queue
            </button>
            <button
              bind:this={cancelClearBtnEl}
              type="button"
              class="btn btn-small btn-ghost"
              disabled={busy}
              onclick={() => cancelClear(true)}
            >
              Cancel
            </button>
          </div>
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
  {/if}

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
      Up Next is empty. Use <strong>Play Next</strong> or <strong>+ Up Next</strong> on any episode.
    </p>
  {:else}
    <ol class="audio-queue-list" aria-label="Ordered Up Next audio queue">
      {#each audioQueue.items as item, idx (item.id)}
        {@const isLoaded = player.isItemLoaded(item.id)}
        {@const isPlaying = player.isItemPlaying(item.id)}
        {@const plainTitle = stripMathDelimiters(item.title)}
        {@const plainFeed = item.feed_title ? stripMathDelimiters(item.feed_title).trim() : ''}
        {@const itemTitleHtml = resolveTitleHtml(item.id)}
        {@const durLabel = itemDurationLabel(item)}
        {@const thumbUrl = safeHttpHref(item.thumbnail_url)}
        {@const showThumb = Boolean(thumbUrl && !failedThumbs.has(thumbUrl))}
        {@const isDragging = dragFromIdx === idx}
        {@const isDropBefore =
          dropTargetIdx === idx && dragFromIdx !== null && dragFromIdx > idx}
        {@const isDropAfter =
          dropTargetIdx === idx && dragFromIdx !== null && dragFromIdx < idx}
        <li
          class="aq-row"
          class:is-current={isLoaded}
          class:is-dragging={isDragging}
          class:is-drop-before={isDropBefore}
          class:is-drop-after={isDropAfter}
          draggable={canReorder && !busy}
          ondragstart={(e) => handleDragStart(e, idx)}
          ondragover={(e) => handleDragOver(e, idx)}
          ondragleave={() => handleDragLeave(idx)}
          ondrop={(e) => handleDrop(e, idx)}
          ondragend={handleDragEnd}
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
            onclick={(e) => handlePlayEpisode(item, e.currentTarget as HTMLElement)}
          >
            {#if showThumb && thumbUrl}
              <img
                class="aq-thumb"
                src={thumbUrl}
                alt=""
                loading="lazy"
                referrerpolicy="no-referrer"
                onerror={() => markThumbFailed(thumbUrl)}
              />
            {/if}
            <span class="aq-episode-text">
              <span class="aq-episode-title">
                <MathTitle html={itemTitleHtml} text={item.title} />
              </span>
              <span class="aq-episode-meta">
                {#if plainFeed}
                  <span class="aq-episode-feed-wrap">
                    <FeedFavicon
                      title={plainFeed}
                      siteUrl={item.feed_site_url}
                      url={item.feed_url}
                      itemUrl={item.url}
                      imageUrl={item.feed_thumbnail_url}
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

  .aq-clear-confirm {
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .aq-clear-prompt {
    font-size: 0.78rem;
    color: var(--ink-soft);
    margin-right: 0.15rem;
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
    display: flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0.38rem 0.25rem;
    border-bottom: 1px solid var(--rule-soft);
    border-left: 2px solid transparent;
    border-top: 2px solid transparent;
    transition: background 120ms ease, border-color 120ms ease, opacity 120ms ease;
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
    color: var(--ink-faint);
    cursor: grab;
    flex-shrink: 0;
    padding: 0.1rem;
  }

  .aq-drag-handle:active {
    cursor: grabbing;
  }

  .aq-pos {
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
    align-items: center;
    gap: 0.55rem;
    padding: 0.28rem 0.35rem;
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

  .aq-thumb {
    width: 2.3rem;
    height: 2.3rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    object-fit: cover;
    flex-shrink: 0;
    display: block;
  }

  .audio-queue-shell.is-compact .aq-thumb {
    width: 2rem;
    height: 2rem;
  }

  .aq-episode-text {
    display: flex;
    flex-direction: column;
    gap: 0.12rem;
    min-width: 0;
    flex: 1;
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
    gap: 0.15rem;
    flex-shrink: 0;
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
      display: none;
    }
  }

  @media (max-width: 600px) {
    .audio-queue-shell:not(.is-compact) {
      padding: 0.7rem 0.75rem;
    }
    .aq-row {
      flex-wrap: wrap;
      row-gap: 0.25rem;
    }
    .aq-row-actions {
      width: 100%;
      justify-content: flex-end;
      padding-left: 1.75rem;
    }
  }
</style>
