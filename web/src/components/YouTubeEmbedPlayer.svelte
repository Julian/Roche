<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { IN_PROGRESS_MIN_PROGRESS, READER_AUTO_READ_THRESHOLD } from '../lib/api/types';
  import { player } from '../lib/stores/player.svelte';
  import { computePlaybackFraction, ProgressReporter } from '../lib/utils/progressReporter';
  import { safeHttpHref } from '../lib/utils/urlSecurity';
  import { computeVideoResumeSeconds } from '../lib/utils/video';
  import {
    buildYouTubeEmbedUrl,
    isValidYouTubeVideoId,
    YOUTUBE_EMBED_ALLOW,
    YOUTUBE_EMBED_REFERRER_POLICY,
    YOUTUBE_EMBED_SANDBOX,
    YOUTUBE_PLAYER_STATE,
    YouTubeEmbedBridge,
  } from '../lib/utils/youtubeEmbed';

  interface Props {
    videoId: string;
    title: string;
    itemId?: string | null;
    readProgress?: number;
    durationSeconds?: number | null;
    startSeconds?: number | null;
    autoplay?: boolean;
    externalHref?: string | null;
    resetKey?: number;
    currentTime?: number;
    playing?: boolean;
    onPlayStart?: () => void;
  }

  let {
    videoId,
    title,
    itemId = null,
    readProgress = 0,
    durationSeconds = null,
    startSeconds = null,
    autoplay = true,
    externalHref = null,
    resetKey = 0,
    currentTime = $bindable(-1),
    playing = $bindable(false),
    onPlayStart,
  }: Props = $props();

  let iframeEl = $state<HTMLIFrameElement | null>(null);
  let errorBoxEl = $state<HTMLDivElement | null>(null);
  let embedError = $state<string | null>(null);
  let retryNonce = $state(0);
  let overrideStartSeconds = $state<number | null>(null);

  let bridge: YouTubeEmbedBridge | null = null;
  let autoFinishSent = false;
  let hasPlayedOrSeeked = false;
  let hasStartedPlayback = false;
  let pendingLateResume = false;
  let lateResumeTargetSec: number | null = null;
  let lateResumeUntilMs = 0;
  let lastCurrentTime = 0;
  let lastDuration = 0;
  let activeItemId: string | null = null;
  let activeDurationSeconds: number | null = null;
  let lastMountKey: string | null = null;

  const videoProgress = new ProgressReporter({
    source: 'video',
    minIntervalMs: 5_000,
    minPeriodicDelta: 0.005,
    minFlushDelta: 0.0005,
  });

  function resolveInitialStart(): { startSec: number | undefined; needsLateResume: boolean } {
    const explicitStart = overrideStartSeconds ?? untrack(() => startSeconds);
    if (typeof explicitStart === 'number' && Number.isFinite(explicitStart) && explicitStart >= 0) {
      return { startSec: Math.floor(explicitStart), needsLateResume: false };
    }
    const progress = untrack(() => readProgress);
    const dur = untrack(() => durationSeconds);
    const resumeSec = computeVideoResumeSeconds(progress, dur);
    if (resumeSec !== undefined) {
      return { startSec: resumeSec, needsLateResume: false };
    }
    const hasPendingProgress =
      typeof progress === 'number' &&
      Number.isFinite(progress) &&
      progress >= IN_PROGRESS_MIN_PROGRESS &&
      progress < READER_AUTO_READ_THRESHOLD;
    const missingDuration = typeof dur !== 'number' || !Number.isFinite(dur) || dur <= 0;
    return { startSec: undefined, needsLateResume: hasPendingProgress && missingDuration };
  }

  let embedSpec = $derived.by(() => {
    void resetKey;
    void retryNonce;
    const { startSec, needsLateResume } = resolveInitialStart();
    const src = buildYouTubeEmbedUrl(videoId, {
      autoplay: untrack(() => autoplay),
      startSeconds: startSec,
      enableJsApi: true,
    });
    return { src, startSec, needsLateResume };
  });

  let embedSrc = $derived(embedSpec.src);

  let fallbackWatchHref = $derived(
    safeHttpHref(externalHref) ??
      (isValidYouTubeVideoId(videoId) ? `https://www.youtube.com/watch?v=${videoId}` : null),
  );

  export function focus(): void {
    if (embedError || !embedSrc) {
      errorBoxEl?.focus();
    } else {
      iframeEl?.focus();
    }
  }

  export function pause(): void {
    bridge?.pause();
    playing = false;
  }

  export function seekAndPlay(startSec: number): void {
    if (!Number.isFinite(startSec)) return;
    const clamped = Math.max(0, startSec);
    if (player.isPlaying) {
      player.pause();
    }
    hasPlayedOrSeeked = true;
    pendingLateResume = false;
    lateResumeTargetSec = null;
    lateResumeUntilMs = 0;
    lastCurrentTime = clamped;
    currentTime = clamped;
    onPlayStart?.();
    if (embedError || !bridge) {
      overrideStartSeconds = clamped;
      embedError = null;
      return;
    }
    bridge.seekTo(clamped, true);
  }

  function flushProgress(
    keepalive: boolean,
    targetItemId = activeItemId,
    fallbackDuration = activeDurationSeconds,
  ): void {
    if (!targetItemId || autoFinishSent || !hasPlayedOrSeeked) return;
    const effectiveDur = lastDuration > 0 ? lastDuration : (fallbackDuration ?? 0);
    if (lastCurrentTime > 0 && effectiveDur > 0) {
      const frac = computePlaybackFraction(lastCurrentTime, effectiveDur);
      if (frac !== null) {
        videoProgress.flush(targetItemId, frac, keepalive);
      }
    }
  }

  async function handleRetry(): Promise<void> {
    embedError = null;
    retryNonce += 1;
    await tick();
    iframeEl?.focus();
  }

  // Synchronously flush departing item progress before activeItemId/duration props advance.
  $effect.pre(() => {
    const currentItemId = itemId;
    const currentDur = durationSeconds;
    if (activeItemId !== null && activeItemId !== currentItemId) {
      const departingItemId = activeItemId;
      const departingDur = activeDurationSeconds;
      untrack(() => flushProgress(true, departingItemId, departingDur));
      autoFinishSent = false;
      videoProgress.reset(untrack(() => readProgress));
    } else if (activeItemId === null && currentItemId !== null) {
      // Item promoted (e.g. BoardReaderPage starred/queued while playing): keep playback state intact.
      autoFinishSent = false;
      videoProgress.reset(untrack(() => readProgress));
    }
    activeItemId = currentItemId;
    activeDurationSeconds = currentDur;
  });

  // Reset per-video state only when videoId or resetKey changes (never on itemId promotion alone).
  $effect.pre(() => {
    const mountKey = `${videoId}\0${resetKey}`;
    if (mountKey === lastMountKey) return;
    lastMountKey = mountKey;
    embedError = null;
    overrideStartSeconds = null;
    autoFinishSent = false;
    lastDuration = 0;
    playing = false;
    const initialExplicit = untrack(() => startSeconds);
    const hasExplicitStart =
      typeof initialExplicit === 'number' &&
      Number.isFinite(initialExplicit) &&
      initialExplicit >= 0;
    hasPlayedOrSeeked = hasExplicitStart;
    hasStartedPlayback = false;
    pendingLateResume = false;
    lateResumeTargetSec = null;
    lateResumeUntilMs = 0;
    lastCurrentTime = hasExplicitStart ? Math.max(0, initialExplicit) : 0;
    currentTime = hasExplicitStart ? Math.max(0, initialExplicit) : -1;
    videoProgress.reset(untrack(() => readProgress));
  });

  $effect(() => {
    const el = iframeEl;
    const spec = embedSpec;
    if (!el || !spec.src) {
      bridge?.destroy();
      bridge = null;
      return;
    }

    pendingLateResume = spec.needsLateResume;
    lateResumeTargetSec = null;
    lateResumeUntilMs = 0;

    const nextBridge = new YouTubeEmbedBridge(el, {
      onStateChange: (state) => {
        if (state === YOUTUBE_PLAYER_STATE.PLAYING) {
          hasPlayedOrSeeked = true;
          hasStartedPlayback = true;
          playing = true;
          embedError = null;
          if (player.isPlaying) {
            player.pause();
          }
          onPlayStart?.();
        } else if (state === YOUTUBE_PLAYER_STATE.PAUSED) {
          playing = false;
          if (lastCurrentTime > 0) {
            hasPlayedOrSeeked = true;
          }
          flushProgress(true);
        } else if (state === YOUTUBE_PLAYER_STATE.ENDED) {
          hasPlayedOrSeeked = true;
          playing = false;
          if (activeItemId && !autoFinishSent) {
            autoFinishSent = true;
            videoProgress.force(activeItemId, 1, true);
          }
        }
      },
      onTimeUpdate: (ct, dur) => {
        if (dur > 0) {
          lastDuration = dur;
        }
        if (pendingLateResume && dur > 0) {
          pendingLateResume = false;
          const resumeSec = computeVideoResumeSeconds(untrack(() => readProgress), dur);
          if (resumeSec !== undefined) {
            hasPlayedOrSeeked = true;
            lateResumeTargetSec = resumeSec;
            lateResumeUntilMs = Date.now() + 3_000;
            lastCurrentTime = resumeSec;
            currentTime = resumeSec;
            nextBridge.seekTo(resumeSec, untrack(() => autoplay));
            return;
          }
        }
        // Ignore in-flight pre-seek ticks while late resume seekTo() is settling so saved progress is not wiped.
        if (lateResumeTargetSec !== null) {
          if (ct >= lateResumeTargetSec - 2 || Date.now() >= lateResumeUntilMs) {
            lateResumeTargetSec = null;
            lateResumeUntilMs = 0;
          } else {
            return;
          }
        }
        // Ignore initialDelivery ct=0 before playback starts so we never wipe saved progress or clobber a >0 chapter seek.
        if (ct <= 0 && (!hasPlayedOrSeeked || (!hasStartedPlayback && lastCurrentTime > 0))) {
          return;
        }
        lastCurrentTime = ct;
        currentTime = ct;
        if (!hasPlayedOrSeeked || ct <= 0) return;
        const effectiveDur = dur > 0 ? dur : (activeDurationSeconds ?? 0);
        if (!activeItemId || effectiveDur <= 0) return;
        const frac = computePlaybackFraction(ct, effectiveDur);
        if (frac === null) return;
        if (frac >= READER_AUTO_READ_THRESHOLD) {
          if (!autoFinishSent) {
            autoFinishSent = true;
            videoProgress.force(activeItemId, frac, false);
          }
          return;
        }
        videoProgress.reportPeriodic(activeItemId, frac, false);
      },
      onError: (_code, message) => {
        const hadFocus = typeof document !== 'undefined' && document.activeElement === el;
        playing = false;
        embedError = message;
        if (hadFocus) {
          void tick().then(() => {
            errorBoxEl?.focus();
          });
        }
      },
    });
    bridge = nextBridge;
    nextBridge.start();

    return () => {
      lateResumeTargetSec = null;
      lateResumeUntilMs = 0;
      nextBridge.destroy();
      if (bridge === nextBridge) {
        bridge = null;
      }
    };
  });

  // Track only AudioPlayerBar false -> true transitions so flipping `playing` during pause handoff
  // cannot microtask-race with async `<audio>.pause()` and pause both players.
  let wasAudioPlaying = untrack(() => player.isPlaying);
  $effect(() => {
    const audioPlaying = player.isPlaying;
    if (audioPlaying && !wasAudioPlaying) {
      if (
        untrack(() => playing) ||
        bridge?.playerState === YOUTUBE_PLAYER_STATE.BUFFERING ||
        (bridge !== null && !bridge.ready)
      ) {
        bridge?.pause();
      }
    }
    wasAudioPlaying = audioPlaying;
  });

  onMount(() => {
    if (autoplay && player.isPlaying) {
      player.pause();
    }
    const onPageHide = () => {
      flushProgress(true);
    };
    window.addEventListener('pagehide', onPageHide);
    return () => {
      flushProgress(true);
      window.removeEventListener('pagehide', onPageHide);
    };
  });
