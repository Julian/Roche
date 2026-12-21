import { describe, expect, it } from 'vitest';
import {
  buildPodcastCreatePayload,
  buildPodcastUpdatePayload,
  countActivePodcastFilters,
  createDefaultPodcastSettingsDraft,
  getPodcastFeedBadges,
  MAX_PODCAST_FILTER_CHARS,
  parseMinDurationSecsInput,
  parsePlaybackSpeedInput,
  parseSkipSecondsInput,
  podcastSettingsDraftFromFeed,
  volumeBoostLabel,
  volumeBoostWebAudioVolume,
} from './podcastSettings';

describe('podcast feed settings utilities', () => {
  it('parses and clamps numeric inputs cleanly', () => {
    expect(parsePlaybackSpeedInput('')).toBeNull();
    expect(parsePlaybackSpeedInput('   ')).toBeNull();
    expect(parsePlaybackSpeedInput('abc')).toBeNull();
    expect(parsePlaybackSpeedInput('0.1')).toBe(0.5);
    expect(parsePlaybackSpeedInput('5.0')).toBe(3.5);
    expect(parsePlaybackSpeedInput('1.456')).toBe(1.46);
    expect(parsePlaybackSpeedInput('1.5')).toBe(1.5);

    expect(parseSkipSecondsInput('')).toBe(0);
    expect(parseSkipSecondsInput('-10')).toBe(0);
    expect(parseSkipSecondsInput('30.6')).toBe(31);
    expect(parseSkipSecondsInput('9999')).toBe(3600);

    expect(parseMinDurationSecsInput('')).toBeNull();
    expect(parseMinDurationSecsInput('0')).toBeNull();
    expect(parseMinDurationSecsInput('-5')).toBeNull();
    expect(parseMinDurationSecsInput('300')).toBe(300);
    expect(parseMinDurationSecsInput('999999')).toBe(86400);

    // Svelte 5 <input type="number" bind:value> emits number | null (and callers may pass undefined)
    expect(parsePlaybackSpeedInput(1.5)).toBe(1.5);
    expect(parsePlaybackSpeedInput(1.334)).toBe(1.33);
    expect(parsePlaybackSpeedInput(0)).toBe(0.5);
    expect(parsePlaybackSpeedInput(null)).toBeNull();
    expect(parsePlaybackSpeedInput(undefined)).toBeNull();

    expect(parseSkipSecondsInput(0)).toBe(0);
    expect(parseSkipSecondsInput(45)).toBe(45);
    expect(parseSkipSecondsInput(null)).toBe(0);
    expect(parseSkipSecondsInput(undefined)).toBe(0);

    expect(parseMinDurationSecsInput(300)).toBe(300);
    expect(parseMinDurationSecsInput(0)).toBeNull();
    expect(parseMinDurationSecsInput(null)).toBeNull();
    expect(parseMinDurationSecsInput(undefined)).toBeNull();
  });

  it('handles number and null draft fields from Svelte 5 number bindings and clamps filter length', () => {
    const numericDraft = {
      ...createDefaultPodcastSettingsDraft(),
      custom_playback_speed: 1.33,
      skip_intro_secs: 30,
      skip_ending_secs: null,
      min_duration_secs: 300,
      include_filter: 'a'.repeat(MAX_PODCAST_FILTER_CHARS + 50),
      exclude_filter: 'b'.repeat(MAX_PODCAST_FILTER_CHARS + 20),
    };

    const updated = buildPodcastUpdatePayload(numericDraft);
    expect(updated.custom_playback_speed).toBe(1.33);
    expect(updated.skip_intro_secs).toBe(30);
    expect(updated.skip_ending_secs).toBe(0);
    expect(updated.min_duration_secs).toBe(300);
    expect(updated.include_filter).toHaveLength(MAX_PODCAST_FILTER_CHARS);
    expect(updated.exclude_filter).toHaveLength(MAX_PODCAST_FILTER_CHARS);

    const created = buildPodcastCreatePayload({
      ...createDefaultPodcastSettingsDraft(),
      custom_playback_speed: null,
      skip_intro_secs: 0,
      skip_ending_secs: 15,
      min_duration_secs: 0,
    });
    expect(created).toEqual({
      skip_ending_secs: 15,
    });
  });

  it('hydrates draft state from Feed settings and preserves explicit null on PATCH clearing', () => {
    const draft = podcastSettingsDraftFromFeed({
      auto_download_episodes: true,
      custom_playback_speed: 1.75,
      skip_intro_secs: 45,
      skip_ending_secs: 20,
      skip_silence: true,
      volume_boost: 'light_boost',
      new_episodes_action: 'queue_top',
      include_filter: 'interview',
      exclude_filter: 'trailer',
      min_duration_secs: 600,
    });

    expect(draft).toEqual({
      auto_download_episodes: true,
      custom_playback_speed: '1.75',
      skip_intro_secs: '45',
      skip_ending_secs: '20',
      skip_silence: 'on',
      volume_boost: 'light_boost',
      new_episodes_action: 'queue_top',
      include_filter: 'interview',
      exclude_filter: 'trailer',
      min_duration_secs: '600',
    });
    expect(countActivePodcastFilters(draft)).toBe(3);

    // Clear nullable settings back to default -> PATCH payload MUST include explicit nulls
    draft.custom_playback_speed = '';
    draft.skip_silence = 'inherit';
    draft.volume_boost = 'default';
    draft.min_duration_secs = '';
    draft.include_filter = '  ';
    draft.exclude_filter = '  ';

    const patchPayload = buildPodcastUpdatePayload(draft);
    expect(patchPayload).toEqual({
      auto_download_episodes: true,
      custom_playback_speed: null,
      skip_intro_secs: 45,
      skip_ending_secs: 20,
      skip_silence: null,
      volume_boost: null,
      new_episodes_action: 'queue_top',
      include_filter: '',
      exclude_filter: '',
      min_duration_secs: null,
    });
    // Ensure JSON.stringify keeps explicit null keys for PATCH clearing
    const serialized = JSON.parse(JSON.stringify(patchPayload)) as Record<string, unknown>;
    expect(serialized).toHaveProperty('custom_playback_speed', null);
    expect(serialized).toHaveProperty('skip_silence', null);
    expect(serialized).toHaveProperty('volume_boost', null);
    expect(serialized).toHaveProperty('min_duration_secs', null);
  });

  it('maps skip_silence off and volume_boost presets on Create and omits defaults', () => {
    const defaults = createDefaultPodcastSettingsDraft();
    expect(buildPodcastCreatePayload(defaults)).toEqual({});

    const custom = createDefaultPodcastSettingsDraft();
    custom.auto_download_episodes = true;
    custom.custom_playback_speed = '1.5';
    custom.skip_intro_secs = '30';
    custom.skip_silence = 'off';
    custom.volume_boost = 'medium_boost';
    custom.new_episodes_action = 'queue_bottom';
    custom.exclude_filter = ' bonus, teaser ';
    custom.min_duration_secs = '120';

    expect(buildPodcastCreatePayload(custom)).toEqual({
      auto_download_episodes: true,
      custom_playback_speed: 1.5,
      skip_intro_secs: 30,
      skip_silence: false,
      volume_boost: 'medium_boost',
      new_episodes_action: 'queue_bottom',
      exclude_filter: 'bonus, teaser',
      min_duration_secs: 120,
    });
  });

  it('maps web audio element volume safely without boosting above 1.0', () => {
    expect(volumeBoostWebAudioVolume(null)).toBe(1);
    expect(volumeBoostWebAudioVolume('off')).toBe(1);
    expect(volumeBoostWebAudioVolume('light_reduction')).toBe(0.5);
    expect(volumeBoostWebAudioVolume('heavy_reduction')).toBe(0.2);
    expect(volumeBoostWebAudioVolume('light_boost')).toBe(1);
    expect(volumeBoostWebAudioVolume('medium_boost')).toBe(1);
    expect(volumeBoostWebAudioVolume('heavy_boost')).toBe(1);
    expect(volumeBoostLabel(null)).toBe('Default (High boost)');
    expect(volumeBoostLabel('heavy_boost')).toBe('High boost');
    expect(volumeBoostLabel('off')).toBe('Off');
  });

  it('computes concise feed badges only for non-default podcast settings', () => {
    expect(
      getPodcastFeedBadges({
        feed_type: 'podcast',
        custom_playback_speed: 1,
      }),
    ).toEqual(['1x']);

    // Non-podcast feeds get no podcast badges
    expect(
      getPodcastFeedBadges({
        feed_type: 'rss',
        auto_download_episodes: true,
        custom_playback_speed: 1.5,
      }),
    ).toEqual([]);

    // Podcast feed with defaults gets no extra badges
    expect(
      getPodcastFeedBadges({
        feed_type: 'podcast',
        auto_download_episodes: false,
        custom_playback_speed: null,
        skip_intro_secs: 0,
        skip_ending_secs: 0,
        skip_silence: null,
        volume_boost: null,
        new_episodes_action: 'inbox',
        include_filter: '',
        exclude_filter: '',
        min_duration_secs: null,
      }),
    ).toEqual([]);

    // Podcast feed with active settings
    expect(
      getPodcastFeedBadges({
        feed_type: 'podcast',
        auto_download_episodes: true,
        custom_playback_speed: 1.5,
        skip_intro_secs: 30,
        skip_ending_secs: 15,
        skip_silence: true,
        volume_boost: 'light_boost',
        new_episodes_action: 'queue_top',
        exclude_filter: 'trailer',
      }),
    ).toEqual([
      '1.5x',
      'Auto-DL',
      'Skip 30s/15s',
      'Skip silence',
      'Light boost',
      'Queue top',
      'Filtered',
    ]);

    expect(
      getPodcastFeedBadges({
        feed_type: 'podcast',
        skip_intro_secs: 20,
        skip_silence: false,
        volume_boost: 'off',
        new_episodes_action: 'queue_bottom',
        min_duration_secs: 300,
      }),
    ).toEqual([
      'Skip 20s intro',
      'Skip silence: off',
      'Volume boost: off',
      'Queue bottom',
      'Filtered',
    ]);
  });
});
