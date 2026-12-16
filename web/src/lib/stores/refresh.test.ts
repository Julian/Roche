import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import type { SyncStatus } from '../api/types';
import { refresh } from './refresh.svelte';

function makeSyncStatus(
  unreadCount: number,
  overrides: Partial<SyncStatus> = {},
): SyncStatus {
  return {
    status: 'ok',
    feeds_count: 2,
    unread_items_count: unreadCount,
    archived_items_count: 5,
    is_refreshing: false,
    active_refresh_count: 0,
    timestamp: '2026-05-01T00:00:00Z',
    ...overrides,
  };
}

describe('refresh store', () => {
  afterEach(() => {
    refresh.reset();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('increments dataRevision monotonically on each invalidateData call', () => {
    const startRev = refresh.dataRevision;

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 1);

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 2);

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 3);
  });

  it('exposes dataRevision as the single invalidation API without imperative listener hooks', () => {
    expect('onDataInvalidated' in refresh).toBe(false);
  });

  it('syncs unread count from /api/v1/sync/status and ignores stale out-of-order responses', async () => {
    let resolveFirst: ((status: SyncStatus) => void) | null = null;
    const getSpy = vi
      .spyOn(api, 'get')
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolveFirst = resolve;
          }),
      )
      .mockResolvedValueOnce(makeSyncStatus(12));

    const first = refresh.syncUnread();
    const second = refresh.syncUnread();

    await expect(second).resolves.toBe(12);
    expect(refresh.unreadCount).toBe(12);

    // Late first response must not overwrite the newer count
    resolveFirst!(makeSyncStatus(4));
    await expect(first).resolves.toBeNull();
    expect(refresh.unreadCount).toBe(12);
    expect(getSpy).toHaveBeenCalledWith('/api/v1/sync/status');
  });

  it('ignores stale syncUnread response if adjustUnread occurs mid-flight and returns null on error', async () => {
    let resolvePending: ((status: SyncStatus) => void) | null = null;
    const getSpy = vi
      .spyOn(api, 'get')
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolvePending = resolve;
          }),
      )
      .mockRejectedValueOnce(new ApiError({ status: 503, message: 'Unavailable' }));

    refresh.setUnread(10);
    const pending = refresh.syncUnread();
    refresh.adjustUnread(-1);
    expect(refresh.unreadCount).toBe(9);

    resolvePending!(makeSyncStatus(10));
    await expect(pending).resolves.toBeNull();
    expect(refresh.unreadCount).toBe(9);

    await expect(refresh.syncUnread()).resolves.toBeNull();
    expect(refresh.unreadCount).toBe(9);
    expect(getSpy).toHaveBeenCalledTimes(2);
  });

  it('prevents stale pollOnce from clobbering or invalidating a newer syncUnread in either resolution order', async () => {
    vi.useFakeTimers();

    // Case 1: pollOnce starts first, syncUnread starts second, pollOnce resolves BEFORE syncUnread
    let resolvePoll1: ((status: SyncStatus) => void) | null = null;
    let resolveSync1: ((status: SyncStatus) => void) | null = null;
    vi.spyOn(api, 'get')
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolvePoll1 = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolveSync1 = resolve;
          }),
      );

    refresh.setUnread(5);
    refresh.startPolling(5);
    vi.advanceTimersByTime(1_200);
    expect(resolvePoll1).not.toBeNull();

    const syncPromise1 = refresh.syncUnread();
    expect(resolveSync1).not.toBeNull();

    // Stale poll resolves first: must NOT overwrite unreadCount and must NOT invalidate syncPromise1
    resolvePoll1!(makeSyncStatus(5, { is_refreshing: true, active_refresh_count: 1 }));
    await Promise.resolve();
    expect(refresh.unreadCount).toBe(5);

    // Newer syncUnread resolves next: must apply cleanly
    resolveSync1!(makeSyncStatus(14));
    await expect(syncPromise1).resolves.toBe(14);
    expect(refresh.unreadCount).toBe(14);

    // Case 2: next pollOnce starts first, syncUnread starts second and resolves first, stale pollOnce resolves AFTER
    let resolvePoll2: ((status: SyncStatus) => void) | null = null;
    let resolveSync2: ((status: SyncStatus) => void) | null = null;
    vi.spyOn(api, 'get')
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolvePoll2 = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolveSync2 = resolve;
          }),
      );

    vi.advanceTimersByTime(1_500);
    expect(resolvePoll2).not.toBeNull();

    const syncPromise2 = refresh.syncUnread();
    expect(resolveSync2).not.toBeNull();

    resolveSync2!(makeSyncStatus(3));
    await expect(syncPromise2).resolves.toBe(3);
    expect(refresh.unreadCount).toBe(3);

    // Stale pollOnce resolves later with old count 14: must NOT clobber 3
    resolvePoll2!(makeSyncStatus(14, { is_refreshing: false, active_refresh_count: 0 }));
    await Promise.resolve();
    expect(refresh.unreadCount).toBe(3);
    expect(refresh.isRefreshing).toBe(false);
  });

  it('prevents stale pollOnce from overwriting an optimistic adjustUnread during polling', async () => {
    vi.useFakeTimers();

    let resolvePoll: ((status: SyncStatus) => void) | null = null;
    vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<SyncStatus>((resolve) => {
          resolvePoll = resolve;
        }),
    );

    refresh.setUnread(10);
    refresh.startPolling(10);
    vi.advanceTimersByTime(1_200);
    expect(resolvePoll).not.toBeNull();

    refresh.adjustUnread(-1);
    expect(refresh.unreadCount).toBe(9);

    resolvePoll!(makeSyncStatus(10, { is_refreshing: false, active_refresh_count: 0 }));
    await Promise.resolve();

    expect(refresh.unreadCount).toBe(9);
    expect(refresh.isRefreshing).toBe(false);
  });

  it('re-anchors refresh baseline when syncUnread runs during active refresh so completion delta stays accurate', async () => {
    vi.useFakeTimers();

    let resolveSync: ((status: SyncStatus) => void) | null = null;
    let resolvePoll: ((status: SyncStatus) => void) | null = null;
    vi.spyOn(api, 'get')
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolveSync = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolvePoll = resolve;
          }),
      );

    const completeListener = vi.fn();
    const unsub = refresh.onRefreshComplete(completeListener);
    try {
      refresh.setUnread(5);
      refresh.startPolling(5);

      // User unhides a feed with 10 existing unread items while refresh is running
      const syncPromise = refresh.syncUnread();
      resolveSync!(makeSyncStatus(15));
      await expect(syncPromise).resolves.toBe(15);
      expect(refresh.unreadCount).toBe(15);

      // Refresh completes with 2 genuinely new items (15 -> 17); delta must be 2, not 12
      vi.advanceTimersByTime(1_200);
      resolvePoll!(makeSyncStatus(17, { is_refreshing: false, active_refresh_count: 0 }));
      await Promise.resolve();

      expect(refresh.unreadCount).toBe(17);
      expect(completeListener).toHaveBeenCalledWith(2);
    } finally {
      unsub();
    }
  });

  it('invalidates in-flight pollOnce and syncUnread requests on reset() without leaking state or retry timers', async () => {
    vi.useFakeTimers();

    let resolvePoll: ((status: SyncStatus) => void) | null = null;
    let resolveSync: ((status: SyncStatus) => void) | null = null;
    const getSpy = vi
      .spyOn(api, 'get')
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolvePoll = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<SyncStatus>((resolve) => {
            resolveSync = resolve;
          }),
      );

    const completeListener = vi.fn();
    const unsub = refresh.onRefreshComplete(completeListener);
    try {
      refresh.setUnread(8);
      refresh.startPolling(8);
      vi.advanceTimersByTime(1_200);
      const syncPromise = refresh.syncUnread();

      refresh.reset();
      expect(refresh.unreadCount).toBe(0);
      expect(refresh.isRefreshing).toBe(false);
      expect(refresh.activeCount).toBe(0);
      expect(refresh.pendingReloadDelta).toBeNull();

      // Late responses after session teardown must be completely ignored
      resolvePoll!(makeSyncStatus(25, { is_refreshing: true, active_refresh_count: 2 }));
      resolveSync!(makeSyncStatus(19));
      await expect(syncPromise).resolves.toBeNull();
      await Promise.resolve();

      expect(refresh.unreadCount).toBe(0);
      expect(refresh.isRefreshing).toBe(false);
      expect(refresh.activeCount).toBe(0);
      expect(completeListener).not.toHaveBeenCalled();

      // Advancing timers must not trigger any zombie follow-up polls
      vi.advanceTimersByTime(10_000);
      expect(getSpy).toHaveBeenCalledTimes(2);
    } finally {
      unsub();
    }
  });

  it('does not schedule retry timers when an in-flight pollOnce rejects after reset()', async () => {
    vi.useFakeTimers();

    let rejectPoll: ((err: Error) => void) | null = null;
    const getSpy = vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<SyncStatus>((_resolve, reject) => {
          rejectPoll = reject;
        }),
    );

    refresh.startPolling(4);
    vi.advanceTimersByTime(1_200);
    expect(rejectPoll).not.toBeNull();

    refresh.reset();
    rejectPoll!(new ApiError({ status: 401, message: 'Unauthorized' }));
    await Promise.resolve();

    vi.advanceTimersByTime(10_000);
    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(refresh.isRefreshing).toBe(false);
  });
});
