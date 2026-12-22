<script lang="ts">
  import { faviconInitial, safeHttpHref } from '../lib/utils/format';

  type BaseProps = {
    src?: string | null;
    title?: string | null;
    surface?: 'deep' | 'paper';
    class?: string;
  };

  type Props =
    | (BaseProps & {
        href: string;
        target?: string;
        rel?: string;
        onclick?: (e: MouseEvent) => void;
      })
    | (BaseProps & {
        href?: null | undefined;
        target?: never;
        rel?: never;
        onclick?: never;
      });

  let {
    src = null,
    title = '',
    href = null,
    target,
    rel,
    surface = 'deep',
    class: className = '',
    onclick,
  }: Props = $props();

  let failedSrc = $state<string | null>(null);
  let safeSrc = $derived(safeHttpHref(src));
  let hasImage = $derived(Boolean(safeSrc && failedSrc !== safeSrc));
  let initial = $derived(faviconInitial(title ?? ''));

  $effect(() => {
    void safeSrc;
    failedSrc = null;
  });
</script>

{#snippet inner()}
  {#if hasImage && safeSrc}
    {#key safeSrc}
      {@const expectedSrc = safeSrc}
      <img
        class="row-thumb-img"
        src={expectedSrc}
        alt=""
        loading="lazy"
        decoding="async"
        draggable="false"
        referrerpolicy="no-referrer"
        onerror={() => {
          if (safeSrc === expectedSrc) {
            failedSrc = expectedSrc;
          }
        }}
      />
    {/key}
  {:else}
    <span class="row-thumb-placeholder" class:is-surface-paper={surface === 'paper'}>
      <span class="row-thumb-monogram">{initial}</span>
    </span>
  {/if}
{/snippet}

{#if href}
  <a
    {href}
    class={`row-thumb ${className}`.trim()}
    class:is-placeholder={!hasImage}
    {target}
    {rel}
    tabindex="-1"
    aria-hidden="true"
    {onclick}
  >
    {@render inner()}
  </a>
{:else}
  <span
    class={`row-thumb ${className}`.trim()}
    class:is-placeholder={!hasImage}
    aria-hidden="true"
  >
    {@render inner()}
  </span>
{/if}

<style>
  .row-thumb {
    position: relative;
    display: block;
    align-self: stretch;
    flex-shrink: 0;
    width: var(--row-thumb-width, 9.5rem);
    padding: 0;
    overflow: hidden;
    text-decoration: none;
  }

  .row-thumb-img {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    object-fit: contain;
    object-position: center;
    display: block;
    user-select: none;
    -webkit-user-drag: none;
  }

  .row-thumb-placeholder {
    position: absolute;
    inset: 0;
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    border-inline: 1px solid var(--rule-soft);
    color: var(--ink-faint);
    user-select: none;
  }

  .row-thumb-placeholder.is-surface-paper {
    background: var(--paper);
  }

  .row-thumb-monogram {
    font-family: var(--display);
    font-style: italic;
    font-size: var(--row-thumb-placeholder-size, 1.85rem);
    line-height: 1;
  }
</style>
