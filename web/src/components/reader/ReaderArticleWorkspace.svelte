<script lang="ts">
  import { endpoints } from '../../lib/api/endpoints';
  import { createFallbackImageState } from '../../lib/utils/fallbackImage.svelte';
  import type { ReaderFetchErrorNotice } from '../../lib/utils/readerFetchError';
  import { safeUsableArtworkUrl } from '../../lib/utils/urlSecurity';

  interface Props {
    contentHtml: string | null;
    summaryHtml: string | null;
    pdfMediaId: string | null;
    pdfIframeLoaded: boolean;
    titlePlain: string;
    thumbnailUrl?: string | null;
    fallbackThumbnailUrl?: string | null;
    hasVideoSrc: boolean;
    isVideo: boolean;
    fetchErrorNotice: ReaderFetchErrorNotice | null;
    itemHref: string | null;
    canFetchFullArticle: boolean;
    fetchingFull: boolean;
    triageBusy: boolean;
    onRetryFetch: () => void | Promise<void>;
    proseEl?: HTMLElement | null;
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
    isVideo,
    fetchErrorNotice,
    itemHref,
    canFetchFullArticle,
    fetchingFull,
    triageBusy,
    onRetryFetch,
    proseEl = $bindable<HTMLElement | null>(null),
  }: Props = $props();

  const leadImg = createFallbackImageState({
    getSrc: () => thumbnailUrl,
    getFallbackSrc: () => fallbackThumbnailUrl,
    sanitize: safeUsableArtworkUrl,
  });
</script>

{#snippet fallbackLeadPreview()}
  {#if leadImg.hasImage && leadImg.activeSrc}
    {#key leadImg.activeSrc}
      {@const expectedSrc = leadImg.activeSrc}
      <figure class="reader-fallback-preview">
        {#if itemHref}
          <a
            class="reader-fallback-preview-link"
            href={itemHref}
            target="_blank"
            rel="noopener noreferrer"
            tabindex="-1"
            aria-hidden="true"
          >
            <img
              class="reader-fallback-preview-img"
              src={expectedSrc}
              alt=""
              loading="lazy"
              decoding="async"
              referrerpolicy="no-referrer"
              onerror={() => leadImg.handleError(expectedSrc)}
            />
          </a>
        {:else}
          <img
            class="reader-fallback-preview-img"
            src={expectedSrc}
            alt=""
            loading="lazy"
            decoding="async"
            referrerpolicy="no-referrer"
            onerror={() => leadImg.handleError(expectedSrc)}
          />
        {/if}
      </figure>
    {/key}
  {/if}
{/snippet}

<div class="reader-pdf-workspace">
  {#if contentHtml}
    <div bind:this={proseEl} class="reader-prose">
      {@html contentHtml}
    </div>
  {:else if summaryHtml}
    <div bind:this={proseEl} class="reader-prose">
      {@html summaryHtml}
    </div>
  {:else if !pdfMediaId && !hasVideoSrc}
    {#if !isVideo && fetchErrorNotice}
      <section class="reader-fetch-fallback" aria-label="Article fetch error">
        {@render fallbackLeadPreview()}
        <div class="fallback-kicker">{fetchErrorNotice.kicker}</div>
        <p class="fallback-msg">{fetchErrorNotice.message}</p>
        <div class="flex-row">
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
        </div>
      </section>
    {:else if !isVideo && leadImg.hasImage}
      <section class="reader-fetch-fallback reader-preview-fallback" aria-label="Article preview">
        {@render fallbackLeadPreview()}
        <p class="fallback-msg mb-0">
          No extracted text available. Open the original link above to read.
        </p>
      </section>
    {:else}
      <p class="empty">
        {isVideo
          ? 'No video description available.'
          : 'No extracted text available. Open the original link above to read.'}
      </p>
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

  .reader-fetch-fallback {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-left: 3px solid var(--accent);
    border-radius: 2px;
    padding: 1.15rem 1.25rem;
    margin: 0 0 1.5rem;
  }

  .fallback-kicker {
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--accent);
    margin-bottom: 0.4rem;
  }

  .fallback-msg {
    margin: 0 0 0.85rem;
    color: var(--ink-soft);
    font-size: 0.94rem;
  }

  .reader-preview-fallback {
    border-left-color: var(--rule);
  }

  .reader-fallback-preview {
    margin: 0 0 0.95rem;
    max-width: 28rem;
  }

  .reader-fallback-preview-link {
    display: block;
    text-decoration: none;
  }

  .reader-fallback-preview-img {
    display: block;
    width: 100%;
    max-height: 18rem;
    aspect-ratio: 16 / 9;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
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

  :global(.reader-layout[data-pdf-mode="pdf"]) .reader-prose {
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
    height: calc(100vh - 5.5rem);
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
