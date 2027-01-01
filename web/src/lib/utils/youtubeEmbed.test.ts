import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  buildYouTubeEmbedUrl,
  createYouTubeEmbedIframe,
  formatYouTubeEmbedError,
  isValidYouTubeVideoId,
  parseYouTubeEmbedMessage,
  YOUTUBE_EMBED_ALLOW,
  YOUTUBE_EMBED_ORIGIN,
  YOUTUBE_EMBED_REFERRER_POLICY,
  YOUTUBE_EMBED_SANDBOX,
  YOUTUBE_PLAYER_STATE,
  YouTubeEmbedBridge,
} from './youtubeEmbed';

interface FakeIframe {
  src: string;
  title: string;
  allow: string;
  allowFullscreen: boolean;
  referrerPolicy: string;
  loading: string;
  className: string;
  contentWindow: Window;
  attrs: Record<string, string>;
  setAttribute: (name: string, value: string) => void;
  getAttribute: (name: string) => string | null;
  addEventListener: (type: string, cb: () => void) => void;
  removeEventListener: (type: string, cb: () => void) => void;
  emitLoad: () => void;
}

function createFakeIframe(contentWindow: Window): FakeIframe {
  const attrs: Record<string, string> = {};
  const loadListeners = new Set<() => void>();
  return {
    src: '',
    title: '',
    allow: '',
    allowFullscreen: false,
    referrerPolicy: '',
    loading: '',
    className: '',
    contentWindow,
    attrs,
    setAttribute(name, value) {
      attrs[name] = value;
    },
    getAttribute(name) {
      return attrs[name] ?? null;
    },
    addEventListener(type, cb) {
      if (type === 'load') loadListeners.add(cb);
    },
    removeEventListener(type, cb) {
      if (type === 'load') loadListeners.delete(cb);
    },
    emitLoad() {
      for (const cb of loadListeners) cb();
    },
  };
}

