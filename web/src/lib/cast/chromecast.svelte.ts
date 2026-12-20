import { READER_AUTO_READ_THRESHOLD } from '../api/types';
import { toast } from '../stores/toast.svelte';
import {
  inferAudioMimeType,
  type CastContext,
  type CastRemotePlayer,
  type CastRemotePlayerController,
  type CastSession,
  type CastWindow,
} from './types';

export const CAST_SDK_URL =
  'https://www.gstatic.com/cv/js/sender/v1/cast_sender.js?loadCastFramework=1';
const DEFAULT_MEDIA_RECEIVER_ID = 'CC1AD845';
const CAST_MEDIA_NAMESPACE = 'urn:x-cast:com.google.cast.media';
const SDK_LOAD_TIMEOUT_MS = 10_000;

export interface ChromecastHooks {
  onConnected?: (deviceName: string) => void;
  onDisconnected?: (lastTime: number) => void;
  onTimeUpdate?: (currentTime: number, duration: number) => void;
  onPlayStateChange?: (isPlaying: boolean) => void;
  onMediaEnded?: () => void;
}

class ChromecastStore {
  isConnected = $state(false);
  isConnecting = $state(false);
  deviceName = $state<string | null>(null);
  isPaused = $state(true);
  currentTime = $state(0);
  duration = $state(0);
  playerState = $state<string>('IDLE');
  sdkLoaded = $state(false);

  #loadPromise: Promise<boolean> | null = null;
  #context: CastContext | null = null;
  #remotePlayer: CastRemotePlayer | null = null;
  #remoteController: CastRemotePlayerController | null = null;
  #hooks: ChromecastHooks = {};
  #lastKnownTime = 0;
  #endedSentForLoadId = 0;
  #currentLoadId = 0;
  #isLoadingMedia = false;
  #lastNotifiedPlaying: boolean | null = null;
  #requestSeq = 1;

  get isSupportedEnvironment(): boolean {
    if (typeof window === 'undefined') return false;
    return 'chrome' in window && Boolean(window.isSecureContext);
  }

  setHooks(hooks: ChromecastHooks): void {
    this.#hooks = hooks;
  }

  async requestCast(): Promise<boolean> {
    if (this.isConnecting) return false;
    if (!this.isSupportedEnvironment) {
      toast.show('Chromecast requires Chrome/Edge over HTTPS or localhost.', { isError: true });
      return false;
    }

    this.isConnecting = true;
    try {
      const available = await this.#ensureSdkLoaded();
      if (!available || !this.#context) {
        toast.show('Chromecast is unavailable in this browser.', { isError: true });
        return false;
      }

      const errCode = await this.#context.requestSession();
      if (errCode && errCode !== 'cancel') {
        toast.show(`Could not start Cast session (${errCode}).`, { isError: true });
        return false;
      }
      return this.isConnected || !errCode;
    } catch (err) {
      if (err !== 'cancel') {
        const msg =
          typeof err === 'string'
            ? err
            : err instanceof Error && err.message
              ? err.message
              : 'Could not connect to Chromecast.';
        if (!/cancel/i.test(msg)) {
          toast.show(msg, { isError: true });
        }
      }
      return false;
    } finally {
      this.isConnecting = false;
    }
  }

