<script lang="ts">
  import { untrack } from 'svelte';
  import { formatClockDuration } from '../lib/utils/format';
  import {
    formatSpeedDisplay,
    MAX_TRIM_SECS,
    PLAYBACK_SPEED_MAX,
    PLAYBACK_SPEED_MIN,
    PODCAST_SPEED_PRESETS,
  } from '../lib/utils/playbackTrim';
  import {
    countActivePodcastFilters,
    MAX_MIN_DURATION_SECS,
    MAX_PODCAST_FILTER_CHARS,
    parseMinDurationSecsInput,
    parsePlaybackSpeedInput,
    parseSkipSecondsInput,
    VOLUME_BOOST_OPTIONS,
    type PodcastSettingsDraft,
  } from '../lib/utils/podcastSettings';

  interface Props {
    idPrefix: string;
    draft: PodcastSettingsDraft;
    compact?: boolean;
  }

  let { idPrefix, draft = $bindable(), compact = false }: Props = $props();

  let filtersOpen = $state(untrack(() => countActivePodcastFilters(draft) > 0));

  let parsedSpeed = $derived(parsePlaybackSpeedInput(draft.custom_playback_speed));
  let parsedSkipIntro = $derived(parseSkipSecondsInput(draft.skip_intro_secs));
  let parsedSkipEnding = $derived(parseSkipSecondsInput(draft.skip_ending_secs));
  let skipIntroPreview = $derived(
    parsedSkipIntro > 0 ? formatClockDuration(parsedSkipIntro) : null,
  );
  let skipEndingPreview = $derived(
    parsedSkipEnding > 0 ? formatClockDuration(parsedSkipEnding) : null,
  );
  let parsedMinDur = $derived(parseMinDurationSecsInput(draft.min_duration_secs));
  let minDurPreview = $derived(parsedMinDur !== null ? formatClockDuration(parsedMinDur) : null);
  let activeFilterCount = $derived(countActivePodcastFilters(draft));

  function selectSpeedPreset(speed: number | null): void {
    draft.custom_playback_speed = speed === null ? '' : String(speed);
  }

  function isPresetActive(speed: number): boolean {
    return parsedSpeed !== null && Math.abs(parsedSpeed - speed) < 0.005;
  }
</script>

