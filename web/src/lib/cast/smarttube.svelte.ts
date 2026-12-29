import { ApiError, apiErrorMessage } from '../api/client';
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
const PREFLIGHT_STALE_MS = 5_000;
const PROGRESS_MIN_INTERVAL_MS = 5_000;
const PROGRESS_MIN_DELTA = 0.005;
const MAX_VIDEO_PROGRESS_FRACTION = 0.97;
const MAX_QUEUED_TRACKED = 50;

export type TvPlaybackOrigin = 'roche' | 'external';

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
  origin: TvPlaybackOrigin;
}

export interface PendingTvCastConflict {
  deviceId: string;
  deviceName: string;
  currentPlayback: ActiveTvPlayback;
  requested: {
    videoId: string;
    itemId: string | null;
    title: string;
    channel: string | null;
    startSeconds?: number;
    explicitStart?: boolean;
    duration?: number | null;
    fallbackUrl: string | null;
  };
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
  devicePlayback = $state<Record<string, TvPlaybackState | null>>({});
  activeVolume = $state<number | null>(null);
  checkingStatusId = $state<string | null>(null);
  pendingConflict = $state<PendingTvCastConflict | null>(null);
  isCheckingBeforeCast = $state(false);

  activeDevice = $derived(
    this.activeDeviceId
      ? (this.devices.find((d) => d.id === this.activeDeviceId) ?? null)
      : null,
  );
  activeDeviceLabel = $derived(this.activeDevice?.name?.trim() || 'TV');
  isConnected = $derived(this.activeDevice !== null);
  hasActivePlayback = $derived(this.activePlayback !== null);
  hasPendingConflict = $derived(this.pendingConflict !== null);