  async loadMedia(opts: {
    audioUrl: string;
    title: string;
    subtitle?: string;
    artworkUrl?: string | null;
    currentTime?: number;
    playbackRate?: number;
  }): Promise<boolean> {
    const win = typeof window !== 'undefined' ? (window as CastWindow) : null;
    const chromeCast = win?.chrome?.cast;
    const session = this.#getSession();
    if (!chromeCast || !session) {
      return false;
    }

    const mimeType = inferAudioMimeType(opts.audioUrl);
    const mediaInfo = new chromeCast.media.MediaInfo(opts.audioUrl, mimeType);
    const metadata = new chromeCast.media.GenericMediaMetadata();
    metadata.title = opts.title;
    if (opts.subtitle) {
      metadata.subtitle = opts.subtitle;
    }
    if (opts.artworkUrl) {
      metadata.images = [new chromeCast.Image(opts.artworkUrl)];
    }
    mediaInfo.metadata = metadata;

    const startSec =
      typeof opts.currentTime === 'number' && Number.isFinite(opts.currentTime) && opts.currentTime > 0
        ? opts.currentTime
        : 0;
    const rate =
      typeof opts.playbackRate === 'number' && Number.isFinite(opts.playbackRate)
        ? Math.max(0.5, Math.min(2, opts.playbackRate))
        : 1;

    const request = new chromeCast.media.LoadRequest(mediaInfo);
    request.autoplay = true;
    request.currentTime = startSec;
    request.playbackRate = rate;

    const loadId = ++this.#currentLoadId;
    this.#endedSentForLoadId = 0;
    this.#isLoadingMedia = true;
    this.duration = 0;
    this.currentTime = startSec;
    this.#lastKnownTime = startSec;
    this.playerState = 'IDLE';
    this.#lastNotifiedPlaying = null;

    try {
      const errCode = await session.loadMedia(request);
      if (this.#currentLoadId !== loadId) {
        return false;
      }
      if (errCode) {
        this.isPaused = true;
        this.playerState = 'IDLE';
        this.#lastNotifiedPlaying = false;
        toast.show(`Chromecast failed to load audio (${errCode}).`, { isError: true });
        return false;
      }
      this.currentTime = startSec;
      this.#lastKnownTime = startSec;
      this.isPaused = false;
      this.playerState = 'PLAYING';
      this.#lastNotifiedPlaying = true;
      return true;
    } catch (err) {
      if (this.#currentLoadId === loadId) {
        this.isPaused = true;
        this.playerState = 'IDLE';
        this.#lastNotifiedPlaying = false;
      }
      const msg =
        err instanceof Error && err.message
          ? err.message
          : 'Chromecast failed to load audio stream.';
      toast.show(msg, { isError: true });
      return false;
    } finally {
      if (this.#currentLoadId === loadId) {
        this.#isLoadingMedia = false;
      }
    }
  }

