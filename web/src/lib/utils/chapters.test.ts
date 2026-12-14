import { describe, expect, it } from 'vitest';
import { findActiveChapterIndex, formatChapterTimestamp } from './chapters';

describe('podcast chapter utilities', () => {
  describe('findActiveChapterIndex', () => {
    const chapters = [
      { title: 'Intro', start_ms: 0 },
      { title: 'Part 1', start_ms: 60_000 },
      { title: 'Part 2', start_ms: 180_000 },
    ];

    it('finds the matching chapter index for playback timestamps', () => {
      expect(findActiveChapterIndex(chapters, 0)).toBe(0);
      expect(findActiveChapterIndex(chapters, 59.9)).toBe(0);
      expect(findActiveChapterIndex(chapters, 60)).toBe(1);
      expect(findActiveChapterIndex(chapters, 179.5)).toBe(1);
      expect(findActiveChapterIndex(chapters, 180)).toBe(2);
      expect(findActiveChapterIndex(chapters, 999)).toBe(2);
    });

    it('handles sub-second precision around chapter boundaries', () => {
      const subSecond = [{ title: 'Late Start', start_ms: 15_500 }];
      expect(findActiveChapterIndex(subSecond, 15.499)).toBe(-1);
      expect(findActiveChapterIndex(subSecond, 15.5)).toBe(0);
    });

    it('returns -1 for empty lists, negative/non-finite times, or before first chapter', () => {
      expect(findActiveChapterIndex([], 10)).toBe(-1);
      expect(findActiveChapterIndex(chapters, -1)).toBe(-1);
      expect(findActiveChapterIndex(chapters, Number.NaN)).toBe(-1);
      expect(findActiveChapterIndex(chapters, Number.POSITIVE_INFINITY)).toBe(-1);
      expect(findActiveChapterIndex(chapters, Number.NEGATIVE_INFINITY)).toBe(-1);
      expect(findActiveChapterIndex([{ title: 'Late', start_ms: 15_000 }], 5)).toBe(-1);
      expect(findActiveChapterIndex([{ title: 'Late', start_ms: 15_000 }], 15)).toBe(0);
    });
  });

  describe('formatChapterTimestamp', () => {
    it('formats millisecond timestamps as M:SS or H:MM:SS', () => {
      expect(formatChapterTimestamp(0)).toBe('0:00');
      expect(formatChapterTimestamp(-100)).toBe('0:00');
      expect(formatChapterTimestamp(Number.NaN)).toBe('0:00');
      expect(formatChapterTimestamp(Number.POSITIVE_INFINITY)).toBe('0:00');
      expect(formatChapterTimestamp(Number.NEGATIVE_INFINITY)).toBe('0:00');
      expect(formatChapterTimestamp(500)).toBe('0:00');
      expect(formatChapterTimestamp(999)).toBe('0:00');
      expect(formatChapterTimestamp(5_000)).toBe('0:05');
      expect(formatChapterTimestamp(65_900)).toBe('1:05');
      expect(formatChapterTimestamp(754_000)).toBe('12:34');
      expect(formatChapterTimestamp(3_723_000)).toBe('1:02:03');
    });
  });
});
