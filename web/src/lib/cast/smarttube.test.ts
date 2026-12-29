import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import type { TvDevice } from '../api/types';
import { player } from '../stores/player.svelte';
import { toast } from '../stores/toast.svelte';
import { getCastableYouTubeVideoId, smartTube } from './smarttube.svelte';

const TV_A: TvDevice = {
  id: 'tv-1',
  name: 'Living Room TV',
  created_at: '2026-01-01T00:00:00Z',
  updated_at: '2026-01-01T00:00:00Z',
};

const TV_B: TvDevice = {
  id: 'tv-2',
  name: 'Bedroom TV',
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
      online: true,
      playback: { state: 'playing', video_id: 'videoBBBBBB', current_time: 45, duration: 200 },
    });
    await smartTube.refreshStatus(TV_A.id);

    expect(smartTube.activePlayback?.videoId).toBe('videoBBBBBB');
    expect(smartTube.activePlayback?.itemId).toBeNull();
    expect(smartTube.activePlayback?.title).toBe('Playing on TV');

    // Next progress poll on Video B must NOT post to item-A
    vi.advanceTimersByTime(6_000);
    getSpy.mockResolvedValueOnce({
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
    vi.spyOn(api, 'get')
      .mockResolvedValueOnce({ online: true, playback: null, volume: null })
      .mockResolvedValueOnce({ online: false, playback: null, volume: null });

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
      forceReplace: true,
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

  it('getCastableYouTubeVideoId extracts video IDs and skips channel entries', () => {
    expect(getCastableYouTubeVideoId('https://www.youtube.com/watch?v=dQw4w9WgXcQ', 'video')).toBe(
      'dQw4w9WgXcQ',
    );
    expect(getCastableYouTubeVideoId('https://youtu.be/dQw4w9WgXcQ', null)).toBe('dQw4w9WgXcQ');
    expect(
      getCastableYouTubeVideoId('https://www.youtube.com/watch?v=dQw4w9WgXcQ', 'channel'),
    ).toBeNull();
    expect(getCastableYouTubeVideoId('https://vimeo.com/123456', 'video')).toBeNull();
  });

  it('sends explicit start_seconds: 0 when requested and pauses active podcast audio on cast', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      ok: true,
      video_id: 'dQw4w9WgXcQ',
      playback: null,
    });
    const pauseSpy = vi.spyOn(player, 'pause').mockImplementation(() => {});
    player.isPlaying = true;
    try {
      await smartTube.playVideo({
        videoId: 'dQw4w9WgXcQ',
        itemId: 'item-1',
        title: 'Chapter Test',
        startSeconds: 0,
        duration: 600,
      });
      expect(postSpy).toHaveBeenCalledWith(
        '/api/v1/tv/devices/tv-1/play',
        expect.objectContaining({
          video_id: 'dQw4w9WgXcQ',
          item_id: 'item-1',
          start_seconds: 0,
        }),
      );
      expect(pauseSpy).toHaveBeenCalledTimes(1);
    } finally {
      player.isPlaying = false;
    }
  });

  it('ignores stale overlapping playVideo on the same TV and flushes previous progress on video switch', async () => {
    const postSpy = vi.spyOn(api, 'post');
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    // Seed active playback on Video A at 30/100s
    postSpy.mockResolvedValueOnce({
      ok: true,
      video_id: 'videoAAAAAA',
      playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 30, duration: 100 },
    });
    await smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      duration: 100,
    });

    let resolveSlowB: ((val: unknown) => void) | null = null;
    postSpy
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveSlowB = resolve;
          }),
      )
      .mockResolvedValueOnce({
        ok: true,
        video_id: 'videoCCCCCC',
        playback: { state: 'playing', video_id: 'videoCCCCCC', current_time: 0, duration: 200 },
      });

    const slowB = smartTube.playVideo({
      videoId: 'videoBBBBBB',
      itemId: 'item-B',
      title: 'Video B',
      duration: 150,
      forceReplace: true,
    });
    const fastC = smartTube.playVideo({
      videoId: 'videoCCCCCC',
      itemId: 'item-C',
      title: 'Video C',
      duration: 200,
      forceReplace: true,
    });
    await expect(fastC).resolves.toBe(true);
    // Switching from Video A to Video C flushes Video A's progress before overwriting activePlayback
    expect(patchSpy).toHaveBeenCalledWith(
      '/api/v1/items/item-A',
      { read_progress: 0.3, progress_source: 'video' },
      expect.objectContaining({ keepalive: false }),
    );

    resolveSlowB!({
      ok: true,
      video_id: 'videoBBBBBB',
      playback: { state: 'playing', video_id: 'videoBBBBBB', current_time: 0, duration: 150 },
    });
    await expect(slowB).resolves.toBe(false);
    expect(smartTube.activePlayback?.videoId).toBe('videoCCCCCC');
  });

  it('ignores mismatched or idle playback returned from play() and flushes progress on pause', async () => {
    vi.spyOn(api, 'post')
      .mockResolvedValueOnce({
        ok: true,
        video_id: 'videoBBBBBB',
        // Stale Video A metadata must be ignored
        playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 90, duration: 600 },
      })
      .mockResolvedValueOnce({
        ok: true,
        playback: null,
      });
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    await smartTube.playVideo({
      videoId: 'videoBBBBBB',
      itemId: 'item-B',
      title: 'Video B',
      startSeconds: 45,
      duration: 300,
    });
    expect(smartTube.activePlayback?.videoId).toBe('videoBBBBBB');
    expect(smartTube.activePlayback?.currentTime).toBe(45);
    expect(smartTube.activePlayback?.duration).toBe(300);

    await smartTube.control('pause');
    expect(patchSpy).toHaveBeenCalledWith(
      '/api/v1/items/item-B',
      { read_progress: 0.15, progress_source: 'video' },
      expect.objectContaining({ keepalive: false }),
    );
  });

  it('resolveLink & handleYouTubeLinkClick intercept unmodified left-clicks, skip channels & modified clicks, and respect preferServerResume', async () => {
    vi.spyOn(api, 'get').mockResolvedValue({ online: true, playback: null, volume: null });
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({
      ok: true,
      video_id: 'dQw4w9WgXcQ',
      playback: null,
    });

    const channelLink = smartTube.resolveLink({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      kind: 'channel',
      title: 'Channel',
    });
    expect(channelLink.canCast).toBe(false);
    expect(channelLink.onclick).toBeUndefined();

    const videoLink = smartTube.resolveLink({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      kind: 'video',
      itemId: 'item-sim',
      title: 'Simulcast Video',
      readProgress: 0.1,
      duration: 1000,
      preferServerResume: true,
    });
    expect(videoLink.canCast).toBe(true);

    const makeClickEvent = (overrides: Partial<MouseEvent> = {}) => {
      const ev = {
        metaKey: false,
        ctrlKey: false,
        shiftKey: false,
        altKey: false,
        button: 0,
        defaultPrevented: false,
        preventDefault() {
          ev.defaultPrevented = true;
        },
        ...overrides,
      };
      return ev as unknown as MouseEvent;
    };

    // Modified click (metaKey) is not prevented
    const modEvent = makeClickEvent({ metaKey: true });
    videoLink.onclick?.(modEvent);
    expect(modEvent.defaultPrevented).toBe(false);
    expect(postSpy).not.toHaveBeenCalled();

    // Unmodified primary click casts and omits start_seconds so server resolves group_progress
    const leftEvent = makeClickEvent();
    videoLink.onclick?.(leftEvent);
    await vi.waitFor(() => {
      expect(postSpy).toHaveBeenCalledTimes(1);
    });
    expect(leftEvent.defaultPrevented).toBe(true);
    expect(postSpy).toHaveBeenCalledWith(
      '/api/v1/tv/devices/tv-1/play',
      expect.objectContaining({
        video_id: 'dQw4w9WgXcQ',
        item_id: 'item-sim',
        start_seconds: undefined,
      }),
    );
  });

  it('ignores in-flight control, poll, and superseded playVideo errors after a newer cast starts', async () => {
    const postSpy = vi.spyOn(api, 'post');
    const getSpy = vi.spyOn(api, 'get');
    const toastSpy = vi.spyOn(toast, 'show');

    // Start Video A
    postSpy.mockResolvedValueOnce({
      ok: true,
      video_id: 'videoAAAAAA',
      playback: { state: 'playing', video_id: 'videoAAAAAA', current_time: 10, duration: 200 },
    });
    await smartTube.playVideo({
      videoId: 'videoAAAAAA',
      itemId: 'item-A',
      title: 'Video A',
      duration: 200,
    });

    let rejectControl: ((err: unknown) => void) | null = null;
    let resolvePoll: ((val: unknown) => void) | null = null;
    let rejectStalePlay: ((err: unknown) => void) | null = null;

    postSpy.mockImplementationOnce(
      () =>
        new Promise((_, reject) => {
          rejectControl = reject;
        }),
    );
    const controlPromise = smartTube.control('pause');

    getSpy.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolvePoll = resolve;
        }),
    );
    const statusPromise = smartTube.refreshStatus(TV_A.id);

    // Start superseded Video B (slow failing), then immediately cast Video C (succeeds)
    postSpy
      .mockImplementationOnce(
        () =>
          new Promise((_, reject) => {
            rejectStalePlay = reject;
          }),
      )
      .mockResolvedValueOnce({
        ok: true,
        video_id: 'videoCCCCCC',
        playback: { state: 'playing', video_id: 'videoCCCCCC', current_time: 5, duration: 300 },
      });

    const stalePlayB = smartTube.playVideo({
      videoId: 'videoBBBBBB',
      itemId: 'item-B',
      title: 'Video B',
      duration: 150,
      forceReplace: true,
    });
    const castC = smartTube.playVideo({
      videoId: 'videoCCCCCC',
      itemId: 'item-C',
      title: 'Video C',
      duration: 300,
      forceReplace: true,
    });
    await expect(castC).resolves.toBe(true);
    toastSpy.mockClear();

    // Settle all three stale operations from before castC
    rejectControl!(new Error('stale pause failed'));
    await controlPromise;
    resolvePoll!({
      online: true,
      playback: { state: 'paused', video_id: 'videoAAAAAA', current_time: 12, duration: 200 },
    });
    await statusPromise;
    rejectStalePlay!(new Error('stale cast failed'));
    await expect(stalePlayB).resolves.toBe(false);

    // Active playback remains Video C (playing) and no stale error toast fired
    expect(smartTube.activePlayback?.videoId).toBe('videoCCCCCC');
    expect(smartTube.activePlayback?.state).toBe('playing');
    expect(toastSpy).not.toHaveBeenCalledWith(expect.any(String), { isError: true });
  });

  it('discovers external TV playback on status check, guards against accidental hijack, and resolves conflict via queue/replace/local', async () => {
    const getSpy = vi.spyOn(api, 'get');
    const postSpy = vi.spyOn(api, 'post');

    // TV is already playing an external video not cast from Roche
    getSpy.mockResolvedValueOnce({
      online: true,
      volume: 60,
      playback: {
        state: 'playing',
        video_id: 'extVideo123',
        current_time: 120,
        duration: 600,
        item_id: null,
        title: 'Cooking Show',
        channel: 'Chef Channel',
      },
    });

    // Attempting to play a different video runs pre-flight status check and opens conflict instead of hijacking!
    const started = await smartTube.playVideo({
      videoId: 'newVideo456',
      itemId: 'item-new',
      title: 'Tech Talk',
      channel: 'Tech Channel',
      fallbackUrl: 'https://www.youtube.com/watch?v=newVideo456',
    });

    expect(started).toBe(false);
    expect(postSpy).not.toHaveBeenCalled();
    expect(smartTube.activePlayback?.videoId).toBe('extVideo123');
    expect(smartTube.activePlayback?.origin).toBe('external');
    expect(smartTube.activePlayback?.title).toBe('Cooking Show');
    expect(smartTube.activePlayback?.channel).toBe('Chef Channel');
    expect(smartTube.pendingConflict?.requested.videoId).toBe('newVideo456');
    expect(smartTube.pendingConflict?.currentPlayback.title).toBe('Cooking Show');

    // User chooses "Add to TV queue" -> queues without replacing!
    postSpy.mockResolvedValueOnce({ ok: true, video_id: 'newVideo456' });
    await expect(smartTube.confirmConflictQueue()).resolves.toBe(true);
    expect(smartTube.pendingConflict).toBeNull();
    expect(postSpy).toHaveBeenCalledWith(
      '/api/v1/tv/devices/tv-1/queue',
      expect.objectContaining({ video_id: 'newVideo456', item_id: 'item-new' }),
    );
    expect(smartTube.activePlayback?.videoId).toBe('extVideo123');

    // Trying to play the same already-playing video does not restart or prompt conflict
    const sameRes = await smartTube.playVideo({
      videoId: 'extVideo123',
      title: 'Cooking Show',
    });
    expect(sameRes).toBe(true);
    expect(smartTube.pendingConflict).toBeNull();

    // Tapping a different video again prompts conflict; choosing "Replace & play now" casts it
    await expect(
      smartTube.playVideo({
        videoId: 'thirdVid789',
        itemId: 'item-3',
        title: 'Third Talk',
      }),
    ).resolves.toBe(false);
    expect(smartTube.pendingConflict?.requested.videoId).toBe('thirdVid789');

    postSpy.mockResolvedValueOnce({
      ok: true,
      video_id: 'thirdVid789',
      playback: {
        state: 'playing',
        video_id: 'thirdVid789',
        current_time: 0,
        duration: 300,
        item_id: 'item-3',
        title: 'Third Talk',
        channel: null,
      },
    });
    await expect(smartTube.confirmConflictReplace()).resolves.toBe(true);
    expect(smartTube.activePlayback?.videoId).toBe('thirdVid789');
    expect(smartTube.activePlayback?.origin).toBe('roche');

    // Disconnecting leaves playback running on TV (does NOT call /control stop)
    postSpy.mockClear();
    smartTube.disconnectDevice();
    expect(smartTube.activeDeviceId).toBeNull();
    expect(smartTube.activePlayback).toBeNull();
    expect(postSpy).not.toHaveBeenCalled();
  });

  it('auto-clears bar when external TV playback goes idle', async () => {
    const getSpy = vi.spyOn(api, 'get');
    getSpy.mockResolvedValueOnce({
      online: true,
      volume: 50,
      playback: {
        state: 'playing',
        video_id: 'extVideo123',
        current_time: 10,
        duration: 100,
        item_id: null,
        title: 'External Clip',
        channel: null,
      },
    });
    await smartTube.refreshStatus(TV_A.id);
    expect(smartTube.activePlayback?.origin).toBe('external');

    getSpy.mockResolvedValueOnce({
      online: true,
      volume: 50,
      playback: {
        state: 'idle',
        video_id: null,
        current_time: 0,
        duration: 0,
        item_id: null,
        title: null,
        channel: null,
      },
    });
    await smartTube.refreshStatus(TV_A.id);
    expect(smartTube.activePlayback).toBeNull();
  });

  it('does not rewind an already-playing TV video on stale readProgress, seeks+resumes on explicitStart, rolls back failed stop, and never regresses progress for external videos', async () => {
    const getSpy = vi.spyOn(api, 'get');
    const postSpy = vi.spyOn(api, 'post');
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    // External library video already playing at 600s / 1000s (paused)
    getSpy.mockResolvedValueOnce({
      online: true,
      volume: 45,
      playback: {
        state: 'paused',
        video_id: 'libVid12345',
        current_time: 600,
        duration: 1000,
        item_id: 'item-lib-1',
        title: 'Library Video',
        channel: 'Creator',
      },
    });
    await smartTube.refreshStatus(TV_A.id);
    expect(smartTube.activePlayback?.origin).toBe('external');
    expect(smartTube.activeVolume).toBe(45);

    // 1. Clicking video link with stale 20% readProgress must NOT seek backward!
    const handled = smartTube.tryPlayUrl({
      url: 'https://www.youtube.com/watch?v=libVid12345',
      itemId: 'item-lib-1',
      title: 'Library Video',
      readProgress: 0.2,
      duration: 1000,
    });
    expect(handled).toBe(true);
    await Promise.resolve();
    expect(postSpy).not.toHaveBeenCalled();

    // 2. Explicit chapter/handoff seek on same paused video seeks AND resumes playback
    postSpy.mockResolvedValue({ ok: true, playback: null });
    await expect(
      smartTube.playVideo({
        videoId: 'libVid12345',
        itemId: 'item-lib-1',
        title: 'Library Video',
        startSeconds: 300,
        explicitStart: true,
      }),
    ).resolves.toBe(true);
    expect(postSpy).toHaveBeenCalledWith(
      '/api/v1/tv/devices/tv-1/control',
      expect.objectContaining({ action: 'seek', position_seconds: 300 }),
    );
    expect(postSpy).toHaveBeenCalledWith(
      '/api/v1/tv/devices/tv-1/control',
      expect.objectContaining({ action: 'play' }),
    );

    // 3. External playback never writes back watch progress on flush/disconnect
    smartTube.flushProgress(true);
    expect(patchSpy).not.toHaveBeenCalled();

    // 4. Failed Stop TV restores bar so user can retry
    postSpy.mockRejectedValueOnce(new Error('network blip'));
    await smartTube.control('stop');
    expect(smartTube.activePlayback?.videoId).toBe('libVid12345');
  });
});
