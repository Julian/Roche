<script lang="ts">
  import { faviconInitial } from '../lib/utils/format';
  import { safeUsableArtworkUrl } from '../lib/utils/urlSecurity';
  import FallbackImg from './FallbackImg.svelte';

  interface Props {
    thumbs: ReadonlyArray<readonly [string, string]>;
    size?: 'sm' | 'md';
  }

  let { thumbs, size = 'md' }: Props = $props();
</script>

{#if thumbs.length > 0}
  <div class="preview-strip" class:is-sm={size === 'sm'} aria-hidden="true">
    {#each thumbs as [title, thumbUrl], thumbIdx (`${thumbIdx}-${thumbUrl}`)}
      <FallbackImg
        src={thumbUrl}
        sanitize={safeUsableArtworkUrl}
        class={['preview-thumb', size === 'sm' && 'is-sm']}
        title={title || undefined}
        draggable={false}
      >
        {#snippet fallback()}
          <span
            class="preview-thumb preview-thumb-fallback"
            class:is-sm={size === 'sm'}
            title={title || undefined}
            aria-hidden="true"
          >
            {faviconInitial(title)}
          </span>
        {/snippet}
      </FallbackImg>
    {/each}
  </div>
{/if}

<style>
  .preview-strip {
    display: flex;
    gap: 0.35rem;
    margin-top: 0.45rem;
    flex-wrap: wrap;
  }

  .preview-strip.is-sm {
    gap: 0.28rem;
    margin-top: 0.35rem;
  }

  .preview-strip :global(.preview-thumb) {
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

  .preview-strip :global(.preview-thumb.is-sm) {
    width: 1.95rem;
    height: 1.95rem;
  }

  .preview-strip .preview-thumb-fallback {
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

  .preview-strip .preview-thumb-fallback.is-sm {
    font-size: 0.82rem;
  }
</style>
