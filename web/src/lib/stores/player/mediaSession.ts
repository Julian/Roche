import { clampCastPlaybackRate } from './playbackPlan';
import type { AudioMediaCategory, AudioTrack } from './storage';

const MEDIA_SESSION_CORE_ACTIONS: readonly MediaSessionAction[] = ['play', 'pause', 'seekto'];

const MEDIA_SESSION_TRANSPORT_ACTIONS = [
  'seekbackward',
  'seekforward',
  'nexttrack',
  'previoustrack',
] as const;

const MEDIA_SESSION_ALL_ACTIONS: readonly MediaSessionAction[] = [
  ...MEDIA_SESSION_CORE_ACTIONS,
  ...MEDIA_SESSION_TRANSPORT_ACTIONS,
];

export interface MediaSessionPlayerActions {
  onPlay: () => void;
  onPause: () => void;
  onSeekBy: (deltaSeconds: number) => void;
  onSeekTo: (seconds: number) => void;
  onNextTrack: () => void;
}

export interface MediaPositionInput {
  track: AudioTrack | null;
  isCasting: boolean;
  castDuration: number;
  audioEl: HTMLAudioElement | null;
  rate: number;
}

function getMediaSession(): MediaSession | null {
  if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) {
    return null;
  }
  return navigator.mediaSession ?? null;
}

export function resolveMediaSessionPosition(
  input: MediaPositionInput,
): { duration: number; playbackRate: number; position: number } | null {
  const { track, isCasting, castDuration, audioEl, rate } = input;
  if (!track) return null;

  const duration = isCasting
    ? track.duration > 0
      ? track.duration
      : castDuration
    : track.duration;
  if (!Number.isFinite(duration) || duration <= 0) {
    return null;
  }

  const isLocalAudioReady =
    !isCasting && audioEl !== null && audioEl.readyState >= 1 && audioEl.src.endsWith(track.src);
  const rawPos = isLocalAudioReady
    ? Number.isFinite(audioEl.currentTime)
      ? audioEl.currentTime
      : track.currentTime
    : track.currentTime;
  const safePos = Number.isFinite(rawPos) ? rawPos : 0;
  const position = Math.max(0, Math.min(duration, safePos));
  const baseRate = Number.isFinite(rate) && rate > 0 ? rate : 1;
  const playbackRate = isCasting ? clampCastPlaybackRate(baseRate) : baseRate;

  return { duration, playbackRate, position };
}

export class PlayerMediaSession {
  #handlersBound = false;

  bindHandlers(actions: MediaSessionPlayerActions): void {
    const ms = getMediaSession();
    if (!ms || this.#handlersBound || typeof ms.setActionHandler !== 'function') {
      return;
    }
    const handlers: Partial<Record<MediaSessionAction, MediaSessionActionHandler>> = {
      play: () => actions.onPlay(),
      pause: () => actions.onPause(),
      seekto: (details) => {
        if (typeof details?.seekTime === 'number' && Number.isFinite(details.seekTime)) {
          actions.onSeekTo(details.seekTime);
        }
      },
    };
    for (const action of MEDIA_SESSION_CORE_ACTIONS) {
      try {
        ms.setActionHandler(action, handlers[action] ?? null);
      } catch {
        // Ignore unsupported action names on older browsers
      }
    }
    this.#handlersBound = true;
  }

  clearHandlers(): void {
    if (!this.#handlersBound) return;
    const ms = getMediaSession();
    if (ms && typeof ms.setActionHandler === 'function') {
      for (const action of MEDIA_SESSION_ALL_ACTIONS) {
        try {
          ms.setActionHandler(action, null);
        } catch {
          // Ignore unsupported action names
        }
      }
    }
    this.#handlersBound = false;
  }

  syncTransportHandlers(
    hasTrack: boolean,
    category: AudioMediaCategory,
    hasNextQueued: boolean,
    actions: MediaSessionPlayerActions,
  ): void {
    if (!this.#handlersBound && !hasTrack) return;
    const ms = getMediaSession();
    if (!ms || typeof ms.setActionHandler !== 'function') return;

    const handlers: Record<
      (typeof MEDIA_SESSION_TRANSPORT_ACTIONS)[number],
      MediaSessionActionHandler | null
    > = !hasTrack
      ? {
          seekbackward: null,
          seekforward: null,
          nexttrack: null,
          previoustrack: null,
        }
      : category === 'music'
        ? {
            seekbackward: null,
            seekforward: null,
            nexttrack: hasNextQueued ? () => actions.onNextTrack() : null,
            previoustrack: () => actions.onSeekTo(0),
          }
        : {
            seekbackward: (details) => {
              const offset =
                typeof details?.seekOffset === 'number' &&
                Number.isFinite(details.seekOffset) &&
                details.seekOffset > 0
                  ? details.seekOffset
                  : 15;
              actions.onSeekBy(-offset);
            },
            seekforward: (details) => {
              const offset =
                typeof details?.seekOffset === 'number' &&
                Number.isFinite(details.seekOffset) &&
                details.seekOffset > 0
                  ? details.seekOffset
                  : 30;
              actions.onSeekBy(offset);
            },
            nexttrack: () => actions.onSeekBy(30),
            previoustrack: () => actions.onSeekBy(-15),
          };

    for (const action of MEDIA_SESSION_TRANSPORT_ACTIONS) {
      try {
        ms.setActionHandler(action, handlers[action]);
      } catch {
        // Ignore unsupported action names on older browsers
      }
    }
  }

  syncPlaybackState(hasTrack: boolean, isPlaying: boolean): void {
    const ms = getMediaSession();
    if (!ms) return;
    ms.playbackState = !hasTrack ? 'none' : isPlaying ? 'playing' : 'paused';
  }

  syncPositionState(input: MediaPositionInput): void {
    const ms = getMediaSession();
    if (!ms || typeof ms.setPositionState !== 'function') return;
    const state = resolveMediaSessionPosition(input);
    if (!state) {
      try {
        ms.setPositionState();
      } catch {
        // Ignore unsupported reset call
      }
      return;
    }
    try {
      ms.setPositionState(state);
    } catch {
      // Ignore RangeError/TypeError on quirky browser implementations
    }
  }

  syncMetadata(opts: {
    track: AudioTrack | null;
    isPlaying: boolean;
    hasNextQueued: boolean;
    positionInput: MediaPositionInput;
    actions: MediaSessionPlayerActions;
  }): void {
    const ms = getMediaSession();
    if (!ms) return;
    if (!opts.track) {
      ms.metadata = null;
      ms.playbackState = 'none';
      this.syncPositionState(opts.positionInput);
      this.clearHandlers();
      return;
    }
    this.bindHandlers(opts.actions);
    this.syncTransportHandlers(true, opts.track.mediaCategory, opts.hasNextQueued, opts.actions);
    if (typeof MediaMetadata === 'function') {
      const artwork: MediaImage[] = [];
      if (opts.track.artworkUrl) {
        artwork.push({ src: opts.track.artworkUrl });
      }
      if (
        opts.track.artworkFallbackUrl &&
        opts.track.artworkFallbackUrl !== opts.track.artworkUrl
      ) {
        artwork.push({ src: opts.track.artworkFallbackUrl });
      }
      ms.metadata = new MediaMetadata({
        title: opts.track.title,
        artist: opts.track.feed.trim() || 'Roche',
        artwork,
      });
    }
    this.syncPlaybackState(true, opts.isPlaying);
    this.syncPositionState(opts.positionInput);
  }
}