describe('youtubeEmbed URL builder and message parser', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('validates canonical 11-char IDs and rejects playlist sentinel videoseries', () => {
    expect(isValidYouTubeVideoId('dQw4w9WgXcQ')).toBe(true);
    expect(isValidYouTubeVideoId('A1b2C3_d4-E')).toBe(true);
    expect(isValidYouTubeVideoId('videoseries')).toBe(false);
    expect(isValidYouTubeVideoId('VideoSeries')).toBe(false);
    expect(isValidYouTubeVideoId('short')).toBe(false);
    expect(isValidYouTubeVideoId('bad!chars!!')).toBe(false);
    expect(isValidYouTubeVideoId(null)).toBe(false);
  });

  it('builds privacy-enhanced youtube-nocookie.com URLs and supports enableJsApi: false', () => {
    const url = buildYouTubeEmbedUrl('dQw4w9WgXcQ', {
      autoplay: true,
      startSeconds: 125.9,
      origin: 'https://roche.tailnet.ts.net',
    });
    expect(url).not.toBeNull();
    const parsed = new URL(url!);
    expect(parsed.origin).toBe(YOUTUBE_EMBED_ORIGIN);
    expect(parsed.pathname).toBe('/embed/dQw4w9WgXcQ');
    expect(parsed.searchParams.get('rel')).toBe('0');
    expect(parsed.searchParams.get('playsinline')).toBe('1');
    expect(parsed.searchParams.get('enablejsapi')).toBe('1');
    expect(parsed.searchParams.get('origin')).toBe('https://roche.tailnet.ts.net');
    expect(parsed.searchParams.get('autoplay')).toBe('1');
    expect(parsed.searchParams.get('start')).toBe('125');

    // Omits start for 0/negative/NaN and skips non-http(s) origins
    const clean = new URL(
      buildYouTubeEmbedUrl('aircAruvnKk', {
        startSeconds: 0,
        origin: 'file:///tmp/test.html',
      })!,
    );
    expect(clean.searchParams.has('start')).toBe(false);
    expect(clean.searchParams.has('autoplay')).toBe(false);
    expect(clean.searchParams.has('origin')).toBe(false);

    // enableJsApi: false omits enablejsapi and origin
    const noJsApi = new URL(
      buildYouTubeEmbedUrl('aircAruvnKk', {
        enableJsApi: false,
        origin: 'https://roche.tailnet.ts.net',
      })!,
    );
    expect(noJsApi.searchParams.has('enablejsapi')).toBe(false);
    expect(noJsApi.searchParams.has('origin')).toBe(false);

    // Rejects invalid IDs & videoseries
    expect(buildYouTubeEmbedUrl('videoseries')).toBeNull();
    expect(buildYouTubeEmbedUrl('short')).toBeNull();
    expect(buildYouTubeEmbedUrl('bad!chars!!')).toBeNull();
    expect(buildYouTubeEmbedUrl('')).toBeNull();
    expect(buildYouTubeEmbedUrl(null)).toBeNull();
  });

  it('strictly parses YouTube postMessage JSON strings and formats error codes', () => {
    expect(parseYouTubeEmbedMessage(JSON.stringify({ event: 'onReady', id: 7 }))).toEqual({
      type: 'ready',
      widgetId: 7,
    });
    expect(
      parseYouTubeEmbedMessage(
        JSON.stringify({ event: 'onStateChange', info: 1, channel: 'widget' }),
      ),
    ).toEqual({
      type: 'state',
      playerState: 1,
    });
    expect(parseYouTubeEmbedMessage(JSON.stringify({ event: 'onError', info: 150 }))).toEqual({
      type: 'error',
      code: 150,
    });
    expect(
      parseYouTubeEmbedMessage(
        JSON.stringify({
          event: 'infoDelivery',
          info: { currentTime: 42.5, duration: 300, playerState: 1, error: 101 },
        }),
      ),
    ).toEqual({
      type: 'info',
      initial: false,
      currentTime: 42.5,
      duration: 300,
      playerState: 1,
      errorCode: 101,
    });
    expect(
      parseYouTubeEmbedMessage(
        JSON.stringify({
          event: 'initialDelivery',
          info: { currentTime: -5, duration: 0, playerState: -1, error: 0 },
        }),
      ),
    ).toEqual({
      type: 'info',
      initial: true,
      playerState: -1,
    });

    // Rejects non-strings, arrays, oversized payloads, wrong channel, non-integer states, error <= 0
    expect(parseYouTubeEmbedMessage({ event: 'onReady' })).toBeNull();
    expect(parseYouTubeEmbedMessage('[]')).toBeNull();
    expect(
      parseYouTubeEmbedMessage(JSON.stringify({ event: 'infoDelivery', info: [] })),
    ).toBeNull();
    expect(
      parseYouTubeEmbedMessage(JSON.stringify({ event: 'onReady', channel: 'other' })),
    ).toBeNull();
    expect(
      parseYouTubeEmbedMessage(JSON.stringify({ event: 'onStateChange', info: 1.5 })),
    ).toBeNull();
    expect(parseYouTubeEmbedMessage(JSON.stringify({ event: 'onError', info: 0 }))).toBeNull();
    expect(parseYouTubeEmbedMessage(JSON.stringify({ event: 'onError', info: -2 }))).toBeNull();
    expect(parseYouTubeEmbedMessage(`{${'a'.repeat(300_000)}}`)).toBeNull();
    expect(parseYouTubeEmbedMessage('not-json')).toBeNull();
    expect(parseYouTubeEmbedMessage('{broken')).toBeNull();
    expect(parseYouTubeEmbedMessage(null)).toBeNull();

    expect(formatYouTubeEmbedError(2)).toContain('Invalid');
    expect(formatYouTubeEmbedError(5)).toContain('could not play');
    expect(formatYouTubeEmbedError(101)).toContain('disabled embedded playback');
    expect(formatYouTubeEmbedError(150)).toContain('disabled embedded playback');
    expect(formatYouTubeEmbedError(100)).toContain('unavailable');
    expect(formatYouTubeEmbedError(153)).toContain('referrer');
    expect(formatYouTubeEmbedError(999)).toContain('Unable to play');
  });

  it('creates sandboxed youtube-nocookie iframes with tightened allow & strict-origin-when-cross-origin', () => {
    const fakeIframe = createFakeIframe({} as Window);
    vi.stubGlobal('window', { location: { origin: 'https://roche.example' } });
    vi.stubGlobal('document', {
      createElement: vi.fn((tag: string) => {
        expect(tag).toBe('iframe');
        return fakeIframe;
      }),
    });

    const iframe = createYouTubeEmbedIframe({
      videoId: 'dQw4w9WgXcQ',
      title: 'Clean Talk',
      autoplay: true,
      className: 'custom-frame',
    });
    expect(iframe).toBe(fakeIframe);
    expect(fakeIframe.src).toContain(`${YOUTUBE_EMBED_ORIGIN}/embed/dQw4w9WgXcQ`);
    expect(fakeIframe.src).toContain('enablejsapi=1');
    expect(fakeIframe.src).toContain('autoplay=1');
    expect(fakeIframe.src).toContain('origin=https%3A%2F%2Froche.example');
    expect(fakeIframe.title).toBe('Clean Talk');
    expect(fakeIframe.allow).toBe(YOUTUBE_EMBED_ALLOW);
    expect(fakeIframe.allow).not.toContain('accelerometer');
    expect(fakeIframe.allow).not.toContain('gyroscope');
    expect(fakeIframe.allowFullscreen).toBe(true);
    expect(fakeIframe.getAttribute('sandbox')).toBe(YOUTUBE_EMBED_SANDBOX);
    expect(fakeIframe.getAttribute('sandbox')).not.toContain('allow-top-navigation');
    expect(fakeIframe.getAttribute('referrerpolicy')).toBe(YOUTUBE_EMBED_REFERRER_POLICY);
    expect(fakeIframe.className).toBe('custom-frame');

    expect(createYouTubeEmbedIframe({ videoId: 'bad', title: 'Nope' })).toBeNull();
    expect(createYouTubeEmbedIframe({ videoId: 'videoseries', title: 'Nope' })).toBeNull();
  });
});

