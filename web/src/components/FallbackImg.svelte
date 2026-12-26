<script lang="ts">
  import { untrack, type Snippet } from 'svelte';
  import type { HTMLImgAttributes } from 'svelte/elements';
  import {
    createFallbackImageState,
    type FallbackImageState,
  } from '../lib/utils/fallbackImage.svelte';
  import { safeImageSrc } from '../lib/utils/urlSecurity';

  interface BaseProps extends Omit<HTMLImgAttributes, 'src' | 'onerror' | 'children'> {
    fallback?: Snippet;
  }

  type Props =
    | (BaseProps & {
        state: FallbackImageState;
        src?: never;
        fallbackSrc?: never;
        sanitize?: never;
      })
    | (BaseProps & {
        state?: undefined;
        src?: string | null;
        fallbackSrc?: string | null;
        sanitize?: (raw: string | null | undefined) => string | null;
      });

  // Pass `null` (not `undefined`) for `loading`, `decoding`, or `referrerpolicy` to omit the default HTML attribute.
  let {
    state: externalState,
    src = null,
    fallbackSrc = null,
    sanitize,
    alt = '',
    loading = 'lazy',
    decoding = 'async',
    referrerpolicy = 'no-referrer',
    fallback,
    ...rest
  }: Props = $props();

  const ownedState = untrack(() => externalState)
    ? null
    : createFallbackImageState({
        getSrc: () => src,
        getFallbackSrc: () => fallbackSrc,
        sanitize: (raw) => (sanitize ? sanitize(raw) : safeImageSrc(raw)),
      });

  let img = $derived(externalState ?? ownedState!);
</script>

{#if img.hasImage && img.activeSrc}
  {#key img.activeSrc}
    {@const expectedSrc = img.activeSrc}
    <img
      {...rest}
      src={expectedSrc}
      {alt}
      {loading}
      {decoding}
      {referrerpolicy}
      onerror={() => img.handleError(expectedSrc)}
    />
  {/key}
{:else if fallback}
  {@render fallback()}
{/if}
