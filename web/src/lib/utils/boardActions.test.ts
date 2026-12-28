import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  WANT_TO_WATCH_VIDEOS_SLUG,
  type BoardItemView,
  type BoardPromoteViewResponse,
  type Item,
} from '../api/types';
import { toast } from '../stores/toast.svelte';
import {
  deriveBoardStoryMeta,
  toggleBoardStoryQueue,
  toggleBoardStoryStar,
} from './boardActions';

const SAMPLE_ITEM: Item = {
  id: 'entry-1',
  feed_id: null,
  feed_title: null,
  feed_url: null,
  feed_thumbnail_url: null,
  feed_show_in_inbox: true,
  title: 'Writing a Compiler in Rust',
  url: 'https://example.com/compiler',
  author: 'Alice',
  summary: null,
  content_html: null,
  content_type: 'article',
  entry_kind: 'article',
  status: 'unread',
  inbox_state: 'unread',
  is_favorite: false,
  is_finished: false,
  in_want_to_read: false,
  read_progress: 0,
  read_at: null,
  interaction_updated_at: null,
  thumbnail_media_id: null,
  duration: null,
  audio_url: null,
  video_url: null,
  thumbnail_url: null,
  published_at: '2026-10-01T00:00:00Z',
  created_at: '2026-10-01T00:00:00Z',
  tag_names: [],
  discussions: [],
  linked_count: 0,
  has_linked_audio: false,
  has_linked_video: false,
  is_rebroadcast: false,
  is_updated_rebroadcast: false,
  rebroadcast_edition_count: 0,
};

const SAMPLE_STORY: BoardItemView = {
  board_id: 'board-1',
  external_id: 'hn-42',
  rank: 1,
  title: 'Writing a Compiler in Rust',
  title_html: 'Writing a Compiler in Rust',
  url: 'https://example.com/compiler',
  discussion_url: 'https://news.ycombinator.com/item?id=42',
  author: 'alice',
  domain: 'example.com',
  published_at: '2026-10-01T00:00:00Z',
  score: 120,
  comment_count: 45,
  summary: null,
  self_text_html: null,
  thumbnail_url: null,
  fetched_at: '2026-10-01T00:00:00Z',
  is_seen: false,
  seen_at: null,
  is_dismissed: false,
  dismissed_at: null,
  linked_entry_id: null,
  in_want_to_read: false,
  is_favorite: false,
  is_finished: false,
  linked_feed_id: null,
  linked_feed_title: null,
  linked_inbox_state: null,
  linked_read_progress: 0,
  dismissed_in_feed: false,
};

function promoteResponse(overrides: Partial<Item> = {}): BoardPromoteViewResponse {
  const item: Item = { ...SAMPLE_ITEM, ...overrides };
  return {
    result: {
      entry_id: item.id,
      item,
      board_item: { ...SAMPLE_STORY, linked_entry_id: item.id },
    },
    board_item_title_plain: item.title,
    board_item_favicon_candidates: ['https://example.com/favicon.ico'],
    rank_slug: null,
  };
}

