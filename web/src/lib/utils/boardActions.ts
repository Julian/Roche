import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  IN_PROGRESS_MIN_PROGRESS,
  READER_AUTO_READ_THRESHOLD,
  type BoardItemView,
  type BoardPromoteViewResponse,
} from '../api/types';
import type { CastableVideoTarget } from '../cast/smarttube.svelte';
import { toast } from '../stores/toast.svelte';
import {
  clampExcerpt,
  formatCommentsLabel,
  formatRelativeAge,
  safeHttpHref,
} from './format';
import { isVideoItem, removeItemFromQueue, type VideoLikeItem } from './video';

export interface BoardStoryMeta {
  linkedFeedLabel: string;
  cleanAuthor: string;
  discHref: string | null;
  isInFeed: boolean;
  showProgress: boolean;
  progressPct: number;
  ageText: string;
  sourceLabel: string;
  sleeveSubtitle: string;
  tvCastTarget: CastableVideoTarget;
}

export function deriveBoardStoryMeta(
  story: Pick<
    BoardItemView,
    | 'url'
    | 'discussion_url'
    | 'author'
    | 'domain'
    | 'published_at'
    | 'score'
    | 'comment_count'
    | 'is_finished'
    | 'linked_entry_id'
    | 'linked_feed_id'
    | 'linked_feed_title'
    | 'linked_read_progress'
  >,
  plainTitle: string,
  now?: number,
): BoardStoryMeta {
  const linkedFeedLabel = story.linked_feed_title?.trim() ?? '';
  const cleanAuthor = story.author?.trim() ?? '';
  const discHref = safeHttpHref(story.discussion_url);
  const isInFeed = Boolean(story.linked_feed_id);
  const storyProgress = story.linked_read_progress ?? 0;
  const showProgress =
    !story.is_finished &&
    storyProgress >= IN_PROGRESS_MIN_PROGRESS &&
    storyProgress < READER_AUTO_READ_THRESHOLD;
  const progressPct = showProgress ? Math.round(storyProgress * 100) : 0;
  const ageText = story.published_at ? formatRelativeAge(story.published_at, now) : '';
  const sourceLabel = linkedFeedLabel || story.domain || 'Hacker News';
  const metaParts = [
    story.score !== null ? `${story.score} pts` : null,
    story.comment_count !== null ? formatCommentsLabel(story.comment_count) : null,
    ageText || null,
  ].filter(Boolean);
  const sleeveSubtitle = metaParts.join(' · ');
  const tvCastTarget: CastableVideoTarget = {
    url: story.url,
    itemId: story.linked_entry_id ?? null,
    title: plainTitle,
    channel: linkedFeedLabel || cleanAuthor || story.domain || null,
    readProgress: story.linked_read_progress ?? undefined,
    preferServerResume: Boolean(story.linked_entry_id),
  };

  return {
    linkedFeedLabel,
    cleanAuthor,
    discHref,
    isInFeed,
    showProgress,
    progressPct,
    ageText,
    sourceLabel,
    sleeveSubtitle,
    tvCastTarget,
  };
}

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
