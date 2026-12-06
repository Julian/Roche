<script lang="ts">
  import { onMount } from 'svelte';
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { formatClockDuration } from '../lib/utils/format';
  import Icons from './Icons.svelte';

  let audioEl = $state<HTMLAudioElement | null>(null);
  let draggingTime = $state<number | null>(null);

  let isCastingAudio = $derived(chromecast.isConnected && player.track !== null);
  let castDuration = $derived(
    player.track && player.track.duration > 0
      ? player.track.duration
      : chromecast.duration > 0
        ? chromecast.duration
        : 0,
  );
  let castDisplayTime = $derived(
    draggingTime !== null ? draggingTime : (player.track?.currentTime ?? chromecast.currentTime ?? 0),
  );
  let castElapsedLabel = $derived(formatClockDuration(castDisplayTime) ?? '0:00');
  let castDurationLabel = $derived(
    castDuration > 0 ? (formatClockDuration(castDuration) ?? '0:00') : null,
  );
  let castValueText = $derived(
    castDurationLabel ? `${castElapsedLabel} of ${castDurationLabel}` : castElapsedLabel,
  );

  $effect(() => {
    void player.track?.itemId;
    void chromecast.isConnected;
    draggingTime = null;
  });

  $effect(() => {
    player.bindAudioElement(audioEl);
    return () => {
      player.bindAudioElement(null);
    };
  });

  onMount(() => {
    const onPageHide = () => {
      if (player.hasActiveTrack) {
        player.flushProgress(true);
      }
    };
    window.addEventListener('pagehide', onPageHide);
    return () => {
      window.removeEventListener('pagehide', onPageHide);
    };
  });

  function handleCastScrubInput(e: Event): void {
    const val = Number((e.currentTarget as HTMLInputElement).value);
    if (Number.isFinite(val)) {
      draggingTime = val;
    }
  }

  function handleCastScrubChange(e: Event): void {
    const val = Number((e.currentTarget as HTMLInputElement).value);
    draggingTime = null;
    if (Number.isFinite(val)) {
      player.seekTo(val);
    }
  }
</script>

<aside
  id="roche-player-bar"
  class="player-bar"
  aria-label="Audio player"
  hidden={!player.track}
