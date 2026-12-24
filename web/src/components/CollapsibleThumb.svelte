<script lang="ts">
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { safeUsableArtworkUrl } from '../lib/utils/urlSecurity';

  interface Props {
    src?: string | null;
    fallbackSrc?: string | null;
    class?: string;
  }

  let { src = null, fallbackSrc = null, class: className = '' }: Props = $props();

  const img = createFallbackImageState({
    getSrc: () => src,
    getFallbackSrc: () => fallbackSrc,
    sanitize: safeUsableArtworkUrl,
  });
</script>

{#if img.hasImage && img.activeSrc}
  {#key img.activeSrc}
    {@const expectedSrc = img.activeSrc}
    <span class={`collapsible-thumb ${className}`.trim()} aria-hidden="true">
      <img
        class="collapsible-thumb-img"
        src={expectedSrc}
        alt=""
        loading="lazy"
        decoding="async"
        draggable="false"
        referrerpolicy="no-referrer"
        onerror={() => img.handleError(expectedSrc)}
      />
    </span>
  {/key}
{/if}

<style>
  .collapsible-thumb {
    display: inline-block;
    width: var(--collapsible-thumb-width, 3.25rem);
    height: var(--collapsible-thumb-height, 2.2rem);
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    overflow: hidden;
    flex-shrink: 0;
  }

  .collapsible-thumb-img {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
    user-select: none;
    -webkit-user-drag: none;
  }
</style>
