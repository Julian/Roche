import { describe, expect, it } from 'vitest';
import {
  LOGGABLE_KINDS,
  clampExcerpt,
  computeRemainingSeconds,
  contentTypeBadge,
  entryKindLabel,
  entryKindListTitle,
  faviconInitial,
  feedLabel,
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
  isDynamicCollection,
  normalizeUrlInput,
  parseDisplayDate,
  releaseTypeLabel,
  releaseTypePluralLabel,
  releaseTypeSortRank,
  resolveFeedMediaArtworkUrl,
  resolveItemAudioArtworkUrl,
  safeHttpHref,
  statusBadgeClass,
} from './format';

describe('format utilities', () => {
  it('formats durations and track timestamps', () => {
    expect(formatDuration(45)).toBe('1m');
    expect(formatDuration(600)).toBe('10m');
    expect(formatDuration(3720)).toBe('1h 2m');
    expect(formatDuration(null)).toBeNull();

    expect(formatClockDuration(45)).toBe('0:45');
    expect(formatClockDuration(819)).toBe('13:39');
    expect(formatClockDuration(3725)).toBe('1:02:05');
    expect(formatClockDuration(0)).toBeNull();
    expect(formatClockDuration(null)).toBeNull();

    expect(formatTrackDuration(65_000)).toBe('1:05');
    expect(formatTrackDuration(240_000)).toBe('4:00');
    expect(formatTrackDuration(null)).toBe('');

    expect(computeRemainingSeconds(1800, 0.5)).toBe(900);
    expect(computeRemainingSeconds(1800, 0.99)).toBe(0);
    expect(computeRemainingSeconds(1800, 0.2, true)).toBe(0);
    expect(computeRemainingSeconds(null, 0.5)).toBe(0);

    expect(formatRemainingListeningTime(5040)).toBe('1h 24m left');
    expect(formatRemainingListeningTime(2520)).toBe('42m left');
    expect(formatRemainingListeningTime(35)).toBe('< 1m left');
    expect(formatRemainingListeningTime(0)).toBeNull();
    expect(formatRemainingListeningTime(null)).toBeNull();
  });

  it('normalizes bare host URLs and preserves YouTube handles and channel IDs', () => {
    expect(normalizeUrlInput('danluu.com/latency')).toBe('https://danluu.com/latency');
    expect(normalizeUrlInput('example.com/feed.xml')).toBe('https://example.com/feed.xml');
    expect(normalizeUrlInput('https://example.org/test')).toBe('https://example.org/test');
    expect(normalizeUrlInput('youtube.com/@3Blue1Brown')).toBe('https://youtube.com/@3Blue1Brown');
    expect(normalizeUrlInput('youtu.be/dQw4w9WgXcQ')).toBe('https://youtu.be/dQw4w9WgXcQ');
    expect(normalizeUrlInput('@3Blue1Brown')).toBe('@3Blue1Brown');
    expect(normalizeUrlInput('  @veritasium  ')).toBe('@veritasium');
    expect(normalizeUrlInput('@café')).toBe('@café');
    expect(normalizeUrlInput('  @日本語チャンネル  ')).toBe('@日本語チャンネル');
    expect(normalizeUrlInput(`@${'a'.repeat(65)}`)).toBe(`https://@${'a'.repeat(65)}`);
    expect(normalizeUrlInput('UCYO_jab_esuFRV4b17AJtAw')).toBe('UCYO_jab_esuFRV4b17AJtAw');
    expect(normalizeUrlInput('   ')).toBe('');
  });

  it('allows only http(s) non-local URLs in safeHttpHref', () => {
    expect(safeHttpHref('https://example.org/article')).toBe('https://example.org/article');
    expect(safeHttpHref('http://news.ycombinator.com/item?id=1')).toBe(
      'http://news.ycombinator.com/item?id=1',
    );
    expect(safeHttpHref('javascript:alert(1)')).toBeNull();
    expect(safeHttpHref('data:text/html,<script>alert(1)</script>')).toBeNull();
    expect(safeHttpHref('local-pdf://book.pdf')).toBeNull();
    expect(safeHttpHref('https://roche.local/items/1')).toBeNull();
    expect(safeHttpHref('https://sub.roche.local/items/1')).toBeNull();
    expect(safeHttpHref('https://user:pass@example.org/item')).toBeNull();
    expect(safeHttpHref(null)).toBeNull();
  });

  it('detects dynamic collections via server dynamic_collection_ids or rule_json', () => {
    const dynSet = new Set(['c1']);
    expect(isDynamicCollection({ id: 'c1', rule_json: null }, dynSet)).toBe(true);
    expect(isDynamicCollection({ id: 'c2', rule_json: null }, dynSet)).toBe(false);
    expect(isDynamicCollection({ id: 'c2', rule_json: '{"kind":"book"}' })).toBe(true);
    expect(isDynamicCollection({ id: 'c3', rule_json: '   ' })).toBe(false);
    expect(isDynamicCollection({ id: 'c1', rule_json: null }, ['c1'])).toBe(true);
  });

  it('guards feed media artwork and item audio/video poster fallbacks against favicons', () => {
    // Podcast & YouTube feeds allow non-icon raster artwork
    expect(
      resolveFeedMediaArtworkUrl('https://cdn.example.com/podcast-cover.jpg', 'podcast'),
    ).toBe('https://cdn.example.com/podcast-cover.jpg');
    expect(
      resolveFeedMediaArtworkUrl('https://yt3.googleusercontent.com/ytc/avatar=s900', 'youtube'),
    ).toBe('https://yt3.googleusercontent.com/ytc/avatar=s900');

    // Podcast/YouTube feeds reject discovered .ico/.svg/.svgz favicons
    expect(resolveFeedMediaArtworkUrl('https://show.fm/favicon.ico', 'podcast')).toBeNull();
    expect(resolveFeedMediaArtworkUrl('https://show.fm/logo.svg?v=1', 'podcast')).toBeNull();
    expect(resolveFeedMediaArtworkUrl('https://show.fm/logo.svgz', 'youtube')).toBeNull();

    // RSS & arXiv feeds NEVER leak tiny PNG or ICO favicons as large poster/audio artwork
    expect(resolveFeedMediaArtworkUrl('https://blog.example.com/favicon-32x32.png', 'rss')).toBeNull();
    expect(resolveFeedMediaArtworkUrl('https://arxiv.org/apple-touch-icon.png', 'arxiv')).toBeNull();
    expect(resolveFeedMediaArtworkUrl('javascript:alert(1)', 'podcast')).toBeNull();

    // Item-level helper prefers non-icon item thumbnail
    expect(
      resolveItemAudioArtworkUrl(
        'https://cdn.example.com/ep-art.png',
        'https://cdn.example.com/show.jpg',
        'podcast_episode',
        'podcast',
      ),
    ).toBe('https://cdn.example.com/ep-art.png');

    // Falls back to podcast/YouTube feed artwork when item thumbnail is missing or icon-only
    expect(
      resolveItemAudioArtworkUrl(
        null,
        'https://cdn.example.com/show.jpg',
        'podcast_episode',
        'podcast',
      ),
    ).toBe('https://cdn.example.com/show.jpg');
    expect(
      resolveItemAudioArtworkUrl(
        'https://show.fm/favicon.ico',
        'https://cdn.example.com/show.jpg',
        'podcast_episode',
        'podcast',
      ),
    ).toBe('https://cdn.example.com/show.jpg');

    // Rejects podcast .ico/.svg and RSS PNG favicons both with and without feedType
    expect(
      resolveItemAudioArtworkUrl(null, 'https://show.fm/favicon.ico', 'podcast_episode', 'podcast'),
    ).toBeNull();
    expect(
      resolveItemAudioArtworkUrl(null, 'https://show.fm/logo.svg', 'podcast_episode'),
    ).toBeNull();
    expect(
      resolveItemAudioArtworkUrl(null, 'https://cdn.example.com/show.jpg', 'podcast_episode'),
    ).toBe('https://cdn.example.com/show.jpg');
    expect(
      resolveItemAudioArtworkUrl(null, 'https://blog.example.com/favicon-32x32.png', 'article'),
    ).toBeNull();
    expect(
      resolveItemAudioArtworkUrl(
        null,
        'https://blog.example.com/favicon-32x32.png',
        'podcast_episode',
        'rss',
      ),
    ).toBeNull();
  });

  it('parses date-only strings at local midnight without UTC off-by-one shift', () => {
    const parsed = parseDisplayDate('2026-04-15');
    expect(parsed).not.toBeNull();
    expect(parsed?.getFullYear()).toBe(2026);
    expect(parsed?.getMonth()).toBe(3);
    expect(parsed?.getDate()).toBe(15);
    expect(parsed?.getHours()).toBe(0);
    expect(parsed?.getMinutes()).toBe(0);

    expect(formatShortDate('2026-04-15')).toBe('Apr 15, 2026');
    expect(formatMonthDay('2026-04-15')).toBe('Apr 15');
    expect(formatMonthYear('2026-04-15')).toBe('April 2026');
    expect(formatIsoDateInput('2026-04-15')).toBe('2026-04-15');
    expect(formatIsoDateInput(new Date(2026, 3, 15, 23, 30, 0).toISOString())).toBe('2026-04-15');
    expect(formatIsoDateInput('invalid')).toBe('');
    expect(formatIsoDateInput(null)).toBe('');

    const twoHoursAfterLocalMidnight = new Date(2026, 3, 15, 2, 0, 0).getTime();
    expect(formatRelativeAge('2026-04-15', new Date(2026, 3, 15, 0, 0, 30).getTime())).toBe(
      'just now',
    );
    expect(formatRelativeAge('2026-04-15', new Date(2026, 3, 15, 0, 5, 0).getTime())).toBe(
      '5m ago',
    );
    expect(formatRelativeAge('2026-04-15', twoHoursAfterLocalMidnight)).toBe('2h ago');
    expect(formatRelativeAge('2026-04-15', new Date(2026, 3, 16, 0, 0, 0).getTime())).toBe(
      '1d ago',
    );
    expect(formatRelativeAge('2026-04-15', new Date(2026, 4, 14, 0, 0, 0).getTime())).toBe(
      '29d ago',
    );
    expect(formatRelativeAge('2026-01-01', twoHoursAfterLocalMidnight)).toBe('Jan 1, 2026');
    expect(formatRelativeAge('invalid', twoHoursAfterLocalMidnight)).toBe('');

    expect(parseDisplayDate('2026-02-31')).toBeNull();
    expect(parseDisplayDate('not-a-date')).toBeNull();
    expect(parseDisplayDate('')).toBeNull();
  });

  it('formats local day-group headings for date-only strings and ISO timestamps', () => {
    const now = new Date(2026, 4, 15, 22, 30, 0); // May 15, 2026 22:30 local
    const sameLocalDayIso = new Date(2026, 4, 15, 21, 15, 0).toISOString();
    const yesterdayLocalIso = new Date(2026, 4, 14, 23, 45, 0).toISOString();
    const threeDaysAgo = new Date(2026, 4, 12, 12, 0, 0);
    const expectedWeekday = threeDaysAgo.toLocaleDateString('en-US', { weekday: 'long' });

    expect(formatDayGroupHeading('2026-05-15', now)).toBe('Today · May 15');
    expect(formatDayGroupHeading(sameLocalDayIso, now)).toBe('Today · May 15');
    expect(formatDayGroupHeading('2026-05-14', now)).toBe('Yesterday · May 14');
    expect(formatDayGroupHeading(yesterdayLocalIso, now)).toBe('Yesterday · May 14');
    expect(formatDayGroupHeading('2026-05-12', now)).toBe(`${expectedWeekday} · May 12`);
    expect(formatDayGroupHeading('2026-04-01', now)).toBe('Apr 1, 2026');
    expect(formatDayGroupHeading(null, now)).toBe('Earlier');
  });

  it('returns canonical labels and plural list titles for all entry kinds', () => {
    expect(entryKindLabel('podcast_episode')).toBe('Podcast Episode');
    expect(entryKindLabel('podcast')).toBe('Podcast Show');
    expect(entryKindLabel('tv')).toBe('TV');
    expect(contentTypeBadge('audio', true, 'podcast_episode')).toBe('Podcast Episode');
    expect(contentTypeBadge('audio', true, 'article')).toBe('Audio');
    expect(contentTypeBadge('video', false, 'video')).toBeNull();
    expect(contentTypeBadge('video', true, 'video')).toBeNull();
    expect(contentTypeBadge('video', false, null)).toBeNull();
    expect(contentTypeBadge('video', false, 'article')).toBeNull();
    for (const k of LOGGABLE_KINDS) {
      expect(k.label).toBe(entryKindLabel(k.value));
    }

    expect(entryKindListTitle('movie')).toBe('Movies');
    expect(entryKindListTitle('tv')).toBe('TV');
    expect(entryKindListTitle('album')).toBe('Albums');
    expect(entryKindListTitle('artist')).toBe('Artists');
    expect(entryKindListTitle('song')).toBe('Songs');
    expect(entryKindListTitle('book')).toBe('Books');
    expect(entryKindListTitle('podcast')).toBe('Podcast Shows');
    expect(entryKindListTitle('podcast_episode')).toBe('Podcast Episodes');
    expect(entryKindListTitle('game')).toBe('Games');
    expect(entryKindListTitle('article')).toBe('Articles');
    expect(entryKindListTitle('paper')).toBe('Papers');
    expect(entryKindListTitle('video')).toBe('Videos');
    expect(entryKindListTitle('channel')).toBe('Channels');
    expect(entryKindListTitle('publication')).toBe('Publications');
    expect(entryKindListTitle('collection')).toBe('Lists');
  });

  it('maps consumption statuses to semantic badge classes', () => {
    expect(statusBadgeClass('consumed')).toBe('badge-finished');
    expect(statusBadgeClass('finished')).toBe('badge-finished');
    expect(statusBadgeClass('started')).toBe('badge-started');
    expect(statusBadgeClass('abandoned')).toBe('badge-dismissed');
    expect(statusBadgeClass('skipped')).toBe('badge-dismissed');
    expect(statusBadgeClass('unknown')).toBe('');
  });

  it('formats recording release types, favicon initials, feed labels, and clamped excerpts', () => {
    expect(releaseTypeLabel('album')).toBe('Album');
    expect(releaseTypeLabel('ep')).toBe('EP');
    expect(releaseTypeLabel('single')).toBe('Single');
    expect(releaseTypeLabel('live')).toBe('Live');
    expect(releaseTypeLabel('compilation')).toBe('Compilation');
    expect(releaseTypeLabel(null, 'book')).toBe('Book');
    expect(releaseTypePluralLabel('ep')).toBe('EPs');
    expect(releaseTypePluralLabel('live')).toBe('Live');
    expect(releaseTypeSortRank('album')).toBeLessThan(releaseTypeSortRank('ep'));
    expect(releaseTypeSortRank('ep')).toBeLessThan(releaseTypeSortRank('single'));

    expect(faviconInitial('Édith Piaf')).toBe('É');
    expect(faviconInitial('Ólafur Arnalds')).toBe('Ó');
    expect(faviconInitial('坂本龍一')).toBe('坂');
    expect(faviconInitial('The Beatles')).toBe('B');
    expect(faviconInitial('The Atlantic')).toBe('A');
    expect(faviconInitial('“Science”')).toBe('S');

    expect(feedLabel({ title: 'Nature & Science', url: 'https://nature.com/rss' })).toBe(
      'Nature & Science',
    );
    expect(
      feedLabel(
        { title: 'Notes $O(n)$ &amp; ML', url: 'https://math.example/rss' },
        'Notes O(n) & ML',
      ),
    ).toBe('Notes O(n) & ML');
    expect(feedLabel({ title: '   ', url: 'https://nature.com/rss' })).toBe(
      'https://nature.com/rss',
    );

    expect(clampExcerpt('First   sentence.\nSecond — part.', 80)).toBe(
      'First sentence. Second — part.',
    );
    expect(clampExcerpt('A'.repeat(20), 10)).toBe('AAAAAAAAAA…');
  });
});
