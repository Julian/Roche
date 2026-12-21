import type {
  Feed,
  NewEpisodesAction,
  PodcastFeedSettings,
  PodcastFeedSettingsPatch,
  VolumeBoost,
} from '../api/types';
import {
  clampPlaybackSpeed,
  clampTrimSeconds,
  formatSpeedDisplay,
} from './playbackTrim';

export const MAX_MIN_DURATION_SECS = 86400;
export const MAX_PODCAST_FILTER_CHARS = 1024;

export type SkipSilenceChoice = 'inherit' | 'off' | 'on';
export type VolumeBoostChoice = 'default' | VolumeBoost;
export type NumericDraftInput = string | number | null | undefined;

export const VOLUME_BOOST_OPTIONS: ReadonlyArray<{
  value: VolumeBoostChoice;
  label: string;
}> = [
  { value: 'default', label: 'Default (High boost)' },
  { value: 'off', label: 'Off' },
  { value: 'light_reduction', label: 'Light reduction' },
  { value: 'heavy_reduction', label: 'Heavy reduction' },
  { value: 'light_boost', label: 'Light boost' },
  { value: 'medium_boost', label: 'Medium boost' },
  { value: 'heavy_boost', label: 'High boost' },
];

export interface PodcastSettingsDraft {
  auto_download_episodes: boolean;
  custom_playback_speed: string | number | null;
  skip_intro_secs: string | number | null;
  skip_ending_secs: string | number | null;
  skip_silence: SkipSilenceChoice;
  volume_boost: VolumeBoostChoice;
  new_episodes_action: NewEpisodesAction;
  include_filter: string;
  exclude_filter: string;
  min_duration_secs: string | number | null;
}

export function createDefaultPodcastSettingsDraft(): PodcastSettingsDraft {
  return {
    auto_download_episodes: false,
    custom_playback_speed: '',
    skip_intro_secs: '0',
    skip_ending_secs: '0',
    skip_silence: 'inherit',
    volume_boost: 'default',
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: '',
  };
}

export function normalizeVolumeBoost(value: unknown): VolumeBoost | null {
  switch (value) {
    case 'off':
    case 'light_reduction':
    case 'heavy_reduction':
    case 'light_boost':
    case 'medium_boost':
    case 'heavy_boost':
      return value;
    default:
      return null;
  }
}

export function volumeBoostValueToChoice(
  value: VolumeBoost | null | undefined,
): VolumeBoostChoice {
  return normalizeVolumeBoost(value) ?? 'default';
}

export function volumeBoostChoiceToValue(choice: VolumeBoostChoice): VolumeBoost | null {
  return choice === 'default' ? null : normalizeVolumeBoost(choice);
}

export function volumeBoostLabel(value: VolumeBoost | null | undefined): string {
  switch (normalizeVolumeBoost(value)) {
    case 'off':
      return 'Off';
    case 'light_reduction':
      return 'Light reduction';
    case 'heavy_reduction':
      return 'Heavy reduction';
    case 'light_boost':
      return 'Light boost';
    case 'medium_boost':
      return 'Medium boost';
    case 'heavy_boost':
      return 'High boost';
    default:
      return 'Default (High boost)';
  }
}

/**
 * Safely maps per-podcast volume boost to an `HTMLAudioElement.volume` multiplier in `[0, 1]`.
 * Only applies attenuation (`< 1.0`) on Web without touching `createMediaElementSource`, which
 * would silence cross-origin podcast streams; boost amplification applies on mobile devices.
 */
export function volumeBoostWebAudioVolume(value: VolumeBoost | null | undefined): number {
  switch (normalizeVolumeBoost(value)) {
    case 'light_reduction':
      return 0.5;
    case 'heavy_reduction':
      return 0.2;
    default:
      return 1;
  }
}

function skipSilenceValueToChoice(value: boolean | null | undefined): SkipSilenceChoice {
  if (value === true) return 'on';
  if (value === false) return 'off';
  return 'inherit';
}

function skipSilenceChoiceToValue(choice: SkipSilenceChoice): boolean | null {
  if (choice === 'on') return true;
  if (choice === 'off') return false;
  return null;
}

