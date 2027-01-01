import type { Feed } from '../api/types';
import type { FeedKindFilter, FeedStatusFilter } from './feedSubscribe';
import { compareTitlesIgnoringArticles } from './sort';
import { matchesFeedFilter } from './textSearch';

export type FeedSortKey =
  | 'consumed'
  | 'entries'
  | 'updated'
  | 'subscribed'
  | 'alphabetical'
  | 'unread';

export const DEFAULT_FEED_SORT: FeedSortKey = 'consumed';
export const FEED_SORT_STORAGE_KEY = 'roche_feeds_sort_v1';

export const FEED_SORT_OPTIONS: ReadonlyArray<{ key: FeedSortKey; label: string }> = [
  { key: 'consumed', label: 'Most consumed' },
  { key: 'entries', label: 'Most entries' },
  { key: 'updated', label: 'Recently updated' },
  { key: 'subscribed', label: 'Recently subscribed' },
  { key: 'alphabetical', label: 'Alphabetical (A–Z)' },
  { key: 'unread', label: 'New first' },
];

export function tryParseFeedSortKey(raw: string | null | undefined): FeedSortKey | null {
  switch (raw) {
    case 'consumed':
    case 'entries':
    case 'updated':
    case 'subscribed':
    case 'alphabetical':
    case 'unread':
      return raw;
    default:
      return null;
  }
}

function defaultStorage(): Storage | null {
  try {
    return typeof localStorage !== 'undefined' ? localStorage : null;
  } catch {
    return null;
  }
}

export function loadSavedFeedSortKey(
  storage: Pick<Storage, 'getItem'> | null = defaultStorage(),
): FeedSortKey | null {
  if (!storage) return null;
  try {
    return tryParseFeedSortKey(storage.getItem(FEED_SORT_STORAGE_KEY));
  } catch {
    return null;
  }
}

export function saveFeedSortKey(
  key: FeedSortKey,
  storage: Pick<Storage, 'setItem' | 'removeItem'> | null = defaultStorage(),
): void {
  if (!storage) return;
  try {
    if (key === DEFAULT_FEED_SORT) {
      storage.removeItem(FEED_SORT_STORAGE_KEY);
    } else {
      storage.setItem(FEED_SORT_STORAGE_KEY, key);
    }
  } catch {
    // Ignore storage quota / privacy mode errors
  }
}

/**
 * Resolves the active feed sort order with explicit `?sort=...` URL parameter taking
 * precedence over the persisted `localStorage` preference, falling back to `DEFAULT_FEED_SORT`.
 */
export function resolveInitialFeedSortKey(
  urlSortParam: string | null | undefined,
  storage?: Pick<Storage, 'getItem'> | null,
): FeedSortKey {
  return tryParseFeedSortKey(urlSortParam) ?? loadSavedFeedSortKey(storage) ?? DEFAULT_FEED_SORT;
}

/**
 * Returns `true` when `?sort=...` should be written to the URL: whenever `sortKey` differs
 * from `DEFAULT_FEED_SORT` or explicitly overrides a conflicting `localStorage` preference.
 */
export function shouldEmitFeedSortQueryParam(
  sortKey: FeedSortKey,
  storage?: Pick<Storage, 'getItem'> | null,
): boolean {
  if (sortKey !== DEFAULT_FEED_SORT) return true;
  const saved = loadSavedFeedSortKey(storage);
  return saved !== null && saved !== sortKey;
}

function parseTimestampMs(raw: string | null | undefined): number | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const ms = Date.parse(trimmed);
  return Number.isFinite(ms) ? ms : null;
}

function compareTimestampsDesc(a: string | null | undefined, b: string | null | undefined): number {
  const msA = parseTimestampMs(a);
  const msB = parseTimestampMs(b);
  if (msA === null && msB === null) return 0;
  if (msA === null) return 1;
  if (msB === null) return -1;
  return msB - msA;
}

function compareLabelsAsc(a: Feed, b: Feed, labelFn: (feed: Feed) => string): number {
  const labelA = labelFn(a);
  const labelB = labelFn(b);
  return compareTitlesIgnoringArticles(labelA, labelB) || a.id.localeCompare(b.id);
}

