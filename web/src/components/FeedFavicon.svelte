<script lang="ts">
  import { untrack } from 'svelte';
  import {
    extractDisplayHost,
    faviconInitial,
    faviconToneIndex,
    isSvgFaviconUrl,
  } from '../lib/utils/format';

  const DDG_FAVICON_PREFIX = 'https://icons.duckduckgo.com/ip3/';
  const DDG_FAVICON_SUFFIX = '.ico';

  interface Props {
    title: string;
    candidates?: readonly string[];
    size?: 'sm' | 'md' | 'lg' | 'xl';
  }

  let { title, candidates = [], size = 'md' }: Props = $props();

  let candidatesKey = $derived(candidates.join('\0'));

  let trackedKey = $state('');
  let candidateIndex = $state(0);
  let imgLoaded = $state(false);
  let imgEl = $state<HTMLImageElement | null>(null);

  let activeIndex = $derived(trackedKey === candidatesKey ? candidateIndex : 0);
  let isLoaded = $derived(trackedKey === candidatesKey ? imgLoaded : false);
  let activeSrc = $derived(candidates[activeIndex] ?? null);

  let toneSeed = $derived.by(() => {
    for (const candidate of candidates) {
      if (candidate.startsWith(DDG_FAVICON_PREFIX) && candidate.endsWith(DDG_FAVICON_SUFFIX)) {
        const host = candidate.slice(DDG_FAVICON_PREFIX.length, -DDG_FAVICON_SUFFIX.length);
        if (host) return host;
      }
    }
    return extractDisplayHost(candidates[0]) ?? title;
  });
  let tone = $derived(faviconToneIndex(toneSeed));
  let initial = $derived(faviconInitial(title));

  function advanceCandidate(expectedKey: string, expectedIndex: number): void {
    if (candidatesKey !== expectedKey || activeIndex !== expectedIndex) return;
    trackedKey = expectedKey;
    imgLoaded = false;
    candidateIndex = expectedIndex + 1;
  }

  function handleLoad(
    e: Event,
    expectedKey: string,
    expectedIndex: number,
    expectedSrc: string,
  ): void {
    if (candidatesKey !== expectedKey || activeIndex !== expectedIndex) return;
    const img = e.currentTarget instanceof HTMLImageElement ? e.currentTarget : null;
    const hasDimensions = Boolean(img && img.naturalWidth > 0 && img.naturalHeight > 0);
    // Firefox fires `onload` with 0x0 natural dimensions for valid `viewBox`-only SVG favicons
    // lacking root width/height attributes (broken SVGs fire `onerror`, not `onload`).
    if (hasDimensions || isSvgFaviconUrl(expectedSrc)) {
      trackedKey = expectedKey;
      candidateIndex = expectedIndex;
      imgLoaded = true;
    } else {
      advanceCandidate(expectedKey, expectedIndex);
    }
  }

  $effect(() => {
    const key = candidatesKey;
    if (untrack(() => trackedKey) !== key) {
      trackedKey = key;
      candidateIndex = 0;
      imgLoaded = false;
    }
  });

  $effect(() => {
    const el = imgEl;
    const key = candidatesKey;
    const idx = activeIndex;
    const src = activeSrc;
    if (!el || !src) return;
    if (untrack(() => imgLoaded) && untrack(() => trackedKey) === key) return;
    // Only fast-path already-decoded cached images here. Never advance on `complete && naturalWidth === 0`:
    // Chromium reports `complete === true` with `naturalWidth === 0` both before layout and while offscreen
    // for `loading="lazy"` images (which would silently skip candidate 0), and genuine load failures always fire `onerror`.
    if (el.complete && el.naturalWidth > 0 && el.naturalHeight > 0) {
      trackedKey = key;
      candidateIndex = idx;
      imgLoaded = true;
    }
  });
</script>

<span
  class={isLoaded ? 'feed-favicon is-loaded' : `feed-favicon fav-tone-${tone}`}
  class:feed-favicon-sm={size === 'sm'}
  class:feed-favicon-lg={size === 'lg'}
  class:feed-favicon-xl={size === 'xl'}
  aria-hidden="true"
>
  {#if !isLoaded}
    {initial}
  {/if}
  {#if activeSrc}
    {#key `${candidatesKey}\0${activeIndex}`}
      {@const expectedKey = candidatesKey}
      {@const expectedIndex = activeIndex}
      {@const expectedSrc = activeSrc}
      <img
        bind:this={imgEl}
        src={activeSrc}
        alt=""
        loading="lazy"
        decoding="async"
        referrerpolicy="no-referrer"
        onload={(e) => handleLoad(e, expectedKey, expectedIndex, expectedSrc)}
        onerror={() => advanceCandidate(expectedKey, expectedIndex)}
      />
    {/key}
  {/if}
</span>