  togglePlayPause(): void {
    if (!this.isConnected || !this.#remoteController) return;
    this.#remoteController.playOrPause();
  }

  seekTo(seconds: number): void {
    if (!this.isConnected || !this.#remotePlayer || !this.#remoteController) return;
    if (!Number.isFinite(seconds)) return;
    const maxDur = this.duration > 0 ? this.duration : Math.max(0, seconds);
    const clamped = Math.max(0, Math.min(maxDur, seconds));
    this.#remotePlayer.currentTime = clamped;
    this.currentTime = clamped;
    this.#lastKnownTime = clamped;
    this.#remoteController.seek();
  }

  seekBy(deltaSeconds: number): void {
    if (!this.isConnected) return;
    this.seekTo(this.currentTime + deltaSeconds);
  }

  setPlaybackRate(rate: number): void {
    if (!this.isConnected) return;
    const clamped = Math.max(0.5, Math.min(2, rate));
    const session = this.#getSession();
    const media = session?.getMediaSession();
    if (!session || !media) return;

    if (typeof media.setPlaybackRate === 'function') {
      media.setPlaybackRate(clamped);
      return;
    }

    const requestId = this.#requestSeq++;
    void session
      .sendMessage(CAST_MEDIA_NAMESPACE, {
        type: 'SET_PLAYBACK_RATE',
        mediaSessionId: media.mediaSessionId,
        playbackRate: clamped,
        requestId,
      })
      .catch(() => {
        // Ignore if receiver does not acknowledge custom playback rate message
      });
  }

  stopMedia(): void {
    if (!this.isConnected || !this.#remoteController) return;
    try {
      this.#remoteController.stop();
    } catch {
      // Ignore stop errors on closing session
    }
  }

  disconnect(stopCasting = true): void {
    const wasConnected = this.isConnected;
    const lastTime = this.#lastKnownTime;
    if (!this.#context) {
      this.#clearSessionState();
      if (wasConnected) {
        this.#hooks.onDisconnected?.(lastTime);
      }
      return;
    }
    try {
      this.#context.endCurrentSession(stopCasting);
    } catch {
      this.#clearSessionState();
      if (wasConnected) {
        this.#hooks.onDisconnected?.(lastTime);
      }
    }
  }

  /** @internal Test helper to reset singleton state between unit tests. */
  _resetForTest(): void {
    this.#clearSessionState();
    this.sdkLoaded = false;
    this.#loadPromise = null;
    this.#context = null;
    this.#remotePlayer = null;
    this.#remoteController = null;
    this.#lastKnownTime = 0;
    this.#endedSentForLoadId = 0;
    this.#currentLoadId = 0;
    this.#isLoadingMedia = false;
    this.#lastNotifiedPlaying = null;
  }

  #clearSessionState(): void {
    this.isConnected = false;
    this.isConnecting = false;
    this.deviceName = null;
    this.isPaused = true;
    this.playerState = 'IDLE';
    this.#isLoadingMedia = false;
    this.#lastNotifiedPlaying = null;
  }

  #notifyPlayState(isPlaying: boolean): void {
    this.isPaused = !isPlaying;
    if (this.#lastNotifiedPlaying === isPlaying) return;
    this.#lastNotifiedPlaying = isPlaying;
    this.#hooks.onPlayStateChange?.(isPlaying);
  }

  #getSession(): CastSession | null {
    return this.#context?.getCurrentSession() ?? null;
  }

  #ensureSdkLoaded(): Promise<boolean> {
    if (this.sdkLoaded && this.#context) {
      return Promise.resolve(true);
    }
    if (this.#loadPromise) {
      return this.#loadPromise;
    }

    this.#loadPromise = new Promise<boolean>((resolve) => {
      if (typeof window === 'undefined' || typeof document === 'undefined') {
        this.#loadPromise = null;
        resolve(false);
        return;
      }

      const win = window as CastWindow;
      if (win.cast?.framework?.CastContext && win.chrome?.cast) {
        const ok = this.#initializeFramework(win);
        if (!ok) {
          this.#loadPromise = null;
        }
        resolve(ok);
        return;
      }

      let settled = false;
      let injectedScript: HTMLScriptElement | null = null;
      const finish = (ok: boolean) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeoutId);
        if (!ok) {
          this.#loadPromise = null;
          injectedScript?.remove();
          injectedScript = null;
        }
        resolve(ok);
      };

      const timeoutId = setTimeout(() => {
        finish(false);
      }, SDK_LOAD_TIMEOUT_MS);

      win.__onGCastApiAvailable = (isAvailable: boolean) => {
        if (!isAvailable) {
          finish(false);
          return;
        }
        finish(this.#initializeFramework(win));
      };

      const existingScript = document.querySelector<HTMLScriptElement>(
        `script[src="${CAST_SDK_URL}"]`,
      );
      if (existingScript) {
        injectedScript = existingScript;
        existingScript.onerror = () => finish(false);
      } else {
        const script = document.createElement('script');
        script.src = CAST_SDK_URL;
        script.async = true;
        script.onerror = () => finish(false);
        injectedScript = script;
        document.head.appendChild(script);
      }
    });

    return this.#loadPromise;
  }

  #initializeFramework(win: CastWindow): boolean {
    const fw = win.cast?.framework;
    const chromeCast = win.chrome?.cast;
    if (!fw || !chromeCast) return false;

    try {
      const context = fw.CastContext.getInstance();
      const receiverAppId =
        chromeCast.media?.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID || DEFAULT_MEDIA_RECEIVER_ID;
      context.setOptions({
        receiverApplicationId: receiverAppId,
        autoJoinPolicy: chromeCast.AutoJoinPolicy.ORIGIN_SCOPED,
      });

      const remotePlayer = new fw.RemotePlayer();
      const remoteController = new fw.RemotePlayerController(remotePlayer);

      this.#context = context;
      this.#remotePlayer = remotePlayer;
      this.#remoteController = remoteController;
      this.sdkLoaded = true;

      context.addEventListener(fw.CastContextEventType.SESSION_STATE_CHANGED, (event) => {
        const state = event.sessionState;
        if (
          state === fw.SessionState.SESSION_STARTED ||
          state === fw.SessionState.SESSION_RESUMED
        ) {
          const session = event.session ?? context.getCurrentSession();
          const friendlyName = session?.getCastDevice()?.friendlyName || 'Chromecast';
          this.isConnected = true;
          this.isConnecting = false;
          this.deviceName = friendlyName;
          this.#lastNotifiedPlaying = null;
          this.#hooks.onConnected?.(friendlyName);
        } else if (state === fw.SessionState.SESSION_ENDED) {
          const wasConnected = this.isConnected;
          const lastTime = this.#lastKnownTime;
          this.#clearSessionState();
          if (wasConnected) {
            this.#hooks.onDisconnected?.(lastTime);
          }
        } else if (state === fw.SessionState.SESSION_START_FAILED) {
          this.isConnecting = false;
        }
      });

      const evt = fw.RemotePlayerEventType;
      remoteController.addEventListener(evt.CURRENT_TIME_CHANGED, () => {
        if (!this.isConnected || !this.#remotePlayer || this.#isLoadingMedia) return;
        const ct = Number(this.#remotePlayer.currentTime) || 0;
        const dur = Number(this.#remotePlayer.duration) || this.duration;
        if (ct === 0 && this.playerState === 'IDLE') {
          return;
        }
        this.currentTime = ct;
        if (ct > 0) this.#lastKnownTime = ct;
        if (dur > 0) this.duration = dur;
        this.#hooks.onTimeUpdate?.(ct, dur);
      });

      remoteController.addEventListener(evt.DURATION_CHANGED, () => {
        if (!this.isConnected || !this.#remotePlayer || this.#isLoadingMedia) return;
        const dur = Number(this.#remotePlayer.duration) || 0;
        if (dur > 0) {
          this.duration = dur;
          this.#hooks.onTimeUpdate?.(this.currentTime, dur);
        }
      });

      remoteController.addEventListener(evt.IS_PAUSED_CHANGED, () => {
        if (!this.isConnected || !this.#remotePlayer || this.#isLoadingMedia) return;
        if (this.playerState === 'IDLE') return;
        const isPlaying = !this.#remotePlayer.isPaused;
        this.#notifyPlayState(isPlaying);
      });

      remoteController.addEventListener(evt.PLAYER_STATE_CHANGED, () => {
        if (!this.isConnected || !this.#remotePlayer || this.#isLoadingMedia) return;
        const state = this.#remotePlayer.playerState || 'IDLE';
        const prevState = this.playerState;
        this.playerState = state;

        if (state === 'IDLE' && prevState !== 'IDLE') {
          const media = this.#getSession()?.getMediaSession();
          const idleReason = media?.idleReason;
          const reachedEnd =
            idleReason === 'FINISHED' ||
            (this.duration > 0 &&
              this.#lastKnownTime / this.duration >= READER_AUTO_READ_THRESHOLD);
          if (
            reachedEnd &&
            this.#currentLoadId > 0 &&
            this.#endedSentForLoadId !== this.#currentLoadId
          ) {
            this.#endedSentForLoadId = this.#currentLoadId;
            this.isPaused = true;
            this.#lastNotifiedPlaying = false;
            this.#hooks.onMediaEnded?.();
            return;
          }
          this.#notifyPlayState(false);
          return;
        }

        const isPlaying = state === 'PLAYING' || state === 'BUFFERING';
        this.#notifyPlayState(isPlaying);
      });

      return true;
    } catch {
      return false;
    }
  }
}

export const chromecast = new ChromecastStore();
