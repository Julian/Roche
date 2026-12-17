import { describe, expect, it } from 'vitest';
import {
  clampPlaybackSpeed,
  clampTrimSeconds,
  formatSpeedDisplay,
  formatTrimClock,
  isInsideSkipEndingZone,
  PLAYER_SPEED_PRESETS,
  PODCAST_SPEED_PRESETS,
  resolveSkipIntroTarget,
  shouldTriggerSkipEnding,
} from './playbackTrim';

describe('playbackTrim utilities', () => {
  it('clamps and formats playback speed and trim seconds cleanly', () => {
    expect(clampPlaybackSpeed(0.2)).toBe(0.5);
    expect(clampPlaybackSpeed(4.5)).toBe(3.5);
    expect(clampPlaybackSpeed(1.254)).toBe(1.25);
    expect(clampPlaybackSpeed(Number.NaN)).toBe(1);

    expect(clampTrimSeconds(-5)).toBe(0);
    expect(clampTrimSeconds(45.4)).toBe(45);
    expect(clampTrimSeconds(9999)).toBe(3600);
    expect(clampTrimSeconds(Number.NaN)).toBe(0);

    expect(formatSpeedDisplay(1)).toBe('1x');
    expect(formatSpeedDisplay(1.25)).toBe('1.25x');
    expect(formatSpeedDisplay(2)).toBe('2x');
    expect(formatSpeedDisplay(2.5)).toBe('2.5x');
    expect(PLAYER_SPEED_PRESETS).toEqual([0.75, ...PODCAST_SPEED_PRESETS]);

    expect(formatTrimClock(0)).toBe('0s');
    expect(formatTrimClock(45)).toBe('45s');
    expect(formatTrimClock(90)).toBe('1:30');
    expect(formatTrimClock(3600)).toBe('1:00:00');
  });

  it('resolves skip-intro target only on fresh starts and guards short trailers', () => {
    // Fresh start with ample duration -> skips intro
    expect(
      resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 1800, progress: 0 }),
    ).toBe(30);
    expect(
      resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 1800, progress: 0.005 }),
    ).toBe(30);

    // Resumed episode (>= 1%) -> does not skip intro
    expect(
      resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 1800, progress: 0.01 }),
    ).toBeNull();
    expect(
      resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 1800, progress: 0.25 }),
    ).toBeNull();

    // Explicit chapter/timestamp seek (even 0s) -> does not skip intro
    expect(
      resolveSkipIntroTarget({
        skipIntroSecs: 30,
        durationSecs: 1800,
        progress: 0,
        explicitStartSec: 0,
      }),
    ).toBeNull();
    expect(
      resolveSkipIntroTarget({
        skipIntroSecs: 30,
        durationSecs: 1800,
        progress: 0,
        explicitStartSec: 120,
      }),
    ).toBeNull();

    // Short trailer guard (must leave > 5s remaining)
    expect(resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 35 })).toBeNull();
    expect(resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 20 })).toBeNull();
    expect(resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 36 })).toBe(30);

    // Zero or unknown duration -> null
    expect(resolveSkipIntroTarget({ skipIntroSecs: 0, durationSecs: 1800 })).toBeNull();
    expect(resolveSkipIntroTarget({ skipIntroSecs: 30, durationSecs: 0 })).toBeNull();
  });

  it('detects skip-ending zone, guards short clips, and honors manual scrub bypass', () => {
    expect(isInsideSkipEndingZone(970, 1000, 30)).toBe(true);
    expect(isInsideSkipEndingZone(969.9, 1000, 30)).toBe(false);
    expect(isInsideSkipEndingZone(995, 1000, 0)).toBe(false);

    // Short trailer guard (duration must exceed skipEndingSecs + 5)
    expect(isInsideSkipEndingZone(20, 35, 30)).toBe(false);
    expect(isInsideSkipEndingZone(10, 36, 30)).toBe(true);

    // Trigger respects bypassed flag
    expect(
      shouldTriggerSkipEnding({
        currentTimeSecs: 975,
        durationSecs: 1000,
        skipEndingSecs: 30,
        bypassed: false,
      }),
    ).toBe(true);
    expect(
      shouldTriggerSkipEnding({
        currentTimeSecs: 975,
        durationSecs: 1000,
        skipEndingSecs: 30,
        bypassed: true,
      }),
    ).toBe(false);
  });
});
