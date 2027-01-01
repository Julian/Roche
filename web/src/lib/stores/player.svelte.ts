import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  READER_AUTO_READ_THRESHOLD,
  type EntryKind,
  type Item,
  type VolumeBoost,
} from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { clampExcerpt } from '../utils/format';
import { clampPlaybackSpeed, formatSpeedDisplay } from '../utils/playbackTrim';
import { computePlaybackFraction, ProgressReporter } from '../utils/progressReporter';
import {
  resolvePreferredItemThumbnail,
  resolveSecondaryItemThumbnailFallback,
} from '../utils/thumbnails';
import { safeHttpHref, safeImageSrc } from '../utils/urlSecurity';
import { audioQueue } from './audioQueue.svelte';
import { feedPrefs } from './feedPrefs.svelte';
import { PlayerCastHandoff, type PendingCastAudioConflict } from './player/castHandoff';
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
  audioMediaCategoryForEntryKind,
  clearPersistedTrack,
  loadSavedGlobalRate,
  loadSavedTrack,
  persistTrack,
  saveGlobalRate as persistGlobalRate,
  syncAudioElementSource,
  type AudioMediaCategory,
  type AudioTrack,
} from './player/storage';
import { PlayerVolumeBoostController } from './player/volumeBoost';
import { toast } from './toast.svelte';

type FinishListener = (itemId: string) => void;

const LOCAL_PERSIST_INTERVAL_MS = 3_000;
const RESTORE_SYNC_GRACE_MS = 5_000;
const RESTORE_PROGRESS_EPSILON = 0.002;

type PlayOrToggleOpts = {
  itemId: string;
  feedId?: string | null;
  entryKind?: EntryKind | null;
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
  forceReplaceCast?: boolean;
};

class AudioPlayerStore {
  track = $state<AudioTrack | null>(null);
  isPlaying = $state(false);
  errorMessage = $state<string | null>(null);
  globalRate = $state<number>(loadSavedGlobalRate());
  rate = $state<number>(loadSavedGlobalRate());
  castConflict = $state<PendingCastAudioConflict | null>(null);
  #castingCurrentTrack = $state(false);

  hasActiveTrack = $derived(this.track !== null);
  hasPendingCastConflict = $derived(this.castConflict !== null);
  isCastingCurrentTrack = $derived(
    chromecast.isConnected && this.track !== null && this.#castingCurrentTrack,
  );
  hasNextQueued = $derived.by(() => {
    const currentId = this.track?.itemId ?? null;
    const next = audioQueue.nextAfter(currentId);
    return next !== null && next.id !== currentId;
  });
  isMusicTrack = $derived(this.track?.mediaCategory === 'music');
  activeFeedPref = $derived(this.isMusicTrack ? null : feedPrefs.get(this.track?.feedId));
  hasPodcastSpeedOverride = $derived(
    !this.isMusicTrack && this.activeFeedPref?.custom_playback_speed != null,
  );
  activeSkipIntroSecs = $derived(
    this.isMusicTrack ? 0 : (this.activeFeedPref?.skip_intro_secs ?? 0),
  );
  activeSkipEndingSecs = $derived(
    this.isMusicTrack ? 0 : (this.activeFeedPref?.skip_ending_secs ?? 0),
  );
  activeVolumeBoost = $derived(
    this.isMusicTrack ? null : (this.activeFeedPref?.volume_boost ?? null),
  );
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
  #lastLocalPersistMs = 0;
  #restoreSessionToken = 0;
  #pendingPlayAfterCastConflict: PlayOrToggleOpts | null = null;