</script>

{#if embedError || !embedSrc}
  <div bind:this={errorBoxEl} class="yt-embed-error" role="alert" tabindex="-1">
    <p class="yt-embed-error-msg">
      {embedError ?? 'Unable to load the embedded YouTube player.'}
    </p>
    <div class="yt-embed-error-actions">
      {#if fallbackWatchHref}
        <a
          class="btn btn-small btn-primary"
          href={fallbackWatchHref}
          target="_blank"
          rel="noopener noreferrer"
        >
          Watch on YouTube ↗<span class="sr-only"> (opens in new tab)</span>
        </a>
      {/if}
      {#if embedSrc}
        <button type="button" class="btn btn-small btn-ghost" onclick={() => void handleRetry()}>
          Try Again
        </button>
      {/if}
    </div>
  </div>
{:else}
  {#key embedSrc}
    <iframe
      bind:this={iframeEl}
      class="yt-embed-frame"
      src={embedSrc}
      title={title || 'YouTube video player'}
      allow={YOUTUBE_EMBED_ALLOW}
      allowfullscreen
      sandbox={YOUTUBE_EMBED_SANDBOX}
      referrerpolicy={YOUTUBE_EMBED_REFERRER_POLICY}
      loading="eager"
    ></iframe>
  {/key}
{/if}

<style>
  .yt-embed-frame {
    width: 100%;
    height: 100%;
    border: 0;
    display: block;
    background: #000;
  }

  .yt-embed-frame:focus-visible {
    outline: none;
  }

  .yt-embed-error {
    width: 100%;
    height: 100%;
    box-sizing: border-box;
    padding: 1.25rem;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    text-align: center;
    gap: 0.75rem;
    background: var(--paper-deep);
    color: var(--ink);
  }

  .yt-embed-error:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  .yt-embed-error-msg {
    margin: 0;
    max-width: 30rem;
    font-size: 0.92rem;
    color: var(--ink-soft);
  }

  .yt-embed-error-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: center;
    gap: 0.5rem;
  }
</style>
