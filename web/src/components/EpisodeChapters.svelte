<script lang="ts">
  import type { PodcastChapter } from '../lib/api/types';
  import { formatChapterTimestamp } from '../lib/utils/chapters';
  import { safePublicHttpHref, stripMathDelimiters } from '../lib/utils/format';

  const COLLAPSED_LIMIT = 10;

  interface Props {
    itemId?: string;
    chapters: PodcastChapter[];
    activeIndex?: number;
    isPlaying?: boolean;
    onSelectChapter: (chapter: PodcastChapter, index: number, triggerEl: HTMLElement) => void;
  }

  let {
    itemId,
    chapters,
    activeIndex = -1,
    isPlaying = false,
    onSelectChapter,
  }: Props = $props();

  let expanded = $state(false);
  let failedThumbs = $state<Set<string>>(new Set());

  let resetKey = $derived(
    itemId ?? chapters.map((c) => `${c.start_ms}:${c.title}`).join('|'),
  );

  $effect(() => {
    void resetKey;
    expanded = false;
    failedThumbs = new Set();
  });

  function markThumbFailed(url: string): void {
    if (failedThumbs.has(url)) return;
    failedThumbs = new Set([...failedThumbs, url]);
  }

  let hasOverflow = $derived(chapters.length > COLLAPSED_LIMIT);
  let showAll = $derived(expanded || !hasOverflow || activeIndex >= COLLAPSED_LIMIT);
  let visibleChapters = $derived(showAll ? chapters : chapters.slice(0, COLLAPSED_LIMIT));
</script>

