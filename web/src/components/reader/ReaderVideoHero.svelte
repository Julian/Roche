<script lang="ts">
  import Icons from '../Icons.svelte';

  interface Props {
    thumbnailUrl: string | null;
    itemHref: string | null;
    channelName: string | null;
    durationDisplay: string | null;
    isYouTubeVideo: boolean;
    isStaticVideo?: boolean;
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
    isStaticVideo = false,
    canCastYouTube,
    activeTvDeviceName,
    onVideoLinkClick,
    onCastVideo,
    onQueueVideoOnTv,
  }: Props = $props();
</script>

{#if isStaticVideo}
  <div class="reader-media-box video-static-strip" role="region" aria-label="Secondary video upload">
    <div class="video-static-info">
      <span class="video-static-label">
        {isYouTubeVideo ? 'YouTube upload (static image)' : 'Video upload (static image)'}
      </span>
      {#if channelName}
        <span aria-hidden="true">·</span>
        <span class="video-static-channel">{channelName}</span>
      {/if}
      {#if durationDisplay}
        <span aria-hidden="true">·</span>
        <span class="video-hero-duration">{durationDisplay}</span>
      {/if}
    </div>

    {#if itemHref || canCastYouTube}
      <div class="video-static-actions">
        {#if canCastYouTube}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={onCastVideo}
          >
            <Icons name="tv" />
            <span>Cast to {activeTvDeviceName}</span>
          </button>
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={onQueueVideoOnTv}
          >
            + TV Queue
          </button>
        {/if}
        {#if itemHref}
          <a
            class="btn btn-small btn-ghost"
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
{:else}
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
{/if}

<style>
  .video-hero-card {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 1rem 1.25rem;
    border-radius: 2px;
  }

  .video-static-strip {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 0.85rem;
    padding: 0.55rem 0.85rem;
    border-radius: 2px;
  }

  .video-static-info {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.3rem 0.45rem;
    font-size: 0.84rem;
    color: var(--ink-soft);
    min-width: 0;
  }

  .video-static-label {
    color: var(--ink-soft);
  }

  .video-static-channel {
    font-family: var(--display);
    color: var(--ink);
  }

  .video-static-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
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