function compareWithinActiveGroup(
  a: Feed,
  b: Feed,
  sortKey: FeedSortKey,
  labelFn: (feed: Feed) => string,
): number {
  switch (sortKey) {
    case 'consumed':
      return (
        b.consumed_count - a.consumed_count ||
        b.entry_count - a.entry_count ||
        compareLabelsAsc(a, b, labelFn)
      );
    case 'entries':
      return (
        b.entry_count - a.entry_count ||
        b.consumed_count - a.consumed_count ||
        compareLabelsAsc(a, b, labelFn)
      );
    case 'updated':
      return (
        compareTimestampsDesc(a.latest_entry_at, b.latest_entry_at) ||
        compareTimestampsDesc(a.last_polled, b.last_polled) ||
        compareLabelsAsc(a, b, labelFn)
      );
    case 'subscribed':
      return compareTimestampsDesc(a.created_at, b.created_at) || compareLabelsAsc(a, b, labelFn);
    case 'alphabetical':
      return compareLabelsAsc(a, b, labelFn);
    case 'unread':
      return (
        b.unread_count - a.unread_count ||
        b.consumed_count - a.consumed_count ||
        compareLabelsAsc(a, b, labelFn)
      );
  }
}

/**
 * Sorts feeds while keeping active feeds above paused feeds, applying `sortKey`
 * within each group without mutating the input array.
 */
export function sortFeeds(
  feeds: readonly Feed[],
  sortKey: FeedSortKey,
  labelFn: (feed: Feed) => string,
): Feed[] {
  return feeds.toSorted((a, b) => {
    const activeRankA = a.is_active ? 0 : 1;
    const activeRankB = b.is_active ? 0 : 1;
    if (activeRankA !== activeRankB) return activeRankA - activeRankB;
    return compareWithinActiveGroup(a, b, sortKey, labelFn);
  });
}

/**
 * Returns `true` for a podcast feed with at least one episode where every episode has been
 * played (`consumed_count >= entry_count`) and none remain unread.
 */
export function isFinishedPodcast(
  feed: Pick<Feed, 'feed_type' | 'entry_count' | 'consumed_count' | 'unread_count'>,
): boolean {
  return (
    feed.feed_type === 'podcast' &&
    feed.entry_count > 0 &&
    feed.consumed_count >= feed.entry_count &&
    feed.unread_count === 0
  );
}

/**
 * Returns `true` for an active (non-paused) finished podcast feed.
 * Paused feeds belong exclusively to the Paused bucket and are never double-counted as Finished.
 */
export function isActiveFinishedPodcast(
  feed: Pick<Feed, 'feed_type' | 'is_active' | 'entry_count' | 'consumed_count' | 'unread_count'>,
): boolean {
  return feed.is_active && isFinishedPodcast(feed);
}

export interface FeedStatusCounts {
  finishedCount: number;
  activeCount: number;
  pausedCount: number;
  errorCount: number;
  visibleAllCount: number;
}

/**
 * Summarizes disjoint feed status counts for the Feeds directory:
 * - `activeCount`: active feeds that are not finished podcasts
 * - `finishedCount`: active finished podcasts (hidden from default All/Active views)
 * - `pausedCount`: inactive feeds (never double-counted as finished)
 * - `errorCount`: active feeds with a poll error (includes failing finished podcasts)
 * - `visibleAllCount`: `activeCount + pausedCount` (matches the default `'all'` filter)
 */
export function summarizeFeedCounts(
  feeds: readonly Pick<
    Feed,
    'feed_type' | 'is_active' | 'last_error' | 'entry_count' | 'consumed_count' | 'unread_count'
  >[],
): FeedStatusCounts {
  let finishedCount = 0;
  let activeCount = 0;
  let pausedCount = 0;
  let errorCount = 0;
  for (const feed of feeds) {
    if (!feed.is_active) {
      pausedCount += 1;
      continue;
    }
    if (feed.last_error) {
      errorCount += 1;
    }
    if (isFinishedPodcast(feed)) {
      finishedCount += 1;
    } else {
      activeCount += 1;
    }
  }
  return {
    finishedCount,
    activeCount,
    pausedCount,
    errorCount,
    visibleAllCount: activeCount + pausedCount,
  };
}