<fieldset class="podcast-settings-group" class:is-compact={compact}>
  <legend class="podcast-settings-legend">Podcast Playback &amp; Sync Settings</legend>

  <div class="field">
    <label for={`${idPrefix}-speed`}>Playback Speed Override</label>
    <div
      class="speed-preset-strip"
      role="group"
      aria-label="Playback speed presets"
    >
      <button
        type="button"
        class="pill speed-pill"
        class:is-active={parsedSpeed === null}
        aria-pressed={parsedSpeed === null}
        onclick={() => selectSpeedPreset(null)}
      >
        Default
      </button>
      {#each PODCAST_SPEED_PRESETS as preset (preset)}
        <button
          type="button"
          class="pill speed-pill"
          class:is-active={isPresetActive(preset)}
          aria-pressed={isPresetActive(preset)}
          onclick={() => selectSpeedPreset(preset)}
        >
          {formatSpeedDisplay(preset)}
        </button>
      {/each}
    </div>
    <div class="speed-numeric-row">
      <input
        id={`${idPrefix}-speed`}
        class="speed-number-input"
        type="number"
        inputmode="decimal"
        min={PLAYBACK_SPEED_MIN}
        max={PLAYBACK_SPEED_MAX}
        step="0.01"
        placeholder="Default"
        aria-describedby={`${idPrefix}-speed-hint`}
        bind:value={draft.custom_playback_speed}
      />
      <span id={`${idPrefix}-speed-hint`} class="podcast-field-hint">
        {PLAYBACK_SPEED_MIN}x–{PLAYBACK_SPEED_MAX}x (leave blank for global default)
      </span>
    </div>
  </div>

  <div class="field field-check podcast-check-field">
    <input
      id={`${idPrefix}-auto-dl`}
      type="checkbox"
      bind:checked={draft.auto_download_episodes}
    />
    <label for={`${idPrefix}-auto-dl`}>
      Auto-download new episodes <span class="podcast-inline-note">(on mobile devices)</span>
    </label>
  </div>

  <div class="form-grid podcast-select-grid">
    <div class="field">
      <label for={`${idPrefix}-skip-silence`}>
        Skip Silence <span class="podcast-inline-note">(on mobile devices)</span>
      </label>
      <select id={`${idPrefix}-skip-silence`} bind:value={draft.skip_silence}>
        <option value="inherit">Global default</option>
        <option value="off">Off</option>
        <option value="on">On</option>
      </select>
    </div>

    <div class="field">
      <label for={`${idPrefix}-new-episodes`}>New Episodes Action</label>
      <select id={`${idPrefix}-new-episodes`} bind:value={draft.new_episodes_action}>
        <option value="inbox">Inbox only</option>
        <option value="queue_top">Add to top of Up Next</option>
        <option value="queue_bottom">Add to bottom of Up Next</option>
      </select>
    </div>
  </div>

  <div class="field">
    <label for={`${idPrefix}-volume-boost`}>
      Volume Boost <span class="podcast-inline-note">(boost amplification applies on mobile devices)</span>
    </label>
    <select id={`${idPrefix}-volume-boost`} bind:value={draft.volume_boost}>
      {#each VOLUME_BOOST_OPTIONS as opt (opt.value)}
        <option value={opt.value}>{opt.label}</option>
      {/each}
    </select>
  </div>

  <div class="form-grid podcast-skip-grid">
    <div class="field">
      <label for={`${idPrefix}-skip-intro`}>Skip Intro (s)</label>
      <div class="skip-input-row">
        <input
          id={`${idPrefix}-skip-intro`}
          type="number"
          inputmode="numeric"
          min="0"
          max={MAX_TRIM_SECS}
          step="1"
          bind:value={draft.skip_intro_secs}
        />
        {#if skipIntroPreview}
          <span class="skip-duration-preview">{skipIntroPreview}</span>
        {/if}
      </div>
    </div>

    <div class="field">
      <label for={`${idPrefix}-skip-ending`}>Skip Outro (s)</label>
      <div class="skip-input-row">
        <input
          id={`${idPrefix}-skip-ending`}
          type="number"
          inputmode="numeric"
          min="0"
          max={MAX_TRIM_SECS}
          step="1"
          bind:value={draft.skip_ending_secs}
        />
        {#if skipEndingPreview}
          <span class="skip-duration-preview">{skipEndingPreview}</span>
        {/if}
      </div>
    </div>
  </div>

  <details class="podcast-filters-details" bind:open={filtersOpen}>
    <summary>
      Episode Filters{#if activeFilterCount > 0} ({activeFilterCount}){/if}
    </summary>
    <div class="podcast-filters-body">
      <div class="form-grid podcast-filters-grid">
        <div class="field">
          <label for={`${idPrefix}-include-filter`}>Include Keywords</label>
          <input
            id={`${idPrefix}-include-filter`}
            type="text"
            maxlength={MAX_PODCAST_FILTER_CHARS}
            placeholder={`e.g. interview, "deep dive"`}
            aria-describedby={`${idPrefix}-keywords-hint`}
            bind:value={draft.include_filter}
          />
        </div>

        <div class="field">
          <label for={`${idPrefix}-exclude-filter`}>Exclude Keywords</label>
          <input
            id={`${idPrefix}-exclude-filter`}
            type="text"
            maxlength={MAX_PODCAST_FILTER_CHARS}
            placeholder="e.g. trailer, bonus, teaser"
            aria-describedby={`${idPrefix}-keywords-hint`}
            bind:value={draft.exclude_filter}
          />
        </div>
      </div>

      <p id={`${idPrefix}-keywords-hint`} class="podcast-field-hint podcast-keywords-hint">
        Case-insensitive title match (any keyword). Separate with commas or spaces with "quotes". Exclude overrides include; applies to new episodes.
      </p>

      <div class="field">
        <label for={`${idPrefix}-min-duration`}>Minimum Duration (seconds)</label>
        <div class="speed-numeric-row">
          <input
            id={`${idPrefix}-min-duration`}
            class="min-dur-input"
            type="number"
            inputmode="numeric"
            min="0"
            max={MAX_MIN_DURATION_SECS}
            step="1"
            placeholder="No minimum"
            aria-describedby={`${idPrefix}-min-duration-hint`}
            bind:value={draft.min_duration_secs}
          />
          <span id={`${idPrefix}-min-duration-hint`} class="podcast-field-hint">
            {#if minDurPreview}
              Skips episodes shorter than {minDurPreview}
            {:else}
              Optional (e.g. 300 = 5:00)
            {/if}
          </span>
        </div>
      </div>
    </div>
  </details>
</fieldset>

<style>
  .podcast-settings-group {
    border: 1px solid var(--rule);
    border-radius: 2px;
    background: var(--paper);
    padding: 0.7rem 0.85rem 0.8rem;
    margin: 0.25rem 0 0.55rem;
    display: flex;
    flex-direction: column;
    gap: 0.65rem;
    min-width: 0;
  }

  .podcast-settings-group.is-compact {
    padding: 0.6rem 0.7rem 0.7rem;
  }

  .podcast-settings-legend {
    padding: 0 0.35rem;
    font-size: 0.72rem;
    font-weight: 600;
    letter-spacing: 0.09em;
    text-transform: uppercase;
    color: var(--ink-soft);
  }

  .speed-preset-strip {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem;
    margin-top: 0.1rem;
  }

  .speed-pill {
    text-transform: none;
    letter-spacing: 0.01em;
    font-family: var(--mono);
    font-size: 0.74rem;
    padding: 0.16rem 0.48rem;
    min-height: 26px;
  }

  .speed-numeric-row,
  .skip-input-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    margin-top: 0.25rem;
  }

  .skip-input-row {
    margin-top: 0;
  }

  .skip-input-row input {
    flex: 1 1 6rem;
    min-width: 0;
  }

  .skip-duration-preview {
    font-family: var(--mono);
    font-size: 0.76rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink-faint);
    white-space: nowrap;
  }

  .speed-number-input,
  .min-dur-input {
    width: 7.5rem;
    font-family: var(--mono);
    font-size: 0.85rem;
    padding: 0.3rem 0.5rem;
  }

  .podcast-field-hint {
    font-size: 0.77rem;
    line-height: 1.35;
    color: var(--ink-faint);
  }

  .podcast-keywords-hint {
    margin: -0.15rem 0 0.1rem;
  }

  .podcast-check-field {
    padding-top: 0.1rem;
  }

  .podcast-inline-note {
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .podcast-select-grid,
  .podcast-skip-grid,
  .podcast-filters-grid {
    margin-bottom: 0;
    gap: 0.6rem;
  }

  .podcast-settings-group.is-compact .form-grid {
    grid-template-columns: 1fr;
  }

  .podcast-filters-details {
    border-top: 1px solid var(--rule-soft);
    padding-top: 0.5rem;
    margin-top: 0.1rem;
  }

  .podcast-filters-details > summary {
    cursor: pointer;
    font-size: 0.75rem;
    font-weight: 600;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--ink-soft);
    user-select: none;
  }

  .podcast-filters-details[open] > summary {
    margin-bottom: 0.55rem;
    color: var(--ink);
  }

  .podcast-filters-body {
    display: flex;
    flex-direction: column;
    gap: 0.55rem;
  }

  @media (pointer: coarse) {
    .speed-pill {
      min-height: 44px;
      padding: 0.3rem 0.65rem;
    }
    .podcast-filters-details > summary {
      padding-block: 0.65rem;
      line-height: 1.5;
    }
  }
</style>
