import { formatClockDuration } from './format';

export const PLAYBACK_SPEED_MIN = 0.5;
export const PLAYBACK_SPEED_MAX = 3.5;
export const PLAYBACK_SPEED_STEP = 0.05;
export const PODCAST_SPEED_PRESETS = [1, 1.25, 1.5, 1.75, 2, 2.5, 3] as const;
export const PLAYER_SPEED_PRESETS = [0.75, ...PODCAST_SPEED_PRESETS] as const;
const TRIM_SAFETY_MARGIN_SECS = 5;
export const MAX_TRIM_SECS = 3600;

export function clampPlaybackSpeed(speed: number): number {
  if (!Number.isFinite(speed)) return 1;
  const clamped = Math.max(PLAYBACK_SPEED_MIN, Math.min(PLAYBACK_SPEED_MAX, speed));
  return Math.round(clamped * 100) / 100;
}

export function clampTrimSeconds(secs: number): number {
  if (!Number.isFinite(secs)) return 0;
  return Math.max(0, Math.min(MAX_TRIM_SECS, Math.round(secs)));
}

export function formatSpeedDisplay(speed: number): string {
  const rounded = clampPlaybackSpeed(speed);
  return `${rounded}x`;
}

export function formatTrimClock(secs: number | null | undefined): string {
  const n = clampTrimSeconds(secs ?? 0);
  if (n === 0) return '0s';
  if (n < 60) return `${n}s`;
  return formatClockDuration(n) ?? `${n}s`;
}

export interface SkipIntroInput {
  skipIntroSecs: number;
  durationSecs: number;
  progress?: number | null;
  explicitStartSec?: number | null;
}

/**
 * Returns the intro seek target in seconds on a fresh start, or `null` when intro skip
 * should not apply (resumed episode, explicit chapter/timestamp seek, or short clip).
 */
export function resolveSkipIntroTarget(input: SkipIntroInput): number | null {
  if (
    typeof input.explicitStartSec === 'number' &&
    Number.isFinite(input.explicitStartSec) &&
    input.explicitStartSec >= 0
  ) {
    return null;
  }
  if (
    typeof input.progress === 'number' &&
    Number.isFinite(input.progress) &&
    input.progress >= 0.01
  ) {
    return null;
  }
  const intro = clampTrimSeconds(input.skipIntroSecs);
  if (intro <= 0) return null;
  if (!Number.isFinite(input.durationSecs) || input.durationSecs <= 0) {
    return null;
  }
  if (intro >= input.durationSecs - TRIM_SAFETY_MARGIN_SECS) {
    return null;
  }
  return intro;
}

/**
 * Returns true if `currentTimeSecs` lies within `[durationSecs - skipEndingSecs, durationSecs]`
 * on an episode long enough to safely trim.
 */
export function isInsideSkipEndingZone(
  currentTimeSecs: number,
  durationSecs: number,
  skipEndingSecs: number,
): boolean {
  const ending = clampTrimSeconds(skipEndingSecs);
  if (ending <= 0) return false;
  if (!Number.isFinite(durationSecs) || !Number.isFinite(currentTimeSecs)) return false;
  if (durationSecs <= ending + TRIM_SAFETY_MARGIN_SECS) return false;
  return currentTimeSecs >= durationSecs - ending;
}

export interface SkipEndingInput {
  currentTimeSecs: number;
  durationSecs: number;
  skipEndingSecs: number;
  bypassed: boolean;
}

/**
 * Returns true when playback has crossed the podcast's outro threshold and should auto-finish
 * (unless the user manually scrubbed into the outro zone to listen to credits).
 */
export function shouldTriggerSkipEnding(input: SkipEndingInput): boolean {
  if (input.bypassed) return false;
  return isInsideSkipEndingZone(input.currentTimeSecs, input.durationSecs, input.skipEndingSecs);
}