  readonly #mediaSessionActions: MediaSessionPlayerActions = {
    onPlay: () => this.#resume(),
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
      getIsPlaying: () => this.isPlaying,
      isAutoFinishSentFor: (itemId) => this.#autoFinishSentFor === itemId,
      setPlaying: (playing) => {
        this.isPlaying = playing;
      },
      setCastingCurrentTrack: (casting) => {
        this.#castingCurrentTrack = casting;
      },
      clearError: () => {
        this.errorMessage = null;
      },
      pauseLocalAudioSilently: () => this.#pauseLocalAudioSilently(),
      flushProgress: (keepalive, overrideTime, overrideDuration) =>
        this.flushProgress(keepalive, overrideTime, overrideDuration),
      recordPlaybackProgress: (ct, dur) => this.#recordPlaybackProgress(ct, dur),
      notifyIntroSkipped: (itemId, introSec) => this.#notifyIntroSkipped(itemId, introSec),
      handleEpisodeEnded: (finishedId, wasQueued) => {
        this.#markFinishedFromAudio(finishedId, { wasQueued });
        this.#advanceOnEpisodeEnded(finishedId);
      },
      syncMediaSessionPlaybackState: () => this.#syncMediaSessionPlaybackState(),
      syncMediaSessionPositionState: () => this.#syncMediaSessionPositionState(),
      onCastConflict: (conflict) => {
        this.castConflict = conflict;
        if (conflict === null) {
          this.#pendingPlayAfterCastConflict = null;
        }
      },
      seek: this.#seek,
    });
    this.#castHandoff.bindHooks();
  }

  dismissCastConflict(): void {
    this.castConflict = null;
    this.#pendingPlayAfterCastConflict = null;
  }

  async confirmCastConflictReplace(): Promise<void> {
    const conflict = this.castConflict;
    const pendingPlay = this.#pendingPlayAfterCastConflict;
    this.castConflict = null;
    this.#pendingPlayAfterCastConflict = null;
    if (!conflict) return;
    if (conflict.reason === 'play' && pendingPlay) {
      this.playOrToggle({ ...pendingPlay, forceReplaceCast: true });
      return;
    }
    await this.#castHandoff.loadCurrentTrack(true);
  }

  confirmCastConflictPlayLocally(): void {
    const conflict = this.castConflict;
    const pendingPlay = this.#pendingPlayAfterCastConflict;
    this.castConflict = null;
    this.#pendingPlayAfterCastConflict = null;
    if (!conflict) return;
    const deviceName = conflict.deviceName;
    // Disconnect from Chromecast without stopping what is playing there.
    chromecast.disconnect(false);
    toast.show(`Disconnected from ${deviceName} — playback continues on device`);
    if (conflict.reason === 'play' && pendingPlay) {
      this.playOrToggle({ ...pendingPlay, forceReplaceCast: true });
    }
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

    this.#restoreSessionToken += 1;
    const expectedToken = this.#restoreSessionToken;
    this.track = restored;
    this.rate = restored.rate;
    this.#lastLocalPersistMs = restored.savedAtMs ?? 0;
    const isMusic = restored.mediaCategory === 'music';
    const restoredPref = isMusic ? null : feedPrefs.get(restored.feedId);
    this.#seek.resetForRestore(
      restored.currentTime,
      restored.duration,
      isMusic ? 0 : restoredPref ? restoredPref.skip_ending_secs : null,
    );
    if (this.#audioEl) {
      syncAudioElementSource(this.#audioEl, restored, this.rate);
      this.#volumeBoost.apply(this.#audioEl, isMusic ? null : (restoredPref?.volume_boost ?? null));
    }
    if (!isMusic && restored.feedId && !feedPrefs.loaded && typeof fetch === 'function') {
      void this.#hydrateRestoredOutroBypass(restored.itemId, restored.feedId);
    }
    if (typeof fetch === 'function') {
      void this.#reconcileRestoredTrack(restored.itemId, expectedToken, restored.savedAtMs);
    }
    this.#syncMediaSessionMetadata();
  }

  persistCurrentTrack(): void {
    if (!this.track) return;
    if (this.#autoFinishSentFor === this.track.itemId) return;
    let syncedLivePosition = false;
    if (
      !this.isCastingCurrentTrack &&
      this.#audioEl &&
      this.#audioEl.readyState >= 1 &&
      !this.#seek.hasPendingSeek
    ) {
      const ct = this.#audioEl.currentTime;
      const dur = this.#audioEl.duration;
      if (Number.isFinite(ct) && ct >= 0) {
        if (Math.abs(ct - this.track.currentTime) >= 0.05) {
          syncedLivePosition = true;
        }
        this.track.currentTime = ct;
      }
      if (Number.isFinite(dur) && dur > 0) {
        this.track.duration = dur;
      }
    }
    this.#persistActiveTrack({ bumpSavedAt: this.isPlaying || syncedLivePosition });
  }

  bindAudioElement(el: HTMLAudioElement | null): void {
    this.#audioEl = el;
    this.#volumeBoost.bind(el);
    if (el && this.track) {
      syncAudioElementSource(el, this.track, this.rate);
      this.#volumeBoost.apply(el, this.activeVolumeBoost);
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
      entryKind: item.entry_kind,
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

  playOrToggle(opts: PlayOrToggleOpts): void {
    const src = endpoints.items.audioUrl(opts.itemId);
    const validAudioUrl = safeHttpHref(opts.audioUrl);
    const validArtworkUrl = safeImageSrc(opts.artworkUrl);
    const rawFallbackArtwork = safeImageSrc(opts.artworkFallbackUrl);
    const validArtworkFallbackUrl =
      rawFallbackArtwork && rawFallbackArtwork !== validArtworkUrl ? rawFallbackArtwork : null;
    const feedId = opts.feedId?.trim() || null;
    const mediaCategory = audioMediaCategoryForEntryKind(opts.entryKind);
    const hasExplicitEntryKind = opts.entryKind != null;
    const resolvedTitleHtml = opts.titleHtml ?? audioQueue.titleHtml[opts.itemId] ?? null;
    const explicitStartSec = normalizeExplicitStartSeconds(opts.startTimeSeconds);

    // If the user explicitly clicked the already-loaded local track (not casting) without asking
    // to replace Cast, toggle local playback cleanly instead of popping a Cast conflict modal.
    if (
      this.track?.itemId === opts.itemId &&
      !this.isCastingCurrentTrack &&
      !opts.forceReplaceCast &&
      this.#handleSameTrackAction({
        feedId,
        mediaCategory: hasExplicitEntryKind ? mediaCategory : null,
        titleHtml: resolvedTitleHtml,
        validAudioUrl,
        validArtworkUrl,
        validArtworkFallbackUrl,
        explicitStartSec,
      })
    ) {
      return;
    }

    // If Chromecast is connected and playing an external/different audio session, either adopt
    // the live remote stream (when it's the exact same episode) or prompt before replacing it.
    if (
      !opts.forceReplaceCast &&
      chromecast.isConnected &&
      chromecast.hasActiveRemoteMedia &&
      chromecast.remoteMedia?.isExternal &&
      validAudioUrl
    ) {
      const remote = chromecast.remoteMedia;
      const sameAsRemote =
        (remote.mediaId !== null && remote.mediaId === opts.itemId) ||
        (remote.contentId !== null && remote.contentId === validAudioUrl);
      if (sameAsRemote) {
        this.#adoptRemoteCastEpisode({
          opts,
          src,
          feedId,
          mediaCategory,
          resolvedTitleHtml,
          validAudioUrl,
          validArtworkUrl,
          validArtworkFallbackUrl,
          explicitStartSec,
          remoteCurrentTime: remote.currentTime,
          remoteDuration: remote.duration,
          remoteIsPaused: remote.isPaused,
        });
        return;
      }
      this.#pendingPlayAfterCastConflict = opts;
      this.castConflict = {
        deviceName: chromecast.deviceName ?? 'Chromecast',
        remoteMedia: { ...remote },
        requestedTitle: opts.title,
        requestedSubtitle: opts.feed ?? null,
        reason: 'play',
      };
      return;
    }

    if (!audioQueue.loaded && typeof fetch === 'function') {
      void audioQueue.load();
    }

    // When confirming "Replace & cast now" for a track already loaded locally, hand it off to
    // Chromecast instead of toggling local <audio>.
    if (
      this.track?.itemId === opts.itemId &&
      opts.forceReplaceCast &&
      chromecast.isConnected &&
      !this.isCastingCurrentTrack &&
      validAudioUrl
    ) {
      if (explicitStartSec !== null) {
        this.track.currentTime = explicitStartSec;
      }
      void this.#castHandoff.loadCurrentTrack(explicitStartSec === null);
      return;
    }

    if (
      this.track?.itemId === opts.itemId &&
      this.#handleSameTrackAction({
        feedId,
        mediaCategory: hasExplicitEntryKind ? mediaCategory : null,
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
    // When Chromecast is playing unrelated external media, detach without stopping it.
    if (chromecast.isConnected && !validAudioUrl) {
      if (chromecast.hasActiveRemoteMedia && chromecast.remoteMedia?.isExternal) {
        toast.show('This audio has no public stream URL — switched to local playback.');
        chromecast.disconnect(false);
      } else {
        this.#castHandoff.disconnectIfNoPublicStream(validAudioUrl);
      }
    }

    this.#restoreSessionToken += 1;
    this.#returnFocusEl = opts.triggerEl ?? null;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#lastLocalPersistMs = 0;
    this.#progress.reset(opts.progress ?? 0);
    this.#userAdjustedRateForTrack = false;

    const isMusic = mediaCategory === 'music';
    const pref = isMusic ? null : feedPrefs.get(feedId);
    const effectiveRate = isMusic
      ? 1
      : clampPlaybackSpeed(pref?.custom_playback_speed ?? this.globalRate);
    this.rate = effectiveRate;

    const estDuration = opts.durationSeconds ?? 0;
    const { startSec, castImmediateIntroSkip } = this.#seek.planNewTrack({
      explicitStartSec,
      progress: opts.progress,
      estDuration,
      skipIntroSecs: isMusic ? 0 : (pref?.skip_intro_secs ?? 0),
      skipEndingSecs: isMusic ? 0 : (pref?.skip_ending_secs ?? 0),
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
      mediaCategory,
      currentTime: startSec,
      duration: estDuration,
      rate: effectiveRate,
    };
    this.#persistActiveTrack();

    if (
      !opts.skipAutoEnqueue &&
      !opts.isFinished &&
      !opts.isArchived &&
      typeof fetch === 'function'
    ) {
      void this.#autoEnqueueAtTopIfNeeded(opts.itemId);
    }

    if (!isMusic && feedId && !feedPrefs.loaded && typeof fetch === 'function') {
      void this.#hydrateFeedPrefsForTrack(opts.itemId, feedId);
    }

    if (chromecast.isConnected) {
      this.isPlaying = false;
      if (this.#audioEl) {
        this.#audioEl.src = src;
        this.#audioEl.playbackRate = this.rate;
        this.#volumeBoost.apply(this.#audioEl, isMusic ? null : (pref?.volume_boost ?? null));
      }
      if (castImmediateIntroSkip !== null) {
        this.#notifyIntroSkipped(opts.itemId, castImmediateIntroSkip);
      }
      void this.#castHandoff.loadCurrentTrack();
      this.#syncMediaSessionMetadata();
      return;
    }

    this.#syncMediaSessionMetadata();

    // `<audio>` is mounted unconditionally so we can invoke `.play()` synchronously within the
    // user gesture (preserving Safari/iOS autoplay without racing DOM mount).
    if (this.#audioEl) {
      this.#audioEl.src = src;
      this.#audioEl.playbackRate = this.rate;
      this.#volumeBoost.apply(this.#audioEl, isMusic ? null : (pref?.volume_boost ?? null));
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
    toast.show(
      `Up next: ${clampExcerpt(audioQueue.titlePlain[nextItem.id] ?? nextItem.title, 56)}`,
    );
    return true;
  }

  pause(): void {
    if (!this.track) return;
    if (this.isCastingCurrentTrack) {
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
    if (this.isCastingCurrentTrack) {
      chromecast.togglePlayPause();
      return;
    }
    if (this.#audioEl) {
      if (this.#audioEl.paused) {
        this.#startLocalPlayback();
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
    if (!this.track || this.track.feedId !== feedId || this.track.mediaCategory === 'music') {
      return;
    }
    const ct = this.isCastingCurrentTrack
      ? this.track.currentTime
      : (this.#audioEl?.currentTime ?? this.track.currentTime);
    const dur = this.isCastingCurrentTrack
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
    if (!this.track || this.track.feedId !== feedId || this.track.mediaCategory === 'music') {
      return;
    }
    this.#volumeBoost.apply(this.#audioEl, nextVolumeBoost);
  }

  setSpeed(speed: number, opts?: { rememberForPodcast?: boolean }): void {
    const clamped = clampPlaybackSpeed(speed);
    this.#userAdjustedRateForTrack = true;
    this.#applyRateLocally(clamped);

    if (this.track?.mediaCategory === 'music') {
      return;
    }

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
    if (this.isMusicTrack) return false;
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
    this.#applyRateLocally(this.globalRate);
    toast.show(`Using global default speed (${formatSpeedDisplay(this.globalRate)})`);
    return true;
  }

  async castCurrentTrack(): Promise<void> {
    await this.#castHandoff.requestCast();
  }

  seekBy(deltaSeconds: number): void {
    if (!this.track) return;
    this.#applyUserSeek((currentTime, duration) =>
      Math.max(0, Math.min(duration, currentTime + deltaSeconds)),
    );
  }

  seekTo(seconds: number): void {
    if (!this.track || !Number.isFinite(seconds)) return;
    this.#applyUserSeek((_, duration) =>
      Math.max(0, Math.min(Number.isFinite(duration) ? duration : Math.max(0, seconds), seconds)),
    );
  }

  handleSeeked(): void {
    if (!this.#audioEl || !this.track || this.isCastingCurrentTrack) {
      return;
    }
    const ct = this.#audioEl.currentTime;
    const dur = this.#audioEl.duration;
    if (this.#seek.consumeInternalSeekedIfMatched(ct)) {
      return;
    }
    if (Number.isFinite(ct) && Number.isFinite(dur) && dur > 0) {
      this.#restoreSessionToken += 1;
      this.track.currentTime = ct;
      this.#seek.updateSkipEndingBypass(ct, dur, this.activeSkipEndingSecs);
      this.#persistActiveTrack();
      this.#syncMediaSessionPositionState();
    }
  }

  stopIfMatches(ids: string | Iterable<string>): boolean {
    const activeId = this.track?.itemId;
    if (!activeId) return false;
    if (typeof ids === 'string') {
      if (activeId !== ids) return false;
    } else {
      let matched = false;
      for (const id of ids) {
        if (id === activeId) {
          matched = true;
          break;
        }
      }
      if (!matched) return false;
    }
    this.close({ flush: false });
    return true;
  }

  close(opts?: { flush?: boolean }): void {
    if (this.track && opts?.flush !== false) {
      this.flushProgress(true);
    }
    if (this.isCastingCurrentTrack) {
      chromecast.stopMedia();
    }
    this.#castHandoff.markOwnsActiveCastSession(false);
    this.castConflict = null;
    this.#pendingPlayAfterCastConflict = null;
    this.#closing = true;
    this.#restoreSessionToken += 1;
    this.track = null;
    this.isPlaying = false;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#lastLocalPersistMs = 0;
    this.#userAdjustedRateForTrack = false;
    this.#seek.resetAll();
    if (this.#audioEl) {
      this.#audioEl.pause();
      this.#volumeBoost.apply(this.#audioEl, null);
      this.#audioEl.removeAttribute('src');
      this.#audioEl.load();
    }
    this.#closing = false;
    this.#syncMediaSessionMetadata();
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
    if (this.isCastingCurrentTrack) return;
    if (!Number.isFinite(this.#audioEl.duration) || this.#audioEl.duration <= 0) return;

    this.track.duration = this.#audioEl.duration;
    const action = this.#seek.resolveLocalLoadedMetadata(this.#audioEl.duration);
    if (action.kind === 'seek') {
      this.#audioEl.currentTime = action.targetSec;
      this.track.currentTime = action.targetSec;
      this.#seek.updateSkipEndingBypass(
        action.targetSec,
        this.#audioEl.duration,
        this.activeSkipEndingSecs,
      );
    } else if (action.kind === 'intro') {
      this.#applyInternalIntroSeek(action.targetSec);
    } else if (action.kind === 'intro_noop') {
      this.track.currentTime = this.#audioEl.currentTime;
    }
    this.#persistActiveTrack({ bumpSavedAt: this.isPlaying || action.kind === 'intro' });
    this.#syncMediaSessionPositionState();
  }

  handlePlay(): void {
    if (!this.track) return;
    // If OS media keys start the hidden local <audio> while Cast is connected, keep local paused
    // and route playback to Chromecast instead.
    if (this.isCastingCurrentTrack) {
      this.#pauseLocalAudioSilently();
      if (chromecast.isPaused) {
        chromecast.togglePlayPause();
      }
      return;
    }
    this.#restoreSessionToken += 1;
    this.isPlaying = true;
    this.errorMessage = null;
    this.#syncMediaSessionPlaybackState();
    this.#syncMediaSessionPositionState();
  }

  handlePause(): void {
    if (this.#closing || this.#suppressLocalPause || !this.track) return;
    if (this.isCastingCurrentTrack) return;
    this.isPlaying = false;
    this.#syncMediaSessionPlaybackState();
    this.#syncMediaSessionPositionState();
    this.flushProgress(false);
    this.#persistActiveTrack();
  }

  handleTimeUpdate(): void {
    if (!this.#audioEl || !this.track || this.isCastingCurrentTrack) return;
    this.#recordPlaybackProgress(this.#audioEl.currentTime, this.#audioEl.duration);
  }

  handleVolumeChange(): void {
    this.#volumeBoost.handleVolumeChange(this.#audioEl);
  }

  handleEnded(): void {
    if (this.isCastingCurrentTrack) return;
    this.isPlaying = false;
    this.#syncMediaSessionPlaybackState();
    if (this.track) {
      const finishedId = this.track.itemId;
      const wasQueued = audioQueue.has(finishedId);
      this.#markFinishedFromAudio(finishedId, { wasQueued });
      this.#advanceOnEpisodeEnded(finishedId);
    }
  }

  handleError(): void {
    if (this.#closing || !this.track || this.isCastingCurrentTrack) return;
    this.isPlaying = false;
    this.errorMessage = 'Audio stream failed to load. Open the episode to listen directly.';
    this.#syncMediaSessionPlaybackState();
  }

  flushProgress(keepalive: boolean, overrideTime?: number, overrideDuration?: number): void {
    if (!this.track) return;
    if (this.#autoFinishSentFor === this.track.itemId) return;

    const { currentTime, duration } = resolveEffectiveDurationAndTime({
      overrideTime,
      overrideDuration,
      isCasting: this.isCastingCurrentTrack,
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

  syncMediaSessionTransport(): void {
    this.#mediaSession.syncTransportHandlers(
      this.track !== null,
      this.track?.mediaCategory ?? 'spoken_word',
      this.hasNextQueued,
      this.#mediaSessionActions,
    );
  }

  async #autoEnqueueAtTopIfNeeded(itemId: string): Promise<void> {
    if (!audioQueue.loaded) {
      await audioQueue.load();
    }
    if (!audioQueue.loaded) return;
    if (this.track?.itemId !== itemId) return;
    if (audioQueue.has(itemId)) return;
    await audioQueue.add(itemId, 'top', null, { silent: true });
  }

  #persistActiveTrack(opts?: { bumpSavedAt?: boolean; savedAtMs?: number }): void {
    if (!this.track) return;
    const bump = opts?.bumpSavedAt !== false;
    let stampedAt: number | undefined;
    if (
      typeof opts?.savedAtMs === 'number' &&
      Number.isFinite(opts.savedAtMs) &&
      opts.savedAtMs > 0
    ) {
      stampedAt = opts.savedAtMs;
    } else if (bump) {
      stampedAt = Date.now();
    } else {
      const existing =
        this.track.savedAtMs ??
        (this.#lastLocalPersistMs > 0 ? this.#lastLocalPersistMs : undefined);
      stampedAt = existing;
    }
    if (stampedAt !== undefined) {
      this.track.savedAtMs = stampedAt;
      this.#lastLocalPersistMs = stampedAt;
      persistTrack(this.track, stampedAt);
    } else {
      persistTrack(this.track, null);
    }
  }

  async #reconcileRestoredTrack(
    expectedItemId: string,
    expectedToken: number,
    savedAtMs?: number,
  ): Promise<void> {
    try {
      const payload = await endpoints.items.reader(expectedItemId, { edition: 'exact' });
      if (
        this.#restoreSessionToken !== expectedToken ||
        this.track?.itemId !== expectedItemId ||
        this.isPlaying
      ) {
        return;
      }
      const item = payload?.detail;
      if (!item) return;
      if (item.is_finished === true) {
        this.close({ flush: false });
        return;
      }
      const serverUpdatedMs = item.interaction_updated_at
        ? Date.parse(item.interaction_updated_at)
        : Number.NaN;
      const localSavedMs =
        typeof savedAtMs === 'number' && Number.isFinite(savedAtMs) ? savedAtMs : 0;
      const serverIsStrictlyNewer =
        Number.isFinite(serverUpdatedMs) && serverUpdatedMs > localSavedMs + RESTORE_SYNC_GRACE_MS;
      if (!serverIsStrictlyNewer) return;

      const effectiveDuration =
        this.track.duration > 0 ? this.track.duration : (item.duration ?? 0);
      const serverProgress = Number.isFinite(item.read_progress)
        ? Math.max(0, Math.min(1, item.read_progress))
        : 0;
      const localProgress =
        effectiveDuration > 0
          ? Math.max(0, Math.min(1, this.track.currentTime / effectiveDuration))
          : 0;
      if (Math.abs(serverProgress - localProgress) < RESTORE_PROGRESS_EPSILON) return;

      if (serverProgress >= READER_AUTO_READ_THRESHOLD) {
        this.close({ flush: false });
        return;
      }
      if (effectiveDuration <= 0) return;

      const nextTime = serverProgress * effectiveDuration;
      this.track.currentTime = nextTime;
      this.track.duration = effectiveDuration;
      const skipEndingSecs = this.isMusicTrack
        ? 0
        : this.activeFeedPref
          ? this.activeFeedPref.skip_ending_secs
          : null;
      this.#seek.resetForRestore(nextTime, effectiveDuration, skipEndingSecs);
      if (this.#audioEl && this.#audioEl.readyState >= 1) {
        this.#seek.clearPendingSeek();
        this.#seek.markExpectedInternalSeek(nextTime);
        this.#audioEl.currentTime = nextTime;
      }
      this.#persistActiveTrack({ savedAtMs: serverUpdatedMs });
      this.#syncMediaSessionPositionState();
    } catch (err) {
      if (
        err instanceof ApiError &&
        err.status === 404 &&
        this.#restoreSessionToken === expectedToken &&
        this.track?.itemId === expectedItemId &&
        !this.isPlaying
      ) {
        this.close({ flush: false });
      }
      // Preserve locally restored track intact on transient/offline errors.
    }
  }

  async #hydrateRestoredOutroBypass(expectedItemId: string, feedId: string): Promise<void> {
    await feedPrefs.load();
    if (this.track?.itemId !== expectedItemId || this.track.mediaCategory === 'music') return;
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

  #applyUserSeek(computeTarget: (currentTime: number, duration: number) => number): void {
    if (!this.track) return;
    this.#restoreSessionToken += 1;
    this.#seek.clearPendingIntroAndRestored();
    if (this.isCastingCurrentTrack) {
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
      this.#persistActiveTrack();
      this.#syncMediaSessionPositionState();
      return;
    }
    if (!this.#audioEl) return;
    if (this.#audioEl.readyState < 1 || this.#seek.hasPendingSeek) {
      const dur = this.track.duration > 0 ? this.track.duration : Infinity;
      const target = computeTarget(this.track.currentTime, dur);
      if (this.#audioEl.readyState >= 1) {
        this.#audioEl.currentTime = target;
        this.track.currentTime = target;
        this.#seek.onUserSeek(target, dur, this.activeSkipEndingSecs);
        this.#persistActiveTrack();
      } else {
        this.#deferExplicitSeek(target);
      }
      this.#syncMediaSessionPositionState();
      return;
    }
    const dur = Number.isFinite(this.#audioEl.duration) ? this.#audioEl.duration : Infinity;
    const target = computeTarget(this.#audioEl.currentTime, dur);
    this.#audioEl.currentTime = target;
    this.track.currentTime = target;
    this.#seek.onUserSeek(target, dur, this.activeSkipEndingSecs);
    this.#persistActiveTrack();
    this.#syncMediaSessionPositionState();
  }

  #deferExplicitSeek(targetSec: number): void {
    if (!this.track) return;
    this.#restoreSessionToken += 1;
    this.track.currentTime = targetSec;
    this.#seek.deferExplicitSeek(targetSec, this.track.duration, this.activeSkipEndingSecs);
    this.#persistActiveTrack();
  }

  #adoptRemoteCastEpisode(params: {
    opts: PlayOrToggleOpts;
    src: string;
    feedId: string | null;
    mediaCategory: AudioMediaCategory;
    resolvedTitleHtml: string | null;
    validAudioUrl: string;
    validArtworkUrl: string | null;
    validArtworkFallbackUrl: string | null;
    explicitStartSec: number | null;
    remoteCurrentTime: number;
    remoteDuration: number;
    remoteIsPaused: boolean;
  }): void {
    const { opts } = params;
    if (this.track && this.track.itemId !== opts.itemId) {
      this.flushProgress(true);
    }
    const isMusic = params.mediaCategory === 'music';
    const pref = isMusic ? null : feedPrefs.get(params.feedId);
    const effectiveRate = isMusic
      ? 1
      : clampPlaybackSpeed(pref?.custom_playback_speed ?? this.globalRate);
    this.rate = effectiveRate;
    this.#restoreSessionToken += 1;
    this.#returnFocusEl = opts.triggerEl ?? null;
    this.errorMessage = null;
    this.#autoFinishSentFor = null;
    this.#userAdjustedRateForTrack = false;
    const estDuration =
      params.remoteDuration > 0 ? params.remoteDuration : (opts.durationSeconds ?? 0);
    const livePos =
      params.explicitStartSec !== null
        ? params.explicitStartSec
        : Math.max(0, params.remoteCurrentTime);
    this.#progress.reset(estDuration > 0 && livePos > 0 ? Math.min(1, livePos / estDuration) : 0);
    this.#pauseLocalAudioSilently();
    this.track = {
      itemId: opts.itemId,
      feedId: params.feedId,
      title: opts.title,
      titleHtml: params.resolvedTitleHtml,
      feed: opts.feed ?? '',
      src: params.src,
      audioUrl: params.validAudioUrl,
      artworkUrl: params.validArtworkUrl,
      artworkFallbackUrl: params.validArtworkFallbackUrl,
      mediaCategory: params.mediaCategory,
      currentTime: livePos,
      duration: estDuration,
      rate: effectiveRate,
    };
    this.#persistActiveTrack();
    chromecast.claimRemoteMedia(opts.itemId, params.validAudioUrl);
    this.#castHandoff.markOwnsActiveCastSession(true);
    if (params.explicitStartSec !== null) {
      chromecast.seekTo(params.explicitStartSec);
    }
    this.isPlaying = !params.remoteIsPaused;
    this.#syncMediaSessionMetadata();
    this.#syncMediaSessionPlaybackState();
    this.#syncMediaSessionPositionState();
  }

  #handleSameTrackAction(opts: {
    feedId: string | null;
    mediaCategory: AudioMediaCategory | null;
    titleHtml: string | null;
    validAudioUrl: string | null;
    validArtworkUrl: string | null;
    validArtworkFallbackUrl: string | null;
    explicitStartSec: number | null;
  }): boolean {
    if (!this.track) return false;
    if (opts.mediaCategory && this.track.mediaCategory !== opts.mediaCategory) {
      this.track.mediaCategory = opts.mediaCategory;
      if (this.#audioEl) {
        this.#volumeBoost.apply(this.#audioEl, this.activeVolumeBoost);
      }
      this.#persistActiveTrack({ bumpSavedAt: this.isPlaying });
      this.#syncMediaSessionMetadata();
    }
    if (opts.feedId && !this.track.feedId) {
      this.track.feedId = opts.feedId;
      this.#persistActiveTrack({ bumpSavedAt: this.isPlaying });
    }
    if (opts.titleHtml && !this.track.titleHtml) {
      this.track.titleHtml = opts.titleHtml;
    }
    if (opts.validAudioUrl && !this.track.audioUrl) {
      this.track.audioUrl = opts.validAudioUrl;
      this.#persistActiveTrack({ bumpSavedAt: this.isPlaying });
    }
    if (opts.validArtworkUrl && !this.track.artworkUrl) {
      this.track.artworkUrl = opts.validArtworkUrl;
      this.#persistActiveTrack({ bumpSavedAt: this.isPlaying });
      this.#syncMediaSessionMetadata();
    }
    if (
      opts.validArtworkFallbackUrl &&
      !this.track.artworkFallbackUrl &&
      opts.validArtworkFallbackUrl !== this.track.artworkUrl
    ) {
      this.track.artworkFallbackUrl = opts.validArtworkFallbackUrl;
      this.#persistActiveTrack({ bumpSavedAt: this.isPlaying });
      this.#syncMediaSessionMetadata();
    }
    if (opts.explicitStartSec !== null) {
      this.#restoreSessionToken += 1;
      this.#seek.clearPendingIntro();
      if (this.isCastingCurrentTrack) {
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
          this.#deferExplicitSeek(opts.explicitStartSec);
        }
        if (this.#audioEl.paused) {
          this.#startLocalPlayback();
        }
        return true;
      }
      this.#deferExplicitSeek(opts.explicitStartSec);
      return true;
    }
    if (this.isCastingCurrentTrack) {
      chromecast.togglePlayPause();
      return true;
    }
    if (this.#audioEl) {
      if (this.#audioEl.paused) {
        this.#startLocalPlayback();
      } else {
        this.#audioEl.pause();
      }
      return true;
    }
    return false;
  }

  async #hydrateFeedPrefsForTrack(expectedItemId: string, feedId: string): Promise<void> {
    await feedPrefs.load();
    if (this.track?.itemId !== expectedItemId || this.track.mediaCategory === 'music') return;
    const pref = feedPrefs.get(feedId);
    if (!pref) return;

    if (pref.custom_playback_speed != null && !this.#userAdjustedRateForTrack) {
      this.#applyRateLocally(pref.custom_playback_speed);
    }
    this.#volumeBoost.apply(this.#audioEl, pref.volume_boost);

    const currentPos = this.isCastingCurrentTrack
      ? this.track.currentTime
      : (this.#audioEl?.currentTime ?? this.track.currentTime);
    const knownDur = this.isCastingCurrentTrack
      ? this.track.duration || chromecast.duration
      : this.#audioEl && Number.isFinite(this.#audioEl.duration) && this.#audioEl.duration > 0
        ? this.#audioEl.duration
        : 0;
    const target = this.#seek.resolveLateHydratedIntro(pref.skip_intro_secs, currentPos, knownDur);
    if (target !== null) {
      this.#applyInternalIntroSeek(target);
    }
  }

  #startLocalPlayback(): void {
    if (!this.#audioEl) return;
    this.#restoreSessionToken += 1;
    this.errorMessage = null;
    this.#audioEl.play().catch(() => {
      this.errorMessage = 'Playback could not start — press Play or open the episode.';
    });
  }

  #pauseLocalAudioSilently(): void {
    if (!this.#audioEl || this.#audioEl.paused) return;
    this.#suppressLocalPause = true;
    this.#audioEl.pause();
    this.#suppressLocalPause = false;
  }

  #applyRateLocally(next: number): void {
    const clamped = clampPlaybackSpeed(next);
    this.rate = clamped;
    if (this.track) {
      this.track.rate = clamped;
      this.#persistActiveTrack({ bumpSavedAt: this.isPlaying });
    }
    if (this.#audioEl) {
      this.#audioEl.playbackRate = clamped;
    }
    this.#castHandoff.syncPlaybackRate(clamped);
    this.#syncMediaSessionPositionState();
  }

  #notifyIntroSkipped(itemId: string, introSec: number): void {
    showIntroSkippedToast(introSec, () => {
      if (this.track?.itemId === itemId) {
        this.seekTo(0);
      }
    });
  }

  #applyInternalIntroSeek(targetSec: number): void {
    if (!this.track) return;
    const itemId = this.track.itemId;
    if (this.isCastingCurrentTrack) {
      this.track.currentTime = targetSec;
      chromecast.seekTo(targetSec);
      this.#persistActiveTrack();
      this.#syncMediaSessionPositionState();
      this.#notifyIntroSkipped(itemId, targetSec);
      return;
    }
    if (this.#audioEl) {
      this.#seek.markExpectedInternalSeek(targetSec);
      this.#audioEl.currentTime = targetSec;
    }
    this.track.currentTime = targetSec;
    this.#persistActiveTrack();
    this.#syncMediaSessionPositionState();
    this.#notifyIntroSkipped(itemId, targetSec);
  }

  #recordPlaybackProgress(ct: number, dur: number): void {
    if (!this.track) return;
    const prevDuration = this.track.duration;
    const hadDuration = prevDuration > 0;
    this.track.currentTime = ct;
    if (!Number.isFinite(dur) || dur <= 0) return;

    this.track.duration = dur;
    if (!hadDuration || Math.abs(prevDuration - dur) >= 1) {
      this.#syncMediaSessionPositionState();
    }
    const skipEndingSecs = this.activeSkipEndingSecs;
    this.#seek.applyRestoredOutroCheckOnProgress(dur, skipEndingSecs);
    if (
      this.#autoFinishSentFor !== this.track.itemId &&
      this.#seek.shouldTriggerOutro(ct, dur, skipEndingSecs)
    ) {
      this.#handleSkipEndingTriggered(this.track.itemId, skipEndingSecs);
      return;
    }

    const frac = Math.max(0, Math.min(1, ct / dur));
    if (frac >= READER_AUTO_READ_THRESHOLD) {
      if (this.#autoFinishSentFor !== this.track.itemId) {
        this.#markFinishedFromAudio(this.track.itemId);
      }
      return;
    }
    const reported = this.#progress.reportPeriodic(this.track.itemId, frac, false);
    const now = Date.now();
    if (reported || now - this.#lastLocalPersistMs >= LOCAL_PERSIST_INTERVAL_MS) {
      this.#persistActiveTrack({ savedAtMs: now });
    }
  }

  async #undoAutoFinishedEpisode(itemId: string, wasQueued: boolean): Promise<void> {
    await undoAutoFinishedPodcastEpisode({
      itemId,
      wasQueued,
      onBeforeUnfinish: () => {
        if (this.#autoFinishSentFor === itemId) {
          this.#autoFinishSentFor = null;
        }
        if (this.track?.itemId === itemId) {
          this.#seek.bypassSkipEnding();
          this.#persistActiveTrack();
        }
      },
    });
  }

  #handleSkipEndingTriggered(finishedId: string, skipEndingSecs: number): void {
    const wasQueued = audioQueue.has(finishedId);
    const nextItem = audioQueue.nextAfter(finishedId);
    this.#markFinishedFromAudio(finishedId, { suppressToast: true, wasQueued });
    if (wasQueued) {
      void audioQueue.remove(finishedId, { silent: true });
    }
    const onUndo = () => this.#undoAutoFinishedEpisode(finishedId, wasQueued);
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
    if (this.isCastingCurrentTrack) {
      chromecast.stopMedia();
    } else {
      this.#pauseLocalAudioSilently();
    }
    clearPersistedTrack();
    this.#syncMediaSessionPlaybackState();
    this.#syncMediaSessionPositionState();
    showOutroSkippedToast({ skipEndingSecs, onUndo });
  }

  #advanceOnEpisodeEnded(finishedId: string): void {
    const nextItem = audioQueue.nextAfter(finishedId);
    if (audioQueue.has(finishedId)) {
      void audioQueue.remove(finishedId, { silent: true });
    }
    if (nextItem && nextItem.id !== finishedId) {
      this.playItem(nextItem);
      toast.show(
        `Up next: ${clampExcerpt(audioQueue.titlePlain[nextItem.id] ?? nextItem.title, 56)}`,
      );
      return;
    }
    clearPersistedTrack();
  }

  #markFinishedFromAudio(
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
        onUndo: () => this.#undoAutoFinishedEpisode(itemId, wasQueued),
      });
    }
  }

  #resume(): void {
    if (!this.track) return;
    if (this.isCastingCurrentTrack) {
      if (chromecast.isPaused || !this.isPlaying) {
        chromecast.togglePlayPause();
      }
      return;
    }
    if (this.#audioEl && this.#audioEl.paused) {
      this.#startLocalPlayback();
    }
  }

  #currentMediaPositionInput() {
    return {
      track: this.track,
      isCasting: this.isCastingCurrentTrack,
      castDuration: chromecast.duration,
      audioEl: this.#audioEl,
      rate: this.rate,
    };
  }

  #syncMediaSessionMetadata(): void {
    this.#mediaSession.syncMetadata({
      track: this.track,
      isPlaying: this.isPlaying,
      hasNextQueued: this.hasNextQueued,
      positionInput: this.#currentMediaPositionInput(),
      actions: this.#mediaSessionActions,
    });
  }

  #syncMediaSessionPlaybackState(): void {
    this.#mediaSession.syncPlaybackState(this.track !== null, this.isPlaying);
  }

  #syncMediaSessionPositionState(): void {
    this.#mediaSession.syncPositionState(this.#currentMediaPositionInput());
  }
}

export const player = new AudioPlayerStore();
