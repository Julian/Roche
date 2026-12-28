import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  IN_PROGRESS_MIN_PROGRESS,
  READER_AUTO_READ_THRESHOLD,
  type BoardItemView,
  type BoardPromoteViewResponse,
} from '../api/types';
import type { CastableVideoTarget } from '../cast/smarttube.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { toast } from '../stores/toast.svelte';
import type { RowMenuAction } from './rowActionMenu';
import {
  clampExcerpt,
  formatCommentsLabel,
  formatRelativeAge,
  safeHttpHref,
} from './format';
import { UNDO_FINISHED_DIALOG } from './readerAutoFinish';
import {
  addItemToQueue,
  isUnmodifiedPrimaryClick,
  isVideoItem,
  removeItemFromQueue,
  type VideoLikeItem,
} from './video';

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

export interface FinishBoardStoryOptions {
  toastTitle?: string;
  restoreQueueOnUndo?: boolean;
  wrapUndo?: (runUndo: () => Promise<void>) => Promise<void>;
  onOptimistic?: () => void;
  onPromoted?: (res: BoardPromoteViewResponse) => void;
  onUndo?: (outcome: { queueRestored: boolean }) => void;
  onRevert?: () => void;
}

export async function finishBoardStory(
  boardId: string,
  story: Pick<BoardItemView, 'external_id' | 'url'>,
  options: FinishBoardStoryOptions = {},
): Promise<boolean> {
  const shortTitle =
    options.toastTitle !== undefined ? clampExcerpt(options.toastTitle, 48) : null;
  options.onOptimistic?.();
  try {
    const res = await endpoints.boards.promoteView(boardId, story.external_id, {
      action: 'finish',
    });
    options.onPromoted?.(res);
    const isVideo = isVideoItem(res.result.item) || isVideoItem({ url: story.url });
    const msg =
      shortTitle !== null
        ? isVideo
          ? `Marked '${shortTitle}' watched & logged to Diary`
          : `Marked '${shortTitle}' finished & logged to Diary`
        : isVideo
          ? 'Marked watched & logged to Diary'
          : 'Marked finished & logged to Diary';
    toast.show(msg, {
      onUndo: async () => {
        const runUndo = async () => {
          const shouldRequeue = Boolean(options.restoreQueueOnUndo);
          const isFeedLinked = Boolean(
            res.result.item.feed_id || res.result.board_item?.linked_feed_id,
          );
          await endpoints.items.unfinish(res.result.entry_id, {
            requeue: shouldRequeue && !isFeedLinked,
          });
          let queueRestored = shouldRequeue && !isFeedLinked;
          if (shouldRequeue && isFeedLinked) {
            try {
              await addItemToQueue(res.result.entry_id, res.result.item);
              queueRestored = true;
            } catch {
              toast.show('Marked unfinished, but could not restore Queue membership.', {
                isError: true,
              });
            }
          }
          options.onUndo?.({ queueRestored });
        };
        if (options.wrapUndo) {
          await options.wrapUndo(runUndo);
        } else {
          await runUndo();
        }
      },
    });
    return true;
  } catch (err) {
    options.onRevert?.();
    toast.show(err instanceof ApiError ? err.message : 'Unable to mark story finished.', {
      isError: true,
    });
    return false;
  }
}

export interface UnfinishBoardStoryOptions {
  linkedEntryId?: string | null;
  triggerEl?: HTMLElement | null;
  skipConfirm?: boolean;
  onRequestStart?: () => boolean | void;
  onRequestEnd?: () => void;
  onUnfinished?: () => void;
}

