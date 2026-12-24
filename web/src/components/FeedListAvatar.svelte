<script lang="ts">
  import type { FeedType } from '../lib/api/types';
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { safeUsableArtworkUrl } from '../lib/utils/urlSecurity';
  import { hasFeedCoverArt } from '../lib/utils/viewMode';
  import FeedFavicon from './FeedFavicon.svelte';

  interface Props {
    title: string;
    feedType: FeedType;
    thumbnailUrl?: string | null;
    faviconCandidates?: readonly string[];
    size?: 'sm' | 'lg';
  }

  let {
    title,
    feedType,
    thumbnailUrl = null,
    faviconCandidates = [],
    size = 'lg',
  }: Props = $props();

  let allowCover = $derived(hasFeedCoverArt({ feed_type: feedType, thumbnail_url: thumbnailUrl }));
  const img = createFallbackImageState({
    getSrc: () => (allowCover ? thumbnailUrl : null),
    sanitize: safeUsableArtworkUrl,
  });
</script>

{#if img.hasImage && img.activeSrc}
  {#key img.activeSrc}
    {@const expectedSrc = img.activeSrc}
    <span
      class="feed-list-avatar"
      class:is-sm={size === 'sm'}
      aria-hidden="true"
    >
      <img
        class="feed-list-avatar-img"
        class:is-focal-top={feedType === 'youtube'}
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
{:else}
  <FeedFavicon {title} candidates={faviconCandidates} {size} />
{/if}

<style>
  .feed-list-avatar {
    position: relative;
    display: inline-block;
    width: 2.75rem;
    height: 2.75rem;
    border-radius: 3px;
    border: 1px solid var(--rule);
    background: var(--paper);
    overflow: hidden;
    flex-shrink: 0;
  }

  .feed-list-avatar.is-sm {
    width: 1.25rem;
    height: 1.25rem;
    border-radius: 2.5px;
    vertical-align: middle;
  }

  .feed-list-avatar-img {
    width: 100%;
    height: 100%;
    object-fit: cover;
    object-position: center;
    display: block;
    user-select: none;
    -webkit-user-drag: none;
  }

  .feed-list-avatar-img.is-focal-top {
    object-position: center 20%;
  }
</style>
