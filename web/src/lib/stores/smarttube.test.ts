import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import type { TvDevice } from '../api/types';
import { smartTube } from './smarttube.svelte';

const TV_A: TvDevice = {
  id: 'tv-1',
  name: 'Living Room TV',
  screen_id: 'screen-1',
  created_at: '2026-01-01T00:00:00Z',
  updated_at: '2026-01-01T00:00:00Z',
};

const TV_B: TvDevice = {
  id: 'tv-2',
  name: 'Bedroom TV',
  screen_id: 'screen-2',
  created_at: '2026-01-01T00:00:00Z',
  updated_at: '2026-01-01T00:00:00Z',
};

describe('SmartTubeStore', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-10-01T12:00:00Z'));
    smartTube.reset();
    smartTube.devices = [TV_A, TV_B];
    smartTube.selectDevice(TV_A.id);
  });

  afterEach(() => {
    smartTube.reset();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('clears itemId on auto-advance to an unknown video and never attributes Video B progress to Video A', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      ok: true,
      video_id: 'videoAAAAAA',
      playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 10, duration: 100 },
    });
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);
    const getSpy = vi.spyOn(api, 'get');

    await smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      channel: 'Channel A',
      duration: 100,
    });
    expect(postSpy).toHaveBeenCalledTimes(1);
    expect(smartTube.activePlayback?.itemId).toBe('item-A');

    // TV auto-advances to an untracked YouTube recommendation (`videoBBBBBB`)
    vi.advanceTimersByTime(6_000);
    getSpy.mockResolvedValueOnce({
      device_id: TV_A.id,
      online: true,
      playback: { state: 'playing', video_id: 'videoBBBBBB', current_time: 45, duration: 200 },
    });
    await smartTube.refreshStatus(TV_A.id);

    expect(smartTube.activePlayback?.videoId).toBe('videoBBBBBB');
    expect(smartTube.activePlayback?.itemId).toBeNull();
    expect(smartTube.activePlayback?.title).toBe('Playing on SmartTube');

    // Next progress poll on Video B must NOT post to item-A
    vi.advanceTimersByTime(6_000);
    getSpy.mockResolvedValueOnce({
      device_id: TV_A.id,
      online: true,
      playback: { state: 'playing', video_id: 'videoBBBBBB', current_time: 120, duration: 200 },
    });
    await smartTube.refreshStatus(TV_A.id);

    const callsForA = patchSpy.mock.calls.filter(([path]) => path === '/api/v1/items/item-A');
    // At most the single pre-switch flush for Video A (0.10), NEVER Video B's 0.225 or 0.60
    for (const [, body] of callsForA) {
      expect((body as { read_progress: number }).read_progress).toBeCloseTo(0.1, 2);
    }
  });

  it('switches progress attribution to a queued video when SmartTube advances to it', async () => {
    vi.spyOn(api, 'post')
      .mockResolvedValueOnce({
        ok: true,
        video_id: 'videoAAAAAA',
        playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 0, duration: 100 },
      })
      .mockResolvedValueOnce({
        ok: true,
        video_id: 'videoQQQQQQ',
      });
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);
    const getSpy = vi.spyOn(api, 'get');

    await smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      duration: 100,
    });
    await smartTube.queueVideo({
      videoId: 'videoQQQQQQ',
      itemId: 'item-Q',
      title: 'Queued Talk',
      channel: 'Channel Q',
    });

    vi.advanceTimersByTime(6_000);
    getSpy.mockResolvedValueOnce({
      device_id: TV_A.id,
      online: true,
      playback: { state: 'playing', video_id: 'videoQQQQQQ', current_time: 50, duration: 200 },
    });
    await smartTube.refreshStatus(TV_A.id);

    expect(smartTube.activePlayback?.itemId).toBe('item-Q');
    expect(smartTube.activePlayback?.title).toBe('Queued Talk');
    expect(smartTube.activePlayback?.channel).toBe('Channel Q');
    expect(patchSpy).toHaveBeenCalledWith(
      '/api/v1/items/item-Q',
      { read_progress: 0.25, progress_source: 'video' },
      expect.objectContaining({ keepalive: false }),
    );
  });

  it('transitions activePlayback to idle when TV goes offline or reports null playback', async () => {
    vi.spyOn(api, 'post').mockResolvedValueOnce({
      ok: true,
      video_id: 'videoAAAAAA',
      playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 15, duration: 100 },
    });
    vi.spyOn(api, 'get').mockResolvedValueOnce({
      device_id: TV_A.id,
      online: false,
      playback: null,
    });

    await smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      duration: 100,
    });
    expect(smartTube.activePlayback?.state).toBe('playing');

    await smartTube.refreshStatus(TV_A.id);
    expect(smartTube.activePlayback?.state).toBe('idle');
    expect(smartTube.deviceOnline[TV_A.id]).toBe(false);
  });

  it('reverts optimistic control state if the control request fails', async () => {
    vi.spyOn(api, 'post')
      .mockResolvedValueOnce({
        ok: true,
        video_id: 'videoAAAAAA',
        playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 20, duration: 100 },
      })
      .mockRejectedValueOnce(new ApiError({ status: 502, message: 'TV unreachable' }));

    await smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      duration: 100,
    });
    expect(smartTube.activePlayback?.state).toBe('playing');

    await smartTube.control('pause');
    expect(smartTube.activePlayback?.state).toBe('playing');
  });

  it('ignores a stale playVideo response if the active TV changed mid-flight', async () => {
    let resolvePlay: ((val: unknown) => void) | null = null;
    vi.spyOn(api, 'post').mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolvePlay = resolve;
        }),
    );

    const playPromise = smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      duration: 100,
    });

    // User switches TVs before the play request resolves
    smartTube.selectDevice(TV_B.id);
    resolvePlay!({
      ok: true,
      video_id: 'videoAAAAAA',
      playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 0, duration: 100 },
    });

    await expect(playPromise).resolves.toBe(false);
    expect(smartTube.activePlayback).toBeNull();
  });
});
