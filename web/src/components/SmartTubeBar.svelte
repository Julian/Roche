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
  let isExternal = $derived(playback?.origin === 'external');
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
            {#if isExternal}
              <span class="badge tv-external-badge" title="Video was started outside Roche">
                Started on TV
              </span>
            {/if}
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
          title={isPlaying ? 'Pause TV' : 'Play TV'}
          onclick={() => void smartTube.control(isPlaying ? 'pause' : 'play')}
        >
          <span aria-hidden="true">{isPlaying ? '❚❚' : '▶'}</span>
          {isPlaying ? 'Pause' : 'Play'}<span class="sr-only"> TV playback</span>
        </button>

        <button
          type="button"
          class="btn btn-small btn-ghost tv-seek-step"
          title="Back 15 seconds"
          onclick={() => smartTube.seekBy(-15)}
        >
          -15s<span class="sr-only"> TV</span>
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
          class="btn btn-small btn-ghost tv-seek-step"
          title="Forward 30 seconds"
          onclick={() => smartTube.seekBy(30)}
        >
          +30s<span class="sr-only"> TV</span>
        </button>

        <button
          type="button"
          class="btn btn-small btn-danger-outline tv-stop-btn"
          aria-label="Stop TV playback"
          title="Stop playback on TV"
          onclick={() => void smartTube.control('stop')}
        >
          Stop TV
        </button>

        <span class="tv-controls-divider" aria-hidden="true"></span>

        <button
          type="button"
          class="btn btn-small btn-ghost player-icon-btn"
          aria-label="Disconnect from TV without stopping playback"
          title="Disconnect from TV (keeps playing on TV)"
          onclick={() => smartTube.disconnectDevice()}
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

  .tv-external-badge {
    font-size: 0.66rem;
    padding: 0.04rem 0.32rem;
    flex-shrink: 0;
  }

  .tv-scrub-group {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    min-width: 0;
    max-width: 100%;
  }

  .tv-controls-divider {
    width: 1px;
    height: 1.15rem;
    background: var(--rule);
    margin: 0 0.1rem;
    flex-shrink: 0;
  }

  @media (pointer: coarse) {
    .player-controls .btn {
      min-height: 44px;
      min-width: 44px;
    }
  }

  @media (max-width: 600px) {
    .tv-seek-step,
    .tv-controls-divider {
      display: none;
    }

    .tv-scrub-group {
      order: 10;
      flex: 1 1 100%;
    }
  }
</style>
