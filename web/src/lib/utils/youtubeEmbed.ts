export const YOUTUBE_EMBED_ORIGIN = 'https://www.youtube-nocookie.com';
export const YOUTUBE_EMBED_ALLOW = 'autoplay; encrypted-media; fullscreen; picture-in-picture';
export const YOUTUBE_EMBED_SANDBOX =
  'allow-scripts allow-same-origin allow-presentation allow-popups allow-popups-to-escape-sandbox';
export const YOUTUBE_EMBED_REFERRER_POLICY = 'strict-origin-when-cross-origin' as const;

export const YOUTUBE_PLAYER_STATE = {
  UNSTARTED: -1,
  ENDED: 0,
  PLAYING: 1,
  PAUSED: 2,
  BUFFERING: 3,
  CUED: 5,
} as const;

export type YouTubePlayerState =
  (typeof YOUTUBE_PLAYER_STATE)[keyof typeof YOUTUBE_PLAYER_STATE];

const YOUTUBE_VIDEO_ID_RE = /^[A-Za-z0-9_-]{11}$/;
const MAX_YOUTUBE_MESSAGE_CHARS = 262_144;

let nextWidgetId = 1;

/**
 * Validates canonical 11-character YouTube video IDs while excluding playlist sentinel
 * `videoseries` (which also matches 11 ASCII letters).
 */
export function isValidYouTubeVideoId(videoId: string | null | undefined): videoId is string {
  return (
    typeof videoId === 'string' &&
    YOUTUBE_VIDEO_ID_RE.test(videoId) &&
    videoId.toLowerCase() !== 'videoseries'
  );
}

export interface YouTubeEmbedUrlOptions {
  autoplay?: boolean;
  startSeconds?: number;
  enableJsApi?: boolean;
  origin?: string | null;
}

function normalizeHttpOrigin(raw: string | null | undefined): string | null {
  if (!raw) return null;
  try {
    const parsed = new URL(raw);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
    return parsed.origin;
  } catch {
    return null;
  }
}

function ownProp(obj: Record<string, unknown>, key: string): unknown {
  return Object.hasOwn(obj, key) ? obj[key] : undefined;
}

/**
 * Builds a privacy-enhanced `youtube-nocookie.com` embed URL for a validated 11-character
 * YouTube video ID. Never loads third-party scripts into the host document; JS API control
 * works over `window.postMessage` when `enableJsApi` is true.
 */
export function buildYouTubeEmbedUrl(
  videoId: string | null | undefined,
  opts: YouTubeEmbedUrlOptions = {},
): string | null {
  if (!isValidYouTubeVideoId(videoId)) return null;
  const params = new URLSearchParams();
  params.set('rel', '0');
  params.set('playsinline', '1');
  if (opts.enableJsApi !== false) {
    params.set('enablejsapi', '1');
    const resolvedOrigin =
      opts.origin !== undefined
        ? normalizeHttpOrigin(opts.origin)
        : typeof window !== 'undefined'
          ? normalizeHttpOrigin(window.location.origin)
          : null;
    if (resolvedOrigin) {
      params.set('origin', resolvedOrigin);
    }
  }
  if (opts.autoplay) {
    params.set('autoplay', '1');
  }
  if (typeof opts.startSeconds === 'number' && Number.isFinite(opts.startSeconds)) {
    const start = Math.floor(opts.startSeconds);
    if (start > 0) {
      params.set('start', String(start));
    }
  }
  return `${YOUTUBE_EMBED_ORIGIN}/embed/${videoId}?${params.toString()}`;
}

export type YouTubeEmbedEvent =
  | { type: 'ready'; widgetId?: string | number }
  | { type: 'state'; playerState: number; widgetId?: string | number }
  | { type: 'error'; code: number; widgetId?: string | number }
  | {
      type: 'info';
      initial: boolean;
      widgetId?: string | number;
      playerState?: number;
      currentTime?: number;
      duration?: number;
      errorCode?: number;
    };

