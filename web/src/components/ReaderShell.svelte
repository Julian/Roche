<script lang="ts">
  import { onMount, type Snippet } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { ItemDetail, Tag } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { processReaderProse, type TocHeading } from '../lib/utils/readerProse';
  import {
    MAX_READER_FONT,
    MIN_READER_FONT,
    READER_AUTO_FINISH_FRAC,
    READER_SHORT_DWELL_MS,
    computeScrollProgress,
    handleReaderKeyDown,
    loadReaderFontSize,
    saveReaderFontSize,
  } from '../lib/utils/readerProgress';
  import Icons from './Icons.svelte';

  interface Props {
    loading: boolean;
    ready: boolean;
    loadingLabel?: string;
    errorMsg: string | null;
    showProgressBar?: boolean;
    articleItemId: string;
    isBoardReader?: boolean;
    pdfMode?: 'extracted' | 'pdf' | 'split' | null;
    hideToc?: boolean;
    showProseTools: boolean;
    proseEl?: HTMLElement | null;
    contentHtml?: string | null;
    headingPrefix?: string;
    fallbackTitle?: string | null;
    backHref: string;
    backLabel: string;
    isStarred: boolean;
    starLabel?: string;
    starDisabled?: boolean;
    onToggleStar: () => void | Promise<void>;
    isInQueue: boolean;
    queueDisabled?: boolean;
    queueButtonLabel?: string;
    inQueueButtonLabel?: string;
    queueButtonTitle?: string;
    onToggleQueue: () => void | Promise<void>;
    isFinished: boolean;
    isDismissed: boolean;
    finishedLabel?: string;
    markFinishedLabel?: string;
    restoreLabel?: string;
    endPrompt?: string | null;
    triageDisabled?: boolean;
    canRank?: boolean;
    compareHref?: string | null;
    historyHref?: string | null;
    editMetadataHref?: string | null;
    onFinishToggle: (rankAfter: boolean) => void | Promise<void>;
    onToggleDismiss: () => void | Promise<void>;
    canAutoTrackScroll: () => boolean;
    hasDwellContent: () => boolean;
    onAutoFinish: () => void | Promise<void>;
    onScrollFraction?: (frac: number, maxScroll: number) => void;
    onFlushProgress?: (keepalive: boolean) => void;
    getDiscussionHref?: () => string | null;
    tags?: Tag[];
    tagItemId?: string | null;
    tagInputId?: string;
    onTagsUpdated?: (tags: Tag[], updatedDetail?: ItemDetail) => void;
    crumbMeta?: Snippet;
    title: Snippet;
    metaItems?: Snippet;
    quickToolsBefore?: Snippet;
    compactToolsExtra?: Snippet;
    railLinksExtra?: Snippet;
    children: Snippet;
  }

  let {
    loading,
    ready,
    loadingLabel = 'Loading reader…',
    errorMsg,
    showProgressBar = true,
    articleItemId,
    isBoardReader = false,
    pdfMode = null,
    hideToc = false,
    showProseTools,
    proseEl = null,
    contentHtml = null,
    headingPrefix = 'sec',
    fallbackTitle = null,
    backHref,
    backLabel,
    isStarred,
    starLabel = 'Star item',
    starDisabled = false,
    onToggleStar,
    isInQueue,
    queueDisabled = false,
    queueButtonLabel = '+ Queue',
    inQueueButtonLabel = '✓ In Queue',
    queueButtonTitle,
    onToggleQueue,
    isFinished,
    isDismissed,
    finishedLabel = '✓ Finished',
    markFinishedLabel = 'Mark Finished',
    restoreLabel = 'Put Back to Inbox',
    endPrompt = null,
    triageDisabled = false,
    canRank = false,
    compareHref = null,
    historyHref = null,
    editMetadataHref = null,
    onFinishToggle,
    onToggleDismiss,
    canAutoTrackScroll,
    hasDwellContent,
    onAutoFinish,
    onScrollFraction,
    onFlushProgress,
    getDiscussionHref,
    tags = [],
    tagItemId = null,
    tagInputId = 'reader-add-tag',
    onTagsUpdated,
    crumbMeta,
    title,
    metaItems,
    quickToolsBefore,
    compactToolsExtra,
    railLinksExtra,
    children,
  }: Props = $props();

  let fontSizeIdx = $state(1);
  let readPct = $state(0);
  let tocItems = $state<TocHeading[]>([]);
  let activeTocId = $state<string | null>(null);
  let newTagName = $state('');
  let tagBusy = $state(false);
  let shortDwellTimer: ReturnType<typeof setTimeout> | null = null;
  let unmounted = false;

  export function clearShortDwell(): void {
    if (shortDwellTimer !== null) {
      clearTimeout(shortDwellTimer);
      shortDwellTimer = null;
    }
  }

  export function resetReadPct(): void {
    readPct = 0;
  }

  export function recomputeReadPct(): number {
    if (typeof document === 'undefined' || typeof window === 'undefined') return 0;
    const snap = computeScrollProgress(
      window.scrollY,
      document.documentElement.scrollHeight,
      window.innerHeight,
    );
    readPct = snap.pct;
    return snap.maxScroll;
  }

  export function scheduleShortDwell(): void {
    clearShortDwell();
    if (unmounted) return;
    shortDwellTimer = setTimeout(() => {
      shortDwellTimer = null;
      if (unmounted || typeof document === 'undefined' || document.visibilityState !== 'visible') {
        return;
      }
      if (!canAutoTrackScroll() || !hasDwellContent()) return;
      const snap = computeScrollProgress(
        window.scrollY,
        document.documentElement.scrollHeight,
        window.innerHeight,
      );
      if (snap.isShortPage) {
        void onAutoFinish();
      }
    }, READER_SHORT_DWELL_MS);
  }

  function adjustFont(delta: number): void {
    fontSizeIdx = saveReaderFontSize(fontSizeIdx + delta);
  }

  $effect(() => {
    activeTocId = null;
    if (!proseEl || !contentHtml) {
      tocItems = [];
      return;
    }
    const result = processReaderProse(proseEl, {
      idPrefix: headingPrefix,
      getFallbackTitle: () => fallbackTitle,
      onYouTubeClick: (e, target) => {
        if (!smartTube.activeDevice) return;
        smartTube.handleYouTubeLinkClick(e, target);
      },
      onActiveHeadingChange: (id) => {
        activeTocId = id;
      },
    });
    tocItems = result.tocItems;
    return result.cleanup;
  });

  onMount(() => {
    fontSizeIdx = loadReaderFontSize();

    const onScroll = () => {
      const snap = computeScrollProgress(
        window.scrollY,
        document.documentElement.scrollHeight,
        window.innerHeight,
      );
      readPct = snap.pct;
      if (!canAutoTrackScroll() || snap.isShortPage) return;
      if (snap.frac >= READER_AUTO_FINISH_FRAC) {
        void onAutoFinish();
      } else {
        onScrollFraction?.(snap.frac, snap.maxScroll);
      }
    };

    const onPageHide = () => {
      onFlushProgress?.(true);
    };

    const onKeyDown = (e: KeyboardEvent) => {
      handleReaderKeyDown(e, {
        modalOpen: modals.anyOpen,
        showProseTools,
        adjustFont,
        onStar: () => void onToggleStar(),
        onQueue: () => void onToggleQueue(),
        onDismiss: () => void onToggleDismiss(),
        getDiscussionHref: () => getDiscussionHref?.() ?? null,
        onBack: () => router.navigate(backHref),
      });
    };

    window.addEventListener('scroll', onScroll, { passive: true });
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('pagehide', onPageHide);
    onScroll();

    return () => {
      onFlushProgress?.(true);
      unmounted = true;
      clearShortDwell();
      window.removeEventListener('scroll', onScroll);
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('pagehide', onPageHide);
    };
  });

  async function handleAddTag(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!tagItemId || !newTagName.trim() || tagBusy) return;
    tagBusy = true;
    try {
      const updated = await endpoints.items.addTag(tagItemId, { name: newTagName.trim() });
      newTagName = '';
      onTagsUpdated?.(updated.tags, updated);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to add tag.', { isError: true });
    } finally {
      tagBusy = false;
    }
  }

  async function handleRemoveTag(tagId: string): Promise<void> {
    if (!tagItemId || tagBusy) return;
    tagBusy = true;
    try {
      await endpoints.items.removeTag(tagItemId, tagId);
      onTagsUpdated?.(tags.filter((t) => t.id !== tagId));
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to remove tag.', {
        isError: true,
      });
    } finally {
      tagBusy = false;
    }
  }

  let hasVisibleToc = $derived(tocItems.length > 0 && !hideToc);