function normalizeNewEpisodesAction(action: unknown): NewEpisodesAction {
  if (action === 'queue_top' || action === 'queue_bottom') return action;
  return 'inbox';
}

export function podcastSettingsDraftFromFeed(
  feed: Partial<PodcastFeedSettings>,
): PodcastSettingsDraft {
  const speed =
    typeof feed.custom_playback_speed === 'number' && Number.isFinite(feed.custom_playback_speed)
      ? String(clampPlaybackSpeed(feed.custom_playback_speed))
      : '';
  const skipIntro =
    typeof feed.skip_intro_secs === 'number' && Number.isFinite(feed.skip_intro_secs)
      ? String(clampTrimSeconds(feed.skip_intro_secs))
      : '0';
  const skipEnding =
    typeof feed.skip_ending_secs === 'number' && Number.isFinite(feed.skip_ending_secs)
      ? String(clampTrimSeconds(feed.skip_ending_secs))
      : '0';
  const minDur =
    typeof feed.min_duration_secs === 'number' &&
    Number.isFinite(feed.min_duration_secs) &&
    feed.min_duration_secs > 0
      ? String(Math.max(1, Math.min(MAX_MIN_DURATION_SECS, Math.round(feed.min_duration_secs))))
      : '';

  return {
    auto_download_episodes: Boolean(feed.auto_download_episodes),
    custom_playback_speed: speed,
    skip_intro_secs: skipIntro,
    skip_ending_secs: skipEnding,
    skip_silence: skipSilenceValueToChoice(feed.skip_silence),
    volume_boost: volumeBoostValueToChoice(feed.volume_boost),
    new_episodes_action: normalizeNewEpisodesAction(feed.new_episodes_action),
    include_filter: (feed.include_filter ?? '').slice(0, MAX_PODCAST_FILTER_CHARS),
    exclude_filter: (feed.exclude_filter ?? '').slice(0, MAX_PODCAST_FILTER_CHARS),
    min_duration_secs: minDur,
  };
}

export function parsePlaybackSpeedInput(raw: NumericDraftInput): number | null {
  const str = raw == null ? '' : String(raw).trim();
  if (!str) return null;
  const parsed = Number(str);
  if (!Number.isFinite(parsed)) return null;
  return clampPlaybackSpeed(parsed);
}

export function parseSkipSecondsInput(raw: NumericDraftInput): number {
  const str = raw == null ? '' : String(raw).trim();
  if (!str) return 0;
  return clampTrimSeconds(Number(str));
}

export function parseMinDurationSecsInput(raw: NumericDraftInput): number | null {
  const str = raw == null ? '' : String(raw).trim();
  if (!str) return null;
  const parsed = Number(str);
  if (!Number.isFinite(parsed) || parsed <= 0) return null;
  return Math.max(1, Math.min(MAX_MIN_DURATION_SECS, Math.round(parsed)));
}

function normalizePodcastFilterInput(raw: string | null | undefined): string {
  return (raw ?? '').trim().slice(0, MAX_PODCAST_FILTER_CHARS);
}

/**
 * Builds the `PATCH /api/v1/feeds/{id}` podcast settings slice.
 * Always emits explicit `null` for cleared nullable settings (`custom_playback_speed`,
 * `skip_silence`, `volume_boost`, `min_duration_secs`) so the server clears them back to defaults.
 */
export function buildPodcastUpdatePayload(draft: PodcastSettingsDraft): PodcastFeedSettings {
  return {
    auto_download_episodes: Boolean(draft.auto_download_episodes),
    custom_playback_speed: parsePlaybackSpeedInput(draft.custom_playback_speed),
    skip_intro_secs: parseSkipSecondsInput(draft.skip_intro_secs),
    skip_ending_secs: parseSkipSecondsInput(draft.skip_ending_secs),
    skip_silence: skipSilenceChoiceToValue(draft.skip_silence),
    volume_boost: volumeBoostChoiceToValue(draft.volume_boost),
    new_episodes_action: normalizeNewEpisodesAction(draft.new_episodes_action),
    include_filter: normalizePodcastFilterInput(draft.include_filter),
    exclude_filter: normalizePodcastFilterInput(draft.exclude_filter),
    min_duration_secs: parseMinDurationSecsInput(draft.min_duration_secs),
  };
}

