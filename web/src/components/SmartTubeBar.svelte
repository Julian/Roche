<script lang="ts">
  import { onMount } from 'svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import { formatClockDuration } from '../lib/utils/format';
  import Icons from './Icons.svelte';

  let draggingTime = $state<number | null>(null);

  let playback = $derived(smartTube.activePlayback);
  let isPlaying = $derived(playback?.state === 'playing' || playback?.state === 'buffering');
  let duration = $derived(playback && playback.duration > 0 ? playback.duration : 0);
  let displayTime = $derived(
    draggingTime !== null ? draggingTime : (playback?.currentTime ?? 0),
  );
  let elapsedLabel = $derived(formatClockDuration(displayTime) ?? '0:00');
  let durationLabel = $derived(duration > 0 ? (formatClockDuration(duration) ?? '0:00') : null);
  let scrubValueText = $derived(
    durationLabel ? `${elapsedLabel} of ${durationLabel}` : elapsedLabel,
  );

  $effect(() => {
    void playback?.videoId;
    void playback?.deviceId;
    draggingTime = null;
  });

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

  function handleScrubInput(e: Event): void {
    const val = Number((e.currentTarget as HTMLInputElement).value);
    if (Number.isFinite(val)) {
      draggingTime = val;
    }
  }

  function handleScrubChange(e: Event): void {
    const val = Number((e.currentTarget as HTMLInputElement).value);
    draggingTime = null;
    if (Number.isFinite(val)) {
      smartTube.seekTo(val);
    }
  }
</script>

{#if playback}
  <aside id="roche-tv-bar" class="player-bar tv-bar" aria-label="SmartTube playback">
    <div class="player-inner">
      <div class="player-meta">
        <div class="player-title" title={playback.title}>
          {#if playback.itemId}
            <a class="tv-title-link" href={`/reader/${encodeURIComponent(playback.itemId)}`}>
              {playback.title}
            </a>
          {:else}
            {playback.title}
          {/if}
        </div>
        <div class="player-sub tv-sub">
          <span class="tv-device-tag" title={playback.deviceName}>
            <Icons name="tv" />
            <span class="tv-device-name">{playback.deviceName}</span>
          </span>
          {#if playback.channel}
            <span aria-hidden="true">·</span>
            <span class="tv-channel">{playback.channel}</span>
          {/if}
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
          {isPlaying ? 'Pause' : 'Play'}<span class="sr-only"> SmartTube playback</span>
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
          <input
            type="range"
            class="tv-scrubber"
            aria-label="Seek SmartTube playback"
            aria-valuetext={scrubValueText}
            min="0"
            max={Math.max(1, Math.floor(duration || displayTime || 1))}
            step="1"
            value={Math.floor(displayTime)}
            disabled={duration <= 0}
            oninput={handleScrubInput}
            onchange={handleScrubChange}
          />
          <span class="tv-time" aria-live="off">
            {elapsedLabel}{#if durationLabel} / {durationLabel}{/if}
          </span>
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
          aria-label="Stop and close SmartTube bar"
          title="Stop SmartTube playback"
          onclick={() => void smartTube.control('stop')}
        >
          ×
        </button>
      </div>
    </div>
  </aside>
{/if}

<style>
  .tv-bar {
    pointer-events: auto;
    background: var(--paper-deep);
    border-top: 2px solid var(--rule);
    padding: 0.6rem var(--page-gutter);
    box-shadow: 0 -6px 24px var(--shadow-art);
  }

  .player-inner {
    width: 100%;
    margin: 0;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem 1.25rem;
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

  .player-controls {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    flex-wrap: wrap;
    max-width: 100%;
  }

  .tv-scrub-group {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    min-width: 0;
    max-width: 100%;
  }

  .tv-scrubber {
    width: clamp(6rem, 16vw, 13rem);
    max-width: 100%;
    accent-color: var(--accent);
    cursor: pointer;
  }

  @media (pointer: coarse) {
    .tv-scrubber {
      min-height: 44px;
    }
  }

  .tv-time {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }

  @media (max-width: 600px) {
    .tv-bar {
      padding: 0.55rem 1rem;
    }
    .player-controls {
      width: 100%;
    }
    .tv-scrub-group {
      order: 10;
      flex: 1 1 100%;
    }
    .tv-scrubber {
      flex: 1 1 auto;
      width: auto;
    }
  }
</style>
