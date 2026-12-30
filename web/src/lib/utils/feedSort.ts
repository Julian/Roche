import type { Feed } from '../api/types';
import { compareTitlesIgnoringArticles } from './sort';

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

export function parseFeedSortKey(raw: string | null | undefined): FeedSortKey {
  return tryParseFeedSortKey(raw) ?? DEFAULT_FEED_SORT;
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

function compareTimestampsDesc(
  a: string | null | undefined,
  b: string | null | undefined,
): number {
  const msA = parseTimestampMs(a);
  const msB = parseTimestampMs(b);
  if (msA === null && msB === null) return 0;
  if (msA === null) return 1;
  if (msB === null) return -1;
  return msB - msA;
}

function compareLabelsAsc(
  a: Feed,
  b: Feed,
  labelFn: (feed: Feed) => string,
): number {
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
      return (
        compareTimestampsDesc(a.created_at, b.created_at) ||
        compareLabelsAsc(a, b, labelFn)
      );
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
  return [...feeds].sort((a, b) => {
    const activeRankA = a.is_active ? 0 : 1;
    const activeRankB = b.is_active ? 0 : 1;
    if (activeRankA !== activeRankB) return activeRankA - activeRankB;
    return compareWithinActiveGroup(a, b, sortKey, labelFn);
  });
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
