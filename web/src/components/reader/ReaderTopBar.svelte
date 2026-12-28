<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { TocHeading } from '../../lib/utils/readerProse';
  import ReaderFontControls from './ReaderFontControls.svelte';
  import ReaderTocList from './ReaderTocList.svelte';

  interface Props {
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
    showProseTools: boolean;
    hasVisibleToc: boolean;
    fontSizeIdx: number;
    onAdjustFont: (delta: number) => void;
    tocItems: TocHeading[];
    activeTocId: string | null;
    crumbMeta?: Snippet;
    title: Snippet;
    metaItems?: Snippet;
    quickToolsBefore?: Snippet;
    compactToolsExtra?: Snippet;
    headingEl?: HTMLElement | null;
  }

  let {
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
    showProseTools,
    hasVisibleToc,
    fontSizeIdx,
    onAdjustFont,
    tocItems,
    activeTocId,
    crumbMeta,
    title,
    metaItems,
    quickToolsBefore,
    compactToolsExtra,
    headingEl = $bindable<HTMLElement | null>(null),
  }: Props = $props();
</script>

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
    <h2 bind:this={headingEl} tabindex="-1">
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
        <ReaderFontControls {fontSizeIdx} {onAdjustFont} withRoleGroup />
      </div>
    {/if}

    {@render compactToolsExtra?.()}

    {#if hasVisibleToc}
      <details class="reader-compact-toc">
        <summary>Contents ({tocItems.length})</summary>
        <ReaderTocList items={tocItems} activeId={activeTocId} />
      </details>
    {/if}
  </div>
{/if}

<style>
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

  .reader-header h2[tabindex='-1']:focus:not(:focus-visible) {
    outline: none;
  }

  .reader-header :global(.reader-title-link) {
    color: inherit;
    text-decoration: none;
  }

  .reader-header :global(.reader-title-link:hover) {
    color: var(--accent);
    text-decoration: underline;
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
</style>
