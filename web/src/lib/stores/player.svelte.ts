import { sendProgressBeacon } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { Item } from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { clampExcerpt, safeHttpHref } from '../utils/format';
import {
  clampPlaybackSpeed,
  clampTrimSeconds,
  formatSpeedDisplay,
  formatTrimClock,
  isInsideSkipEndingZone,
  resolveSkipIntroTarget,
  shouldTriggerSkipEnding,
} from '../utils/playbackTrim';
import { audioQueue } from './audioQueue.svelte';
import { feedPrefs } from './feedPrefs.svelte';
import { toast } from './toast.svelte';

const STORAGE_KEY = 'roche_active_audio_v1';
const GLOBAL_RATE_KEY = 'roche_audio_default_rate_v1';
const MEDIA_SESSION_CORE_ACTIONS: readonly MediaSessionAction[] = [
  'play',
  'pause',
  'seekbackward',
  'seekforward',
  'seekto',
];
const MEDIA_SESSION_ALL_ACTIONS: readonly MediaSessionAction[] = [
  ...MEDIA_SESSION_CORE_ACTIONS,
  'nexttrack',
];

function getMediaSession(): MediaSession | null {
  if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) {
    return null;
  }
  return navigator.mediaSession ?? null;
}

export interface AudioTrack {
  itemId: string;
  feedId: string | null;
  title: string;
  feed: string;
  src: string;
  audioUrl: string | null;
  artworkUrl: string | null;
  currentTime: number;
  duration: number;
  rate: number;
}

type FinishListener = (itemId: string) => void;

function loadSavedGlobalRate(): number {
  if (typeof window === 'undefined') return 1;
  try {
    const raw = window.localStorage?.getItem(GLOBAL_RATE_KEY);
    if (!raw) return 1;
    const parsed = Number(raw);
    return Number.isFinite(parsed) ? clampPlaybackSpeed(parsed) : 1;
  } catch {
    return 1;
  }
}

class AudioPlayerStore {
  track = $state<AudioTrack | null>(null);
  isPlaying = $state(false);
  errorMessage = $state<string | null>(null);
  globalRate = $state<number>(loadSavedGlobalRate());
  rate = $state<number>(loadSavedGlobalRate());

  hasActiveTrack = $derived(this.track !== null);
  hasNextQueued = $derived.by(() => {
    const currentId = this.track?.itemId ?? null;
    const next = audioQueue.nextAfter(currentId);
    return next !== null && next.id !== currentId;
  });
  activeFeedPref = $derived(feedPrefs.get(this.track?.feedId));
  hasPodcastSpeedOverride = $derived(this.activeFeedPref?.custom_playback_speed != null);
  activeSkipIntroSecs = $derived(this.activeFeedPref?.skip_intro_secs ?? 0);
  activeSkipEndingSecs = $derived(this.activeFeedPref?.skip_ending_secs ?? 0);
  hasActivePodcastOverrides = $derived(
    this.hasPodcastSpeedOverride ||
      this.activeSkipIntroSecs > 0 ||
      this.activeSkipEndingSecs > 0,
  );

  #audioEl: HTMLAudioElement | null = null;
  #lastPostedProgress = 0;
  #lastPostTs = 0;
  #autoFinishSentFor: string | null = null;
  #pendingSeekTime: number | null = null;
  #pendingSeekFraction: number | null = null;
  #pendingSkipIntroSecs: number | null = null;
  #pendingFreshStartForPrefs = false;
  #skipEndingBypassed = false;
  #restoredTimePendingOutroCheck: number | null = null;
  #userAdjustedRateForTrack = false;
  #returnFocusEl: HTMLElement | null = null;
  #finishListeners = new Set<FinishListener>();
  #closing = false;
  #suppressLocalPause = false;
  #expectedInternalSeekTarget: number | null = null;
  #mediaSessionHandlersBound = false;

  constructor() {
    chromecast.setHooks({
      onConnected: () => {
        if (this.track) {
          void this.loadCurrentTrackOnCast(true);
        }
      },
      onDisconnected: (lastTime) => {
        this.handleCastDisconnected(lastTime);
      },
      onTimeUpdate: (ct, dur) => {
        this.handleCastTimeUpdate(ct, dur);
      },
      onPlayStateChange: (playing) => {
        if (!this.track || !chromecast.isConnected) return;
        this.isPlaying = playing;
        this.syncMediaSessionPlaybackState();
        this.syncMediaSessionPositionState();
        if (!playing && this.#autoFinishSentFor !== this.track.itemId) {
          this.flushProgress(false);
          this.persist();
        }
      },
      onMediaEnded: () => {
        if (!this.track || !chromecast.isConnected) return;
        const finishedId = this.track.itemId;
        const wasQueued = audioQueue.has(finishedId);
        this.isPlaying = false;
        this.syncMediaSessionPlaybackState();
        this.markFinishedFromAudio(finishedId, { wasQueued });
        this.advanceOnEpisodeEnded(finishedId);
      },
    });
  }

  isItemPlaying(itemId: string): boolean {
    return this.track?.itemId === itemId && this.isPlaying;
  }

  isItemLoaded(itemId: string): boolean {
    return this.track?.itemId === itemId;
  }

  onAudioAutoFinished(cb: FinishListener): () => void {
    this.#finishListeners.add(cb);
    return () => this.#finishListeners.delete(cb);
  }