</script>

{#snippet sizeControls(withRoleGroup: boolean)}
  <div
    class="reader-size-controls"
    role={withRoleGroup ? 'group' : undefined}
    aria-label={withRoleGroup ? 'Text size' : undefined}
  >
    <button
      type="button"
      class="btn btn-small btn-ghost js-font-dec"
      title="Decrease text size"
      disabled={fontSizeIdx <= MIN_READER_FONT}
      onclick={() => adjustFont(-1)}
    >
      A−<span class="sr-only"> decrease text size</span>
    </button>
    <button
      type="button"
      class="btn btn-small btn-ghost js-font-inc"
      title="Increase text size"
      disabled={fontSizeIdx >= MAX_READER_FONT}
      onclick={() => adjustFont(1)}
    >
      A+<span class="sr-only"> increase text size</span>
    </button>
  </div>
{/snippet}

{#snippet tocList()}
  <ul class="reader-toc">
    {#each tocItems as heading (heading.id)}
      <li class:toc-sub={heading.level >= 4}>
        <a href={`#${heading.id}`} class:is-current={activeTocId === heading.id}>
          {heading.text}
        </a>
      </li>
    {/each}
  </ul>
{/snippet}

{#if showProgressBar}
  <progress class="reader-progress-bar" max="100" value={readPct} aria-hidden="true"></progress>
{/if}

{#if errorMsg}
  <div class="notice notice-error" role="alert">{errorMsg}</div>
{:else if loading && !ready}
  <p class="empty">{loadingLabel}</p>
{:else if ready}
  <div
    class="reader-layout"
    class:no-toc={!hasVisibleToc}
    data-pdf-mode={pdfMode ?? undefined}
  >
    <article
      class="reader-article"
      data-board-reader={isBoardReader ? '1' : undefined}
      data-item-id={articleItemId}
      data-reader-size={fontSizeIdx}
    >
      <div class="reader-crumb-row">
        <a class="reader-back-link" href={backHref}>← {backLabel}</a>
        <div class="flex-row flex-center">
          {@render crumbMeta?.()}
        </div>
      </div>

      <header class="reader-header">
        <div class="reader-title-row">
          <button
            type="button"
            class="btn btn-small btn-ghost reader-star-btn"
            class:is-starred={isStarred}
            aria-label={isStarred ? 'Remove star' : starLabel}
            aria-pressed={isStarred}
            disabled={starDisabled}
            onclick={() => void onToggleStar()}
          >
            {isStarred ? '★' : '☆'}
          </button>
          <h2>
            {@render title()}
          </h2>
        </div>

        <div class="reader-meta-row">
          <div class="flex-row flex-center text-faint">
            {#if isFinished}
              <span class="badge badge-finished">{finishedLabel}</span>
            {:else if isDismissed}
              <span class="badge badge-dismissed">Dismissed</span>
            {/if}
            {@render metaItems?.()}
          </div>

          <div class="reader-quick-tools">
            {@render quickToolsBefore?.()}
            <button
              type="button"
              class="btn btn-small btn-ghost"
              class:is-in-queue={isInQueue}
              title={queueButtonTitle}
              disabled={queueDisabled}
              onclick={() => void onToggleQueue()}
            >
              {isInQueue ? inQueueButtonLabel : queueButtonLabel}
            </button>
          </div>
        </div>
      </header>

      {#if showProseTools || hasVisibleToc || compactToolsExtra}
        <div class="reader-compact-tools">
          {#if showProseTools}
            <div class="reader-compact-size">
              <span class="reader-compact-label">Text Size</span>
              {@render sizeControls(true)}
            </div>
          {/if}

          {@render compactToolsExtra?.()}

          {#if hasVisibleToc}
            <details class="reader-compact-toc">
              <summary>Contents ({tocItems.length})</summary>
              {@render tocList()}
            </details>
          {/if}
        </div>
      {/if}

      {@render children()}

      <section class="reader-end-card" aria-label="Finish and triage actions">
        <div class="reader-end-primary">
          {#if endPrompt}
            <span class="reader-end-prompt">{endPrompt}</span>
          {/if}
          <button
            type="button"
            class="btn"
            class:btn-primary={!isFinished}
            class:btn-ghost={isFinished}
            class:is-done={isFinished}
            aria-pressed={isFinished}
            disabled={triageDisabled}
            onclick={() => void onFinishToggle(false)}
          >
            {isFinished ? finishedLabel : markFinishedLabel}
          </button>

          {#if !isFinished && canRank}
            <button
              type="button"
              class="btn btn-ghost"
              disabled={triageDisabled}
              onclick={() => void onFinishToggle(true)}
            >
              Finish &amp; Rank
            </button>
          {:else if isFinished && compareHref}
            <a class="btn btn-small btn-ghost" href={compareHref}>
              Compare →
            </a>
          {/if}
        </div>

        <div class="reader-end-secondary">
          <button
            type="button"
            class="btn btn-small btn-ghost"
            disabled={triageDisabled}
            onclick={() => void onToggleDismiss()}
          >
            {#if isDismissed}
              <Icons name="restore" />
              <span>{restoreLabel}</span>
            {:else}
              <Icons name="dismiss" />
              <span>Dismiss</span>
            {/if}
          </button>
        </div>
      </section>

      {#if tagItemId}
        <section class="reader-tags-section" aria-label="Tags">
          <h3>Tags</h3>
          <div class="flex-row flex-center">
            {#each tags as tag (tag.id)}
              <span class="tag-chip">
                <a href={`/?status=all&tag=${encodeURIComponent(tag.id)}`}>#{tag.name}</a>
                <button
                  type="button"
                  class="tag-remove-btn"
                  aria-label={`Remove tag ${tag.name}`}
                  onclick={() => void handleRemoveTag(tag.id)}
                >
                  ×
                </button>
              </span>
            {/each}
            <form class="tag-add-form" onsubmit={handleAddTag}>
              <label for={tagInputId} class="sr-only">Add tag</label>
              <input
                id={tagInputId}
                type="text"
                class="tag-add-input"
                placeholder="Add tag…"
                bind:value={newTagName}
              />
              <button
                type="submit"
                class="btn btn-small btn-ghost"
                disabled={tagBusy || !newTagName.trim()}
              >
                Add
              </button>
            </form>
          </div>
        </section>
      {/if}
    </article>

    <aside class="reader-rail" aria-label="Reader tools">
      {#if hasVisibleToc}
        <div class="reader-rail-group">
          <div class="reader-rail-title">Contents</div>
          {@render tocList()}
        </div>
      {/if}

      {#if showProseTools}
        <div class="reader-rail-group">
          <div class="reader-rail-title">Text Size</div>
          {@render sizeControls(false)}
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
              <a class="reader-rail-link" href={historyHref}>
                History &amp; Lists →
              </a>
            {/if}
            {@render railLinksExtra?.()}
            {#if isFinished && compareHref}
              <a class="reader-rail-link" href={compareHref}>
                Compare →
              </a>
            {/if}
          </div>
        {/if}
      </div>
    </aside>
  </div>
{/if}

<style>
  progress.reader-progress-bar {
    position: fixed;
    top: 0;
    left: 0;
    width: 100%;
    height: 2.5px;
    margin: 0;
    padding: 0;
    border: 0;
    appearance: none;
    -webkit-appearance: none;
    background: transparent;
    color: var(--accent);
    z-index: 90;
    pointer-events: none;
  }

  progress.reader-progress-bar::-webkit-progress-bar {
    background: transparent;
  }

  progress.reader-progress-bar::-webkit-progress-value {
    background: var(--accent);
    transition: width 80ms linear;
  }

  progress.reader-progress-bar::-moz-progress-bar {
    background: var(--accent);
  }

  .reader-crumb-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.4rem 1rem;
    margin-bottom: 0.75rem;
    font-size: 0.82rem;
    color: var(--ink-faint);
  }

  .reader-header {
    border-bottom: 1px solid var(--rule);
    padding-bottom: 1.05rem;
    margin-bottom: 1.65rem;
  }

  .reader-title-row {
    display: flex;
    align-items: flex-start;
    gap: 0.45rem;
    margin: 0.15rem 0 0.65rem;
  }

  .reader-star-btn {
    flex-shrink: 0;
    margin-left: -0.45rem;
    margin-top: 0.25rem;
    min-width: 30px;
    min-height: 30px;
    padding: 0.15rem;
    font-size: 1.25rem;
    line-height: 1;
    color: var(--ink-faint);
    border-color: transparent;
  }

  .reader-star-btn.is-starred {
    color: var(--star-color);
  }

  .reader-header h2 {
    font-family: var(--display);
    font-size: 2rem;
    font-weight: 400;
    line-height: 1.18;
    margin: 0;
    flex: 1;
    min-width: 0;
  }

  .reader-header :global(.reader-title-link) {
    color: inherit;
    text-decoration: none;
  }

  .reader-header :global(.reader-title-link:hover) {
    color: var(--accent);
    text-decoration: underline;
  }

  .reader-header :global(.title-ext-mark) {
    font-size: 0.52em;
    vertical-align: 0.28em;
    margin-left: 0.24em;
    color: var(--ink-faint);
  }

  .reader-meta-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 1rem;
    font-size: 0.86rem;
  }

  .reader-quick-tools {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    flex-wrap: wrap;
  }

  @media (pointer: coarse) {
    .reader-quick-tools :global(.btn) {
      min-height: 44px;
    }
  }

  .reader-end-prompt {
    font-size: 0.9rem;
    color: var(--ink-soft);
  }

  .reader-end-card {
    margin: 2.5rem 0 1.75rem;
    padding: 1rem 1.25rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.75rem;
  }

  .reader-end-primary,
  .reader-end-secondary {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.55rem;
  }

  .reader-tags-section {
    margin-top: 1.25rem;
  }

  .tag-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    padding: 0.14rem 0.45rem;
    background: var(--badge-bg);
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-size: 0.82rem;
  }

  .tag-chip a {
    text-decoration: none;
  }

  .tag-remove-btn {
    background: none;
    border: none;
    color: var(--ink-faint);
    cursor: pointer;
    padding: 0 0.1rem;
  }

  .tag-add-form {
    display: inline-flex;
    gap: 0.35rem;
  }

  .tag-add-input {
    width: 9rem;
    padding: 0.22rem 0.45rem;
    font-size: 0.82rem;
  }

  .reader-rail {
    position: sticky;
    top: 1.5rem;
    max-height: calc(100vh - 3rem);
    overflow-y: auto;
    font-size: 0.8rem;
    color: var(--ink-soft);
    padding-left: 1rem;
    border-left: 1px solid var(--rule-soft);
  }

  .reader-rail-group + .reader-rail-group {
    margin-top: 1.25rem;
  }

  .reader-rail-title {
    font-size: 0.68rem;
    font-weight: 700;
    letter-spacing: 0.11em;
    text-transform: uppercase;
    color: var(--ink-faint);
    margin: 0 0 0.45rem;
  }

  .reader-toc {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .reader-toc li {
    margin-bottom: 0.32rem;
    line-height: 1.32;
  }

  .reader-toc li.toc-sub {
    padding-left: 0.75rem;
    font-size: 0.76rem;
  }

  .reader-toc a {
    color: var(--ink-soft);
    text-decoration: none;
  }

  .reader-toc a:hover,
  .reader-toc a.is-current {
    color: var(--accent);
  }

  .reader-toc a.is-current {
    font-weight: 600;
  }

  .reader-size-controls {
    display: inline-flex;
    gap: 0.25rem;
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
