<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { sendProgressBeacon } from '../lib/api/client';
  import { player } from '../lib/stores/player.svelte';
  import { PlaybackSeekController } from '../lib/stores/player/playbackPlan';
  import { toast } from '../lib/stores/toast.svelte';
  import { formatTrimClock } from '../lib/utils/playbackTrim';
  import { ProgressReporter } from '../lib/utils/progressReporter';

  interface Props {
    itemId: string;
    src: string;
    fallbackHref: string;
    poster?: string | null;
    readProgress: number;
    isVideoPodcast: boolean;
    playbackRate: number;
    skipIntroSecs: number;
    skipEndingSecs: number;
    resetKey?: number;
    currentTime?: number;
    playing?: boolean;
    onPodcastFinished: (opts: { skippedOutroSecs?: number; onUndoSuccess: () => void }) => void;
  }

  let {
    itemId,
    src,
    fallbackHref,
    poster = null,
    readProgress,
    isVideoPodcast,
    playbackRate,
    skipIntroSecs,
    skipEndingSecs,
    resetKey = 0,
    currentTime = $bindable(-1),
    playing = $bindable(false),
    onPodcastFinished,
  }: Props = $props();

  let videoEl = $state<HTMLVideoElement | null>(null);
  let videoError = $state(false);
  let autoFinishSent = false;
  let destroyed = false;
  let activeItemId: string | null = null;

  const seekCtrl = new PlaybackSeekController();
  const videoProgress = new ProgressReporter({
    source: 'video',
    minIntervalMs: 5_000,
    minPeriodicDelta: 0,
    minFlushDelta: 0,
  });

  export function pause(): void {
    if (videoEl && !videoEl.paused) {
      videoEl.pause();
    }
  }

  export function seekAndPlay(startSec: number): void {
    if (!videoEl) return;
    if (player.isPlaying) {
      player.pause();
    }
    videoError = false;
    const endingSecs = isVideoPodcast ? skipEndingSecs : 0;
    if (videoEl.readyState >= 1) {
      const dur = Number.isFinite(videoEl.duration) && videoEl.duration > 0 ? videoEl.duration : 0;
      const clamped = dur > 0 ? Math.max(0, Math.min(startSec, Math.max(0, dur - 1))) : startSec;
      seekCtrl.onUserSeek(clamped, dur, endingSecs);
      videoEl.currentTime = clamped;
      currentTime = clamped;
    } else {
      seekCtrl.deferExplicitSeek(startSec, 0, endingSecs);
      currentTime = startSec;
    }
    void videoEl.play().catch(() => {});
  }

  function flushProgress(keepalive: boolean, targetItemId = itemId): void {
    if (
      !autoFinishSent &&
      videoEl &&
      Number.isFinite(videoEl.duration) &&
      videoEl.duration > 0 &&
      videoEl.currentTime > 0
    ) {
      sendProgressBeacon(
        targetItemId,
        Math.max(0, Math.min(1, videoEl.currentTime / videoEl.duration)),
        'video',
        keepalive,
      );
    }
  }

  function applyIntroSeek(introTarget: number): void {
    if (!videoEl) return;
    const snapItemId = itemId;
    const snapResetKey = resetKey;
    seekCtrl.markExpectedInternalSeek(introTarget);
    videoEl.currentTime = introTarget;
    currentTime = introTarget;
    toast.show(`Skipped ${formatTrimClock(introTarget)} intro`, {
      undoLabel: 'Start at 0:00',
      onUndo: () => {
        if (!videoEl || destroyed || itemId !== snapItemId || resetKey !== snapResetKey) {
          return;
        }
        const dur = Number.isFinite(videoEl.duration) && videoEl.duration > 0 ? videoEl.duration : 0;
        seekCtrl.onUserSeek(0, dur, isVideoPodcast ? skipEndingSecs : 0);
        videoEl.currentTime = 0;
        currentTime = 0;
      },
    });
  }

  function triggerPodcastFinish(skippedOutroSecs?: number): void {
    if (autoFinishSent) return;
    autoFinishSent = true;
    videoProgress.force(itemId, 1, true);
    if (skippedOutroSecs) {
      if (videoEl && !videoEl.paused) {
        videoEl.pause();
      }
      playing = false;
    }
    const snapItemId = itemId;
    const snapResetKey = resetKey;
    onPodcastFinished({
      skippedOutroSecs,
      onUndoSuccess: () => {
        if (!destroyed && itemId === snapItemId && resetKey === snapResetKey) {
          autoFinishSent = false;
          seekCtrl.bypassSkipEnding();
        }
      },
    });
  }

  function handleLoadedMetadata(): void {
    if (!videoEl) return;
    if (isVideoPodcast) {
      videoEl.playbackRate = playbackRate;
    }
    const dur = Number.isFinite(videoEl.duration) && videoEl.duration > 0 ? videoEl.duration : 0;

    const action = seekCtrl.resolveLocalLoadedMetadata(dur);
    if (action.kind === 'seek') {
      videoEl.currentTime = action.targetSec;
      currentTime = action.targetSec;
      if (isVideoPodcast && dur > 0) {
        seekCtrl.updateSkipEndingBypass(action.targetSec, dur, skipEndingSecs);
      }
    } else if (action.kind === 'intro') {
      applyIntroSeek(action.targetSec);
    }
  }

  function handlePlay(): void {
    playing = true;
    if (player.isPlaying) {
      player.pause();
    }
    if (!videoEl || !isVideoPodcast || skipIntroSecs <= 0) return;
    const dur =
      videoEl.readyState >= 1 && Number.isFinite(videoEl.duration) && videoEl.duration > 0
        ? videoEl.duration
        : 0;
    const introTarget = seekCtrl.resolveLateHydratedIntro(skipIntroSecs, videoEl.currentTime, dur);
    if (introTarget !== null) {
      applyIntroSeek(introTarget);
    }
  }

  function handleSeeked(): void {
    if (!videoEl) return;
    const ct = videoEl.currentTime;
    const dur = videoEl.duration;
    if (seekCtrl.consumeInternalSeekedIfMatched(ct)) {
      return;
    }
    if (Number.isFinite(ct) && Number.isFinite(dur) && dur > 0) {
      currentTime = ct;
      if (isVideoPodcast) {
        seekCtrl.updateSkipEndingBypass(ct, dur, skipEndingSecs);
      }
    }
  }

  function handleTimeUpdate(): void {
    if (!videoEl) return;
    if (Number.isFinite(videoEl.currentTime)) {
      currentTime = videoEl.currentTime;
    }
    if (!Number.isFinite(videoEl.duration) || videoEl.duration <= 0) return;
    if (
      isVideoPodcast &&
      !autoFinishSent &&
      seekCtrl.shouldTriggerOutro(videoEl.currentTime, videoEl.duration, skipEndingSecs)
    ) {
      triggerPodcastFinish(skipEndingSecs);
      return;
    }
    const frac = Math.max(0, Math.min(1, videoEl.currentTime / videoEl.duration));
    if (frac >= 0.98) {
      if (!autoFinishSent) {
        if (isVideoPodcast) {
          triggerPodcastFinish();
        } else {
          autoFinishSent = true;
          videoProgress.force(itemId, frac, false);
        }
      }
      return;
    }
    videoProgress.reportPeriodic(itemId, frac, false);
  }

  function handlePause(): void {
    playing = false;
    if (!autoFinishSent && videoEl && Number.isFinite(videoEl.duration) && videoEl.duration > 0) {
      sendProgressBeacon(itemId, videoEl.currentTime / videoEl.duration, 'video', true);
    }
  }

  function handleEnded(): void {
    playing = false;
    if (autoFinishSent) return;
    if (isVideoPodcast) {
      triggerPodcastFinish();
    } else {
      autoFinishSent = true;
      sendProgressBeacon(itemId, 1, 'video', true);
    }
  }

  $effect.pre(() => {
    const currentItemId = itemId;
    if (activeItemId !== null && activeItemId !== currentItemId) {
      const departingItemId = activeItemId;
      untrack(() => flushProgress(true, departingItemId));
    }
    activeItemId = currentItemId;
  });

  $effect(() => {
    void itemId;
    void src;
    void resetKey;
    videoError = false;
    autoFinishSent = false;
    playing = false;
    currentTime = -1;
    videoProgress.reset(0);
    seekCtrl.planNewTrack({
      explicitStartSec: null,
      progress: untrack(() => readProgress),
      estDuration: 0,
      skipIntroSecs: 0,
      skipEndingSecs: untrack(() => (isVideoPodcast ? skipEndingSecs : 0)),
    });
  });

  $effect(() => {
    if (player.isPlaying && videoEl && !videoEl.paused) {
      videoEl.pause();
    }
  });

  $effect(() => {
    if (!videoEl || !isVideoPodcast) return;
    videoEl.playbackRate = playbackRate;
  });

  onMount(() => {
    const onPageHide = () => {
      flushProgress(true);
    };
    window.addEventListener('pagehide', onPageHide);
    return () => {
      flushProgress(true);
      destroyed = true;
      window.removeEventListener('pagehide', onPageHide);
    };
  });
