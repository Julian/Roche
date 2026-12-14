import type {
  Feed,
  NewEpisodesAction,
  PodcastFeedSettings,
  PodcastFeedSettingsPatch,
} from '../api/types';

export const PODCAST_SPEED_PRESETS = [1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0] as const;
export const MIN_PLAYBACK_SPEED = 0.5;
export const MAX_PLAYBACK_SPEED = 3.5;
export const MAX_SKIP_SECS = 3600;
export const MAX_MIN_DURATION_SECS = 86400;
export const MAX_PODCAST_FILTER_CHARS = 1024;

export type SkipSilenceChoice = 'inherit' | 'off' | 'on';
export type NumericDraftInput = string | number | null | undefined;

export interface PodcastSettingsDraft {
  auto_download_episodes: boolean;
  custom_playback_speed: string | number | null;
  skip_intro_secs: string | number | null;
  skip_ending_secs: string | number | null;
  skip_silence: SkipSilenceChoice;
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
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: '',
  };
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
      ? String(Math.round(feed.custom_playback_speed * 100) / 100)
      : '';
  const skipIntro =
    typeof feed.skip_intro_secs === 'number' && Number.isFinite(feed.skip_intro_secs)
      ? String(Math.max(0, Math.min(MAX_SKIP_SECS, Math.round(feed.skip_intro_secs))))
      : '0';
  const skipEnding =
    typeof feed.skip_ending_secs === 'number' && Number.isFinite(feed.skip_ending_secs)
      ? String(Math.max(0, Math.min(MAX_SKIP_SECS, Math.round(feed.skip_ending_secs))))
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
  const clamped = Math.max(MIN_PLAYBACK_SPEED, Math.min(MAX_PLAYBACK_SPEED, parsed));
  return Math.round(clamped * 100) / 100;
}

export function parseSkipSecondsInput(raw: NumericDraftInput): number {
  const str = raw == null ? '' : String(raw).trim();
  if (!str) return 0;
  const parsed = Number(str);
  if (!Number.isFinite(parsed)) return 0;
  return Math.max(0, Math.min(MAX_SKIP_SECS, Math.round(parsed)));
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

export function formatSpeedLabel(speed: number): string {
  const rounded = Math.round(speed * 100) / 100;
  return Number.isInteger(rounded) ? `${rounded.toFixed(1)}x` : `${rounded}x`;
}

/**
 * Builds the `PATCH /api/v1/feeds/{id}` podcast settings slice.
 * Always emits explicit `null` for cleared nullable settings (`custom_playback_speed`,
 * `skip_silence`, `min_duration_secs`) so the server clears them back to defaults.
 */
export function buildPodcastUpdatePayload(draft: PodcastSettingsDraft): PodcastFeedSettings {
  return {
    auto_download_episodes: Boolean(draft.auto_download_episodes),
    custom_playback_speed: parsePlaybackSpeedInput(draft.custom_playback_speed),
    skip_intro_secs: parseSkipSecondsInput(draft.skip_intro_secs),
    skip_ending_secs: parseSkipSecondsInput(draft.skip_ending_secs),
    skip_silence: skipSilenceChoiceToValue(draft.skip_silence),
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
    badges.push(formatSpeedLabel(feed.custom_playback_speed));
  }

  if (feed.auto_download_episodes) {
    badges.push('Auto-DL');
  }

  const intro =
    typeof feed.skip_intro_secs === 'number' && Number.isFinite(feed.skip_intro_secs)
      ? Math.max(0, Math.round(feed.skip_intro_secs))
      : 0;
  const ending =
    typeof feed.skip_ending_secs === 'number' && Number.isFinite(feed.skip_ending_secs)
      ? Math.max(0, Math.round(feed.skip_ending_secs))
      : 0;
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
