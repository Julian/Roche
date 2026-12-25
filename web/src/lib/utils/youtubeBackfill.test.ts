import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import { toast } from '../stores/toast.svelte';
import { YouTubeBackfillController } from './youtubeBackfill.svelte';

describe('YouTubeBackfillController', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('tracks cursors, busy state, and clears feed state on success and error', async () => {
    const controller = new YouTubeBackfillController();
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);
    const onSuccess = vi.fn();

    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      inserted: 3,
      linked: 1,
      skipped: 0,
      has_more: true,
      continuation: 'tok-1',
      api_key: 'key-1',
      client_version: '2.2026',
      oldest_published_at: '2025-04-01T10:00:00Z',
    });

    const res = await controller.backfill('feed-yt', { onSuccess });
    expect(res?.inserted).toBe(3);
    expect(postSpy).toHaveBeenCalledTimes(1);
    expect(onSuccess).toHaveBeenCalledWith(expect.objectContaining({ inserted: 3 }), 4);
    expect(toastSpy).toHaveBeenCalledWith('Loaded 4 older videos');
    expect(controller.isBusy('feed-yt')).toBe(false);
    expect(controller.cursorFor('feed-yt')).toMatchObject({
      continuation: 'tok-1',
      oldestPublishedAt: '2025-04-01T10:00:00Z',
      hasMore: true,
      loadedOnce: true,
      failed: false,
    });

    // Next call fails -> preserves previous continuation and marks failed=true
    postSpy.mockRejectedValueOnce(new ApiError({ status: 502, message: 'YouTube unavailable' }));
    const failedRes = await controller.backfill('feed-yt', { silent: true });
    expect(failedRes).toBeNull();
    expect(controller.isBusy('feed-yt')).toBe(false);
    expect(controller.cursorFor('feed-yt')).toMatchObject({
      continuation: 'tok-1',
      oldestPublishedAt: '2025-04-01T10:00:00Z',
      failed: true,
      loadedOnce: true,
    });
    expect(toastSpy).toHaveBeenLastCalledWith('YouTube unavailable', { isError: true });

    controller.clearFeed('feed-yt');
    expect(controller.cursorFor('feed-yt')).toBeNull();
  });

  it('deduplicates concurrent backfill calls for the same feed', async () => {
    const controller = new YouTubeBackfillController();
    vi.spyOn(toast, 'show').mockReturnValue(1);

    let resolvePost!: (val: unknown) => void;
    const postSpy = vi.spyOn(api, 'post').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolvePost = resolve;
        }),
    );

    const first = controller.backfill('feed-1', { silent: true });
    expect(controller.isBusy('feed-1')).toBe(true);
    const second = await controller.backfill('feed-1', { silent: true });
    expect(second).toBeNull();
    expect(postSpy).toHaveBeenCalledTimes(1);

    resolvePost({
      inserted: 0,
      linked: 0,
      skipped: 0,
      has_more: false,
      continuation: null,
      api_key: null,
      client_version: null,
    });
    await first;
    expect(controller.isBusy('feed-1')).toBe(false);
  });

  it('discards stale in-flight responses after clearFeed or reset, supports markAutoPaused and fingerprints', async () => {
    const controller = new YouTubeBackfillController();
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);
    const onSuccess = vi.fn();

    let resolveCleared!: (val: unknown) => void;
    const postSpy = vi.spyOn(api, 'post').mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveCleared = resolve;
        }),
    );

    const inflight = controller.backfill('feed-edit', {
      feedUrl: 'https://www.youtube.com/feeds/videos.xml?channel_id=UC1',
      includeShorts: false,
      onSuccess,
    });
    expect(controller.isBusy('feed-edit')).toBe(true);
    controller.clearFeed('feed-edit');
    expect(controller.isBusy('feed-edit')).toBe(false);
    resolveCleared({
      pages_fetched: 1,
      videos_seen: 20,
      inserted: 5,
      linked: 0,
      existing: 15,
      skipped_shorts: 0,
      has_more: true,
      continuation: 'stale-tok',
      api_key: 'k',
      client_version: '2.2026',
    });
    expect(await inflight).toBeNull();
    expect(controller.cursorFor('feed-edit')).toBeNull();
    expect(onSuccess).not.toHaveBeenCalled();
    expect(toastSpy).not.toHaveBeenCalled();

    // Fingerprint matching & markAutoPaused & custom toast
    postSpy.mockResolvedValueOnce({
      pages_fetched: 1,
      videos_seen: 10,
      inserted: 0,
      linked: 3,
      existing: 7,
      skipped_shorts: 0,
      has_more: true,
      continuation: 'live-tok',
      api_key: 'k',
      client_version: '2.2026',
    });
    await controller.backfill('feed-pl', {
      feedUrl: 'https://www.youtube.com/feeds/videos.xml?playlist_id=PL1',
      includeShorts: false,
      onSuccess: () => ({ toastMessage: 'Linked 3 already-seen videos — switch to All to view' }),
    });
    expect(toastSpy).toHaveBeenCalledWith('Linked 3 already-seen videos — switch to All to view');
    expect(
      controller.cursorFor('feed-pl', {
        url: 'https://www.youtube.com/feeds/videos.xml?playlist_id=PL1',
        includeShorts: false,
      })?.continuation,
    ).toBe('live-tok');
    expect(
      controller.cursorFor('feed-pl', {
        url: 'https://www.youtube.com/feeds/videos.xml?playlist_id=PL2',
        includeShorts: false,
      }),
    ).toBeNull();

    controller.markAutoPaused('feed-pl');
    expect(controller.cursorFor('feed-pl')?.consecutiveZeroInserts).toBe(1);

    // reset() + immediate restart on the same feedId: stale settling promise must NOT clear Request #2's busyIds!
    let rejectStale!: (err: unknown) => void;
    let resolveFresh!: (val: unknown) => void;
    postSpy
      .mockImplementationOnce(
        () =>
          new Promise((_, reject) => {
            rejectStale = reject;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveFresh = resolve;
          }),
      );
    const staleRun = controller.backfill('feed-race');
    controller.reset();
    expect(controller.cursorFor('feed-pl')).toBeNull();
    expect(controller.isBusy('feed-race')).toBe(false);

    const freshRun = controller.backfill('feed-race', { silent: true });
    expect(controller.isBusy('feed-race')).toBe(true);

    rejectStale(new ApiError({ status: 401, message: 'Unauthorized' }));
    expect(await staleRun).toBeNull();
    expect(controller.isBusy('feed-race')).toBe(true);

    resolveFresh({
      pages_fetched: 1,
      videos_seen: 12,
      inserted: 2,
      linked: 0,
      existing: 10,
      skipped_shorts: 0,
      has_more: false,
      continuation: null,
      api_key: null,
      client_version: null,
    });
    const freshRes = await freshRun;
    expect(freshRes?.inserted).toBe(2);
    expect(controller.isBusy('feed-race')).toBe(false);
    expect(controller.cursorFor('feed-race')?.hasMore).toBe(false);
  });
});