export function matchesFeedStatusFilter(
  feed: Pick<
    Feed,
    'feed_type' | 'is_active' | 'last_error' | 'entry_count' | 'consumed_count' | 'unread_count'
  >,
  statusFilter: FeedStatusFilter,
): boolean {
  switch (statusFilter) {
    case 'all':
      return !isActiveFinishedPodcast(feed);
    case 'active':
      return feed.is_active && !isFinishedPodcast(feed);
    case 'errors':
      return feed.is_active && Boolean(feed.last_error);
    case 'paused':
      return !feed.is_active;
    case 'finished':
      return isActiveFinishedPodcast(feed);
  }
}

export function countHiddenFinishedPodcasts(
  feeds: readonly Feed[],
  opts: {
    statusFilter: FeedStatusFilter;
    kindFilter: FeedKindFilter;
    searchQuery: string;
    labelFn: (feed: Feed) => string;
  },
): number {
  if (opts.statusFilter !== 'all' && opts.statusFilter !== 'active') return 0;
  let count = 0;
  for (const feed of feeds) {
    if (!isActiveFinishedPodcast(feed)) continue;
    if (opts.kindFilter !== 'all' && feed.feed_type !== opts.kindFilter) continue;
    if (!matchesFeedFilter(feed, opts.searchQuery, opts.labelFn(feed))) continue;
    count += 1;
  }
  return count;
}

/**
 * Resolves the `kindFilter` when switching into the `'finished'` status view:
 * preserves `'all'` and `'podcast'`, while resetting incompatible non-podcast kinds
 * (`'rss'`, `'youtube'`, `'arxiv'`) back to `'all'` so finished podcasts are visible.
 */
export function resolveViewFinishedKindFilter(kindFilter: FeedKindFilter): {
  kindFilter: FeedKindFilter;
  resetKind: boolean;
} {
  const resetKind = kindFilter !== 'all' && kindFilter !== 'podcast';
  return {
    kindFilter: resetKind ? 'all' : kindFilter,
    resetKind,
  };
}

function formatHiddenFinishedCount(count: number): string {
  return count === 1 ? '1 finished podcast is hidden.' : `${count} finished podcasts are hidden.`;
}

export function resolveFeedsEmptyMessage(opts: {
  statusFilter: FeedStatusFilter;
  kindFilter: FeedKindFilter;
  searchQuery: string;
  hiddenFinishedCount: number;
  pausedCount: number;
}): string {
  const trimmedQuery = opts.searchQuery.trim();
  if (opts.hiddenFinishedCount > 0) {
    if (trimmedQuery) {
      const scope = opts.statusFilter === 'all' ? 'visible' : 'active';
      const verb = opts.hiddenFinishedCount === 1 ? 'podcast matches' : 'podcasts match';
      return `No ${scope} feeds matched “${trimmedQuery}”. ${opts.hiddenFinishedCount} finished ${verb}.`;
    }
    if (opts.kindFilter === 'podcast') {
      return `No ongoing podcasts. ${formatHiddenFinishedCount(opts.hiddenFinishedCount)}`;
    }
    if (opts.statusFilter === 'all' && opts.pausedCount === 0) {
      return opts.hiddenFinishedCount === 1
        ? 'Your subscribed podcast is finished.'
        : `All ${opts.hiddenFinishedCount} subscribed podcasts are finished.`;
    }
    return `No ongoing feeds. ${formatHiddenFinishedCount(opts.hiddenFinishedCount)}`;
  }
  if (opts.statusFilter === 'finished') {
    const hasRestrictingFilter =
      (opts.kindFilter !== 'all' && opts.kindFilter !== 'podcast') || trimmedQuery.length > 0;
    return hasRestrictingFilter
      ? 'No finished podcasts match the current filters.'
      : 'No finished podcasts yet.';
  }
  return 'No feeds match the current filters.';
}

/**
 * Formats concise consumed/entry counts for feed metadata lines (null when both are 0).
 */
export function formatFeedStatsLabel(
  feed: Pick<Feed, 'consumed_count' | 'entry_count'>,
): string | null {
  const parts: string[] = [];
  if (feed.consumed_count > 0) {
    parts.push(`${feed.consumed_count.toLocaleString('en-US')} consumed`);
  }
  if (feed.entry_count > 0) {
    const noun = feed.entry_count === 1 ? 'entry' : 'entries';
    parts.push(`${feed.entry_count.toLocaleString('en-US')} ${noun}`);
  }
  return parts.length > 0 ? parts.join(' · ') : null;
}
