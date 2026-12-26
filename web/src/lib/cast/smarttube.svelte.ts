import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type {
  TvControlAction,
  TvDevice,
  TvPlaybackState,
  TvPlaybackStatus,
  TvStatusResponse,
} from '../api/types';
import { ProgressReporter } from '../utils/progressReporter';
import {
  computeVideoResumeSeconds,
  extractYouTubeVideoId,
  isUnmodifiedPrimaryClick,
} from '../utils/video';
import { player } from '../stores/player.svelte';
import { toast } from '../stores/toast.svelte';

const ACTIVE_TV_STORAGE_KEY = 'roche_active_tv_v1';
const STATUS_POLL_INTERVAL_MS = 5_000;
const PROGRESS_MIN_INTERVAL_MS = 5_000;
const PROGRESS_MIN_DELTA = 0.005;
const MAX_QUEUED_TRACKED = 50;

export interface ActiveTvPlayback {
  deviceId: string;
  deviceName: string;
  videoId: string;
  itemId: string | null;
  title: string;
  channel: string | null;
  state: TvPlaybackStatus;
  currentTime: number;
  duration: number;
}

interface QueuedVideoMeta {
  itemId: string | null;
  title: string;
  channel: string | null;
}

export interface CastableVideoTarget {
  url?: string | null;
  kind?: string | null;
  itemId?: string | null;
  title: string;
  channel?: string | null;
  readProgress?: number | null;
  duration?: number | null;
  /** When true and `itemId` is set, let the server resolve authoritative simulcast `group_progress`. */
  preferServerResume?: boolean;
}

export interface ResolvedCastableLink {
  videoId: string | null;
  canCast: boolean;
  deviceName: string | null;
  onclick: ((e: MouseEvent) => void) | undefined;
}

/** Returns a castable YouTube video ID for an entry/item, excluding YouTube channel entries. */
export function getCastableYouTubeVideoId(
  url: string | null | undefined,
  kind?: string | null,
): string | null {
  if (kind === 'channel') return null;
  return extractYouTubeVideoId(url);
}

class SmartTubeStore {
  devices = $state<TvDevice[]>([]);
  activeDeviceId = $state<string | null>(null);
  activePlayback = $state<ActiveTvPlayback | null>(null);
  deviceOnline = $state<Record<string, boolean>>({});
  checkingStatusId = $state<string | null>(null);

  activeDevice = $derived(
    this.activeDeviceId
      ? (this.devices.find((d) => d.id === this.activeDeviceId) ?? null)
      : null,
  );
  activeDeviceLabel = $derived(this.activeDevice?.name?.trim() || 'TV');
  isConnected = $derived(this.activeDevice !== null);
  hasActivePlayback = $derived(this.activePlayback !== null);

