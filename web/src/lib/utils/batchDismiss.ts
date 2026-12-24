import {
  IN_PROGRESS_MIN_PROGRESS,
  MAX_BATCH_DISMISS_IDS,
  READER_AUTO_READ_THRESHOLD,
  type ArchiveBatchRequest,
  type ArchiveBatchResponse,
  type Item,
} from '../api/types';
import type { ConfirmOptions } from '../stores/confirm.svelte';
import { isUnreadFeedItem } from './inboxUnread';

export const BULK_DISMISS_CONFIRM_THRESHOLD = 50;
export const BATCH_DISMISS_UNDO_DURATION_MS = 15_000;

export type BatchDismissScope =
  | { kind: 'shown'; itemIds: string[] }
  | { kind: 'feed'; feedId: string; feedLabel: string; olderThanDays: number | null }
  | { kind: 'inbox'; olderThanDays: number | null };

function formatCount(count: number): string {
  return count.toLocaleString('en-US');
}

export function isItemInProgress(item: Pick<Item, 'read_progress'>): boolean {
  const progress = item.read_progress ?? 0;
  return progress >= IN_PROGRESS_MIN_PROGRESS && progress < READER_AUTO_READ_THRESHOLD;
}

export function isBatchDismissEligibleItem(
  item: Pick<Item, 'id' | 'feed_id' | 'status' | 'inbox_state' | 'is_finished' | 'read_progress'>,
  audioQueueIds: ReadonlySet<string>,
): boolean {
  return isUnreadFeedItem(item) && !isItemInProgress(item) && !audioQueueIds.has(item.id);
}

export function canOfferBatchDismiss(opts: {
  statusParam: string;
  hasNarrowingFilters: boolean;
  feedParam: string;
  isDefaultView: boolean;
  shownNewCount: number;
  activeFeedUnreadCount: number;
  totalUnread: number;
  visibleStreamCount: number;
  hasMore: boolean;
}): boolean {
  if (opts.statusParam !== 'new') return false;
  if (opts.hasNarrowingFilters) {
    return opts.shownNewCount > 0;
  }
  if (opts.feedParam) {
    return opts.shownNewCount > 0 || opts.activeFeedUnreadCount > 0;
  }
  if (opts.isDefaultView && opts.visibleStreamCount === 0 && !opts.hasMore) {
    return false;
  }
  return opts.totalUnread > 0 || opts.shownNewCount > 0;
}

export function buildBatchDismissPreviewPayload(scope: BatchDismissScope): ArchiveBatchRequest {
  if (scope.kind === 'shown') {
    return {
      item_ids: scope.itemIds,
      feed_id: null,
      all_unread: false,
      older_than_days: null,
      dry_run: true,
    };
  }
  if (scope.kind === 'feed') {
    return {
      item_ids: [],
      feed_id: scope.feedId,
      all_unread: false,
      older_than_days: scope.olderThanDays,
      dry_run: true,
    };
  }
  return {
    item_ids: [],
    feed_id: null,
    all_unread: true,
    older_than_days: scope.olderThanDays,
    dry_run: true,
  };
}

/**
 * Pins the exact deterministic candidate IDs returned by the `dry_run: true` preview so newly
 * arrived items during confirmation can never be dismissed unexpectedly or bypass the >50 guard.
 */
export function buildBatchDismissCommitPayload(
  scope: BatchDismissScope,
  previewIds: readonly string[],
): ArchiveBatchRequest {
  return {
    item_ids: [...previewIds],
    feed_id: scope.kind === 'feed' ? scope.feedId : null,
    all_unread: false,
    older_than_days: scope.kind === 'shown' ? null : scope.olderThanDays,
    dry_run: false,
  };
}

export function formatEmptyBatchDismissToast(
  scope: BatchDismissScope,
  preview: Pick<ArchiveBatchResponse, 'protected_count'>,
): string {
  if (preview.protected_count > 0) {
    return `No eligible items to dismiss (${formatCount(preview.protected_count)} in-progress or Up Next kept)`;
  }
  const olderThanDays = scope.kind === 'shown' ? null : scope.olderThanDays;
  if (olderThanDays) {
    return `No new items older than ${olderThanDays} days`;
  }
  return 'No eligible new items to dismiss';
}

export function buildBatchDismissConfirmOptions(
  scope: BatchDismissScope,
  preview: Pick<ArchiveBatchResponse, 'archived_count' | 'protected_count' | 'remaining_count'>,
): Omit<ConfirmOptions, 'triggerEl' | 'fallbackFocusEl'> {
  const count = preview.archived_count;
  const remaining = Math.max(0, preview.remaining_count ?? 0);
  const hasRemaining = remaining > 0;
  const totalEligible = count + remaining;
  const countText = formatCount(count);
  const itemWord = count === 1 ? 'item' : 'items';
  const title = count === 1 ? 'Dismiss 1 New Item' : `Dismiss ${countText} New Items`;
  const confirmLabel = count === 1 ? 'Dismiss 1 Item' : `Dismiss ${countText} Items`;

  let scopeClause: string;
  if (scope.kind === 'shown') {
    scopeClause = `Dismiss ${countText} shown new ${itemWord}`;
  } else {
    const location = scope.kind === 'feed' ? scope.feedLabel : 'Inbox';
    if (hasRemaining) {
      scopeClause = scope.olderThanDays
        ? `Dismiss oldest ${countText} of ${formatCount(totalEligible)} new items older than ${scope.olderThanDays} days in ${location}`
        : `Dismiss oldest ${countText} of ${formatCount(totalEligible)} new items in ${location}`;
    } else if (scope.olderThanDays) {
      scopeClause = `Dismiss ${countText} new ${itemWord} older than ${scope.olderThanDays} days in ${location}`;
    } else if (count === 1) {
      scopeClause = `Dismiss 1 new item in ${location}`;
    } else {
      scopeClause = `Dismiss all ${countText} new items in ${location}`;
    }
  }

  const capNote = hasRemaining
    ? ` Up to ${formatCount(MAX_BATCH_DISMISS_IDS)} items are dismissed per batch.`
    : '';

  const protectionNote =
    preview.protected_count > 0
      ? ` ${formatCount(preview.protected_count)} in-progress or Up Next ${preview.protected_count === 1 ? 'item' : 'items'} will be kept.`
      : ' In-progress items and Audio Up Next episodes are kept.';

  const base: Omit<ConfirmOptions, 'triggerEl' | 'fallbackFocusEl'> = {
    title,
    message: `${scopeClause}?${capNote}${protectionNote}`,
    confirmLabel,
    destructive: true,
  };

  if (count > BULK_DISMISS_CONFIRM_THRESHOLD) {
    return {
      ...base,
      requireTypedText: String(count),
      requireTypedLabel: `Type ${countText} to confirm`,
      requireTypedInputMode: 'numeric',
    };
  }

  return base;
}

export function formatBatchDismissedToast(count: number, remainingCount = 0): string {
  const base = `Dismissed ${formatCount(count)} item${count === 1 ? '' : 's'}`;
  return remainingCount > 0 ? `${base} (${formatCount(remainingCount)} remaining)` : base;
}

export function formatBatchRestoredToast(count: number): string {
  if (count <= 0) {
    return 'No dismissed items to restore';
  }
  return `Restored ${formatCount(count)} item${count === 1 ? '' : 's'}`;
}
