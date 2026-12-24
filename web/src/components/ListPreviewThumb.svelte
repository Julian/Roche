<script lang="ts">
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { faviconInitial } from '../lib/utils/format';
  import { safeUsableArtworkUrl } from '../lib/utils/urlSecurity';

  interface Props {
    src: string | null | undefined;
    title: string;
    size?: 'sm' | 'md';
  }

  let { src, title, size = 'md' }: Props = $props();

  const img = createFallbackImageState({
    getSrc: () => src,
    sanitize: safeUsableArtworkUrl,
  });
  let initial = $derived(faviconInitial(title));
</script>

{#if img.hasImage && img.activeSrc}
  {#key img.activeSrc}
    {@const expectedSrc = img.activeSrc}
    <img
      class="preview-thumb"
      class:is-sm={size === 'sm'}
      src={expectedSrc}
      alt=""
      title={title || undefined}
      loading="lazy"
      decoding="async"
      draggable="false"
      referrerpolicy="no-referrer"
      onerror={() => img.handleError(expectedSrc)}
    />
  {/key}
{:else}
  <span
    class="preview-thumb preview-thumb-fallback"
    class:is-sm={size === 'sm'}
    title={title || undefined}
    aria-hidden="true"
  >
    {initial}
  </span>
{/if}

<style>
  .preview-thumb {
    width: 2.35rem;
    height: 2.35rem;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    display: block;
    flex-shrink: 0;
    user-select: none;
    -webkit-user-drag: none;
  }

  .preview-thumb.is-sm {
    width: 1.95rem;
    height: 1.95rem;
  }

  .preview-thumb-fallback {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    color: var(--ink-faint);
    font-family: var(--display);
    font-style: italic;
    font-size: 0.95rem;
    line-height: 1;
  }

  .preview-thumb-fallback.is-sm {
    font-size: 0.82rem;
  }
</style>
