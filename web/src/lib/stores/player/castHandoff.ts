import {
  chromecast,
  type CastRemoteMedia,
  type ChromecastHooks,
} from '../../cast/chromecast.svelte';
import { safeHttpHref } from '../../utils/urlSecurity';
import { audioQueue } from '../audioQueue.svelte';
import { toast } from '../toast.svelte';
import { clampCastPlaybackRate, type PlaybackSeekController } from './playbackPlan';
import { persistTrack, syncAudioElementSource, type AudioTrack } from './storage';

export interface PendingCastAudioConflict {
  deviceName: string;
  remoteMedia: CastRemoteMedia;
  requestedTitle: string;
  requestedSubtitle: string | null;
  reason: 'connect' | 'play';
}

export interface CastBackend {
  readonly isConnected: boolean;
  readonly deviceName?: string | null;
  readonly duration: number;
  readonly remoteMedia?: CastRemoteMedia | null;
  readonly hasActiveRemoteMedia?: boolean;
  setHooks(hooks: ChromecastHooks): void;
  requestCast(): Promise<boolean>;
  loadMedia(opts: {
    itemId?: string | null;
    audioUrl: string;
    title: string;
    subtitle?: string;
    artworkUrl?: string | null;
    currentTime?: number;
    playbackRate?: number;
    autoplay?: boolean;
  }): Promise<boolean>;
  claimRemoteMedia?(mediaId: string | null, contentId: string | null): void;
  seekTo(seconds: number): void;
  setPlaybackRate(rate: number): void;
  disconnect(stopCasting?: boolean): void;
}

export interface CastHandoffHost {
  getTrack: () => AudioTrack | null;
  getAudioEl: () => HTMLAudioElement | null;
  getRate: () => number;
  getIsPlaying?: () => boolean;
  isAutoFinishSentFor: (itemId: string) => boolean;
  setPlaying: (playing: boolean) => void;
  setCastingCurrentTrack?: (casting: boolean) => void;
  clearError: () => void;
  pauseLocalAudioSilently: () => void;
  flushProgress: (keepalive: boolean, overrideTime?: number, overrideDuration?: number) => void;
  recordPlaybackProgress: (currentTime: number, duration: number) => void;
  notifyIntroSkipped: (itemId: string, introSec: number) => void;
  handleEpisodeEnded: (finishedId: string, wasQueued: boolean) => void;
  syncMediaSessionPlaybackState: () => void;
  syncMediaSessionPositionState: () => void;
  onCastConflict?: (conflict: PendingCastAudioConflict | null) => void;
  seek: PlaybackSeekController;
}

/**
 * Coordinates local `<audio>` ↔ Chromecast session handoff, remote time/play-state/ended
 * events, playback rate sync, external-session conflict detection, and safe local resumption
 * on Cast disconnect.
 */
export class PlayerCastHandoff {
  readonly #host: CastHandoffHost;
  readonly #cast: CastBackend;
  #loadGen = 0;
  #connectRequestedForTrack = false;
  #ownsActiveCastSession = false;

  constructor(host: CastHandoffHost, cast: CastBackend = chromecast) {
    this.#host = host;
    this.#cast = cast;
  }

