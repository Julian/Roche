import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { player } from '../stores/player.svelte';
import { CAST_SDK_URL, chromecast } from './chromecast.svelte';

interface FakeCastHarness {
  emitSessionState: (state: string, session?: cast.framework.CastSession | null) => void;
  emitRemoteEvent: (type: string) => void;
  remotePlayer: {
    isConnected: boolean;
    isMediaLoaded: boolean;
    isPaused: boolean;
    currentTime: number;
    duration: number;
    playerState: string | null;
  };
  loadMediaMock: ReturnType<typeof vi.fn<cast.framework.CastSession['loadMedia']>>;
  endCurrentSessionMock: ReturnType<typeof vi.fn<cast.framework.CastContext['endCurrentSession']>>;
  setIdleReason: (reason: string | null) => void;
}

function installFakeCastEnvironment(): FakeCastHarness {
  const sessionListeners = new Map<
    string,
    Array<(e: { sessionState: string; session?: cast.framework.CastSession | null }) => void>
  >();
  const remoteListeners = new Map<
    string,
    Array<(event: { field: string; value: unknown }) => void>
  >();

  let idleReason: string | null = null;
  const loadMediaMock = vi
    .fn<cast.framework.CastSession['loadMedia']>()
    .mockResolvedValue(undefined);
  const sendMessageMock = vi
    .fn<cast.framework.CastSession['sendMessage']>()
    .mockResolvedValue(undefined);

  const session = {
    getCastDevice: () => ({ friendlyName: 'Living Room Speaker' }),
    getMediaSession: () => ({
      mediaSessionId: 1,
      idleReason,
    }),
    loadMedia: loadMediaMock,
    sendMessage: sendMessageMock,
  } as unknown as cast.framework.CastSession;

  let currentSession: cast.framework.CastSession | null = null;

  const endCurrentSessionMock = vi.fn(() => {
    currentSession = null;
    for (const cb of sessionListeners.get('sessionstatechanged') ?? []) {
      cb({ sessionState: 'SESSION_ENDED', session: null });
    }
  });

  const context = {
    setOptions: vi.fn(),
    requestSession: vi.fn(async () => {
      currentSession = session;
      for (const cb of sessionListeners.get('sessionstatechanged') ?? []) {
        cb({ sessionState: 'SESSION_STARTED', session });
      }
      return undefined;
    }),
    endCurrentSession: endCurrentSessionMock,
    getCurrentSession: () => currentSession,
    addEventListener: (
      type: string,
      handler: (e: { sessionState: string; session?: cast.framework.CastSession | null }) => void,
    ) => {
      const list = sessionListeners.get(type) ?? [];
      list.push(handler);
      sessionListeners.set(type, list);
    },
  };

  const remotePlayer: FakeCastHarness['remotePlayer'] = {
    isConnected: true,
    isMediaLoaded: true,
    isPaused: false,
    currentTime: 0,
    duration: 0,
    playerState: 'IDLE',
  };

  // oxlint-disable-next-line typescript/no-extraneous-class -- fake `new RemotePlayer()` constructor
  class FakeRemotePlayer {
    constructor() {
      return remotePlayer;
    }
  }

  class FakeRemotePlayerController {
    playOrPause = vi.fn();
    seek = vi.fn();
    stop = vi.fn();
    addEventListener(
      type: string,
      handler: (event: { field: string; value: unknown }) => void,
    ): void {
      const list = remoteListeners.get(type) ?? [];
      list.push(handler);
      remoteListeners.set(type, list);
    }
  }

  const fakeWin = {
    isSecureContext: true,
    location: { origin: 'https://roche.example' },
    chrome: {
      cast: {
        AutoJoinPolicy: { ORIGIN_SCOPED: 'origin_scoped' },
        Image: class {
          url: string;
          constructor(url: string) {
            this.url = url;
          }
        },
        media: {
          DEFAULT_MEDIA_RECEIVER_APPLICATION_ID: 'CC1AD845',
          MediaInfo: class {
            contentId: string;
            contentType: string;
            constructor(contentId: string, contentType: string) {
              this.contentId = contentId;
              this.contentType = contentType;
            }
          },
          // oxlint-disable-next-line typescript/no-extraneous-class -- fake `new GenericMediaMetadata()` constructor
          GenericMediaMetadata: class {},
          LoadRequest: class {
            media: unknown;
            constructor(media: unknown) {
              this.media = media;
            }
          },
        },
      },
    },
    cast: {
      framework: {
        CastContext: { getInstance: () => context },
        CastContextEventType: { SESSION_STATE_CHANGED: 'sessionstatechanged' },
        SessionState: {
          SESSION_STARTED: 'SESSION_STARTED',
          SESSION_RESUMED: 'SESSION_RESUMED',
          SESSION_ENDED: 'SESSION_ENDED',
          SESSION_START_FAILED: 'SESSION_START_FAILED',
        },
        RemotePlayer: FakeRemotePlayer,
        RemotePlayerController: FakeRemotePlayerController,
        RemotePlayerEventType: {
          IS_CONNECTED_CHANGED: 'isConnectedChanged',
          IS_MEDIA_LOADED_CHANGED: 'isMediaLoadedChanged',
          IS_PAUSED_CHANGED: 'isPausedChanged',
          CURRENT_TIME_CHANGED: 'currentTimeChanged',
          DURATION_CHANGED: 'durationChanged',
          PLAYER_STATE_CHANGED: 'playerStateChanged',
        },
      },
    },
  } as unknown as Window;

  vi.stubGlobal('window', fakeWin);
  vi.stubGlobal('document', {
    head: { appendChild: vi.fn() },
    querySelector: vi.fn(() => null),
    contains: vi.fn(() => false),
  });
  vi.stubGlobal('sessionStorage', {
    getItem: vi.fn(() => null),
    setItem: vi.fn(),
    removeItem: vi.fn(),
  });

  return {
    emitSessionState: (state, nextSession) => {
      if (state === 'SESSION_STARTED' || state === 'SESSION_RESUMED') {
        currentSession = nextSession ?? session;
      } else if (state === 'SESSION_ENDED') {
        currentSession = null;
      }
      for (const cb of sessionListeners.get('sessionstatechanged') ?? []) {
        cb({ sessionState: state, session: currentSession });
      }
    },
    emitRemoteEvent: (type) => {
      for (const cb of remoteListeners.get(type) ?? []) {
        cb({ field: type, value: undefined });
      }
    },
    remotePlayer,
    loadMediaMock,
    endCurrentSessionMock,
    setIdleReason: (reason) => {
      idleReason = reason;
    },
  };
}

