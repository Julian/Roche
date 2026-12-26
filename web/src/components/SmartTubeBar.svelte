<script lang="ts">
  import { onMount } from 'svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { resolveYoutubeThumbnailFallback } from '../lib/utils/thumbnails';
  import FallbackImg from './FallbackImg.svelte';
  import Icons from './Icons.svelte';
  import MediaScrubber from './MediaScrubber.svelte';

  let playback = $derived(smartTube.activePlayback);
  let dearrowPlayback = $derived(
    playback ? dearrow.resolveByVideoId(playback.videoId, playback.title) : null,
  );
  let ytFallbackThumb = $derived(
    playback ? resolveYoutubeThumbnailFallback(null, playback.videoId) : null,
  );
  let playbackTitle = $derived(dearrowPlayback?.title ?? playback?.title ?? '');
  let playbackChannel = $derived(playback?.channel ?? '');
  let isPlaying = $derived(playback?.state === 'playing' || playback?.state === 'buffering');
  let duration = $derived(playback && playback.duration > 0 ? playback.duration : 0);
  let resetKey = $derived(`${playback?.videoId ?? ''}:${playback?.deviceId ?? ''}`);

  onMount(() => {
    const onPageHide = () => {
      if (smartTube.hasActivePlayback) {
        smartTube.flushProgress(true);
      }
    };
    window.addEventListener('pagehide', onPageHide);
    return () => {
      window.removeEventListener('pagehide', onPageHide);
    };
  });
</script>

{#if playback}
  <aside id="roche-tv-bar" class="player-bar" aria-label="TV playback">
    <div class="player-inner">
      <div class="player-identity">
        <FallbackImg
          src={dearrowPlayback?.thumbnailUrl ?? ytFallbackThumb}
          fallbackSrc={dearrowPlayback?.fallbackThumbnailUrl ?? ytFallbackThumb}
          class="tv-thumb"
          draggable={false}
        />
        <div class="player-meta">
          <div class="player-title" title={playbackTitle}>
            {#if playback.itemId}
              <a class="tv-title-link" href={`/reader/${encodeURIComponent(playback.itemId)}`}>
                {playbackTitle}
              </a>
            {:else}
              {playbackTitle}
            {/if}
          </div>
          <div class="tv-sub">
            <span class="tv-device-tag" title={playback.deviceName}>
              <Icons name="tv" />
              <span class="tv-device-name">{playback.deviceName}</span>
            </span>
            {#if playbackChannel}
              <span aria-hidden="true">·</span>
              <span class="tv-channel">{playbackChannel}</span>
            {/if}
          </div>
        </div>
      </div>

      <div class="player-controls">
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={isPlaying ? 'Pause' : 'Play'}
          onclick={() => void smartTube.control(isPlaying ? 'pause' : 'play')}
        >
          <span aria-hidden="true">{isPlaying ? '❚❚' : '▶'}</span>
          {isPlaying ? 'Pause' : 'Play'}<span class="sr-only"> TV playback</span>
        </button>

        <button
          type="button"
          class="btn btn-small btn-ghost"
          title="Back 15 seconds"
          onclick={() => smartTube.seekBy(-15)}
        >
          -15s
        </button>

        <div class="tv-scrub-group">
          <MediaScrubber
            currentTime={playback.currentTime}
            {duration}
            {resetKey}
            ariaLabel="Seek TV playback"
            scrubberClass="tv-scrubber"
            timeClass="tv-time"
            onSeek={(val) => smartTube.seekTo(val)}
          />
        </div>

        <button
          type="button"
          class="btn btn-small btn-ghost"
          title="Forward 30 seconds"
          onclick={() => smartTube.seekBy(30)}
        >
          +30s
        </button>

        <button
          type="button"
          class="btn btn-small btn-ghost player-icon-btn"
          aria-label="Stop and close TV bar"
          title="Stop TV playback"
          onclick={() => void smartTube.control('stop')}
        >
          ×
        </button>
      </div>
    </div>
  </aside>
{/if}

<style>
  .player-bar :global(.tv-thumb) {
    width: 4rem;
    height: 2.25rem;
    aspect-ratio: 16 / 9;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    object-fit: cover;
    display: block;
    flex-shrink: 0;
    user-select: none;
    -webkit-user-drag: none;
  }

  .tv-title-link {
    color: inherit;
    text-decoration: none;
  }

  .tv-title-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .tv-sub {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    font-size: 0.76rem;
    color: var(--ink-faint);
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .tv-device-tag {
    display: inline-flex;
    align-items: center;
    gap: 0.28rem;
    color: var(--accent);
    font-weight: 600;
    min-width: 0;
    max-width: 100%;
    overflow: hidden;
  }

  .tv-device-name {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .tv-channel {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    min-width: 0;
  }

  .tv-scrub-group {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    min-width: 0;
    max-width: 100%;
  }

  @media (max-width: 600px) {
    .tv-scrub-group {
      order: 10;
      flex: 1 1 100%;
    }
  }
</style>
