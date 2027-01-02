<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { TocHeading } from '../../lib/utils/readerProse';
  import Icons from '../Icons.svelte';
  import ReaderFontControls from './ReaderFontControls.svelte';
  import ReaderTocList from './ReaderTocList.svelte';

  interface Props {
    hasVisibleToc: boolean;
    tocItems?: TocHeading[];
    activeTocId?: string | null;
    tocContent?: Snippet;
    coverUrl?: string | null;
    coverAlt?: string;
    showProseTools: boolean;
    fontSizeIdx: number;
    onAdjustFont: (delta: number) => void;
    isStarred: boolean;
    onToggleStar: () => void | Promise<void>;
    isInQueue: boolean;
    onToggleQueue: () => void | Promise<void>;
    editMetadataHref?: string | null;
    historyHref?: string | null;
    isFinished: boolean;
    compareHref?: string | null;
    railLinksExtra?: Snippet;
  }

  let {
    hasVisibleToc,
    tocItems = [],
    activeTocId = null,
    tocContent,
    coverUrl = null,
    coverAlt = '',
    showProseTools,
    fontSizeIdx,
    onAdjustFont,
    isStarred,
    onToggleStar,
    isInQueue,
    onToggleQueue,
    editMetadataHref = null,
    historyHref = null,
    isFinished,
    compareHref = null,
    railLinksExtra,
  }: Props = $props();

  let coverFailed = $state(false);
  $effect(() => {
    void coverUrl;
    coverFailed = false;
  });
</script>

<aside class="reader-rail" aria-label="Reader tools">
  {#if coverUrl && !coverFailed}
    <div class="reader-rail-group reader-rail-cover-group">
      <img
        class="reader-rail-cover"
        src={coverUrl}
        alt={coverAlt}
        loading="lazy"
        decoding="async"
        onerror={() => {
          coverFailed = true;
        }}
      />
    </div>
  {/if}

  {#if hasVisibleToc}
    <div class="reader-rail-group">
      <div class="reader-rail-title">Contents</div>
      {#if tocContent}
        {@render tocContent()}
      {:else}
        <ReaderTocList items={tocItems} activeId={activeTocId} />
      {/if}
    </div>
  {/if}

  {#if showProseTools}
    <div class="reader-rail-group">
      <div class="reader-rail-title">Text Size</div>
      <ReaderFontControls {fontSizeIdx} {onAdjustFont} />
    </div>
  {/if}

  <div class="reader-rail-group">
    <div class="reader-rail-title">Actions</div>
    <div class="reader-rail-actions">
      <button
        type="button"
        class="rail-icon-btn"
        class:is-starred={isStarred}
        title={isStarred ? 'Unstar' : 'Star'}
        aria-label={isStarred ? 'Unstar' : 'Star'}
        onclick={() => void onToggleStar()}
      >
        {isStarred ? '★' : '☆'}
      </button>
      <button
        type="button"
        class="rail-icon-btn"
        title={isInQueue ? 'Remove from Queue' : 'Add to Queue'}
        aria-label={isInQueue ? 'Remove from Queue' : 'Add to Queue'}
        onclick={() => void onToggleQueue()}
      >
        <Icons name={isInQueue ? 'queue_check' : 'queue_add'} />
      </button>
      {#if editMetadataHref}
        <a
          class="rail-icon-btn"
          href={editMetadataHref}
          title="Edit metadata"
          aria-label="Edit metadata"
        >
          <Icons name="pencil" />
        </a>
      {/if}
      <button
        type="button"
        class="rail-icon-btn"
        title="Back to top"
        aria-label="Back to top"
        onclick={() => window.scrollTo({ top: 0, behavior: 'smooth' })}
      >
        <Icons name="top_arrow" />
      </button>
    </div>

    {#if historyHref || (isFinished && compareHref) || railLinksExtra}
      <div class="reader-rail-links">
        {#if historyHref}
          <a class="reader-rail-link" href={historyHref}>History &amp; Lists →</a>
        {/if}
        {@render railLinksExtra?.()}
        {#if isFinished && compareHref}
          <a class="reader-rail-link" href={compareHref}>Compare →</a>
        {/if}
      </div>
    {/if}
  </div>
</aside>

<style>
  .reader-rail {
    position: sticky;
    top: 1.5rem;
    max-height: calc(100dvh - 3rem);
    overflow-y: auto;
    font-size: 0.8rem;
    color: var(--ink-soft);
    padding-left: 1rem;
    border-left: 1px solid var(--rule-soft);
  }

  .reader-rail-group + .reader-rail-group {
    margin-top: 1.25rem;
  }

  .reader-rail-cover {
    display: block;
    width: 100%;
    max-width: 9rem;
    height: auto;
    border: 1px solid var(--rule);
    border-radius: 2px;
    box-shadow: 0 4px 14px var(--shadow-art);
    background: var(--paper-deep);
  }

  .reader-rail-title {
    font-size: 0.68rem;
    font-weight: 700;
    letter-spacing: 0.11em;
    text-transform: uppercase;
    color: var(--ink-faint);
    margin: 0 0 0.45rem;
  }

  .reader-rail-actions {
    display: flex;
    gap: 0.35rem;
  }

  .rail-icon-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 32px;
    height: 32px;
    border: 1px solid var(--rule);
    background: var(--paper-deep);
    color: var(--ink-soft);
    border-radius: 2px;
    text-decoration: none;
    cursor: pointer;
  }

  .rail-icon-btn.is-starred {
    color: var(--star-color);
  }

  .reader-rail-links {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 0.45rem;
    margin-top: 0.55rem;
  }

  .reader-rail-links :global(.reader-rail-link) {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    font-size: 0.78rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .reader-rail-links :global(.reader-rail-link-btn) {
    background: none;
    border: none;
    padding: 0;
    gap: 0.3rem;
    align-items: baseline;
    text-align: left;
    cursor: pointer;
    font-family: inherit;
  }

  .reader-rail-links :global(.reader-rail-link-btn:disabled) {
    opacity: 0.6;
    cursor: wait;
  }

  @media (pointer: coarse) {
    .rail-icon-btn {
      min-width: 44px;
      min-height: 44px;
    }
    .reader-rail-links :global(.reader-rail-link) {
      min-height: 44px;
    }
  }

  .reader-rail-links :global(.reader-rail-link:hover) {
    color: var(--link);
    text-decoration: underline;
  }
</style>
