import { endpoints } from '../api/endpoints';
import { READER_AUTO_READ_THRESHOLD, type Item, type VolumeBoost } from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { clampExcerpt } from '../utils/format';
import {
  clampPlaybackSpeed,
  formatSpeedDisplay,
  isInsideSkipEndingZone,
} from '../utils/playbackTrim';
import { computePlaybackFraction, ProgressReporter } from '../utils/progressReporter';
import {
  resolvePreferredItemThumbnail,
  resolveSecondaryItemThumbnailFallback,
} from '../utils/thumbnails';
import { safeHttpHref, safeImageSrc } from '../utils/urlSecurity';
import { audioQueue } from './audioQueue.svelte';
import { feedPrefs } from './feedPrefs.svelte';
import { PlayerCastHandoff } from './player/castHandoff';
import { PlayerMediaSession, type MediaSessionPlayerActions } from './player/mediaSession';
import {
  normalizeExplicitStartSeconds,
  PlaybackSeekController,
  resolveEffectiveDurationAndTime,
} from './player/playbackPlan';
import {
  showIntroSkippedToast,
  showOutroSkippedToast,
  undoAutoFinishedPodcastEpisode,
} from './player/trimLifecycle';
import {
  clearPersistedTrack,
  loadSavedGlobalRate,
  loadSavedTrack,
  persistTrack,
  saveGlobalRate as persistGlobalRate,
  syncAudioElementSource,
  type AudioTrack,
} from './player/storage';
import { PlayerVolumeBoostController } from './player/volumeBoost';
import { toast } from './toast.svelte';

