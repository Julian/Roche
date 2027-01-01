import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChromecastHooks } from '../../cast/chromecast.svelte';
import { audioQueue } from '../audioQueue.svelte';
import { toast } from '../toast.svelte';
import { PlayerCastHandoff, type CastBackend, type CastHandoffHost } from './castHandoff';
import { PlaybackSeekController } from './playbackPlan';
import type { AudioTrack } from './storage';

function makeTrack(overrides: Partial<AudioTrack> = {}): AudioTrack {
  return {
    itemId: 'ep-cast-1',
    feedId: 'feed-1',
    title: 'Castable Episode',
    feed: 'Podcast Show',
    src: '/api/v1/items/ep-cast-1/audio',
    audioUrl: 'https://cdn.example/ep1.mp3',
    artworkUrl: '/api/v1/media/local-art',
    artworkFallbackUrl: 'https://cdn.example/art.jpg',
    mediaCategory: 'spoken_word',
    currentTime: 30,
    duration: 1800,
    rate: 2.5,
    ...overrides,
  };
}

function createHarness(initialTrack: AudioTrack | null = makeTrack()) {
  let track = initialTrack;
  let playing = false;
  let rate = initialTrack?.rate ?? 1;
  let autoFinishSentFor: string | null = null;
  let hooks: ChromecastHooks = {};
  const seek = new PlaybackSeekController();

  let resolvedSrc = initialTrack ? new URL(initialTrack.src, 'https://roche.example').href : '';
  const audioEl = {
    get src() {
      return resolvedSrc;
    },
    set src(val: string) {
      resolvedSrc = val ? new URL(val, 'https://roche.example').href : '';
    },
    currentTime: 120,
    duration: 1800,
    playbackRate: 1,
    readyState: 1,
  } as unknown as HTMLAudioElement;

  const cast: CastBackend & {
    isConnected: boolean;
    duration: number;
    hooks: () => ChromecastHooks;
  } = {
    isConnected: true,
    deviceName: 'Living Room Speaker',
    duration: 1800,
    setHooks: vi.fn((next: ChromecastHooks) => {
      hooks = next;
    }),
    requestCast: vi.fn().mockResolvedValue(true),
    loadMedia: vi.fn().mockResolvedValue(true),
    claimRemoteMedia: vi.fn(),
    seekTo: vi.fn(),
    setPlaybackRate: vi.fn(),
    disconnect: vi.fn(),
    hooks: () => hooks,
  };

  const host: CastHandoffHost = {
    getTrack: () => track,
    getAudioEl: () => audioEl,
    getRate: () => rate,
    isAutoFinishSentFor: (id) => autoFinishSentFor === id,
    setPlaying: vi.fn((next) => {
      playing = next;
    }),
    clearError: vi.fn(),
    pauseLocalAudioSilently: vi.fn(),
    flushProgress: vi.fn(),
    recordPlaybackProgress: vi.fn(),
    notifyIntroSkipped: vi.fn(),
    handleEpisodeEnded: vi.fn(),
    syncMediaSessionPlaybackState: vi.fn(),
    syncMediaSessionPositionState: vi.fn(),
    seek,
  };

  const handoff = new PlayerCastHandoff(host, cast);
  handoff.bindHooks();

  return {
    handoff,
    cast,
    host,
    audioEl,
    seek,
    getTrack: () => track,
    setTrack: (next: AudioTrack | null) => {
      track = next;
    },
    isPlaying: () => playing,
    setRate: (next: number) => {
      rate = next;
    },
    setAutoFinishSentFor: (id: string | null) => {
      autoFinishSentFor = id;
    },
  };
}

