<script lang="ts">
  import {
    faviconInitial,
    faviconToneIndex,
    isPublicFaviconHost,
    safeHttpHref,
    stripMathDelimiters,
  } from '../lib/utils/format';

  interface Props {
    title: string;
    url?: string | null;
    imageUrl?: string | null;
    size?: 'sm' | 'md' | 'lg';
  }

  let { title, url = null, imageUrl = null, size = 'md' }: Props = $props();

  let imgFailed = $state(false);

  let host = $derived(isPublicFaviconHost(url));
  let customIconUrl = $derived(safeHttpHref(imageUrl));
  let iconUrl = $derived(
    customIconUrl ?? (host ? `https://icons.duckduckgo.com/ip3/${encodeURIComponent(host)}.ico` : null),
  );
  let cleanTitle = $derived(stripMathDelimiters(title));
  let tone = $derived(faviconToneIndex(host ?? cleanTitle));
  let initial = $derived(faviconInitial(cleanTitle));

  $effect(() => {
    void iconUrl;
    imgFailed = false;
  });
</script>

<span
  class="feed-favicon fav-tone-{tone}"
  class:feed-favicon-sm={size === 'sm'}
  class:feed-favicon-lg={size === 'lg'}
  aria-hidden="true"
>
  {initial}
  {#if iconUrl && !imgFailed}
    <img
      src={iconUrl}
      alt=""
      loading="lazy"
      decoding="async"
      referrerpolicy="no-referrer"
      onerror={() => {
        imgFailed = true;
      }}
    />
  {/if}
</span>
