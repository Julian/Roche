<script lang="ts">
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { resolveAudioPlayerBarPresentation } from '../lib/utils/audioPlayerBarPresentation';
  import { formatRemainingListeningTime } from '../lib/utils/format';
  import { formatSpeedDisplay } from '../lib/utils/playbackTrim';
  import { createPopoverHandlers } from '../lib/utils/popover';
  import AudioQueueList from './AudioQueueList.svelte';
  import FallbackImg from './FallbackImg.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import MediaScrubber from './MediaScrubber.svelte';
  import PlaybackSettingsPopover from './PlaybackSettingsPopover.svelte';

  let audioEl = $state<HTMLAudioElement | null>(null);
  let drawerEl = $state<HTMLElement | null>(null);
  let settingsPopoverEl = $state<HTMLElement | null>(null);
  let drawerTriggerEl = $state<HTMLButtonElement | null>(null);
  let speedTriggerEl = $state<HTMLButtonElement | null>(null);
  let drawerOpen = $state(false);
  let settingsOpen = $state(false);

  let barPresentation = $derived(
    resolveAudioPlayerBarPresentation({
      isMusicTrack: player.isMusicTrack,
      hasNextQueued: player.hasNextQueued,
      rate: player.rate,
      hasPodcastSpeedOverride: player.hasPodcastSpeedOverride,
      activeSkipIntroSecs: player.activeSkipIntroSecs,
      activeSkipEndingSecs: player.activeSkipEndingSecs,
    }),
  );

  let trackTitleHtml = $derived(
    player.track
      ? (player.track.titleHtml ?? audioQueue.titleHtml[player.track.itemId] ?? null)
      : null,
  );
  let plainTrackTitle = $derived(
    player.track ? (audioQueue.titlePlain[player.track.itemId] ?? player.track.title) : '',
  );
  let plainTrackFeed = $derived(player.track?.feed?.trim() ?? '');
  let isCastingAudio = $derived(player.isCastingCurrentTrack);
  let castDuration = $derived(
    player.track && player.track.duration > 0
      ? player.track.duration
      : chromecast.duration > 0
        ? chromecast.duration
        : 0,
  );
  let castCurrentTime = $derived(player.track?.currentTime ?? chromecast.currentTime ?? 0);
  let castResetKey = $derived(`${player.track?.itemId ?? ''}:${isCastingAudio ? '1' : '0'}`);
  let speedAdjustedRemaining = $derived.by(() => {
    if (!player.track || Math.abs(player.rate - 1) < 0.005) return null;
    if (!Number.isFinite(castDuration) || castDuration <= 0) return null;
    const remRaw = Math.max(0, castDuration - castCurrentTime);
    if (remRaw <= 0) return null;
    const adjustedSecs = remRaw / player.rate;
    const label = formatRemainingListeningTime(adjustedSecs);
    return label ? `${label} at ${formatSpeedDisplay(player.rate)}` : null;
  });

  const drawerPopover = createPopoverHandlers({
    getPopoverEl: () => drawerEl,
    getTriggerEl: () => drawerTriggerEl,
    isOpen: () => drawerOpen,
    setOpen: (open) => {
      drawerOpen = open;
    },
    onBeforeOpen: () => {
      if (!audioQueue.loaded) {
        void audioQueue.load();
      }
    },
  });

  const settingsPopover = createPopoverHandlers({
    getPopoverEl: () => settingsPopoverEl,
    getTriggerEl: () => speedTriggerEl,
    isOpen: () => settingsOpen,
    setOpen: (open) => {
      settingsOpen = open;
    },
    onBeforeOpen: () => {
      if (!feedPrefs.loaded) {
        void feedPrefs.load();
      }
    },
  });

  $effect(() => {
    void player.track?.itemId;
    void chromecast.isConnected;
    if (!player.track) {
      drawerPopover.close(false);
      settingsPopover.close(false);
    }
  });

  $effect(() => {
    player.bindAudioElement(audioEl);
    return () => {
      player.bindAudioElement(null);
    };
  });

  $effect(() => {
    void player.hasActiveTrack;
    void player.hasNextQueued;
    void player.track?.mediaCategory;
    player.syncMediaSessionTransport();
  });
</script>

<svelte:window
  onpagehide={() => {
    if (player.hasActiveTrack) {
      player.persistCurrentTrack();
      player.flushProgress(true);
    }
  }}
/>

