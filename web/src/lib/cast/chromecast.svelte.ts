import { READER_AUTO_READ_THRESHOLD } from '../api/types';
import { toast } from '../stores/toast.svelte';
import { safeHttpHref } from '../utils/urlSecurity';
import { inferAudioMimeType, type CastMediaCustomData } from './types';

export const CAST_SDK_URL =
  'https://www.gstatic.com/cv/js/sender/v1/cast_sender.js?loadCastFramework=1';
const DEFAULT_MEDIA_RECEIVER_ID = 'CC1AD845';
const CAST_MEDIA_NAMESPACE = 'urn:x-cast:com.google.cast.media';
const SDK_LOAD_TIMEOUT_MS = 10_000;

export interface CastRemoteMedia {
  contentId: string | null;
  mediaId: string | null;
  title: string;
  subtitle: string | null;
  artworkUrl: string | null;
  currentTime: number;
  duration: number;
  playerState: string;
  isPaused: boolean;
  /** True when the active Cast media was not loaded by this browser tab (external app or another device). */
  isExternal: boolean;
}

export interface ChromecastHooks {
  onConnected?: (deviceName: string, existingMedia: CastRemoteMedia | null) => void;
  onDisconnected?: (lastTime: number, wasExternal?: boolean) => void;
  onTimeUpdate?: (currentTime: number, duration: number) => void;
  onPlayStateChange?: (isPlaying: boolean) => void;
  onMediaEnded?: () => void;
  onRemoteMediaChanged?: (media: CastRemoteMedia | null) => void;
}

class ChromecastStore {
  isConnected = $state(false);
  isConnecting = $state(false);
  deviceName = $state<string | null>(null);
  isPaused = $state(true);
  currentTime = $state(0);
  duration = $state(0);
  playerState = $state<string>('IDLE');
  remoteMedia = $state<CastRemoteMedia | null>(null);

  hasActiveRemoteMedia = $derived(
    this.isConnected && this.remoteMedia !== null && this.remoteMedia.playerState !== 'IDLE',
  );