  restore(): void {
    if (typeof window === 'undefined') return;
    try {
      const raw = sessionStorage.getItem(STORAGE_KEY);
      if (!raw) return;
      const parsed = JSON.parse(raw) as Partial<AudioTrack>;
      if (
        typeof parsed.itemId === 'string' &&
        parsed.itemId.length > 0 &&
        typeof parsed.src === 'string' &&
        parsed.src.startsWith('/api/v1/items/')
      ) {
        const restoredRate =
          typeof parsed.rate === 'number' && Number.isFinite(parsed.rate)
            ? clampPlaybackSpeed(parsed.rate)
            : this.globalRate;
        this.track = {
          itemId: parsed.itemId,
          feedId: typeof parsed.feedId === 'string' && parsed.feedId ? parsed.feedId : null,
          title: parsed.title ?? 'Audio',
          feed: parsed.feed ?? '',
          src: parsed.src,
          audioUrl: safeHttpHref(parsed.audioUrl),
          artworkUrl: safeHttpHref(parsed.artworkUrl),
          currentTime: Number(parsed.currentTime ?? 0) || 0,
          duration: Number(parsed.duration ?? 0) || 0,
          rate: restoredRate,
        };
        this.rate = restoredRate;
        this.#pendingSeekTime = this.track.currentTime > 1 ? this.track.currentTime : null;
        this.#pendingSeekFraction = null;
        this.#pendingSkipIntroSecs = null;
        this.#pendingFreshStartForPrefs = false;
        const restoredPref = feedPrefs.get(this.track.feedId);
        if (restoredPref && this.track.duration > 0) {
          this.#skipEndingBypassed =
            restoredPref.skip_ending_secs > 0 &&
            isInsideSkipEndingZone(
              this.track.currentTime,
              this.track.duration,
              restoredPref.skip_ending_secs,
            );
          this.#restoredTimePendingOutroCheck = null;
        } else {
          this.#skipEndingBypassed = false;
          this.#restoredTimePendingOutroCheck =
            this.track.currentTime > 0 ? this.track.currentTime : null;
        }
        if (this.#audioEl) {
          this.#audioEl.playbackRate = this.rate;
          const targetHref = new URL(this.track.src, window.location.origin).href;
          if (this.#audioEl.src !== targetHref) {
            this.#audioEl.src = this.track.src;
          }
        }
        if (this.track.feedId && !feedPrefs.loaded && typeof fetch === 'function') {
          void this.hydrateRestoredOutroBypass(this.track.itemId, this.track.feedId);
        }
        this.syncMediaSessionMetadata();
      }
    } catch {
      // Ignore corrupt sessionStorage
    }
  }

  bindAudioElement(el: HTMLAudioElement | null): void {
    this.#audioEl = el;
    if (el && this.track) {
      el.playbackRate = this.rate;
      const targetHref = new URL(this.track.src, window.location.origin).href;
      if (el.src !== targetHref) {
        el.src = this.track.src;
      }
    }
  }

  playItem(
    item: Item,
    opts?: {
      startTimeSeconds?: number | null;
      triggerEl?: HTMLElement | null;
      skipAutoEnqueue?: boolean;
    },
  ): void {
    this.playOrToggle({
      itemId: item.id,
      feedId: item.feed_id,
      title: item.title,
      feed: item.feed_title,
      audioUrl: item.audio_url,
      artworkUrl: item.thumbnail_url,
      progress: item.read_progress,
      durationSeconds: item.duration,
      isFinished: item.is_finished,
      isArchived: item.status === 'archived',
      startTimeSeconds: opts?.startTimeSeconds,
      skipAutoEnqueue: opts?.skipAutoEnqueue,
      triggerEl: opts?.triggerEl,
    });
  }

