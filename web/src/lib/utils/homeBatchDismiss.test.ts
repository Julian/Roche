import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { player } from '../stores/player.svelte';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import { HomeBatchDismissController } from './homeBatchDismiss.svelte';

function makeFocusEl(opts: { connected?: boolean; disabled?: boolean } = {}): HTMLElement {
  return {
    isConnected: opts.connected ?? true,
    disabled: opts.disabled ?? false,
    focus: vi.fn(),
  } as unknown as HTMLElement;
}

describe('HomeBatchDismissController', () => {
  const fakeBody = {};

  beforeEach(() => {
    toast.items = [];
    vi.stubGlobal('document', {
      body: fakeBody,
      activeElement: fakeBody,
    });
  });

  afterEach(() => {
    toast.items = [];
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('shows an informative toast and skips confirmation when preview returns zero eligible items', async () => {
    const triggerEl = makeFocusEl();
    const fallbackEl = makeFocusEl();
    const reloadAfterMutation = vi.fn().mockResolvedValue(undefined);
    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => 'new||||',
      isDestroyed: () => false,
      getFallbackFocusEl: () => fallbackEl,
      reloadAfterMutation,
      afterUpdate: async () => {},
    });

    vi.spyOn(endpoints.items, 'dismissBatch').mockResolvedValueOnce({
      archived_count: 0,
      archived_ids: [],
      protected_count: 0,
      remaining_count: 0,
    });
    const askSpy = vi.spyOn(confirmDialog, 'ask');

    await ctrl.run({ kind: 'inbox', olderThanDays: 30 }, triggerEl);
    await Promise.resolve();

    expect(askSpy).not.toHaveBeenCalled();
    expect(reloadAfterMutation).not.toHaveBeenCalled();
    expect(toast.items.at(-1)?.message).toBe('No new items older than 30 days');
    expect(triggerEl.focus).toHaveBeenCalledTimes(1);
    expect(ctrl.busy).toBe(false);
  });

  it('runs dry-run preview -> destructive confirm -> pinned-ID commit -> in-place Undo', async () => {
    const triggerEl = makeFocusEl({ connected: false });
    const fallbackEl = makeFocusEl({ connected: true });
    const reloadAfterMutation = vi.fn().mockResolvedValue(undefined);
    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => 'new||||',
      isDestroyed: () => false,
      getFallbackFocusEl: () => fallbackEl,
      reloadAfterMutation,
      afterUpdate: async () => {},
    });

    const dismissSpy = vi
      .spyOn(endpoints.items, 'dismissBatch')
      .mockResolvedValueOnce({
        archived_count: 2,
        archived_ids: ['a', 'b'],
        protected_count: 1,
        remaining_count: 0,
      })
      .mockResolvedValueOnce({
        archived_count: 2,
        archived_ids: ['a', 'b'],
        protected_count: 1,
        remaining_count: 0,
      });
    const askSpy = vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);
    const restoreSpy = vi.spyOn(endpoints.items, 'restoreBatch').mockResolvedValueOnce({
      restored_count: 2,
    });

    await ctrl.run({ kind: 'inbox', olderThanDays: 7 }, triggerEl);
    await Promise.resolve();

    expect(dismissSpy).toHaveBeenNthCalledWith(
      1,
      {
        item_ids: [],
        feed_id: null,
        all_unread: true,
        older_than_days: 7,
        dry_run: true,
      },
      expect.any(AbortSignal),
    );
    expect(askSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        destructive: true,
        triggerEl,
        fallbackFocusEl: fallbackEl,
      }),
    );
    expect(dismissSpy).toHaveBeenNthCalledWith(2, {
      item_ids: ['a', 'b'],
      feed_id: null,
      all_unread: false,
      older_than_days: 7,
      dry_run: false,
    });
    expect(reloadAfterMutation).toHaveBeenCalledTimes(1);
    expect(fallbackEl.focus).toHaveBeenCalledTimes(1);

    const undoToast = toast.items.at(-1);
    expect(undoToast?.message).toBe('Dismissed 2 items');
    expect(undoToast?.onUndo).toBeTypeOf('function');

    await undoToast!.onUndo!();
    expect(restoreSpy).toHaveBeenCalledWith({ item_ids: ['a', 'b'] });
    expect(reloadAfterMutation).toHaveBeenCalledTimes(2);
    expect(toast.items.at(-1)?.message).toBe('Restored 2 items');
    expect(ctrl.undoInFlight).toBe(0);
    expect(ctrl.busy).toBe(false);
  });

  it('invalidates shared refresh data when Undo is triggered after the route unmounts', async () => {
    let destroyed = false;
    const reloadAfterMutation = vi.fn().mockResolvedValue(undefined);
    const syncUnreadSpy = vi.spyOn(refresh, 'syncUnread').mockResolvedValue(null);
    const invalidateSpy = vi.spyOn(refresh, 'invalidateData').mockImplementation(() => {});

    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => 'new||||',
      isDestroyed: () => destroyed,
      getFallbackFocusEl: () => null,
      reloadAfterMutation,
      afterUpdate: async () => {},
    });

    vi.spyOn(endpoints.items, 'dismissBatch')
      .mockResolvedValueOnce({
        archived_count: 1,
        archived_ids: ['x1'],
        protected_count: 0,
        remaining_count: 0,
      })
      .mockResolvedValueOnce({
        archived_count: 1,
        archived_ids: ['x1'],
        protected_count: 0,
        remaining_count: 0,
      });
    vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);
    vi.spyOn(endpoints.items, 'restoreBatch').mockResolvedValueOnce({ restored_count: 1 });

    await ctrl.run({ kind: 'inbox', olderThanDays: null }, null);
    const undoToast = toast.items.at(-1);
    expect(undoToast?.onUndo).toBeTypeOf('function');

    // Simulate navigating away before clicking Undo
    destroyed = true;
    await undoToast!.onUndo!();

    expect(reloadAfterMutation).toHaveBeenCalledTimes(1);
    expect(syncUnreadSpy).toHaveBeenCalledTimes(1);
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(toast.items.at(-1)?.message).toBe('Restored 1 item');
  });

  it('aborts in-flight preview cleanly on filter change without showing an error toast', async () => {
    let filterKey = 'new||||';
    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => filterKey,
      isDestroyed: () => false,
      getFallbackFocusEl: () => null,
      reloadAfterMutation: vi.fn().mockResolvedValue(undefined),
      afterUpdate: async () => {},
    });

    vi.spyOn(endpoints.items, 'dismissBatch').mockImplementationOnce(
      (_payload, signal) =>
        new Promise((_resolve, reject) => {
          signal?.addEventListener('abort', () => {
            reject(new DOMException('Aborted', 'AbortError'));
          });
        }),
    );

    const runPromise = ctrl.run({ kind: 'inbox', olderThanDays: 7 }, null);
    expect(ctrl.busy).toBe(true);
    filterKey = 'new|article|||';
    ctrl.abortPreview();
    await runPromise;

    expect(toast.items).toHaveLength(0);
    expect(ctrl.busy).toBe(false);
  });

  it('surfaces ApiError messages and restores focus when dismiss fails', async () => {
    const triggerEl = makeFocusEl();
    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => 'new||||',
      isDestroyed: () => false,
      getFallbackFocusEl: () => null,
      reloadAfterMutation: vi.fn().mockResolvedValue(undefined),
      afterUpdate: async () => {},
    });

    vi.spyOn(endpoints.items, 'dismissBatch').mockRejectedValueOnce(
      new ApiError({ status: 500, message: 'Server busy' }),
    );

    await ctrl.run({ kind: 'shown', itemIds: ['a'] }, triggerEl);
    await Promise.resolve();

    expect(toast.items.at(-1)).toMatchObject({ message: 'Server busy', isError: true });
    expect(triggerEl.focus).toHaveBeenCalledTimes(1);
    expect(ctrl.busy).toBe(false);
  });

  it('stops active playback and prunes/refreshes audioQueue when batch-dismissing queued or playing episodes', async () => {
    const reloadAfterMutation = vi.fn().mockResolvedValue(undefined);
    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => 'new||||',
      isDestroyed: () => false,
      getFallbackFocusEl: () => null,
      reloadAfterMutation,
      afterUpdate: async () => {},
    });

    const stopSpy = vi.spyOn(player, 'stopIfMatches').mockReturnValue(true);
    vi.spyOn(audioQueue, 'has').mockImplementation((id) => id === 'ep-a');
    const pruneSpy = vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const loadQueueSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);

    vi.spyOn(endpoints.items, 'dismissBatch')
      .mockResolvedValueOnce({
        archived_count: 2,
        archived_ids: ['ep-a', 'ep-b'],
        protected_count: 0,
        remaining_count: 0,
      })
      .mockResolvedValueOnce({
        archived_count: 2,
        archived_ids: ['ep-a', 'ep-b'],
        protected_count: 0,
        remaining_count: 0,
      });
    vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);
    vi.spyOn(endpoints.items, 'restoreBatch').mockResolvedValueOnce({ restored_count: 2 });

    await ctrl.run({ kind: 'inbox', olderThanDays: 7 }, null);

    expect(stopSpy).toHaveBeenCalledWith(['ep-a', 'ep-b']);
    expect(pruneSpy).toHaveBeenCalledWith('ep-a');
    expect(pruneSpy).not.toHaveBeenCalledWith('ep-b');
    expect(loadQueueSpy).toHaveBeenCalledWith(true);

    // Undo refreshes audioQueue as well
    loadQueueSpy.mockClear();
    const undoToast = toast.items.at(-1);
    await undoToast!.onUndo!();
    expect(loadQueueSpy).toHaveBeenCalledWith(true);
  });

  it('refreshes audioQueue on Undo when audioQueue was loaded after the batch dismiss', async () => {
    const reloadAfterMutation = vi.fn().mockResolvedValue(undefined);
    const ctrl = new HomeBatchDismissController({
      getFilterKey: () => 'new||||',
      isDestroyed: () => false,
      getFallbackFocusEl: () => null,
      reloadAfterMutation,
      afterUpdate: async () => {},
    });

    audioQueue.reset();
    vi.spyOn(player, 'stopIfMatches').mockReturnValue(false);
    const loadQueueSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);

    vi.spyOn(endpoints.items, 'dismissBatch')
      .mockResolvedValueOnce({
        archived_count: 1,
        archived_ids: ['ep-late-q'],
        protected_count: 0,
        remaining_count: 0,
      })
      .mockResolvedValueOnce({
        archived_count: 1,
        archived_ids: ['ep-late-q'],
        protected_count: 0,
        remaining_count: 0,
      });
    vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);
    vi.spyOn(endpoints.items, 'restoreBatch').mockResolvedValueOnce({ restored_count: 1 });

    await ctrl.run({ kind: 'inbox', olderThanDays: 7 }, null);
    expect(loadQueueSpy).not.toHaveBeenCalled();

    // User opens Up Next drawer after batch dismiss, then clicks Undo
    audioQueue.loaded = true;
    const undoToast = toast.items.at(-1);
    await undoToast!.onUndo!();
    expect(loadQueueSpy).toHaveBeenCalledWith(true);
    audioQueue.reset();
  });
});
