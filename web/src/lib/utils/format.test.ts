import { describe, expect, it } from 'vitest';
import crossStackVectors from '../../../../testdata/cross_stack_vectors.json';
import {
  LOGGABLE_KINDS,
  clampExcerpt,
  classifyReturnTo,
  computeRemainingSeconds,
  contentTypeBadge,
  decodeHtmlEntities,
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
  isPublicFaviconHost,
  listSlugLabel,
  normalizeUrlInput,
  parseDisplayDate,
  releaseTypeLabel,
  releaseTypePluralLabel,
  releaseTypeSortRank,
  resolveFeedMediaArtworkUrl,
  resolveItemAudioArtworkUrl,
  returnToEntryBackLabel,
  returnToReaderBackLabel,
  safeDecodeSegment,
  safeHttpHref,
  safeLocalReturnTo,
  safePublicHttpHref,
  statusBadgeClass,
  stripMathDelimiters,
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
    expect(safeHttpHref(null)).toBeNull();
  });

  it('enforces SSRF-safe public HTTP(S) URLs in safePublicHttpHref', () => {
    // Public domains, IPv4, and IPv6 pass
    expect(safePublicHttpHref('https://cdn.example.com/episodes/ep1.mp4')).toBe(
      'https://cdn.example.com/episodes/ep1.mp4',
    );
    expect(safePublicHttpHref('http://93.184.216.34/video.mp4')).toBe(
      'http://93.184.216.34/video.mp4',
    );
    expect(safePublicHttpHref('http://172.15.0.1/video.mp4')).toBe('http://172.15.0.1/video.mp4');
    expect(safePublicHttpHref('http://172.32.0.1/video.mp4')).toBe('http://172.32.0.1/video.mp4');
    expect(safePublicHttpHref('http://100.63.0.1/video.mp4')).toBe('http://100.63.0.1/video.mp4');
    expect(safePublicHttpHref('https://[2001:4860:4860::8888]/video.mp4')).toBe(
      'https://[2001:4860:4860::8888]/video.mp4',
    );

    // Non-HTTP(S) schemes & credentialed URLs rejected
    expect(safePublicHttpHref('javascript:alert(1)')).toBeNull();
    expect(safePublicHttpHref('file:///etc/passwd')).toBeNull();
    expect(safePublicHttpHref('https://user:pass@cdn.example.com/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://user@cdn.example.com/ep.mp4')).toBeNull();

    // Loopback, unspecified, RFC1918, link-local, CGNAT, ULA, IPv4-mapped IPv6 rejected
    expect(safePublicHttpHref('http://localhost:8080/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://127.0.0.1/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://127.42.0.1/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://0.0.0.0/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[::1]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[::]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[0:0:0:0:0:0:0:1]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://10.0.0.5/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://172.16.0.1/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://172.31.255.254/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://192.168.1.10/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://169.254.169.254/latest/meta-data')).toBeNull();
    expect(safePublicHttpHref('http://100.64.0.1/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://100.127.255.254/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[fe80::1]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[fc00::1]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[fd12:3456::1]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[::ffff:127.0.0.1]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://[::ffff:10.0.0.1]/ep.mp4')).toBeNull();

    // Valid public IPv4-mapped IPv6 addresses pass (mirroring Rust is_global_ip)
    expect(safePublicHttpHref('http://[::ffff:93.184.216.34]/ep.mp4')).toBe(
      'http://[::ffff:5db8:d822]/ep.mp4',
    );
    expect(safePublicHttpHref('http://[::ffff:8.8.8.8]/ep.mp4')).toBe(
      'http://[::ffff:808:808]/ep.mp4',
    );

    // Non-canonical IPv4 literals, control chars, zone IDs, 2001::/23 block, and authority confusion rejected
    expect(safePublicHttpHref('http://0127.0.0.1/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://0x5db8d822/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://1572395042/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://93.12113954/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://93.184.216.34../ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://example.com../ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://example.com\\@127.0.0.1/admin')).toBeNull();
    expect(safePublicHttpHref('https://example.com/a\r\nX-Injected: 1')).toBeNull();
    expect(safePublicHttpHref('http://[2606:4700:4700::1111%25eth0]/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://[2001:1::1]/')).toBeNull();
    expect(safePublicHttpHref('https://[2001:3::1]/')).toBeNull();

    // Browser-facing links/media allow custom ports on public hosts (matching Rust sanitize_public_http_href),
    // while still blocking non-public targets and supporting strict outbound port filtering via restrictPorts
    expect(safePublicHttpHref('https://media.example.com:8888/ep.mp4')).toBe(
      'https://media.example.com:8888/ep.mp4',
    );
    expect(safePublicHttpHref('http://127.0.0.1:8888/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://example.com:6379/ep.mp4', { restrictPorts: true })).toBeNull();

    // Internal suffixes (including bare home.arpa) and single-label hosts rejected
    expect(safePublicHttpHref('http://nas.local/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://app.localhost/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://svc.internal/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://nas.lan/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://nas.home/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://home.arpa/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://nas.home.arpa/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('https://box.tail1234.ts.net/ep.mp4')).toBeNull();
    expect(safePublicHttpHref('http://intranet/ep.mp4')).toBeNull();
    expect(safePublicHttpHref(null)).toBeNull();
    expect(safePublicHttpHref(undefined)).toBeNull();
  });

  it('matches 100% of shared cross-stack SSRF IP and URL validation vectors', () => {
    const { ips, urls } = crossStackVectors.ssrf_url_validation;
    expect(ips.length).toBeGreaterThanOrEqual(25);
    expect(urls.length).toBeGreaterThanOrEqual(20);

    for (const { ip, expected_allowed } of ips) {
      const candidateUrl = ip.includes(':') ? `https://[${ip}]/` : `https://${ip}/`;
      expect(
        safePublicHttpHref(candidateUrl) !== null,
        `IP vector ${ip} (${candidateUrl})`,
      ).toBe(expected_allowed);
    }

    for (const { url, expected_allowed } of urls) {
      expect(
        safePublicHttpHref(url, { restrictPorts: true }) !== null,
        `URL vector ${url}`,
      ).toBe(expected_allowed);
    }
  });

  it('detects dynamic collections via server dynamic_collection_ids or rule_json', () => {
    const dynSet = new Set(['c1']);
    expect(isDynamicCollection({ id: 'c1', rule_json: null }, dynSet)).toBe(true);
    expect(isDynamicCollection({ id: 'c2', rule_json: null }, dynSet)).toBe(false);
    expect(isDynamicCollection({ id: 'c2', rule_json: '{"kind":"book"}' })).toBe(true);
    expect(isDynamicCollection({ id: 'c3', rule_json: '   ' })).toBe(false);
    expect(isDynamicCollection({ id: 'c1', rule_json: null }, ['c1'])).toBe(true);
  });

  it('blocks private, local, loopback, and tailnet hosts from public favicon lookups', () => {
    expect(isPublicFaviconHost('https://example.com/post')).toBe('example.com');
    expect(isPublicFaviconHost('https://example.com./post')).toBe('example.com');
    expect(isPublicFaviconHost('https://www.example.com/post')).toBe('example.com');
    expect(isPublicFaviconHost('https://www.example.com./post')).toBe('example.com');
    expect(isPublicFaviconHost('https://www.com/post')).toBe('www.com');
    expect(isPublicFaviconHost('https://localhost:8080/x')).toBeNull();
    expect(isPublicFaviconHost('http://127.0.0.1/x')).toBeNull();
    expect(isPublicFaviconHost('https://93.184.216.34/x')).toBeNull();
    expect(isPublicFaviconHost('https://my-node.tail1234.ts.net/x')).toBeNull();
    expect(isPublicFaviconHost('http://printer.local/x')).toBeNull();
    expect(isPublicFaviconHost('https://home.arpa/x')).toBeNull();
    expect(isPublicFaviconHost('https://nas.home.arpa/x')).toBeNull();
    expect(isPublicFaviconHost('http://192.168.1.5/x')).toBeNull();
    expect(isPublicFaviconHost('http://[::1]/x')).toBeNull();
    expect(isPublicFaviconHost('https://[2606:4700:4700::1111]/x')).toBeNull();
    expect(isPublicFaviconHost('https://user:pass@example.com/x')).toBeNull();
    expect(isPublicFaviconHost('https://example.com../x')).toBeNull();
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

  it('validates safe local return_to paths and blocks open redirects', () => {
    expect(safeLocalReturnTo('/inbox?kind=article')).toBe('/inbox?kind=article');
    expect(safeLocalReturnTo('//evil.example/phish')).toBe('/');
    expect(safeLocalReturnTo('https://evil.example')).toBe('/');
    expect(safeLocalReturnTo('/login')).toBe('/');
    expect(safeLocalReturnTo('/api')).toBe('/');
    expect(safeLocalReturnTo('/api/v1/items')).toBe('/');
    expect(safeLocalReturnTo('/web')).toBe('/');
    expect(safeLocalReturnTo('/web/foo')).toBe('/');
    expect(safeLocalReturnTo(null)).toBe('/');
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

  it('formats recording release types and list slug labels', () => {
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
    expect(listSlugLabel('artists')).toBe('Artists');
    expect(listSlugLabel('custom-list')).toBe('List');
    expect(faviconInitial('Édith Piaf')).toBe('É');
    expect(faviconInitial('Ólafur Arnalds')).toBe('Ó');
    expect(faviconInitial('坂本龍一')).toBe('坂');
    expect(faviconInitial('The Beatles')).toBe('B');
    expect(faviconInitial('<i>Nature</i>')).toBe('N');
    expect(faviconInitial('<i>The</i> Atlantic')).toBe('A');
    expect(faviconInitial('<span>The <em>New Yorker</em></span>')).toBe('N');
    expect(faviconInitial('&ldquo;Science&rdquo;')).toBe('S');
    expect(faviconInitial('<i>Édith Piaf</i>')).toBe('É');

    expect(feedLabel({ title: '<i>Nature</i> &amp; Science', url: 'https://nature.com/rss' })).toBe(
      'Nature & Science',
    );
    expect(feedLabel({ title: '<i></i>', url: 'https://nature.com/rss' })).toBe(
      'https://nature.com/rss',
    );
  });

  it('strips inline math delimiters, HTML/JATS tags, comments, and decodes entities while preserving generics and currency', () => {
    // Nested & attributed formatting tags and JATS tags
    expect(stripMathDelimiters('Measuring CO<sub>2</sub> in 10<sup>6</sup> stars')).toBe(
      'Measuring CO2 in 106 stars',
    );
    expect(stripMathDelimiters('Bounds $o(n log n)$ and H<SUB>2</SUB>O')).toBe(
      'Bounds o(n log n) and H2O',
    );
    expect(stripMathDelimiters('<i>Nature</i>')).toBe('Nature');
    expect(stripMathDelimiters('<i>H<sub>2</sub>O</i>')).toBe('H2O');
    expect(stripMathDelimiters('<i class="j">Nature</i>')).toBe('Nature');
    expect(stripMathDelimiters('<i class="j">Nature')).toBe('Nature');
    expect(stripMathDelimiters('<i class="journal" onclick="alert(1)">H<sub>2</sub>O</i>')).toBe(
      'H2O',
    );
    expect(stripMathDelimiters('<jats:italic>PNAS</jats:italic> &amp; <bold>Cell</bold>')).toBe(
      'PNAS & Cell',
    );
    expect(
      stripMathDelimiters('<span class="x"><a href="https://example.com">Link</a></span>'),
    ).toBe('Link');
    expect(stripMathDelimiters('<p>Alpha</p><p>Beta</p>')).toBe('Alpha Beta');
    expect(stripMathDelimiters('Hello<br>World and Foo<br/>Bar')).toBe(
      'Hello World and Foo Bar',
    );
    expect(
      stripMathDelimiters(
        'Hello<!-- secret --><script>alert(1)</script><style>body{}</style><br/>World',
      ),
    ).toBe('Hello World');
    expect(stripMathDelimiters('Keep <sub class="x">2</sub> and <Markup>')).toBe(
      'Keep 2 and <Markup>',
    );

    // Non-HTML angle brackets & generics stay intact
    for (const literal of [
      'Vec<T>',
      'Result<T, E>',
      'std::vector<int>',
      'Option<U>',
      'Either<A, B>',
      'Box<S>',
      'Vec<I>',
      'a<b>c',
      'a<b and c>d',
      'x < y && z > w',
      'a < b',
    ]) {
      expect(stripMathDelimiters(literal), `preserved literal: ${literal}`).toBe(literal);
    }

    // Currency vs math delimiters & escaped dollars
    expect(stripMathDelimiters('Costs $5 and $10')).toBe('Costs $5 and $10');
    expect(stripMathDelimiters('Save $5 or $10 to $20')).toBe('Save $5 or $10 to $20');
    expect(stripMathDelimiters('$5 million and $10 billion')).toBe('$5 million and $10 billion');
    expect(stripMathDelimiters('$ x + y $')).toBe('$ x + y $');
    expect(stripMathDelimiters('$o(n)$')).toBe('o(n)');
    expect(stripMathDelimiters('$$E = mc^2$$')).toBe('E = mc^2');
    expect(stripMathDelimiters('$$  E = mc^2  $$')).toBe('E = mc^2');
    expect(stripMathDelimiters('<p>Energy</p>$$  E = mc^2  $$')).toBe('Energy E = mc^2');
    expect(stripMathDelimiters('\\$5')).toBe('$5');
    expect(stripMathDelimiters('Price \\$5 and \\$10')).toBe('Price $5 and $10');

    // Named, Greek, Latin, typographic & numeric HTML entities
    expect(
      stripMathDelimiters(
        '&alpha;-synuclein &mdash; &#8217;quoted&#8217; &#x27;ok&#x27; &amp; 2&times;10<sup>6</sup>',
      ),
    ).toBe('α-synuclein — ’quoted’ \'ok\' & 2×106');
    expect(decodeHtmlEntities('Caf&eacute;&nbsp;&ndash;&nbsp;&Omega; &le; &infin;')).toBe(
      'Café\u00A0–\u00A0Ω ≤ ∞',
    );
    expect(decodeHtmlEntities('&lang;x, y&rang;')).toBe('\u27E8x, y\u27E9');
    expect(decodeHtmlEntities('&#00000065; &#x00000042; &#00000060; &#x0000003c;')).toBe(
      'A B < <',
    );
    expect(decodeHtmlEntities('a&#0;b&#0000;c&#x0;d&#x0000;e&#+65;f&notreal;g&#55296;h')).toBe(
      'a&#0;b&#0000;c&#x0;d&#x0000;e&#+65;f&notreal;g&#55296;h',
    );

    // Entity-encoded tags decode to literal angle-bracket text (matching server/Android parity)
    expect(stripMathDelimiters('Using &lt;div&gt; in HTML')).toBe('Using <div> in HTML');
    expect(stripMathDelimiters('Comparing &lt;i&gt; and &lt;em&gt;')).toBe(
      'Comparing <i> and <em>',
    );
    expect(stripMathDelimiters('Review of &lt;i&gt;Nature&lt;/i&gt;')).toBe(
      'Review of <i>Nature</i>',
    );
    expect(
      stripMathDelimiters('&lt;span class=&quot;x&quot;&gt;&lt;i&gt;Nature&lt;/i&gt;&lt;/span&gt;'),
    ).toBe('<span class="x"><i>Nature</i></span>');
    expect(stripMathDelimiters('&#60;i&#62;Nature&#60;/i&#62;')).toBe('<i>Nature</i>');
    expect(stripMathDelimiters('&lt;script&gt;alert(1)&lt;/script&gt;')).toBe(
      '<script>alert(1)</script>',
    );

    // clampExcerpt cleans legacy HTML summaries & math delimiters before clamping
    expect(
      clampExcerpt('<p>First <i>sentence</i>.</p><p>Second &mdash; part.</p>', 80),
    ).toBe('First sentence. Second — part.');
    expect(clampExcerpt('Costs $5 and $10 for $o(n)$ work', 80)).toBe(
      'Costs $5 and $10 for o(n) work',
    );
  });

  it('handles pathological inputs in linear time without quadratic scans', () => {
    const start = performance.now();

    const manyAmps = '&'.repeat(50_000);
    expect(decodeHtmlEntities(manyAmps)).toBe(manyAmps);
    expect(stripMathDelimiters(manyAmps)).toBe(manyAmps);

    const manyNumericStarts = '&#'.repeat(50_000);
    expect(decodeHtmlEntities(manyNumericStarts)).toBe(manyNumericStarts);
    expect(stripMathDelimiters(manyNumericStarts)).toBe(manyNumericStarts);

    const manyUnclosedDoubleQuotes = '<a x="'.repeat(10_000);
    expect(stripMathDelimiters(manyUnclosedDoubleQuotes)).toBe(manyUnclosedDoubleQuotes);

    const manyUnclosedDoubleQuotesWithGt = '<a x="'.repeat(10_000) + '>';
    expect(stripMathDelimiters(manyUnclosedDoubleQuotesWithGt)).toBe('<a x="'.repeat(9_998));

    const mixedUnclosedQuotes = "<a x='" + '<a y="'.repeat(10_000) + '<>';
    expect(stripMathDelimiters(mixedUnclosedQuotes)).toBe(mixedUnclosedQuotes);

    const manyLongNonEntities = '&abcdefghijklmno'.repeat(10_000);
    expect(decodeHtmlEntities(manyLongNonEntities)).toBe(manyLongNonEntities);

    const elapsedMs = performance.now() - start;
    expect(elapsedMs).toBeLessThan(500);
  });

  it('safely decodes URL segments and classifies returnTo paths and back labels', () => {
    expect(safeDecodeSegment('design%20classics')).toBe('design classics');
    expect(safeDecodeSegment('%E0%A4%A')).toBe('%E0%A4%A');

    expect(classifyReturnTo('/?feed=123')).toEqual({ kind: 'home' });
    expect(classifyReturnTo('/inbox')).toEqual({ kind: 'home' });
    expect(classifyReturnTo('/boards/hn-top')).toEqual({ kind: 'boards' });
    expect(classifyReturnTo('/lists/starred')).toEqual({ kind: 'starred' });
    expect(classifyReturnTo('/lists/books?tier=S')).toEqual({ kind: 'list_detail', slug: 'books' });
    expect(classifyReturnTo('/entries/entry-42')).toEqual({
      kind: 'entry_detail',
      entryId: 'entry-42',
    });

    expect(returnToReaderBackLabel('/?status=all')).toBe('Back to Home');
    expect(returnToReaderBackLabel('/boards/hn')).toBe('Back to Boards');
    expect(returnToReaderBackLabel('/queue')).toBe('Back to Queue');
    expect(returnToReaderBackLabel('/search?q=type')).toBe('Back to Search');
    expect(returnToReaderBackLabel('/lists/starred')).toBe('Back to Starred');
    expect(returnToReaderBackLabel('/lists/books')).toBe('Back to List');

    expect(returnToEntryBackLabel('/')).toBe('Home');
    expect(returnToEntryBackLabel('/diary?year=2026')).toBe('Diary');
    expect(returnToEntryBackLabel('/lists')).toBe('All Lists');
    expect(returnToEntryBackLabel('/lists/books')).toBe('Books');
    expect(
      returnToEntryBackLabel('/entries/artist-1', (id) =>
        id === 'artist-1' ? 'Miles Davis' : undefined,
      ),
    ).toBe('Miles Davis');
    expect(returnToEntryBackLabel('/unknown')).toBe('Back');
  });
});