export async function unfinishBoardStory(
  story: Pick<BoardItemView, 'linked_entry_id'>,
  options: UnfinishBoardStoryOptions = {},
): Promise<boolean> {
  const linkedEntryId =
    options.linkedEntryId !== undefined ? options.linkedEntryId : story.linked_entry_id;
  if (!linkedEntryId) return false;
  if (!options.skipConfirm) {
    const confirmed = await confirmDialog.ask({
      ...UNDO_FINISHED_DIALOG,
      triggerEl: options.triggerEl ?? null,
    });
    if (!confirmed) return false;
  }
  if (options.onRequestStart?.() === false) return false;
  try {
    await endpoints.items.unfinish(linkedEntryId, { requeue: false });
    options.onUnfinished?.();
    toast.show('Marked unfinished');
    return true;
  } catch (err) {
    toast.show(err instanceof ApiError ? err.message : 'Unable to mark story unfinished.', {
      isError: true,
    });
    return false;
  } finally {
    options.onRequestEnd?.();
  }
}

export interface BoardStoryMenuOptions {
  story: BoardItemView;
  readerHref: string;
  tvCast: {
    canCast: boolean;
    deviceName?: string | null;
    videoId?: string | null;
  };
  busy?: boolean;
  includeDiscussion?: boolean;
  onOpenStory?: (story: BoardItemView) => void;
  onFinish?: (story: BoardItemView) => void | Promise<void>;
  onUnfinish?: (story: BoardItemView, triggerEl: HTMLElement | null) => void | Promise<void>;
  onQueueOnTv?: (story: BoardItemView) => void;
}

export function buildBoardStoryMenuActions(opts: BoardStoryMenuOptions): RowMenuAction[] {
  const {
    story,
    readerHref,
    tvCast,
    busy = false,
    includeDiscussion = false,
    onOpenStory,
    onFinish,
    onUnfinish,
    onQueueOnTv,
  } = opts;
  const actions: RowMenuAction[] = [];

  if (!story.is_finished && onFinish) {
    actions.push({
      kind: 'button',
      id: 'finish',
      label: isVideoItem({ url: story.url }) ? 'Mark watched' : 'Mark finished',
      dataAction: 'board-finish',
      tone: 'accent',
      disabled: busy,
      onSelect: () => onFinish(story),
    });
  } else if (story.is_finished && story.linked_entry_id && onUnfinish) {
    actions.push({
      kind: 'button',
      id: 'unfinish',
      label: 'Undo finished',
      dataAction: 'board-unfinish',
      disabled: busy,
      restoreFocus: false,
      onSelect: (triggerEl) => onUnfinish(story, triggerEl),
    });
  }

  if (tvCast.canCast && tvCast.videoId && onQueueOnTv) {
    const tvName = tvCast.deviceName?.trim() || 'TV';
    actions.push(
      { kind: 'divider', id: 'div-tv' },
      {
        kind: 'button',
        id: 'tv-queue',
        label: `Queue on ${tvName}`,
        dataAction: 'board-tv-queue',
        onSelect: () => onQueueOnTv(story),
      },
    );
  }

  const linkActions: RowMenuAction[] = [];
  if (tvCast.canCast) {
    linkActions.push({
      kind: 'link',
      id: 'details',
      label: 'Details',
      href: readerHref,
      dataAction: 'board-details',
      onClick: (e) => {
        if (isUnmodifiedPrimaryClick(e)) onOpenStory?.(story);
      },
    });
  }

  const originalHref = safeHttpHref(story.url);
  const discHref = safeHttpHref(story.discussion_url);
  if (includeDiscussion && discHref) {
    const discLabel =
      story.comment_count !== null && story.comment_count >= 0
        ? `Open discussion (${formatCommentsLabel(story.comment_count)})`
        : 'Open discussion';
    linkActions.push({
      kind: 'link',
      id: 'discussion',
      label: discLabel,
      href: discHref,
      external: true,
      dataAction: 'board-discussion',
    });
  }
  if (originalHref && originalHref !== discHref) {
    linkActions.push({
      kind: 'link',
      id: 'open-original',
      label: 'Open original',
      href: originalHref,
      external: true,
      dataAction: 'board-open-original',
    });
  }

  if (linkActions.length > 0) {
    actions.push({ kind: 'divider', id: 'div-links' }, ...linkActions);
  }

  return actions;
}
