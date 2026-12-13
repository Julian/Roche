import { api, sendProgressBeacon } from '../api/client';
import type { Item } from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { clampExcerpt, safeHttpHref } from '../utils/format';
import { audioQueue } from './audioQueue.svelte';
import { toast } from './toast.svelte';

const STORAGE_KEY = 'roche_active_audio_v1';
export const PLAYBACK_SPEEDS = [1, 1.25, 1.5, 1.75, 2] as const;

export interface AudioTrack {
  itemId: string;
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

class AudioPlayerStore {
  track = $state<AudioTrack | null>(null);
  isPlaying = $state(false);
  errorMessage = $state<string | null>(null);
  rate = $state<number>(1);
  #audioEl: HTMLAudioElement | null = null;
  #lastPostedProgress = 0;
  #lastPostTs = 0;
  #autoFinishSentFor: string | null = null;
  #pendingSeekTime: number | null = null;
  #pendingSeekFraction: number | null = null;
  #returnFocusEl: HTMLElement | null = null;
  #finishListeners = new Set<FinishListener>();
  #closing = false;
  #suppressLocalPause = false;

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
        if (!playing && this.#autoFinishSentFor !== this.track.itemId) {
          this.flushProgress(false);
          this.persist();
        }
      },
      onMediaEnded: () => {
        if (!this.track || !chromecast.isConnected) return;
        const finishedId = this.track.itemId;
        this.isPlaying = false;
        this.markFinishedFromAudio(finishedId);
        this.advanceOnEpisodeEnded(finishedId);
      },
    });
  }

  get hasActiveTrack(): boolean {
    return this.track !== null;
  }

  get hasNextQueued(): boolean {
    const next = audioQueue.nextAfter(this.track?.itemId ?? null);
    return next !== null && next.id !== this.track?.itemId;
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
        this.track = {
          itemId: parsed.itemId,
          title: parsed.title ?? 'Audio',
          feed: parsed.feed ?? '',
          src: parsed.src,
          audioUrl: safeHttpHref(parsed.audioUrl),
          artworkUrl: safeHttpHref(parsed.artworkUrl),
          currentTime: Number(parsed.currentTime ?? 0) || 0,
          duration: Number(parsed.duration ?? 0) || 0,
          rate: Number(parsed.rate ?? 1) || 1,
        };
        this.rate = this.track.rate;
        this.#pendingSeekTime = this.track.currentTime > 1 ? this.track.currentTime : null;
        this.#pendingSeekFraction = null;
        if (this.#audioEl) {
          this.#audioEl.playbackRate = this.rate;
          const targetHref = new URL(this.track.src, window.location.origin).href;
          if (this.#audioEl.src !== targetHref) {
            this.#audioEl.src = this.track.src;
          }
        }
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
    },
  ): void {
    this.playOrToggle({
      itemId: item.id,
      title: item.title,
      feed: item.feed_title,
      audioUrl: item.audio_url,
      artworkUrl: item.thumbnail_url,
      progress: item.read_progress,
      durationSeconds: item.duration,
      startTimeSeconds: opts?.startTimeSeconds,
      triggerEl: opts?.triggerEl,
    });
  }

  playOrToggle(opts: {
    itemId: string;
    title: string;
    feed?: string | null;
    audioUrl?: string | null;
    artworkUrl?: string | null;
    progress?: number;
    durationSeconds?: number | null;
    startTimeSeconds?: number | null;
    triggerEl?: HTMLElement | null;
  }): void {
    const src = `/api/v1/items/${encodeURIComponent(opts.itemId)}/audio`;
    const validAudioUrl = safeHttpHref(opts.audioUrl);
    const validArtworkUrl = safeHttpHref(opts.artworkUrl);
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
      if (validAudioUrl && !this.track.audioUrl) {
        this.track.audioUrl = validAudioUrl;
        this.persist();
      }
      if (validArtworkUrl && !this.track.artworkUrl) {
        this.track.artworkUrl = validArtworkUrl;
        this.persist();
      }
      if (explicitStartSec !== null) {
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

    const estDuration = opts.durationSeconds ?? 0;
    let startSec: number;
    if (explicitStartSec !== null) {
      startSec = explicitStartSec;
      this.#pendingSeekTime = explicitStartSec > 0 ? explicitStartSec : null;
      this.#pendingSeekFraction = null;
    } else {
      const resumableFrac =
        opts.progress && opts.progress > 0.02 && opts.progress < 0.98 ? opts.progress : null;
      startSec = estDuration > 0 && resumableFrac !== null ? resumableFrac * estDuration : 0;
      this.#pendingSeekTime = startSec > 0 ? startSec : null;
      this.#pendingSeekFraction = startSec === 0 && resumableFrac !== null ? resumableFrac : null;
    }

    this.track = {
      itemId: opts.itemId,
      title: opts.title,
      feed: opts.feed ?? '',
      src,
      audioUrl: validAudioUrl,
      artworkUrl: validArtworkUrl,
      currentTime: startSec,
      duration: estDuration,
      rate: this.rate,
    };
    this.persist();

    if (chromecast.isConnected) {
      this.isPlaying = false;
      if (this.#audioEl) {
        this.#audioEl.src = src;
        this.#audioEl.playbackRate = this.rate;
      }
      void this.loadCurrentTrackOnCast();
      return;
    }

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

  async castCurrentTrack(): Promise<void> {
    if (!this.track) return;
    if (!this.track.audioUrl) {
      toast.show('This audio has no public stream URL to cast.', { isError: true });
      return;
    }
    await chromecast.requestCast();
  }

  async loadCurrentTrackOnCast(syncFromLocalAudio = false): Promise<void> {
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
      playbackRate: this.rate,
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
  }

  seekBy(deltaSeconds: number): void {
    if (!this.track) return;
    if (chromecast.isConnected) {
      const dur =
        this.track.duration > 0
          ? this.track.duration
          : chromecast.duration > 0
            ? chromecast.duration
            : Infinity;
      const next = Math.max(0, Math.min(dur, this.track.currentTime + deltaSeconds));
      this.track.currentTime = next;
      chromecast.seekTo(next);
      this.persist();
      return;
    }
    if (!this.#audioEl) return;
    const dur = Number.isFinite(this.#audioEl.duration) ? this.#audioEl.duration : Infinity;
    const next = Math.max(0, Math.min(dur, this.#audioEl.currentTime + deltaSeconds));
    this.#audioEl.currentTime = next;
    this.track.currentTime = next;
    this.persist();
  }

  seekTo(seconds: number): void {
    if (!this.track || !Number.isFinite(seconds)) return;
    if (chromecast.isConnected) {
      const dur =
        this.track.duration > 0
          ? this.track.duration
          : chromecast.duration > 0
            ? chromecast.duration
            : Math.max(0, seconds);
      const clamped = Math.max(0, Math.min(dur, seconds));
      this.track.currentTime = clamped;
      chromecast.seekTo(clamped);
      this.persist();
      return;
    }
    if (!this.#audioEl) return;
    const dur = Number.isFinite(this.#audioEl.duration) ? this.#audioEl.duration : Math.max(0, seconds);
    const clamped = Math.max(0, Math.min(dur, seconds));
    this.#audioEl.currentTime = clamped;
    this.track.currentTime = clamped;
    this.persist();
  }

  cycleSpeed(): void {
    const idx = PLAYBACK_SPEEDS.indexOf(this.rate as (typeof PLAYBACK_SPEEDS)[number]);
    const next = PLAYBACK_SPEEDS[(idx + 1) % PLAYBACK_SPEEDS.length] ?? 1;
    this.rate = next;
    if (this.track) {
      this.track.rate = next;
      this.persist();
    }
    if (this.#audioEl) {
      this.#audioEl.playbackRate = next;
    }
    if (chromecast.isConnected) {
      chromecast.setPlaybackRate(Math.max(0.5, Math.min(2, next)));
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
    this.#pendingSeekTime = null;
    this.#pendingSeekFraction = null;
    if (this.#audioEl) {
      this.#audioEl.pause();
      this.#audioEl.removeAttribute('src');
      this.#audioEl.load();
    }
    this.#closing = false;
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
        this.#audioEl.currentTime = target;
        this.track.currentTime = target;
        this.#pendingSeekTime = null;
        this.#pendingSeekFraction = null;
      } else if (this.#pendingSeekFraction !== null) {
        const target = Math.min(
          this.#pendingSeekFraction * this.#audioEl.duration,
          Math.max(0, this.#audioEl.duration - 2),
        );
        if (target > 1) {
          this.#audioEl.currentTime = target;
          this.track.currentTime = target;
        }
        this.#pendingSeekFraction = null;
      }
      this.persist();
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
  }

  handlePause(): void {
    if (this.#closing || this.#suppressLocalPause || !this.track) return;
    if (chromecast.isConnected) return;
    this.isPlaying = false;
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
    if (this.track) {
      const finishedId = this.track.itemId;
      this.markFinishedFromAudio(finishedId);
      this.advanceOnEpisodeEnded(finishedId);
    }
  }

  handleError(): void {
    if (this.#closing || !this.track || chromecast.isConnected) return;
    this.isPlaying = false;
    this.errorMessage = 'Audio stream failed to load. Open the episode to listen directly.';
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

  private handleCastTimeUpdate(ct: number, dur: number): void {
    if (!this.track || !chromecast.isConnected) return;
    if (ct === 0 && this.#autoFinishSentFor === this.track.itemId) return;
    const effectiveDur = Number.isFinite(dur) && dur > 0 ? dur : this.track.duration;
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
        this.#audioEl.currentTime = Math.min(resumeTime, Math.max(0, dur - 1));
      } else {
        this.#pendingSeekTime = resumeTime > 1 ? resumeTime : null;
      }
    }
  }

  private recordPlaybackProgress(ct: number, dur: number): void {
    if (!this.track) return;
    this.track.currentTime = ct;
    if (Number.isFinite(dur) && dur > 0) {
      this.track.duration = dur;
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

  private markFinishedFromAudio(itemId: string): void {
    if (this.#autoFinishSentFor === itemId) return;
    this.#autoFinishSentFor = itemId;
    this.#lastPostedProgress = 1;
    this.#lastPostTs = Date.now();
    sendProgressBeacon(itemId, 1, 'audio', true);
    for (const cb of this.#finishListeners) {
      cb(itemId);
    }
    toast.show('Finished episode & logged to Diary', {
      onUndo: async () => {
        await api.post(`/api/v1/items/${encodeURIComponent(itemId)}/unfinish`, {
          requeue: true,
        });
        toast.show('Marked unfinished');
      },
    });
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