  get isExternalMediaBlockingTrack(): boolean {
    if (!this.#cast.isConnected) return false;
    const remote = this.#cast.remoteMedia ?? null;
    return Boolean(remote && remote.playerState !== 'IDLE' && remote.isExternal);
  }

  get ownsActiveCastSession(): boolean {
    return this.#ownsActiveCastSession && this.#cast.isConnected;
  }

  markOwnsActiveCastSession(owns: boolean): void {
    this.#ownsActiveCastSession = owns;
    this.#host.setCastingCurrentTrack?.(owns);
  }

  matchesTrack(remote: CastRemoteMedia | null | undefined, track: AudioTrack | null): boolean {
    if (!remote || !track) return false;
    if (remote.mediaId && remote.mediaId === track.itemId) return true;
    if (remote.contentId && track.audioUrl && remote.contentId === track.audioUrl) return true;
    return false;
  }

  bindHooks(): void {
    this.#cast.setHooks({
      onConnected: (deviceName, existingMedia) => {
        const requestedForTrack = this.#connectRequestedForTrack;
        this.#connectRequestedForTrack = false;
        const track = this.#host.getTrack();
        const hasActiveExisting = Boolean(existingMedia && existingMedia.playerState !== 'IDLE');

        if (hasActiveExisting && existingMedia) {
          if (track && this.matchesTrack(existingMedia, track)) {
            this.#cast.claimRemoteMedia?.(track.itemId, track.audioUrl);
            this.markOwnsActiveCastSession(true);
            this.#host.pauseLocalAudioSilently();
            if (existingMedia.currentTime > 0) {
              track.currentTime = existingMedia.currentTime;
            }
            if (existingMedia.duration > 0) {
              track.duration = existingMedia.duration;
            }
            this.#host.setPlaying(!existingMedia.isPaused);
            this.#host.syncMediaSessionPlaybackState();
            this.#host.syncMediaSessionPositionState();
            return;
          }
          this.markOwnsActiveCastSession(false);
          if (track && requestedForTrack) {
            this.#host.onCastConflict?.({
              deviceName,
              remoteMedia: { ...existingMedia },
              requestedTitle: track.title,
              requestedSubtitle: track.feed || null,
              reason: 'connect',
            });
            return;
          }
          // Connected from Cast modal or resumed an existing remote session without requesting
          // to replace it: leave existing Chromecast audio untouched.
          return;
        }

        // Only auto-load the current local track when the user explicitly clicked Cast on the
        // player bar, or local audio is actively playing right now. Connecting passively via
        // CastModal with a paused restored episode should NOT auto-blast it out loud.
        const isLocallyPlaying = this.#host.getIsPlaying?.() ?? true;
        if (track && (requestedForTrack || isLocallyPlaying)) {
          void this.loadCurrentTrack(true);
        } else {
          this.markOwnsActiveCastSession(false);
        }
      },
      onDisconnected: (lastTime, wasExternal) => {
        const wasOwning = this.#ownsActiveCastSession;
        this.#connectRequestedForTrack = false;
        this.markOwnsActiveCastSession(false);
        this.#host.onCastConflict?.(null);
        if (!wasExternal && wasOwning) {
          this.#handleDisconnected(lastTime);
        }
      },
      onRemoteMediaChanged: (media) => {
        if (media && media.isExternal && this.#ownsActiveCastSession) {
          this.markOwnsActiveCastSession(false);
          this.#host.setPlaying(false);
          this.#host.syncMediaSessionPlaybackState();
        }
      },
      onTimeUpdate: (ct, dur) => {
        if (!this.#ownsActiveCastSession || this.isExternalMediaBlockingTrack) return;
        this.#handleTimeUpdate(ct, dur);
      },
      onPlayStateChange: (playing) => {
        if (!this.#ownsActiveCastSession || this.isExternalMediaBlockingTrack) return;
        this.#handlePlayStateChange(playing);
      },
      onMediaEnded: () => {
        if (!this.#ownsActiveCastSession || this.isExternalMediaBlockingTrack) return;
        this.#handleMediaEnded();
      },
    });
  }

