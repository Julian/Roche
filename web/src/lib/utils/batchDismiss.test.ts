import { describe, expect, it } from 'vitest';
import {
  IN_PROGRESS_MIN_PROGRESS,
  MAX_BATCH_DISMISS_IDS,
  READER_AUTO_READ_THRESHOLD,
} from '../api/types';
import {
  BULK_DISMISS_CONFIRM_THRESHOLD,
  buildBatchDismissCommitPayload,
  buildBatchDismissConfirmOptions,
  buildBatchDismissPreviewPayload,
  canOfferBatchDismiss,
  formatBatchDismissedToast,
  formatBatchRestoredToast,
  formatEmptyBatchDismissToast,
  isBatchDismissEligibleItem,
  isItemInProgress,
} from './batchDismiss';

describe('batchDismiss helpers', () => {
  it('excludes in-progress, audio queue, non-inbox, manual, and finished/archived items from eligibility', () => {
    const queueIds = new Set(['ep-queued']);
    const base = {
      id: 'item-1',
      feed_id: 'feed-1',
      status: 'unread' as const,
      inbox_state: 'unread' as const,
      is_finished: false,
      read_progress: 0,
    };

    expect(isItemInProgress({ read_progress: 0 })).toBe(false);
    expect(isItemInProgress({ read_progress: IN_PROGRESS_MIN_PROGRESS - 0.001 })).toBe(false);
    expect(isItemInProgress({ read_progress: IN_PROGRESS_MIN_PROGRESS })).toBe(true);
    expect(isItemInProgress({ read_progress: 0.45 })).toBe(true);
    expect(isItemInProgress({ read_progress: READER_AUTO_READ_THRESHOLD })).toBe(false);

    expect(isBatchDismissEligibleItem(base, queueIds)).toBe(true);
    expect(isBatchDismissEligibleItem({ ...base, inbox_state: 'none' }, queueIds)).toBe(false);
    expect(isBatchDismissEligibleItem({ ...base, inbox_state: 'dismissed' }, queueIds)).toBe(false);
    expect(isBatchDismissEligibleItem({ ...base, read_progress: 0.25 }, queueIds)).toBe(false);
    expect(isBatchDismissEligibleItem({ ...base, id: 'ep-queued' }, queueIds)).toBe(false);
    expect(isBatchDismissEligibleItem({ ...base, feed_id: null }, queueIds)).toBe(false);
    expect(isBatchDismissEligibleItem({ ...base, status: 'archived' }, queueIds)).toBe(false);
    expect(isBatchDismissEligibleItem({ ...base, is_finished: true }, queueIds)).toBe(false);
  });

  it('hides batch dismiss in default Inbox when all unread items are in progress', () => {
    expect(
      canOfferBatchDismiss({
        statusParam: 'new',
        hasNarrowingFilters: false,
        feedParam: '',
        isDefaultView: true,
        shownNewCount: 0,
        activeFeedUnreadCount: 0,
        totalUnread: 3,
        visibleStreamCount: 0,
        hasMore: false,
      }),
    ).toBe(false);

    expect(
      canOfferBatchDismiss({
        statusParam: 'new',
        hasNarrowingFilters: false,
        feedParam: '',
        isDefaultView: true,
        shownNewCount: 2,
        activeFeedUnreadCount: 0,
        totalUnread: 3,
        visibleStreamCount: 2,
        hasMore: false,
      }),
    ).toBe(true);

    expect(
      canOfferBatchDismiss({
        statusParam: 'new',
        hasNarrowingFilters: true,
        feedParam: '',
        isDefaultView: false,
        shownNewCount: 0,
        activeFeedUnreadCount: 0,
        totalUnread: 5,
        visibleStreamCount: 2,
        hasMore: false,
      }),
    ).toBe(false);

    expect(
      canOfferBatchDismiss({
        statusParam: 'new',
        hasNarrowingFilters: false,
        feedParam: 'feed-1',
        isDefaultView: false,
        shownNewCount: 0,
        activeFeedUnreadCount: 0,
        totalUnread: 10,
        visibleStreamCount: 0,
        hasMore: false,
      }),
    ).toBe(false);

    expect(
      canOfferBatchDismiss({
        statusParam: 'dismissed',
        hasNarrowingFilters: false,
        feedParam: '',
        isDefaultView: false,
        shownNewCount: 4,
        activeFeedUnreadCount: 4,
        totalUnread: 4,
        visibleStreamCount: 4,
        hasMore: false,
      }),
    ).toBe(false);
  });

  it('builds exact preview payloads and pins preview archived_ids on commit without all_unread', () => {
    expect(buildBatchDismissPreviewPayload({ kind: 'inbox', olderThanDays: 7 })).toEqual({
      item_ids: [],
      feed_id: null,
      all_unread: true,
      older_than_days: 7,
      dry_run: true,
    });

    expect(
      buildBatchDismissCommitPayload({ kind: 'inbox', olderThanDays: 7 }, ['id-1', 'id-2']),
    ).toEqual({
      item_ids: ['id-1', 'id-2'],
      feed_id: null,
      all_unread: false,
      older_than_days: 7,
      dry_run: false,
    });

    expect(
      buildBatchDismissPreviewPayload({
        kind: 'feed',
        feedId: 'f1',
        feedLabel: 'Essays',
        olderThanDays: null,
      }),
    ).toEqual({
      item_ids: [],
      feed_id: 'f1',
      all_unread: false,
      older_than_days: null,
      dry_run: true,
    });

    expect(
      buildBatchDismissCommitPayload(
        { kind: 'feed', feedId: 'f1', feedLabel: 'Essays', olderThanDays: 30 },
        ['id-3'],
      ),
    ).toEqual({
      item_ids: ['id-3'],
      feed_id: 'f1',
      all_unread: false,
      older_than_days: 30,
      dry_run: false,
    });

    expect(buildBatchDismissPreviewPayload({ kind: 'shown', itemIds: ['a', 'b'] })).toEqual({
      item_ids: ['a', 'b'],
      feed_id: null,
      all_unread: false,
      older_than_days: null,
      dry_run: true,
    });

    expect(buildBatchDismissCommitPayload({ kind: 'shown', itemIds: ['a', 'b'] }, ['a'])).toEqual({
      item_ids: ['a'],
      feed_id: null,
      all_unread: false,
      older_than_days: null,
      dry_run: false,
    });
  });

  it('formats empty preview toasts accurately based on protected count and age cutoff', () => {
    expect(
      formatEmptyBatchDismissToast(
        { kind: 'inbox', olderThanDays: null },
        { protected_count: 2 },
      ),
    ).toBe('No eligible items to dismiss (2 in-progress or Up Next kept)');

    expect(
      formatEmptyBatchDismissToast(
        { kind: 'inbox', olderThanDays: 30 },
        { protected_count: 0 },
      ),
    ).toBe('No new items older than 30 days');

    expect(
      formatEmptyBatchDismissToast({ kind: 'shown', itemIds: [] }, { protected_count: 0 }),
    ).toBe('No eligible new items to dismiss');
  });

  it('builds honest confirmation copy for singular, bulk (>50), and capped (remaining_count > 0) batches', () => {
    const singularInbox = buildBatchDismissConfirmOptions(
      { kind: 'inbox', olderThanDays: null },
      { archived_count: 1, protected_count: 0, remaining_count: 0 },
    );
    expect(singularInbox.title).toBe('Dismiss 1 New Item');
    expect(singularInbox.confirmLabel).toBe('Dismiss 1 Item');
    expect(singularInbox.message).toBe(
      'Dismiss 1 new item in Inbox? In-progress items and Audio Up Next episodes are kept.',
    );
    expect(singularInbox.message).not.toContain('Dismiss all 1');
    expect(singularInbox.requireTypedText).toBeUndefined();

    const singularFeed = buildBatchDismissConfirmOptions(
      { kind: 'feed', feedId: 'f1', feedLabel: 'Essays', olderThanDays: null },
      { archived_count: 1, protected_count: 1, remaining_count: 0 },
    );
    expect(singularFeed.message).toBe(
      'Dismiss 1 new item in Essays? 1 in-progress or Up Next item will be kept.',
    );

    const atThreshold = buildBatchDismissConfirmOptions(
      { kind: 'inbox', olderThanDays: null },
      { archived_count: BULK_DISMISS_CONFIRM_THRESHOLD, protected_count: 0, remaining_count: 0 },
    );
    expect(atThreshold.destructive).toBe(true);
    expect(atThreshold.confirmLabel).toBe('Dismiss 50 Items');
    expect(atThreshold.requireTypedText).toBeUndefined();
    expect(atThreshold.message).toContain('Dismiss all 50 new items in Inbox?');

    const aboveThreshold = buildBatchDismissConfirmOptions(
      { kind: 'feed', feedId: 'f1', feedLabel: 'Essays', olderThanDays: 7 },
      {
        archived_count: BULK_DISMISS_CONFIRM_THRESHOLD + 1,
        protected_count: 2,
        remaining_count: 0,
      },
    );
    expect(aboveThreshold.title).toBe('Dismiss 51 New Items');
    expect(aboveThreshold.confirmLabel).toBe('Dismiss 51 Items');
    expect(aboveThreshold.requireTypedText).toBe('51');
    expect(aboveThreshold.requireTypedLabel).toBe('Type 51 to confirm');
    expect(aboveThreshold.requireTypedInputMode).toBe('numeric');
    expect(aboveThreshold.message).toContain('older than 7 days in Essays');
    expect(aboveThreshold.message).toContain('2 in-progress or Up Next items will be kept.');

    const capped = buildBatchDismissConfirmOptions(
      { kind: 'inbox', olderThanDays: null },
      { archived_count: MAX_BATCH_DISMISS_IDS, protected_count: 12, remaining_count: 2500 },
    );
    expect(capped.title).toBe('Dismiss 5,000 New Items');
    expect(capped.confirmLabel).toBe('Dismiss 5,000 Items');
    expect(capped.requireTypedText).toBe('5000');
    expect(capped.requireTypedLabel).toBe('Type 5,000 to confirm');
    expect(capped.message).toContain('Dismiss oldest 5,000 of 7,500 new items in Inbox?');
    expect(capped.message).toContain('Up to 5,000 items are dismissed per batch.');
    expect(capped.message).toContain('12 in-progress or Up Next items will be kept.');
    expect(capped.message).not.toContain('Dismiss all');
  });

  it('formats singular, plural, remaining, thousands, and zero dismiss/restore toasts', () => {
    expect(formatBatchDismissedToast(1)).toBe('Dismissed 1 item');
    expect(formatBatchDismissedToast(4)).toBe('Dismissed 4 items');
    expect(formatBatchDismissedToast(1250)).toBe('Dismissed 1,250 items');
    expect(formatBatchDismissedToast(5000, 2500)).toBe('Dismissed 5,000 items (2,500 remaining)');

    expect(formatBatchRestoredToast(0)).toBe('No dismissed items to restore');
    expect(formatBatchRestoredToast(1)).toBe('Restored 1 item');
    expect(formatBatchRestoredToast(4)).toBe('Restored 4 items');
    expect(formatBatchRestoredToast(1250)).toBe('Restored 1,250 items');
  });
});
