import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import type { Item } from '../api/types';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { player } from '../stores/player.svelte';
import { toast } from '../stores/toast.svelte';
import {
  dismissItem,
  finishItem,
  restoreItem,
  toggleItemQueue,
  toggleItemStar,
  unfinishItem,
} from './itemActions';

const SAMPLE_ITEM: Item = {
  id: 'item-1',
  feed_id: 'feed-1',
  feed_title: 'Systems Blog',
  feed_url: 'https://systems.example/rss',
  feed_thumbnail_url: null,
  feed_show_in_inbox: true,
  title: 'On Distributed Consensus',
  url: 'https://systems.example/consensus',
  author: 'Alice',
  summary: 'Summary',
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

describe('itemActions helpers', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('toggles star optimistically and reverts on failure', async () => {
    const onOptimistic = vi.fn();
    const onSuccess = vi.fn();
    const onRevert = vi.fn();
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValueOnce({});

    expect(await toggleItemStar(SAMPLE_ITEM, { onOptimistic, onSuccess, onRevert })).toBe(true);
    expect(onOptimistic).toHaveBeenCalledWith(true);
    expect(onSuccess).toHaveBeenCalledWith(true);
    expect(onRevert).not.toHaveBeenCalled();

    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);
    patchSpy.mockRejectedValueOnce(new ApiError({ status: 500, message: 'Boom' }));
    expect(await toggleItemStar(SAMPLE_ITEM, { onOptimistic, onSuccess, onRevert })).toBe(false);
    expect(onRevert).toHaveBeenCalledWith(false);
    expect(toastSpy).toHaveBeenCalledWith('Boom', { isError: true });
  });

  it('toggles queue, dismisses with undo, restores, and finishes cleanly', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValue({});
    const pruneSpy = vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

    const onChanged = vi.fn();
    expect(await toggleItemQueue(SAMPLE_ITEM, { onChanged })).toBe(true);
    expect(onChanged).toHaveBeenCalledWith(true);
    expect(postSpy).toHaveBeenCalledWith(expect.stringContaining('/api/v1/catalog/lists/'), {
      entry_id: 'item-1',
    });

    // Video items also announce unified Queue (never "Video Queue")
    const videoItem: Item = {
      ...SAMPLE_ITEM,
      id: 'vid-q-1',
      title: 'Systems Talk',
      entry_kind: 'video',
      content_type: 'video',
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    };
    expect(await toggleItemQueue(videoItem)).toBe(true);
    expect(toastSpy).toHaveBeenLastCalledWith(
      "Added 'Systems Talk' to Queue",
      expect.objectContaining({ onUndo: expect.any(Function) }),
    );

    const onRemoved = vi.fn();
    expect(await dismissItem(SAMPLE_ITEM, { onRemoved })).toBe(true);
    expect(pruneSpy).toHaveBeenCalledWith('item-1');
    expect(onRemoved).toHaveBeenCalledTimes(1);

    const onRestored = vi.fn();
    expect(await restoreItem(SAMPLE_ITEM, { onRestored })).toBe(true);
    expect(onRestored).toHaveBeenCalledTimes(1);
    expect(toastSpy).toHaveBeenLastCalledWith('Put back to Inbox');

    expect(await restoreItem({ id: 'saved-1', feed_id: null })).toBe(true);
    expect(toastSpy).toHaveBeenLastCalledWith('Put back to Queue');

    postSpy.mockResolvedValueOnce({ rank_slug: 'articles' });
    const onFinishedRankTarget = vi.fn();
    expect(await finishItem(SAMPLE_ITEM, { queueMode: true, onFinishedRankTarget })).toBe(true);
    expect(onFinishedRankTarget).toHaveBeenCalledWith({
      rankSlug: 'articles',
      focusId: 'item-1',
    });
    expect(deleteSpy).not.toHaveBeenCalled();
    expect(toastSpy).toHaveBeenCalled();
  });

  it('prefers server-provided titlePlain in toast titles and falls back to item.title', async () => {
    vi.spyOn(api, 'post').mockResolvedValue({});
    vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

    const richItem: Item = {
      ...SAMPLE_ITEM,
      title: '<i>Nature</i> &mdash; $o(n)$ for Costs $5 and $10',
    };
    await dismissItem(richItem, {
      titlePlain: 'Nature — o(n) for Costs $5 and $10',
    });
    expect(toastSpy).toHaveBeenLastCalledWith(
      "Dismissed 'Nature — o(n) for Costs $5 and $10'",
      expect.any(Object),
    );
  });

  it('refreshes audioQueue and uses rank_entry_id when finishing or dismissing linked items', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});
    const pruneSpy = vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const loadQueueSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(toast, 'show').mockReturnValue(1);

    const linkedVideo: Item = {
      ...SAMPLE_ITEM,
      id: 'yt-1',
      entry_kind: 'video',
      content_type: 'video',
      linked_count: 1,
      has_linked_audio: true,
    };

    postSpy.mockResolvedValueOnce({
      rank_slug: 'podcast_episodes',
      rank_entry_id: 'pod-1',
    });
    const onFinishedRankTarget = vi.fn();
    expect(await finishItem(linkedVideo, { queueMode: true, onFinishedRankTarget })).toBe(true);
    expect(pruneSpy).toHaveBeenCalledWith('yt-1');
    expect(loadQueueSpy).toHaveBeenCalledWith(true);
    expect(onFinishedRankTarget).toHaveBeenCalledWith({
      rankSlug: 'podcast_episodes',
      focusId: 'pod-1',
    });

    loadQueueSpy.mockClear();
    expect(await dismissItem(linkedVideo)).toBe(true);
    expect(loadQueueSpy).toHaveBeenCalledWith(true);

    // Rebroadcast episodes without simulcast links must also refresh audioQueue on finish/dismiss.
    const rebroadcastItem: Item = {
      ...SAMPLE_ITEM,
      id: 'pod-reb-2',
      entry_kind: 'podcast_episode',
      content_type: 'audio',
      linked_count: 0,
      has_linked_audio: false,
      is_rebroadcast: true,
      rebroadcast_edition_count: 2,
    };
    loadQueueSpy.mockClear();
    postSpy.mockResolvedValueOnce({});
    expect(await finishItem(rebroadcastItem)).toBe(true);
    expect(loadQueueSpy).toHaveBeenCalledWith(true);

    loadQueueSpy.mockClear();
    expect(await dismissItem(rebroadcastItem)).toBe(true);
    expect(loadQueueSpy).toHaveBeenCalledWith(true);
  });

  it('unfinishItem prompts confirmation with triggerEl, respects onRequestStart, and handles audioQueue/errors', async () => {
    const confirmSpy = vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(false);
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});
    const loadQueueSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);
    const onUnfinished = vi.fn();
    const triggerEl = {} as HTMLElement;

    expect(await unfinishItem(SAMPLE_ITEM, { triggerEl, onUnfinished })).toBe(false);
    expect(confirmSpy).toHaveBeenCalledWith(expect.objectContaining({ triggerEl }));
    expect(postSpy).not.toHaveBeenCalled();
    expect(onUnfinished).not.toHaveBeenCalled();

    // Bails when onRequestStart returns false
    confirmSpy.mockResolvedValueOnce(true);
    expect(
      await unfinishItem(SAMPLE_ITEM, {
        onRequestStart: () => false,
        onUnfinished,
      }),
    ).toBe(false);
    expect(postSpy).not.toHaveBeenCalled();

    // Plain unlinked item does not reload audioQueue
    confirmSpy.mockResolvedValueOnce(true);
    const onRequestEnd = vi.fn();
    expect(await unfinishItem(SAMPLE_ITEM, { onUnfinished, onRequestEnd })).toBe(true);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/item-1/unfinish', { requeue: true });
    expect(loadQueueSpy).not.toHaveBeenCalled();
    expect(onUnfinished).toHaveBeenCalledTimes(1);
    expect(onRequestEnd).toHaveBeenCalledTimes(1);
    expect(toastSpy).toHaveBeenCalledWith('Marked unfinished');

    // Linked / rebroadcast items reload audioQueue
    confirmSpy.mockResolvedValueOnce(true);
    expect(await unfinishItem({ ...SAMPLE_ITEM, has_linked_audio: true })).toBe(true);
    expect(loadQueueSpy).toHaveBeenCalledWith(true);

    loadQueueSpy.mockClear();
    confirmSpy.mockResolvedValueOnce(true);
    expect(await unfinishItem({ ...SAMPLE_ITEM, is_rebroadcast: true })).toBe(true);
    expect(loadQueueSpy).toHaveBeenCalledWith(true);

    // ApiError and non-ApiError rejections show proper error toasts and still invoke onRequestEnd
    confirmSpy.mockResolvedValueOnce(true);
    postSpy.mockRejectedValueOnce(new ApiError({ status: 400, message: 'Cannot unfinish' }));
    expect(await unfinishItem(SAMPLE_ITEM, { onUnfinished, onRequestEnd })).toBe(false);
    expect(toastSpy).toHaveBeenLastCalledWith('Cannot unfinish', { isError: true });
    expect(onRequestEnd).toHaveBeenCalledTimes(2);

    confirmSpy.mockResolvedValueOnce(true);
    postSpy.mockRejectedValueOnce(new Error('network down'));
    expect(await unfinishItem(SAMPLE_ITEM)).toBe(false);
    expect(toastSpy).toHaveBeenLastCalledWith('Unable to mark item unfinished.', { isError: true });
  });

  it('stops active playback when dismissing or finishing the playing episode (including linked finish target)', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});
    vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(toast, 'show').mockReturnValue(1);
    const stopSpy = vi.spyOn(player, 'stopIfMatches').mockReturnValue(true);

    expect(await dismissItem(SAMPLE_ITEM)).toBe(true);
    expect(stopSpy).toHaveBeenCalledWith('item-1');

    stopSpy.mockClear();
    postSpy.mockResolvedValueOnce({ rank_slug: 'podcast_episodes', rank_entry_id: 'pod-1' });
    expect(await finishItem({ ...SAMPLE_ITEM, id: 'yt-1', has_linked_audio: true })).toBe(true);
    expect(stopSpy).toHaveBeenCalledWith(['yt-1', 'pod-1']);
  });
});
