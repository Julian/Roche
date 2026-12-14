import type { PodcastChapter } from '../api/types';
import { formatClockDuration } from './format';

/**
 * Returns the index of the active chapter for `currentTimeSec`, or `-1` if none matches.
 * Assumes `chapters` is sorted ascending by `start_ms` (guaranteed by the server).
 */
export function findActiveChapterIndex(
  chapters: readonly PodcastChapter[],
  currentTimeSec: number,
): number {
  if (chapters.length === 0 || !Number.isFinite(currentTimeSec) || currentTimeSec < 0) {
    return -1;
  }
  const currentMs = currentTimeSec * 1000;
  let active = -1;
  for (let i = 0; i < chapters.length; i++) {
    const ch = chapters[i];
    if (ch && ch.start_ms <= currentMs) {
      active = i;
    } else {
      break;
    }
  }
  return active;
}

/**
 * Formats a chapter start timestamp in milliseconds as `M:SS` or `H:MM:SS`.
 */
export function formatChapterTimestamp(startMs: number): string {
  if (!Number.isFinite(startMs) || startMs <= 0) {
    return '0:00';
  }
  return formatClockDuration(Math.floor(startMs / 1000)) ?? '0:00';
}
