<script lang="ts">
  import type { Snippet } from 'svelte';
  import { createFallbackImageState } from '../../lib/utils/fallbackImage.svelte';
  import { safeUsableArtworkUrl } from '../../lib/utils/urlSecurity';

  interface Props {
    ariaLabel: string;
    class?: string;
    subtle?: boolean;
    thumbnailUrl?: string | null;
    fallbackThumbnailUrl?: string | null;
    previewHref?: string | null;
    onPrimaryThumbnailFailed?: (failedSrc: string | null) => void;
    kicker?: string | null;
    message?: string | null;
    summaryHtml?: string | null;
    actions?: Snippet;
    noPreviewFallback?: Snippet;
  }

  let {
    ariaLabel,
    class: className = '',
    subtle = false,
    thumbnailUrl = null,
    fallbackThumbnailUrl = null,
    previewHref = null,
    onPrimaryThumbnailFailed,
    kicker = null,
    message = null,
    summaryHtml = null,
    actions,
    noPreviewFallback,
  }: Props = $props();

  const previewImg = createFallbackImageState({
    getSrc: () => thumbnailUrl,
    getFallbackSrc: () => fallbackThumbnailUrl,
    sanitize: safeUsableArtworkUrl,
    onPrimaryFailed: (failedSrc) => onPrimaryThumbnailFailed?.(failedSrc),
  });
</script>

{#if noPreviewFallback && !previewImg.hasImage}
  {@render noPreviewFallback()}
{:else}
  <section
    class={`reader-fallback-card ${className}`.trim()}
    class:is-subtle={subtle}
    aria-label={ariaLabel}
  >
    {#if previewImg.hasImage && previewImg.activeSrc}
      {#key previewImg.activeSrc}
        {@const expectedSrc = previewImg.activeSrc}
        <figure class="reader-fallback-preview">
          {#if previewHref}
            <a
              class="reader-fallback-preview-link"
              href={previewHref}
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
                onerror={() => previewImg.handleError(expectedSrc)}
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
              onerror={() => previewImg.handleError(expectedSrc)}
            />
          {/if}
        </figure>
      {/key}
    {/if}

    {#if kicker}
      <div class="fallback-kicker">{kicker}</div>
    {/if}
    {#if message}
      <p class="fallback-msg">{message}</p>
    {/if}
    {#if summaryHtml}
      <div class="fallback-summary reader-prose">
        {@html summaryHtml}
      </div>
    {/if}
    {#if actions}
      <div class="flex-row">
        {@render actions()}
      </div>
    {/if}
  </section>
{/if}

<style>
  .reader-fallback-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-left: 3px solid var(--accent);
    border-radius: 2px;
    padding: 1.15rem 1.25rem;
    margin: 0 0 1.5rem;
  }

  .reader-fallback-card.is-subtle {
    border-left-color: var(--rule);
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

  .fallback-msg:last-child {
    margin-bottom: 0;
  }

  .fallback-summary {
    margin-bottom: 0.9rem;
    font-size: 0.94rem;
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
</style>
