import { describe, expect, it } from 'vitest';
import {
  computeRemainingSeconds,
  formatAlbumTotalDuration,
  formatClockDuration,
  formatDayGroupHeading,
  formatDuration,
  formatIsoDateInput,
  formatMonthDay,
  formatMonthYear,
  formatRelativeAge,
  formatRemainingListeningTime,
  formatShortDate,
  formatTrackDuration,
  parseDisplayDate,
} from './dates';

describe('dates utilities (direct module exports)', () => {
  it('formats album total durations across sub-hour, exact hour, and multi-hour inputs', () => {
    expect(formatAlbumTotalDuration(0)).toBeNull();
    expect(formatAlbumTotalDuration(-1000)).toBeNull();
    expect(formatAlbumTotalDuration(Number.NaN)).toBeNull();
    expect(formatAlbumTotalDuration(20_000)).toBe('1 min');
    expect(formatAlbumTotalDuration(2_700_000)).toBe('45 min');
    expect(formatAlbumTotalDuration(3_600_000)).toBe('1h 0m');
    expect(formatAlbumTotalDuration(5_040_000)).toBe('1h 24m');
  });

  it('exports all duration and calendar date helpers directly', () => {
    expect(formatDuration(90)).toBe('1m');
    expect(computeRemainingSeconds(1000, 0.25)).toBe(750);
    expect(formatRemainingListeningTime(120)).toBe('2m left');
    expect(formatClockDuration(3661)).toBe('1:01:01');
    expect(formatTrackDuration(185_000)).toBe('3:05');
    expect(parseDisplayDate('2026-06-01')?.getDate()).toBe(1);
    expect(formatShortDate('2026-06-01')).toBe('Jun 1, 2026');
    expect(formatMonthDay('2026-06-01')).toBe('Jun 1');
    expect(formatMonthYear('2026-06-01')).toBe('June 2026');
    expect(formatIsoDateInput('2026-06-01')).toBe('2026-06-01');
    expect(formatDayGroupHeading('2026-06-01', new Date(2026, 5, 1, 12, 0, 0))).toBe(
      'Today · Jun 1',
    );
    expect(formatRelativeAge('2026-06-01', new Date(2026, 5, 1, 0, 0, 10).getTime())).toBe(
      'just now',
    );
  });
});
