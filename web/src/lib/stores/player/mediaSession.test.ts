import { afterEach, describe, expect, it, vi } from 'vitest';
import { PlayerMediaSession, resolveMediaSessionPosition } from './mediaSession';
import type { AudioTrack } from './storage';

const SAMPLE_TRACK: AudioTrack = {
  itemId: 'ep-1',
  feedId: 'feed-1',
  title: 'Test Episode',
  feed: 'Test Show',
  src: '/api/v1/items/ep-1/audio',
  audioUrl: 'https://cdn.example/ep1.mp3',
  artworkUrl: 'https://cdn.example/art.jpg',
  currentTime: 120,
  duration: 1200,
  rate: 2.5,
};

describe('PlayerMediaSession', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('computes safe Media Session position snapshots with NaN guards and Chromecast rate clamp', () => {
    expect(
      resolveMediaSessionPosition({
        track: null,
        isCasting: false,
        castDuration: 0,
        audioEl: null,
        rate: 1,
      }),
    ).toBeNull();

    expect(
      resolveMediaSessionPosition({
        track: { ...SAMPLE_TRACK, currentTime: Number.NaN },
        isCasting: false,
        castDuration: 0,
        audioEl: null,
        rate: 1.5,
      }),
    ).toEqual({ duration: 1200, playbackRate: 1.5, position: 0 });

    expect(
      resolveMediaSessionPosition({
        track: { ...SAMPLE_TRACK, duration: 0 },
        isCasting: true,
        castDuration: 1800,
        audioEl: null,
        rate: 2.5,
      }),
    ).toEqual({ duration: 1800, playbackRate: 2, position: 120 });
  });

  it('binds, invokes, and clears Media Session action handlers cleanly', () => {
    const handlers = new Map<MediaSessionAction, MediaSessionActionHandler | null>();
    const setPositionState = vi.fn();
    const mockMediaSession = {
      metadata: null as unknown,
      playbackState: 'none' as MediaSessionPlaybackState,
      setActionHandler: vi.fn((action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
        handlers.set(action, handler);
      }),
      setPositionState,
    };
    vi.stubGlobal('navigator', { mediaSession: mockMediaSession });

    const actions = {
      onPlay: vi.fn(),
      onPause: vi.fn(),
      onSeekBy: vi.fn(),
      onSeekTo: vi.fn(),
      onNextTrack: vi.fn(),
    };

    const ms = new PlayerMediaSession();
    ms.syncMetadata({
      track: SAMPLE_TRACK,
      isPlaying: true,
      hasNextQueued: true,
      positionInput: {
        track: SAMPLE_TRACK,
        isCasting: false,
        castDuration: 0,
        audioEl: null,
        rate: 1.25,
      },
      actions,
    });

    expect(mockMediaSession.playbackState).toBe('playing');
    handlers.get('seekbackward')?.({ action: 'seekbackward' });
    expect(actions.onSeekBy).toHaveBeenLastCalledWith(-15);
    handlers.get('seekforward')?.({ action: 'seekforward', seekOffset: 45 });
    expect(actions.onSeekBy).toHaveBeenLastCalledWith(45);
    handlers.get('seekto')?.({ action: 'seekto', seekTime: 300 });
    expect(actions.onSeekTo).toHaveBeenCalledWith(300);
    handlers.get('nexttrack')?.({ action: 'nexttrack' });
    expect(actions.onNextTrack).toHaveBeenCalledTimes(1);

    ms.syncMetadata({
      track: null,
      isPlaying: false,
      hasNextQueued: false,
      positionInput: {
        track: null,
        isCasting: false,
        castDuration: 0,
        audioEl: null,
        rate: 1,
      },
      actions,
    });

    expect(mockMediaSession.playbackState).toBe('none');
    expect(handlers.get('play')).toBeNull();
    expect(handlers.get('nexttrack')).toBeNull();
  });

  it('strips HTML tags, entities, and math delimiters from MediaMetadata fields', () => {
    const mockMediaSession = {
      metadata: null as { title?: string; artist?: string; artwork?: MediaImage[] } | null,
      playbackState: 'none' as MediaSessionPlaybackState,
      setActionHandler: vi.fn(),
      setPositionState: vi.fn(),
    };
    class FakeMediaMetadata {
      title: string;
      artist: string;
      artwork: MediaImage[];
      constructor(init: MediaMetadataInit) {
        this.title = init.title ?? '';
        this.artist = init.artist ?? '';
        this.artwork = init.artwork ?? [];
      }
    }
    vi.stubGlobal('navigator', { mediaSession: mockMediaSession });
    vi.stubGlobal('MediaMetadata', FakeMediaMetadata);

    const htmlTrack: AudioTrack = {
      ...SAMPLE_TRACK,
      title: 'Review in <i>Nature</i>: $o(n)$ &amp; H<sub>2</sub>O',
      feed: '<em>Science</em> &mdash; Weekly',
    };
    const ms = new PlayerMediaSession();
    ms.syncMetadata({
      track: htmlTrack,
      isPlaying: true,
      hasNextQueued: false,
      positionInput: {
        track: htmlTrack,
        isCasting: false,
        castDuration: 0,
        audioEl: null,
        rate: 1,
      },
      actions: {
        onPlay: vi.fn(),
        onPause: vi.fn(),
        onSeekBy: vi.fn(),
        onSeekTo: vi.fn(),
        onNextTrack: vi.fn(),
      },
    });

    expect(mockMediaSession.metadata?.title).toBe('Review in Nature: o(n) & H2O');
    expect(mockMediaSession.metadata?.artist).toBe('Science — Weekly');
  });
});