{#if chapters.length > 0}
  <section class="episode-chapters" aria-label="Episode chapters">
    <div class="episode-chapters-head">
      <div class="episode-chapters-title-group">
        <h3>Chapters</h3>
        <span class="list-count-badge">{chapters.length}</span>
      </div>
      {#if hasOverflow && activeIndex < COLLAPSED_LIMIT}
        <button
          type="button"
          class="link-btn"
          aria-expanded={expanded}
          onclick={() => {
            expanded = !expanded;
          }}
        >
          {expanded ? 'Show fewer' : `Show all ${chapters.length}`}
        </button>
      {/if}
    </div>

    <ol class="chapters-list">
      {#each visibleChapters as chapter, idx (`${chapter.start_ms}-${idx}`)}
        {@const isActive = idx === activeIndex}
        {@const cleanTitle = stripMathDelimiters(chapter.title)}
        {@const timestamp = formatChapterTimestamp(chapter.start_ms)}
        {@const thumbUrl = safePublicHttpHref(chapter.image_url)}
        {@const chapterHref = safePublicHttpHref(chapter.link)}
        {@const showThumb = Boolean(thumbUrl && !failedThumbs.has(thumbUrl))}
        {@const buttonLabel = isActive
          ? `Jump to ${timestamp}, ${cleanTitle} (${isPlaying ? 'currently playing' : 'currently paused'})`
          : `Jump to ${timestamp}, ${cleanTitle}`}
        <li class="chapter-row" class:is-active={isActive}>
          <button
            type="button"
            class="chapter-btn"
            aria-current={isActive ? 'true' : undefined}
            aria-label={buttonLabel}
            onclick={(e) => onSelectChapter(chapter, idx, e.currentTarget as HTMLElement)}
          >
            {#if showThumb && thumbUrl}
              <img
                class="chapter-thumb"
                src={thumbUrl}
                alt=""
                loading="lazy"
                referrerpolicy="no-referrer"
                onerror={() => markThumbFailed(thumbUrl)}
              />
            {/if}
            <span class="chapter-time">{timestamp}</span>
            <span class="chapter-title">{cleanTitle}</span>
            {#if isActive}
              <span class="chapter-status" aria-hidden="true">
                {isPlaying ? '▶ Playing' : '❚❚ Paused'}
              </span>
            {/if}
          </button>

          {#if chapterHref}
            <a
              class="chapter-ext-link btn btn-small btn-quiet"
              href={chapterHref}
              target="_blank"
              rel="noopener noreferrer"
              title={`Open link for ${cleanTitle}`}
              aria-label={`Open link for chapter ${cleanTitle} (opens in new tab)`}
            >
              ↗
            </a>
          {/if}
        </li>
      {/each}
    </ol>

    {#if hasOverflow && !showAll}
      <div class="episode-chapters-footer">
        <button
          type="button"
          class="btn btn-small btn-ghost"
          onclick={() => {
            expanded = true;
          }}
        >
          Show remaining {chapters.length - COLLAPSED_LIMIT} chapters
        </button>
      </div>
    {/if}
  </section>
{/if}

<style>
  .episode-chapters {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.85rem 1rem;
    margin: 0 0 1.5rem;
  }

  .episode-chapters-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.75rem;
    flex-wrap: wrap;
    padding-bottom: 0.5rem;
    margin-bottom: 0.45rem;
    border-bottom: 1px solid var(--rule);
  }

  .episode-chapters-title-group {
    display: inline-flex;
    align-items: center;
    gap: 0.5rem;
  }

  .episode-chapters-head h3 {
    font-family: var(--serif);
    font-weight: 600;
    font-size: 0.78rem;
    letter-spacing: 0.12em;
    text-transform: uppercase;
    color: var(--ink-soft);
    margin: 0;
  }

  .chapters-list {
    list-style: none;
    padding: 0;
    margin: 0;
    display: flex;
    flex-direction: column;
  }

  .chapter-row {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    border-bottom: 1px solid var(--rule-soft);
    border-left: 2px solid transparent;
    padding-left: 0.2rem;
    transition: background 120ms ease, border-color 120ms ease;
  }

  .chapter-row:last-child {
    border-bottom: none;
  }

  .chapter-row.is-active {
    background: var(--paper);
    border-left-color: var(--accent);
  }

  .chapter-btn {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
    gap: 0.65rem;
    padding: 0.42rem 0.45rem;
    min-height: 36px;
    background: transparent;
    border: none;
    color: var(--ink);
    font-family: var(--serif);
    font-size: 0.9rem;
    line-height: 1.35;
    text-align: left;
    cursor: pointer;
    border-radius: 2px;
  }

  .chapter-btn:hover {
    background: var(--paper);
  }

  .chapter-btn:hover .chapter-title {
    color: var(--accent);
  }

  .chapter-btn:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  .chapter-thumb {
    width: 1.85rem;
    height: 1.85rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    object-fit: cover;
    flex-shrink: 0;
  }

  .chapter-time {
    font-family: var(--mono);
    font-size: 0.78rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink-soft);
    min-width: 3.4rem;
    flex-shrink: 0;
  }

  .chapter-row.is-active .chapter-time {
    color: var(--accent);
    font-weight: 600;
  }

  .chapter-title {
    flex: 1;
    min-width: 0;
    overflow-wrap: break-word;
  }

  .chapter-row.is-active .chapter-title {
    font-weight: 600;
  }

  .chapter-status {
    font-family: var(--mono);
    font-size: 0.7rem;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--accent);
    white-space: nowrap;
    flex-shrink: 0;
  }

  .chapter-ext-link {
    flex-shrink: 0;
    color: var(--ink-soft);
    min-width: 28px;
    min-height: 28px;
  }

  .episode-chapters-footer {
    margin-top: 0.6rem;
    padding-top: 0.5rem;
    border-top: 1px solid var(--rule-soft);
  }

  @media (pointer: coarse) {
    .chapter-btn,
    .chapter-ext-link,
    .episode-chapters .link-btn {
      min-height: 44px;
    }
    .chapter-ext-link {
      min-width: 44px;
    }
  }

  @media (max-width: 600px) {
    .episode-chapters {
      padding: 0.7rem 0.75rem;
    }
    .chapter-btn {
      flex-wrap: wrap;
      row-gap: 0.2rem;
      column-gap: 0.5rem;
      font-size: 0.86rem;
    }
    .chapter-time {
      min-width: 3rem;
    }
    .chapter-title {
      flex: 1 1 10rem;
    }
    .chapter-status {
      flex-basis: 100%;
      padding-left: 3.5rem;
    }
  }
</style>