  #sdkLoaded = false;
  #loadPromise: Promise<boolean> | null = null;
  #context: cast.framework.CastContext | null = null;
  #remotePlayer: cast.framework.RemotePlayer | null = null;
  #remoteController: cast.framework.RemotePlayerController | null = null;
  #hooks: ChromecastHooks = {};
  #lastKnownTime = 0;
  #endedSentForLoadId = 0;
  #currentLoadId = 0;
  #isLoadingMedia = false;
  #lastNotifiedPlaying: boolean | null = null;
  #requestSeq = 1;
  #loadedByThisClientMediaId: string | null = null;
  #loadedByThisClientContentId: string | null = null;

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
    itemId?: string | null;
    audioUrl: string;
    title: string;
    subtitle?: string;
    artworkUrl?: string | null;
    currentTime?: number;
    playbackRate?: number;
    autoplay?: boolean;
  }): Promise<boolean> {
    const win = typeof window !== 'undefined' ? window : null;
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
    const customData: CastMediaCustomData = {
      remoteAudioUrl: opts.audioUrl,
    };
    if (opts.itemId) {
      customData.mediaId = opts.itemId;
    }
    if (opts.artworkUrl) {
      customData.publicArtworkUrl = opts.artworkUrl;
    }
    mediaInfo.customData = customData;

    const startSec =
      typeof opts.currentTime === 'number' &&
      Number.isFinite(opts.currentTime) &&
      opts.currentTime > 0
        ? opts.currentTime
        : 0;
    const rate =
      typeof opts.playbackRate === 'number' && Number.isFinite(opts.playbackRate)
        ? Math.max(0.5, Math.min(2, opts.playbackRate))
        : 1;
    const autoplay = opts.autoplay ?? true;

    const request = new chromeCast.media.LoadRequest(mediaInfo);
    request.autoplay = autoplay;
    request.currentTime = startSec;
    request.playbackRate = rate;

    const prevLoadedMediaId = this.#loadedByThisClientMediaId;
    const prevLoadedContentId = this.#loadedByThisClientContentId;
    const loadId = ++this.#currentLoadId;
    this.#endedSentForLoadId = 0;
    this.#isLoadingMedia = true;
    this.#loadedByThisClientMediaId = opts.itemId ?? null;
    this.#loadedByThisClientContentId = opts.audioUrl;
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
        this.#loadedByThisClientMediaId = prevLoadedMediaId;
        this.#loadedByThisClientContentId = prevLoadedContentId;
        this.isPaused = true;
        this.playerState = 'IDLE';
        this.#lastNotifiedPlaying = false;
        this.#syncRemoteMediaFromSession(session);
        toast.show(`Chromecast failed to load audio (${errCode}).`, { isError: true });
        return false;
      }
      this.currentTime = startSec;
      this.#lastKnownTime = startSec;
      this.isPaused = !autoplay;
      this.playerState = autoplay ? 'PLAYING' : 'PAUSED';
      this.#lastNotifiedPlaying = autoplay;
      this.remoteMedia = {
        contentId: opts.audioUrl,
        mediaId: opts.itemId ?? null,
        title: opts.title,
        subtitle: opts.subtitle ?? null,
        artworkUrl: safeHttpHref(opts.artworkUrl),
        currentTime: startSec,
        duration: this.duration,
        playerState: this.playerState,
        isPaused: !autoplay,
        isExternal: false,
      };
      this.#hooks.onRemoteMediaChanged?.(this.remoteMedia);
      return true;
    } catch (err) {
      if (this.#currentLoadId === loadId) {
        this.#loadedByThisClientMediaId = prevLoadedMediaId;
        this.#loadedByThisClientContentId = prevLoadedContentId;
        this.isPaused = true;
        this.playerState = 'IDLE';
        this.#lastNotifiedPlaying = false;
        this.#syncRemoteMediaFromSession(session);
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

  /**
   * Claims ownership of the currently active Cast remote media when this tab matches and joins
   * an episode already playing on Chromecast (e.g. after a tab reload or started from Android).
   */
  claimRemoteMedia(mediaId: string | null, contentId: string | null): void {
    this.#loadedByThisClientMediaId = mediaId ?? null;
    this.#loadedByThisClientContentId = contentId ?? null;
    if (this.#currentLoadId === 0) {
      this.#currentLoadId = 1;
      this.#endedSentForLoadId = 0;
    }
    if (this.remoteMedia) {
      this.remoteMedia = { ...this.remoteMedia, isExternal: false };
      this.#hooks.onRemoteMediaChanged?.(this.remoteMedia);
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

  seekBy(deltaSeconds: number): void {
    const maxDur = this.duration > 0 ? this.duration : Infinity;
    const next = Math.max(0, Math.min(maxDur, this.currentTime + deltaSeconds));
    this.seekTo(next);
  }

  stopMedia(): void {
    if (!this.isConnected || !this.#remoteController) return;
    try {
      this.#remoteController.stop();
    } catch {
      // Ignore stop errors on closing session
    }
  }

  stopAndDisconnect(): void {
    this.stopMedia();
    this.disconnect(true);
  }

  disconnect(stopCasting = true): void {
    const wasConnected = this.isConnected;
    const lastTime = this.#lastKnownTime;
    const wasExternal = Boolean(this.remoteMedia?.isExternal);
    const context = this.#context;
    // Clear local session state BEFORE invoking `endCurrentSession` so both synchronous and
    // asynchronous `SESSION_ENDED` callbacks observe `this.isConnected === false` (never
    // double-firing `onDisconnected`), while callers like "Play in browser" immediately see
    // `isConnected === false` and preserve user-gesture autoplay.
    this.#clearSessionState();
    if (context) {
      try {
        context.endCurrentSession(stopCasting);
      } catch {
        // Already cleaned up local state above.
      }
    }
    if (wasConnected) {
      this.#hooks.onDisconnected?.(lastTime, wasExternal);
    }
  }

  /** @internal Test helper to reset singleton state between unit tests. */
  _resetForTest(): void {
    this.#clearSessionState();
    this.#sdkLoaded = false;
    this.#loadPromise = null;
    this.#context = null;
    this.#remotePlayer = null;
    this.#remoteController = null;
    this.#lastKnownTime = 0;
    this.#endedSentForLoadId = 0;
    this.#currentLoadId = 0;
    this.#isLoadingMedia = false;
    this.#lastNotifiedPlaying = null;
    this.#loadedByThisClientMediaId = null;
    this.#loadedByThisClientContentId = null;
  }

  #clearSessionState(): void {
    this.isConnected = false;
    this.isConnecting = false;
    this.deviceName = null;
    this.isPaused = true;
    this.playerState = 'IDLE';
    this.remoteMedia = null;
    this.#isLoadingMedia = false;
    this.#lastNotifiedPlaying = null;
    this.#currentLoadId = 0;
    this.#endedSentForLoadId = 0;
    this.#loadedByThisClientMediaId = null;
    this.#loadedByThisClientContentId = null;
    this.#hooks.onRemoteMediaChanged?.(null);
  }

  #readRemoteMedia(session: cast.framework.CastSession | null): CastRemoteMedia | null {
    const mediaSession = session?.getMediaSession() ?? null;
    const sessionMedia = mediaSession?.media ?? null;
    const playerMedia = this.#remotePlayer?.mediaInfo ?? null;
    const playerState: string =
      mediaSession?.playerState ??
      (this.#remotePlayer?.isMediaLoaded ? (this.#remotePlayer.playerState ?? 'IDLE') : 'IDLE');

    const meta = (sessionMedia?.metadata ?? playerMedia?.metadata ?? null) as {
      title?: string;
      subtitle?: string;
      artist?: string;
      albumName?: string;
      images?: chrome.cast.Image[];
    } | null;
    const hasMediaDescriptor = Boolean(
      sessionMedia?.contentId || meta?.title || playerMedia?.contentId || this.#remotePlayer?.title,
    );
    if (!hasMediaDescriptor || playerState === 'IDLE') {
      return null;
    }

    const contentId = sessionMedia?.contentId ?? playerMedia?.contentId ?? null;
    const customData = (sessionMedia?.customData ??
      mediaSession?.customData ??
      playerMedia?.customData ??
      null) as CastMediaCustomData | null;
    const mediaId =
      typeof customData?.mediaId === 'string' && customData.mediaId.trim().length > 0
        ? customData.mediaId.trim()
        : null;
    const rawTitle = meta?.title ?? this.#remotePlayer?.title ?? '';
    const title = rawTitle.trim() || 'Playing on Chromecast';
    const rawSubtitle = meta?.subtitle ?? meta?.artist ?? meta?.albumName ?? '';
    const subtitle = rawSubtitle.trim() || null;
    const rawArtwork =
      meta?.images?.[0]?.url ??
      (typeof customData?.publicArtworkUrl === 'string' ? customData.publicArtworkUrl : null);
    const artworkUrl = safeHttpHref(rawArtwork);
    const estTime =
      typeof mediaSession?.getEstimatedTime === 'function'
        ? Number(mediaSession.getEstimatedTime())
        : Number(mediaSession?.currentTime ?? this.#remotePlayer?.currentTime ?? this.currentTime);
    const currentTime = Number.isFinite(estTime) && estTime >= 0 ? estTime : 0;
    const rawDur = Number(
      sessionMedia?.duration ??
        playerMedia?.duration ??
        this.#remotePlayer?.duration ??
        this.duration,
    );
    const duration = Number.isFinite(rawDur) && rawDur > 0 ? rawDur : 0;
    const hasExplicitPlayerState =
      playerState === 'PLAYING' || playerState === 'BUFFERING' || playerState === 'PAUSED';
    const isPaused = hasExplicitPlayerState
      ? playerState === 'PAUSED'
      : (this.#remotePlayer?.isPaused ?? false);
    const matchesThisClient =
      (mediaId !== null && mediaId === this.#loadedByThisClientMediaId) ||
      (contentId !== null && contentId === this.#loadedByThisClientContentId);

    return {
      contentId,
      mediaId,
      title,
      subtitle,
      artworkUrl,
      currentTime,
      duration,
      playerState,
      isPaused,
      isExternal: !matchesThisClient,
    };
  }

  #syncRemoteMediaFromSession(
    session: cast.framework.CastSession | null = this.#getSession(),
  ): CastRemoteMedia | null {
    const next = this.#readRemoteMedia(session);
    if (next?.isExternal) {
      // External media took over this Cast session — clear prior client load ownership so its
      // finish cannot trigger auto-finish on an unrelated local episode.
      this.#currentLoadId = 0;
      this.#endedSentForLoadId = 0;
      this.#loadedByThisClientMediaId = null;
      this.#loadedByThisClientContentId = null;
    }
    this.remoteMedia = next;
    if (next) {
      this.playerState = next.playerState;
      this.isPaused = next.isPaused;
      if (next.currentTime > 0) {
        this.currentTime = next.currentTime;
        this.#lastKnownTime = next.currentTime;
      }
      if (next.duration > 0) {
        this.duration = next.duration;
      }
    }
    this.#hooks.onRemoteMediaChanged?.(next);
    return next;
  }

  #notifyPlayState(isPlaying: boolean): void {
    this.isPaused = !isPlaying;
    if (this.#lastNotifiedPlaying === isPlaying) return;
    this.#lastNotifiedPlaying = isPlaying;
    this.#hooks.onPlayStateChange?.(isPlaying);
  }

  #getSession(): cast.framework.CastSession | null {
    return this.#context?.getCurrentSession() ?? null;
  }

  #ensureSdkLoaded(): Promise<boolean> {
    if (this.#sdkLoaded && this.#context) {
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

      const win = window;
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
        existingScript.addEventListener('error', () => finish(false), { once: true });
      } else {
        const script = document.createElement('script');
        script.src = CAST_SDK_URL;
        script.async = true;
        script.addEventListener('error', () => finish(false), { once: true });
        injectedScript = script;
        document.head.appendChild(script);
      }
    });

    return this.#loadPromise;
  }

  #initializeFramework(win: Window): boolean {
    const fw = win.cast?.framework;
    const chromeCast = win.chrome?.cast;
    if (!fw || !chromeCast) return false;

    try {
      const context = fw.CastContext.getInstance();
      const receiverAppId =
        chromeCast.media?.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID ||
        chromeCast.media?.DEFAULT_MEDIA_RECEIVER_APP_ID ||
        DEFAULT_MEDIA_RECEIVER_ID;
      context.setOptions({
        receiverApplicationId: receiverAppId,
        autoJoinPolicy: chromeCast.AutoJoinPolicy.ORIGIN_SCOPED,
      });

      const remotePlayer = new fw.RemotePlayer();
      const remoteController = new fw.RemotePlayerController(remotePlayer);

      this.#context = context;
      this.#remotePlayer = remotePlayer;
      this.#remoteController = remoteController;
      this.#sdkLoaded = true;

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
          const existingMedia = this.#syncRemoteMediaFromSession(session);
          this.#hooks.onConnected?.(friendlyName, existingMedia);
        } else if (state === fw.SessionState.SESSION_ENDED) {
          const wasConnected = this.isConnected;
          const lastTime = this.#lastKnownTime;
          const wasExternal = Boolean(this.remoteMedia?.isExternal);
          this.#clearSessionState();
          if (wasConnected) {
            this.#hooks.onDisconnected?.(lastTime, wasExternal);
          }
        } else if (state === fw.SessionState.SESSION_START_FAILED) {
          this.isConnecting = false;
        }
      });

      const evt = fw.RemotePlayerEventType;
      const syncMediaDescriptor = () => {
        if (!this.isConnected || this.#isLoadingMedia) return;
        this.#syncRemoteMediaFromSession();
      };
      remoteController.addEventListener(evt.IS_MEDIA_LOADED_CHANGED, syncMediaDescriptor);
      if (evt.MEDIA_INFO_CHANGED) {
        remoteController.addEventListener(evt.MEDIA_INFO_CHANGED, syncMediaDescriptor);
      }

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
        if (this.remoteMedia) {
          this.remoteMedia = {
            ...this.remoteMedia,
            currentTime: ct,
            duration: dur > 0 ? dur : this.remoteMedia.duration,
          };
        }
        this.#hooks.onTimeUpdate?.(ct, dur);
      });

      remoteController.addEventListener(evt.DURATION_CHANGED, () => {
        if (!this.isConnected || !this.#remotePlayer || this.#isLoadingMedia) return;
        const dur = Number(this.#remotePlayer.duration) || 0;
        if (dur > 0) {
          this.duration = dur;
          if (this.remoteMedia) {
            this.remoteMedia = { ...this.remoteMedia, duration: dur };
          }
          this.#hooks.onTimeUpdate?.(this.currentTime, dur);
        }
      });

      remoteController.addEventListener(evt.IS_PAUSED_CHANGED, () => {
        if (!this.isConnected || !this.#remotePlayer || this.#isLoadingMedia) return;
        if (this.playerState === 'IDLE') return;
        const isPlaying = !this.#remotePlayer.isPaused;
        if (this.remoteMedia) {
          this.remoteMedia = { ...this.remoteMedia, isPaused: !isPlaying };
        }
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
          const wasExternal = Boolean(this.remoteMedia?.isExternal);
          const reachedEnd =
            idleReason === 'FINISHED' ||
            (this.duration > 0 &&
              this.#lastKnownTime / this.duration >= READER_AUTO_READ_THRESHOLD);
          this.remoteMedia = null;
          this.#hooks.onRemoteMediaChanged?.(null);
          if (wasExternal) {
            this.isPaused = true;
            this.#lastNotifiedPlaying = false;
            return;
          }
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

        this.#syncRemoteMediaFromSession();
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
