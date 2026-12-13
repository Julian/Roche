import { api, ApiError } from '../api/client';
import type { Item } from '../api/types';
import { audioQueue } from '../stores/audioQueue.svelte';
import { toast } from '../stores/toast.svelte';
import { clampExcerpt } from './format';
import type { FinishedRowTarget } from './queueState';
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
    await api.patch(`/api/v1/items/${encodeURIComponent(item.id)}`, { is_favorite: next });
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
    const shortTitle = clampExcerpt(item.title, 48);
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
  item: Pick<Item, 'id' | 'title'>,
  callbacks: {
    onRemoved?: () => void;
    onRestored?: () => void;
  } = {},
): Promise<boolean> {
  try {
    const shortTitle = clampExcerpt(item.title, 48);
    await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/dismiss`);
    audioQueue.pruneLocal(item.id);
    callbacks.onRemoved?.();
    toast.show(`Dismissed '${shortTitle}'`, {
      onUndo: async () => {
        await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/mark-new`);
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
  item: Pick<Item, 'id'>,
  callbacks: { onRestored?: () => void } = {},
): Promise<boolean> {
  try {
    await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/mark-new`);
    callbacks.onRestored?.();
    toast.show('Put back to Inbox');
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
    queueMode?: boolean;
    onFinished?: () => void;
    onFinishedRankTarget?: (target: FinishedRowTarget | null) => void;
    onRemoved?: () => void;
    onRestored?: () => void;
  } = {},
): Promise<boolean> {
  const isVideo = isVideoItem(item);
  try {
    const shortTitle = clampExcerpt(item.title, 48);
    const res = await api.post<{ rank_slug?: string | null }>(
      `/api/v1/items/${encodeURIComponent(item.id)}/finish`,
      {},
    );
    audioQueue.pruneLocal(item.id);
    callbacks.onFinished?.();
    if (callbacks.queueMode && res.rank_slug) {
      callbacks.onFinishedRankTarget?.({ rankSlug: res.rank_slug, focusId: item.id });
    } else {
      callbacks.onRemoved?.();
    }
    toast.show(
      isVideo
        ? `Marked '${shortTitle}' watched & logged to Diary`
        : `Marked '${shortTitle}' finished & logged to Diary`,
      {
        onUndo: async () => {
          await api.post(`/api/v1/items/${encodeURIComponent(item.id)}/unfinish`, {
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