  #pollTimer: ReturnType<typeof setInterval> | null = null;
  #visibilityHandler: (() => void) | null = null;
  #pollInFlight = false;
  #playRequestGen = 0;
  #progress = new ProgressReporter({
    source: 'video',
    minIntervalMs: PROGRESS_MIN_INTERVAL_MS,
    minPeriodicDelta: PROGRESS_MIN_DELTA,
    minFlushDelta: PROGRESS_MIN_DELTA,
  });
  #queuedItemsByVideoId = new Map<string, QueuedVideoMeta>();

  constructor() {
    this.#restoreActiveDeviceId();
  }

  async loadDevices(): Promise<void> {
    try {
      const res = await endpoints.tv.listDevices();
      this.devices = res.devices;
      if (this.activeDeviceId && !res.devices.some((d) => d.id === this.activeDeviceId)) {
        this.activeDeviceId = null;
        this.#persistActiveDeviceId(null);
      }
      if (
        this.activePlayback &&
        !res.devices.some((d) => d.id === this.activePlayback?.deviceId)
      ) {
        this.closeBar();
      }
    } catch {
      // Ignore quietly during bootstrap or offline startup.
    }
  }

  selectDevice(id: string | null): void {
    if (id !== null && !this.devices.some((d) => d.id === id)) {
      return;
    }
    this.#playRequestGen += 1;
    this.activeDeviceId = id;
    this.#persistActiveDeviceId(id);
    if (this.activePlayback && (id === null || this.activePlayback.deviceId !== id)) {
      this.closeBar();
    }
  }

  async pairDevice(
    pairingCode: string,
    name?: string,
    opts?: { silent?: boolean },
  ): Promise<TvDevice> {
    const cleanCode = pairingCode.trim();
    const cleanName = name?.trim();
    const res = await endpoints.tv.pair({
      pairing_code: cleanCode,
      name: cleanName || undefined,
    });
    const device = res.device;
    const existingIdx = this.devices.findIndex((d) => d.id === device.id);
    if (existingIdx >= 0) {
      this.devices = this.devices.map((d) => (d.id === device.id ? device : d));
    } else {
      this.devices = [...this.devices, device];
    }
    if (this.activePlayback && this.activePlayback.deviceId !== device.id) {
      this.closeBar();
    }
    this.activeDeviceId = device.id;
    this.#persistActiveDeviceId(device.id);
    this.deviceOnline = { ...this.deviceOnline, [device.id]: true };
    if (!opts?.silent) {
      toast.show(`Linked ${device.name}`);
    }
    return device;
  }

  async removeDevice(id: string, opts?: { silent?: boolean }): Promise<void> {
    const existing = this.devices.find((d) => d.id === id);
    await endpoints.tv.deleteDevice(id);
    this.devices = this.devices.filter((d) => d.id !== id);
    if (id in this.deviceOnline) {
      const next = { ...this.deviceOnline };
      delete next[id];
      this.deviceOnline = next;
    }
    if (this.activeDeviceId === id) {
      this.#playRequestGen += 1;
      this.activeDeviceId = null;
      this.#persistActiveDeviceId(null);
    }
    if (this.activePlayback?.deviceId === id) {
      this.closeBar();
    }
    if (!opts?.silent) {
      toast.show(existing ? `Removed ${existing.name}` : 'Removed TV');
    }
  }

  async refreshStatus(id: string): Promise<TvStatusResponse> {
    const reqGen = this.#playRequestGen;
    this.checkingStatusId = id;
    try {
      const res = await endpoints.tv.status(id);
      this.deviceOnline = { ...this.deviceOnline, [id]: res.online };
      if (this.#playRequestGen === reqGen && this.activePlayback && this.activePlayback.deviceId === id) {
        this.#applyStatusResponse(res);
      }
      return res;
    } finally {
      if (this.checkingStatusId === id) {
        this.checkingStatusId = null;
      }
    }
  }

  /** Computes TV casting state and a shared click handler for any YouTube link/card. */
  resolveLink(target: CastableVideoTarget): ResolvedCastableLink {
    const videoId = getCastableYouTubeVideoId(target.url, target.kind);
    const deviceName = this.activeDevice?.name ?? null;
    return {
      videoId,
      canCast: Boolean(this.activeDevice && videoId),
      deviceName,
      onclick: videoId ? (e: MouseEvent) => this.handleYouTubeLinkClick(e, target) : undefined,
    };
  }

  /** Casts a YouTube URL to the connected SmartTube TV if available; returns true if handled. */
  tryPlayUrl(target: CastableVideoTarget): boolean {
    if (!this.activeDevice) return false;
    const videoId = getCastableYouTubeVideoId(target.url, target.kind);
    if (!videoId) return false;
    const startSeconds =
      target.preferServerResume && target.itemId
        ? undefined
        : computeVideoResumeSeconds(target.readProgress, target.duration);
    void this.playVideo({
      videoId,
      itemId: target.itemId ?? null,
      title: target.title,
      channel: target.channel ?? null,
      startSeconds,
      duration: target.duration ?? null,
    });
    return true;
  }

  /** Shared click handler for YouTube video anchors across inbox, queue, and reader views. */
  handleYouTubeLinkClick(e: MouseEvent, target: CastableVideoTarget): void {
    if (!isUnmodifiedPrimaryClick(e)) return;
    if (this.tryPlayUrl(target)) {
      e.preventDefault();
    }
  }

  async playVideo(opts: {
    videoId: string;
    itemId?: string | null;
    title: string;
    channel?: string | null;
    startSeconds?: number;
    duration?: number | null;
  }): Promise<boolean> {
    const device = this.activeDevice;
    if (!device) {
      toast.show('No TV connected.', { isError: true });
      return false;
    }
    const reqGen = ++this.#playRequestGen;
    try {
      const startSec =
        typeof opts.startSeconds === 'number' &&
        Number.isFinite(opts.startSeconds) &&
        opts.startSeconds >= 0
          ? Math.floor(opts.startSeconds)
          : undefined;
      const res = await endpoints.tv.play(device.id, {
        video_id: opts.videoId,
        item_id: opts.itemId ?? undefined,
        start_seconds: startSec,
      });
      // Guard against disconnect, device switch, stop, or a newer cast finishing first.
      if (this.activeDeviceId !== device.id || this.#playRequestGen !== reqGen) {
        return false;
      }
      const resolvedVideoId = res.video_id || opts.videoId;
      if (
        this.activePlayback &&
        (this.activePlayback.videoId !== resolvedVideoId ||
          this.activePlayback.itemId !== (opts.itemId ?? null))
      ) {
        this.flushProgress(false);
      }
      const matchingPlayback =
        res.playback &&
        res.playback.state !== 'idle' &&
        (!res.playback.video_id || res.playback.video_id === resolvedVideoId)
          ? res.playback
          : null;
      const knownDuration =
        matchingPlayback && matchingPlayback.duration > 0
          ? matchingPlayback.duration
          : typeof opts.duration === 'number' && Number.isFinite(opts.duration) && opts.duration > 0
            ? opts.duration
            : 0;
      const initialTime =
        matchingPlayback && matchingPlayback.current_time > 0
          ? matchingPlayback.current_time
          : (startSec ?? 0);

      this.activePlayback = {
        deviceId: device.id,
        deviceName: device.name,
        videoId: resolvedVideoId,
        itemId: opts.itemId ?? null,
        title: opts.title,
        channel: opts.channel ?? null,
        state: matchingPlayback?.state ?? 'playing',
        currentTime: initialTime,
        duration: knownDuration,
      };
      this.deviceOnline = { ...this.deviceOnline, [device.id]: true };
      this.#progress.reset(
        knownDuration > 0 && initialTime > 0 ? Math.min(1, initialTime / knownDuration) : 0,
      );
      if (player.isPlaying) {
        player.pause();
      }
      this.#startPolling();
      toast.show(`Casting to ${device.name}`);
      return true;
    } catch (err) {
      if (this.activeDeviceId !== device.id || this.#playRequestGen !== reqGen) {
        return false;
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to cast video to TV.', {
        isError: true,
      });
      return false;
    }
  }

  async queueVideo(opts: {
    videoId: string;
    itemId?: string | null;
    title: string;
    channel?: string | null;
  }): Promise<boolean> {
    const device = this.activeDevice;
    if (!device) {
      toast.show('No TV connected.', { isError: true });
      return false;
    }
    try {
      const res = await endpoints.tv.queue(device.id, {
        video_id: opts.videoId,
        item_id: opts.itemId ?? undefined,
      });
      const trackedVideoId = res?.video_id || opts.videoId;
      this.#trackQueuedVideo(trackedVideoId, {
        itemId: opts.itemId ?? null,
        title: opts.title,
        channel: opts.channel ?? null,
      });
      toast.show(`Queued on ${device.name}`);
      return true;
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to queue video on TV.', {
        isError: true,
      });
      return false;
    }
  }

  async control(
    action: TvControlAction,
    opts: { positionSeconds?: number; volume?: number } = {},
  ): Promise<void> {
    const pb = this.activePlayback;
    if (!pb) return;
    const deviceId = pb.deviceId;

    if (action === 'stop') {
      this.#playRequestGen += 1;
      this.flushProgress(true);
      this.#stopPolling();
      this.activePlayback = null;
      try {
        await endpoints.tv.control(deviceId, { action: 'stop' });
      } catch (err) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to stop TV playback.', {
          isError: true,
        });
      }
      return;
    }

    if (action === 'pause') {
      this.flushProgress(false);
    }

    const reqGen = this.#playRequestGen;
    const prevPlayback = { ...pb };
    if (action === 'play') {
      this.activePlayback = { ...pb, state: 'playing' };
    } else if (action === 'pause') {
      this.activePlayback = { ...pb, state: 'paused' };
    } else if (action === 'seek' && typeof opts.positionSeconds === 'number') {
      this.activePlayback = { ...pb, currentTime: Math.max(0, opts.positionSeconds) };
    }

    try {
      const res = await endpoints.tv.control(deviceId, {
        action,
        position_seconds: opts.positionSeconds,
        volume: opts.volume,
      });
      if (
        this.#playRequestGen === reqGen &&
        this.activePlayback &&
        this.activePlayback.deviceId === deviceId &&
        this.activePlayback.videoId === pb.videoId &&
        res.playback
      ) {
        this.#applyPlaybackUpdate(res.playback);
      }
    } catch (err) {
      if (this.#playRequestGen !== reqGen) return;
      if (
        this.activePlayback &&
        this.activePlayback.deviceId === deviceId &&
        this.activePlayback.videoId === pb.videoId
      ) {
        this.activePlayback = prevPlayback;
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to control TV playback.', {
        isError: true,
      });
    }
  }

  seekBy(deltaSeconds: number): void {
    const pb = this.activePlayback;
    if (!pb) return;
    const maxTime = pb.duration > 0 ? pb.duration : Infinity;
    const next = Math.max(0, Math.min(maxTime, pb.currentTime + deltaSeconds));
    void this.control('seek', { positionSeconds: Math.round(next) });
  }

  seekTo(seconds: number): void {
    const pb = this.activePlayback;
    if (!pb || !Number.isFinite(seconds)) return;
    const maxTime = pb.duration > 0 ? pb.duration : Math.max(0, seconds);
    const clamped = Math.max(0, Math.min(maxTime, seconds));
    void this.control('seek', { positionSeconds: Math.round(clamped) });
  }

  closeBar(): void {
    this.#playRequestGen += 1;
    this.flushProgress(true);
    this.#stopPolling();
    this.activePlayback = null;
  }

  flushProgress(keepalive: boolean): void {
    const pb = this.activePlayback;
    if (!pb || !pb.itemId || pb.duration <= 0 || pb.currentTime <= 0) return;
    this.#progress.flush(pb.itemId, pb.currentTime / pb.duration, keepalive);
  }

  reset(): void {
    this.#playRequestGen += 1;
    this.#stopPolling();
    this.activePlayback = null;
    this.devices = [];
    this.deviceOnline = {};
    this.checkingStatusId = null;
    this.#queuedItemsByVideoId.clear();
  }

  #trackQueuedVideo(videoId: string, meta: QueuedVideoMeta): void {
    this.#queuedItemsByVideoId.set(videoId, meta);
    if (this.#queuedItemsByVideoId.size > MAX_QUEUED_TRACKED) {
      const oldestKey = this.#queuedItemsByVideoId.keys().next().value;
      if (oldestKey !== undefined) {
        this.#queuedItemsByVideoId.delete(oldestKey);
      }
    }
  }

  #startPolling(): void {
    this.#stopPolling();
    if (!this.activePlayback || typeof window === 'undefined') return;

    this.#pollTimer = setInterval(() => {
      if (!this.activePlayback) {
        this.#stopPolling();
        return;
      }
      if (typeof document !== 'undefined' && document.visibilityState !== 'visible') {
        return;
      }
      void this.#pollActiveStatus();
    }, STATUS_POLL_INTERVAL_MS);

    if (typeof document !== 'undefined') {
      const onVisibility = () => {
        if (document.visibilityState === 'visible' && this.activePlayback) {
          void this.#pollActiveStatus();
        }
      };
      this.#visibilityHandler = onVisibility;
      document.addEventListener('visibilitychange', onVisibility);
    }
  }

  #stopPolling(): void {
    if (this.#pollTimer !== null) {
      clearInterval(this.#pollTimer);
      this.#pollTimer = null;
    }
    if (this.#visibilityHandler && typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.#visibilityHandler);
      this.#visibilityHandler = null;
    }
  }

  async #pollActiveStatus(): Promise<void> {
    const pb = this.activePlayback;
    if (!pb || this.#pollInFlight) return;
    const reqGen = this.#playRequestGen;
    this.#pollInFlight = true;
    try {
      const res = await endpoints.tv.status(pb.deviceId);
      this.deviceOnline = { ...this.deviceOnline, [pb.deviceId]: res.online };
      if (
        this.#playRequestGen !== reqGen ||
        !this.activePlayback ||
        this.activePlayback.deviceId !== pb.deviceId
      ) {
        return;
      }
      this.#applyStatusResponse(res);
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        this.closeBar();
      }
      // Transient polling errors are ignored so we don't spam toasts.
    } finally {
      this.#pollInFlight = false;
    }
  }

  #applyStatusResponse(res: TvStatusResponse): void {
    const current = this.activePlayback;
    if (!current) return;
    if (!res.online || res.playback === null) {
      this.activePlayback = { ...current, state: 'idle' };
      return;
    }
    this.#applyPlaybackUpdate(res.playback);
  }

  #applyPlaybackUpdate(playback: TvPlaybackState | null): void {
    const current = this.activePlayback;
    if (!current) return;
    if (!playback) {
      this.activePlayback = { ...current, state: 'idle' };
      return;
    }

    let nextItemId = current.itemId;
    let nextTitle = current.title;
    let nextChannel = current.channel;
    let nextVideoId = current.videoId;
    let fallbackDuration = current.duration;

    // If SmartTube advanced to a different video, flush the previous video's progress and
    // switch metadata to the queued entry (or clear itemId so we never misattribute progress).
    if (playback.video_id && playback.video_id !== current.videoId) {
      this.flushProgress(false);
      const queued = this.#queuedItemsByVideoId.get(playback.video_id);
      nextVideoId = playback.video_id;
      nextItemId = queued?.itemId ?? null;
      nextTitle = queued?.title ?? 'Playing on TV';
      nextChannel = queued?.channel ?? null;
      fallbackDuration = 0;
      this.#progress.reset(0);
    }

    const nextDuration =
      Number.isFinite(playback.duration) && playback.duration > 0
        ? playback.duration
        : fallbackDuration;
    const nextTime =
      Number.isFinite(playback.current_time) && playback.current_time >= 0
        ? playback.current_time
        : nextVideoId !== current.videoId
          ? 0
          : current.currentTime;

    this.activePlayback = {
      ...current,
      videoId: nextVideoId,
      itemId: nextItemId,
      title: nextTitle,
      channel: nextChannel,
      state: playback.state,
      currentTime: nextTime,
      duration: nextDuration,
    };

    if (playback.state !== 'idle' && nextItemId && nextDuration > 0 && nextTime > 0) {
      this.#progress.reportPeriodic(nextItemId, nextTime / nextDuration, false);
    }
  }

  #restoreActiveDeviceId(): void {
    if (typeof window === 'undefined') return;
    try {
      const saved = localStorage.getItem(ACTIVE_TV_STORAGE_KEY);
      if (saved && saved.trim().length > 0) {
        this.activeDeviceId = saved.trim();
      }
    } catch {
      // Ignore storage access errors
    }
  }

  #persistActiveDeviceId(id: string | null): void {
    if (typeof window === 'undefined') return;
    try {
      if (id) {
        localStorage.setItem(ACTIVE_TV_STORAGE_KEY, id);
      } else {
        localStorage.removeItem(ACTIVE_TV_STORAGE_KEY);
      }
    } catch {
      // Ignore storage access errors
    }
  }
}

export const smartTube = new SmartTubeStore();
