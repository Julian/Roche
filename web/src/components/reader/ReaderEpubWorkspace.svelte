<script lang="ts">
  import { untrack } from 'svelte';
  import {
    findFragmentElementInProse,
    type EpubReaderController,
  } from '../../lib/utils/epubController.svelte';
  import { findNearestTextMatch } from '../../lib/utils/epubReader';
  import Icons from '../Icons.svelte';

  const SKIP_HIGHLIGHT_ANCESTOR_SELECTOR = 'math, script, style, noscript, textarea';

  interface Props {
    epub: EpubReaderController;
    onReupload?: () => void;
    proseEl?: HTMLElement | null;
    chapterRegionEl?: HTMLElement | null;
  }

  let {
    epub,
    onReupload,
    proseEl = $bindable<HTMLElement | null>(null),
    chapterRegionEl = $bindable<HTMLElement | null>(null),
  }: Props = $props();

  $effect(() => {
    const el = proseEl;
    untrack(() => epub.setProseElement(el));
    if (!el) return undefined;
    const onClick = (e: MouseEvent) => {
      epub.handleProseClick(e);
    };
    el.addEventListener('click', onClick);
    return () => {
      el.removeEventListener('click', onClick);
      untrack(() => epub.setProseElement(null));
    };
  });

  // Track visible TOC subsection anchors in the active chapter via IntersectionObserver so
  // nested Contents entries stay highlighted as the reader scrolls through multi-section chapters.
  $effect(() => {
    const el = proseEl;
    const chapter = epub.chapter;
    const toc = epub.toc;
    if (!el || !chapter || epub.chapterLoading || typeof IntersectionObserver === 'undefined') {
      return undefined;
    }
    const chapterFragments: Array<{ fragment: string; target: HTMLElement }> = [];
    const seen = new Set<string>();
    for (const entry of toc) {
      if (entry.spine_index !== chapter.spine_index || !entry.fragment) continue;
      if (seen.has(entry.fragment)) continue;
      seen.add(entry.fragment);
      const target = findFragmentElementInProse(el, entry.fragment);
      if (target) {
        chapterFragments.push({ fragment: entry.fragment, target });
      }
    }
    if (chapterFragments.length === 0) return undefined;

    const fragmentByEl = new Map<Element, string>(
      chapterFragments.map((item) => [item.target, item.fragment]),
    );
    const observer = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (entry.isIntersecting) {
            const frag = fragmentByEl.get(entry.target);
            if (frag) {
              untrack(() => epub.setActiveTocFragment(frag));
            }
            break;
          }
        }
      },
      { rootMargin: '-15% 0px -70% 0px' },
    );
    for (const item of chapterFragments) {
      observer.observe(item.target);
    }
    return () => observer.disconnect();
  });

  // Safely highlight & scroll to the occurrence closest to `charOffset` across text nodes
  // (including phrases spanning inline elements like <em>/<a>), skipping MathML/script ancestors,
  // and cleanly restoring original Text nodes on cleanup.
  $effect(() => {
    const el = proseEl;
    const highlight = epub.activeSearchHighlight;
    const chapter = epub.chapter;
    const loading = epub.chapterLoading;
    if (
      !el ||
      !highlight ||
      !chapter ||
      loading ||
      chapter.spine_index !== highlight.spineIndex ||
      chapter.spine_index !== epub.activeSpineIndex
    ) {
      return undefined;
    }
    // Depend explicitly on rendered HTML + request sequence so repeat hits in the same chapter run.
    void chapter.html;
    void highlight.seq;

    const eligibleNodes: Text[] = [];
    const textSegments: string[] = [];
    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    let current = walker.nextNode();
    while (current) {
      const textNode = current as Text;
      const parentEl = textNode.parentElement;
      if (
        textNode.data.length > 0 &&
        parentEl &&
        !parentEl.closest(SKIP_HIGHLIGHT_ANCESTOR_SELECTOR)
      ) {
        eligibleNodes.push(textNode);
        textSegments.push(textNode.data);
      }
      current = walker.nextNode();
    }

    const slices = findNearestTextMatch(textSegments, highlight.query, highlight.charOffset);
    if (slices.length === 0) {
      untrack(() => epub.handleSearchHighlightMissing());
      return undefined;
    }

    const restorations: Array<() => void> = [];
    let firstMark: HTMLElement | null = null;

    for (const slice of slices) {
      const targetNode = eligibleNodes[slice.nodeIndex];
      const parent = targetNode?.parentNode;
      if (!targetNode || !parent) continue;
      const originalData = targetNode.data;
      const before = document.createTextNode(originalData.slice(0, slice.start));
      const mark = document.createElement('mark');
      mark.className = 'epub-search-mark';
      mark.textContent = originalData.slice(slice.start, slice.end);
      const after = document.createTextNode(originalData.slice(slice.end));

      const frag = document.createDocumentFragment();
      if (before.data) frag.appendChild(before);
      frag.appendChild(mark);
      if (after.data) frag.appendChild(after);
      parent.replaceChild(frag, targetNode);

      if (!firstMark) {
        firstMark = mark;
      }

      restorations.push(() => {
        if (!mark.isConnected || !mark.parentNode) return;
        const p = mark.parentNode;
        if (before.parentNode === p) p.removeChild(before);
        if (after.parentNode === p) p.removeChild(after);
        p.replaceChild(document.createTextNode(originalData), mark);
      });
    }

    if (firstMark && typeof firstMark.scrollIntoView === 'function') {
      firstMark.scrollIntoView({ behavior: highlight.scrollBehavior, block: 'center' });
    }

    return () => {
      for (let i = restorations.length - 1; i >= 0; i -= 1) {
        restorations[i]!();
      }
    };
  });
