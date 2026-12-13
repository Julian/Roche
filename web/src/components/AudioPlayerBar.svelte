<script lang="ts">
  import { onMount } from 'svelte';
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
  let drawerEl = $state<HTMLElement | null>(null);
  let settingsPopoverEl = $state<HTMLElement | null>(null);
  let drawerTriggerEl = $state<HTMLButtonElement | null>(null);
  let speedTriggerEl = $state<HTMLButtonElement | null>(null);
  let drawerOpen = $state(false);
  let settingsOpen = $state(false);
  let draggingTime = $state<number | null>(null);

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
      closeDrawer(false);
      closeSettings(false);
    }
  });

  function hidePopoverSafely(el: HTMLElement | null): void {
    if (!el || typeof el.hidePopover !== 'function') return;
    try {
      if (el.matches(':popover-open')) {
        el.hidePopover();
      }
    } catch {
      // Ignore if popover is already closed or unsupported
    }
  }

  function handleDrawerBeforeToggle(e: ToggleEvent): void {
    const isOpen = e.newState === 'open';
    drawerOpen = isOpen;
    if (isOpen && !audioQueue.loaded) {
      void audioQueue.load();
    }
  }

  function handleDrawerToggle(e: ToggleEvent): void {
    if (e.newState === 'open' && drawerOpen) {
      drawerEl?.focus();
    } else if (e.newState === 'closed') {
      drawerOpen = false;
    }
  }

  function handleSettingsBeforeToggle(e: ToggleEvent): void {
    const isOpen = e.newState === 'open';
    settingsOpen = isOpen;
    if (isOpen && !feedPrefs.loaded) {
      void feedPrefs.ensureLoaded();
    }
  }

  function handleSettingsToggle(e: ToggleEvent): void {
    if (e.newState === 'open' && settingsOpen) {
      settingsPopoverEl?.focus();
    } else if (e.newState === 'closed') {
      settingsOpen = false;
    }
  }

  function closeDrawer(restoreFocus = false): void {
    hidePopoverSafely(drawerEl);
    drawerOpen = false;
    if (restoreFocus) {
      drawerTriggerEl?.focus();
    }
  }

  function closeSettings(restoreFocus = false): void {
    hidePopoverSafely(settingsPopoverEl);
    settingsOpen = false;
    if (restoreFocus) {
      speedTriggerEl?.focus();
    }
  }

  $effect(() => {
    player.bindAudioElement(audioEl);
    return () => {
      player.bindAudioElement(null);
    };
  });

  $effect(() => {
    void player.hasActiveTrack;
    void player.hasNextQueued;
    player.syncMediaSessionNextTrack();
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
        popovertarget="roche-up-next-drawer"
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
        popovertarget="roche-playback-settings-popover"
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

  <section
    bind:this={drawerEl}
    id="roche-up-next-drawer"
    popover="auto"
    class="up-next-drawer"
    tabindex="-1"
    aria-label="Up Next audio queue"
    onbeforetoggle={handleDrawerBeforeToggle}
    ontoggle={handleDrawerToggle}
  >
    {#if drawerOpen && player.track}
      <AudioQueueList
        compact
        showHeader
        heading="Up Next"
        onClose={() => closeDrawer(true)}
      />
      <div class="up-next-drawer-footer">
        <a
          class="up-next-full-link"
          href="/queue"
          onclick={() => closeDrawer(false)}
        >
          Open full Queue page →
        </a>
      </div>
    {/if}
  </section>

  <section
    bind:this={settingsPopoverEl}
    id="roche-playback-settings-popover"
    popover="auto"
    class="up-next-drawer settings-popover"
    tabindex="-1"
    aria-label="Playback speed and trim settings"
    onbeforetoggle={handleSettingsBeforeToggle}
    ontoggle={handleSettingsToggle}
  >
    {#if settingsOpen && player.track}
      <PlaybackSettingsPopover onClose={() => closeSettings(true)} />
    {/if}
  </section>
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
    position: fixed;
    inset: auto var(--page-gutter) calc(var(--bottom-dock-height, 4rem) + 0.5rem) auto;
    margin: 0;
    width: min(29rem, calc(100vw - 1.5rem));
    max-height: min(65vh, 29rem, calc(100dvh - var(--bottom-dock-height, 4rem) - 1.5rem));
    overflow-y: auto;
    color: var(--ink);
    background: var(--paper);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    padding: 0.85rem 0.95rem;
    box-shadow: 0 -8px 28px var(--shadow-art);
    pointer-events: auto;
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
      inset: auto 0.75rem calc(var(--bottom-dock-height, 4rem) + 0.5rem) 0.75rem;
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