  #pollTimer: ReturnType<typeof setInterval> | null = null;
  #visibilityHandler: (() => void) | null = null;
  #pollInFlight = false;
  #playRequestGen = 0;
  #statusSeqByDevice = new Map<string, number>();
  #lastStatusCheckedAt = new Map<string, number>();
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
        this.#closeBar();
      }
      if (this.activeDeviceId) {
        this.#ensureVisibilityListener();
        this.#probeDeviceStatusQuietly(this.activeDeviceId);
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
    this.pendingConflict = null;
    this.activeVolume = null;
    this.activeDeviceId = id;
    this.#persistActiveDeviceId(id);
    if (this.activePlayback && (id === null || this.activePlayback.deviceId !== id)) {
      this.#closeBar();
    }
    if (id === null) {
      this.#removeVisibilityListener();
    } else {
      this.#ensureVisibilityListener();
      this.#probeDeviceStatusQuietly(id);
    }
  }

  disconnectDevice(opts?: { silent?: boolean }): string {
    const deviceName = this.activeDevice?.name?.trim() || 'TV';
    const wasPlaying =
      this.activePlayback !== null && this.activePlayback.state !== 'idle';
    this.selectDevice(null);
    const msg = wasPlaying
      ? `Disconnected from ${deviceName} — playback continues on TV`
      : `Disconnected from ${deviceName}`;
    if (!opts?.silent) {
      toast.show(msg);
    }
    return msg;
  }

  async refreshAllStatuses(): Promise<void> {
    if (typeof fetch !== 'function' || this.devices.length === 0) return;
    await Promise.allSettled(this.devices.map((d) => this.refreshStatus(d.id)));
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
      this.#closeBar();
    }
    this.pendingConflict = null;
    this.activeDeviceId = device.id;
    this.#persistActiveDeviceId(device.id);
    this.deviceOnline = { ...this.deviceOnline, [device.id]: true };
    this.#ensureVisibilityListener();
    if (!opts?.silent) {
      toast.show(`Linked ${device.name}`);
    }
    this.#probeDeviceStatusQuietly(device.id);
    return device;
  }

  async removeDevice(id: string, opts?: { silent?: boolean }): Promise<void> {
    const existing = this.devices.find((d) => d.id === id);
    await endpoints.tv.deleteDevice(id);
    this.devices = this.devices.filter((d) => d.id !== id);
    this.#lastStatusCheckedAt.delete(id);
    if (id in this.deviceOnline) {
      const next = { ...this.deviceOnline };
      delete next[id];
      this.deviceOnline = next;
    }
    if (id in this.devicePlayback) {
      const next = { ...this.devicePlayback };
      delete next[id];
      this.devicePlayback = next;
    }
    if (this.pendingConflict?.deviceId === id) {
      this.pendingConflict = null;
    }
    if (this.activeDeviceId === id) {
      this.#playRequestGen += 1;
      this.activeDeviceId = null;
      this.#persistActiveDeviceId(null);
      this.#removeVisibilityListener();
    }
    if (this.activePlayback?.deviceId === id) {
      this.#closeBar();
    }
    if (!opts?.silent) {
      toast.show(existing ? `Removed ${existing.name}` : 'Removed TV');
    }
  }

  async refreshStatus(id: string): Promise<TvStatusResponse> {
    const reqGen = this.#playRequestGen;
    const seq = (this.#statusSeqByDevice.get(id) ?? 0) + 1;
    this.#statusSeqByDevice.set(id, seq);
    this.checkingStatusId = id;
    try {
      const res = await endpoints.tv.status(id);
      if ((this.#statusSeqByDevice.get(id) ?? 0) !== seq) {
        return res;
      }
      this.#lastStatusCheckedAt.set(id, Date.now());
      this.deviceOnline = { ...this.deviceOnline, [id]: res.online };
      this.devicePlayback = {
        ...this.devicePlayback,
        [id]: res.online ? res.playback : null,
      };
      if (this.activeDeviceId === id && typeof res.volume === 'number') {
        this.activeVolume = res.volume;
      }
      if (this.#playRequestGen === reqGen && this.activeDeviceId === id) {
        if (this.activePlayback && this.activePlayback.deviceId === id) {
          this.#applyStatusResponse(res);
        } else {
          this.#adoptDiscoveredPlayback(id, res);
        }
      }
      return res;
    } finally {
      if (this.checkingStatusId === id) {
        this.checkingStatusId = null;
      }
    }
  }

  dismissConflict(): void {
    this.pendingConflict = null;
  }

  async confirmConflictReplace(): Promise<boolean> {
    const conflict = this.pendingConflict;
    if (!conflict) return false;
    this.pendingConflict = null;
    return this.playVideo({
      videoId: conflict.requested.videoId,
      itemId: conflict.requested.itemId,
      title: conflict.requested.title,
      channel: conflict.requested.channel,
      startSeconds: conflict.requested.startSeconds,
      explicitStart: conflict.requested.explicitStart,
      duration: conflict.requested.duration,
      fallbackUrl: conflict.requested.fallbackUrl,
      forceReplace: true,
    });
  }

  async confirmConflictQueue(): Promise<boolean> {
    const conflict = this.pendingConflict;
    if (!conflict) return false;
    this.pendingConflict = null;
    return this.queueVideo({
      videoId: conflict.requested.videoId,
      itemId: conflict.requested.itemId,
      title: conflict.requested.title,
      channel: conflict.requested.channel,
    });
  }

  confirmConflictOpenLocally(): string | null {
    const conflict = this.pendingConflict;
    if (!conflict) return null;
    this.pendingConflict = null;
    return (
      conflict.requested.fallbackUrl ??
      `https://www.youtube.com/watch?v=${encodeURIComponent(conflict.requested.videoId)}`
    );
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
      fallbackUrl: target.url ?? null,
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
    explicitStart?: boolean;
    duration?: number | null;
    fallbackUrl?: string | null;
    forceReplace?: boolean;
  }): Promise<boolean> {
    const device = this.activeDevice;
    if (!device) {
      toast.show('No TV connected.', { isError: true });
      return false;
    }

    const reqGen = ++this.#playRequestGen;
    if (!opts.forceReplace) {
      const guardOutcome = await this.#guardBeforeCast(device, opts, reqGen);
      if (guardOutcome !== 'proceed') {
        return guardOutcome === 'already_playing';
      }
      if (this.activeDeviceId !== device.id || this.#playRequestGen !== reqGen) {
        return false;
      }
    }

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
        itemId: opts.itemId ?? matchingPlayback?.item_id ?? null,
        title: opts.title || matchingPlayback?.title?.trim() || 'Playing on TV',
        channel: opts.channel ?? matchingPlayback?.channel?.trim() ?? null,
        state: matchingPlayback?.state ?? 'playing',
        currentTime: initialTime,
        duration: knownDuration,
        origin: 'roche',
      };
      this.#lastStatusCheckedAt.set(device.id, Date.now());
      this.deviceOnline = { ...this.deviceOnline, [device.id]: true };
      this.devicePlayback = {
        ...this.devicePlayback,
        [device.id]: {
          state: this.activePlayback.state,
          video_id: resolvedVideoId,
          current_time: initialTime,
          duration: knownDuration,
          item_id: this.activePlayback.itemId,
          title: this.activePlayback.title,
          channel: this.activePlayback.channel,
        },
      };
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
      toast.show(apiErrorMessage(err, 'Unable to cast video to TV.'), {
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
      toast.show(apiErrorMessage(err, 'Unable to queue video on TV.'), {
        isError: true,
      });
      return false;
    }
  }

  async control(
    action: TvControlAction,
    opts: { positionSeconds?: number; volume?: number } = {},
  ): Promise<boolean> {
    const pb = this.activePlayback;
    if (!pb) return false;
    const deviceId = pb.deviceId;

    if (action === 'stop') {
      const prevPlayback = { ...pb };
      const prevDevicePlayback = this.devicePlayback[deviceId] ?? null;
      const reqGen = ++this.#playRequestGen;
      this.flushProgress(true);
      this.#stopPolling();
      this.activePlayback = null;
      this.devicePlayback = { ...this.devicePlayback, [deviceId]: null };
      try {
        await endpoints.tv.control(deviceId, { action: 'stop' });
        return true;
      } catch (err) {
        if (this.#playRequestGen === reqGen && this.activeDeviceId === deviceId) {
          const isAuthGone = err instanceof ApiError && (err.status === 401 || err.status === 404);
          if (!isAuthGone) {
            this.activePlayback = prevPlayback;
            this.devicePlayback = { ...this.devicePlayback, [deviceId]: prevDevicePlayback };
            this.#startPolling();
          }
        }
        toast.show(apiErrorMessage(err, 'Unable to stop TV playback.'), {
          isError: true,
        });
        return false;
      }
    }

    if (action === 'pause') {
      this.flushProgress(false);
    }

    const reqGen = this.#playRequestGen;
    const prevPlayback = { ...pb };
    if (action === 'play') {
      const wasIdle = pb.state === 'idle';
      this.activePlayback = { ...pb, state: 'playing' };
      if (wasIdle) {
        this.#startPolling();
      }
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
      return true;
    } catch (err) {
      if (this.#playRequestGen !== reqGen) return false;
      if (
        this.activePlayback &&
        this.activePlayback.deviceId === deviceId &&
        this.activePlayback.videoId === pb.videoId
      ) {
        this.activePlayback = prevPlayback;
      }
      toast.show(apiErrorMessage(err, 'Unable to control TV playback.'), {
        isError: true,
      });
      return false;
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

  #closeBar(): void {
    this.#playRequestGen += 1;
    this.flushProgress(true);
    this.#stopPolling();
    this.activePlayback = null;
  }

  flushProgress(keepalive: boolean): void {
    const pb = this.activePlayback;
    // Never write back watch progress automatically for externally-started TV videos so we
    // never regress higher/finished progress or accidentally auto-finish linked podcast items.
    if (!pb || pb.origin !== 'roche' || !pb.itemId || pb.duration <= 0 || pb.currentTime <= 0) {
      return;
    }
    const clamped = Math.min(MAX_VIDEO_PROGRESS_FRACTION, pb.currentTime / pb.duration);
    this.#progress.flush(pb.itemId, clamped, keepalive);
  }

  reset(): void {
    this.#playRequestGen += 1;
    this.#stopPolling();
    this.#removeVisibilityListener();
    this.activePlayback = null;
    this.activeVolume = null;
    this.pendingConflict = null;
    this.isCheckingBeforeCast = false;
    this.devices = [];
    this.deviceOnline = {};
    this.devicePlayback = {};
    this.checkingStatusId = null;
    this.#statusSeqByDevice.clear();
    this.#lastStatusCheckedAt.clear();
    this.#queuedItemsByVideoId.clear();
  }

  #hasFreshStatus(deviceId: string): boolean {
    const last = this.#lastStatusCheckedAt.get(deviceId);
    return last !== undefined && Date.now() - last <= PREFLIGHT_STALE_MS;
  }

  #probeDeviceStatusQuietly(deviceId: string): void {
    if (typeof window === 'undefined' || typeof fetch !== 'function') return;
    void this.refreshStatus(deviceId).catch(() => {
      // Quietly ignore background status probe errors.
    });
  }

  async #guardBeforeCast(
    device: TvDevice,
    opts: {
      videoId: string;
      itemId?: string | null;
      title: string;
      channel?: string | null;
      startSeconds?: number;
      explicitStart?: boolean;
      duration?: number | null;
      fallbackUrl?: string | null;
    },
    reqGen: number,
  ): Promise<'proceed' | 'conflict' | 'already_playing'> {
    const hasLivePlayback =
      this.activePlayback !== null &&
      this.activePlayback.deviceId === device.id &&
      this.activePlayback.state !== 'idle';

    if ((!hasLivePlayback || !this.#hasFreshStatus(device.id)) && typeof fetch === 'function') {
      this.isCheckingBeforeCast = true;
      try {
        await this.refreshStatus(device.id);
      } catch {
        // Proceed if pre-flight probe fails transiently.
      } finally {
        if (this.#playRequestGen === reqGen) {
          this.isCheckingBeforeCast = false;
        }
      }
      if (this.activeDeviceId !== device.id || this.#playRequestGen !== reqGen) {
        return 'conflict';
      }
    }

    const live = this.activePlayback;
    if (!live || live.deviceId !== device.id || live.state === 'idle') {
      return 'proceed';
    }

    if (live.videoId === opts.videoId) {
      if (
        opts.explicitStart &&
        typeof opts.startSeconds === 'number' &&
        Number.isFinite(opts.startSeconds) &&
        opts.startSeconds >= 0
      ) {
        this.seekTo(opts.startSeconds);
        if (live.state === 'paused') {
          void this.control('play');
        }
      } else if (live.state === 'paused' && opts.explicitStart) {
        void this.control('play');
      } else {
        toast.show(`Already playing on ${device.name}`);
      }
      return 'already_playing';
    }

    this.pendingConflict = {
      deviceId: device.id,
      deviceName: device.name,
      currentPlayback: { ...live },
      requested: {
        videoId: opts.videoId,
        itemId: opts.itemId ?? null,
        title: opts.title,
        channel: opts.channel ?? null,
        startSeconds: opts.startSeconds,
        explicitStart: opts.explicitStart,
        duration: opts.duration ?? null,
        fallbackUrl:
          opts.fallbackUrl ??
          `https://www.youtube.com/watch?v=${encodeURIComponent(opts.videoId)}`,
      },
    };
    return 'conflict';
  }

  #adoptDiscoveredPlayback(deviceId: string, res: TvStatusResponse): void {
    const pb = res.playback;
    if (!res.online || !pb || pb.state === 'idle' || !pb.video_id) return;
    const device = this.devices.find((d) => d.id === deviceId);
    if (!device) return;
    const queued = this.#queuedItemsByVideoId.get(pb.video_id);
    if (queued) {
      this.#queuedItemsByVideoId.delete(pb.video_id);
    }
    const title = queued?.title ?? pb.title?.trim() ?? 'Playing on TV';
    const channel = queued?.channel ?? pb.channel?.trim() ?? null;
    const itemId = queued?.itemId ?? pb.item_id ?? null;
    const duration = Number.isFinite(pb.duration) && pb.duration > 0 ? pb.duration : 0;
    const currentTime = Number.isFinite(pb.current_time) && pb.current_time >= 0 ? pb.current_time : 0;

    this.activePlayback = {
      deviceId: device.id,
      deviceName: device.name,
      videoId: pb.video_id,
      itemId,
      title,
      channel,
      state: pb.state,
      currentTime,
      duration,
      origin: queued ? 'roche' : 'external',
    };
    this.#progress.reset(
      duration > 0 && currentTime > 0
        ? Math.min(MAX_VIDEO_PROGRESS_FRACTION, currentTime / duration)
        : 0,
    );
    this.#startPolling();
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

  #ensureVisibilityListener(): void {
    if (this.#visibilityHandler || typeof document === 'undefined') return;
    const onVisibility = () => {
      if (document.visibilityState !== 'visible') return;
      if (this.activePlayback) {
        void this.#pollActiveStatus();
      } else if (this.activeDeviceId && !this.#hasFreshStatus(this.activeDeviceId)) {
        this.#probeDeviceStatusQuietly(this.activeDeviceId);
      }
    };
    this.#visibilityHandler = onVisibility;
    document.addEventListener('visibilitychange', onVisibility);
  }

  #removeVisibilityListener(): void {
    if (this.#visibilityHandler && typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.#visibilityHandler);
      this.#visibilityHandler = null;
    }
  }

  #startPolling(): void {
    this.#stopPolling();
    if (!this.activePlayback || typeof window === 'undefined') return;

    this.#ensureVisibilityListener();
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
  }

  #stopPolling(): void {
    if (this.#pollTimer !== null) {
      clearInterval(this.#pollTimer);
      this.#pollTimer = null;
    }
  }

  async #pollActiveStatus(): Promise<void> {
    const pb = this.activePlayback;
    if (!pb || this.#pollInFlight) return;
    const reqGen = this.#playRequestGen;
    const seq = (this.#statusSeqByDevice.get(pb.deviceId) ?? 0) + 1;
    this.#statusSeqByDevice.set(pb.deviceId, seq);
    this.#pollInFlight = true;
    try {
      const res = await endpoints.tv.status(pb.deviceId);
      if ((this.#statusSeqByDevice.get(pb.deviceId) ?? 0) !== seq) {
        return;
      }
      this.#lastStatusCheckedAt.set(pb.deviceId, Date.now());
      this.deviceOnline = { ...this.deviceOnline, [pb.deviceId]: res.online };
      this.devicePlayback = {
        ...this.devicePlayback,
        [pb.deviceId]: res.online ? res.playback : null,
      };
      if (this.activeDeviceId === pb.deviceId && typeof res.volume === 'number') {
        this.activeVolume = res.volume;
      }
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
        this.#closeBar();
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
      this.flushProgress(false);
      this.#stopPolling();
      if (current.origin === 'external') {
        this.activePlayback = null;
      } else {
        this.activePlayback = { ...current, state: 'idle' };
      }
      return;
    }
    this.#applyPlaybackUpdate(res.playback);
  }

  #applyPlaybackUpdate(playback: TvPlaybackState | null): void {
    const current = this.activePlayback;
    if (!current) return;
    if (!playback || playback.state === 'idle') {
      this.flushProgress(false);
      this.#stopPolling();
      if (current.origin === 'external') {
        this.activePlayback = null;
      } else {
        this.activePlayback = { ...current, state: 'idle' };
      }
      return;
    }

    let nextItemId = current.itemId;
    let nextTitle = current.title;
    let nextChannel = current.channel;
    let nextVideoId = current.videoId;
    let nextOrigin: TvPlaybackOrigin = current.origin;
    let fallbackDuration = current.duration;

    // If SmartTube advanced to a different video, flush the previous video's progress and
    // switch metadata to the queued entry or enriched server metadata.
    if (playback.video_id && playback.video_id !== current.videoId) {
      this.flushProgress(false);
      const queued = this.#queuedItemsByVideoId.get(playback.video_id);
      if (queued) {
        this.#queuedItemsByVideoId.delete(playback.video_id);
      }
      nextVideoId = playback.video_id;
      nextItemId = queued?.itemId ?? playback.item_id ?? null;
      nextTitle = queued?.title ?? playback.title?.trim() ?? 'Playing on TV';
      nextChannel = queued?.channel ?? playback.channel?.trim() ?? null;
      nextOrigin = queued ? 'roche' : 'external';
      fallbackDuration = 0;
      const discoveredDur =
        Number.isFinite(playback.duration) && playback.duration > 0 ? playback.duration : 0;
      const discoveredTime =
        Number.isFinite(playback.current_time) && playback.current_time > 0
          ? playback.current_time
          : 0;
      this.#progress.reset(
        !queued && discoveredDur > 0 && discoveredTime > 0
          ? Math.min(MAX_VIDEO_PROGRESS_FRACTION, discoveredTime / discoveredDur)
          : 0,
      );
    } else {
      if ((!nextTitle || nextTitle === 'Playing on TV') && playback.title?.trim()) {
        nextTitle = playback.title.trim();
      }
      if (!nextChannel && playback.channel?.trim()) {
        nextChannel = playback.channel.trim();
      }
      if (!nextItemId && playback.item_id) {
        nextItemId = playback.item_id;
      }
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
      origin: nextOrigin,
    };

    if (
      nextOrigin === 'roche' &&
      nextItemId &&
      nextDuration > 0 &&
      nextTime > 0
    ) {
      const clamped = Math.min(MAX_VIDEO_PROGRESS_FRACTION, nextTime / nextDuration);
      this.#progress.reportPeriodic(nextItemId, clamped, false);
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