describe('boardActions helpers', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  describe('deriveBoardStoryMeta', () => {
    it('derives labels, progress thresholds, sleeve subtitle, and SmartTube cast target', () => {
      const now = Date.parse('2026-10-01T02:00:00Z');
      const linkedMeta = deriveBoardStoryMeta(
        {
          ...SAMPLE_STORY,
          linked_entry_id: 'entry-9',
          linked_feed_id: 'feed-3',
          linked_feed_title: '  Systems Blog  ',
          author: '  alice  ',
          linked_read_progress: 0.426,
        },
        'Writing a Compiler in Rust',
        now,
      );

      expect(linkedMeta.linkedFeedLabel).toBe('Systems Blog');
      expect(linkedMeta.cleanAuthor).toBe('alice');
      expect(linkedMeta.discHref).toBe('https://news.ycombinator.com/item?id=42');
      expect(linkedMeta.isInFeed).toBe(true);
      expect(linkedMeta.showProgress).toBe(true);
      expect(linkedMeta.progressPct).toBe(43);
      expect(linkedMeta.sourceLabel).toBe('Systems Blog');
      expect(linkedMeta.ageText).toBe('2h ago');
      expect(linkedMeta.sleeveSubtitle).toBe('120 pts · 45 comments · 2h ago');
      expect(linkedMeta.tvCastTarget).toEqual({
        url: SAMPLE_STORY.url,
        itemId: 'entry-9',
        title: 'Writing a Compiler in Rust',
        channel: 'Systems Blog',
        readProgress: 0.426,
        preferServerResume: true,
      });

      // Finished stories suppress progress bars; unsafe discussion links are stripped; fallback sourceLabel is Hacker News.
      const fallbackMeta = deriveBoardStoryMeta(
        {
          ...SAMPLE_STORY,
          discussion_url: 'javascript:alert(1)',
          domain: null,
          author: '   ',
          score: null,
          comment_count: null,
          published_at: null,
          is_finished: true,
          linked_read_progress: 0.5,
        },
        'Ask HN: Demo',
        now,
      );

      expect(fallbackMeta.discHref).toBeNull();
      expect(fallbackMeta.isInFeed).toBe(false);
      expect(fallbackMeta.showProgress).toBe(false);
      expect(fallbackMeta.progressPct).toBe(0);
      expect(fallbackMeta.ageText).toBe('');
      expect(fallbackMeta.sourceLabel).toBe('Hacker News');
      expect(fallbackMeta.sleeveSubtitle).toBe('');
      expect(fallbackMeta.tvCastTarget).toEqual({
        url: SAMPLE_STORY.url,
        itemId: null,
        title: 'Ask HN: Demo',
        channel: null,
        readProgress: 0.5,
        preferServerResume: false,
      });
    });
  });

  describe('toggleBoardStoryStar', () => {
    it('promotes an unlinked story on star and reverts with toast on failure', async () => {
      const promoted = promoteResponse({ is_favorite: true });
      const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(promoted);
      const onOptimistic = vi.fn();
      const onPromoted = vi.fn();
      const onRevert = vi.fn();

      expect(
        await toggleBoardStoryStar('board-1', SAMPLE_STORY, {
          onOptimistic,
          onPromoted,
          onRevert,
        }),
      ).toBe(true);
      expect(onOptimistic).toHaveBeenCalledWith(true);
      expect(postSpy).toHaveBeenCalledWith('/api/v1/boards/board-1/items/hn-42/promote-view', {
        action: 'star',
      });
      expect(onPromoted).toHaveBeenCalledWith(promoted);
      expect(onRevert).not.toHaveBeenCalled();

      const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);
      postSpy.mockRejectedValueOnce(new ApiError({ status: 500, message: 'Star failed' }));
      expect(
        await toggleBoardStoryStar('board-1', SAMPLE_STORY, {
          onOptimistic,
          onPromoted,
          onRevert,
        }),
      ).toBe(false);
      expect(onRevert).toHaveBeenCalledWith(false);
      expect(toastSpy).toHaveBeenCalledWith('Star failed', { isError: true });
    });

    it('patches an already-linked story and respects explicit linkedEntryId override', async () => {
      const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue({});
      const onUpdated = vi.fn();

      const linkedStory: BoardItemView = {
        ...SAMPLE_STORY,
        linked_entry_id: 'entry-1',
        is_favorite: true,
      };
      expect(await toggleBoardStoryStar('board-1', linkedStory, { onUpdated })).toBe(true);
      expect(patchSpy).toHaveBeenCalledWith('/api/v1/items/entry-1', { is_favorite: false });
      expect(onUpdated).toHaveBeenCalledWith(false);

      patchSpy.mockClear();
      onUpdated.mockClear();
      expect(
        await toggleBoardStoryStar('board-1', SAMPLE_STORY, {
          linkedEntryId: 'entry-override',
          onUpdated,
        }),
      ).toBe(true);
      expect(patchSpy).toHaveBeenCalledWith('/api/v1/items/entry-override', { is_favorite: true });
      expect(onUpdated).toHaveBeenCalledWith(true);
    });

    it('shows fallback error message for non-ApiError rejections', async () => {
      vi.spyOn(api, 'post').mockRejectedValueOnce(new Error('network down'));
      const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

      expect(await toggleBoardStoryStar('board-1', SAMPLE_STORY)).toBe(false);
      expect(toastSpy).toHaveBeenCalledWith('Unable to update star.', { isError: true });
    });
  });

  describe('toggleBoardStoryQueue', () => {
    it('promotes to Queue with clamped titled toast and working undo callback', async () => {
      const promoted = promoteResponse({ in_want_to_read: true });
      const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(promoted);
      const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce({});
      let capturedUndo: (() => void | Promise<void>) | undefined;
      const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
        capturedUndo = opts?.onUndo;
        return 1;
      });
      const onOptimistic = vi.fn();
      const onPromoted = vi.fn();
      const onUndo = vi.fn();

      const longTitle = 'A Very Long Technical Story Title That Exceeds Forty-Eight Characters Easily';
      expect(
        await toggleBoardStoryQueue('board-1', SAMPLE_STORY, {
          toastTitle: longTitle,
          undoAdd: true,
          onOptimistic,
          onPromoted,
          onUndo,
        }),
      ).toBe(true);

      expect(onOptimistic).toHaveBeenCalledWith(true);
      expect(postSpy).toHaveBeenCalledWith('/api/v1/boards/board-1/items/hn-42/promote-view', {
        action: 'queue',
      });
      expect(onPromoted).toHaveBeenCalledWith(promoted);
      expect(toastSpy).toHaveBeenCalledWith(
        "Added 'A Very Long Technical Story Title That Exceeds F…' to Queue",
        expect.objectContaining({ onUndo: expect.any(Function) }),
      );

      await capturedUndo?.();
      expect(deleteSpy).toHaveBeenCalledWith(
        `/api/v1/catalog/lists/${WANT_TO_READ_COLLECTION_ID}/entries/entry-1`,
      );
      expect(onUndo).toHaveBeenCalledWith(false);
    });

    it('announces Video Queue and omits undo when undoAdd is not set', async () => {
      const videoStory: BoardItemView = {
        ...SAMPLE_STORY,
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      };
      const promoted = promoteResponse({
        url: videoStory.url,
        content_type: 'video',
        entry_kind: 'video',
        in_want_to_read: true,
      });
      vi.spyOn(api, 'post').mockResolvedValueOnce(promoted);
      const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

      expect(await toggleBoardStoryQueue('board-1', videoStory)).toBe(true);
      expect(toastSpy).toHaveBeenCalledWith('Added to Video Queue');
    });

    it('removes a queued linked video story with 404 fallback and supports undo re-promote', async () => {
      const queuedStory: BoardItemView = {
        ...SAMPLE_STORY,
        linked_entry_id: 'entry-vid',
        in_want_to_read: true,
      };
      const deleteSpy = vi
        .spyOn(api, 'delete')
        .mockRejectedValueOnce(new ApiError({ status: 404, message: 'Not found' }))
        .mockResolvedValueOnce({});
      const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(promoteResponse());
      let capturedUndo: (() => void | Promise<void>) | undefined;
      const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
        capturedUndo = opts?.onUndo;
        return 1;
      });
      const onRemoved = vi.fn();
      const onUndo = vi.fn();

      expect(
        await toggleBoardStoryQueue('board-1', queuedStory, {
          linkedEntry: { content_type: 'video', entry_kind: 'video' },
          onRemoved,
          onUndo,
        }),
      ).toBe(true);

      expect(deleteSpy).toHaveBeenNthCalledWith(
        1,
        `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_WATCH_VIDEOS_SLUG)}/entries/entry-vid`,
      );
      expect(deleteSpy).toHaveBeenNthCalledWith(
        2,
        `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_READ_SLUG)}/entries/entry-vid`,
      );
      expect(onRemoved).toHaveBeenCalledTimes(1);
      expect(toastSpy).toHaveBeenCalledWith(
        'Removed from Queue',
        expect.objectContaining({ onUndo: expect.any(Function) }),
      );

      await capturedUndo?.();
      expect(postSpy).toHaveBeenCalledWith('/api/v1/boards/board-1/items/hn-42/promote-view', {
        action: 'queue',
      });
      expect(onUndo).toHaveBeenCalledWith(true);
    });

    it('reverts and shows error toast when queue mutation fails', async () => {
      vi.spyOn(api, 'post').mockRejectedValueOnce(
        new ApiError({ status: 503, message: 'Queue unavailable' }),
      );
      const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);
      const onOptimistic = vi.fn();
      const onRevert = vi.fn();

      expect(
        await toggleBoardStoryQueue('board-1', SAMPLE_STORY, { onOptimistic, onRevert }),
      ).toBe(false);
      expect(onOptimistic).toHaveBeenCalledWith(true);
      expect(onRevert).toHaveBeenCalledWith(false);
      expect(toastSpy).toHaveBeenCalledWith('Queue unavailable', { isError: true });
    });
  });
});
