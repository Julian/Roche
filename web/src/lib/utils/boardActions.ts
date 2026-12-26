import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { BoardItemView, BoardPromoteViewResponse } from '../api/types';
import { toast } from '../stores/toast.svelte';
import { clampExcerpt } from './format';
import { isVideoItem, removeItemFromQueue, type VideoLikeItem } from './video';

export interface ToggleBoardStoryStarOptions {
  linkedEntryId?: string | null;
  onOptimistic?: (next: boolean) => void;
  onUpdated?: (next: boolean) => void;
  onPromoted?: (res: BoardPromoteViewResponse) => void;
  onRevert?: (prev: boolean) => void;
}

export async function toggleBoardStoryStar(
  boardId: string,
  story: Pick<BoardItemView, 'external_id' | 'is_favorite' | 'linked_entry_id'>,
  options: ToggleBoardStoryStarOptions = {},
): Promise<boolean> {
  const prev = story.is_favorite;
  const next = !prev;
  const linkedEntryId =
    options.linkedEntryId !== undefined ? options.linkedEntryId : story.linked_entry_id;
  options.onOptimistic?.(next);
  try {
    if (linkedEntryId) {
      await endpoints.items.update(linkedEntryId, { is_favorite: next });
      options.onUpdated?.(next);
    } else {
      const res = await endpoints.boards.promoteView(boardId, story.external_id, {
        action: 'star',
      });
      options.onPromoted?.(res);
    }
    return true;
  } catch (err) {
    options.onRevert?.(prev);
    toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', {
      isError: true,
    });
    return false;
  }
}

export interface ToggleBoardStoryQueueOptions {
  linkedEntryId?: string | null;
  linkedEntry?: VideoLikeItem | null;
  /** When set, includes the clamped story title in Queue toast messages. */
  toastTitle?: string;
  /** When true, attaches an Undo action to the "Added to Queue" toast. */
  undoAdd?: boolean;
  onOptimistic?: (next: boolean) => void;
  onRemoved?: () => void;
  onPromoted?: (res: BoardPromoteViewResponse) => void;
  onUndo?: (inQueue: boolean) => void;
  onRevert?: (prev: boolean) => void;
}

export async function toggleBoardStoryQueue(
  boardId: string,
  story: Pick<BoardItemView, 'external_id' | 'url' | 'in_want_to_read' | 'linked_entry_id'>,
  options: ToggleBoardStoryQueueOptions = {},
): Promise<boolean> {
  const prev = story.in_want_to_read;
  const next = !prev;
  const linkedEntryId =
    options.linkedEntryId !== undefined ? options.linkedEntryId : story.linked_entry_id;
  const videoHint: VideoLikeItem = options.linkedEntry
    ? {
        url: story.url,
        content_type: options.linkedEntry.content_type,
        entry_kind: options.linkedEntry.entry_kind,
      }
    : { url: story.url };
  const shortTitle =
    options.toastTitle !== undefined ? clampExcerpt(options.toastTitle, 48) : null;

  options.onOptimistic?.(next);
  try {
    if (!next && linkedEntryId) {
      await removeItemFromQueue(linkedEntryId, videoHint);
      options.onRemoved?.();
      toast.show(
        shortTitle !== null ? `Removed '${shortTitle}' from Queue` : 'Removed from Queue',
        {
          onUndo: async () => {
            await endpoints.boards.promoteView(boardId, story.external_id, { action: 'queue' });
            options.onUndo?.(true);
          },
        },
      );
    } else {
      const res = await endpoints.boards.promoteView(boardId, story.external_id, {
        action: 'queue',
      });
      options.onPromoted?.(res);
      const isVideo = isVideoItem(res.result.item) || isVideoItem(videoHint);
      const addedMsg =
        shortTitle !== null
          ? isVideo
            ? `Added '${shortTitle}' to Video Queue`
            : `Added '${shortTitle}' to Queue`
          : isVideo
            ? 'Added to Video Queue'
            : 'Added to Queue';
      if (options.undoAdd) {
        toast.show(addedMsg, {
          onUndo: async () => {
            await removeItemFromQueue(res.result.entry_id, res.result.item ?? videoHint);
            options.onUndo?.(false);
          },
        });
      } else {
        toast.show(addedMsg);
      }
    }
    return true;
  } catch (err) {
    options.onRevert?.(prev);
    toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', {
      isError: true,
    });
    return false;
  }
}
