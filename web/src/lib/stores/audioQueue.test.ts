import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import type { AudioQueueResponse, Item } from '../api/types';
import { isPlayableAudioItem } from '../utils/audio';
import { audioQueue } from './audioQueue.svelte';
import { toast } from './toast.svelte';

function makeEpisode(id: string, title: string, duration = 1800, readProgress = 0): Item {
  return {
    id,
    entry_kind: 'podcast_episode',
    feed_id: 'feed-1',
    feed_url: 'https://podcast.example/feed.xml',
    feed_site_url: null,
    feed_title: 'Example Show',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    url: `https://podcast.example/episodes/${id}`,
    title,
    author: 'Host',
    summary: null,
    content_html: null,
    content_type: 'audio',
    published_at: '2026-05-01T10:00:00Z',
    thumbnail_url: null,
    audio_url: `https://cdn.example/${id}.mp3`,
    duration,
    status: 'unread',
    inbox_state: 'unread',
    is_favorite: false,
    is_finished: false,
    in_want_to_read: false,
    read_progress: readProgress,
    read_at: null,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    created_at: '2026-05-01T10:00:00Z',
  };
}

function makeQueueResponse(
  items: Item[],
  titleHtml?: Record<string, string>,
  titlePlain?: Record<string, string>,
  faviconCandidates?: Record<string, string[]>,
): AudioQueueResponse {
  const total = items.reduce((sum, i) => sum + (i.duration ?? 0), 0);
  const remaining = items.reduce(
    (sum, i) => sum + Math.round((i.duration ?? 0) * (1 - i.read_progress)),
    0,
  );
  return {
    items,
    ...(titleHtml ? { title_html: titleHtml } : {}),
    ...(titlePlain ? { title_plain: titlePlain } : {}),
    ...(faviconCandidates ? { favicon_candidates: faviconCandidates } : {}),
    total_count: items.length,
    total_duration_secs: total,
    remaining_duration_secs: remaining,
  };
}