describe('YouTubeEmbedBridge', () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('performs listening handshake, filters origin/source/widgetId, flushes queued seek+pause, and tracks state/time/errors', () => {
    vi.useFakeTimers();

    const messageListeners = new Set<(event: MessageEvent) => void>();
    const fakeWindow = {
      addEventListener(type: string, cb: (event: MessageEvent) => void) {
        if (type === 'message') messageListeners.add(cb);
      },
      removeEventListener(type: string, cb: (event: MessageEvent) => void) {
        if (type === 'message') messageListeners.delete(cb);
      },
      dispatchMessage(event: Partial<MessageEvent>) {
        for (const cb of messageListeners) cb(event as MessageEvent);
      },
    };
    vi.stubGlobal('window', fakeWindow);

    const posted: Array<{ message: Record<string, unknown>; targetOrigin: string }> = [];
    const fakeContentWindow = {
      postMessage: vi.fn((raw: string, targetOrigin: string) => {
        posted.push({ message: JSON.parse(raw) as Record<string, unknown>, targetOrigin });
      }),
    } as unknown as Window;
    const iframe = createFakeIframe(fakeContentWindow);

    const onStateChange = vi.fn();
    const onTimeUpdate = vi.fn();
    const onError = vi.fn();

    const bridge = new YouTubeEmbedBridge(
      iframe as unknown as HTMLIFrameElement,
      { onStateChange, onTimeUpdate, onError },
      { handshakeIntervalMs: 100, maxHandshakeAttempts: 5 },
    );

    bridge.start();
    expect(posted).toHaveLength(1);
    expect(posted[0]?.targetOrigin).toBe(YOUTUBE_EMBED_ORIGIN);
    const widgetId = posted[0]?.message.id as number;
    expect(typeof widgetId).toBe('number');
    expect(posted[0]?.message).toMatchObject({
      event: 'listening',
      id: widgetId,
      channel: 'widget',
    });

    // Retries handshake before ack and restarts cleanly on iframe load event
    vi.advanceTimersByTime(100);
    expect(posted).toHaveLength(2);
    iframe.emitLoad();
    expect(posted).toHaveLength(3);

    // Queue a seek before ready, then pause before ready (must send seekTo AND pauseVideo on ready)
    bridge.seekTo(90, true);
    bridge.pause();
    expect(posted).toHaveLength(3);

    // Reject wrong origin, wrong source, and mismatched widgetId
    fakeWindow.dispatchMessage({
      origin: 'https://www.youtube.com',
      source: fakeContentWindow,
      data: JSON.stringify({ event: 'onReady' }),
    });
    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeWindow as unknown as Window,
      data: JSON.stringify({ event: 'onReady' }),
    });
    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeContentWindow,
      data: JSON.stringify({ event: 'onReady', id: widgetId + 999 }),
    });
    expect(bridge.ready).toBe(false);

    // Non-initial infoDelivery still marks ready so the bridge can never wedge
    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeContentWindow,
      data: JSON.stringify({
        event: 'infoDelivery',
        id: widgetId,
        info: { currentTime: 0, duration: 600, playerState: YOUTUBE_PLAYER_STATE.CUED },
      }),
    });
    expect(bridge.ready).toBe(true);
    expect(onTimeUpdate).toHaveBeenCalledWith(0, 600);
    expect(onStateChange).toHaveBeenCalledWith(YOUTUBE_PLAYER_STATE.CUED);

    const commandsAfterReady = posted.slice(3).map((p) => p.message);
    expect(commandsAfterReady).toEqual([
      expect.objectContaining({
        event: 'command',
        func: 'addEventListener',
        args: ['onStateChange'],
      }),
      expect.objectContaining({ event: 'command', func: 'addEventListener', args: ['onError'] }),
      expect.objectContaining({ event: 'command', func: 'seekTo', args: [90, true] }),
      expect.objectContaining({ event: 'command', func: 'pauseVideo', args: [] }),
    ]);

    // Handshake retries stop once acknowledged
    const countBeforeAdvance = posted.length;
    vi.advanceTimersByTime(500);
    expect(posted.length).toBe(countBeforeAdvance);

    // Runtime infoDelivery error + onError both dispatch formatted messages
    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeContentWindow,
      data: JSON.stringify({
        event: 'infoDelivery',
        info: {
          currentTime: 120,
          duration: 600,
          playerState: YOUTUBE_PLAYER_STATE.PLAYING,
          error: 101,
        },
      }),
    });
    expect(onTimeUpdate).toHaveBeenLastCalledWith(120, 600);
    expect(onStateChange).toHaveBeenLastCalledWith(YOUTUBE_PLAYER_STATE.PLAYING);
    expect(onError).toHaveBeenLastCalledWith(
      101,
      'The uploader disabled embedded playback for this video.',
    );

    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeContentWindow,
      data: JSON.stringify({ event: 'onError', info: 150 }),
    });
    expect(onError).toHaveBeenLastCalledWith(
      150,
      'The uploader disabled embedded playback for this video.',
    );

    // Direct commands work once ready
    bridge.seekTo(150, true);
    expect(posted.slice(-2).map((p) => p.message)).toEqual([
      expect.objectContaining({ event: 'command', func: 'seekTo', args: [150, true] }),
      expect.objectContaining({ event: 'command', func: 'playVideo', args: [] }),
    ]);

    bridge.destroy();
    expect(messageListeners.size).toBe(0);
    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeContentWindow,
      data: JSON.stringify({ event: 'onStateChange', info: YOUTUBE_PLAYER_STATE.ENDED }),
    });
    expect(onStateChange).toHaveBeenCalledTimes(2);
  });

  it('caps handshake attempts and honors pre-ready pause superseded by seekTo(..., true) on onReady', () => {
    vi.useFakeTimers();

    const messageListeners = new Set<(event: MessageEvent) => void>();
    const fakeWindow = {
      addEventListener(type: string, cb: (event: MessageEvent) => void) {
        if (type === 'message') messageListeners.add(cb);
      },
      removeEventListener(type: string, cb: (event: MessageEvent) => void) {
        if (type === 'message') messageListeners.delete(cb);
      },
      dispatchMessage(event: Partial<MessageEvent>) {
        for (const cb of messageListeners) cb(event as MessageEvent);
      },
    };
    vi.stubGlobal('window', fakeWindow);

    const posted: Array<Record<string, unknown>> = [];
    const fakeContentWindow = {
      postMessage: vi.fn((raw: string) => {
        posted.push(JSON.parse(raw) as Record<string, unknown>);
      }),
    } as unknown as Window;
    const iframe = createFakeIframe(fakeContentWindow);

    const bridge = new YouTubeEmbedBridge(
      iframe as unknown as HTMLIFrameElement,
      {},
      { handshakeIntervalMs: 50, maxHandshakeAttempts: 3 },
    );
    bridge.start();
    vi.advanceTimersByTime(500);
    // Initial send + 2 interval sends = capped at maxHandshakeAttempts (3)
    expect(posted).toHaveLength(3);

    bridge.pause();
    bridge.seekTo(45, true);
    fakeWindow.dispatchMessage({
      origin: YOUTUBE_EMBED_ORIGIN,
      source: fakeContentWindow,
      data: JSON.stringify({ event: 'onReady' }),
    });
    const afterReady = posted.slice(3);
    expect(afterReady).toEqual([
      expect.objectContaining({ func: 'addEventListener', args: ['onStateChange'] }),
      expect.objectContaining({ func: 'addEventListener', args: ['onError'] }),
      expect.objectContaining({ func: 'seekTo', args: [45, true] }),
      expect.objectContaining({ func: 'playVideo', args: [] }),
    ]);

    bridge.destroy();
  });
});