describe('PlayerCastHandoff', () => {
  beforeEach(() => {
    if (typeof window === 'undefined') {
      vi.stubGlobal('window', { location: { origin: 'https://roche.example' } });
    }
    toast.items = [];
  });

  afterEach(() => {
    audioQueue.reset();
    toast.items = [];
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('hands off local audio time/duration to Cast on connect, clamps playbackRate, and uses public artwork fallback', async () => {
    const h = createHarness();
    await h.handoff.loadCurrentTrack(true);

    expect(h.host.pauseLocalAudioSilently).toHaveBeenCalledTimes(1);
    expect(h.host.clearError).toHaveBeenCalledTimes(1);
    expect(h.cast.loadMedia).toHaveBeenCalledWith({
      itemId: 'ep-cast-1',
      audioUrl: 'https://cdn.example/ep1.mp3',
      title: 'Castable Episode',
      subtitle: 'Podcast Show',
      artworkUrl: 'https://cdn.example/art.jpg',
      currentTime: 120,
      playbackRate: 2,
    });
    expect(h.isPlaying()).toBe(true);
    expect(h.host.syncMediaSessionPlaybackState).toHaveBeenCalledTimes(1);
    expect(h.host.syncMediaSessionPositionState).toHaveBeenCalledTimes(1);
  });

  it('ignores stale loadMedia completions when track switched mid-load', async () => {
    const h = createHarness();
    let resolveLoad!: (ok: boolean) => void;
    (h.cast.loadMedia as ReturnType<typeof vi.fn>).mockImplementationOnce(
      () =>
        new Promise<boolean>((resolve) => {
          resolveLoad = resolve;
        }),
    );

    const p = h.handoff.loadCurrentTrack(false);
    h.setTrack(makeTrack({ itemId: 'ep-other' }));
    resolveLoad(true);
    await p;

    expect(h.host.setPlaying).not.toHaveBeenCalled();
  });

  it('ignores a superseded same-track loadMedia resolving false after a newer load succeeded', async () => {
    const h = createHarness();
    let resolveFirst!: (ok: boolean) => void;
    let resolveSecond!: (ok: boolean) => void;
    (h.cast.loadMedia as ReturnType<typeof vi.fn>)
      .mockImplementationOnce(
        () =>
          new Promise<boolean>((resolve) => {
            resolveFirst = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<boolean>((resolve) => {
            resolveSecond = resolve;
          }),
      );

    const firstLoad = h.handoff.loadCurrentTrack(false);
    const secondLoad = h.handoff.loadCurrentTrack(false);

    resolveSecond(true);
    await secondLoad;
    expect(h.isPlaying()).toBe(true);
    expect(h.host.setPlaying).toHaveBeenCalledTimes(1);
    expect(h.host.setPlaying).toHaveBeenLastCalledWith(true);

    // Superseded first load resolves false later -> must NOT flip playing back to false
    resolveFirst(false);
    await firstLoad;
    expect(h.isPlaying()).toBe(true);
    expect(h.host.setPlaying).toHaveBeenCalledTimes(1);
    expect(h.host.syncMediaSessionPlaybackState).toHaveBeenCalledTimes(1);
  });

  it('ignores pending loadMedia completion after Cast disconnects and resumes locally on the same track', async () => {
    const h = createHarness();
    let resolveLoad!: (ok: boolean) => void;
    (h.cast.loadMedia as ReturnType<typeof vi.fn>).mockImplementationOnce(
      () =>
        new Promise<boolean>((resolve) => {
          resolveLoad = resolve;
        }),
    );

    const pendingLoad = h.handoff.loadCurrentTrack(true);

    // Cast disconnects while loadMedia is still in flight, then user resumes locally on same track
    h.cast.isConnected = false;
    h.cast.hooks().onDisconnected?.(120);
    (h.host.setPlaying as ReturnType<typeof vi.fn>).mockClear();
    (h.host.syncMediaSessionPlaybackState as ReturnType<typeof vi.fn>).mockClear();
    (h.host.syncMediaSessionPositionState as ReturnType<typeof vi.fn>).mockClear();
    h.host.setPlaying(true); // Local playback resumed
    (h.host.setPlaying as ReturnType<typeof vi.fn>).mockClear();

    // Pending Cast load resolves false (or true) after disconnect -> must not clobber local state
    resolveLoad(false);
    await pendingLoad;

    expect(h.isPlaying()).toBe(true);
    expect(h.host.setPlaying).not.toHaveBeenCalled();
    expect(h.host.syncMediaSessionPlaybackState).not.toHaveBeenCalled();
    expect(h.host.syncMediaSessionPositionState).not.toHaveBeenCalled();
  });

  it('disconnects Cast when switching to a track without a public stream URL and rejects requestCast', async () => {
    const h = createHarness(makeTrack({ audioUrl: null }));
    h.handoff.markOwnsActiveCastSession(true);

    await h.handoff.requestCast();
    expect(h.cast.requestCast).not.toHaveBeenCalled();
    expect(toast.items.at(-1)?.isError).toBe(true);

    expect(h.handoff.disconnectIfNoPublicStream(null)).toBe(true);
    expect(h.cast.disconnect).toHaveBeenCalledWith(true);

    expect(h.handoff.disconnectIfNoPublicStream('https://cdn.example/ok.mp3')).toBe(false);
  });

  it('handles Cast disconnect by flushing Cast time and seeking local audio back to resume point', () => {
    const h = createHarness(makeTrack({ currentTime: 40, duration: 1800 }));
    h.handoff.markOwnsActiveCastSession(true);
    h.audioEl.currentTime = 5;

    h.cast.hooks().onDisconnected?.(345);

    expect(h.getTrack()?.currentTime).toBe(345);
    expect(h.isPlaying()).toBe(false);
    expect(h.host.flushProgress).toHaveBeenCalledWith(false, 345, 1800);
    expect(h.audioEl.currentTime).toBe(345);
    expect(h.seek.consumeInternalSeekedIfMatched(345)).toBe(true);
  });

  it('applies pending Cast skip-intro seek on time update and forwards normal progress updates', () => {
    const h = createHarness(makeTrack({ currentTime: 0, duration: 0 }));
    h.handoff.markOwnsActiveCastSession(true);
    h.seek.planNewTrack({
      explicitStartSec: null,
      progress: 0,
      estDuration: 0,
      skipIntroSecs: 45,
      skipEndingSecs: 0,
      isCasting: true,
    });

    h.cast.hooks().onTimeUpdate?.(0.5, 1200);
    expect(h.cast.seekTo).toHaveBeenCalledWith(45);
    expect(h.host.notifyIntroSkipped).toHaveBeenCalledWith('ep-cast-1', 45);
    expect(h.host.recordPlaybackProgress).not.toHaveBeenCalled();

    h.cast.hooks().onTimeUpdate?.(100, 1200);
    expect(h.host.recordPlaybackProgress).toHaveBeenCalledWith(100, 1200);
  });

  it('flushes on Cast pause and triggers episode completion on Cast media ended', () => {
    const h = createHarness();
    h.handoff.markOwnsActiveCastSession(true);
    h.cast.hooks().onPlayStateChange?.(false);
    expect(h.isPlaying()).toBe(false);
    expect(h.host.flushProgress).toHaveBeenCalledWith(false);

    h.cast.hooks().onMediaEnded?.();
    expect(h.host.handleEpisodeEnded).toHaveBeenCalledWith('ep-cast-1', false);
  });

  it('claims remote media ownership when connecting to a Chromecast already playing the matching track', () => {
    const h = createHarness();
    const matchingMedia = {
      contentId: 'https://cdn.example/ep1.mp3',
      mediaId: 'ep-cast-1',
      title: 'Castable Episode',
      subtitle: 'Podcast Show',
      artworkUrl: null,
      currentTime: 420,
      duration: 1800,
      playerState: 'PLAYING',
      isPaused: false,
      isExternal: true,
    };

    h.cast.hooks().onConnected?.('Living Room Speaker', matchingMedia);
    expect(h.cast.loadMedia).not.toHaveBeenCalled();
    expect(h.cast.claimRemoteMedia).toHaveBeenCalledWith(
      'ep-cast-1',
      'https://cdn.example/ep1.mp3',
    );
    expect(h.handoff.ownsActiveCastSession).toBe(true);
    expect(h.getTrack()?.currentTime).toBe(420);
    expect(h.isPlaying()).toBe(true);
  });

  it('does not auto-blast a paused local track on passive connect from Cast modal', () => {
    const h = createHarness();
    h.host.getIsPlaying = () => false;

    h.cast.hooks().onConnected?.('Living Room Speaker', null);
    expect(h.cast.loadMedia).not.toHaveBeenCalled();
    expect(h.handoff.ownsActiveCastSession).toBe(false);
  });

  it('does not overwrite active external Chromecast media on passive connect and raises conflict when user requested Cast', async () => {
    const conflicts: unknown[] = [];
    const h = createHarness();
    h.host.onCastConflict = (c) => conflicts.push(c);

    const externalMedia = {
      contentId: 'https://other.example/other.mp3',
      mediaId: 'other-ep',
      title: 'Other Podcast',
      subtitle: 'Other Show',
      artworkUrl: null,
      currentTime: 240,
      duration: 1200,
      playerState: 'PLAYING',
      isPaused: false,
      isExternal: true,
    };

    // Passive connect (e.g. from Cast modal or session resume): must NOT load local track or clobber
    h.cast.hooks().onConnected?.('Living Room Speaker', externalMedia);
    expect(h.cast.loadMedia).not.toHaveBeenCalled();
    expect(conflicts).toHaveLength(0);

    // User explicitly clicks Cast on local track while Chromecast is busy with external audio
    h.cast.isConnected = false;
    await h.handoff.requestCast();
    h.cast.isConnected = true;
    h.cast.hooks().onConnected?.('Living Room Speaker', externalMedia);
    expect(h.cast.loadMedia).not.toHaveBeenCalled();
    expect(conflicts).toHaveLength(1);

    // External time/ended updates must NOT be attributed to local track
    (h.cast as unknown as { remoteMedia: typeof externalMedia }).remoteMedia = externalMedia;
    h.cast.hooks().onTimeUpdate?.(300, 1200);
    h.cast.hooks().onMediaEnded?.();
    expect(h.host.recordPlaybackProgress).not.toHaveBeenCalled();
    expect(h.host.handleEpisodeEnded).not.toHaveBeenCalled();
  });
});
