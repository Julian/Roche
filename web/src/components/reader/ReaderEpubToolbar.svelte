<script lang="ts">
  import { endpoints } from '../../lib/api/endpoints';
  import type { EpubLinearPosition } from '../../lib/utils/epubReader';
  import Icons from '../Icons.svelte';

  interface Props {
    epubMediaId: string;
    chapterTitle: string;
    linearPosition: EpubLinearPosition | null;
    bookProgressPct: number;
    remainingMinutes: number | null;
    canGoPrev: boolean;
    canGoNext: boolean;
    canGoBack: boolean;
    lastJumpLabel: string | null;
    searchOpen: boolean;
    loading: boolean;
    onPrev: () => void;
    onNext: () => void;
    onGoBack: () => void;
    onToggleSearch: () => void;
    searchBtnEl?: HTMLButtonElement | null;
  }

  let {
    epubMediaId,
    chapterTitle,
    linearPosition,
    bookProgressPct,
    remainingMinutes,
    canGoPrev,
    canGoNext,
    canGoBack,
    lastJumpLabel,
    searchOpen,
    loading,
    onPrev,
    onNext,
    onGoBack,
    onToggleSearch,
    searchBtnEl = $bindable<HTMLButtonElement | null>(null),
  }: Props = $props();
</script>

<div class="reader-epub-toolbar" role="region" aria-label="Book navigation">
  <div class="epub-toolbar-meta">
    {#if linearPosition}
      <span class="epub-pos-count">{linearPosition.current} / {linearPosition.total}</span>
    {/if}
    {#if chapterTitle}
      <span class="epub-chapter-label" title={chapterTitle}>{chapterTitle}</span>
    {/if}
    <span class="epub-progress-stat">{bookProgressPct}%</span>
    {#if remainingMinutes !== null && remainingMinutes > 0}
      <span class="epub-remaining-stat">~{remainingMinutes} min left</span>
    {/if}
  </div>

  <div class="epub-toolbar-controls">
    {#if canGoBack}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        aria-label={lastJumpLabel ? `Back to ${lastJumpLabel}` : 'Back to previous location'}
        title={lastJumpLabel ? `Return to ${lastJumpLabel}` : 'Return to previous location'}
        onclick={onGoBack}
      >
        <Icons name="jump_back" size={14} />
        <span>Back</span>
      </button>
    {/if}

    <div class="segmented-switch epub-nav-switch" role="group" aria-label="Chapter controls">
      <button
        type="button"
        class="segmented-btn"
        title="Previous chapter"
        disabled={loading || !canGoPrev}
        onclick={onPrev}
      >
        <Icons name="chevron_left" size={14} />
        <span>Prev<span class="sr-only">{' '}chapter</span></span>
      </button>
      <button
        type="button"
        class="segmented-btn"
        title="Next chapter"
        disabled={loading || !canGoNext}
        onclick={onNext}
      >
        <span>Next<span class="sr-only">{' '}chapter</span></span>
        <Icons name="chevron_right" size={14} />
      </button>
    </div>

    <button
      bind:this={searchBtnEl}
      type="button"
      class="btn btn-small btn-ghost"
      class:is-active={searchOpen}
      aria-expanded={searchOpen}
      aria-controls="reader-epub-search"
      disabled={loading}
      onclick={onToggleSearch}
    >
      <Icons name="search" size={14} />
      <span>Search</span>
    </button>

    <a
      class="epub-download-link"
      href={endpoints.media.url(epubMediaId)}
      download
      title="Download EPUB file"
      data-native-nav="1"
    >
      <Icons name="download" size={14} />
      <span><span class="sr-only">Download{' '}</span>EPUB</span>
    </a>
  </div>
</div>

<style>
  .reader-epub-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 1rem;
    margin: 0 0 1.25rem;
    padding-bottom: 0.7rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .epub-toolbar-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: 0.35rem 0.6rem;
    min-width: 0;
    flex: 1 1 13rem;
    font-size: 0.84rem;
    color: var(--ink-soft);
  }

  .epub-pos-count,
  .epub-progress-stat,
  .epub-remaining-stat {
    font-family: var(--mono);
    font-size: 0.76rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink-faint);
    white-space: nowrap;
  }

  .epub-chapter-label {
    font-family: var(--display);
    color: var(--ink);
    min-width: 0;
    max-width: min(24rem, 100%);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .epub-toolbar-controls {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
  }

  .epub-nav-switch :global(.segmented-btn) {
    display: inline-flex;
    align-items: center;
    gap: 0.22rem;
  }

  .epub-toolbar-controls .btn.is-active {
    border-color: var(--accent);
    color: var(--accent);
  }

  .epub-download-link {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    font-size: 0.82rem;
    color: var(--link);
    text-decoration: none;
    padding: 0.2rem 0.35rem;
    white-space: nowrap;
  }

  .epub-download-link:hover {
    color: var(--link-hover);
    text-decoration: underline;
  }

  @media (pointer: coarse) {
    .epub-toolbar-controls :global(.btn),
    .epub-toolbar-controls :global(.segmented-btn),
    .epub-download-link {
      min-height: 44px;
    }
  }
</style>
