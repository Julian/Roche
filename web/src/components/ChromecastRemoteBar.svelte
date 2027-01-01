<script lang="ts">
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import FallbackImg from './FallbackImg.svelte';
  import Icons from './Icons.svelte';
  import MediaScrubber from './MediaScrubber.svelte';

  let media = $derived(chromecast.remoteMedia);
  let visible = $derived(
    chromecast.isConnected &&
      media !== null &&
      media.playerState !== 'IDLE' &&
      !player.isCastingCurrentTrack,
  );
  let deviceName = $derived(chromecast.deviceName ?? 'Chromecast');
  let isPlaying = $derived(
    media !== null &&
      (media.playerState === 'PLAYING' || media.playerState === 'BUFFERING') &&
      !media.isPaused,
  );
  let duration = $derived(media && media.duration > 0 ? media.duration : 0);
  let resetKey = $derived(`${media?.contentId ?? ''}:${deviceName}`);

  function handleDisconnect(): void {
    const name = deviceName;
    chromecast.disconnect(false);
    toast.show(`Disconnected from ${name} — playback continues on device`);
  }
</script>

{#if visible && media}
  <aside id="roche-cast-remote-bar" class="player-bar" aria-label="Chromecast playback">
    <div class="player-inner">
      <div class="player-identity">
        {#if media.artworkUrl}
          <FallbackImg
            src={media.artworkUrl}
            fallbackSrc={null}
            class="cast-remote-artwork"
            draggable={false}
          />
        {:else}
          <div class="cast-remote-icon-box" aria-hidden="true">
            <Icons name="cast" />
          </div>
        {/if}
        <div class="player-meta">
          <div class="player-title" title={media.title}>
            {#if media.mediaId}
              <a class="cast-title-link" href={`/reader/${encodeURIComponent(media.mediaId)}`}>
                {media.title}
              </a>
            {:else}
              {media.title}
            {/if}
          </div>
          <div class="cast-remote-sub">
            <span class="cast-device-tag" title={deviceName}>
              <Icons name="cast" />
              <span class="cast-device-name">{deviceName}</span>
            </span>
            {#if media.isExternal}
              <span class="badge cast-external-badge" title="Audio was started outside this tab">
                Already playing
              </span>
            {/if}
            {#if media.subtitle}
              <span aria-hidden="true">·</span>
              <span class="cast-subtitle">{media.subtitle}</span>
            {/if}
          </div>
        </div>
      </div>

      <div class="player-controls">
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={isPlaying ? 'Pause Chromecast' : 'Play Chromecast'}
          onclick={() => chromecast.togglePlayPause()}
        >
          <span aria-hidden="true">{isPlaying ? '❚❚' : '▶'}</span>
          {isPlaying ? 'Pause' : 'Play'}<span class="sr-only">Chromecast playback</span>
        </button>

        <button
          type="button"
          class="btn btn-small btn-ghost cast-seek-step"
          title="Back 15 seconds"
          onclick={() => chromecast.seekBy(-15)}
        >
          -15s<span class="sr-only">Chromecast</span>
        </button>

        <div class="cast-scrub-group">
          <MediaScrubber
            currentTime={media.currentTime}
            {duration}
            {resetKey}
            ariaLabel="Seek Chromecast playback"
            scrubberClass="cast-remote-scrubber"
            timeClass="cast-remote-time"
            onSeek={(val) => chromecast.seekTo(val)}
          />
        </div>

        <button
          type="button"
          class="btn btn-small btn-ghost cast-seek-step"
          title="Forward 30 seconds"
          onclick={() => chromecast.seekBy(30)}
        >
          +30s<span class="sr-only">Chromecast</span>
        </button>

        <button
          type="button"
          class="btn btn-small btn-danger-outline"
          aria-label="Stop playback on Chromecast"
          title="Stop playback on Chromecast"
          onclick={() => chromecast.stopAndDisconnect()}
        >
          Stop
        </button>

        <span class="cast-controls-divider" aria-hidden="true"></span>

        <button
          type="button"
          class="btn btn-small btn-ghost player-icon-btn"
          aria-label="Disconnect from Chromecast without stopping playback"
          title="Disconnect (keeps playing on Chromecast)"
          onclick={handleDisconnect}
        >
          ×
        </button>
      </div>
    </div>
  </aside>
{/if}

<style>
  .player-bar :global(.cast-remote-artwork) {
    width: 2.5rem;
    height: 2.5rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    object-fit: cover;
    display: block;
    flex-shrink: 0;
    user-select: none;
    -webkit-user-drag: none;
  }

  .cast-remote-icon-box {
    width: 2.5rem;
    height: 2.5rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper-deep);
    color: var(--accent);
    display: flex;
    align-items: center;
    justify-content: center;
    flex-shrink: 0;
  }

  .cast-title-link {
    color: inherit;
    text-decoration: none;
  }

  .cast-title-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .cast-remote-sub {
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

  .cast-device-tag {
    display: inline-flex;
    align-items: center;
    gap: 0.28rem;
    color: var(--accent);
    font-weight: 600;
    min-width: 0;
    max-width: 100%;
    overflow: hidden;
  }

  .cast-device-name,
  .cast-subtitle {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .cast-external-badge {
    font-size: 0.66rem;
    padding: 0.04rem 0.32rem;
    flex-shrink: 0;
  }

  .cast-scrub-group {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    min-width: 0;
    max-width: 100%;
  }

  .cast-controls-divider {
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
    .cast-seek-step,
    .cast-controls-divider {
      display: none;
    }

    .cast-scrub-group {
      order: 10;
      flex: 1 1 100%;
    }
  }
</style>