/**
 * Builds the optional podcast settings slice for `POST /api/v1/feeds`.
 * Omits settings left at their defaults so default subscriptions stay minimal.
 */
export function buildPodcastCreatePayload(draft: PodcastSettingsDraft): PodcastFeedSettingsPatch {
  const normalized = buildPodcastUpdatePayload(draft);
  const out: PodcastFeedSettingsPatch = {};
  if (normalized.auto_download_episodes) {
    out.auto_download_episodes = true;
  }
  if (normalized.custom_playback_speed !== null) {
    out.custom_playback_speed = normalized.custom_playback_speed;
  }
  if (normalized.skip_intro_secs > 0) {
    out.skip_intro_secs = normalized.skip_intro_secs;
  }
  if (normalized.skip_ending_secs > 0) {
    out.skip_ending_secs = normalized.skip_ending_secs;
  }
  if (normalized.skip_silence !== null) {
    out.skip_silence = normalized.skip_silence;
  }
  if (normalized.volume_boost !== null) {
    out.volume_boost = normalized.volume_boost;
  }
  if (normalized.new_episodes_action !== 'inbox') {
    out.new_episodes_action = normalized.new_episodes_action;
  }
  if (normalized.include_filter) {
    out.include_filter = normalized.include_filter;
  }
  if (normalized.exclude_filter) {
    out.exclude_filter = normalized.exclude_filter;
  }
  if (normalized.min_duration_secs !== null) {
    out.min_duration_secs = normalized.min_duration_secs;
  }
  return out;
}

export function countActivePodcastFilters(
  draft: Pick<PodcastSettingsDraft, 'include_filter' | 'exclude_filter' | 'min_duration_secs'>,
): number {
  let count = 0;
  if (draft.include_filter.trim().length > 0) count += 1;
  if (draft.exclude_filter.trim().length > 0) count += 1;
  if (parseMinDurationSecsInput(draft.min_duration_secs) !== null) count += 1;
  return count;
}

export function getPodcastFeedBadges(
  feed: Pick<Feed, 'feed_type'> & Partial<PodcastFeedSettings>,
): string[] {
  if (feed.feed_type !== 'podcast') return [];
  const badges: string[] = [];

  if (
    typeof feed.custom_playback_speed === 'number' &&
    Number.isFinite(feed.custom_playback_speed)
  ) {
    badges.push(formatSpeedDisplay(feed.custom_playback_speed));
  }

  if (feed.auto_download_episodes) {
    badges.push('Auto-DL');
  }

  const intro = typeof feed.skip_intro_secs === 'number' ? clampTrimSeconds(feed.skip_intro_secs) : 0;
  const ending =
    typeof feed.skip_ending_secs === 'number' ? clampTrimSeconds(feed.skip_ending_secs) : 0;
  if (intro > 0 && ending > 0) {
    badges.push(`Skip ${intro}s/${ending}s`);
  } else if (intro > 0) {
    badges.push(`Skip ${intro}s intro`);
  } else if (ending > 0) {
    badges.push(`Skip ${ending}s outro`);
  }

  if (feed.skip_silence === true) {
    badges.push('Skip silence');
  } else if (feed.skip_silence === false) {
    badges.push('Skip silence: off');
  }

  const volumeBoost = normalizeVolumeBoost(feed.volume_boost);
  if (volumeBoost === 'off') {
    badges.push('Volume boost: off');
  } else if (volumeBoost !== null) {
    badges.push(volumeBoostLabel(volumeBoost));
  }

  if (feed.new_episodes_action === 'queue_top') {
    badges.push('Queue top');
  } else if (feed.new_episodes_action === 'queue_bottom') {
    badges.push('Queue bottom');
  }

  const hasFilters =
    Boolean(feed.include_filter?.trim()) ||
    Boolean(feed.exclude_filter?.trim()) ||
    (typeof feed.min_duration_secs === 'number' &&
      Number.isFinite(feed.min_duration_secs) &&
      feed.min_duration_secs > 0);
  if (hasFilters) {
    badges.push('Filtered');
  }

  return badges;
}