<aside id="roche-player-bar" class="player-bar" aria-label="Audio player" hidden={!player.track}>
  <div class="player-inner">
    <div class="player-identity">
      <FallbackImg
        src={player.track?.artworkUrl}
        fallbackSrc={player.track?.artworkFallbackUrl}
        class="player-artwork"
        draggable={false}
      />
      <div class="player-meta">
        <div class="player-title" title={plainTrackTitle}>
          {#if player.track}
            <MathTitle html={trackTitleHtml} text={plainTrackTitle} />
          {/if}
        </div>
        {#if player.errorMessage}
          <div class="player-error" role="alert">{player.errorMessage}</div>
        {:else if plainTrackFeed || speedAdjustedRemaining}
          <div class="player-sub">
            {#if plainTrackFeed}
              <span>{plainTrackFeed}</span>
            {/if}
            {#if plainTrackFeed && speedAdjustedRemaining}
              <span aria-hidden="true">·</span>
            {/if}
            {#if speedAdjustedRemaining}
              <span class="player-speed-rem">{speedAdjustedRemaining}</span>
            {/if}
          </div>
        {/if}
      </div>
    </div>

    <div class="player-controls">
      {#if barPresentation.leadingButtonKind === 'restart'}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={barPresentation.leadingButtonTitle}
          aria-label={barPresentation.leadingButtonAriaLabel}
          onclick={() => player.seekTo(0)}
        >
          <span aria-hidden="true">⏮</span> Restart
        </button>
      {:else}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={barPresentation.leadingButtonTitle}
          onclick={() => player.seekBy(-15)}
        >
          -15s
        </button>
      {/if}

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
        onvolumechange={() => player.handleVolumeChange()}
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
            {player.isPlaying ? 'Pause' : 'Play'}<span class="sr-only">cast audio</span>
          </button>

          <MediaScrubber
            currentTime={castCurrentTime}
            duration={castDuration}
            resetKey={castResetKey}
            ariaLabel="Seek cast audio"
            scrubberClass="cast-scrubber"
            timeClass="cast-time"
            onSeek={(val) => player.seekTo(val)}
          />

          <span class="badge badge-cast" title={chromecast.deviceName ?? 'Chromecast'}>
            {chromecast.deviceName ?? 'Chromecast'}
          </span>

          <button
            type="button"
            class="btn btn-small btn-danger-outline"
            aria-label="Stop casting on Chromecast"
            title="Stop playback on Chromecast"
            onclick={() => chromecast.stopAndDisconnect()}
          >
            Stop
          </button>

          <button
            type="button"
            class="btn btn-small btn-ghost"
            aria-label="Disconnect from Chromecast without stopping playback"
            title="Disconnect (keeps playing on Chromecast)"
            onclick={() => {
              const name = chromecast.deviceName ?? 'Chromecast';
              chromecast.disconnect(false);
              toast.show(`Disconnected from ${name} — playback continues on device`);
            }}
          >
            Disconnect
          </button>
        </div>
      {/if}

      {#if barPresentation.showForwardSkipButton}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title="Forward 30 seconds"
          onclick={() => player.seekBy(30)}
        >
          +30s
        </button>
      {/if}

      <button
        type="button"
        class="btn btn-small btn-ghost"
        title={barPresentation.nextButtonTitle}
        aria-label={barPresentation.nextButtonAriaLabel}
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
        title={barPresentation.speedButtonTitle}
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
          class:is-casting={isCastingAudio}
          aria-pressed={isCastingAudio}
          aria-label={
            isCastingAudio
              ? `Casting to ${chromecast.deviceName ?? 'Chromecast'} — manage Cast device`
              : chromecast.isConnected
                ? `Cast audio to ${chromecast.deviceName ?? 'Chromecast'} (currently busy)`
                : 'Cast audio to Chromecast'
          }
          title={
            isCastingAudio
              ? `Casting to ${chromecast.deviceName ?? 'Chromecast'}`
              : chromecast.isConnected
                ? `Cast to ${chromecast.deviceName ?? 'Chromecast'}`
                : 'Cast audio to Chromecast'
          }
          disabled={chromecast.isConnecting}
          onclick={() => void player.castCurrentTrack()}
        >
          <Icons name="cast" />
        </button>
      {/if}

      {#if player.track}
        <a
          class="btn btn-small btn-ghost player-open-link"
          href={`/reader/${encodeURIComponent(player.track.itemId)}?edition=exact`}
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
    onbeforetoggle={drawerPopover.onbeforetoggle}
    ontoggle={drawerPopover.ontoggle}
  >
    {#if drawerOpen && player.track}
      <AudioQueueList
        compact
        heading="Up Next"
        fallbackFocusEl={drawerTriggerEl}
        onClose={() => drawerPopover.close(true)}
      />
      <div class="up-next-drawer-footer">
        <a class="up-next-full-link" href="/queue" onclick={() => drawerPopover.close(false)}>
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
    aria-label={barPresentation.settingsPopoverAriaLabel}
    onbeforetoggle={settingsPopover.onbeforetoggle}
    ontoggle={settingsPopover.ontoggle}
  >
    {#if settingsOpen && player.track}
      <PlaybackSettingsPopover
        onClose={() => settingsPopover.close(true)}
        onNavigate={() => settingsPopover.close(false)}
      />
    {/if}
  </section>
</aside>

<style>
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
    gap: 0.75rem 1.25rem;
  }

  .player-bar :global(.player-artwork) {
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

  .player-sub {
    font-size: 0.76rem;
    color: var(--ink-faint);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .player-speed-rem {
    font-variant-numeric: tabular-nums;
  }

  .player-error {
    font-size: 0.76rem;
    color: var(--accent);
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

  @media (pointer: coarse) {
    .player-controls .btn,
    .up-next-full-link {
      min-height: 44px;
    }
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

  @media (max-width: 640px) {
    .player-open-link {
      display: none;
    }
    .player-inner {
      gap: 0.45rem 0.75rem;
    }
    .player-controls {
      gap: 0.3rem;
    }
  }

  @media (max-width: 600px) {
    .up-next-drawer {
      inset: auto 0.75rem calc(var(--bottom-dock-height, 4rem) + 0.5rem) 0.75rem;
      width: auto;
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
  }
</style>
