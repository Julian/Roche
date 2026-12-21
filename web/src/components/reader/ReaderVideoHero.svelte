<script lang="ts">
  import Icons from '../Icons.svelte';

  interface Props {
    thumbnailUrl: string | null;
    itemHref: string | null;
    channelName: string | null;
    durationDisplay: string | null;
    isYouTubeVideo: boolean;
    canCastYouTube: boolean;
    activeTvDeviceName: string | null;
    onVideoLinkClick: (e: MouseEvent) => void;
    onCastVideo: () => void;
    onQueueVideoOnTv: () => void;
  }

  let {
    thumbnailUrl,
    itemHref,
    channelName,
    durationDisplay,
    isYouTubeVideo,
    canCastYouTube,
    activeTvDeviceName,
    onVideoLinkClick,
    onCastVideo,
    onQueueVideoOnTv,
  }: Props = $props();
</script>

<div class="reader-media-box video-hero-card">
  {#if thumbnailUrl}
    {#if itemHref}
      <a
        class="video-hero-thumb-link"
        href={itemHref}
        target={canCastYouTube ? undefined : '_blank'}
        rel="noopener noreferrer"
        tabindex="-1"
        aria-hidden="true"
        onclick={onVideoLinkClick}
      >
        <img
          class="video-hero-thumb"
          src={thumbnailUrl}
          alt=""
          loading="lazy"
          referrerpolicy="no-referrer"
        />
      </a>
    {:else}
      <div class="video-hero-thumb-link">
        <img
          class="video-hero-thumb"
          src={thumbnailUrl}
          alt=""
          loading="lazy"
          referrerpolicy="no-referrer"
        />
      </div>
    {/if}
  {/if}
  <div class="video-hero-body">
    {#if channelName || durationDisplay}
      <div class="video-hero-meta">
        {#if channelName}
          <span class="video-hero-channel">{channelName}</span>
        {/if}
        {#if channelName && durationDisplay}
          <span aria-hidden="true">·</span>
        {/if}
        {#if durationDisplay}
          <span class="video-hero-duration">{durationDisplay}</span>
        {/if}
      </div>
    {/if}
    {#if itemHref || canCastYouTube}
      <div class="video-hero-actions">
        {#if canCastYouTube}
          <button
            type="button"
            class="btn btn-primary"
            onclick={onCastVideo}
          >
            <Icons name="tv" />
            <span>Cast to {activeTvDeviceName}</span>
          </button>
          <button
            type="button"
            class="btn btn-ghost"
            onclick={onQueueVideoOnTv}
          >
            + TV Queue
          </button>
        {/if}
        {#if itemHref}
          <a
            class="btn"
            class:btn-primary={!canCastYouTube}
            class:btn-ghost={canCastYouTube}
            href={itemHref}
            target="_blank"
            rel="noopener noreferrer"
          >
            {isYouTubeVideo ? 'Watch on YouTube ↗' : 'Watch Video ↗'}
            <span class="sr-only"> (opens in new tab)</span>
          </a>
        {/if}
      </div>
    {/if}
  </div>
</div>

<style>
  .video-hero-card {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 1rem 1.25rem;
    border-radius: 2px;
  }

  .video-hero-thumb-link {
    flex: 0 1 15rem;
    max-width: 100%;
    display: block;
    text-decoration: none;
  }

  .video-hero-thumb {
    width: 100%;
    aspect-ratio: 16 / 9;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    display: block;
  }

  .video-hero-body {
    flex: 1 1 12rem;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 0.65rem;
  }

  .video-hero-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem 0.5rem;
    font-size: 0.9rem;
    color: var(--ink-soft);
  }

  .video-hero-channel {
    font-family: var(--display);
    color: var(--ink);
  }

  .video-hero-duration {
    font-family: var(--mono);
    font-size: 0.82rem;
    font-variant-numeric: tabular-nums;
  }

  .video-hero-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
  }
</style>
