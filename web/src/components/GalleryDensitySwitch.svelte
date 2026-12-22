<script lang="ts">
  import { galleryDensity } from '../lib/stores/galleryDensity.svelte';
  import type { GalleryDensity } from '../lib/utils/viewMode';

  interface Props {
    density?: GalleryDensity;
    onChange?: (next: GalleryDensity) => void;
    ariaLabel?: string;
  }

  let { density, onChange, ariaLabel = 'Gallery cover size' }: Props = $props();

  let activeDensity = $derived(density ?? galleryDensity.value);

  const OPTIONS: ReadonlyArray<{
    value: GalleryDensity;
    shortLabel: string;
    title: string;
    ariaLabel: string;
  }> = [
    { value: 'compact', shortLabel: 'S', title: 'Compact covers', ariaLabel: 'S — Compact covers' },
    { value: 'standard', shortLabel: 'M', title: 'Standard covers', ariaLabel: 'M — Standard covers' },
    { value: 'large', shortLabel: 'L', title: 'Large covers', ariaLabel: 'L — Large covers' },
  ];

  function selectDensity(next: GalleryDensity): void {
    if (next === activeDensity) return;
    if (onChange) {
      onChange(next);
    } else {
      galleryDensity.set(next);
    }
  }
</script>

<div
  class="gallery-density-switch"
  role="group"
  aria-label={ariaLabel}
  data-gallery-density-control={activeDensity}
>
  {#each OPTIONS as opt (opt.value)}
    <button
      type="button"
      class="gallery-density-btn"
      class:is-active={activeDensity === opt.value}
      aria-label={opt.ariaLabel}
      aria-pressed={activeDensity === opt.value}
      title={opt.title}
      data-density-option={opt.value}
      onclick={() => selectDensity(opt.value)}
    >
      {opt.shortLabel}
    </button>
  {/each}
</div>

<style>
  .gallery-density-switch {
    display: inline-flex;
    align-items: stretch;
    border: 1px solid var(--control-border);
    border-radius: 2px;
    background: var(--paper);
    flex-shrink: 0;
  }

  .gallery-density-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    min-width: 26px;
    min-height: 26px;
    padding: 0.24rem 0.42rem;
    border: none;
    border-left: 1px solid var(--rule);
    background: transparent;
    color: var(--ink-soft);
    font-family: var(--serif);
    font-size: 0.72rem;
    font-weight: 600;
    letter-spacing: 0.03em;
    line-height: 1.2;
    cursor: pointer;
    white-space: nowrap;
  }

  .gallery-density-btn:first-child {
    border-left: none;
    border-top-left-radius: 1px;
    border-bottom-left-radius: 1px;
  }

  .gallery-density-btn:last-child {
    border-top-right-radius: 1px;
    border-bottom-right-radius: 1px;
  }

  .gallery-density-btn:hover:not(.is-active) {
    background: var(--paper-deep);
    color: var(--ink);
  }

  .gallery-density-btn.is-active {
    background: var(--ink);
    color: var(--paper);
    border-left-color: var(--ink);
  }

  .gallery-density-btn.is-active + .gallery-density-btn {
    border-left-color: var(--ink);
  }

  .gallery-density-btn:focus-visible {
    position: relative;
    z-index: 2;
  }

  @media (forced-colors: active) {
    .gallery-density-btn.is-active {
      outline: 2px solid Highlight;
      outline-offset: -2px;
      position: relative;
      z-index: 1;
    }
  }

  @media (pointer: coarse) {
    .gallery-density-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    .gallery-density-switch {
      display: none;
    }
  }
</style>
