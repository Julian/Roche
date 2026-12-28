import type { BoardItemView } from '../api/types';
import { smartTube, type ResolvedCastableLink } from '../cast/smarttube.svelte';
import { boardPreviews } from '../stores/boardPreviews.svelte';
import { dearrow, type DeArrowResolvedItem } from '../stores/dearrow.svelte';
import {
  buildBoardStoryMenuActions,
  deriveBoardStoryMeta,
  type BoardStoryMeta,
} from './boardActions';
import type { RowMenuAction } from './rowActionMenu';
import { isUnmodifiedPrimaryClick } from './video';

export interface BoardStoryPresentationOptions {
  story: BoardItemView;
  plainTitle: string;
  readerHref: string;
  busy?: boolean;
  includeDiscussion?: boolean;
  onOpenStory: (story: BoardItemView, opts?: { wasCast?: boolean }) => void;
  onFinish?: (story: BoardItemView) => void | Promise<void>;
  onUnfinish?: (story: BoardItemView, triggerEl: HTMLElement | null) => void | Promise<void>;
}

export interface BoardStoryPresentation {
  dearrow: DeArrowResolvedItem;
  displayTitle: string;
  meta: BoardStoryMeta;
  tvLink: ResolvedCastableLink;
  menuActions: RowMenuAction[];
  handlePrimaryClick: (e: MouseEvent) => void;
}

/**
 * Resolves shared preview artwork, DeArrow title/thumbnail overrides, derived metadata,
 * SmartTube TV casting state, overflow menu actions, and primary click handling for a
 * board story row or visual grid tile.
 */
export function resolveBoardStoryPresentation(
  opts: BoardStoryPresentationOptions,
): BoardStoryPresentation {
  const {
    story,
    plainTitle,
    readerHref,
    busy = false,
    includeDiscussion = false,
    onOpenStory,
    onFinish,
    onUnfinish,
  } = opts;
  const baseThumb = boardPreviews.resolve(story.url, story.thumbnail_url);
  const dearrowState = dearrow.resolve({
    url: story.url,
    originalTitle: plainTitle,
    originalThumbnailUrl: baseThumb,
    titleHtml: story.title_html,
  });
  const meta = deriveBoardStoryMeta(story, plainTitle);
  const tvLink = smartTube.resolveLink(meta.tvCastTarget);
  const menuActions = buildBoardStoryMenuActions({
    story,
    readerHref,
    tvCast: tvLink,
    busy,
    includeDiscussion,
    onOpenStory: (s) => onOpenStory(s),
    onFinish,
    onUnfinish,
    onQueueOnTv: (s) => {
      if (!tvLink.videoId) return;
      void smartTube.queueVideo({
        videoId: tvLink.videoId,
        itemId: s.linked_entry_id ?? null,
        title: plainTitle,
        channel: meta.linkedFeedLabel || meta.cleanAuthor || s.domain || null,
      });
    },
  });
  const handlePrimaryClick = (e: MouseEvent): void => {
    if (!isUnmodifiedPrimaryClick(e)) return;
    tvLink.onclick?.(e);
    onOpenStory(story, { wasCast: e.defaultPrevented });
  };

  return {
    dearrow: dearrowState,
    displayTitle: dearrowState.title,
    meta,
    tvLink,
    menuActions,
    handlePrimaryClick,
  };
}