describe('ChromecastStore & AudioPlayerStore integration', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-10-01T12:00:00Z'));
    chromecast._resetForTest();
    player.close();
    player.bindAudioElement(null);
  });

  afterEach(() => {
    player.close();
    player.bindAudioElement(null);
    chromecast._resetForTest();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('removes a failed SDK script tag so a subsequent Cast click can retry cleanly', async () => {
    const scripts: Array<{
      src: string;
      async: boolean;
      errorListeners: Array<() => void>;
      addEventListener: (type: string, listener: () => void) => void;
      remove: ReturnType<typeof vi.fn>;
    }> = [];

    const fakeWin: {
      isSecureContext: boolean;
      chrome: Record<string, unknown>;
      __onGCastApiAvailable?: (isAvailable: boolean, reason?: string) => void;
    } = {
      isSecureContext: true,
      chrome: {},
    };

    vi.stubGlobal('window', fakeWin);
    vi.stubGlobal('document', {
      querySelector: vi.fn(
        (sel: string) =>
          scripts.find((s) => sel.includes(s.src) && s.remove.mock.calls.length === 0) ?? null,
      ),
      createElement: vi.fn(() => {
        const errorListeners: Array<() => void> = [];
        const el = {
          src: '',
          async: false,
          errorListeners,
          addEventListener: (type: string, listener: () => void) => {
            if (type === 'error') {
              errorListeners.push(listener);
            }
          },
          remove: vi.fn(),
        };
        return el;
      }),
      head: {
        appendChild: vi.fn((el: (typeof scripts)[number]) => {
          scripts.push(el);
        }),
      },
    });

    // First attempt fails to load script
    const first = chromecast.requestCast();
    expect(scripts).toHaveLength(1);
    expect(scripts[0]!.src).toBe(CAST_SDK_URL);
    for (const listener of scripts[0]!.errorListeners) {
      listener();
    }
    await expect(first).resolves.toBe(false);
    expect(scripts[0]!.remove).toHaveBeenCalledTimes(1);

    // Second attempt injects a brand new script tag instead of deadlocking on the failed tag
    const second = chromecast.requestCast();
    expect(scripts).toHaveLength(2);
    fakeWin.__onGCastApiAvailable?.(false);
    await expect(second).resolves.toBe(false);
    expect(scripts[1]!.remove).toHaveBeenCalledTimes(1);
  });

  it('flushes Cast resumeTime (not stale local audioEl.currentTime) on disconnect and gates stale events during loadMedia', async () => {
    const harness = installFakeCastEnvironment();
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    let resolvedSrc = '';
    const audioMock = {
      get src() {
        return resolvedSrc;
      },
      set src(val: string) {
        resolvedSrc = val ? new URL(val, 'https://roche.example').href : '';
      },
      currentTime: 12,
      duration: 1000,
      paused: true,
      playbackRate: 1,
      readyState: 1,
      play: vi.fn().mockResolvedValue(undefined),
      pause: vi.fn(() => {
        audioMock.paused = true;
      }),
      removeAttribute: vi.fn(() => {
        resolvedSrc = '';
      }),
      load: vi.fn(),
    };
    const fakeAudioEl = audioMock as unknown as HTMLAudioElement;

    player.bindAudioElement(fakeAudioEl);
    player.playOrToggle({
      itemId: 'ep-1',
      title: 'Episode 1',
      feed: 'Show',
      audioUrl: 'https://cdn.example/ep1.mp3',
      durationSeconds: 1000,
    });

    // Local <audio> sits at stale pre-Cast position 12s while Cast advances to 500s
    await player.castCurrentTrack();
    expect(chromecast.isConnected).toBe(true);

    vi.advanceTimersByTime(6_000);
    harness.remotePlayer.playerState = 'PLAYING';
    harness.remotePlayer.duration = 1000;
    harness.remotePlayer.currentTime = 500;
    harness.emitRemoteEvent('currentTimeChanged');
    expect(player.track?.currentTime).toBe(500);

    // Now advance Cast to 620s without triggering the 5s beacon yet, then disconnect Cast
    harness.remotePlayer.currentTime = 620;
    harness.emitRemoteEvent('currentTimeChanged');
    patchSpy.mockClear();

    chromecast.disconnect(true);
    expect(chromecast.isConnected).toBe(false);
    // Server must receive 0.62 (620/1000), NOT 0.012 (stale local audioEl.currentTime = 12)
    expect(patchSpy).toHaveBeenCalledWith(
      '/api/v1/items/ep-1',
      { read_progress: 0.62, progress_source: 'audio' },
      expect.objectContaining({ keepalive: false }),
    );
    expect(fakeAudioEl.currentTime).toBe(620);

    // Reconnect and verify loadMedia gates stale Episode 1 events while Episode 2 is loading
    let resolveLoadB: ((val: undefined) => void) | null = null;
    harness.loadMediaMock.mockResolvedValueOnce(undefined);
    await player.castCurrentTrack();

    harness.loadMediaMock.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveLoadB = resolve;
        }),
    );

    patchSpy.mockClear();
    player.playOrToggle({
      itemId: 'ep-2',
      title: 'Episode 2',
      feed: 'Show',
      audioUrl: 'https://cdn.example/ep2.mp3',
      durationSeconds: 500,
    });

    // While Episode 2's loadMedia is in flight, a stale 990/1000 event from Episode 1 arrives!
    harness.remotePlayer.playerState = 'PLAYING';
    harness.remotePlayer.duration = 1000;
    harness.remotePlayer.currentTime = 990;
    harness.emitRemoteEvent('currentTimeChanged');

    // Episode 2 must NOT be falsely auto-finished or overwritten by Episode 1's 990s event
    expect(player.track?.itemId).toBe('ep-2');
    expect(player.track?.currentTime).toBe(0);
    expect(patchSpy.mock.calls.filter(([p]) => p === '/api/v1/items/ep-2')).toHaveLength(0);

    resolveLoadB!(undefined);
    await Promise.resolve();
    await Promise.resolve();

    // Switching to an episode with no public audioUrl disconnects Cast cleanly before local playback
    player.playOrToggle({
      itemId: 'ep-local',
      title: 'Private Episode',
      feed: 'Show',
      audioUrl: null,
      durationSeconds: 300,
    });
    expect(harness.endCurrentSessionMock).toHaveBeenCalled();
    expect(chromecast.isConnected).toBe(false);
    expect(player.track?.itemId).toBe('ep-local');
  });

  it('ignores ct=0 when IDLE on finish and deduplicates pause notifications', async () => {
    const harness = installFakeCastEnvironment();
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    player.playOrToggle({
      itemId: 'ep-finish',
      title: 'Finishing Episode',
      feed: 'Show',
      audioUrl: 'https://cdn.example/finish.mp3',
      durationSeconds: 200,
    });
    await player.castCurrentTrack();

    // Play to 100s then pause via both IS_PAUSED_CHANGED and PLAYER_STATE_CHANGED
    vi.advanceTimersByTime(6_000);
    harness.remotePlayer.playerState = 'PLAYING';
    harness.remotePlayer.duration = 200;
    harness.remotePlayer.currentTime = 100;
    harness.emitRemoteEvent('currentTimeChanged');

    harness.remotePlayer.currentTime = 110;
    harness.emitRemoteEvent('currentTimeChanged');
    patchSpy.mockClear();

    harness.remotePlayer.isPaused = true;
    harness.emitRemoteEvent('isPausedChanged');
    harness.remotePlayer.playerState = 'PAUSED';
    harness.emitRemoteEvent('playerStateChanged');

    // Only ONE pause beacon should be sent (deduplicated)
    expect(patchSpy).toHaveBeenCalledTimes(1);
    expect(patchSpy).toHaveBeenCalledWith(
      '/api/v1/items/ep-finish',
      { read_progress: 0.55, progress_source: 'audio' },
      expect.anything(),
    );

    // Now finish episode and emit IDLE + ct=0
    patchSpy.mockClear();
    harness.remotePlayer.isPaused = false;
    harness.remotePlayer.playerState = 'PLAYING';
    harness.emitRemoteEvent('playerStateChanged');
    harness.remotePlayer.currentTime = 198;
    harness.emitRemoteEvent('currentTimeChanged');

    harness.setIdleReason('FINISHED');
    harness.remotePlayer.playerState = 'IDLE';
    harness.emitRemoteEvent('playerStateChanged');
    harness.remotePlayer.currentTime = 0;
    harness.emitRemoteEvent('currentTimeChanged');

    // Must never send read_progress: 0 after finishing!
    for (const [, body] of patchSpy.mock.calls) {
      expect((body as { read_progress: number }).read_progress).toBeGreaterThan(0);
    }
  });

  it('surfaces active external Chromecast media on connect without overwriting it and supports non-destructive local fallback', async () => {
    const harness = installFakeCastEnvironment();
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    const externalSession = {
      getCastDevice: () => ({ friendlyName: 'Kitchen Speaker' }),
      getMediaSession: () => ({
        mediaSessionId: 9,
        playerState: 'PLAYING',
        currentTime: 300,
        media: {
          contentId: 'https://other.example/external.mp3',
          contentType: 'audio/mpeg',
          duration: 1800,
          metadata: {
            title: 'External Episode',
            subtitle: 'External Show',
          },
          customData: {
            mediaId: 'ext-item-1',
          },
        },
      }),
      loadMedia: (req: chrome.cast.media.LoadRequest) => harness.loadMediaMock(req),
      sendMessage: () => Promise.resolve(undefined),
    } as unknown as cast.framework.CastSession;

    // Connect passively (e.g. from Cast modal) while Kitchen Speaker is already playing
    await chromecast.requestCast();
    harness.emitSessionState('SESSION_RESUMED', externalSession);

    expect(chromecast.isConnected).toBe(true);
    expect(chromecast.remoteMedia?.title).toBe('External Episode');
    expect(chromecast.remoteMedia?.subtitle).toBe('External Show');
    expect(chromecast.remoteMedia?.isExternal).toBe(true);
    expect(harness.loadMediaMock).not.toHaveBeenCalled();

    // Clicking Play on a Roche podcast triggers castConflict instead of clobbering Kitchen Speaker
    player.playOrToggle({
      itemId: 'ep-local-1',
      title: 'My Episode',
      feed: 'My Podcast',
      audioUrl: 'https://cdn.example/mine.mp3',
      durationSeconds: 600,
    });
    expect(player.castConflict).not.toBeNull();
    expect(player.castConflict?.remoteMedia.title).toBe('External Episode');
    expect(harness.loadMediaMock).not.toHaveBeenCalled();

    // Choosing "Play in browser" disconnects via endCurrentSession(false) synchronously so speaker keeps playing!
    player.confirmCastConflictPlayLocally();
    expect(harness.endCurrentSessionMock).toHaveBeenCalledWith(false);
    expect(chromecast.isConnected).toBe(false);
    expect(player.castConflict).toBeNull();
    expect(player.track?.itemId).toBe('ep-local-1');
    expect(harness.loadMediaMock).not.toHaveBeenCalled();
    expect(patchSpy).not.toHaveBeenCalled();
  });

  it('keeps local track isolated when external Chromecast media finishes and adopts same-episode remote media without restarting', async () => {
    const harness = installFakeCastEnvironment();
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    // Simulate an earlier cast in this tab, then disconnect
    player.playOrToggle({
      itemId: 'ep-earlier',
      title: 'Earlier Episode',
      feed: 'Show',
      audioUrl: 'https://cdn.example/earlier.mp3',
      durationSeconds: 300,
    });
    await player.castCurrentTrack();
    chromecast.disconnect(true);
    expect(chromecast.isConnected).toBe(false);

    // Load a local episode, then passively connect to external Chromecast media
    player.playOrToggle({
      itemId: 'ep-local-2',
      title: 'Local Episode',
      feed: 'Show',
      audioUrl: 'https://cdn.example/local2.mp3',
      durationSeconds: 600,
    });
    const externalSession = {
      getCastDevice: () => ({ friendlyName: 'Office Speaker' }),
      getMediaSession: () => ({
        mediaSessionId: 42,
        playerState: 'PLAYING',
        idleReason: 'FINISHED',
        currentTime: 180,
        media: {
          contentId: 'https://other.example/ext2.mp3',
          contentType: 'audio/mpeg',
          duration: 300,
          metadata: { title: 'External Show' },
        },
      }),
      loadMedia: (req: chrome.cast.media.LoadRequest) => harness.loadMediaMock(req),
      sendMessage: () => Promise.resolve(undefined),
    } as unknown as cast.framework.CastSession;
    await chromecast.requestCast();
    harness.emitSessionState('SESSION_RESUMED', externalSession);
    expect(player.isCastingCurrentTrack).toBe(false);
    patchSpy.mockClear();

    // External media finishes -> must NOT flip isCastingCurrentTrack to true or auto-finish local track!
    harness.remotePlayer.playerState = 'IDLE';
    harness.emitRemoteEvent('playerStateChanged');
    expect(player.isCastingCurrentTrack).toBe(false);
    expect(player.track?.itemId).toBe('ep-local-2');
    expect(patchSpy).not.toHaveBeenCalled();

    // Now test adopting the exact same episode when user clicks Play while passively connected
    player.close();
    harness.loadMediaMock.mockClear();
    const matchingSession = {
      getCastDevice: () => ({ friendlyName: 'Office Speaker' }),
      getMediaSession: () => ({
        mediaSessionId: 43,
        playerState: 'PLAYING',
        currentTime: 250,
        media: {
          contentId: 'https://cdn.example/shared.mp3',
          contentType: 'audio/mpeg',
          duration: 1000,
          metadata: { title: 'Shared Episode' },
          customData: { mediaId: 'ep-shared' },
        },
      }),
      loadMedia: (req: chrome.cast.media.LoadRequest) => harness.loadMediaMock(req),
      sendMessage: () => Promise.resolve(undefined),
    } as unknown as cast.framework.CastSession;
    harness.emitSessionState('SESSION_RESUMED', matchingSession);
    expect(chromecast.remoteMedia?.isExternal).toBe(true);

    player.playOrToggle({
      itemId: 'ep-shared',
      title: 'Shared Episode',
      feed: 'Show',
      audioUrl: 'https://cdn.example/shared.mp3',
      progress: 0.05,
      durationSeconds: 1000,
    });
    // Must adopt live 250s position without issuing a Cast loadMedia reload!
    expect(harness.loadMediaMock).not.toHaveBeenCalled();
    expect(player.castConflict).toBeNull();
    expect(player.isCastingCurrentTrack).toBe(true);
    expect(chromecast.remoteMedia?.isExternal).toBe(false);
    expect(player.track?.currentTime).toBe(250);
  });

  it('replaces Chromecast when confirming conflict for an already-loaded local track', async () => {
    const harness = installFakeCastEnvironment();

    player.playOrToggle({
      itemId: 'ep-loaded',
      title: 'Already Loaded',
      feed: 'Show',
      audioUrl: 'https://cdn.example/loaded.mp3',
      durationSeconds: 600,
    });

    const externalSession = {
      getCastDevice: () => ({ friendlyName: 'Den Speaker' }),
      getMediaSession: () => ({
        mediaSessionId: 50,
        playerState: 'PLAYING',
        currentTime: 90,
        media: {
          contentId: 'https://other.example/other.mp3',
          contentType: 'audio/mpeg',
          duration: 600,
          metadata: { title: 'Other Audio' },
        },
      }),
      loadMedia: (req: chrome.cast.media.LoadRequest) => harness.loadMediaMock(req),
      sendMessage: () => Promise.resolve(undefined),
    } as unknown as cast.framework.CastSession;
    await chromecast.requestCast();
    harness.emitSessionState('SESSION_RESUMED', externalSession);
    harness.loadMediaMock.mockClear();

    // User clicks Cast button on player bar -> conflict modal opens for 'connect'
    await player.castCurrentTrack();
    expect(player.castConflict?.reason).toBe('connect');

    // Confirming "Replace & cast now" loads the already-loaded local track onto Chromecast!
    await player.confirmCastConflictReplace();
    expect(harness.loadMediaMock).toHaveBeenCalledTimes(1);
    expect(player.isCastingCurrentTrack).toBe(true);
  });
});
