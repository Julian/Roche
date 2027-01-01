import { describe, expect, it } from 'vitest';
import type { Feed } from '../api/types';
import {
  countHiddenFinishedPodcasts,
  DEFAULT_FEED_SORT,
  FEED_SORT_OPTIONS,
  FEED_SORT_STORAGE_KEY,
  formatFeedStatsLabel,
  isActiveFinishedPodcast,
  isFinishedPodcast,
  loadSavedFeedSortKey,
  matchesFeedStatusFilter,
  resolveFeedsEmptyMessage,
  resolveInitialFeedSortKey,
  resolveViewFinishedKindFilter,
  saveFeedSortKey,
  shouldEmitFeedSortQueryParam,
  sortFeeds,
  summarizeFeedCounts,
  tryParseFeedSortKey,
} from './feedSort';

function makeFeed(id: string, title: string, overrides: Partial<Feed> = {}): Feed {
  return {
    id,
    feed_type: 'rss',
    url: `https://example.org/${id}.xml`,
    site_url: 'https://example.org',
    title,
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    created_at: '2026-01-01T00:00:00Z',
    unread_count: 0,
    consumed_count: 0,
    entry_count: 0,
    latest_entry_at: null,
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
    volume_boost: null,
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: null,
    ...overrides,
  };
}

const labelFn = (f: Feed): string => (f.title ?? f.url).trim();