export function parseYouTubeEmbedMessage(raw: unknown): YouTubeEmbedEvent | null {
  if (typeof raw !== 'string' || raw.length === 0 || raw.length > MAX_YOUTUBE_MESSAGE_CHARS) {
    return null;
  }
  if (raw[0] !== '{') return null;

  let payload: unknown;
  try {
    payload = JSON.parse(raw);
  } catch {
    return null;
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return null;

  const rec = payload as Record<string, unknown>;
  const channel = ownProp(rec, 'channel');
  if (channel !== undefined && channel !== 'widget') {
    return null;
  }

  const rawId = ownProp(rec, 'id');
  const widgetId =
    (typeof rawId === 'number' && Number.isFinite(rawId)) ||
    (typeof rawId === 'string' && rawId.length > 0 && rawId.length <= 64)
      ? rawId
      : undefined;

  const event = ownProp(rec, 'event');
  const rawInfo = ownProp(rec, 'info');

  if (event === 'onReady') {
    return widgetId !== undefined ? { type: 'ready', widgetId } : { type: 'ready' };
  }
  if (event === 'onStateChange' && typeof rawInfo === 'number' && Number.isInteger(rawInfo)) {
    return widgetId !== undefined
      ? { type: 'state', playerState: rawInfo, widgetId }
      : { type: 'state', playerState: rawInfo };
  }
  if (
    event === 'onError' &&
    typeof rawInfo === 'number' &&
    Number.isInteger(rawInfo) &&
    rawInfo > 0
  ) {
    return widgetId !== undefined
      ? { type: 'error', code: rawInfo, widgetId }
      : { type: 'error', code: rawInfo };
  }
  if (
    (event === 'initialDelivery' || event === 'infoDelivery') &&
    rawInfo &&
    typeof rawInfo === 'object' &&
    !Array.isArray(rawInfo)
  ) {
    const info = rawInfo as Record<string, unknown>;
    const parsed: YouTubeEmbedEvent = {
      type: 'info',
      initial: event === 'initialDelivery',
      ...(widgetId !== undefined ? { widgetId } : {}),
    };
    const playerState = ownProp(info, 'playerState');
    if (typeof playerState === 'number' && Number.isInteger(playerState)) {
      parsed.playerState = playerState;
    }
    const currentTime = ownProp(info, 'currentTime');
    if (
      typeof currentTime === 'number' &&
      Number.isFinite(currentTime) &&
      currentTime >= 0
    ) {
      parsed.currentTime = currentTime;
    }
    const duration = ownProp(info, 'duration');
    if (typeof duration === 'number' && Number.isFinite(duration) && duration > 0) {
      parsed.duration = duration;
    }
    const errorCode = ownProp(info, 'error');
    if (typeof errorCode === 'number' && Number.isInteger(errorCode) && errorCode > 0) {
      parsed.errorCode = errorCode;
    }
    return parsed;
  }
  return null;
}

export function formatYouTubeEmbedError(code: number): string {
  switch (code) {
    case 2:
      return 'Invalid YouTube video ID.';
    case 5:
      return 'Your browser could not play this YouTube video.';
    case 100:
      return 'This video is unavailable or private.';
    case 101:
    case 150:
      return 'The uploader disabled embedded playback for this video.';
    case 153:
      return 'YouTube blocked embedded playback (referrer/configuration error).';
    default:
      return 'Unable to play this video in the embedded player.';
  }
}

export interface CreateYouTubeEmbedIframeOptions extends YouTubeEmbedUrlOptions {
  videoId: string;
  title: string;
  className?: string;
}

export function createYouTubeEmbedIframe(
  opts: CreateYouTubeEmbedIframeOptions,
): HTMLIFrameElement | null {
  if (typeof document === 'undefined') return null;
  const src = buildYouTubeEmbedUrl(opts.videoId, opts);
  if (!src) return null;
  const iframe = document.createElement('iframe');
  iframe.src = src;
  iframe.title = opts.title.trim() || 'YouTube video player';
  iframe.allow = YOUTUBE_EMBED_ALLOW;
  iframe.allowFullscreen = true;
  iframe.setAttribute('allowfullscreen', '');
  iframe.setAttribute('sandbox', YOUTUBE_EMBED_SANDBOX);
  iframe.referrerPolicy = YOUTUBE_EMBED_REFERRER_POLICY;
  iframe.setAttribute('referrerpolicy', YOUTUBE_EMBED_REFERRER_POLICY);
  iframe.loading = 'eager';
  if (opts.className) {
    iframe.className = opts.className;
  }
  return iframe;
}

export function postYouTubeIframeCommand(
  iframe: HTMLIFrameElement | null | undefined,
  func: string,
  args: unknown[] = [],
  widgetId?: number,
): boolean {
  const target = iframe?.contentWindow;
  if (!target) return false;
  const payload: Record<string, unknown> = {
    event: 'command',
    func,
    args,
    channel: 'widget',
  };
  if (widgetId !== undefined) {
    payload.id = widgetId;
  }
  try {
    target.postMessage(JSON.stringify(payload), YOUTUBE_EMBED_ORIGIN);
    return true;
  } catch {
    return false;
  }
}

export interface YouTubeEmbedCallbacks {
  onReady?: () => void;
  onStateChange?: (state: number) => void;
  onTimeUpdate?: (currentTime: number, duration: number) => void;
  onError?: (code: number, message: string) => void;
}

export interface YouTubeEmbedBridgeOptions {
  handshakeIntervalMs?: number;
  maxHandshakeAttempts?: number;
}

/**
 * Direct `window.postMessage` bridge for a `youtube-nocookie.com` iframe with `enablejsapi=1`.
 * Performs the `listening` handshake without loading `youtube.com/iframe_api` into the host page.
 */
export class YouTubeEmbedBridge {
  readonly #iframe: HTMLIFrameElement;
  readonly #callbacks: YouTubeEmbedCallbacks;
  readonly #widgetId: number;
  readonly #handshakeIntervalMs: number;
  readonly #maxHandshakeAttempts: number;

  #destroyed = false;
  #handshakeAcked = false;
  #ready = false;
  #handshakeTimer: ReturnType<typeof setInterval> | null = null;
  #handshakeAttempts = 0;
  #currentTime = 0;
  #duration = 0;
  #playerState: number = YOUTUBE_PLAYER_STATE.UNSTARTED;
  #pendingSeek: { seconds: number; playAfter: boolean } | null = null;
  #pendingAction: 'play' | 'pause' | null = null;

  constructor(
    iframe: HTMLIFrameElement,
    callbacks: YouTubeEmbedCallbacks = {},
    opts: YouTubeEmbedBridgeOptions = {},
  ) {
    this.#iframe = iframe;
    this.#callbacks = callbacks;
    this.#widgetId = nextWidgetId++;
    this.#handshakeIntervalMs = opts.handshakeIntervalMs ?? 250;
    this.#maxHandshakeAttempts = opts.maxHandshakeAttempts ?? 24;
  }

  get widgetId(): number {
    return this.#widgetId;
  }

  get ready(): boolean {
    return this.#ready;
  }

  get currentTime(): number {
    return this.#currentTime;
  }

  get duration(): number {
    return this.#duration;
  }

  get playerState(): number {
    return this.#playerState;
  }

  start(): void {
    if (this.#destroyed || typeof window === 'undefined') return;
    window.addEventListener('message', this.#handleMessage);
    this.#iframe.addEventListener('load', this.#handleIframeLoad);
    this.#startHandshake();
  }

  play(): void {
    if (this.#destroyed) return;
    if (!this.#ready) {
      this.#pendingAction = 'play';
      if (this.#pendingSeek) {
        this.#pendingSeek.playAfter = true;
      }
      return;
    }
    postYouTubeIframeCommand(this.#iframe, 'playVideo', [], this.#widgetId);
  }

  pause(): void {
    if (this.#destroyed) return;
    if (!this.#ready) {
      this.#pendingAction = 'pause';
      if (this.#pendingSeek) {
        this.#pendingSeek.playAfter = false;
      }
      return;
    }
    postYouTubeIframeCommand(this.#iframe, 'pauseVideo', [], this.#widgetId);
  }

  seekTo(seconds: number, playAfter = false): void {
    if (this.#destroyed || !Number.isFinite(seconds)) return;
    const clamped = Math.max(0, seconds);
    if (!this.#ready) {
      this.#pendingSeek = { seconds: clamped, playAfter };
      this.#pendingAction = playAfter ? 'play' : null;
      return;
    }
    postYouTubeIframeCommand(this.#iframe, 'seekTo', [clamped, true], this.#widgetId);
    if (playAfter) {
      postYouTubeIframeCommand(this.#iframe, 'playVideo', [], this.#widgetId);
    }
  }

  destroy(): void {
    if (this.#destroyed) return;
    this.#destroyed = true;
    this.#stopHandshake();
    if (typeof window !== 'undefined') {
      window.removeEventListener('message', this.#handleMessage);
    }
    this.#iframe.removeEventListener('load', this.#handleIframeLoad);
    this.#pendingSeek = null;
    this.#pendingAction = null;
  }

  #startHandshake(): void {
    if (this.#destroyed || this.#handshakeAcked) return;
    this.#stopHandshake();
    this.#handshakeAttempts = 0;
    this.#sendListening();
    this.#handshakeTimer = setInterval(() => {
      if (
        this.#destroyed ||
        this.#handshakeAcked ||
        this.#handshakeAttempts >= this.#maxHandshakeAttempts
      ) {
        this.#stopHandshake();
        return;
      }
      this.#sendListening();
    }, this.#handshakeIntervalMs);
  }

  #stopHandshake(): void {
    if (this.#handshakeTimer !== null) {
      clearInterval(this.#handshakeTimer);
      this.#handshakeTimer = null;
    }
  }

  #sendListening(): void {
    this.#handshakeAttempts += 1;
    const target = this.#iframe.contentWindow;
    if (!target) return;
    try {
      target.postMessage(
        JSON.stringify({
          event: 'listening',
          id: this.#widgetId,
          channel: 'widget',
        }),
        YOUTUBE_EMBED_ORIGIN,
      );
    } catch {
      // Ignore transient cross-origin window errors before navigation settles.
    }
  }

  #markReady(): void {
    if (this.#ready) return;
    this.#ready = true;
    postYouTubeIframeCommand(this.#iframe, 'addEventListener', ['onStateChange'], this.#widgetId);
    postYouTubeIframeCommand(this.#iframe, 'addEventListener', ['onError'], this.#widgetId);

    const pendingSeek = this.#pendingSeek;
    const pendingAction = this.#pendingAction;
    this.#pendingSeek = null;
    this.#pendingAction = null;

    this.#callbacks.onReady?.();
    if (this.#destroyed) return;

    if (pendingSeek) {
      this.seekTo(pendingSeek.seconds, pendingSeek.playAfter);
    }
    if (pendingAction === 'pause') {
      this.pause();
    } else if (!pendingSeek && pendingAction === 'play') {
      this.play();
    }
  }

  #handleIframeLoad = (): void => {
    if (this.#destroyed || this.#handshakeAcked) return;
    this.#startHandshake();
  };

  #handleMessage = (event: MessageEvent): void => {
    if (this.#destroyed) return;
    if (event.origin !== YOUTUBE_EMBED_ORIGIN) return;
    if (!this.#iframe.contentWindow || event.source !== this.#iframe.contentWindow) return;

    const parsed = parseYouTubeEmbedMessage(event.data);
    if (!parsed) return;
    if (parsed.widgetId !== undefined && String(parsed.widgetId) !== String(this.#widgetId)) {
      return;
    }

    if (!this.#handshakeAcked) {
      this.#handshakeAcked = true;
      this.#stopHandshake();
    }

    switch (parsed.type) {
      case 'ready':
        this.#markReady();
        break;
      case 'state':
        this.#markReady();
        if (this.#destroyed) return;
        if (parsed.playerState !== this.#playerState) {
          this.#playerState = parsed.playerState;
          this.#callbacks.onStateChange?.(parsed.playerState);
        }
        break;
      case 'error':
        this.#callbacks.onError?.(parsed.code, formatYouTubeEmbedError(parsed.code));
        break;
      case 'info': {
        this.#markReady();
        if (this.#destroyed) return;
        let timeChanged = false;
        if (parsed.duration !== undefined) {
          this.#duration = parsed.duration;
          timeChanged = true;
        }
        if (parsed.currentTime !== undefined) {
          this.#currentTime = parsed.currentTime;
          timeChanged = true;
        }
        if (timeChanged && (this.#duration > 0 || this.#currentTime > 0)) {
          this.#callbacks.onTimeUpdate?.(this.#currentTime, this.#duration);
        }
        if (this.#destroyed) return;
        if (parsed.playerState !== undefined && parsed.playerState !== this.#playerState) {
          this.#playerState = parsed.playerState;
          this.#callbacks.onStateChange?.(parsed.playerState);
        }
        if (this.#destroyed) return;
        if (parsed.errorCode !== undefined) {
          this.#callbacks.onError?.(parsed.errorCode, formatYouTubeEmbedError(parsed.errorCode));
        }
        break;
      }
    }
  };
}