type FinishListener = (itemId: string) => void;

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
  activeVolumeBoost = $derived(this.activeFeedPref?.volume_boost ?? null);
  hasActivePodcastOverrides = $derived(
    this.hasPodcastSpeedOverride ||
      this.activeSkipIntroSecs > 0 ||
      this.activeSkipEndingSecs > 0 ||
      this.activeVolumeBoost !== null,
  );

  #audioEl: HTMLAudioElement | null = null;
  #progress = new ProgressReporter({
    source: 'audio',
    minIntervalMs: 5_000,
    minPeriodicDelta: 0.005,
    minFlushDelta: 0.0005,
  });
  #mediaSession = new PlayerMediaSession();
  #seek = new PlaybackSeekController();
  #volumeBoost = new PlayerVolumeBoostController();
  #castHandoff: PlayerCastHandoff;
  #autoFinishSentFor: string | null = null;
  #userAdjustedRateForTrack = false;
  #returnFocusEl: HTMLElement | null = null;
  #finishListeners = new Set<FinishListener>();
  #closing = false;
  #suppressLocalPause = false;

  readonly #mediaSessionActions: MediaSessionPlayerActions = {
    onPlay: () => this.resume(),
    onPause: () => this.pause(),
    onSeekBy: (delta) => this.seekBy(delta),
    onSeekTo: (seconds) => this.seekTo(seconds),
    onNextTrack: () => {
      this.skipToNext();
    },
  };

  constructor() {
    this.#castHandoff = new PlayerCastHandoff({
      getTrack: () => this.track,
      getAudioEl: () => this.#audioEl,
      getRate: () => this.rate,
      isAutoFinishSentFor: (itemId) => this.#autoFinishSentFor === itemId,
      setPlaying: (playing) => {
        this.isPlaying = playing;
      },
      clearError: () => {
        this.errorMessage = null;
      },
      pauseLocalAudioSilently: () => this.pauseLocalAudioSilently(),
      flushProgress: (keepalive, overrideTime, overrideDuration) =>
        this.flushProgress(keepalive, overrideTime, overrideDuration),
      recordPlaybackProgress: (ct, dur) => this.recordPlaybackProgress(ct, dur),
      notifyIntroSkipped: (itemId, introSec) => this.notifyIntroSkipped(itemId, introSec),
      handleEpisodeEnded: (finishedId, wasQueued) => {
        this.markFinishedFromAudio(finishedId, { wasQueued });
        this.advanceOnEpisodeEnded(finishedId);
      },
      syncMediaSessionPlaybackState: () => this.syncMediaSessionPlaybackState(),
      syncMediaSessionPositionState: () => this.syncMediaSessionPositionState(),
      seek: this.#seek,
    });
    this.#castHandoff.bindHooks();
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
    const restored = loadSavedTrack(this.globalRate);
    if (!restored) return;

    this.track = restored;
    this.rate = restored.rate;
    const restoredPref = feedPrefs.get(restored.feedId);
    this.#seek.resetForRestore(
      restored.currentTime,
      restored.duration,
      restoredPref ? restoredPref.skip_ending_secs : null,
    );
    if (this.#audioEl) {
      syncAudioElementSource(this.#audioEl, restored, this.rate);
      this.#volumeBoost.apply(this.#audioEl, restoredPref?.volume_boost ?? null);
    }
    if (restored.feedId && !feedPrefs.loaded && typeof fetch === 'function') {
      void this.hydrateRestoredOutroBypass(restored.itemId, restored.feedId);
    }
    this.syncMediaSessionMetadata();
  }

  bindAudioElement(el: HTMLAudioElement | null): void {
    this.#audioEl = el;
    this.#volumeBoost.bind(el);
    if (el && this.track) {
      syncAudioElementSource(el, this.track, this.rate);
      this.#volumeBoost.apply(el, this.activeFeedPref?.volume_boost ?? null);
    }
  }

  playItem(
    item: Item,
    opts?: {
      titlePlain?: string | null;
      titleHtml?: string | null;
      startTimeSeconds?: number | null;
      triggerEl?: HTMLElement | null;
      skipAutoEnqueue?: boolean;
    },
  ): void {
    const artworkUrl = resolvePreferredItemThumbnail(item, {
      includePodcastFeedFallback: true,
    });
    const artworkFallbackUrl = resolveSecondaryItemThumbnailFallback(item, artworkUrl, {
      includePodcastFeedFallback: true,
    });
    this.playOrToggle({
      itemId: item.id,
      feedId: item.feed_id,
      title: opts?.titlePlain ?? audioQueue.titlePlain[item.id] ?? item.title,
      titleHtml: opts?.titleHtml ?? audioQueue.titleHtml[item.id] ?? null,
      feed: item.feed_title,
      audioUrl: item.audio_url,
      artworkUrl,
      artworkFallbackUrl,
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
    titleHtml?: string | null;
    feed?: string | null;
    audioUrl?: string | null;
    artworkUrl?: string | null;
    artworkFallbackUrl?: string | null;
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
    const validArtworkUrl = safeImageSrc(opts.artworkUrl);
    const rawFallbackArtwork = safeImageSrc(opts.artworkFallbackUrl);
    const validArtworkFallbackUrl =
      rawFallbackArtwork && rawFallbackArtwork !== validArtworkUrl ? rawFallbackArtwork : null;
    const feedId = opts.feedId?.trim() || null;
    const resolvedTitleHtml = opts.titleHtml ?? audioQueue.titleHtml[opts.itemId] ?? null;
    const explicitStartSec = normalizeExplicitStartSeconds(opts.startTimeSeconds);

    if (!audioQueue.loaded && typeof fetch === 'function') {
      void audioQueue.load();
    }

    if (
      this.track?.itemId === opts.itemId &&
      this.handleSameTrackAction({
        feedId,
        titleHtml: resolvedTitleHtml,
        validAudioUrl,
        validArtworkUrl,
        validArtworkFallbackUrl,
        explicitStartSec,
      })
    ) {
      return;
    }

    // Flush previous track progress before switching.
    if (this.track) {
      this.flushProgress(true);
    }

    // If Chromecast is connected and the new track has no public stream URL, disconnect Cast
    // cleanly before mutating `this.track` so Episode A stops casting and Episode B plays locally.
    this.#castHandoff.disconnectIfNoPublicStream(validAudioUrl);

    this.#returnFocusEl = opts.triggerEl ?? null;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#progress.reset(opts.progress ?? 0);
    this.#userAdjustedRateForTrack = false;

    const pref = feedPrefs.get(feedId);
    const effectiveRate = clampPlaybackSpeed(pref?.custom_playback_speed ?? this.globalRate);
    this.rate = effectiveRate;

    const estDuration = opts.durationSeconds ?? 0;
    const { startSec, castImmediateIntroSkip } = this.#seek.planNewTrack({
      explicitStartSec,
      progress: opts.progress,
      estDuration,
      skipIntroSecs: pref?.skip_intro_secs ?? 0,
      skipEndingSecs: pref?.skip_ending_secs ?? 0,
      isCasting: chromecast.isConnected,
    });

    this.track = {
      itemId: opts.itemId,
      feedId,
      title: opts.title,
      titleHtml: resolvedTitleHtml,
      feed: opts.feed ?? '',
      src,
      audioUrl: validAudioUrl,
      artworkUrl: validArtworkUrl,
      artworkFallbackUrl: validArtworkFallbackUrl,
      currentTime: startSec,
      duration: estDuration,
      rate: effectiveRate,
    };
    persistTrack(this.track);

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
        this.#volumeBoost.apply(this.#audioEl, pref?.volume_boost ?? null);
      }
      if (castImmediateIntroSkip !== null) {
        this.notifyIntroSkipped(opts.itemId, castImmediateIntroSkip);
      }
      void this.#castHandoff.loadCurrentTrack();
      this.syncMediaSessionMetadata();
      return;
    }

    this.syncMediaSessionMetadata();

    // `<audio>` is mounted unconditionally so we can invoke `.play()` synchronously within the
    // user gesture (preserving Safari/iOS autoplay without racing DOM mount).
    if (this.#audioEl) {
      this.#audioEl.src = src;
      this.#audioEl.playbackRate = this.rate;
      this.#volumeBoost.apply(this.#audioEl, pref?.volume_boost ?? null);
      this.#audioEl.play().catch(() => {
        this.errorMessage = 'Tap Play on the audio controls to start listening.';
      });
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
    toast.show(`Up next: ${clampExcerpt(audioQueue.titlePlain[nextItem.id] ?? nextItem.title, 56)}`);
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
        this.startLocalPlayback();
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
    this.#seek.syncSkipEndingSetting({
      nextSkipEndingSecs,
      bypassCurrent: opts?.bypassCurrent,
      currentTimeSecs: ct,
      durationSecs: dur,
    });
  }

  syncVolumeBoostSetting(feedId: string, nextVolumeBoost: VolumeBoost | null): void {
    if (!this.track || this.track.feedId !== feedId) return;
    this.#volumeBoost.apply(this.#audioEl, nextVolumeBoost);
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
      this.globalRate = persistGlobalRate(clamped);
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
        `Saved ${formatSpeedDisplay(this.rate)} speed for ${this.track?.feed?.trim() || 'this podcast'}`,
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
    await this.#castHandoff.requestCast();
  }

  seekBy(deltaSeconds: number): void {
    if (!this.track) return;
    this.applyUserSeek((currentTime, duration) =>
      Math.max(0, Math.min(duration, currentTime + deltaSeconds)),
    );
  }

  seekTo(seconds: number): void {
    if (!this.track || !Number.isFinite(seconds)) return;
    this.applyUserSeek((_, duration) =>
      Math.max(0, Math.min(Number.isFinite(duration) ? duration : Math.max(0, seconds), seconds)),
    );
  }

  handleSeeked(): void {
    if (!this.#audioEl || !this.track || chromecast.isConnected) {
      return;
    }
    const ct = this.#audioEl.currentTime;
    const dur = this.#audioEl.duration;
    if (this.#seek.consumeInternalSeekedIfMatched(ct)) {
      return;
    }
    if (Number.isFinite(ct) && Number.isFinite(dur) && dur > 0) {
      this.track.currentTime = ct;
      this.#seek.updateSkipEndingBypass(ct, dur, this.activeSkipEndingSecs);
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
    this.isPlaying = false;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#userAdjustedRateForTrack = false;
    this.#seek.resetAll();
    if (this.#audioEl) {
      this.#audioEl.pause();
      this.#volumeBoost.apply(this.#audioEl, null);
      this.#audioEl.removeAttribute('src');
      this.#audioEl.load();
    }
    this.#closing = false;
    this.syncMediaSessionMetadata();
    clearPersistedTrack();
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
    if (!Number.isFinite(this.#audioEl.duration) || this.#audioEl.duration <= 0) return;

    this.track.duration = this.#audioEl.duration;
    const action = this.#seek.resolveLocalLoadedMetadata(this.#audioEl.duration);
    if (action.kind === 'seek') {
      this.#audioEl.currentTime = action.targetSec;
      this.track.currentTime = action.targetSec;
      if (isInsideSkipEndingZone(action.targetSec, this.#audioEl.duration, this.activeSkipEndingSecs)) {
        this.#seek.bypassSkipEnding();
      }
    } else if (action.kind === 'intro') {
      this.applyInternalIntroSeek(action.targetSec);
    } else if (action.kind === 'intro_noop') {
      this.track.currentTime = this.#audioEl.currentTime;
    }
    persistTrack(this.track);
    this.syncMediaSessionPositionState();
  }

  handlePlay(): void {
    if (!this.track) return;
    // If OS media keys start the hidden local <audio> while Cast is connected, keep local paused
    // and route playback to Chromecast instead.
    if (chromecast.isConnected) {
      this.pauseLocalAudioSilently();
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
    persistTrack(this.track);
  }

  handleTimeUpdate(): void {
    if (!this.#audioEl || !this.track || chromecast.isConnected) return;
    this.recordPlaybackProgress(this.#audioEl.currentTime, this.#audioEl.duration);
  }

  handleVolumeChange(): void {
    this.#volumeBoost.handleVolumeChange(this.#audioEl);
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

    const { currentTime, duration } = resolveEffectiveDurationAndTime({
      overrideTime,
      overrideDuration,
      isCasting: chromecast.isConnected,
      trackCurrentTime: this.track.currentTime,
      trackDuration: this.track.duration,
      castDuration: chromecast.duration,
      audioCurrentTime: this.#audioEl?.currentTime,
      audioDuration: this.#audioEl?.duration,
    });
    const frac = computePlaybackFraction(currentTime, duration);
    if (frac === null) return;
    this.#progress.flush(this.track.itemId, frac, keepalive);
  }

  syncMediaSessionNextTrack(): void {
    this.#mediaSession.syncNextTrack(
      this.track !== null,
      this.hasNextQueued,
      this.#mediaSessionActions.onNextTrack,
    );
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
    await feedPrefs.load();
    if (this.track?.itemId !== expectedItemId) return;
    const pref = feedPrefs.get(feedId);
    if (!pref) return;
    this.#volumeBoost.apply(this.#audioEl, pref.volume_boost);
    if (pref.skip_ending_secs <= 0) return;
    const dur =
      this.#audioEl && Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0
        ? this.#audioEl.duration
        : this.track.duration;
    const fallbackCt =
      this.#audioEl && this.#audioEl.readyState >= 1 && Number.isFinite(this.#audioEl.currentTime)
        ? this.#audioEl.currentTime
        : this.track.currentTime;
    this.#seek.hydrateRestoredOutroBypass(dur, pref.skip_ending_secs, fallbackCt);
  }

  private applyUserSeek(computeTarget: (currentTime: number, duration: number) => number): void {
    if (!this.track) return;
    this.#seek.clearPendingIntroAndRestored();
    if (chromecast.isConnected) {
      const dur =
        this.track.duration > 0
          ? this.track.duration
          : chromecast.duration > 0
            ? chromecast.duration
            : Infinity;
      const target = computeTarget(this.track.currentTime, dur);
      this.track.currentTime = target;
      this.#seek.onUserSeek(target, dur, this.activeSkipEndingSecs);
      chromecast.seekTo(target);
      persistTrack(this.track);
      this.syncMediaSessionPositionState();
      return;
    }
    if (!this.#audioEl) return;
    const dur = Number.isFinite(this.#audioEl.duration) ? this.#audioEl.duration : Infinity;
    const target = computeTarget(this.#audioEl.currentTime, dur);
    this.#audioEl.currentTime = target;
    this.track.currentTime = target;
    this.#seek.onUserSeek(target, dur, this.activeSkipEndingSecs);
    persistTrack(this.track);
    this.syncMediaSessionPositionState();
  }

  private deferExplicitSeek(targetSec: number): void {
    if (!this.track) return;
    this.track.currentTime = targetSec;
    this.#seek.deferExplicitSeek(targetSec, this.track.duration, this.activeSkipEndingSecs);
    persistTrack(this.track);
  }

  private handleSameTrackAction(opts: {
    feedId: string | null;
    titleHtml: string | null;
    validAudioUrl: string | null;
    validArtworkUrl: string | null;
    validArtworkFallbackUrl: string | null;
    explicitStartSec: number | null;
  }): boolean {
    if (!this.track) return false;
    if (opts.feedId && !this.track.feedId) {
      this.track.feedId = opts.feedId;
      persistTrack(this.track);
    }
    if (opts.titleHtml && !this.track.titleHtml) {
      this.track.titleHtml = opts.titleHtml;
    }
    if (opts.validAudioUrl && !this.track.audioUrl) {
      this.track.audioUrl = opts.validAudioUrl;
      persistTrack(this.track);
    }
    if (opts.validArtworkUrl && !this.track.artworkUrl) {
      this.track.artworkUrl = opts.validArtworkUrl;
      persistTrack(this.track);
      this.syncMediaSessionMetadata();
    }
    if (
      opts.validArtworkFallbackUrl &&
      !this.track.artworkFallbackUrl &&
      opts.validArtworkFallbackUrl !== this.track.artworkUrl
    ) {
      this.track.artworkFallbackUrl = opts.validArtworkFallbackUrl;
      persistTrack(this.track);
      this.syncMediaSessionMetadata();
    }
    if (opts.explicitStartSec !== null) {
      this.#seek.clearPendingIntro();
      if (chromecast.isConnected) {
        this.seekTo(opts.explicitStartSec);
        if (chromecast.isPaused || !this.isPlaying) {
          chromecast.togglePlayPause();
        }
        return true;
      }
      if (this.#audioEl) {
        if (this.#audioEl.readyState >= 1) {
          this.seekTo(opts.explicitStartSec);
        } else {
          this.deferExplicitSeek(opts.explicitStartSec);
        }
        if (this.#audioEl.paused) {
          this.startLocalPlayback();
        }
        return true;
      }
      this.deferExplicitSeek(opts.explicitStartSec);
      return true;
    }
    if (chromecast.isConnected) {
      chromecast.togglePlayPause();
      return true;
    }
    if (this.#audioEl) {
      if (this.#audioEl.paused) {
        this.startLocalPlayback();
      } else {
        this.#audioEl.pause();
      }
      return true;
    }
    return false;
  }

  private async hydrateFeedPrefsForTrack(expectedItemId: string, feedId: string): Promise<void> {
    await feedPrefs.load();
    if (this.track?.itemId !== expectedItemId) return;
    const pref = feedPrefs.get(feedId);
    if (!pref) return;

    if (pref.custom_playback_speed != null && !this.#userAdjustedRateForTrack) {
      this.applyRateLocally(pref.custom_playback_speed);
    }
    this.#volumeBoost.apply(this.#audioEl, pref.volume_boost);

    const currentPos = chromecast.isConnected
      ? this.track.currentTime
      : (this.#audioEl?.currentTime ?? this.track.currentTime);
    const knownDur = chromecast.isConnected
      ? this.track.duration || chromecast.duration
      : this.#audioEl && Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0
        ? this.#audioEl.duration
        : 0;
    const target = this.#seek.resolveLateHydratedIntro(pref.skip_intro_secs, currentPos, knownDur);
    if (target !== null) {
      this.applyInternalIntroSeek(target);
    }
  }

  private startLocalPlayback(): void {
    if (!this.#audioEl) return;
    this.errorMessage = null;
    this.#audioEl.play().catch(() => {
      this.errorMessage = 'Playback could not start — press Play or open the episode.';
    });
  }

  private pauseLocalAudioSilently(): void {
    if (!this.#audioEl || this.#audioEl.paused) return;
    this.#suppressLocalPause = true;
    this.#audioEl.pause();
    this.#suppressLocalPause = false;
  }

  private applyRateLocally(next: number): void {
    const clamped = clampPlaybackSpeed(next);
    this.rate = clamped;
    if (this.track) {
      this.track.rate = clamped;
      persistTrack(this.track);
    }
    if (this.#audioEl) {
      this.#audioEl.playbackRate = clamped;
    }
    this.#castHandoff.syncPlaybackRate(clamped);
    this.syncMediaSessionPositionState();
  }

  private notifyIntroSkipped(itemId: string, introSec: number): void {
    showIntroSkippedToast(introSec, () => {
      if (this.track?.itemId === itemId) {
        this.seekTo(0);
      }
    });
  }

  private applyInternalIntroSeek(targetSec: number): void {
    if (!this.track) return;
    const itemId = this.track.itemId;
    if (chromecast.isConnected) {
      this.track.currentTime = targetSec;
      chromecast.seekTo(targetSec);
      persistTrack(this.track);
      this.syncMediaSessionPositionState();
      this.notifyIntroSkipped(itemId, targetSec);
      return;
    }
    if (this.#audioEl) {
      this.#seek.markExpectedInternalSeek(targetSec);
      this.#audioEl.currentTime = targetSec;
    }
    this.track.currentTime = targetSec;
    persistTrack(this.track);
    this.syncMediaSessionPositionState();
    this.notifyIntroSkipped(itemId, targetSec);
  }

  private recordPlaybackProgress(ct: number, dur: number): void {
    if (!this.track) return;
    const prevDuration = this.track.duration;
    const hadDuration = prevDuration > 0;
    this.track.currentTime = ct;
    if (!Number.isFinite(dur) || dur <= 0) return;

    this.track.duration = dur;
    if (!hadDuration || Math.abs(prevDuration - dur) >= 1) {
      this.syncMediaSessionPositionState();
    }
    const skipEndingSecs = this.activeSkipEndingSecs;
    this.#seek.applyRestoredOutroCheckOnProgress(dur, skipEndingSecs);
    if (
      this.#autoFinishSentFor !== this.track.itemId &&
      this.#seek.shouldTriggerOutro(ct, dur, skipEndingSecs)
    ) {
      this.handleSkipEndingTriggered(this.track.itemId, skipEndingSecs);
      return;
    }

    const frac = Math.max(0, Math.min(1, ct / dur));
    if (frac >= READER_AUTO_READ_THRESHOLD && this.#autoFinishSentFor !== this.track.itemId) {
      this.markFinishedFromAudio(this.track.itemId);
    } else if (this.#progress.reportPeriodic(this.track.itemId, frac, false)) {
      persistTrack(this.track);
    }
  }

  private async undoAutoFinishedEpisode(itemId: string, wasQueued: boolean): Promise<void> {
    await undoAutoFinishedPodcastEpisode({
      itemId,
      wasQueued,
      onBeforeUnfinish: () => {
        if (this.#autoFinishSentFor === itemId) {
          this.#autoFinishSentFor = null;
        }
        if (this.track?.itemId === itemId) {
          this.#seek.bypassSkipEnding();
        }
      },
    });
  }

  private handleSkipEndingTriggered(finishedId: string, skipEndingSecs: number): void {
    const wasQueued = audioQueue.has(finishedId);
    const nextItem = audioQueue.nextAfter(finishedId);
    this.markFinishedFromAudio(finishedId, { suppressToast: true, wasQueued });
    if (wasQueued) {
      void audioQueue.remove(finishedId, { silent: true });
    }
    const onUndo = () => this.undoAutoFinishedEpisode(finishedId, wasQueued);
    if (nextItem && nextItem.id !== finishedId) {
      this.playItem(nextItem);
      showOutroSkippedToast({
        skipEndingSecs,
        nextTitle: audioQueue.titlePlain[nextItem.id] ?? nextItem.title,
        onUndo,
      });
      return;
    }

    // No next episode queued: stop playback cleanly so audio doesn't keep playing into the outro
    this.isPlaying = false;
    if (chromecast.isConnected) {
      chromecast.stopMedia();
    } else {
      this.pauseLocalAudioSilently();
    }
    this.syncMediaSessionPlaybackState();
    this.syncMediaSessionPositionState();
    showOutroSkippedToast({ skipEndingSecs, onUndo });
  }

  private advanceOnEpisodeEnded(finishedId: string): void {
    const nextItem = audioQueue.nextAfter(finishedId);
    if (audioQueue.has(finishedId)) {
      void audioQueue.remove(finishedId, { silent: true });
    }
    if (nextItem && nextItem.id !== finishedId) {
      this.playItem(nextItem);
      toast.show(
        `Up next: ${clampExcerpt(audioQueue.titlePlain[nextItem.id] ?? nextItem.title, 56)}`,
      );
    }
  }

  private markFinishedFromAudio(
    itemId: string,
    opts?: { suppressToast?: boolean; wasQueued?: boolean },
  ): void {
    if (this.#autoFinishSentFor === itemId) return;
    const wasQueued = opts?.wasQueued ?? audioQueue.has(itemId);
    this.#autoFinishSentFor = itemId;
    this.#progress.force(itemId, 1, true);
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
      this.startLocalPlayback();
    }
  }

  private currentMediaPositionInput() {
    return {
      track: this.track,
      isCasting: chromecast.isConnected,
      castDuration: chromecast.duration,
      audioEl: this.#audioEl,
      rate: this.rate,
    };
  }

  private syncMediaSessionMetadata(): void {
    this.#mediaSession.syncMetadata({
      track: this.track,
      isPlaying: this.isPlaying,
      hasNextQueued: this.hasNextQueued,
      positionInput: this.currentMediaPositionInput(),
      actions: this.#mediaSessionActions,
    });
  }

  private syncMediaSessionPlaybackState(): void {
    this.#mediaSession.syncPlaybackState(this.track !== null, this.isPlaying);
  }

  private syncMediaSessionPositionState(): void {
    this.#mediaSession.syncPositionState(this.currentMediaPositionInput());
  }
}

export const player = new AudioPlayerStore();
