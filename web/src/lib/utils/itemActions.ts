import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { Item } from '../api/types';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { toast } from '../stores/toast.svelte';
import { clampExcerpt } from './format';
import type { FinishedRowTarget } from './queueState';
import { UNDO_FINISHED_DIALOG } from './readerAutoFinish';
import { addItemToQueue, isVideoItem, removeItemFromQueue } from './video';

export async function toggleItemStar(
  item: Pick<Item, 'id' | 'is_favorite'>,
  callbacks: {
    onOptimistic?: (next: boolean) => void;
    onSuccess?: (next: boolean) => void;
    onRevert?: (prev: boolean) => void;
  } = {},
): Promise<boolean> {
  const prev = item.is_favorite;
  const next = !prev;
  callbacks.onOptimistic?.(next);
  try {
    await endpoints.items.update(item.id, { is_favorite: next });
    callbacks.onSuccess?.(next);
    return true;
  } catch (err) {
    callbacks.onRevert?.(prev);
    toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', { isError: true });
    return false;
  }
}

export async function toggleItemQueue(
  item: Item,
  callbacks: {
    titlePlain?: string;
    onOptimistic?: (next: boolean) => void;
    onChanged?: (next: boolean) => void;
    onRevert?: (prev: boolean) => void;
  } = {},
): Promise<boolean> {
  const prev = item.in_want_to_read;
  const next = !prev;
  const isVideo = isVideoItem(item);
  callbacks.onOptimistic?.(next);
  try {
    const shortTitle = clampExcerpt(callbacks.titlePlain ?? item.title, 48);
    if (next) {
      await addItemToQueue(item.id, item);
      toast.show(
        isVideo ? `Added '${shortTitle}' to Video Queue` : `Added '${shortTitle}' to Queue`,
        {
          onUndo: async () => {
            await removeItemFromQueue(item.id, item);
            callbacks.onOptimistic?.(false);
            callbacks.onChanged?.(false);
          },
        },
      );
    } else {
      await removeItemFromQueue(item.id, item);
      toast.show(`Removed '${shortTitle}' from Queue`, {
        onUndo: async () => {
          await addItemToQueue(item.id, item);
          callbacks.onOptimistic?.(true);
          callbacks.onChanged?.(true);
        },
      });
    }
    callbacks.onChanged?.(next);
    return true;
  } catch (err) {
    callbacks.onRevert?.(prev);
    toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', {
      isError: true,
    });
    return false;
  }
}

export async function dismissItem(
  item: Pick<Item, 'id' | 'title'> &
    Partial<
      Pick<
        Item,
        'linked_count' | 'has_linked_audio' | 'is_rebroadcast' | 'rebroadcast_edition_count'
      >
    >,
  callbacks: {
    titlePlain?: string;
    onRemoved?: () => void;
    onRestored?: () => void;
  } = {},
): Promise<boolean> {
  try {
    const shortTitle = clampExcerpt(callbacks.titlePlain ?? item.title, 48);
    await endpoints.items.dismiss(item.id);
    audioQueue.pruneLocal(item.id);
    if (
      (item.linked_count ?? 0) > 0 ||
      item.has_linked_audio ||
      item.is_rebroadcast ||
      (item.rebroadcast_edition_count ?? 0) > 1
    ) {
      void audioQueue.load(true);
    }
    callbacks.onRemoved?.();
    toast.show(`Dismissed '${shortTitle}'`, {
      onUndo: async () => {
        await endpoints.items.markNew(item.id);
        void audioQueue.load(true);
        callbacks.onRestored?.();
      },
    });
    return true;
  } catch (err) {
    toast.show(err instanceof ApiError ? err.message : 'Unable to dismiss item.', {
      isError: true,
    });
    return false;
  }
}

export async function restoreItem(
  item: Pick<Item, 'id'> & Partial<Pick<Item, 'feed_id'>>,
  callbacks: { onRestored?: () => void } = {},
): Promise<boolean> {
  try {
    await endpoints.items.markNew(item.id);
    callbacks.onRestored?.();
    toast.show(item.feed_id === null ? 'Put back to Queue' : 'Put back to Inbox');
    return true;
  } catch (err) {
    toast.show(err instanceof ApiError ? err.message : 'Unable to restore item.', {
      isError: true,
    });
    return false;
  }
}

export async function finishItem(
  item: Item,
  callbacks: {
    titlePlain?: string;
    queueMode?: boolean;
    onFinished?: () => void;
    onFinishedRankTarget?: (target: FinishedRowTarget | null) => void;
    onRemoved?: () => void;
    onRestored?: () => void;
  } = {},
): Promise<boolean> {
  const isVideo = isVideoItem(item);
  try {
    const shortTitle = clampExcerpt(callbacks.titlePlain ?? item.title, 48);
    const res = await endpoints.items.finish(item.id, {});
    audioQueue.pruneLocal(item.id);
    if (
      item.linked_count > 0 ||
      item.has_linked_audio ||
      item.is_rebroadcast ||
      (item.rebroadcast_edition_count ?? 0) > 1
    ) {
      void audioQueue.load(true);
    }
    callbacks.onFinished?.();
    if (callbacks.queueMode && res.rank_slug) {
      callbacks.onFinishedRankTarget?.({
        rankSlug: res.rank_slug,
        focusId: res.rank_entry_id ?? item.id,
      });
    } else {
      callbacks.onRemoved?.();
    }
    toast.show(
      isVideo
        ? `Marked '${shortTitle}' watched & logged to Diary`
        : `Marked '${shortTitle}' finished & logged to Diary`,
      {
        onUndo: async () => {
          await endpoints.items.unfinish(item.id, {
            requeue: true,
          });
          void audioQueue.load(true);
          callbacks.onFinishedRankTarget?.(null);
          callbacks.onRestored?.();
        },
      },
    );
    return true;
  } catch (err) {
    toast.show(err instanceof ApiError ? err.message : 'Unable to finish item.', {
      isError: true,
    });
    return false;
  }
}

export async function unfinishItem(
  item: Pick<Item, 'id' | 'title'> &
    Partial<
      Pick<
        Item,
        'linked_count' | 'has_linked_audio' | 'is_rebroadcast' | 'rebroadcast_edition_count'
      >
    >,
  callbacks: {
    triggerEl?: HTMLElement | null;
    skipConfirm?: boolean;
    onRequestStart?: () => boolean | void;
    onRequestEnd?: () => void;
    onUnfinished?: () => void;
  } = {},
): Promise<boolean> {
  if (!callbacks.skipConfirm) {
    const confirmed = await confirmDialog.ask({
      ...UNDO_FINISHED_DIALOG,
      triggerEl: callbacks.triggerEl ?? null,
    });
    if (!confirmed) return false;
  }
  if (callbacks.onRequestStart?.() === false) return false;
  try {
    await endpoints.items.unfinish(item.id, { requeue: true });
    if (
      (item.linked_count ?? 0) > 0 ||
      item.has_linked_audio ||
      item.is_rebroadcast ||
      (item.rebroadcast_edition_count ?? 0) > 1
    ) {
      void audioQueue.load(true);
    }
    callbacks.onUnfinished?.();
    toast.show('Marked unfinished');
    return true;
  } catch (err) {
    toast.show(err instanceof ApiError ? err.message : 'Unable to mark item unfinished.', {
      isError: true,
    });
    return false;
  } finally {
    callbacks.onRequestEnd?.();
  }
}