  playOrToggle(opts: {
    itemId: string;
    feedId?: string | null;
    title: string;
    feed?: string | null;
    audioUrl?: string | null;
    artworkUrl?: string | null;
    progress?: number;
    durationSeconds?: number | null;
    isFinished?: boolean;
    isArchived?: boolean;
    skipAutoEnqueue?: boolean;
    startTimeSeconds?: number | null;
    triggerEl?: HTMLElement | null;
  }): void {
    const src = endpoints.items.audioUrl(opts.itemId);
    const validAudioUrl = safeHttpHref(opts.audioUrl);
    const validArtworkUrl = safeHttpHref(opts.artworkUrl);
    const feedId = opts.feedId?.trim() || null;
    const explicitStartSec =
      typeof opts.startTimeSeconds === 'number' &&
      Number.isFinite(opts.startTimeSeconds) &&
      opts.startTimeSeconds >= 0
        ? opts.startTimeSeconds
        : null;

    if (!audioQueue.loaded && typeof fetch === 'function') {
      void audioQueue.load();
    }

    if (this.track?.itemId === opts.itemId) {
      if (feedId && !this.track.feedId) {
        this.track.feedId = feedId;
        this.persist();
      }
      if (validAudioUrl && !this.track.audioUrl) {
        this.track.audioUrl = validAudioUrl;
        this.persist();
      }
      if (validArtworkUrl && !this.track.artworkUrl) {
        this.track.artworkUrl = validArtworkUrl;
        this.persist();
        this.syncMediaSessionMetadata();
      }
      if (explicitStartSec !== null) {
        this.#pendingSkipIntroSecs = null;
        this.#pendingFreshStartForPrefs = false;
        if (chromecast.isConnected) {
          this.seekTo(explicitStartSec);
          if (chromecast.isPaused || !this.isPlaying) {
            chromecast.togglePlayPause();
          }
          return;
        }
        if (this.#audioEl) {
          if (this.#audioEl.readyState >= 1) {
            this.seekTo(explicitStartSec);
          } else {
            this.#pendingSeekTime = explicitStartSec;
            this.#pendingSeekFraction = null;
            this.track.currentTime = explicitStartSec;
            this.updateSkipEndingBypass(explicitStartSec, this.track.duration);
            this.persist();
          }
          if (this.#audioEl.paused) {
            this.errorMessage = null;
            this.#audioEl.play().catch(() => {
              this.errorMessage = 'Playback could not start — press Play or open the episode.';
            });
          }
          return;
        }
        this.#pendingSeekTime = explicitStartSec;
        this.#pendingSeekFraction = null;
        this.track.currentTime = explicitStartSec;
        this.updateSkipEndingBypass(explicitStartSec, this.track.duration);
        this.persist();
        return;
      }
      if (chromecast.isConnected) {
        chromecast.togglePlayPause();
        return;
      }
      if (this.#audioEl) {
        if (this.#audioEl.paused) {
          this.errorMessage = null;
          this.#audioEl.play().catch(() => {
            this.errorMessage = 'Playback could not start — press Play or open the episode.';
          });
        } else {
          this.#audioEl.pause();
        }
        return;
      }
    }

    // Flush previous track progress before switching.
    if (this.track) {
      this.flushProgress(true);
    }

    // If Chromecast is connected and the new track has no public stream URL, disconnect Cast
    // cleanly before mutating `this.track` so Episode A stops casting and Episode B plays locally.
    if (chromecast.isConnected && !validAudioUrl) {
      toast.show('This audio has no public stream URL — switched to local playback.');
      chromecast.disconnect(true);
    }

    this.#returnFocusEl = opts.triggerEl ?? null;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#lastPostedProgress = opts.progress ?? 0;
    this.#lastPostTs = 0;
    this.#userAdjustedRateForTrack = false;
    this.#skipEndingBypassed = false;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    this.#expectedInternalSeekTarget = null;

    const pref = feedPrefs.get(feedId);
    const effectiveRate = clampPlaybackSpeed(pref?.custom_playback_speed ?? this.globalRate);
    this.rate = effectiveRate;

    const estDuration = opts.durationSeconds ?? 0;
    let startSec = 0;
    let castImmediateIntroSkip: number | null = null;
    if (explicitStartSec !== null) {
      startSec = explicitStartSec;
      this.#pendingSeekTime = explicitStartSec > 0 ? explicitStartSec : null;
      this.#pendingSeekFraction = null;
      this.#skipEndingBypassed = isInsideSkipEndingZone(
        startSec,
        estDuration,
        pref?.skip_ending_secs ?? 0,
      );
    } else {
      const isFreshStart = !opts.progress || opts.progress < 0.01;
      this.#pendingFreshStartForPrefs = isFreshStart;
      if (isFreshStart && pref && pref.skip_intro_secs > 0) {
        this.#pendingSkipIntroSecs = pref.skip_intro_secs;
        this.#pendingSeekTime = null;
        this.#pendingSeekFraction = null;
        const previewTarget = resolveSkipIntroTarget({
          skipIntroSecs: pref.skip_intro_secs,
          durationSecs: estDuration,
          progress: opts.progress,
          explicitStartSec: null,
        });
        startSec = previewTarget ?? 0;
        if (chromecast.isConnected && previewTarget !== null) {
          castImmediateIntroSkip = previewTarget;
          this.#pendingSkipIntroSecs = null;
          this.#pendingFreshStartForPrefs = false;
        }
      } else {
        const resumableFrac =
          opts.progress && opts.progress >= 0.01 && opts.progress < 0.98 ? opts.progress : null;
        startSec = estDuration > 0 && resumableFrac !== null ? resumableFrac * estDuration : 0;
        this.#pendingSeekTime = startSec > 0 ? startSec : null;
        this.#pendingSeekFraction =
          startSec === 0 && resumableFrac !== null ? resumableFrac : null;
      }
    }

    this.track = {
      itemId: opts.itemId,
      feedId,
      title: opts.title,
      feed: opts.feed ?? '',
      src,
      audioUrl: validAudioUrl,
      artworkUrl: validArtworkUrl,
      currentTime: startSec,
      duration: estDuration,
      rate: effectiveRate,
    };
    this.persist();

    if (
      !opts.skipAutoEnqueue &&
      !opts.isFinished &&
      !opts.isArchived &&
      typeof fetch === 'function'
    ) {
      void this.autoEnqueueAtTopIfNeeded(opts.itemId);
    }

    if (feedId && !feedPrefs.loaded && typeof fetch === 'function') {
      void this.hydrateFeedPrefsForTrack(opts.itemId, feedId);
    }

    if (chromecast.isConnected) {
      this.isPlaying = false;
      if (this.#audioEl) {
        this.#audioEl.src = src;
        this.#audioEl.playbackRate = this.rate;
      }
      if (castImmediateIntroSkip !== null) {
        this.notifyIntroSkipped(opts.itemId, castImmediateIntroSkip);
      }
      void this.loadCurrentTrackOnCast();
      this.syncMediaSessionMetadata();
      return;
    }

    this.syncMediaSessionMetadata();

    // `<audio>` is mounted unconditionally so we can invoke `.play()` synchronously within the
    // user gesture (preserving Safari/iOS autoplay without racing DOM mount).
    if (this.#audioEl) {
      this.#audioEl.src = src;
      this.#audioEl.playbackRate = this.rate;
      this.#audioEl.play().catch(() => {
        this.errorMessage = 'Tap Play on the audio controls to start listening.';
      });
    }
  }

  private async autoEnqueueAtTopIfNeeded(itemId: string): Promise<void> {
    if (!audioQueue.loaded) {
      await audioQueue.load();
    }
    if (!audioQueue.loaded) return;
    if (this.track?.itemId !== itemId) return;
    if (audioQueue.has(itemId)) return;
    await audioQueue.add(itemId, 'top', null, { silent: true });
  }

  private async hydrateRestoredOutroBypass(expectedItemId: string, feedId: string): Promise<void> {
    await feedPrefs.ensureLoaded();
    if (this.track?.itemId !== expectedItemId) return;
    const pref = feedPrefs.get(feedId);
    if (!pref || pref.skip_ending_secs <= 0) return;
    const dur =
      this.#audioEl && Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0
        ? this.#audioEl.duration
        : this.track.duration;
    const ct =
      this.#restoredTimePendingOutroCheck ??
      this.#pendingSeekTime ??
      (this.#audioEl && this.#audioEl.readyState >= 1 && Number.isFinite(this.#audioEl.currentTime)
        ? this.#audioEl.currentTime
        : this.track.currentTime);
    if (dur > 0) {
      this.#restoredTimePendingOutroCheck = null;
      if (isInsideSkipEndingZone(ct, dur, pref.skip_ending_secs)) {
        this.#skipEndingBypassed = true;
      }
    }
  }

  private async hydrateFeedPrefsForTrack(expectedItemId: string, feedId: string): Promise<void> {
    await feedPrefs.ensureLoaded();
    if (this.track?.itemId !== expectedItemId) return;
    const pref = feedPrefs.get(feedId);
    if (!pref) return;

    if (pref.custom_playback_speed != null && !this.#userAdjustedRateForTrack) {
      this.applyRateLocally(pref.custom_playback_speed);
    }

    if (this.#pendingFreshStartForPrefs && pref.skip_intro_secs > 0) {
      this.#pendingFreshStartForPrefs = false;
      const currentPos = chromecast.isConnected
        ? this.track.currentTime
        : (this.#audioEl?.currentTime ?? this.track.currentTime);
      if (currentPos < 2) {
        const knownDur = chromecast.isConnected
          ? this.track.duration || chromecast.duration
          : this.#audioEl && Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0
            ? this.#audioEl.duration
            : 0;
        if (knownDur > 0) {
          const target = resolveSkipIntroTarget({
            skipIntroSecs: pref.skip_intro_secs,
            durationSecs: knownDur,
          });
          if (target !== null) {
            this.applyInternalIntroSeek(target);
          }
        } else {
          this.#pendingSkipIntroSecs = pref.skip_intro_secs;
        }
      }
    }
  }

  skipToNext(): boolean {
    const currentId = this.track?.itemId ?? null;
    const nextItem = audioQueue.nextAfter(currentId);
    if (!nextItem || nextItem.id === currentId) {
      return false;
    }
    if (this.track) {
      this.flushProgress(true);
    }
    if (currentId && audioQueue.has(currentId)) {
      void audioQueue.moveToEnd(currentId, { silent: true });
    }
    this.playItem(nextItem);
    toast.show(`Up next: ${clampExcerpt(nextItem.title, 56)}`);
    return true;
  }

  pause(): void {
    if (!this.track) return;
    if (chromecast.isConnected) {
      if (!chromecast.isPaused && this.isPlaying) {
        chromecast.togglePlayPause();
      }
      return;
    }
    if (this.#audioEl && !this.#audioEl.paused) {
      this.#audioEl.pause();
    }
  }

  togglePlayPause(): void {
    if (!this.track) return;
    if (chromecast.isConnected) {
      chromecast.togglePlayPause();
      return;
    }
    if (this.#audioEl) {
      if (this.#audioEl.paused) {
        this.errorMessage = null;
        this.#audioEl.play().catch(() => {
          this.errorMessage = 'Playback could not start — press Play or open the episode.';
        });
      } else {
        this.#audioEl.pause();
      }
    }
  }

  syncSkipEndingSetting(
    feedId: string,
    nextSkipEndingSecs: number,
    opts?: { bypassCurrent?: boolean },
  ): void {
    if (!this.track || this.track.feedId !== feedId) return;
    const clamped = clampTrimSeconds(nextSkipEndingSecs);
    if (clamped <= 0) {
      this.#skipEndingBypassed = false;
      return;
    }
    if (opts?.bypassCurrent) {
      this.#skipEndingBypassed = true;
      return;
    }
    const ct = chromecast.isConnected
      ? this.track.currentTime
      : (this.#audioEl?.currentTime ?? this.track.currentTime);
    const dur = chromecast.isConnected
      ? this.track.duration > 0
        ? this.track.duration
        : chromecast.duration
      : this.#audioEl && Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0
        ? this.#audioEl.duration
        : this.track.duration;
    this.#skipEndingBypassed =
      Number.isFinite(dur) &&
      dur > clamped + 5 &&
      Number.isFinite(ct) &&
      ct + 1.5 >= dur - clamped;
  }

  setSpeed(speed: number, opts?: { rememberForPodcast?: boolean }): void {
    const clamped = clampPlaybackSpeed(speed);
    this.#userAdjustedRateForTrack = true;
    this.applyRateLocally(clamped);

    const feedId = this.track?.feedId ?? null;
    const shouldRemember =
      opts?.rememberForPodcast ?? (feedId !== null && this.hasPodcastSpeedOverride);

    if (shouldRemember && feedId) {
      void feedPrefs.updatePodcastPlaybackPrefs(feedId, { custom_playback_speed: clamped });
    } else {
      this.saveGlobalRate(clamped);
    }
  }

  async setRememberSpeedForPodcast(remember: boolean): Promise<boolean> {
    const feedId = this.track?.feedId ?? null;
    if (!feedId) return false;

    if (remember) {
      const updated = await feedPrefs.updatePodcastPlaybackPrefs(feedId, {
        custom_playback_speed: this.rate,
      });
      if (!updated) return false;
      toast.show(
        `Saved ${formatSpeedDisplay(this.rate)} speed for ${this.track?.feed || 'this podcast'}`,
      );
      return true;
    }

    const updated = await feedPrefs.updatePodcastPlaybackPrefs(feedId, {
      custom_playback_speed: null,
    });
    if (!updated) return false;
    this.applyRateLocally(this.globalRate);
    toast.show(`Using global default speed (${formatSpeedDisplay(this.globalRate)})`);
    return true;
  }

  async castCurrentTrack(): Promise<void> {
    if (!this.track) return;
    if (!this.track.audioUrl) {
      toast.show('This audio has no public stream URL to cast.', { isError: true });
      return;
    }
    await chromecast.requestCast();
  }

  private async loadCurrentTrackOnCast(syncFromLocalAudio = false): Promise<void> {
    const current = this.track;
    if (!current) return;
    if (!current.audioUrl) {
      toast.show('This audio has no public stream URL to cast.', { isError: true });
      return;
    }

    const expectedItemId = current.itemId;

    // When handing off active local playback to Cast, capture local time/duration and pause
    // local <audio> without closing the track. When switching tracks while already casting,
    // never read stale `audioEl.currentTime` from the previous episode.
    if (this.#audioEl) {
      if (syncFromLocalAudio) {
        if (Number.isFinite(this.#audioEl.currentTime) && this.#audioEl.currentTime > 0) {
          current.currentTime = this.#audioEl.currentTime;
        }
        if (Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0) {
          current.duration = this.#audioEl.duration;
        }
      }
      if (!this.#audioEl.paused) {
        this.#suppressLocalPause = true;
        this.#audioEl.pause();
        this.#suppressLocalPause = false;
      }
    }

    this.errorMessage = null;
    const loaded = await chromecast.loadMedia({
      audioUrl: current.audioUrl,
      title: current.title,
      subtitle: current.feed,
      artworkUrl: current.artworkUrl,
      currentTime: current.currentTime,
      playbackRate: Math.max(0.5, Math.min(2, this.rate)),
    });
    if (this.track?.itemId !== expectedItemId) {
      return;
    }
    if (loaded) {
      this.isPlaying = true;
      this.persist();
    } else {
      this.isPlaying = false;
    }
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
  }

  seekBy(deltaSeconds: number): void {
    if (!this.track) return;
    this.#expectedInternalSeekTarget = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    if (chromecast.isConnected) {
      const dur =
        this.track.duration > 0
          ? this.track.duration
          : chromecast.duration > 0
            ? chromecast.duration
            : Infinity;
      const next = Math.max(0, Math.min(dur, this.track.currentTime + deltaSeconds));
      this.track.currentTime = next;
      this.updateSkipEndingBypass(next, dur);
      chromecast.seekTo(next);
      this.persist();
      this.syncMediaSessionPositionState();
      return;
    }
    if (!this.#audioEl) return;
    const dur = Number.isFinite(this.#audioEl.duration) ? this.#audioEl.duration : Infinity;
    const next = Math.max(0, Math.min(dur, this.#audioEl.currentTime + deltaSeconds));
    this.#audioEl.currentTime = next;
    this.track.currentTime = next;
    this.updateSkipEndingBypass(next, dur);
    this.persist();
    this.syncMediaSessionPositionState();
  }

  seekTo(seconds: number): void {
    if (!this.track || !Number.isFinite(seconds)) return;
    this.#expectedInternalSeekTarget = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    if (chromecast.isConnected) {
      const dur =
        this.track.duration > 0
          ? this.track.duration
          : chromecast.duration > 0
            ? chromecast.duration
            : Math.max(0, seconds);
      const clamped = Math.max(0, Math.min(dur, seconds));
      this.track.currentTime = clamped;
      this.updateSkipEndingBypass(clamped, dur);
      chromecast.seekTo(clamped);
      this.persist();
      this.syncMediaSessionPositionState();
      return;
    }
    if (!this.#audioEl) return;
    const dur = Number.isFinite(this.#audioEl.duration)
      ? this.#audioEl.duration
      : Math.max(0, seconds);
    const clamped = Math.max(0, Math.min(dur, seconds));
    this.#audioEl.currentTime = clamped;
    this.track.currentTime = clamped;
    this.updateSkipEndingBypass(clamped, dur);
    this.persist();
    this.syncMediaSessionPositionState();
  }

  handleSeeked(): void {
    if (!this.#audioEl || !this.track || chromecast.isConnected) {
      return;
    }
    const ct = this.#audioEl.currentTime;
    const dur = this.#audioEl.duration;
    if (
      this.#expectedInternalSeekTarget !== null &&
      Number.isFinite(ct) &&
      Math.abs(ct - this.#expectedInternalSeekTarget) < 1.5
    ) {
      this.#expectedInternalSeekTarget = null;
      return;
    }
    this.#expectedInternalSeekTarget = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    if (Number.isFinite(ct) && Number.isFinite(dur) && dur > 0) {
      this.track.currentTime = ct;
      this.updateSkipEndingBypass(ct, dur);
      this.syncMediaSessionPositionState();
    }
  }

  close(): void {
    if (this.track) {
      this.flushProgress(true);
    }
    if (chromecast.isConnected) {
      chromecast.stopMedia();
    }
    this.#closing = true;
    this.track = null;
    this.#restoredTimePendingOutroCheck = null;
    this.isPlaying = false;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#pendingSeekTime = null;
    this.#pendingSeekFraction = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    this.#skipEndingBypassed = false;
    this.#userAdjustedRateForTrack = false;
    this.#expectedInternalSeekTarget = null;
    if (this.#audioEl) {
      this.#audioEl.pause();
      this.#audioEl.removeAttribute('src');
      this.#audioEl.load();
    }
    this.#closing = false;
    this.syncMediaSessionMetadata();
    try {
      sessionStorage.removeItem(STORAGE_KEY);
    } catch {
      // Ignore
    }
    if (this.#returnFocusEl && document.contains(this.#returnFocusEl)) {
      this.#returnFocusEl.focus();
    }
    this.#returnFocusEl = null;
  }

  handleLoadedMetadata(): void {
    if (!this.#audioEl || !this.track) return;
    this.#audioEl.playbackRate = this.rate;
    // Do not let hidden local <audio> mutate track duration or clear pending seek while casting.
    if (chromecast.isConnected) return;
    if (Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0) {
      this.track.duration = this.#audioEl.duration;
      if (this.#pendingSeekTime !== null) {
        const target = Math.max(
          0,
          Math.min(this.#pendingSeekTime, Math.max(0, this.#audioEl.duration - 1)),
        );
        this.#expectedInternalSeekTarget = target;
        this.#audioEl.currentTime = target;
        this.track.currentTime = target;
        if (isInsideSkipEndingZone(target, this.#audioEl.duration, this.activeSkipEndingSecs)) {
          this.#skipEndingBypassed = true;
        }
        this.#pendingSeekTime = null;
        this.#pendingSeekFraction = null;
        this.#pendingSkipIntroSecs = null;
        this.#pendingFreshStartForPrefs = false;
      } else if (this.#pendingSkipIntroSecs !== null) {
        const introTarget = resolveSkipIntroTarget({
          skipIntroSecs: this.#pendingSkipIntroSecs,
          durationSecs: this.#audioEl.duration,
        });
        this.#pendingSkipIntroSecs = null;
        this.#pendingFreshStartForPrefs = false;
        if (introTarget !== null) {
          this.applyInternalIntroSeek(introTarget);
        } else {
          this.track.currentTime = this.#audioEl.currentTime;
        }
      } else if (this.#pendingSeekFraction !== null) {
        const target = Math.min(
          this.#pendingSeekFraction * this.#audioEl.duration,
          Math.max(0, this.#audioEl.duration - 2),
        );
        if (target > 1) {
          this.#expectedInternalSeekTarget = target;
          this.#audioEl.currentTime = target;
          this.track.currentTime = target;
        }
        this.#pendingSeekFraction = null;
      }
      this.persist();
      this.syncMediaSessionPositionState();
    }
  }

  handlePlay(): void {
    if (!this.track) return;
    // If OS media keys start the hidden local <audio> while Cast is connected, keep local paused
    // and route playback to Chromecast instead.
    if (chromecast.isConnected) {
      if (this.#audioEl && !this.#audioEl.paused) {
        this.#suppressLocalPause = true;
        this.#audioEl.pause();
        this.#suppressLocalPause = false;
      }
      if (chromecast.isPaused) {
        chromecast.togglePlayPause();
      }
      return;
    }
    this.isPlaying = true;
    this.errorMessage = null;
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
  }

  handlePause(): void {
    if (this.#closing || this.#suppressLocalPause || !this.track) return;
    if (chromecast.isConnected) return;
    this.isPlaying = false;
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
    this.flushProgress(false);
    this.persist();
  }

  handleTimeUpdate(): void {
    if (!this.#audioEl || !this.track || chromecast.isConnected) return;
    const ct = this.#audioEl.currentTime;
    const dur = this.#audioEl.duration;
    this.recordPlaybackProgress(ct, dur);
  }

  handleEnded(): void {
    if (chromecast.isConnected) return;
    this.isPlaying = false;
    this.syncMediaSessionPlaybackState();
    if (this.track) {
      const finishedId = this.track.itemId;
      const wasQueued = audioQueue.has(finishedId);
      this.markFinishedFromAudio(finishedId, { wasQueued });
      this.advanceOnEpisodeEnded(finishedId);
    }
  }

  handleError(): void {
    if (this.#closing || !this.track || chromecast.isConnected) return;
    this.isPlaying = false;
    this.errorMessage = 'Audio stream failed to load. Open the episode to listen directly.';
    this.syncMediaSessionPlaybackState();
  }

  flushProgress(keepalive: boolean, overrideTime?: number, overrideDuration?: number): void {
    if (!this.track) return;
    if (this.#autoFinishSentFor === this.track.itemId) return;

    const dur =
      typeof overrideDuration === 'number' && Number.isFinite(overrideDuration) && overrideDuration > 0
        ? overrideDuration
        : chromecast.isConnected
          ? this.track.duration > 0
            ? this.track.duration
            : chromecast.duration
          : this.#audioEl?.duration ?? this.track.duration;
    const ct =
      typeof overrideTime === 'number' && Number.isFinite(overrideTime) && overrideTime >= 0
        ? overrideTime
        : chromecast.isConnected
          ? this.track.currentTime
          : this.#audioEl?.currentTime ?? this.track.currentTime;

    if (!Number.isFinite(dur) || dur <= 0 || !Number.isFinite(ct) || ct < 0) return;
    const frac = Math.max(0, Math.min(1, ct / dur));
    if (this.#lastPostTs > 0 && Math.abs(frac - this.#lastPostedProgress) < 0.0005) {
      return;
    }
    this.#lastPostedProgress = frac;
    this.#lastPostTs = Date.now();
    sendProgressBeacon(this.track.itemId, frac, 'audio', keepalive);
  }

  private applyRateLocally(next: number): void {
    const clamped = clampPlaybackSpeed(next);
    this.rate = clamped;
    if (this.track) {
      this.track.rate = clamped;
      this.persist();
    }
    if (this.#audioEl) {
      this.#audioEl.playbackRate = clamped;
    }
    if (chromecast.isConnected) {
      chromecast.setPlaybackRate(Math.max(0.5, Math.min(2, clamped)));
    }
    this.syncMediaSessionPositionState();
  }

  private saveGlobalRate(next: number): void {
    const clamped = clampPlaybackSpeed(next);
    this.globalRate = clamped;
    if (typeof window === 'undefined') return;
    try {
      window.localStorage?.setItem(GLOBAL_RATE_KEY, String(clamped));
    } catch {
      // Ignore storage quota errors
    }
  }

  private notifyIntroSkipped(itemId: string, introSec: number): void {
    if (introSec <= 0) return;
    toast.show(`Skipped ${formatTrimClock(introSec)} intro`, {
      undoLabel: 'Start at 0:00',
      onUndo: () => {
        if (this.track?.itemId === itemId) {
          this.seekTo(0);
        }
      },
    });
  }

  private applyInternalIntroSeek(targetSec: number): void {
    if (!this.track) return;
    const itemId = this.track.itemId;
    if (chromecast.isConnected) {
      this.track.currentTime = targetSec;
      chromecast.seekTo(targetSec);
      this.persist();
      this.syncMediaSessionPositionState();
      this.notifyIntroSkipped(itemId, targetSec);
      return;
    }
    if (this.#audioEl) {
      this.#expectedInternalSeekTarget = targetSec;
      this.#audioEl.currentTime = targetSec;
    }
    this.track.currentTime = targetSec;
    this.persist();
    this.syncMediaSessionPositionState();
    this.notifyIntroSkipped(itemId, targetSec);
  }

  private updateSkipEndingBypass(currentTimeSecs: number, durationSecs: number): void {
    const skipEndingSecs = this.activeSkipEndingSecs;
    if (skipEndingSecs <= 0 || !Number.isFinite(durationSecs) || durationSecs <= 0) {
      this.#skipEndingBypassed = false;
      return;
    }
    this.#skipEndingBypassed = isInsideSkipEndingZone(
      currentTimeSecs,
      durationSecs,
      skipEndingSecs,
    );
  }

  private handleCastTimeUpdate(ct: number, dur: number): void {
    if (!this.track || !chromecast.isConnected) return;
    if (ct === 0 && this.#autoFinishSentFor === this.track.itemId) return;
    const effectiveDur = Number.isFinite(dur) && dur > 0 ? dur : this.track.duration;
    if (this.#pendingSkipIntroSecs !== null && Number.isFinite(effectiveDur) && effectiveDur > 0) {
      const introTarget = resolveSkipIntroTarget({
        skipIntroSecs: this.#pendingSkipIntroSecs,
        durationSecs: effectiveDur,
      });
      this.#pendingSkipIntroSecs = null;
      this.#pendingFreshStartForPrefs = false;
      this.track.duration = effectiveDur;
      if (introTarget !== null && ct < 2) {
        this.track.currentTime = introTarget;
        chromecast.seekTo(introTarget);
        this.persist();
        this.syncMediaSessionPositionState();
        this.notifyIntroSkipped(this.track.itemId, introTarget);
        return;
      }
    }
    if (this.#pendingSeekFraction !== null && Number.isFinite(effectiveDur) && effectiveDur > 0) {
      const target = Math.min(
        this.#pendingSeekFraction * effectiveDur,
        Math.max(0, effectiveDur - 2),
      );
      this.#pendingSeekFraction = null;
      this.track.duration = effectiveDur;
      if (target > 1) {
        this.track.currentTime = target;
        chromecast.seekTo(target);
        this.persist();
        this.syncMediaSessionPositionState();
        return;
      }
    }
    this.recordPlaybackProgress(ct, effectiveDur);
  }

  private handleCastDisconnected(lastTime: number): void {
    if (!this.track) return;
    const resumeTime =
      Number.isFinite(lastTime) && lastTime > 0 ? lastTime : this.track.currentTime;
    const knownDuration =
      this.track.duration > 0 ? this.track.duration : chromecast.duration;
    this.track.currentTime = resumeTime;
    if (knownDuration > 0) {
      this.track.duration = knownDuration;
    }
    this.isPlaying = false;
    // Explicitly pass the Cast resumeTime and duration so we never flush stale local audioEl.currentTime.
    this.flushProgress(false, resumeTime, knownDuration);
    this.persist();

    if (this.#audioEl) {
      this.#audioEl.playbackRate = this.rate;
      const targetHref = new URL(this.track.src, window.location.origin).href;
      if (this.#audioEl.src !== targetHref) {
        this.#pendingSeekTime = resumeTime > 1 ? resumeTime : null;
        this.#audioEl.src = this.track.src;
      } else if (this.#audioEl.readyState >= 1) {
        const dur = Number.isFinite(this.#audioEl.duration) ? this.#audioEl.duration : Infinity;
        const target = Math.min(resumeTime, Math.max(0, dur - 1));
        this.#expectedInternalSeekTarget = target;
        this.#audioEl.currentTime = target;
      } else {
        this.#pendingSeekTime = resumeTime > 1 ? resumeTime : null;
      }
    }
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
  }

  private recordPlaybackProgress(ct: number, dur: number): void {
    if (!this.track) return;
    const prevDuration = this.track.duration;
    const hadDuration = prevDuration > 0;
    this.track.currentTime = ct;
    if (Number.isFinite(dur) && dur > 0) {
      this.track.duration = dur;
      if (!hadDuration || Math.abs(prevDuration - dur) >= 1) {
        this.syncMediaSessionPositionState();
      }
      const skipEndingSecs = this.activeSkipEndingSecs;
      if (this.#restoredTimePendingOutroCheck !== null && skipEndingSecs > 0) {
        if (isInsideSkipEndingZone(this.#restoredTimePendingOutroCheck, dur, skipEndingSecs)) {
          this.#skipEndingBypassed = true;
        }
        this.#restoredTimePendingOutroCheck = null;
      }
      if (
        this.#autoFinishSentFor !== this.track.itemId &&
        shouldTriggerSkipEnding({
          currentTimeSecs: ct,
          durationSecs: dur,
          skipEndingSecs,
          bypassed: this.#skipEndingBypassed,
        })
      ) {
        this.handleSkipEndingTriggered(this.track.itemId, skipEndingSecs);
        return;
      }

      const frac = Math.max(0, Math.min(1, ct / dur));
      const now = Date.now();
      if (frac >= 0.98 && this.#autoFinishSentFor !== this.track.itemId) {
        this.markFinishedFromAudio(this.track.itemId);
      } else if (
        now - this.#lastPostTs >= 5_000 &&
        Math.abs(frac - this.#lastPostedProgress) >= 0.005
      ) {
        this.#lastPostTs = now;
        this.#lastPostedProgress = frac;
        sendProgressBeacon(this.track.itemId, frac, 'audio', false);
        this.persist();
      }
    }
  }

  private async undoAutoFinishedEpisode(itemId: string, wasQueued: boolean): Promise<void> {
    if (this.#autoFinishSentFor === itemId) {
      this.#autoFinishSentFor = null;
    }
    if (this.track?.itemId === itemId) {
      this.#skipEndingBypassed = true;
    }
    await endpoints.items.unfinish(itemId, {
      requeue: true,
    });
    if (wasQueued) {
      await audioQueue.add(itemId, 'top', null, { silent: true });
    }
    toast.show('Marked unfinished');
  }

  private handleSkipEndingTriggered(finishedId: string, skipEndingSecs: number): void {
    const wasQueued = audioQueue.has(finishedId);
    const nextItem = audioQueue.nextAfter(finishedId);
    const trimLabel = formatTrimClock(skipEndingSecs);
    this.markFinishedFromAudio(finishedId, { suppressToast: true, wasQueued });
    if (wasQueued) {
      void audioQueue.remove(finishedId, { silent: true });
    }
    const onUndo = () => this.undoAutoFinishedEpisode(finishedId, wasQueued);
    if (nextItem && nextItem.id !== finishedId) {
      this.playItem(nextItem);
      toast.show(`Skipped ${trimLabel} outro · Up next: ${clampExcerpt(nextItem.title, 48)}`, {
        onUndo,
      });
      return;
    }

    // No next episode queued: stop playback cleanly so audio doesn't keep playing into the outro
    this.isPlaying = false;
    if (chromecast.isConnected) {
      chromecast.stopMedia();
    } else if (this.#audioEl && !this.#audioEl.paused) {
      this.#suppressLocalPause = true;
      this.#audioEl.pause();
      this.#suppressLocalPause = false;
    }
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
    toast.show(`Skipped ${trimLabel} outro · Finished episode`, {
      onUndo,
    });
  }

  private advanceOnEpisodeEnded(finishedId: string): void {
    const nextItem = audioQueue.nextAfter(finishedId);
    if (audioQueue.has(finishedId)) {
      void audioQueue.remove(finishedId, { silent: true });
    }
    if (nextItem && nextItem.id !== finishedId) {
      this.playItem(nextItem);
      toast.show(`Up next: ${clampExcerpt(nextItem.title, 56)}`);
    }
  }

  private markFinishedFromAudio(
    itemId: string,
    opts?: { suppressToast?: boolean; wasQueued?: boolean },
  ): void {
    if (this.#autoFinishSentFor === itemId) return;
    const wasQueued = opts?.wasQueued ?? audioQueue.has(itemId);
    this.#autoFinishSentFor = itemId;
    this.#lastPostedProgress = 1;
    this.#lastPostTs = Date.now();
    sendProgressBeacon(itemId, 1, 'audio', true);
    for (const cb of this.#finishListeners) {
      cb(itemId);
    }
    if (!opts?.suppressToast) {
      toast.show('Finished episode & logged to Diary', {
        onUndo: () => this.undoAutoFinishedEpisode(itemId, wasQueued),
      });
    }
  }

  private resume(): void {
    if (!this.track) return;
    if (chromecast.isConnected) {
      if (chromecast.isPaused || !this.isPlaying) {
        chromecast.togglePlayPause();
      }
      return;
    }
    if (this.#audioEl && this.#audioEl.paused) {
      this.errorMessage = null;
      this.#audioEl.play().catch(() => {
        this.errorMessage = 'Playback could not start — press Play or open the episode.';
      });
    }
  }

  syncMediaSessionNextTrack(): void {
    if (!this.#mediaSessionHandlersBound && !this.track) return;
    const ms = getMediaSession();
    if (!ms || typeof ms.setActionHandler !== 'function') return;
    const handler: MediaSessionActionHandler | null =
      this.track && this.hasNextQueued
        ? () => {
            this.skipToNext();
          }
        : null;
    try {
      ms.setActionHandler('nexttrack', handler);
    } catch {
      // Ignore unsupported action names on older browsers
    }
  }

  private bindMediaSessionHandlers(): void {
    const ms = getMediaSession();
    if (!ms || this.#mediaSessionHandlersBound || typeof ms.setActionHandler !== 'function') {
      return;
    }
    const handlers: Partial<Record<MediaSessionAction, MediaSessionActionHandler>> = {
      play: () => this.resume(),
      pause: () => this.pause(),
      seekbackward: (details) => {
        const offset =
          typeof details?.seekOffset === 'number' &&
          Number.isFinite(details.seekOffset) &&
          details.seekOffset > 0
            ? details.seekOffset
            : 15;
        this.seekBy(-offset);
      },
      seekforward: (details) => {
        const offset =
          typeof details?.seekOffset === 'number' &&
          Number.isFinite(details.seekOffset) &&
          details.seekOffset > 0
            ? details.seekOffset
            : 30;
        this.seekBy(offset);
      },
      seekto: (details) => {
        if (typeof details?.seekTime === 'number' && Number.isFinite(details.seekTime)) {
          this.seekTo(details.seekTime);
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
    this.#mediaSessionHandlersBound = true;
  }

  private clearMediaSessionHandlers(): void {
    if (!this.#mediaSessionHandlersBound) return;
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
    this.#mediaSessionHandlersBound = false;
  }

  private syncMediaSessionMetadata(): void {
    const ms = getMediaSession();
    if (!ms) return;
    if (!this.track) {
      ms.metadata = null;
      ms.playbackState = 'none';
      this.syncMediaSessionPositionState();
      this.clearMediaSessionHandlers();
      return;
    }
    this.bindMediaSessionHandlers();
    this.syncMediaSessionNextTrack();
    if (typeof MediaMetadata === 'function') {
      const artwork: MediaImage[] = this.track.artworkUrl
        ? [{ src: this.track.artworkUrl }]
        : [];
      ms.metadata = new MediaMetadata({
        title: this.track.title,
        artist: this.track.feed || 'Roche',
        artwork,
      });
    }
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
  }

  private syncMediaSessionPlaybackState(): void {
    const ms = getMediaSession();
    if (!ms) return;
    ms.playbackState = !this.track ? 'none' : this.isPlaying ? 'playing' : 'paused';
  }

  private syncMediaSessionPositionState(): void {
    const ms = getMediaSession();
    if (!ms || typeof ms.setPositionState !== 'function') return;
    if (!this.track) {
      try {
        ms.setPositionState();
      } catch {
        // Ignore unsupported reset call
      }
      return;
    }
    const duration = chromecast.isConnected
      ? this.track.duration > 0
        ? this.track.duration
        : chromecast.duration
      : this.track.duration;
    if (!Number.isFinite(duration) || duration <= 0) {
      try {
        ms.setPositionState();
      } catch {
        // Ignore unsupported reset call
      }
      return;
    }
    const isLocalAudioReady =
      !chromecast.isConnected &&
      this.#audioEl !== null &&
      this.#audioEl.readyState >= 1 &&
      this.#audioEl.src.endsWith(this.track.src);
    const rawPos = isLocalAudioReady
      ? Number.isFinite(this.#audioEl!.currentTime)
        ? this.#audioEl!.currentTime
        : this.track.currentTime
      : this.track.currentTime;
    const safePos = Number.isFinite(rawPos) ? rawPos : 0;
    const position = Math.max(0, Math.min(duration, safePos));
    const baseRate = Number.isFinite(this.rate) && this.rate > 0 ? this.rate : 1;
    const playbackRate = chromecast.isConnected
      ? Math.max(0.5, Math.min(2, baseRate))
      : baseRate;
    try {
      ms.setPositionState({ duration, playbackRate, position });
    } catch {
      // Ignore RangeError/TypeError on quirky browser implementations
    }
  }

  private persist(): void {
    if (!this.track) return;
    try {
      sessionStorage.setItem(STORAGE_KEY, JSON.stringify(this.track));
    } catch {
      // Ignore storage quota errors
    }
  }
}

export const player = new AudioPlayerStore();
