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
import { confirmDialog } from '../stores/confirm.svelte';
import { toast } from '../stores/toast.svelte';
import {
  buildBoardStoryMenuActions,
  deriveBoardStoryMeta,
  finishBoardStory,
  toggleBoardStoryQueue,
  toggleBoardStoryStar,
  unfinishBoardStory,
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

  describe('finishBoardStory & unfinishBoardStory', () => {
    it('promotes a story with finish action, supports Undo (including queued non-feed & feed-linked requeue), and reverts on error', async () => {
      const promoted = promoteResponse({ is_finished: true, in_want_to_read: false });
      const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(promoted);
      let capturedUndo: (() => void | Promise<void>) | undefined;
      const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
        capturedUndo = opts?.onUndo;
        return 1;
      });
      const onOptimistic = vi.fn();
      const onPromoted = vi.fn();
      const onUndo = vi.fn();
      const onRevert = vi.fn();
      const wrapUndo = vi.fn(async (run: () => Promise<void>) => {
        await run();
      });

      expect(
        await finishBoardStory('board-1', SAMPLE_STORY, {
          toastTitle: SAMPLE_STORY.title,
          restoreQueueOnUndo: true,
          wrapUndo,
          onOptimistic,
          onPromoted,
          onUndo,
          onRevert,
        }),
      ).toBe(true);

      expect(onOptimistic).toHaveBeenCalledTimes(1);
      expect(postSpy).toHaveBeenCalledWith('/api/v1/boards/board-1/items/hn-42/promote-view', {
        action: 'finish',
      });
      expect(onPromoted).toHaveBeenCalledWith(promoted);
      expect(toastSpy).toHaveBeenCalledWith(
        "Marked 'Writing a Compiler in Rust' finished & logged to Diary",
        expect.objectContaining({ onUndo: expect.any(Function) }),
      );

      // Non-feed queued story passes requeue: true on Undo and runs inside wrapUndo
      postSpy.mockResolvedValueOnce({});
      await capturedUndo?.();
      expect(wrapUndo).toHaveBeenCalledTimes(1);
      expect(postSpy).toHaveBeenLastCalledWith('/api/v1/items/entry-1/unfinish', { requeue: true });
      expect(onUndo).toHaveBeenCalledWith({ queueRestored: true });

      // Feed-linked queued story calls unfinish(requeue: false) + local addItemToQueue
      const linkedPromoted = promoteResponse({
        id: 'entry-feed-1',
        feed_id: 'feed-1',
        is_finished: true,
        in_want_to_read: false,
      });
      postSpy.mockResolvedValueOnce(linkedPromoted);
      expect(
        await finishBoardStory('board-1', SAMPLE_STORY, {
          restoreQueueOnUndo: true,
          onUndo,
        }),
      ).toBe(true);
      postSpy.mockResolvedValueOnce({});
      postSpy.mockResolvedValueOnce({});
      await capturedUndo?.();
      expect(postSpy).toHaveBeenCalledWith('/api/v1/items/entry-feed-1/unfinish', {
        requeue: false,
      });
      expect(postSpy).toHaveBeenLastCalledWith(
        `/api/v1/catalog/lists/${WANT_TO_READ_COLLECTION_ID}/entries`,
        { entry_id: 'entry-feed-1' },
      );
      expect(onUndo).toHaveBeenLastCalledWith({ queueRestored: true });

      // If secondary re-queue fails after unfinish succeeds, onUndo still runs with queueRestored: false
      postSpy.mockResolvedValueOnce(linkedPromoted);
      expect(
        await finishBoardStory('board-1', SAMPLE_STORY, {
          restoreQueueOnUndo: true,
          onUndo,
        }),
      ).toBe(true);
      postSpy.mockResolvedValueOnce({});
      postSpy.mockRejectedValueOnce(new Error('queue add failed'));
      await capturedUndo?.();
      expect(onUndo).toHaveBeenLastCalledWith({ queueRestored: false });
      expect(toastSpy).toHaveBeenLastCalledWith(
        'Marked unfinished, but could not restore Queue membership.',
        { isError: true },
      );

      // ApiError and non-ApiError rejections revert and toast
      postSpy.mockRejectedValueOnce(new ApiError({ status: 500, message: 'Finish failed' }));
      expect(
        await finishBoardStory('board-1', SAMPLE_STORY, { onRevert }),
      ).toBe(false);
      expect(onRevert).toHaveBeenCalledTimes(1);
      expect(toastSpy).toHaveBeenLastCalledWith('Finish failed', { isError: true });

      postSpy.mockRejectedValueOnce(new Error('offline'));
      expect(await finishBoardStory('board-1', SAMPLE_STORY)).toBe(false);
      expect(toastSpy).toHaveBeenLastCalledWith('Unable to mark story finished.', {
        isError: true,
      });
    });

    it('uses watched wording for video stories and handles unfinishBoardStory guards, triggerEl, and errors', async () => {
      const videoStory: BoardItemView = {
        ...SAMPLE_STORY,
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      };
      const promoted = promoteResponse({
        url: videoStory.url,
        content_type: 'video',
        entry_kind: 'video',
        is_finished: true,
      });
      const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(promoted);
      const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

      expect(await finishBoardStory('board-1', videoStory, { toastTitle: 'Great Talk' })).toBe(true);
      expect(toastSpy).toHaveBeenCalledWith(
        "Marked 'Great Talk' watched & logged to Diary",
        expect.any(Object),
      );

      // Unlinked story returns false without prompting
      const confirmSpy = vi.spyOn(confirmDialog, 'ask');
      expect(await unfinishBoardStory(SAMPLE_STORY)).toBe(false);
      expect(confirmSpy).not.toHaveBeenCalled();

      // Declining confirmation skips API call and forwards triggerEl
      const triggerEl = {} as HTMLElement;
      const linkedFinished: BoardItemView = {
        ...SAMPLE_STORY,
        linked_entry_id: 'entry-1',
        is_finished: true,
      };
      confirmSpy.mockResolvedValueOnce(false);
      expect(await unfinishBoardStory(linkedFinished, { triggerEl })).toBe(false);
      expect(confirmSpy).toHaveBeenCalledWith(expect.objectContaining({ triggerEl }));
      expect(postSpy).toHaveBeenCalledTimes(1);

      // onRequestStart returning false aborts without API call
      confirmSpy.mockResolvedValueOnce(true);
      expect(
        await unfinishBoardStory(linkedFinished, { onRequestStart: () => false }),
      ).toBe(false);
      expect(postSpy).toHaveBeenCalledTimes(1);

      // Confirming with explicit linkedEntryId override calls unfinish(requeue: false)
      confirmSpy.mockResolvedValueOnce(true);
      postSpy.mockResolvedValueOnce({});
      const onUnfinished = vi.fn();
      const onRequestEnd = vi.fn();
      expect(
        await unfinishBoardStory(SAMPLE_STORY, {
          linkedEntryId: 'entry-override',
          onUnfinished,
          onRequestEnd,
        }),
      ).toBe(true);
      expect(postSpy).toHaveBeenLastCalledWith('/api/v1/items/entry-override/unfinish', {
        requeue: false,
      });
      expect(onUnfinished).toHaveBeenCalledTimes(1);
      expect(onRequestEnd).toHaveBeenCalledTimes(1);
      expect(toastSpy).toHaveBeenLastCalledWith('Marked unfinished');

      // Error handling
      confirmSpy.mockResolvedValueOnce(true);
      postSpy.mockRejectedValueOnce(new Error('network error'));
      expect(await unfinishBoardStory(linkedFinished, { onRequestEnd })).toBe(false);
      expect(toastSpy).toHaveBeenLastCalledWith('Unable to mark story unfinished.', {
        isError: true,
      });
      expect(onRequestEnd).toHaveBeenCalledTimes(2);
    });
  });

  describe('buildBoardStoryMenuActions', () => {
    it('builds finish, unfinish, TV cast, discussion, and open original actions across edge cases', () => {
      const articleMenu = buildBoardStoryMenuActions({
        story: SAMPLE_STORY,
        readerHref: '/boards/board-1/read/hn-42',
        tvCast: { canCast: false },
        busy: true,
        includeDiscussion: true,
        onFinish: () => {},
        onUnfinish: () => {},
      });
      expect(articleMenu.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
        'Mark finished',
        '---',
        'Open discussion (45 comments)',
        'Open original',
      ]);
      expect(articleMenu[0]).toMatchObject({ kind: 'button', disabled: true });

      // Self-post where url === discussion_url omits redundant Open original
      const selfPostMenu = buildBoardStoryMenuActions({
        story: {
          ...SAMPLE_STORY,
          url: SAMPLE_STORY.discussion_url!,
          linked_entry_id: 'entry-1',
          is_finished: true,
        },
        readerHref: '/boards/board-1/read/hn-42',
        tvCast: { canCast: false },
        onFinish: () => {},
        onUnfinish: () => {},
      });
      expect(selfPostMenu.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
        'Undo finished',
      ]);
      expect(selfPostMenu[0]).toMatchObject({ kind: 'button', restoreFocus: false });

      // Finished without linked_entry_id omits Undo finished; unsafe URL omits Open original; null comment_count omits "(discuss)"
      const unlinkedFinishedMenu = buildBoardStoryMenuActions({
        story: {
          ...SAMPLE_STORY,
          url: 'javascript:alert(1)',
          comment_count: null,
          linked_entry_id: null,
          is_finished: true,
        },
        readerHref: '/boards/board-1/read/hn-42',
        tvCast: { canCast: true, deviceName: '   ', videoId: null },
        includeDiscussion: true,
        onFinish: () => {},
        onUnfinish: () => {},
      });
      expect(unlinkedFinishedMenu.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
        '---',
        'Details',
        'Open discussion',
      ]);

      // Castable YouTube video with blank deviceName falls back to 'TV'
      const videoMenu = buildBoardStoryMenuActions({
        story: {
          ...SAMPLE_STORY,
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        },
        readerHref: '/boards/board-1/read/hn-42',
        tvCast: { canCast: true, deviceName: '   ', videoId: 'dQw4w9WgXcQ' },
        onFinish: () => {},
        onQueueOnTv: () => {},
      });
      expect(videoMenu.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
        'Mark watched',
        '---',
        'Queue on TV',
        '---',
        'Details',
        'Open original',
      ]);
    });
  });
});