  async requestCast(): Promise<void> {
    const current = this.#host.getTrack();
    if (!current) return;
    if (!current.audioUrl) {
      toast.show('This audio has no public stream URL to cast.', { isError: true });
      return;
    }
    if (this.#cast.isConnected && this.isExternalMediaBlockingTrack && this.#cast.remoteMedia) {
      this.#host.onCastConflict?.({
        deviceName: this.#cast.deviceName ?? 'Chromecast',
        remoteMedia: { ...this.#cast.remoteMedia },
        requestedTitle: current.title,
        requestedSubtitle: current.feed || null,
        reason: 'connect',
      });
      return;
    }
    if (this.#cast.isConnected && !this.#ownsActiveCastSession) {
      await this.loadCurrentTrack(true);
      return;
    }
    this.#connectRequestedForTrack = true;
    try {
      const ok = await this.#cast.requestCast();
      if (!ok && !this.#cast.isConnected) {
        this.#connectRequestedForTrack = false;
      }
    } catch {
      this.#connectRequestedForTrack = false;
    }
  }

  disconnectIfNoPublicStream(validAudioUrl: string | null): boolean {
    if (!this.#cast.isConnected || validAudioUrl) {
      return false;
    }
    this.#loadGen += 1;
    const stopDevice = this.#ownsActiveCastSession;
    this.markOwnsActiveCastSession(false);
    toast.show('This audio has no public stream URL — switched to local playback.');
    this.#cast.disconnect(stopDevice);
    return true;
  }

  syncPlaybackRate(rate: number): void {
    if (
      this.#cast.isConnected &&
      this.#ownsActiveCastSession &&
      !this.isExternalMediaBlockingTrack
    ) {
      this.#cast.setPlaybackRate(clampCastPlaybackRate(rate));
    }
  }

  async loadCurrentTrack(syncFromLocalAudio = false): Promise<void> {
    const current = this.#host.getTrack();
    if (!current) return;
    if (!current.audioUrl) {
      toast.show('This audio has no public stream URL to cast.', { isError: true });
      return;
    }

    const loadGen = ++this.#loadGen;
    const expectedItemId = current.itemId;
    const audioEl = this.#host.getAudioEl();

    // When handing off active local playback to Cast, capture local time/duration and pause
    // local <audio> without closing the track. When switching tracks while already casting,
    // never read stale `audioEl.currentTime` from the previous episode.
    if (audioEl) {
      if (syncFromLocalAudio) {
        if (Number.isFinite(audioEl.currentTime) && audioEl.currentTime > 0) {
          current.currentTime = audioEl.currentTime;
        }
        if (Number.isFinite(audioEl.duration) && audioEl.duration > 0) {
          current.duration = audioEl.duration;
        }
      }
      this.#host.pauseLocalAudioSilently();
    }

    this.#host.clearError();
    this.#host.onCastConflict?.(null);
    this.markOwnsActiveCastSession(true);
    const loaded = await this.#cast.loadMedia({
      itemId: current.itemId,
      audioUrl: current.audioUrl,
      title: current.title,
      subtitle: current.feed,
      artworkUrl: safeHttpHref(current.artworkUrl) ?? safeHttpHref(current.artworkFallbackUrl),
      currentTime: current.currentTime,
      playbackRate: clampCastPlaybackRate(this.#host.getRate()),
    });
    const activeTrack = this.#host.getTrack();
    if (
      loadGen !== this.#loadGen ||
      !this.#cast.isConnected ||
      activeTrack?.itemId !== expectedItemId
    ) {
      return;
    }
    if (loaded) {
      this.markOwnsActiveCastSession(true);
      this.#host.setPlaying(true);
      persistTrack(activeTrack);
    } else {
      this.markOwnsActiveCastSession(false);
      this.#host.setPlaying(false);
    }
    this.#host.syncMediaSessionPlaybackState();
    this.#host.syncMediaSessionPositionState();
  }

  #handleTimeUpdate(ct: number, dur: number): void {
    const track = this.#host.getTrack();
    if (!track || !this.#cast.isConnected) return;
    if (ct === 0 && this.#host.isAutoFinishSentFor(track.itemId)) return;
    const hasReportedDuration = Number.isFinite(dur) && dur > 0;
    const effectiveDur = hasReportedDuration ? dur : track.duration;
    const pendingAction = this.#host.seek.resolveCastUpdate(
      ct,
      effectiveDur,
      hasReportedDuration ? dur : null,
    );
    if (pendingAction.kind !== 'none') {
      track.duration = effectiveDur;
      if (pendingAction.kind === 'seek') {
        track.currentTime = pendingAction.targetSec;
        this.#cast.seekTo(pendingAction.targetSec);
        persistTrack(track);
        this.#host.syncMediaSessionPositionState();
        if (pendingAction.clearSkipIntro) {
          this.#host.notifyIntroSkipped(track.itemId, pendingAction.targetSec);
        }
        return;
      }
    }
    this.#host.recordPlaybackProgress(ct, effectiveDur);
  }

  #handlePlayStateChange(playing: boolean): void {
    const track = this.#host.getTrack();
    if (!track || !this.#cast.isConnected) return;
    this.#host.setPlaying(playing);
    this.#host.syncMediaSessionPlaybackState();
    this.#host.syncMediaSessionPositionState();
    if (!playing && !this.#host.isAutoFinishSentFor(track.itemId)) {
      this.#host.flushProgress(false);
      persistTrack(track);
    }
  }

  #handleMediaEnded(): void {
    const track = this.#host.getTrack();
    if (!track || !this.#cast.isConnected) return;
    const finishedId = track.itemId;
    const wasQueued = audioQueue.has(finishedId);
    this.#host.setPlaying(false);
    this.#host.syncMediaSessionPlaybackState();
    this.#host.handleEpisodeEnded(finishedId, wasQueued);
  }

  #handleDisconnected(lastTime: number): void {
    this.#loadGen += 1;
    const track = this.#host.getTrack();
    if (!track) return;
    // If Cast was playing external media unrelated to our local track, do not overwrite local
    // track position or flush external playback time against our local episode.
    if (this.#cast.remoteMedia?.isExternal) return;
    const resumeTime = Number.isFinite(lastTime) && lastTime > 0 ? lastTime : track.currentTime;
    const knownDuration = track.duration > 0 ? track.duration : this.#cast.duration;
    track.currentTime = resumeTime;
    if (knownDuration > 0) {
      track.duration = knownDuration;
    }
    this.#host.setPlaying(false);
    // Explicitly pass the Cast resumeTime and duration so we never flush stale local audioEl.currentTime.
    this.#host.flushProgress(false, resumeTime, knownDuration);
    persistTrack(track);

    const audioEl = this.#host.getAudioEl();
    if (audioEl) {
      const changedSrc = syncAudioElementSource(audioEl, track, this.#host.getRate());
      if (changedSrc || audioEl.readyState < 1) {
        this.#host.seek.setResumeSeekOnCastDisconnect(resumeTime);
      } else {
        const dur = Number.isFinite(audioEl.duration) ? audioEl.duration : Infinity;
        const target = Math.min(resumeTime, Math.max(0, dur - 1));
        this.#host.seek.markExpectedInternalSeek(target);
        audioEl.currentTime = target;
      }
    }
    this.#host.syncMediaSessionPlaybackState();
    this.#host.syncMediaSessionPositionState();
  }
}
