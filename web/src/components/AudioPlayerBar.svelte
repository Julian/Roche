<script lang="ts">
  import { onMount, tick } from 'svelte';
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { formatClockDuration } from '../lib/utils/format';
  import { formatSpeedDisplay, formatTrimClock } from '../lib/utils/playbackTrim';
  import AudioQueueList from './AudioQueueList.svelte';
  import Icons from './Icons.svelte';
  import PlaybackSettingsPopover from './PlaybackSettingsPopover.svelte';

  let audioEl = $state<HTMLAudioElement | null>(null);
  let playerBarEl = $state<HTMLElement | null>(null);
  let drawerEl = $state<HTMLElement | null>(null);
  let settingsPopoverEl = $state<HTMLElement | null>(null);
  let drawerTriggerEl = $state<HTMLButtonElement | null>(null);
  let speedTriggerEl = $state<HTMLButtonElement | null>(null);
  let activePopover = $state<'none' | 'upnext' | 'settings'>('none');
  let draggingTime = $state<number | null>(null);

  let drawerOpen = $derived(activePopover === 'upnext');
  let settingsOpen = $derived(activePopover === 'settings');
  let speedButtonTitle = $derived.by(() => {
    const parts = [`Playback settings · ${formatSpeedDisplay(player.rate)}`];
    if (player.hasPodcastSpeedOverride) parts.push('podcast speed');
    if (player.activeSkipIntroSecs > 0 || player.activeSkipEndingSecs > 0) {
      parts.push(
        `skip ${formatTrimClock(player.activeSkipIntroSecs)}/${formatTrimClock(player.activeSkipEndingSecs)}`,
      );
    }
    return parts.join(' · ');
  });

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
    if (!player.track) {
      activePopover = 'none';
    }
  });

  $effect(() => {
    if (activePopover === 'none' || typeof document === 'undefined') return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        closePopover(true);
      }
    };
    const onPointerDown = (e: PointerEvent) => {
      if (!playerBarEl) return;
      const target = e.target as Node | null;
      if (target && !playerBarEl.contains(target)) {
        activePopover = 'none';
      }
    };
    document.addEventListener('keydown', onKeyDown);
    document.addEventListener('pointerdown', onPointerDown);
    return () => {
      document.removeEventListener('keydown', onKeyDown);
      document.removeEventListener('pointerdown', onPointerDown);
    };
  });

  function toggleDrawer(): void {
    const next = activePopover === 'upnext' ? 'none' : 'upnext';
    activePopover = next;
    if (next === 'upnext') {
      if (!audioQueue.loaded) {
        void audioQueue.load();
      }
      void tick().then(() => {
        drawerEl?.focus();
      });
    }
  }

  function toggleSettingsPopover(): void {
    const next = activePopover === 'settings' ? 'none' : 'settings';
    activePopover = next;
    if (next === 'settings') {
      if (!feedPrefs.loaded) {
        void feedPrefs.ensureLoaded();
      }
      void tick().then(() => {
        settingsPopoverEl?.focus();
      });
    }
  }

  function closePopover(restoreFocus = false): void {
    const prev = activePopover;
    activePopover = 'none';
    if (restoreFocus) {
      if (prev === 'upnext') {
        drawerTriggerEl?.focus();
      } else if (prev === 'settings') {
        speedTriggerEl?.focus();
      }
    }
  }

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
  bind:this={playerBarEl}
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
        onseeked={() => player.handleSeeked()}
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
        title={player.hasNextQueued ? 'Play next queued episode' : 'No next episode in Up Next'}
        aria-label="Play next queued episode"
        disabled={!player.hasNextQueued}
        onclick={() => player.skipToNext()}
      >
        Next <span aria-hidden="true">⏭</span>
      </button>

      <button
        bind:this={drawerTriggerEl}
        type="button"
        class="btn btn-small btn-ghost up-next-toggle"
        class:is-open={drawerOpen}
        aria-expanded={drawerOpen}
        aria-controls="roche-up-next-drawer"
        onclick={toggleDrawer}
      >
        <span>Up Next</span>
        {#if audioQueue.count > 0}
          <span class="up-next-badge">{audioQueue.count}</span>
        {/if}
      </button>

      <button
        bind:this={speedTriggerEl}
        type="button"
        class="btn btn-small btn-ghost speed-toggle-btn"
        class:is-open={settingsOpen}
        class:has-overrides={player.hasActivePodcastOverrides}
        title={speedButtonTitle}
        aria-label={`Playback settings, current speed ${formatSpeedDisplay(player.rate)}`}
        aria-expanded={settingsOpen}
        aria-controls="roche-playback-settings-popover"
        onclick={toggleSettingsPopover}
      >
        <span class="speed-toggle-label">{formatSpeedDisplay(player.rate)}</span>
        {#if player.hasActivePodcastOverrides}
          <span class="override-dot" aria-hidden="true"></span>
        {/if}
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

  {#if drawerOpen && player.track}
    <section
      bind:this={drawerEl}
      id="roche-up-next-drawer"
      class="up-next-drawer"
      tabindex="-1"
      aria-label="Up Next audio queue"
    >
      <AudioQueueList
        compact
        showHeader
        heading="Up Next"
        onClose={() => closePopover(true)}
      />
      <div class="up-next-drawer-footer">
        <a
          class="up-next-full-link"
          href="/queue"
          onclick={() => {
            activePopover = 'none';
          }}
        >
          Open full Queue page →
        </a>
      </div>
    </section>
  {/if}

  {#if settingsOpen && player.track}
    <section
      bind:this={settingsPopoverEl}
      id="roche-playback-settings-popover"
      class="up-next-drawer settings-popover"
      tabindex="-1"
      aria-label="Playback speed and trim settings"
    >
      <PlaybackSettingsPopover onClose={() => closePopover(true)} />
    </section>
  {/if}
</aside>

<style>
  .player-bar {
    position: relative;
    pointer-events: auto;
    background: var(--paper-deep);
    border-top: 2px solid var(--rule);
    padding: 0.6rem var(--page-gutter);
    box-shadow: 0 -6px 24px var(--shadow-art);
  }

  .up-next-drawer {
    position: absolute;
    bottom: calc(100% + 0.5rem);
    right: var(--page-gutter);
    width: min(29rem, calc(100vw - 1.5rem));
    max-height: min(65vh, 29rem);
    overflow-y: auto;
    background: var(--paper);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    padding: 0.85rem 0.95rem;
    box-shadow: 0 -8px 28px var(--shadow-art);
    z-index: 85;
  }

  .up-next-drawer:focus {
    outline: none;
  }

  .up-next-drawer:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  .up-next-drawer-footer {
    margin-top: 0.6rem;
    padding-top: 0.5rem;
    border-top: 1px solid var(--rule-soft);
    display: flex;
    justify-content: flex-end;
  }

  .up-next-full-link {
    display: inline-flex;
    align-items: center;
    font-size: 0.78rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .up-next-full-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .settings-popover {
    width: min(24.5rem, calc(100vw - 1.5rem));
  }

  .up-next-toggle.is-open,
  .speed-toggle-btn.is-open {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

  .speed-toggle-label {
    font-family: var(--mono);
    font-variant-numeric: tabular-nums;
  }

  .speed-toggle-btn.has-overrides {
    border-color: var(--accent);
  }

  .override-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--accent);
    flex-shrink: 0;
  }

  .speed-toggle-btn.is-open .override-dot {
    background: var(--paper);
  }

  .up-next-badge {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    min-width: 1.25rem;
    padding: 0.02rem 0.32rem;
    border-radius: 2px;
    font-family: var(--mono);
    font-size: 0.7rem;
    font-variant-numeric: tabular-nums;
    background: var(--badge-bg);
    color: var(--ink-soft);
    border: 1px solid var(--rule);
  }

  .up-next-toggle.is-open .up-next-badge {
    background: var(--paper);
    color: var(--ink);
    border-color: var(--paper);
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
    .player-controls .btn,
    .up-next-full-link {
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
    .up-next-drawer {
      right: 0.75rem;
      left: 0.75rem;
      width: auto;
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
