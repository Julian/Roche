import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { endpoints } from '../api/endpoints';
import type { ItemDetail } from '../api/types';
import { confirmDialog } from '../stores/confirm.svelte';
import { toast } from '../stores/toast.svelte';
import {
  AUTO_FINISH_UNDO_ERROR,
  ReaderAutoFinishController,
  UNDO_FINISHED_DIALOG,
} from './readerAutoFinish';

function makeDetail(id = 'item-1'): ItemDetail {
  return {
    id,
    entry_kind: 'article',
    feed_id: 'feed-1',
    feed_url: 'https://example.com/feed.xml',
    feed_title: 'Example',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    title: 'Sample',
    url: 'https://example.com/1',
    author: null,
    published_at: null,
    created_at: '2026-01-01T00:00:00Z',
    summary: null,
    content_html: null,
    thumbnail_url: null,
    audio_url: null,
    video_url: null,
    content_type: 'article',
    status: 'unread',
    inbox_state: 'unread',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
    tags: [],
    media: [],
    metadata: null,
  };
}

describe('ReaderAutoFinishController', () => {
  beforeEach(() => {
    toast.items = [];
  });

  afterEach(() => {
    toast.items = [];
    vi.restoreAllMocks();
  });

  it('commits synchronously, shows undo toast synchronously, and suppresses re-trigger after undo', async () => {
    const ctrl = new ReaderAutoFinishController();
    let capturedUndo: (() => void | Promise<void>) | undefined;
    const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) capturedUndo = opts.onUndo;
      return 11;
    });
    const unfinishSpy = vi
      .spyOn(endpoints.items, 'unfinish')
      .mockResolvedValueOnce(makeDetail('item-1'));
    const onUndoApplied = vi.fn();

    ctrl.trigger({
      canTrigger: () => true,
      fromQueue: true,
      commitFinish: () => 'item-1',
      requeueOnUndo: true,
      onUndoApplied,
    });

    // Synchronous commit must populate state & toast immediately without awaiting a microtask
    expect(ctrl.triggered).toBe(true);
    expect(ctrl.triggeredFromQueue).toBe(true);
    expect(ctrl.suppressed).toBe(false);
    expect(toastSpy).toHaveBeenCalledWith('Marked finished', expect.any(Object));
    expect(capturedUndo).toBeDefined();

    // Duplicate trigger while already triggered is a no-op
    const commitAgain = vi.fn(() => 'item-1');
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: commitAgain,
      requeueOnUndo: true,
      onUndoApplied,
    });
    expect(commitAgain).not.toHaveBeenCalled();

    // Clicking Undo unfinishes, suppresses auto-finish, applies callback, and shows confirmation toast
    await capturedUndo!();
    expect(unfinishSpy).toHaveBeenCalledWith('item-1', { requeue: true });
    expect(ctrl.triggered).toBe(false);
    expect(ctrl.triggeredFromQueue).toBe(false);
    expect(ctrl.suppressed).toBe(true);
    expect(onUndoApplied).toHaveBeenCalledWith(expect.objectContaining({ id: 'item-1' }), 'item-1');
    expect(toastSpy).toHaveBeenLastCalledWith('Marked unfinished');

    // Subsequent trigger while suppressed is ignored until resetForNavigation or allowAutoFinish
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: commitAgain,
      requeueOnUndo: true,
      onUndoApplied,
    });
    expect(commitAgain).not.toHaveBeenCalled();

    // Reload preserves suppression; navigation clears it
    ctrl.resetForReload();
    expect(ctrl.suppressed).toBe(true);
    ctrl.resetForNavigation();
    expect(ctrl.suppressed).toBe(false);
  });

  it('handles async commit failures and reports epoch invalidation via isCurrent()', async () => {
    const ctrl = new ReaderAutoFinishController();
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(22);

    await ctrl.trigger({
      canTrigger: () => true,
      commitFinish: async () => {
        throw new Error('Network error');
      },
      requeueOnUndo: false,
      onUndoApplied: vi.fn(),
    });

    expect(ctrl.triggered).toBe(false);
    expect(ctrl.suppressed).toBe(false);
    expect(toastSpy).not.toHaveBeenCalled();

    // Same-story reload invalidating an in-flight async commit flips isCurrent() to false
    // and never mutates state or emits a stale toast
    let resolvePromote!: () => void;
    let appliedMutation = false;
    const inflight = ctrl.trigger({
      canTrigger: () => true,
      commitFinish: async (isCurrent) => {
        await new Promise<void>((resolve) => {
          resolvePromote = resolve;
        });
        if (!isCurrent()) return null;
        appliedMutation = true;
        return 'board-entry-stale';
      },
      requeueOnUndo: false,
      onUndoApplied: vi.fn(),
    });
    ctrl.resetForReload();
    resolvePromote();
    await inflight;
    expect(appliedMutation).toBe(false);
    expect(ctrl.triggered).toBe(false);
    expect(toastSpy).not.toHaveBeenCalled();

    // Retry after reload succeeds cleanly
    await ctrl.trigger({
      canTrigger: () => true,
      commitFinish: async (isCurrent) => (isCurrent() ? 'board-entry-1' : null),
      requeueOnUndo: false,
      onUndoApplied: vi.fn(),
    });
    expect(ctrl.triggered).toBe(true);
    expect(toastSpy).toHaveBeenCalledWith('Marked finished', expect.any(Object));
  });

  it('skips server unfinish when undo callback is already stale or destroyed', async () => {
    const ctrl = new ReaderAutoFinishController();
    let capturedUndo: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) capturedUndo = opts.onUndo;
      return 33;
    });
    const dismissSpy = vi.spyOn(toast, 'dismiss').mockImplementation(() => {});
    const unfinishSpy = vi.spyOn(endpoints.items, 'unfinish');
    const onUndoApplied = vi.fn();

    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: () => 'item-1',
      requeueOnUndo: false,
      onUndoApplied,
    });

    // Reload invalidates the epoch before Undo is invoked -> no server unfinish request
    ctrl.resetForReload();
    expect(dismissSpy).toHaveBeenCalledWith(33);
    await capturedUndo!();
    expect(unfinishSpy).not.toHaveBeenCalled();
    expect(onUndoApplied).not.toHaveBeenCalled();
    expect(ctrl.suppressed).toBe(false);

    // Destroyed controller also skips unfinish before calling the server
    let destroyed = false;
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: () => 'item-2',
      requeueOnUndo: false,
      isDestroyed: () => destroyed,
      onUndoApplied,
    });
    destroyed = true;
    await capturedUndo!();
    expect(unfinishSpy).not.toHaveBeenCalled();
    expect(onUndoApplied).not.toHaveBeenCalled();
  });

  it('drops state updates and suppresses error toasts when becoming stale or destroyed mid-unfinish', async () => {
    const ctrl = new ReaderAutoFinishController();
    let capturedUndo: (() => void | Promise<void>) | undefined;
    const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) capturedUndo = opts.onUndo;
      return 44;
    });
    const onUndoApplied = vi.fn();

    // 1. Live undo failure surfaces AUTO_FINISH_UNDO_ERROR
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: () => 'item-live',
      requeueOnUndo: false,
      onUndoApplied,
    });
    vi.spyOn(endpoints.items, 'unfinish').mockRejectedValueOnce(new Error('500'));
    await capturedUndo!();
    expect(toastSpy).toHaveBeenLastCalledWith(AUTO_FINISH_UNDO_ERROR, { isError: true });

    // 2. Becoming stale while unfinish is in flight drops state mutation on resolve
    let resolveUnfinish!: (d: ItemDetail) => void;
    ctrl.resetForReload();
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: () => 'item-inflight-ok',
      requeueOnUndo: true,
      onUndoApplied,
    });
    vi.spyOn(endpoints.items, 'unfinish').mockImplementationOnce(
      () =>
        new Promise<ItemDetail>((resolve) => {
          resolveUnfinish = resolve;
        }),
    );
    toastSpy.mockClear();
    const undoResolvePromise = capturedUndo!();
    ctrl.resetForReload();
    resolveUnfinish(makeDetail('item-inflight-ok'));
    await undoResolvePromise;
    expect(onUndoApplied).not.toHaveBeenCalled();
    expect(ctrl.suppressed).toBe(false);
    expect(toastSpy).not.toHaveBeenCalled();

    // 3. Becoming stale while unfinish is in flight suppresses error toast on reject
    let rejectUnfinish!: (err: Error) => void;
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: () => 'item-inflight-err',
      requeueOnUndo: false,
      onUndoApplied,
    });
    vi.spyOn(endpoints.items, 'unfinish').mockImplementationOnce(
      () =>
        new Promise<ItemDetail>((_resolve, reject) => {
          rejectUnfinish = reject;
        }),
    );
    toastSpy.mockClear();
    const undoRejectStalePromise = capturedUndo!();
    ctrl.resetForNavigation();
    rejectUnfinish(new Error('500'));
    await undoRejectStalePromise;
    expect(toastSpy).not.toHaveBeenCalled();

    // 4. Becoming destroyed while unfinish is in flight also suppresses error toast
    let destroyed = false;
    ctrl.trigger({
      canTrigger: () => true,
      commitFinish: () => 'item-destroyed-err',
      requeueOnUndo: false,
      isDestroyed: () => destroyed,
      onUndoApplied,
    });
    vi.spyOn(endpoints.items, 'unfinish').mockImplementationOnce(
      () =>
        new Promise<ItemDetail>((_resolve, reject) => {
          rejectUnfinish = reject;
        }),
    );
    toastSpy.mockClear();
    const undoRejectDestroyedPromise = capturedUndo!();
    destroyed = true;
    rejectUnfinish(new Error('500'));
    await undoRejectDestroyedPromise;
    expect(toastSpy).not.toHaveBeenCalled();
  });

  it('delegates confirmUndoFinished to the shared confirmation dialog copy', async () => {
    const ctrl = new ReaderAutoFinishController();
    const askSpy = vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);

    expect(await ctrl.confirmUndoFinished()).toBe(true);
    expect(askSpy).toHaveBeenCalledWith(UNDO_FINISHED_DIALOG);
  });
});