</script>

<div class="reader-media-box">
  {#if videoError}
    <div class="video-error-fallback" role="alert">
      <p class="video-error-msg">Unable to play video stream in this browser.</p>
      <a
        class="btn btn-small btn-ghost"
        href={fallbackHref}
        target="_blank"
        rel="noopener noreferrer"
      >
        Open video stream ↗<span class="sr-only"> (opens in new tab)</span>
      </a>
    </div>
  {:else}
    <video
      bind:this={videoEl}
      controls
      preload="metadata"
      poster={poster ?? undefined}
      {src}
      onloadedmetadata={handleLoadedMetadata}
      onseeked={handleSeeked}
      onplay={handlePlay}
      ontimeupdate={handleTimeUpdate}
      onpause={handlePause}
      onended={handleEnded}
      onerror={() => {
        videoError = true;
        playing = false;
      }}
    >
      <track kind="captions" />
    </video>
  {/if}
</div>

<style>
  .reader-media-box {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    padding: 0.9rem 1rem;
    margin: 0 0 1.5rem;
  }

  .reader-media-box video {
    width: 100%;
    max-height: 28rem;
    background: #000;
    display: block;
  }

  .video-error-fallback {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem 1rem;
  }

  .video-error-msg {
    margin: 0;
    font-size: 0.9rem;
    color: var(--ink-soft);
  }
</style>
