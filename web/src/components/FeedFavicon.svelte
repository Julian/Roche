<script lang="ts">
  import { untrack } from 'svelte';
  import {
    faviconInitial,
    faviconToneIndex,
    isFeedProxyHost,
    isPublicFaviconHost,
    isSvgFaviconUrl,
    resolveFaviconCandidates,
    stripMathDelimiters,
  } from '../lib/utils/format';

  interface Props {
    title: string;
    url?: string | null;
    siteUrl?: string | null;
    itemUrl?: string | null;
    imageUrl?: string | null;
    size?: 'sm' | 'md' | 'lg';
  }

  let {
    title,
    url = null,
    siteUrl = null,
    itemUrl = null,
    imageUrl = null,
    size = 'md',
  }: Props = $props();

  let candidates = $derived(resolveFaviconCandidates({ imageUrl, siteUrl, url, itemUrl }));
  let candidatesKey = $derived(candidates.join('\0'));

  let trackedKey = $state('');
  let candidateIndex = $state(0);
  let imgLoaded = $state(false);
  let imgEl = $state<HTMLImageElement | null>(null);

  let activeIndex = $derived(trackedKey === candidatesKey ? candidateIndex : 0);
  let isLoaded = $derived(trackedKey === candidatesKey ? imgLoaded : false);
  let activeSrc = $derived(candidates[activeIndex] ?? null);

  let primaryHost = $derived.by(() => {
    const hosts = [siteUrl, itemUrl, url]
      .map((raw) => isPublicFaviconHost(raw))
      .filter((h): h is string => Boolean(h));
    return hosts.find((h) => !isFeedProxyHost(h)) ?? hosts[0] ?? null;
  });
  let cleanTitle = $derived(stripMathDelimiters(title));
  let tone = $derived(faviconToneIndex(primaryHost ?? cleanTitle));
  let initial = $derived(faviconInitial(cleanTitle));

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
    const img = e.currentTarget as HTMLImageElement | null;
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
