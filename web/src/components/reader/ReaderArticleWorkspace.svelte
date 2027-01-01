<script lang="ts">
  import { endpoints } from '../../lib/api/endpoints';
  import type { ReaderFetchErrorNotice } from '../../lib/utils/readerFetchError';
  import ReaderFallbackCard from './ReaderFallbackCard.svelte';

  interface Props {
    contentHtml: string | null;
    summaryHtml: string | null;
    pdfMediaId: string | null;
    pdfIframeLoaded: boolean;
    titlePlain: string;
    thumbnailUrl?: string | null;
    fallbackThumbnailUrl?: string | null;
    hasVideoSrc: boolean;
    isPaper?: boolean;
    isVideo: boolean;
    fetchErrorNotice: ReaderFetchErrorNotice | null;
    itemHref: string | null;
    canFetchFullArticle: boolean;
    fetchingFull: boolean;
    triageBusy: boolean;
    onRetryFetch: () => void | Promise<void>;
    proseEl?: HTMLElement | null;
    fallbackSummaryEl?: HTMLElement | null;
  }

  let {
    contentHtml,
    summaryHtml,
    pdfMediaId,
    pdfIframeLoaded,
    titlePlain,
    thumbnailUrl = null,
    fallbackThumbnailUrl = null,
    hasVideoSrc,
    isPaper = false,
    isVideo,
    fetchErrorNotice,
    itemHref,
    canFetchFullArticle,
    fetchingFull,
    triageBusy,
    onRetryFetch,
    proseEl = $bindable<HTMLElement | null>(null),
    fallbackSummaryEl = $bindable<HTMLElement | null>(null),
  }: Props = $props();
</script>

{#snippet fetchErrorActions()}
  {#if itemHref}
    <a
      class="btn btn-primary"
      href={itemHref}
      target="_blank"
      rel="noopener noreferrer"
    >
      Open Original ↗<span class="sr-only"> (opens in new tab)</span>
    </a>
  {/if}
  {#if canFetchFullArticle}
    <button
      type="button"
      class="btn btn-ghost"
      disabled={fetchingFull || triageBusy}
      aria-busy={fetchingFull}
      onclick={() => void onRetryFetch()}
    >
      {fetchingFull ? 'Fetching…' : 'Retry Fetch'}
    </button>
  {/if}
{/snippet}

{#snippet paperFallbackActions()}
  {#if itemHref}
    <a
      class="btn btn-primary"
      href={itemHref}
      target="_blank"
      rel="noopener noreferrer"
    >
      Open Paper ↗<span class="sr-only"> (opens in new tab)</span>
    </a>
  {/if}
  {#if canFetchFullArticle}
    <button
      type="button"
      class="btn btn-ghost"
      disabled={fetchingFull || triageBusy}
      aria-busy={fetchingFull}
      onclick={() => void onRetryFetch()}
    >
      {fetchingFull ? 'Fetching…' : 'Fetch Full Paper'}
    </button>
  {/if}
{/snippet}

<div class="reader-pdf-workspace">
  {#if contentHtml?.trim()}
    <div bind:this={proseEl} class="reader-prose">
      {@html contentHtml}
    </div>
  {:else if isPaper && !pdfMediaId && !hasVideoSrc}
    {@const hasSummary = Boolean(summaryHtml?.trim())}
    {@const actionHint =
      itemHref && canFetchFullArticle
        ? ' Open the original paper or fetch full text below.'
        : itemHref
          ? ' Open the original paper below.'
          : canFetchFullArticle
            ? ' Try fetching the full text below.'
            : ''}
    <ReaderFallbackCard
      class="reader-fetch-fallback reader-paper-fallback"
      ariaLabel={hasSummary ? 'Research paper abstract preview' : 'Research paper preview'}
      {thumbnailUrl}
      {fallbackThumbnailUrl}
      previewHref={itemHref}
      kicker="Research paper"
      message={fetchErrorNotice
        ? fetchErrorNotice.message
        : hasSummary
          ? `Official HTML is not available yet — showing abstract.${actionHint}`
          : `Full paper text is not available locally.${actionHint}`}
      summaryHtml={hasSummary ? summaryHtml : null}
      bind:summaryEl={fallbackSummaryEl}
      actions={itemHref || canFetchFullArticle ? paperFallbackActions : undefined}
    />
  {:else if isPaper && pdfMediaId && summaryHtml?.trim()}
    <ReaderFallbackCard
      class="reader-fetch-fallback reader-paper-fallback"
      ariaLabel="Research paper abstract preview"
      subtle
      kicker="Abstract"
      message="Extracted full text is not available for this PDF — use PDF view to read the full document."
      {summaryHtml}
      bind:summaryEl={fallbackSummaryEl}
      actions={canFetchFullArticle ? paperFallbackActions : undefined}
    />
  {:else if summaryHtml?.trim()}
    <div bind:this={proseEl} class="reader-prose">
      {@html summaryHtml}
    </div>
  {:else if !pdfMediaId && !hasVideoSrc}
    {#if !isVideo && fetchErrorNotice}
      <ReaderFallbackCard
        class="reader-fetch-fallback"
        ariaLabel="Article fetch error"
        {thumbnailUrl}
        {fallbackThumbnailUrl}
        previewHref={itemHref}
        kicker={fetchErrorNotice.kicker}
        message={fetchErrorNotice.message}
        actions={itemHref || canFetchFullArticle ? fetchErrorActions : undefined}
      />
    {:else if !isVideo}
      <ReaderFallbackCard
        class="reader-fetch-fallback reader-preview-fallback"
        ariaLabel="Article preview"
        subtle
        {thumbnailUrl}
        {fallbackThumbnailUrl}
        previewHref={itemHref}
        message="No extracted text available. Open the original link above to read."
      >
        {#snippet noPreviewFallback()}
          <p class="empty">
            No extracted text available. Open the original link above to read.
          </p>
        {/snippet}
      </ReaderFallbackCard>
    {:else}
      <p class="empty">No video description available.</p>
    {/if}
  {/if}

  {#if pdfMediaId}
    <div class="reader-media-box reader-pdf-box">
      {#if pdfIframeLoaded}
        <iframe
          class="reader-pdf-frame"
          title={titlePlain}
          src={endpoints.media.url(pdfMediaId)}
        ></iframe>
      {/if}
    </div>
  {/if}
</div>

<style>
  .reader-pdf-box {
    padding: 0.65rem 0.75rem;
  }

  .reader-pdf-frame {
    width: 100%;
    height: 78vh;
    min-height: 36rem;
    border: 1px solid var(--rule);
    border-radius: 2px;
    background: var(--paper);
    display: block;
  }

  :global(.reader-layout[data-pdf-mode="extracted"]) .reader-pdf-box {
    display: none;
  }

  :global(.reader-layout[data-pdf-mode="pdf"]) .reader-prose,
  :global(.reader-layout[data-pdf-mode="pdf"] .reader-paper-fallback) {
    display: none;
  }

  :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-workspace {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    gap: 1.5rem;
    align-items: start;
  }

  :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-box {
    position: sticky;
    top: 1rem;
    margin: 0;
  }

  :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-frame {
    height: calc(100dvh - 5.5rem);
    min-height: 32rem;
  }

  @media (max-width: 1120px) {
    :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-workspace {
      grid-template-columns: 1fr;
    }
    :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-box {
      position: static;
      margin-bottom: 1.5rem;
    }
  }
</style>
