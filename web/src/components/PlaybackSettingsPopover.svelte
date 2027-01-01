<script lang="ts">
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { resolveOpenNotesLinkLabel } from '../lib/utils/audioPlayerBarPresentation';
  import {
    formatSpeedDisplay,
    formatTrimClock,
    MAX_TRIM_SECS,
    PLAYBACK_SPEED_MAX,
    PLAYBACK_SPEED_MIN,
    PLAYBACK_SPEED_STEP,
    PLAYER_SPEED_PRESETS,
  } from '../lib/utils/playbackTrim';
  import {
    VOLUME_BOOST_OPTIONS,
    volumeBoostChoiceToValue,
    volumeBoostLabel,
    volumeBoostValueToChoice,
    type VolumeBoostChoice,
  } from '../lib/utils/podcastSettings';

  interface Props {
    onClose: () => void;
    onNavigate?: () => void;
  }

  let { onClose, onNavigate }: Props = $props();

  let savingPref = $state(false);

  let feedId = $derived(player.track?.feedId ?? null);
  let podcastName = $derived(player.track?.feed?.trim() || 'this podcast');
  let currentTimeSec = $derived(Math.max(0, player.track?.currentTime ?? 0));
  let durationSec = $derived(
    player.track && player.track.duration > 0
      ? player.track.duration
      : chromecast.duration > 0
        ? chromecast.duration
        : 0,
  );
  let introCaptureSec = $derived(Math.round(currentTimeSec));
  let outroRemainingSec = $derived(
    durationSec > 0 ? Math.max(0, Math.round(durationSec - currentTimeSec)) : 0,
  );
  let canSetIntro = $derived(introCaptureSec > 0 && introCaptureSec <= MAX_TRIM_SECS);
  let canSetOutro = $derived(
    durationSec > 0 && outroRemainingSec > 0 && outroRemainingSec <= MAX_TRIM_SECS,
  );
  let introTitle = $derived.by(() => {
    if (introCaptureSec <= 0) return 'Seek past 0:00 to set skip intro';
    if (introCaptureSec > MAX_TRIM_SECS) {
      return `Current position exceeds ${MAX_TRIM_SECS}s maximum`;
    }
    return `Set skip intro to ${formatTrimClock(introCaptureSec)}`;
  });
  let outroTitle = $derived.by(() => {
    if (durationSec <= 0) return 'Waiting for episode duration';
    if (outroRemainingSec <= 0) return 'Already at end of episode';
    if (outroRemainingSec > MAX_TRIM_SECS) {
      return `Remaining time exceeds ${MAX_TRIM_SECS}s maximum`;
    }
    return `Set skip outro to last ${formatTrimClock(outroRemainingSec)}`;
  });
  let disabledTrimHint = $derived.by(() => {
    const hints: string[] = [];
    if (!canSetIntro) {
      hints.push(
        introCaptureSec <= 0
          ? 'Play past 0:00 to set intro.'
          : `Intro position exceeds ${formatTrimClock(MAX_TRIM_SECS)} max.`,
      );
    }
    if (!canSetOutro) {
      if (durationSec <= 0) {
        hints.push('Waiting for episode duration to set outro.');
      } else if (outroRemainingSec <= 0) {
        hints.push('Already at end of episode.');
      } else {
        hints.push(`Remaining time exceeds ${formatTrimClock(MAX_TRIM_SECS)} max for outro.`);
      }
    }
    return hints.length > 0 ? hints.join(' ') : null;
  });
  let hasTrim = $derived(player.activeSkipIntroSecs > 0 || player.activeSkipEndingSecs > 0);
  let volumeBoostChoice = $derived(volumeBoostValueToChoice(player.activeVolumeBoost));
  let openNotesLinkLabel = $derived(resolveOpenNotesLinkLabel(player.isMusicTrack));

  async function handleVolumeBoostChange(
    e: Event & { currentTarget: HTMLSelectElement },
  ): Promise<void> {
    const select = e.currentTarget;
    if (!feedId || savingPref) {
      select.value = volumeBoostChoice;
      return;
    }
    const nextChoice = select.value as VolumeBoostChoice;
    const nextValue = volumeBoostChoiceToValue(nextChoice);
    const prevValue = player.activeVolumeBoost;
    savingPref = true;
    player.syncVolumeBoostSetting(feedId, nextValue);
    try {
      const updated = await feedPrefs.updatePodcastPlaybackPrefs(feedId, {
        volume_boost: nextValue,
      });
      if (updated) {
        toast.show(`Volume boost: ${volumeBoostLabel(updated.volume_boost)}`);
      } else {
        player.syncVolumeBoostSetting(feedId, prevValue);
      }
    } finally {
      savingPref = false;
      select.value = volumeBoostValueToChoice(player.activeVolumeBoost);
    }
  }

  async function handleRememberChange(
    e: Event & { currentTarget: HTMLInputElement },
  ): Promise<void> {
    const input = e.currentTarget;
    const checked = input.checked;
    if (savingPref) {
      input.checked = player.hasPodcastSpeedOverride;
      return;
    }
    savingPref = true;
    try {
      await player.setRememberSpeedForPodcast(checked);
    } finally {
      savingPref = false;
      input.checked = player.hasPodcastSpeedOverride;
    }
  }

  async function handleSetIntro(): Promise<void> {
    if (!feedId || !canSetIntro || savingPref) return;
    const targetSecs = introCaptureSec;
    savingPref = true;
    try {
      const updated = await feedPrefs.updatePodcastPlaybackPrefs(feedId, {
        skip_intro_secs: targetSecs,
      });
      if (updated) {
        toast.show(`Skip intro set to ${formatTrimClock(targetSecs)}`);
      }
    } finally {
      savingPref = false;
    }
  }

  async function handleSetOutro(): Promise<void> {
    if (!feedId || !canSetOutro || savingPref) return;
    const targetSecs = outroRemainingSec;
    const prevEndingSecs = player.activeSkipEndingSecs;
    savingPref = true;
    player.syncSkipEndingSetting(feedId, targetSecs, { bypassCurrent: true });
    try {
      const updated = await feedPrefs.updatePodcastPlaybackPrefs(feedId, {
        skip_ending_secs: targetSecs,
      });
      if (updated) {
        toast.show(`Skip outro set to ${formatTrimClock(targetSecs)}`);
      } else {
        player.syncSkipEndingSetting(feedId, prevEndingSecs);
      }
    } finally {
      savingPref = false;
    }
  }

  async function handleResetTrim(): Promise<void> {
    if (!feedId || savingPref) return;
    savingPref = true;
    try {
      const updated = await feedPrefs.updatePodcastPlaybackPrefs(feedId, {
        skip_intro_secs: 0,
        skip_ending_secs: 0,
      });
      if (updated) {
        player.syncSkipEndingSetting(feedId, 0);
        toast.show('Reset intro & outro trim');
      }
    } finally {
      savingPref = false;
    }
  }
