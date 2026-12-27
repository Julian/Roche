import type { Feed, WorkspaceSearchResults } from '../api/types';
import { feedAllItemsHref } from './entryDetail';
import { formatFeedStatsLabel } from './feedSort';
import { extractDisplayHost } from './format';

/** Counts total hits across all sections of a workspace search response. */
export function countWorkspaceSearchHits(results: WorkspaceSearchResults): number {
  return (
    results.feeds.length +
    results.catalog_entries.length +
    results.collections.length +
    results.want_entries.length +
    results.inbox_items.length +
    results.diary_logs.length
  );
}

/** Returns `true` when any section of a workspace search response was truncated at the per-group limit. */
export function hasMoreWorkspaceSearchHits(results: WorkspaceSearchResults): boolean {
  return (
    results.feeds_has_more ||
    results.catalog_entries_has_more ||
    results.collections_has_more ||
    results.want_entries_has_more ||
    results.inbox_items_has_more ||
    results.diary_logs_has_more
  );
}

/** Builds the inbox filter link for a subscribed feed (matching `FeedsPage.svelte`). */
export function feedInboxHref(feed: Pick<Feed, 'id' | 'unread_count'>): string {
  return feed.unread_count > 0
    ? `/?status=new&feed=${encodeURIComponent(feed.id)}`
    : feedAllItemsHref(feed.id);
}

/**
 * Formats a concise single-line metadata summary for a feed search result:
 * display host (`site_url` falling back to `url`), optional unread count, and
 * consumed/entry counts via `formatFeedStatsLabel`.
 */
export function formatSearchFeedMeta(
  feed: Pick<Feed, 'url' | 'site_url' | 'unread_count' | 'consumed_count' | 'entry_count'>,
): string | null {
  const parts: string[] = [];
  const host = extractDisplayHost(feed.site_url) ?? extractDisplayHost(feed.url);
  if (host) {
    parts.push(host);
  }
  if (feed.unread_count > 0) {
    parts.push(`${feed.unread_count.toLocaleString('en-US')} new`);
  }
  const stats = formatFeedStatsLabel(feed);
  if (stats) {
    parts.push(stats);
  }
  return parts.length > 0 ? parts.join(' · ') : null;
}