</script>

<div class="sr-only" role="status" aria-live="polite">{epub.liveAnnouncement}</div>

<section
  bind:this={chapterRegionEl}
  class="epub-chapter-region"
  tabindex="-1"
  aria-label={epub.chapterTitle || 'Book chapter'}
>
  {#if epub.errorMsg}
    <div class="epub-error-card" role="alert">
      <p>{epub.errorMsg}</p>
      <div class="epub-error-actions">
        <button
          type="button"
          class="btn btn-small btn-ghost"
          onclick={() => void epub.retryPackage()}
        >
          Retry
        </button>
        {#if onReupload}
          <button type="button" class="btn btn-small btn-ghost" onclick={onReupload}>
            Upload EPUB…
          </button>
        {/if}
      </div>
    </div>
  {:else if epub.loading && !epub.pkg}
    <p class="empty" role="status">Loading book…</p>
  {:else if epub.chapterError}
    <div class="epub-error-card" role="alert">
      <p>{epub.chapterError}</p>
      <div class="epub-error-actions">
        {#if epub.spine.length > 0}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => void epub.retryCurrentChapter()}
          >
            Retry Chapter
          </button>
        {/if}
        {#if onReupload}
          <button type="button" class="btn btn-small btn-ghost" onclick={onReupload}>
            Upload EPUB…
          </button>
        {/if}
      </div>
    </div>
  {:else if epub.chapter}
    <div
      bind:this={proseEl}
      class="reader-prose reader-epub-prose"
      class:is-chapter-loading={epub.chapterLoading}
      aria-busy={epub.chapterLoading}
    >
      {@html epub.chapter.html}
    </div>

    {#if epub.prevSpineIndex !== null || epub.nextSpineIndex !== null}
      <nav class="epub-chapter-nav" aria-label="Chapter navigation">
        <div class="epub-chapter-nav-slot">
          {#if epub.prevSpineIndex !== null}
            <button
              type="button"
              class="btn btn-ghost epub-turn-btn"
              disabled={epub.chapterLoading}
              onclick={epub.goToPrevChapter}
            >
              <Icons name="chevron_left" size={15} />
              <span class="epub-turn-text">
                <span class="epub-turn-dir">Previous</span>
                {#if epub.prevChapterTitle}
                  <span class="epub-turn-title">{epub.prevChapterTitle}</span>
                {/if}
              </span>
            </button>
          {/if}
        </div>

        <div class="epub-chapter-nav-slot epub-chapter-nav-next">
          {#if epub.nextSpineIndex !== null}
            <button
              type="button"
              class="btn btn-primary epub-turn-btn"
              disabled={epub.chapterLoading}
              onclick={epub.goToNextChapter}
            >
              <span class="epub-turn-text">
                <span class="epub-turn-dir">Next</span>
                {#if epub.nextChapterTitle}
                  <span class="epub-turn-title">{epub.nextChapterTitle}</span>
                {/if}
              </span>
              <Icons name="chevron_right" size={15} />
            </button>
          {/if}
        </div>
      </nav>
    {/if}
  {:else if epub.chapterLoading}
    <p class="empty" role="status">Loading chapter…</p>
  {/if}
</section>

{#if epub.canGoBack}
  <div class="epub-floating-return">
    <button
      type="button"
      class="btn btn-small btn-ghost epub-floating-return-btn"
      aria-label={
        epub.lastJumpLabel ? `Back to ${epub.lastJumpLabel}` : 'Back to previous location'
      }
      onclick={epub.goBackJump}
    >
      <Icons name="jump_back" size={14} />
      <span class="epub-floating-return-label">
        Back{epub.lastJumpLabel ? ` to ${epub.lastJumpLabel}` : ''}
      </span>
    </button>
  </div>
{/if}

<style>
  .epub-chapter-region:focus:not(:focus-visible) {
    outline: none;
  }

  .reader-epub-prose.is-chapter-loading {
    opacity: 0.55;
    transition: opacity 120ms ease;
  }

  .epub-error-card {
    padding: 1rem 1.2rem;
    border: 1px solid var(--rule);
    background: var(--paper-deep);
    border-radius: 2px;
    margin: 1rem 0;
  }

  .epub-error-card p {
    margin: 0 0 0.7rem;
    color: var(--status-danger);
  }

  .epub-error-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  .epub-chapter-nav {
    display: flex;
    flex-wrap: wrap;
    align-items: stretch;
    justify-content: space-between;
    gap: 0.75rem;
    margin: 2.25rem 0 0.5rem;
    padding-top: 1.25rem;
    border-top: 1px solid var(--rule);
  }

  .epub-chapter-nav-slot {
    flex: 1 1 12rem;
    min-width: 0;
    display: flex;
  }

  .epub-chapter-nav-next {
    justify-content: flex-end;
  }

  .epub-turn-btn {
    display: inline-flex;
    align-items: center;
    gap: 0.5rem;
    max-width: 100%;
    padding: 0.55rem 0.9rem;
    text-align: left;
  }

  .epub-chapter-nav-next .epub-turn-btn {
    text-align: right;
  }

  .epub-turn-text {
    display: flex;
    flex-direction: column;
    min-width: 0;
    gap: 0.1rem;
  }

  .epub-turn-dir {
    font-family: var(--mono);
    font-size: 0.68rem;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    opacity: 0.85;
  }

  .epub-turn-title {
    font-family: var(--display);
    font-size: 0.92rem;
    line-height: 1.25;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .epub-floating-return {
    position: fixed;
    right: 1.25rem;
    bottom: calc(var(--bottom-dock-height, 0px) + 1.25rem);
    z-index: 60;
    max-width: min(20rem, calc(100vw - 2rem));
  }

  .epub-floating-return-btn {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    max-width: 100%;
    background: var(--paper-deep);
    border-color: var(--control-border);
    box-shadow: 0 6px 20px var(--shadow-art);
  }

  .epub-floating-return-label {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  @media (pointer: coarse) {
    .epub-floating-return-btn {
      min-height: 44px;
    }
  }

  @media (max-width: 560px) {
    .epub-chapter-nav-slot {
      flex: 1 1 100%;
    }

    .epub-turn-btn {
      width: 100%;
      justify-content: space-between;
    }
  }

  @media print {
    .epub-floating-return {
      display: none;
    }
  }
</style>
