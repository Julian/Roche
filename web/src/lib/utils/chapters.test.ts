import { describe, expect, it } from 'vitest';
import {
  extractEpisodeChapters,
  findActiveChapterIndex,
  formatChapterTimestamp,
} from './chapters';

describe('podcast chapter utilities', () => {
  describe('extractEpisodeChapters', () => {
    it('extracts, validates, sorts, and dedupes structured metadata.chapters', () => {
      const metadata = {
        chapters: [
          {
            title: '  Deep Dive  ',
            start_ms: 120_000,
            link: 'https://example.com/deep-dive',
            image_url: 'https://cdn.example.com/ch2.jpg',
          },
          {
            title: 'Intro',
            start_ms: 0,
            link: 'javascript:alert(1)',
            image_url: 'http://roche.local/fake.png',
          },
          {
            title: 'SSRF Blocked',
            start_ms: 60_000,
            link: 'http://192.168.1.10/admin',
            image_url: 'https://user:pass@cdn.example.com/secret.jpg',
          },
          {
            title: 'Duplicate Start',
            start_ms: 120_000,
          },
          {
            title: '   ',
            start_ms: 30_000,
          },
          {
            title: 'Negative start',
            start_ms: -500,
          },
          {
            title: 'Outro',
            start_ms: 360_400,
            link: 'http://example.com/outro',
          },
        ],
      };

      expect(extractEpisodeChapters(metadata, '00:00 Fallback Ignored')).toEqual([
        { title: 'Intro', start_ms: 0 },
        { title: 'SSRF Blocked', start_ms: 60_000 },
        {
          title: 'Deep Dive',
          start_ms: 120_000,
          link: 'https://example.com/deep-dive',
          image_url: 'https://cdn.example.com/ch2.jpg',
        },
        {
          title: 'Outro',
          start_ms: 360_400,
          link: 'http://example.com/outro',
        },
      ]);
    });

    it('falls back to parsing plain-text show-notes timestamps when structured chapters are absent', () => {
      const notes = [
        'Welcome to the show!',
        '00:00 Introduction',
        '[12:34] Main Topic & Discussion',
        '1:02:03 - Closing Thoughts',
        '(15:00) Sponsor Break',
        '- 05:30 — News Roundup',
        '10:30 AM Live Q&A announcement',
        '99:75 Invalid seconds',
      ].join('\n');

      expect(extractEpisodeChapters(null, notes)).toEqual([
        { title: 'Introduction', start_ms: 0 },
        { title: 'News Roundup', start_ms: 330_000 },
        { title: 'Main Topic & Discussion', start_ms: 754_000 },
        { title: 'Sponsor Break', start_ms: 900_000 },
        { title: 'Closing Thoughts', start_ms: 3_723_000 },
      ]);
    });

    it('parses show-notes timestamps from HTML markup and decodes HTML entities', () => {
      const html = `
        <p>Episode topics:</p>
        <ul>
          <li><a href="#t=0">00:00</a> Intro &amp; Setup</li>
          <li>[08:15] Rust &amp; Svelte &#39;26</li>
          <li>01:10:05 | Wrap-up</li>
        </ul>
        <p>00:00 Duplicate intro line<br/>14:20: Extra Notes</p>
      `;

      expect(extractEpisodeChapters({ chapters: [] }, html)).toEqual([
        { title: 'Intro & Setup', start_ms: 0 },
        { title: "Rust & Svelte '26", start_ms: 495_000 },
        { title: 'Extra Notes', start_ms: 860_000 },
        { title: 'Wrap-up', start_ms: 4_205_000 },
      ]);
    });

    it('returns an empty array when neither structured chapters nor timestamps exist', () => {
      expect(extractEpisodeChapters(null, null)).toEqual([]);
      expect(extractEpisodeChapters({}, '<p>Just regular show notes without chapters.</p>')).toEqual(
        [],
      );
    });
  });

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

    it('returns -1 for empty lists, negative/non-finite times, or before first chapter', () => {
      expect(findActiveChapterIndex([], 10)).toBe(-1);
      expect(findActiveChapterIndex(chapters, -1)).toBe(-1);
      expect(findActiveChapterIndex(chapters, Number.NaN)).toBe(-1);
      expect(findActiveChapterIndex([{ title: 'Late', start_ms: 15_000 }], 5)).toBe(-1);
      expect(findActiveChapterIndex([{ title: 'Late', start_ms: 15_000 }], 15)).toBe(0);
    });
  });

  describe('formatChapterTimestamp', () => {
    it('formats millisecond timestamps as M:SS or H:MM:SS', () => {
      expect(formatChapterTimestamp(0)).toBe('0:00');
      expect(formatChapterTimestamp(-100)).toBe('0:00');
      expect(formatChapterTimestamp(Number.NaN)).toBe('0:00');
      expect(formatChapterTimestamp(5_000)).toBe('0:05');
      expect(formatChapterTimestamp(754_000)).toBe('12:34');
      expect(formatChapterTimestamp(3_723_000)).toBe('1:02:03');
    });
  });
});
