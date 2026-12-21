<script lang="ts">
  import type { Snippet } from 'svelte';

  interface Props {
    loading: boolean;
    ready: boolean;
    loadingLabel?: string;
    errorMsg: string | null;
    showProgressBar?: boolean;
    readPct: number;
    fontSizeIdx: number;
    hasVisibleToc: boolean;
    articleItemId: string;
    isBoardReader?: boolean;
    pdfMode?: 'extracted' | 'pdf' | 'split' | null;
    children: Snippet;
    rail: Snippet;
  }

  let {
    loading,
    ready,
    loadingLabel = 'Loading reader…',
    errorMsg,
    showProgressBar = true,
    readPct,
    fontSizeIdx,
    hasVisibleToc,
    articleItemId,
    isBoardReader = false,
    pdfMode = null,
    children,
    rail,
  }: Props = $props();
</script>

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
      {@render children()}
    </article>

    {@render rail()}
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

  .reader-layout[data-pdf-mode="pdf"] article.reader-article {
    max-width: none;
  }

  .reader-layout[data-pdf-mode="split"] {
    grid-template-columns: minmax(0, 1fr) clamp(11rem, 15vw, 14rem);
    gap: clamp(1.25rem, 2vw, 2rem);
  }

  .reader-layout[data-pdf-mode="split"] article.reader-article {
    max-width: none;
  }

  @media (max-width: 1020px) {
    .reader-layout[data-pdf-mode="split"] {
      grid-template-columns: minmax(0, 1fr);
    }
  }
</style>