describe('feedSort', () => {
  it('defaults to consumed and parses valid/invalid URL sort keys', () => {
    expect(DEFAULT_FEED_SORT).toBe('consumed');
    expect(FEED_SORT_OPTIONS.map((o) => o.key)).toEqual([
      'consumed',
      'entries',
      'updated',
      'subscribed',
      'alphabetical',
      'unread',
    ]);
    expect(tryParseFeedSortKey(null)).toBeNull();
    expect(tryParseFeedSortKey(undefined)).toBeNull();
    expect(tryParseFeedSortKey('')).toBeNull();
    expect(tryParseFeedSortKey('bogus')).toBeNull();
    expect(tryParseFeedSortKey('entries')).toBe('entries');
    expect(tryParseFeedSortKey('updated')).toBe('updated');
    expect(tryParseFeedSortKey('subscribed')).toBe('subscribed');
    expect(tryParseFeedSortKey('alphabetical')).toBe('alphabetical');
    expect(tryParseFeedSortKey('unread')).toBe('unread');
    expect(resolveInitialFeedSortKey(null, null)).toBe('consumed');
    expect(resolveInitialFeedSortKey('bogus', null)).toBe('consumed');
    expect(resolveInitialFeedSortKey('entries', null)).toBe('entries');
  });

  it('sorts by consumed_count DESC with entry_count DESC and case-insensitive alphabetical tie-breakers', () => {
    const input = [
      makeFeed('zero', 'alpha zero', { consumed_count: 0, entry_count: 0 }),
      makeFeed('tie-b', 'beta tie', { consumed_count: 3, entry_count: 10 }),
      makeFeed('tie-a', 'Alpha Tie', { consumed_count: 3, entry_count: 10 }),
      makeFeed('few', 'Aardvark Few', { consumed_count: 3, entry_count: 4 }),
      makeFeed('top', 'Zebra Top', { consumed_count: 9, entry_count: 9 }),
    ];
    const snapshot = input.map((f) => f.id);

    const sorted = sortFeeds(input, 'consumed', labelFn);
    expect(sorted.map((f) => f.id)).toEqual(['top', 'tie-a', 'tie-b', 'few', 'zero']);
    // Does not mutate input array
    expect(input.map((f) => f.id)).toEqual(snapshot);
  });

  it('sorts by entry_count DESC with consumed_count DESC and alphabetical tie-breakers', () => {
    const input = [
      makeFeed('a', 'Alpha', { entry_count: 20, consumed_count: 1 }),
      makeFeed('b', 'Beta', { entry_count: 20, consumed_count: 5 }),
      makeFeed('c', 'Charlie', { entry_count: 50, consumed_count: 0 }),
      makeFeed('d', 'delta', { entry_count: 20, consumed_count: 5 }),
    ];

    const sorted = sortFeeds(input, 'entries', labelFn);
    expect(sorted.map((f) => f.id)).toEqual(['c', 'b', 'd', 'a']);
  });

  it('sorts by latest_entry_at DESC (null/invalid last), then last_polled DESC, then alphabetical', () => {
    const input = [
      makeFeed('none-b', 'Beta Never', { latest_entry_at: null, last_polled: null }),
      makeFeed('none-a', 'Alpha Never', { latest_entry_at: null, last_polled: null }),
      makeFeed('polled-only', 'Polled Only', {
        latest_entry_at: null,
        last_polled: '2026-05-01T12:00:00Z',
      }),
      makeFeed('malformed', 'Malformed Date', {
        latest_entry_at: 'not-a-date',
        last_polled: '2026-04-01T12:00:00Z',
      }),
      makeFeed('older-offset', 'Older Offset', {
        // 2026-05-02T11:30:00Z
        latest_entry_at: '2026-05-02T13:30:00+02:00',
      }),
      makeFeed('newer-utc', 'Newer UTC', {
        latest_entry_at: '2026-05-02T12:00:00Z',
      }),
      makeFeed('same-ts-poll-old', 'Same TS Old Poll', {
        latest_entry_at: '2026-05-02T12:00:00Z',
        last_polled: '2026-05-02T12:05:00Z',
      }),
      makeFeed('same-ts-poll-new', 'Same TS New Poll', {
        latest_entry_at: '2026-05-02T12:00:00Z',
        last_polled: '2026-05-02T12:30:00Z',
      }),
    ];

    const sorted = sortFeeds(input, 'updated', labelFn);
    expect(sorted.map((f) => f.id)).toEqual([
      'same-ts-poll-new',
      'same-ts-poll-old',
      'newer-utc',
      'older-offset',
      'polled-only',
      'malformed',
      'none-a',
      'none-b',
    ]);
  });

  it('sorts by created_at DESC for recently subscribed with null/invalid last and deterministic tie-breaker', () => {
    const input = [
      makeFeed('blank-b', 'Beta Blank', { created_at: '   ' }),
      makeFeed('blank-a', 'Alpha Blank', { created_at: '' }),
      makeFeed('malformed', 'Malformed Created', { created_at: 'not-a-timestamp' }),
      makeFeed('older-offset', 'Older Offset', {
        // 2026-06-02T11:30:00Z
        created_at: '2026-06-02T13:30:00+02:00',
      }),
      makeFeed('tie-z', 'Zebra Tie', { created_at: '2026-06-02T12:00:00Z' }),
      makeFeed('tie-a', 'The Alpha Tie', { created_at: '2026-06-02T12:00:00Z' }),
      makeFeed('newest', 'Newest Feed', { created_at: '2026-06-10T08:15:00Z' }),
      makeFeed('paused-newest', 'Paused Newest', {
        is_active: false,
        created_at: '2026-06-20T00:00:00Z',
      }),
    ];

    const sorted = sortFeeds(input, 'subscribed', labelFn);
    expect(sorted.map((f) => f.id)).toEqual([
      'newest',
      'tie-a',
      'tie-z',
      'older-offset',
      'blank-a',
      'blank-b',
      'malformed',
      'paused-newest',
    ]);
  });

  it('sorts alphabetically case-insensitively and by unread_count DESC with consumed tie-breaker', () => {
    const input = [
      makeFeed('hn', 'Hacker News', { unread_count: 5, consumed_count: 1 }),
      makeFeed('arx', 'arXiv cs.LG', { unread_count: 5, consumed_count: 8 }),
      makeFeed('ars', 'Ars Technica', { unread_count: 10, consumed_count: 0 }),
      makeFeed('dan', 'danluu.com', { unread_count: 0, consumed_count: 20 }),
    ];

    expect(sortFeeds(input, 'alphabetical', labelFn).map((f) => f.id)).toEqual([
      'ars',
      'arx',
      'dan',
      'hn',
    ]);
    expect(sortFeeds(input, 'unread', labelFn).map((f) => f.id)).toEqual([
      'ars',
      'arx',
      'hn',
      'dan',
    ]);
  });

  it('always keeps active feeds above paused feeds and applies sort within each group', () => {
    const input = [
      makeFeed('paused-high', 'Paused High', {
        is_active: false,
        consumed_count: 100,
        entry_count: 200,
      }),
      makeFeed('active-low', 'Active Low', {
        is_active: true,
        consumed_count: 1,
        entry_count: 5,
      }),
      makeFeed('paused-low', 'Paused Low', {
        is_active: false,
        consumed_count: 2,
        entry_count: 10,
      }),
      makeFeed('active-high', 'Active High', {
        is_active: true,
        consumed_count: 15,
        entry_count: 30,
      }),
      makeFeed('active-err', 'Active Error', {
        is_active: true,
        last_error: 'HTTP 500',
        consumed_count: 5,
        entry_count: 12,
      }),
    ];

    expect(sortFeeds(input, 'consumed', labelFn).map((f) => f.id)).toEqual([
      'active-high',
      'active-err',
      'active-low',
      'paused-high',
      'paused-low',
    ]);
  });

  it('formats concise stats labels cleanly and omits zero values', () => {
    expect(formatFeedStatsLabel({ consumed_count: 0, entry_count: 0 })).toBeNull();
    expect(formatFeedStatsLabel({ consumed_count: 0, entry_count: 1 })).toBe('1 entry');
    expect(formatFeedStatsLabel({ consumed_count: 0, entry_count: 42 })).toBe('42 entries');
    expect(formatFeedStatsLabel({ consumed_count: 7, entry_count: 0 })).toBe('7 consumed');
    expect(formatFeedStatsLabel({ consumed_count: 1, entry_count: 1 })).toBe(
      '1 consumed · 1 entry',
    );
    expect(formatFeedStatsLabel({ consumed_count: 1250, entry_count: 3400 })).toBe(
      '1,250 consumed · 3,400 entries',
    );
  });

  it('persists feed sort order in storage while giving explicit ?sort= URL params precedence', () => {
    const map = new Map<string, string>();
    const storage: Pick<Storage, 'getItem' | 'setItem' | 'removeItem'> = {
      getItem: (k) => map.get(k) ?? null,
      setItem: (k, v) => {
        map.set(k, v);
      },
      removeItem: (k) => {
        map.delete(k);
      },
    };

    expect(tryParseFeedSortKey('subscribed')).toBe('subscribed');
    expect(tryParseFeedSortKey('invalid')).toBeNull();
    expect(loadSavedFeedSortKey(storage)).toBeNull();
    expect(resolveInitialFeedSortKey(null, storage)).toBe('consumed');
    expect(shouldEmitFeedSortQueryParam('consumed', storage)).toBe(false);

    // Persisting a non-default sort saves under FEED_SORT_STORAGE_KEY
    saveFeedSortKey('subscribed', storage);
    expect(map.get(FEED_SORT_STORAGE_KEY)).toBe('subscribed');
    expect(loadSavedFeedSortKey(storage)).toBe('subscribed');
    expect(resolveInitialFeedSortKey(null, storage)).toBe('subscribed');
    expect(resolveInitialFeedSortKey('bogus', storage)).toBe('subscribed');

    // Explicit URL query parameter takes precedence over saved localStorage preference
    expect(resolveInitialFeedSortKey('alphabetical', storage)).toBe('alphabetical');
    expect(resolveInitialFeedSortKey('consumed', storage)).toBe('consumed');
    // When explicit URL pins default 'consumed' against a conflicting saved sort, keep emitting ?sort=consumed
    expect(shouldEmitFeedSortQueryParam('consumed', storage)).toBe(true);
    expect(shouldEmitFeedSortQueryParam('subscribed', storage)).toBe(true);

    // Saving back to default clears storage so clean URLs omit ?sort=
    saveFeedSortKey('consumed', storage);
    expect(map.has(FEED_SORT_STORAGE_KEY)).toBe(false);
    expect(resolveInitialFeedSortKey(null, storage)).toBe('consumed');
    expect(shouldEmitFeedSortQueryParam('consumed', storage)).toBe(false);

    // Gracefully handles corrupt values or throwing storage (e.g. private browsing restrictions)
    map.set(FEED_SORT_STORAGE_KEY, 'not-a-sort');
    expect(loadSavedFeedSortKey(storage)).toBeNull();
    expect(resolveInitialFeedSortKey(null, storage)).toBe('consumed');

    const throwingStorage: Pick<Storage, 'getItem' | 'setItem' | 'removeItem'> = {
      getItem: () => {
        throw new Error('denied');
      },
      setItem: () => {
        throw new Error('denied');
      },
      removeItem: () => {
        throw new Error('denied');
      },
    };
    expect(() => saveFeedSortKey('updated', throwingStorage)).not.toThrow();
    expect(loadSavedFeedSortKey(throwingStorage)).toBeNull();
    expect(resolveInitialFeedSortKey(null, throwingStorage)).toBe('consumed');

    // Survives privacy-restricted browsers where accessing the global `localStorage` getter throws SecurityError
    const origDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
    Object.defineProperty(globalThis, 'localStorage', {
      configurable: true,
      get() {
        throw new DOMException('Access is denied for this document.', 'SecurityError');
      },
    });
    try {
      expect(() => loadSavedFeedSortKey()).not.toThrow();
      expect(loadSavedFeedSortKey()).toBeNull();
      expect(() => saveFeedSortKey('subscribed')).not.toThrow();
      expect(resolveInitialFeedSortKey(null)).toBe('consumed');
      expect(resolveInitialFeedSortKey('updated')).toBe('updated');
      expect(shouldEmitFeedSortQueryParam('consumed')).toBe(false);
    } finally {
      if (origDesc) {
        Object.defineProperty(globalThis, 'localStorage', origDesc);
      } else {
        delete (globalThis as Record<string, unknown>).localStorage;
      }
    }
  });

  it('classifies finished podcasts accurately and keeps active, finished, paused, and error buckets coherent', () => {
    const ongoingRss = makeFeed('rss-1', 'Systems Blog', {
      feed_type: 'rss',
      entry_count: 5,
      consumed_count: 5,
      unread_count: 0,
    });
    const emptyPod = makeFeed('pod-empty', 'Brand New Cast', {
      feed_type: 'podcast',
      entry_count: 0,
      consumed_count: 0,
      unread_count: 0,
    });
    const ongoingPod = makeFeed('pod-open', 'Weekly Dev Cast', {
      feed_type: 'podcast',
      entry_count: 4,
      consumed_count: 3,
      unread_count: 1,
    });
    const dismissedOnlyPod = makeFeed('pod-dismissed', 'Dismissed Cast', {
      feed_type: 'podcast',
      entry_count: 4,
      consumed_count: 3,
      unread_count: 0,
    });
    const finishedPod = makeFeed('pod-fin', 'Revolutions', {
      feed_type: 'podcast',
      entry_count: 10,
      consumed_count: 10,
      unread_count: 0,
    });
    const finishedFailingPod = makeFeed('pod-fin-err', 'Hardcore History', {
      feed_type: 'podcast',
      entry_count: 6,
      consumed_count: 6,
      unread_count: 0,
      last_error: 'HTTP 503',
    });
    const pausedFinishedPod = makeFeed('pod-paused', 'Paused Miniseries', {
      feed_type: 'podcast',
      is_active: false,
      entry_count: 8,
      consumed_count: 8,
      unread_count: 0,
    });

    expect(isFinishedPodcast(ongoingRss)).toBe(false);
    expect(isFinishedPodcast(emptyPod)).toBe(false);
    expect(isFinishedPodcast(ongoingPod)).toBe(false);
    expect(isFinishedPodcast(dismissedOnlyPod)).toBe(false);
    expect(isFinishedPodcast(finishedPod)).toBe(true);
    expect(isFinishedPodcast(finishedFailingPod)).toBe(true);
    expect(isFinishedPodcast(pausedFinishedPod)).toBe(true);

    expect(isActiveFinishedPodcast(finishedPod)).toBe(true);
    expect(isActiveFinishedPodcast(finishedFailingPod)).toBe(true);
    expect(isActiveFinishedPodcast(pausedFinishedPod)).toBe(false);

    const allFeeds = [
      ongoingRss,
      emptyPod,
      ongoingPod,
      dismissedOnlyPod,
      finishedPod,
      finishedFailingPod,
      pausedFinishedPod,
    ];

    expect(summarizeFeedCounts(allFeeds)).toEqual({
      finishedCount: 2,
      activeCount: 4,
      pausedCount: 1,
      errorCount: 1,
      visibleAllCount: 5,
    });

    expect(allFeeds.filter((f) => matchesFeedStatusFilter(f, 'all')).map((f) => f.id)).toEqual([
      'rss-1',
      'pod-empty',
      'pod-open',
      'pod-dismissed',
      'pod-paused',
    ]);
    expect(allFeeds.filter((f) => matchesFeedStatusFilter(f, 'active')).map((f) => f.id)).toEqual([
      'rss-1',
      'pod-empty',
      'pod-open',
      'pod-dismissed',
    ]);
    expect(allFeeds.filter((f) => matchesFeedStatusFilter(f, 'errors')).map((f) => f.id)).toEqual([
      'pod-fin-err',
    ]);
    expect(allFeeds.filter((f) => matchesFeedStatusFilter(f, 'paused')).map((f) => f.id)).toEqual([
      'pod-paused',
    ]);
    expect(allFeeds.filter((f) => matchesFeedStatusFilter(f, 'finished')).map((f) => f.id)).toEqual(
      ['pod-fin', 'pod-fin-err'],
    );

    expect(
      countHiddenFinishedPodcasts(allFeeds, {
        statusFilter: 'all',
        kindFilter: 'all',
        searchQuery: '',
        labelFn,
      }),
    ).toBe(2);
    expect(
      countHiddenFinishedPodcasts(allFeeds, {
        statusFilter: 'all',
        kindFilter: 'all',
        searchQuery: 'history',
        labelFn,
      }),
    ).toBe(1);
    expect(
      countHiddenFinishedPodcasts(allFeeds, {
        statusFilter: 'active',
        kindFilter: 'rss',
        searchQuery: '',
        labelFn,
      }),
    ).toBe(0);
    expect(
      countHiddenFinishedPodcasts(allFeeds, {
        statusFilter: 'errors',
        kindFilter: 'all',
        searchQuery: '',
        labelFn,
      }),
    ).toBe(0);
    expect(
      countHiddenFinishedPodcasts(allFeeds, {
        statusFilter: 'finished',
        kindFilter: 'all',
        searchQuery: '',
        labelFn,
      }),
    ).toBe(0);
  });

  it('resolves view-finished kind filter transitions and tailored empty-state messages accurately', () => {
    expect(resolveViewFinishedKindFilter('all')).toEqual({ kindFilter: 'all', resetKind: false });
    expect(resolveViewFinishedKindFilter('podcast')).toEqual({
      kindFilter: 'podcast',
      resetKind: false,
    });
    expect(resolveViewFinishedKindFilter('rss')).toEqual({ kindFilter: 'all', resetKind: true });
    expect(resolveViewFinishedKindFilter('youtube')).toEqual({
      kindFilter: 'all',
      resetKind: true,
    });
    expect(resolveViewFinishedKindFilter('arxiv')).toEqual({ kindFilter: 'all', resetKind: true });

    // Search scope differentiates 'all' (visible, includes paused) vs 'active' (excludes paused)
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'all',
        kindFilter: 'all',
        searchQuery: 'history',
        hiddenFinishedCount: 1,
        pausedCount: 1,
      }),
    ).toBe('No visible feeds matched “history”. 1 finished podcast matches.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'active',
        kindFilter: 'all',
        searchQuery: 'history',
        hiddenFinishedCount: 2,
        pausedCount: 1,
      }),
    ).toBe('No active feeds matched “history”. 2 finished podcasts match.');

    // Kind=podcast with hidden finished podcasts
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'all',
        kindFilter: 'podcast',
        searchQuery: '',
        hiddenFinishedCount: 1,
        pausedCount: 0,
      }),
    ).toBe('No ongoing podcasts. 1 finished podcast is hidden.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'all',
        kindFilter: 'podcast',
        searchQuery: '',
        hiddenFinishedCount: 3,
        pausedCount: 0,
      }),
    ).toBe('No ongoing podcasts. 3 finished podcasts are hidden.');

    // All subscribed feeds finished vs combined with paused feeds
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'all',
        kindFilter: 'all',
        searchQuery: '',
        hiddenFinishedCount: 1,
        pausedCount: 0,
      }),
    ).toBe('Your subscribed podcast is finished.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'all',
        kindFilter: 'all',
        searchQuery: '',
        hiddenFinishedCount: 2,
        pausedCount: 0,
      }),
    ).toBe('All 2 subscribed podcasts are finished.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'active',
        kindFilter: 'all',
        searchQuery: '',
        hiddenFinishedCount: 2,
        pausedCount: 1,
      }),
    ).toBe('No ongoing feeds. 2 finished podcasts are hidden.');

    // Empty Finished view: kind=podcast has no restricting filter -> "No finished podcasts yet."
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'finished',
        kindFilter: 'all',
        searchQuery: '',
        hiddenFinishedCount: 0,
        pausedCount: 0,
      }),
    ).toBe('No finished podcasts yet.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'finished',
        kindFilter: 'podcast',
        searchQuery: '',
        hiddenFinishedCount: 0,
        pausedCount: 0,
      }),
    ).toBe('No finished podcasts yet.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'finished',
        kindFilter: 'rss',
        searchQuery: '',
        hiddenFinishedCount: 0,
        pausedCount: 0,
      }),
    ).toBe('No finished podcasts match the current filters.');
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'finished',
        kindFilter: 'podcast',
        searchQuery: 'missing',
        hiddenFinishedCount: 0,
        pausedCount: 0,
      }),
    ).toBe('No finished podcasts match the current filters.');

    // Generic empty filter fallback
    expect(
      resolveFeedsEmptyMessage({
        statusFilter: 'paused',
        kindFilter: 'all',
        searchQuery: '',
        hiddenFinishedCount: 0,
        pausedCount: 0,
      }),
    ).toBe('No feeds match the current filters.');
  });
});