>
  <div class="player-inner">
    <div class="player-meta">
      <div class="player-title" title={player.track?.title ?? ''}>
        {player.track?.title ?? ''}
      </div>
      {#if player.errorMessage}
        <div class="player-error" role="alert">{player.errorMessage}</div>
      {:else if player.track?.feed}
        <div class="player-sub">{player.track.feed}</div>
      {/if}
    </div>

    <div class="player-controls">
      <button
        type="button"
        class="btn btn-small btn-ghost"
        title="Back 15 seconds"
        onclick={() => player.seekBy(-15)}
      >
        -15s
      </button>

      <audio
        id="roche-audio"
        bind:this={audioEl}
        controls
        preload="metadata"
        hidden={isCastingAudio}
        onloadedmetadata={() => player.handleLoadedMetadata()}
        onplay={() => player.handlePlay()}
        onpause={() => player.handlePause()}
        ontimeupdate={() => player.handleTimeUpdate()}
        onended={() => player.handleEnded()}
        onerror={() => player.handleError()}
      ></audio>

      {#if isCastingAudio}
        <div class="cast-transport">
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => player.togglePlayPause()}
          >
            <span aria-hidden="true">{player.isPlaying ? '❚❚' : '▶'}</span>
            {player.isPlaying ? 'Pause' : 'Play'}<span class="sr-only"> cast audio</span>
          </button>

          <input
            type="range"
            class="cast-scrubber"
            aria-label="Seek cast audio"
            aria-valuetext={castValueText}
            min="0"
            max={Math.max(1, Math.floor(castDuration || castDisplayTime || 1))}
            step="1"
            value={Math.floor(castDisplayTime)}
            disabled={castDuration <= 0}
            oninput={handleCastScrubInput}
            onchange={handleCastScrubChange}
          />

          <span class="cast-time" aria-live="off">
            {castElapsedLabel}{#if castDurationLabel} / {castDurationLabel}{/if}
          </span>

          <span class="badge badge-cast" title={chromecast.deviceName ?? 'Chromecast'}>
            {chromecast.deviceName ?? 'Chromecast'}
          </span>

          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => chromecast.disconnect(true)}
          >
            Disconnect
          </button>
        </div>
      {/if}

      <button
        type="button"
        class="btn btn-small btn-ghost"
        title="Forward 30 seconds"
        onclick={() => player.seekBy(30)}
      >
        +30s
      </button>

      <button
        type="button"
        class="btn btn-small btn-ghost"
        title="Cycle playback speed"
        onclick={() => player.cycleSpeed()}
      >
        {player.rate}x
      </button>

      {#if player.track?.audioUrl}
        <button
          type="button"
          class="btn btn-small btn-ghost player-icon-btn cast-trigger-btn"
          class:is-casting={chromecast.isConnected}
          aria-pressed={chromecast.isConnected}
          aria-label={chromecast.isConnected
            ? `Casting to ${chromecast.deviceName ?? 'Chromecast'} — manage Cast device`
            : 'Cast audio to Chromecast'}
          title={chromecast.isConnected
            ? `Casting to ${chromecast.deviceName ?? 'Chromecast'}`
            : 'Cast audio to Chromecast'}
          disabled={chromecast.isConnecting}
          onclick={() => void player.castCurrentTrack()}
        >
          <Icons name="cast" />
        </button>
      {/if}

      {#if player.track}
        <a
          class="btn btn-small btn-ghost"
          href={`/reader/${encodeURIComponent(player.track.itemId)}`}
        >
          Open
        </a>
      {/if}

      <button
        type="button"
        class="btn btn-small btn-ghost player-icon-btn"
        aria-label="Close audio player"
        title="Close audio player"
        onclick={() => player.close()}
      >
        ×
      </button>
    </div>
  </div>
</aside>

<style>
  .player-bar {
    pointer-events: auto;
    background: var(--paper-deep);
    border-top: 2px solid var(--rule);
    padding: 0.6rem var(--page-gutter);
    box-shadow: 0 -6px 24px var(--shadow-art);
  }

  .player-bar[hidden] {
    display: none;
  }

  .player-inner {
    width: 100%;
    margin: 0;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.75rem 1.25rem;
    flex-wrap: wrap;
  }

  .player-meta {
    flex: 1 1 13rem;
    min-width: 0;
  }

  .player-title {
    font-family: var(--display);
    font-size: 0.94rem;
    color: var(--ink);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .player-sub {
    font-size: 0.76rem;
    color: var(--ink-faint);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .player-error {
    font-size: 0.76rem;
    color: var(--accent);
  }

  .player-controls {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    flex-wrap: wrap;
    max-width: 100%;
  }

  .player-controls audio {
    height: 32px;
    max-width: min(22rem, 100%);
  }

  .player-controls audio[hidden] {
    display: none;
  }

  .cast-transport {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    flex-wrap: wrap;
    max-width: 100%;
  }

  .cast-scrubber {
    width: clamp(6rem, 16vw, 13rem);
    max-width: 100%;
    accent-color: var(--accent);
    cursor: pointer;
  }

  @media (pointer: coarse) {
    .cast-scrubber {
      min-height: 44px;
    }
  }

  .cast-time {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }

  .badge-cast {
    color: var(--accent);
    border-color: var(--accent);
    display: inline-block;
    min-width: 0;
    max-width: min(12rem, 100%);
    overflow: hidden;
    text-overflow: ellipsis;
    vertical-align: middle;
  }

  .cast-trigger-btn.is-casting {
    color: var(--accent);
    border-color: var(--accent);
  }

  .cast-trigger-btn.is-casting :global(.icon) {
    color: currentColor;
  }

  @media (max-width: 600px) {
    .player-bar {
      padding: 0.55rem 1rem;
    }
    .player-controls {
      width: 100%;
    }
    .player-controls audio {
      order: 10;
      flex: 1 1 100%;
      max-width: 100%;
    }
    .cast-transport {
      order: 10;
      flex: 1 1 100%;
    }
    .cast-scrubber {
      flex: 1 1 auto;
      width: auto;
    }
  }
</style>
