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

export const FEED_SORT_OPTIONS: ReadonlyArray<{ key: FeedSortKey; label: string }> = [
  { key: 'consumed', label: 'Most consumed' },
  { key: 'entries', label: 'Most entries' },
  { key: 'updated', label: 'Recently updated' },
  { key: 'subscribed', label: 'Recently subscribed' },
  { key: 'alphabetical', label: 'Alphabetical (A–Z)' },
  { key: 'unread', label: 'New first' },
];

export function parseFeedSortKey(raw: string | null | undefined): FeedSortKey {
  switch (raw) {
    case 'consumed':
    case 'entries':
    case 'updated':
    case 'subscribed':
    case 'alphabetical':
    case 'unread':
      return raw;
    default:
      return DEFAULT_FEED_SORT;
  }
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
