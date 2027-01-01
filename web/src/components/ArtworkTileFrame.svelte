<script lang="ts">
  import type { Snippet } from 'svelte';
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { faviconInitial } from '../lib/utils/format';
  import { safeUsableArtworkUrl } from '../lib/utils/urlSecurity';
  import type { ArtworkAspect } from '../lib/utils/viewMode';
  import FallbackImg from './FallbackImg.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    src?: string | null;
    fallbackSrc?: string | null;
    forceFallback?: boolean;
    showLabels?: boolean;
    aspect: ArtworkAspect;
    fit?: 'cover' | 'contain';
    focalTop?: boolean;
    circular?: boolean;
    hasTopOverlay?: boolean;
    hasTopEndDot?: boolean;
    hasBottomOverlay?: boolean;
    title: string;
    titleHtml?: string;
    kicker?: string;
    subtitle?: string;
    fallback?: Snippet;
    overlay?: Snippet;
    class?: string;
  }

  let {
    src = null,
    fallbackSrc = null,
    forceFallback = false,
    showLabels = true,
    aspect,
    fit = 'cover',
    focalTop = false,
    circular = false,
    hasTopOverlay = false,
    hasTopEndDot = false,
    hasBottomOverlay = false,
    title,
    titleHtml,
    kicker = '',
    subtitle = '',
    fallback,
    overlay,
    class: className = '',
  }: Props = $props();

  let frameMode = $derived<'grid' | 'gallery'>(showLabels ? 'grid' : 'gallery');

  const img = createFallbackImageState({
    getSrc: () => (!forceFallback ? src : null),
    getFallbackSrc: () => (!forceFallback ? fallbackSrc : null),
    sanitize: safeUsableArtworkUrl,
  });
  let initial = $derived(faviconInitial(title));
</script>

<div
  class={`art-frame art-aspect-${aspect} art-mode-${frameMode} ${className}`.trim()}
  class:is-circular={circular && showLabels}
  class:is-fallback={!img.hasImage}
>
  {#if img.hasImage && img.activeSrc}
    <FallbackImg
      state={img}
      class={['art-img', fit === 'contain' && 'is-contain', focalTop && 'is-focal-top']}
      draggable={false}
    />
  {:else if fallback}
    {@render fallback()}
  {:else if !showLabels}
    <div
      class="art-sleeve"
      class:has-top-overlay={hasTopOverlay}
      class:has-top-end-dot={hasTopEndDot}
      class:has-bottom-overlay={hasBottomOverlay}
      aria-hidden="true"
    >
      {#if kicker}
        <span class="art-sleeve-kicker">{kicker}</span>
      {/if}
      <span class="art-sleeve-title">
        <MathTitle html={titleHtml} text={title} />
      </span>
      {#if subtitle}
        <span class="art-sleeve-sub">{subtitle}</span>
      {/if}
    </div>
  {:else}
    <div class="art-monogram-plate" aria-hidden="true">
      <span class="art-monogram">{initial}</span>
    </div>
  {/if}

  {#if overlay}
    {@render overlay()}
  {/if}
</div>

<style>
  .art-frame {
    position: relative;
    width: 100%;
    overflow: hidden;
    background: var(--paper-deep);
    user-select: none;
  }

  .art-aspect-square {
    aspect-ratio: 1 / 1;
  }

  .art-aspect-portrait {
    aspect-ratio: 2 / 3;
  }

  .art-aspect-landscape {
    aspect-ratio: 16 / 9;
  }

  .art-mode-grid {
    border-radius: 3px;
    border: 1px solid var(--rule);
    transition:
      border-color 140ms ease,
      box-shadow 140ms ease;
  }

  .art-mode-grid.is-circular {
    border-radius: 50%;
    aspect-ratio: 1 / 1;
  }

  .art-mode-gallery {
    border-radius: 0;
  }

  .art-mode-gallery.is-fallback {
    box-shadow: inset 0 0 0 1px var(--rule);
  }

  .art-frame :global(.art-img) {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    object-fit: cover;
    object-position: center;
    display: block;
    -webkit-user-drag: none;
    transition: transform 200ms ease;
  }

  .art-frame :global(.art-img.is-contain) {
    object-fit: contain;
    padding: 0.35rem;
  }

  .art-frame :global(.art-img.is-focal-top:not(.is-contain)) {
    object-position: center 20%;
  }

  .art-monogram-plate {
    position: absolute;
    inset: 0;
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    color: var(--ink-faint);
  }

  .art-monogram {
    font-family: var(--display);
    font-style: italic;
    font-size: clamp(1.85rem, 3.2vw, 2.75rem);
    line-height: 1;
  }

  /* Archival typographic sleeve for missing/failed artwork in Gallery mode */
  .art-sleeve {
    position: absolute;
    inset: 0;
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    gap: 0.35rem;
    padding: 0.72rem 0.78rem;
    background: var(--paper-deep);
    color: var(--ink);
    text-align: left;
    overflow: hidden;
  }

  .art-sleeve.has-top-overlay {
    padding-top: 1.85rem;
  }

  .art-sleeve.has-top-end-dot .art-sleeve-kicker {
    padding-inline-end: 0.95rem;
  }

  .art-sleeve.has-bottom-overlay {
    padding-bottom: 1.85rem;
  }

  .art-sleeve-kicker {
    font-family: var(--serif);
    font-size: 0.64rem;
    font-weight: 600;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-soft);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    flex-shrink: 0;
  }

  .art-sleeve-title {
    font-family: var(--display);
    font-size: 0.94rem;
    line-height: 1.24;
    color: var(--ink);
    display: -webkit-box;
    -webkit-line-clamp: 3;
    line-clamp: 3;
    -webkit-box-orient: vertical;
    overflow: hidden;
    overflow-wrap: break-word;
    margin-block: auto;
  }

  .art-sleeve-sub {
    font-family: var(--serif);
    font-size: 0.74rem;
    line-height: 1.25;
    color: var(--ink-faint);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    flex-shrink: 0;
  }

  @media (max-width: 600px) {
    .art-sleeve {
      padding: 0.5rem 0.55rem;
      gap: 0.2rem;
    }

    .art-sleeve-title {
      font-size: 0.84rem;
    }

    .art-sleeve-sub {
      font-size: 0.7rem;
    }
  }
</style>
