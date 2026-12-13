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
    });

    const res = await controller.backfill('feed-yt', { onSuccess });
    expect(res?.inserted).toBe(3);
    expect(postSpy).toHaveBeenCalledTimes(1);
    expect(onSuccess).toHaveBeenCalledWith(expect.objectContaining({ inserted: 3 }), 4);
    expect(toastSpy).toHaveBeenCalledWith('Loaded 4 older videos');
    expect(controller.isBusy('feed-yt')).toBe(false);
    expect(controller.cursorFor('feed-yt')).toMatchObject({
      continuation: 'tok-1',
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
});