describe('AudioQueueStore', () => {
  const ep1 = makeEpisode('ep-1', 'Episode One', 1800, 0.5);
  const ep2 = makeEpisode('ep-2', 'Episode Two', 2400, 0);
  const ep3 = makeEpisode('ep-3', 'Episode Three', 1200, 0);

  beforeEach(() => {
    audioQueue.reset();
    toast.items = [];
  });

  afterEach(() => {
    audioQueue.reset();
    toast.items = [];
    vi.restoreAllMocks();
  });

  it('loads the queue, deduplicates concurrent loads, and computes nextAfter accurately', async () => {
    let resolveFetch: ((v: AudioQueueResponse) => void) | null = null;
    const getSpy = vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<AudioQueueResponse>((resolve) => {
          resolveFetch = resolve;
        }),
    );

    const p1 = audioQueue.load();
    const p2 = audioQueue.load();
    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(audioQueue.loading).toBe(true);

    resolveFetch!(makeQueueResponse([ep1, ep2, ep3]));
    await Promise.all([p1, p2]);

    expect(audioQueue.loaded).toBe(true);
    expect(audioQueue.loading).toBe(false);
    expect(audioQueue.count).toBe(3);
    expect(audioQueue.remainingDurationSecs).toBe(4500);
    expect(audioQueue.has('ep-2')).toBe(true);
    expect(audioQueue.has('ep-missing')).toBe(false);

    // nextAfter behavior (including wrap-around on multi-item queue)
    expect(audioQueue.nextAfter(null)?.id).toBe('ep-1');
    expect(audioQueue.nextAfter('not-in-queue')?.id).toBe('ep-1');
    expect(audioQueue.nextAfter('ep-1')?.id).toBe('ep-2');
    expect(audioQueue.nextAfter('ep-2')?.id).toBe('ep-3');
    expect(audioQueue.nextAfter('ep-3')?.id).toBe('ep-1');

    // Single-item queue does not wrap around onto itself
    vi.spyOn(api, 'get').mockResolvedValueOnce(makeQueueResponse([ep1]));
    await audioQueue.load(true);
    expect(audioQueue.nextAfter('ep-1')).toBeNull();
  });

  it('adds episodes with top, next, and end placement and surfaces clear toasts', async () => {
    const postSpy = vi
      .spyOn(api, 'post')
      .mockResolvedValueOnce(makeQueueResponse([ep1]))
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep2]))
      .mockResolvedValueOnce(makeQueueResponse([ep3, ep1, ep2]));

    await expect(audioQueue.add('ep-1', 'end', null)).resolves.toBe(true);
    expect(postSpy).toHaveBeenNthCalledWith(1, '/api/v1/audio-queue/items', {
      entry_id: 'ep-1',
      placement: 'end',
      active_entry_id: null,
    });
    expect(toast.items.at(-1)?.message).toBe('Added to Up Next');

    await expect(audioQueue.add('ep-2', 'next', 'ep-1')).resolves.toBe(true);
    expect(postSpy).toHaveBeenNthCalledWith(2, '/api/v1/audio-queue/items', {
      entry_id: 'ep-2',
      placement: 'next',
      active_entry_id: 'ep-1',
    });
    expect(toast.items.at(-1)?.message).toBe('Playing next');

    await expect(audioQueue.add('ep-3', 'top', 'ep-1')).resolves.toBe(true);
    expect(postSpy).toHaveBeenNthCalledWith(3, '/api/v1/audio-queue/items', {
      entry_id: 'ep-3',
      placement: 'top',
      active_entry_id: 'ep-1',
    });
    expect(toast.items.at(-1)?.message).toBe('Moved to top of Up Next');
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-3', 'ep-1', 'ep-2']);
  });

  it('optimistically removes with rollback on error and restores previous position on Undo', async () => {
    vi.spyOn(api, 'get').mockResolvedValueOnce(makeQueueResponse([ep1, ep2, ep3]));
    await audioQueue.load();

    // Error triggers rollback
    const deleteSpy = vi
      .spyOn(api, 'delete')
      .mockRejectedValueOnce(new ApiError({ status: 500, message: 'Server error' }));
    await expect(audioQueue.remove('ep-2')).resolves.toBe(false);
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-1', 'ep-2', 'ep-3']);
    expect(toast.items.at(-1)?.isError).toBe(true);

    // Successful removal + Undo restores ep-2 at index 1
    deleteSpy.mockResolvedValueOnce(makeQueueResponse([ep1, ep3]));
    const postSpy = vi
      .spyOn(api, 'post')
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep3, ep2]));
    const putSpy = vi
      .spyOn(api, 'put')
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep2, ep3]));

    await expect(audioQueue.remove('ep-2')).resolves.toBe(true);
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-1', 'ep-3']);

    const undoToast = toast.items.at(-1);
    expect(undoToast?.message).toBe('Removed from Up Next');
    expect(undoToast?.onUndo).toBeTypeOf('function');

    await toast.triggerUndo(undoToast!.id);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/audio-queue/items', {
      entry_id: 'ep-2',
      placement: 'end',
      active_entry_id: null,
    });
    expect(putSpy).toHaveBeenCalledWith('/api/v1/audio-queue/order', {
      entry_ids: ['ep-1', 'ep-2', 'ep-3'],
    });
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-1', 'ep-2', 'ep-3']);
  });

  it('reorders via move, moveToTop, and moveToEnd with rollback on error', async () => {
    vi.spyOn(api, 'get').mockResolvedValueOnce(makeQueueResponse([ep1, ep2, ep3]));
    await audioQueue.load();

    const putSpy = vi
      .spyOn(api, 'put')
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep3, ep2]))
      .mockResolvedValueOnce(makeQueueResponse([ep2, ep1, ep3]))
      .mockRejectedValueOnce(new ApiError({ status: 503, message: 'Unavailable' }));

    await expect(audioQueue.move(2, 1)).resolves.toBe(true);
    expect(putSpy).toHaveBeenNthCalledWith(1, '/api/v1/audio-queue/order', {
      entry_ids: ['ep-1', 'ep-3', 'ep-2'],
    });

    await expect(audioQueue.moveToTop('ep-2')).resolves.toBe(true);
    expect(putSpy).toHaveBeenNthCalledWith(2, '/api/v1/audio-queue/order', {
      entry_ids: ['ep-2', 'ep-1', 'ep-3'],
    });

    // Rollback on failure
    await expect(audioQueue.moveToEnd('ep-2')).resolves.toBe(false);
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-2', 'ep-1', 'ep-3']);
  });

  it('clears the queue with rollback on error and restores exact snapshot on Undo', async () => {
    vi.spyOn(api, 'get').mockResolvedValueOnce(makeQueueResponse([ep1, ep2]));
    await audioQueue.load();

    const deleteSpy = vi
      .spyOn(api, 'delete')
      .mockRejectedValueOnce(new ApiError({ status: 500, message: 'Failed' }))
      .mockResolvedValueOnce(makeQueueResponse([]));

    // Rollback on failure
    await expect(audioQueue.clear()).resolves.toBe(false);
    expect(audioQueue.count).toBe(2);

    // Succeed + Undo
    await expect(audioQueue.clear()).resolves.toBe(true);
    expect(audioQueue.count).toBe(0);
    expect(audioQueue.remainingDurationSecs).toBe(0);
    expect(deleteSpy).toHaveBeenLastCalledWith('/api/v1/audio-queue');

    const postSpy = vi
      .spyOn(api, 'post')
      .mockResolvedValueOnce(makeQueueResponse([ep1]))
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep2]));
    const putSpy = vi
      .spyOn(api, 'put')
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep2]));

    const clearToast = toast.items.at(-1);
    expect(clearToast?.message).toBe('Cleared Up Next');
    await toast.triggerUndo(clearToast!.id);

    expect(postSpy).toHaveBeenCalledTimes(2);
    expect(putSpy).toHaveBeenCalledWith('/api/v1/audio-queue/order', {
      entry_ids: ['ep-1', 'ep-2'],
    });
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-1', 'ep-2']);
  });

  it('handles partial-failure Undo after clear gracefully and restores remaining items', async () => {
    vi.spyOn(api, 'get').mockResolvedValueOnce(makeQueueResponse([ep1, ep2, ep3]));
    await audioQueue.load();

    vi.spyOn(api, 'delete').mockResolvedValueOnce(makeQueueResponse([]));
    await expect(audioQueue.clear()).resolves.toBe(true);

    // ep-2 fails with 400 (e.g. finished/deleted before Undo), ep-1 and ep-3 succeed
    const postSpy = vi
      .spyOn(api, 'post')
      .mockResolvedValueOnce(makeQueueResponse([ep1]))
      .mockRejectedValueOnce(new ApiError({ status: 400, message: 'Item finished' }))
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep3]));
    const putSpy = vi
      .spyOn(api, 'put')
      .mockResolvedValueOnce(makeQueueResponse([ep1, ep3]));

    const clearToast = toast.items.at(-1);
    await toast.triggerUndo(clearToast!.id);

    expect(postSpy).toHaveBeenCalledTimes(3);
    expect(putSpy).toHaveBeenCalledWith('/api/v1/audio-queue/order', {
      entry_ids: ['ep-1', 'ep-3'],
    });
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-1', 'ep-3']);
    expect(toast.items.at(-1)?.message).toBe('Restored 2 of 3 episodes to Up Next');
  });

  it('guards against out-of-order concurrent mutations and stale rollbacks', async () => {
    vi.spyOn(api, 'get').mockResolvedValueOnce(makeQueueResponse([ep1, ep2, ep3]));
    await audioQueue.load();

    let rejectFirstDelete: ((err: Error) => void) | null = null;
    vi.spyOn(api, 'delete').mockImplementationOnce(
      () =>
        new Promise<AudioQueueResponse>((_res, reject) => {
          rejectFirstDelete = reject;
        }),
    );
    const putSpy = vi
      .spyOn(api, 'put')
      .mockResolvedValueOnce(makeQueueResponse([ep3, ep2]));
    const reloadSpy = vi
      .spyOn(api, 'get')
      .mockResolvedValueOnce(makeQueueResponse([ep3, ep2]));

    // Start mutation #1 (remove ep-1) which stays in-flight
    const removePromise = audioQueue.remove('ep-1');
    // Start mutation #2 (reorder remaining) which succeeds first
    await expect(audioQueue.reorder(['ep-3', 'ep-2'])).resolves.toBe(true);
    expect(putSpy).toHaveBeenCalledTimes(1);
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-3', 'ep-2']);

    // Now mutation #1 fails -> must NOT roll back to stale [ep1, ep2, ep3]; instead triggers reload
    rejectFirstDelete!(new ApiError({ status: 500, message: 'Stale error' }));
    await expect(removePromise).resolves.toBe(false);
    await Promise.resolve();

    expect(reloadSpy).toHaveBeenCalledWith('/api/v1/audio-queue');
    expect(audioQueue.items.map((i) => i.id)).toEqual(['ep-3', 'ep-2']);
  });

  it('prunes locally on finish/dismiss and recalculates count and durations', async () => {
    vi.spyOn(api, 'get').mockResolvedValueOnce(
      makeQueueResponse(
        [ep1, ep2],
        {
          'ep-1': 'Episode <i>One</i>',
          'ep-2': 'Episode <b>Two</b>',
        },
        {
          'ep-1': 'Episode One',
          'ep-2': 'Episode Two',
        },
        {
          'ep-1': ['https://podcast.example/favicon.ico'],
          'ep-2': ['https://podcast.example/icon.png'],
        },
      ),
    );
    await audioQueue.load();

    expect(audioQueue.count).toBe(2);
    expect(audioQueue.remainingDurationSecs).toBe(3300);
    expect(audioQueue.titleHtml['ep-1']).toBe('Episode <i>One</i>');
    expect(audioQueue.titleHtml['ep-2']).toBe('Episode <b>Two</b>');
    expect(audioQueue.titlePlain['ep-1']).toBe('Episode One');
    expect(audioQueue.faviconCandidates['ep-1']).toEqual(['https://podcast.example/favicon.ico']);

    audioQueue.pruneLocal('ep-1');
    expect(audioQueue.count).toBe(1);
    expect(audioQueue.has('ep-1')).toBe(false);
    expect(audioQueue.titleHtml['ep-1']).toBeUndefined();
    expect(audioQueue.titleHtml['ep-2']).toBe('Episode <b>Two</b>');
    expect(audioQueue.titlePlain['ep-1']).toBeUndefined();
    expect(audioQueue.titlePlain['ep-2']).toBe('Episode Two');
    expect(audioQueue.faviconCandidates['ep-1']).toBeUndefined();
    expect(audioQueue.faviconCandidates['ep-2']).toEqual(['https://podcast.example/icon.png']);
    expect(audioQueue.remainingDurationSecs).toBe(2400);

    // Rollback restores titleHtml, titlePlain, and faviconCandidates on failed clear
    vi.spyOn(api, 'delete').mockRejectedValueOnce(new ApiError({ status: 500, message: 'Boom' }));
    await expect(audioQueue.clear()).resolves.toBe(false);
    expect(audioQueue.titleHtml['ep-2']).toBe('Episode <b>Two</b>');
    expect(audioQueue.titlePlain['ep-2']).toBe('Episode Two');
    expect(audioQueue.faviconCandidates['ep-2']).toEqual(['https://podcast.example/icon.png']);

    audioQueue.reset();
    expect(audioQueue.titleHtml).toEqual({});
    expect(audioQueue.titlePlain).toEqual({});
    expect(audioQueue.faviconCandidates).toEqual({});
  });

  it('tightly identifies playable audio/podcast items and rejects streamless announcements', () => {
    expect(isPlayableAudioItem({ audio_url: 'https://cdn.example/a.mp3' })).toBe(true);
    expect(isPlayableAudioItem({ content_type: 'audio' })).toBe(true);
    expect(isPlayableAudioItem({ content_type: 'article' }, 'media-audio-1')).toBe(true);
    expect(
      isPlayableAudioItem({
        entry_kind: 'podcast_episode',
        content_type: 'video',
        video_url: 'https://cdn.example/ep.mp4',
      }),
    ).toBe(true);

    // Streamless podcast announcement (no audio_url, no video_url, non-audio content_type) -> false!
    expect(
      isPlayableAudioItem({
        entry_kind: 'podcast_episode',
        content_type: 'article',
        audio_url: '   ',
        video_url: null,
      }),
    ).toBe(false);
    expect(isPlayableAudioItem({ content_type: 'video', video_url: 'https://cdn.example/v.mp4' })).toBe(
      false,
    );
    expect(isPlayableAudioItem(null)).toBe(false);
  });
});
