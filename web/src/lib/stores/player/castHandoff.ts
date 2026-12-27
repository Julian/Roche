import { chromecast, type ChromecastHooks } from '../../cast/chromecast.svelte';
import { safeHttpHref } from '../../utils/urlSecurity';
import { audioQueue } from '../audioQueue.svelte';
import { toast } from '../toast.svelte';
import { clampCastPlaybackRate, type PlaybackSeekController } from './playbackPlan';
import { persistTrack, syncAudioElementSource, type AudioTrack } from './storage';

export interface CastBackend {
  readonly isConnected: boolean;
  readonly duration: number;
  setHooks(hooks: ChromecastHooks): void;
  requestCast(): Promise<boolean>;
  loadMedia(opts: {
    audioUrl: string;
    title: string;
    subtitle?: string;
    artworkUrl?: string | null;
    currentTime?: number;
    playbackRate?: number;
  }): Promise<boolean>;
  seekTo(seconds: number): void;
  setPlaybackRate(rate: number): void;
  disconnect(stopCasting?: boolean): void;
}

export interface CastHandoffHost {
  getTrack: () => AudioTrack | null;
  getAudioEl: () => HTMLAudioElement | null;
  getRate: () => number;
  isAutoFinishSentFor: (itemId: string) => boolean;
  setPlaying: (playing: boolean) => void;
  clearError: () => void;
  pauseLocalAudioSilently: () => void;
  flushProgress: (keepalive: boolean, overrideTime?: number, overrideDuration?: number) => void;
  recordPlaybackProgress: (currentTime: number, duration: number) => void;
  notifyIntroSkipped: (itemId: string, introSec: number) => void;
  handleEpisodeEnded: (finishedId: string, wasQueued: boolean) => void;
  syncMediaSessionPlaybackState: () => void;
  syncMediaSessionPositionState: () => void;
  seek: PlaybackSeekController;
}

/**
 * Coordinates local `<audio>` ↔ Chromecast session handoff, remote time/play-state/ended
 * events, playback rate sync, and safe local resumption on Cast disconnect.
 */
export class PlayerCastHandoff {
  readonly #host: CastHandoffHost;
  readonly #cast: CastBackend;
  #loadGen = 0;

  constructor(host: CastHandoffHost, cast: CastBackend = chromecast) {
    this.#host = host;
    this.#cast = cast;
  }

  bindHooks(): void {
    this.#cast.setHooks({
      onConnected: () => {
        if (this.#host.getTrack()) {
          void this.loadCurrentTrack(true);
        }
      },
      onDisconnected: (lastTime) => {
        this.#handleDisconnected(lastTime);
      },
      onTimeUpdate: (ct, dur) => {
        this.#handleTimeUpdate(ct, dur);
      },
      onPlayStateChange: (playing) => {
        this.#handlePlayStateChange(playing);
      },
      onMediaEnded: () => {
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
    await this.#cast.requestCast();
  }

  disconnectIfNoPublicStream(validAudioUrl: string | null): boolean {
    if (!this.#cast.isConnected || validAudioUrl) {
      return false;
    }
    this.#loadGen += 1;
    toast.show('This audio has no public stream URL — switched to local playback.');
    this.#cast.disconnect(true);
    return true;
  }

  syncPlaybackRate(rate: number): void {
    if (this.#cast.isConnected) {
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
    const loaded = await this.#cast.loadMedia({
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
      this.#host.setPlaying(true);
      persistTrack(activeTrack);
    } else {
      this.#host.setPlaying(false);
    }
    this.#host.syncMediaSessionPlaybackState();
    this.#host.syncMediaSessionPositionState();
  }

  #handleTimeUpdate(ct: number, dur: number): void {
    const track = this.#host.getTrack();
    if (!track || !this.#cast.isConnected) return;
    if (ct === 0 && this.#host.isAutoFinishSentFor(track.itemId)) return;
    const effectiveDur = Number.isFinite(dur) && dur > 0 ? dur : track.duration;
    const pendingAction = this.#host.seek.resolveCastUpdate(ct, effectiveDur);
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
    const resumeTime =
      Number.isFinite(lastTime) && lastTime > 0 ? lastTime : track.currentTime;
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
