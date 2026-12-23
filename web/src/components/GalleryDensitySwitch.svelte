<script lang="ts">
  import { galleryDensity } from '../lib/stores/galleryDensity.svelte';
  import type { GalleryDensity } from '../lib/utils/viewMode';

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
    if (next === galleryDensity.value) return;
    galleryDensity.set(next);
  }
</script>

<div
  class="segmented-switch gallery-density-switch"
  role="group"
  aria-label="Gallery cover size"
  data-gallery-density-control={galleryDensity.value}
>
  {#each OPTIONS as opt (opt.value)}
    <button
      type="button"
      class="segmented-btn gallery-density-btn"
      class:is-active={galleryDensity.value === opt.value}
      aria-label={opt.ariaLabel}
      aria-pressed={galleryDensity.value === opt.value}
      title={opt.title}
      data-density-option={opt.value}
      onclick={() => selectDensity(opt.value)}
    >
      {opt.shortLabel}
    </button>
  {/each}
</div>

<style>
  .gallery-density-btn {
    min-width: 26px;
    padding: 0.24rem 0.42rem;
    font-size: 0.72rem;
    font-weight: 600;
    letter-spacing: 0.03em;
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