</script>

<div class="ps-shell">
  <div class="ps-header">
    <div class="ps-header-left">
      <h3 class="ps-heading">Playback Settings</h3>
      {#if player.isMusicTrack}
        <span class="badge">Session speed</span>
      {:else if feedId}
        <span class="badge">
          {player.hasPodcastSpeedOverride ? 'Podcast override' : 'Global default'}
        </span>
      {/if}
    </div>
    <button
      type="button"
      class="btn btn-small btn-ghost ps-close-btn"
      aria-label="Close playback settings"
      title="Close playback settings"
      onclick={onClose}
    >
      ×
    </button>
  </div>

  <div class="ps-section">
    <div class="ps-speed-stepper" role="group" aria-label="Fine tune playback speed">
      <button
        type="button"
        class="btn btn-small btn-ghost ps-step-btn"
        aria-label="Decrease playback speed by 0.05x"
        disabled={player.rate <= PLAYBACK_SPEED_MIN}
        onclick={() => player.setSpeed(player.rate - PLAYBACK_SPEED_STEP)}
      >
        −0.05
      </button>
      <span class="ps-speed-readout" aria-live="polite">
        {formatSpeedDisplay(player.rate)}
      </span>
      <button
        type="button"
        class="btn btn-small btn-ghost ps-step-btn"
        aria-label="Increase playback speed by 0.05x"
        disabled={player.rate >= PLAYBACK_SPEED_MAX}
        onclick={() => player.setSpeed(player.rate + PLAYBACK_SPEED_STEP)}
      >
        +0.05
      </button>
    </div>

    <div class="ps-preset-strip" role="group" aria-label="Playback speed presets">
      {#each PLAYER_SPEED_PRESETS as preset (preset)}
        {@const isActive = Math.abs(player.rate - preset) < 0.005}
        <button
          type="button"
          class="pill ps-preset-pill"
          class:is-active={isActive}
          aria-pressed={isActive}
          onclick={() => player.setSpeed(preset)}
        >
          {formatSpeedDisplay(preset)}
        </button>
      {/each}
    </div>

    {#if player.isMusicTrack}
      <p class="ps-scope-note">Speed changes apply to this track only.</p>
    {:else if feedId}
      <div class="field field-check ps-remember-row">
        <input
          id="roche-player-remember-speed"
          type="checkbox"
          checked={player.hasPodcastSpeedOverride}
          disabled={savingPref}
          onchange={handleRememberChange}
        />
        <label for="roche-player-remember-speed">
          Remember speed for <span class="ps-podcast-name">{podcastName}</span>
        </label>
      </div>
      <p class="ps-scope-note">
        {#if player.hasPodcastSpeedOverride}
          Speed changes save to this podcast and sync across devices.
        {:else}
          Using global default ({formatSpeedDisplay(player.globalRate)}).
        {/if}
      </p>
    {/if}
  </div>

  {#if feedId && !player.isMusicTrack}
    <div class="ps-section ps-trim-section">
      <div class="ps-trim-head">
        <h4 class="ps-subheading">Intro &amp; Outro Trim</h4>
        <span class="ps-trim-readout">
          Intro {formatTrimClock(player.activeSkipIntroSecs)} · Outro
          {formatTrimClock(player.activeSkipEndingSecs)}
        </span>
      </div>

      <div class="ps-trim-actions">
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={introTitle}
          disabled={savingPref || !canSetIntro}
          onclick={() => void handleSetIntro()}
        >
          Set Intro ({canSetIntro ? formatTrimClock(introCaptureSec) : '—'})
        </button>

        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={outroTitle}
          disabled={savingPref || !canSetOutro}
          onclick={() => void handleSetOutro()}
        >
          Set Outro ({canSetOutro ? formatTrimClock(outroRemainingSec) : '—'})
        </button>

        {#if hasTrim}
          <button
            type="button"
            class="btn btn-small btn-ghost btn-danger-quiet"
            disabled={savingPref}
            onclick={() => void handleResetTrim()}
          >
            Reset trim
          </button>
        {/if}
      </div>

      {#if disabledTrimHint}
        <p class="ps-trim-hint">{disabledTrimHint}</p>
      {/if}
    </div>

    <div class="ps-section ps-trim-section">
      <div class="ps-trim-head">
        <h4 class="ps-subheading">Volume Boost</h4>
        <span class="ps-trim-readout">
          {volumeBoostLabel(player.activeVolumeBoost)}
        </span>
      </div>

      <div class="field ps-boost-field">
        <label class="sr-only" for="roche-player-volume-boost">Volume boost preset</label>
        <select
          id="roche-player-volume-boost"
          value={volumeBoostChoice}
          disabled={savingPref}
          onchange={(e) => void handleVolumeBoostChange(e)}
        >
          {#each VOLUME_BOOST_OPTIONS as opt (opt.value)}
            <option value={opt.value}>{opt.label}</option>
          {/each}
        </select>
      </div>
      <p class="ps-trim-hint">
        Synced per podcast. Boost amplification applies on mobile devices; reduction also lowers
        volume here.
      </p>
    </div>
  {/if}

  {#if player.track}
    <div class="ps-footer">
      <a
        class="ps-open-episode-link"
        href={`/reader/${encodeURIComponent(player.track.itemId)}?edition=exact`}
        onclick={() => onNavigate?.()}
      >
        {openNotesLinkLabel}
      </a>
    </div>
  {/if}
</div>

<style>
  .ps-shell {
    display: flex;
    flex-direction: column;
    gap: 0.75rem;
  }

  .ps-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    padding-bottom: 0.5rem;
    border-bottom: 1px solid var(--rule);
  }

  .ps-header-left {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem;
  }

  .ps-heading {
    font-family: var(--serif);
    font-weight: 600;
    font-size: 0.78rem;
    letter-spacing: 0.12em;
    text-transform: uppercase;
    color: var(--ink-soft);
    margin: 0;
  }

  .ps-close-btn {
    font-size: 1rem;
    line-height: 1;
    padding: 0.2rem 0.48rem;
  }

  .ps-section {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }

  .ps-speed-stepper {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
  }

  .ps-step-btn {
    font-family: var(--mono);
    font-variant-numeric: tabular-nums;
    min-width: 3.8rem;
  }

  .ps-speed-readout {
    font-family: var(--mono);
    font-size: 1.05rem;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
    color: var(--ink);
  }

  .ps-preset-strip {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem;
  }

  .ps-preset-pill {
    text-transform: none;
    letter-spacing: 0.01em;
    font-family: var(--mono);
    font-size: 0.74rem;
    padding: 0.16rem 0.48rem;
    min-height: 26px;
  }

  .ps-remember-row {
    padding-top: 0.15rem;
  }

  .ps-podcast-name {
    font-weight: 600;
  }

  .ps-scope-note {
    margin: -0.25rem 0 0;
    font-size: 0.75rem;
    line-height: 1.35;
    color: var(--ink-faint);
  }

  .ps-trim-section {
    padding-top: 0.65rem;
    border-top: 1px solid var(--rule-soft);
  }

  .ps-trim-head {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    justify-content: space-between;
    gap: 0.35rem 0.75rem;
  }

  .ps-subheading {
    font-family: var(--serif);
    font-weight: 600;
    font-size: 0.72rem;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-soft);
    margin: 0;
  }

  .ps-trim-readout {
    font-family: var(--mono);
    font-size: 0.74rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink-faint);
  }

  .ps-trim-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .ps-trim-hint {
    margin: 0;
    font-size: 0.74rem;
    line-height: 1.35;
    color: var(--ink-faint);
  }

  .ps-boost-field {
    margin: 0;
  }

  .ps-boost-field select {
    width: 100%;
  }

  .ps-footer {
    padding-top: 0.5rem;
    border-top: 1px solid var(--rule-soft);
    display: flex;
    justify-content: flex-end;
  }

  .ps-open-episode-link {
    display: inline-flex;
    align-items: center;
    font-size: 0.78rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .ps-open-episode-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  @media (pointer: coarse) {
    .ps-step-btn,
    .ps-preset-pill,
    .ps-trim-actions .btn,
    .ps-close-btn,
    .ps-remember-row,
    .ps-open-episode-link {
      min-height: 44px;
    }
    .ps-close-btn {
      min-width: 44px;
    }
  }
</style>
