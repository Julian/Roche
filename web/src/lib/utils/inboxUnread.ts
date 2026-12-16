import type { Feed, Item } from '../api/types';

export type QueueUnreadAction = 'finish' | 'dismiss' | 'restore';

export interface UnreadRemovalEffect {
  decrementGlobal: boolean;
  decrementFeedId: string | null;
}

/**
 * Whether a feed's new items contribute to the global Inbox unread count.
 */
export function shouldFeedCountTowardInbox(
  feed: Pick<Feed, 'show_in_inbox'> | null | undefined,
): boolean {
  return Boolean(feed?.show_in_inbox);
}

/**
 * Whether an item contributes to the global Inbox unread count.
 * Server computes `feed_show_in_inbox` as true iff the item belongs to at least one
 * feed with `show_in_inbox = true` (false for manual items and hidden-only feeds).
 */
export function shouldItemCountTowardInbox(
  item: Pick<Item, 'feed_id' | 'feed_show_in_inbox'> | null | undefined,
): boolean {
  return Boolean(item?.feed_id && item.feed_show_in_inbox);
}

/**
 * Whether an item is currently counted as unread in its feed's unread count
 * (requiring `inbox_state === 'unread'` and `!is_finished` so auto-queued or
 * non-inbox feed items with `inbox_state === 'none'` never skew unread counts).
 */
export function isUnreadFeedItem(
  item: Pick<Item, 'feed_id' | 'status' | 'inbox_state' | 'is_finished'> | null | undefined,
): boolean {
  return Boolean(
    item &&
      item.feed_id &&
      item.status === 'unread' &&
      item.inbox_state === 'unread' &&
      !item.is_finished,
  );
}

/**
 * Computes the optimistic global Inbox unread delta after backfilling older videos for a feed.
 */
export function computeBackfillUnreadDelta(
  feed: Pick<Feed, 'show_in_inbox'> | null | undefined,
  inserted: number,
): number {
  if (inserted <= 0 || !shouldFeedCountTowardInbox(feed)) {
    return 0;
  }
  return inserted;
}

/**
 * Computes optimistic unread count updates when an item is triaged out of New or In Progress.
 * Always decrements the owning feed's unread count for unread inbox feed items, while only
 * decrementing global Inbox unread counts if the item counts toward Inbox.
 */
export function computeUnreadRemovalEffect(
  item:
    | Pick<Item, 'feed_id' | 'status' | 'inbox_state' | 'is_finished' | 'feed_show_in_inbox'>
    | null
    | undefined,
): UnreadRemovalEffect {
  if (!item || !isUnreadFeedItem(item)) {
    return { decrementGlobal: false, decrementFeedId: null };
  }
  return {
    decrementGlobal: shouldItemCountTowardInbox(item),
    decrementFeedId: item.feed_id,
  };
}

/**
 * Computes the optimistic global Inbox unread delta for QueuePage In Progress triage actions.
 * Uses the pre-action item snapshot so non-inbox items (`inbox_state !== 'unread'`),
 * finished items, or hidden-feed items never skew the global Inbox unread count.
 */
export function computeQueueUnreadDelta(
  item:
    | Pick<Item, 'feed_id' | 'status' | 'inbox_state' | 'is_finished' | 'feed_show_in_inbox'>
    | null
    | undefined,
  action: QueueUnreadAction,
): number {
  if (!isUnreadFeedItem(item) || !shouldItemCountTowardInbox(item)) {
    return 0;
  }
  return action === 'restore' ? 1 : -1;
}

/**
 * Determines whether saving feed settings should trigger background refresh polling.
 * Changing only `show_in_inbox` must NOT trigger a feed refresh.
 */
export function shouldRefreshAfterFeedUpdate(
  prev: Pick<Feed, 'url' | 'include_shorts' | 'fetch_full_content'> &
    Partial<Pick<Feed, 'show_in_inbox'>>,
  updated: Pick<Feed, 'is_active' | 'url' | 'include_shorts' | 'fetch_full_content'> &
    Partial<Pick<Feed, 'show_in_inbox'>>,
): boolean {
  return Boolean(
    updated.is_active &&
      (prev.url !== updated.url ||
        (!prev.include_shorts && Boolean(updated.include_shorts)) ||
        (!prev.fetch_full_content && Boolean(updated.fetch_full_content))),
  );
}
