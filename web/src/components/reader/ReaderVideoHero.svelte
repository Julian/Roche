<script lang="ts">
  import { tick } from 'svelte';
  import { smartTube } from '../../lib/cast/smarttube.svelte';
  import type { DeArrowOverrideScope } from '../../lib/stores/dearrow.svelte';
  import { player } from '../../lib/stores/player.svelte';
  import { createFallbackImageState } from '../../lib/utils/fallbackImage.svelte';
  import { formatClockDuration } from '../../lib/utils/format';
  import { safeHttpHref } from '../../lib/utils/urlSecurity';
  import { computeVideoResumeSeconds } from '../../lib/utils/video';
  import { isValidYouTubeVideoId } from '../../lib/utils/youtubeEmbed';
  import DeArrowOriginalToggle from '../DeArrowOriginalToggle.svelte';
  import Icons from '../Icons.svelte';
  import YouTubeEmbedPlayer from '../YouTubeEmbedPlayer.svelte';

  interface Props {
    thumbnailUrl: string | null;
    fallbackThumbnailUrl?: string | null;
    itemHref: string | null;
    channelName: string | null;
    durationDisplay: string | null;
    isYouTubeVideo: boolean;
    youtubeVideoId?: string | null;
    titlePlain?: string;
    itemId?: string | null;
    readProgress?: number;
    durationSeconds?: number | null;
    resetKey?: number;
    currentTime?: number;
    playing?: boolean;
    embedActive?: boolean;
    isStaticVideo?: boolean;
    canCastYouTube: boolean;
    activeTvDeviceName: string | null;
    dearrowCanToggleOriginal?: boolean;
    dearrowShowingOriginal?: boolean;
    dearrowOverrideScope?: DeArrowOverrideScope;
    dearrowOverrideSummary?: string | null;
    onPrimaryThumbnailFailed?: (failedSrc: string | null) => void;
    onToggleDeArrowOriginal?: () => void;
    onVideoLinkClick?: (e: MouseEvent) => void;
    onCastVideo: (startSeconds?: number) => void;
    onQueueVideoOnTv: () => void;
    onPlayStart?: () => void;
  }

  let {
    thumbnailUrl,
    fallbackThumbnailUrl = null,
    itemHref,
    channelName,
    durationDisplay,
    isYouTubeVideo,
    youtubeVideoId = null,
    titlePlain = '',
    itemId = null,
    readProgress = 0,
    durationSeconds = null,
    resetKey = 0,
    currentTime = $bindable(-1),
    playing = $bindable(false),
    embedActive = $bindable(false),
    isStaticVideo = false,
    canCastYouTube,
    activeTvDeviceName,
    dearrowCanToggleOriginal = false,
    dearrowShowingOriginal = false,
    dearrowOverrideScope = 'both',
    dearrowOverrideSummary = null,
    onPrimaryThumbnailFailed,
    onToggleDeArrowOriginal,
    onVideoLinkClick,
    onCastVideo,
    onQueueVideoOnTv,
    onPlayStart,
  }: Props = $props();

  let validYoutubeVideoId = $derived(isValidYouTubeVideoId(youtubeVideoId) ? youtubeVideoId : null);
  let safeItemHref = $derived(safeHttpHref(itemHref));
  let canEmbedYouTube = $derived(Boolean(validYoutubeVideoId));
  let embedKey = $derived(`${validYoutubeVideoId ?? ''}\0${resetKey}`);
  let embedLaunch = $state<{ key: string; startSeconds: number | null } | null>(null);
  let isEmbedMounted = $derived(Boolean(validYoutubeVideoId) && embedLaunch?.key === embedKey);
  let explicitStartSeconds = $derived(
    embedLaunch?.key === embedKey ? embedLaunch.startSeconds : null,
  );
  let embedRef = $state<ReturnType<typeof YouTubeEmbedPlayer> | null>(null);
  let staticStageId = $derived(
    validYoutubeVideoId ? `static-video-stage-${validYoutubeVideoId}` : undefined,
  );
  let lastEmbedKey: string | null = null;

  let resumeSeconds = $derived(computeVideoResumeSeconds(readProgress, durationSeconds));
  let resumeDisplay = $derived(
    resumeSeconds !== undefined ? formatClockDuration(resumeSeconds) : null,
  );
  let tvLabel = $derived(activeTvDeviceName?.trim() || 'TV');
  let playButtonAriaLabel = $derived.by(() => {
    const cleanTitle = titlePlain.trim();
    if (canCastYouTube) {
      if (resumeDisplay) {
        return cleanTitle
          ? `Resume ${resumeDisplay} on ${tvLabel}: ${cleanTitle}`
          : `Resume ${resumeDisplay} on ${tvLabel}`;
      }
      return cleanTitle
        ? `Cast to ${tvLabel}: ${cleanTitle}`
        : `Cast YouTube video to ${tvLabel}`;
    }
    if (resumeDisplay) {
      return cleanTitle
        ? `Resume ${resumeDisplay}: ${cleanTitle}`
        : `Resume ${resumeDisplay}`;
    }
    return cleanTitle ? `Play video: ${cleanTitle}` : 'Play YouTube video';
  });
  let showEmbedFooterBar = $derived(
    Boolean(channelName || durationDisplay || safeItemHref || canCastYouTube || dearrowCanToggleOriginal),
  );

  const thumb = createFallbackImageState({
    getSrc: () => thumbnailUrl,
    getFallbackSrc: () => fallbackThumbnailUrl,
    onPrimaryFailed: (failedSrc) => onPrimaryThumbnailFailed?.(failedSrc),
  });

  // Synchronously keep bound `embedActive` and playback state aligned when navigating between videos.
  $effect.pre(() => {
    const currentKey = embedKey;
    if (lastEmbedKey !== null && lastEmbedKey !== currentKey) {
      embedLaunch = null;
      playing = false;
      currentTime = -1;
    }
    lastEmbedKey = currentKey;
    embedActive = isEmbedMounted;
  });

  export function pause(): void {
    embedRef?.pause();
    playing = false;
  }

  export function teardownForCast(): number | undefined {
    const handoffSec =
      isEmbedMounted && Number.isFinite(currentTime) && currentTime > 0
        ? Math.floor(currentTime)
        : undefined;
    embedRef?.pause();
    if (isEmbedMounted) {
      embedLaunch = null;
      playing = false;
    }
    return handoffSec;
  }

  export function seekAndPlay(startSec: number): void {
    if (!canEmbedYouTube || !Number.isFinite(startSec)) return;
    const clamped = Math.max(0, startSec);
    if (player.isPlaying) {
      player.pause();
    }
    onPlayStart?.();
    if (isEmbedMounted && embedRef) {
      embedRef.seekAndPlay(clamped);
    } else {
      currentTime = clamped;
      embedLaunch = { key: embedKey, startSeconds: clamped };
    }
  }

  async function startEmbed(): Promise<void> {
    if (!canEmbedYouTube) return;
    if (player.isPlaying) {
      player.pause();
    }
    let tvHandoffSec: number | null = null;
    const tvPb = smartTube.activePlayback;
    if (tvPb && tvPb.state !== 'idle') {
      if (tvPb.videoId === validYoutubeVideoId && Number.isFinite(tvPb.currentTime) && tvPb.currentTime > 0) {
        tvHandoffSec = Math.floor(tvPb.currentTime);
      }
      if (tvPb.state === 'playing' || tvPb.state === 'buffering') {
        void smartTube.control('pause');
      }
    }
    onPlayStart?.();
    embedLaunch = { key: embedKey, startSeconds: tvHandoffSec };
    await tick();
    embedRef?.focus();
  }

  async function toggleStaticEmbed(): Promise<void> {
    if (!canEmbedYouTube) return;
    if (isEmbedMounted) {
      embedLaunch = null;
      playing = false;
      return;
    }
    await startEmbed();
  }

  function handleFacadeClick(): void {
    if (canCastYouTube) {
      handleCastClick();
      return;
    }
    void startEmbed();
  }

  function handleCastClick(): void {
    onCastVideo(teardownForCast());
  }

  function handleExternalWatchClick(): void {
    embedRef?.pause();
  }
</script>

{#if isStaticVideo}
  <div class="reader-media-box video-static-wrap" role="region" aria-label="Secondary video upload">
    <div class="video-static-strip">
      <div class="video-static-info">
        <span class="video-static-label">
          {isYouTubeVideo ? 'YouTube upload (static image)' : 'Video upload (static image)'}
        </span>
        {#if channelName}
          <span aria-hidden="true">·</span>
          <span class="video-static-channel">{channelName}</span>
        {/if}
        {#if durationDisplay}
          <span aria-hidden="true">·</span>
          <span class="video-hero-duration">{durationDisplay}</span>
        {/if}
      </div>

      {#if canEmbedYouTube || safeItemHref || canCastYouTube || dearrowCanToggleOriginal}
        <div class="video-static-actions">
          {#if canCastYouTube}
            <button
              type="button"
              class="btn btn-small btn-primary"
              onclick={handleCastClick}
            >
              <Icons name="tv" />
              <span>Cast to {tvLabel}</span>
            </button>
            <button
              type="button"
              class="btn btn-small btn-ghost"
              onclick={onQueueVideoOnTv}
            >
              + TV Queue
            </button>
          {/if}
          {#if canEmbedYouTube}
            <button
              type="button"
              class="btn btn-small btn-ghost"
              aria-expanded={isEmbedMounted}
              aria-controls={isEmbedMounted ? staticStageId : undefined}
              onclick={() => void toggleStaticEmbed()}
            >
              {#if isEmbedMounted}
                Hide video
              {:else}
                <span aria-hidden="true">▶</span> {canCastYouTube ? 'Play here' : 'Play video'}
              {/if}
            </button>
          {/if}
          {#if dearrowCanToggleOriginal && onToggleDeArrowOriginal}
            <DeArrowOriginalToggle
              showingOriginal={dearrowShowingOriginal}
              size="small"
              scope={dearrowOverrideScope}
              overrideSummary={dearrowOverrideSummary}
              onclick={onToggleDeArrowOriginal}
            />
          {/if}
          {#if safeItemHref}
            <a
              class="btn btn-small btn-ghost"
              href={safeItemHref}
              target="_blank"
              rel="noopener noreferrer"
              onclick={handleExternalWatchClick}
            >
              {isYouTubeVideo ? 'Watch on YouTube ↗' : 'Watch Video ↗'}
              <span class="sr-only"> (opens in new tab)</span>
            </a>
          {/if}
        </div>
      {/if}
    </div>

    {#if isEmbedMounted && validYoutubeVideoId}
      <div id={staticStageId} class="video-stage video-static-stage">
        <YouTubeEmbedPlayer
          bind:this={embedRef}
          bind:currentTime
          bind:playing
          videoId={validYoutubeVideoId}
          title={titlePlain || 'YouTube video'}
          {itemId}
          {readProgress}
          {durationSeconds}
          startSeconds={explicitStartSeconds}
          externalHref={safeItemHref}
          {resetKey}
          {onPlayStart}
        />
      </div>
    {/if}
  </div>
{:else if canEmbedYouTube && validYoutubeVideoId}
  <div class="reader-media-box video-embed-card" role="region" aria-label="YouTube video player">
    <div class="video-stage">
      {#if isEmbedMounted}
        <YouTubeEmbedPlayer
          bind:this={embedRef}
          bind:currentTime
          bind:playing
          videoId={validYoutubeVideoId}
          title={titlePlain || 'YouTube video'}
          {itemId}
          {readProgress}
          {durationSeconds}
          startSeconds={explicitStartSeconds}
          externalHref={safeItemHref}
          {resetKey}
          {onPlayStart}
        />
      {:else}
        <button
          type="button"
          class="video-facade-btn"
          aria-label={playButtonAriaLabel}
          onclick={handleFacadeClick}
        >
          {#if thumb.hasImage && thumb.activeSrc}
            {#key thumb.activeSrc}
              {@const expectedSrc = thumb.activeSrc}
              <img
                class="video-facade-thumb"
                src={expectedSrc}
                alt=""
                loading="lazy"
                decoding="async"
                referrerpolicy="no-referrer"
                onerror={() => thumb.handleError(expectedSrc)}
              />
            {/key}
          {:else}
            <span class="video-facade-placeholder" aria-hidden="true">
              <Icons name="film" size={32} />
            </span>
          {/if}
          <span class="video-facade-play" aria-hidden="true">
            <span class="video-facade-play-triangle"></span>
          </span>
        </button>
        {#if canCastYouTube}
          <span class="video-facade-badge video-facade-cast" aria-hidden="true">
            <Icons name="tv" size={13} />
            <span class="video-facade-cast-label">Cast to {tvLabel}</span>
          </span>
        {/if}
        {#if resumeDisplay}
          <span class="video-facade-badge video-facade-resume" aria-hidden="true">
            Resume {resumeDisplay}
          </span>
        {/if}
        {#if durationDisplay}
          <span class="video-facade-badge video-facade-duration" aria-hidden="true">
            {durationDisplay}
          </span>
        {/if}
      {/if}
    </div>

    {#if showEmbedFooterBar}
      <div class="video-embed-bar">
        {#if channelName || durationDisplay}
          <div class="video-hero-meta">
            {#if channelName}
              <span class="video-hero-channel">{channelName}</span>
            {/if}
            {#if channelName && durationDisplay}
              <span aria-hidden="true">·</span>
            {/if}
            {#if durationDisplay}
              <span class="video-hero-duration">{durationDisplay}</span>
            {/if}
          </div>
        {/if}

        {#if safeItemHref || canCastYouTube || dearrowCanToggleOriginal}
          <div class="video-hero-actions">
            {#if canCastYouTube}
              <button
                type="button"
                class="btn btn-small btn-primary"
                onclick={handleCastClick}
              >
                <Icons name="tv" />
                <span>Cast to {tvLabel}</span>
              </button>
              <button
                type="button"
                class="btn btn-small btn-ghost"
                onclick={onQueueVideoOnTv}
              >
                + TV Queue
              </button>
              {#if !isEmbedMounted}
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  onclick={() => void startEmbed()}
                >
                  <span aria-hidden="true">▶</span> Play here
                </button>
              {/if}
            {/if}
            {#if dearrowCanToggleOriginal && onToggleDeArrowOriginal}
              <DeArrowOriginalToggle
                showingOriginal={dearrowShowingOriginal}
                size="small"
                scope={dearrowOverrideScope}
                overrideSummary={dearrowOverrideSummary}
                onclick={onToggleDeArrowOriginal}
              />
            {/if}
            {#if safeItemHref}
              <a
                class="btn btn-small btn-ghost"
                href={safeItemHref}
                target="_blank"
                rel="noopener noreferrer"
                onclick={handleExternalWatchClick}
              >
                Watch on YouTube ↗
                <span class="sr-only"> (opens in new tab)</span>
              </a>
            {/if}
          </div>
        {/if}
      </div>
    {/if}
  </div>
{:else}
  <div class="reader-media-box video-hero-card">
    {#if thumb.hasAnyCandidate}
      {#snippet thumbContent()}
        {#if thumb.hasImage && thumb.activeSrc}
          {#key thumb.activeSrc}
            {@const expectedSrc = thumb.activeSrc}
            <img
              class="video-hero-thumb"
              src={expectedSrc}
              alt=""
              loading="lazy"
              referrerpolicy="no-referrer"
              onerror={() => thumb.handleError(expectedSrc)}
            />
          {/key}
        {:else}
          <div class="video-hero-thumb video-hero-thumb-placeholder" aria-hidden="true">
            <Icons name="film" size={24} />
          </div>
        {/if}
      {/snippet}
      {#if safeItemHref}
        <a
          class="video-hero-thumb-link"
          href={safeItemHref}
          target="_blank"
          rel="noopener noreferrer"
          tabindex="-1"
          aria-hidden="true"
          onclick={onVideoLinkClick}
        >
          {@render thumbContent()}
        </a>
      {:else}
        <div class="video-hero-thumb-link">
          {@render thumbContent()}
        </div>
      {/if}
    {/if}
    <div class="video-hero-body">
      {#if channelName || durationDisplay}
        <div class="video-hero-meta">
          {#if channelName}
            <span class="video-hero-channel">{channelName}</span>
          {/if}
          {#if channelName && durationDisplay}
            <span aria-hidden="true">·</span>
          {/if}
          {#if durationDisplay}
            <span class="video-hero-duration">{durationDisplay}</span>
          {/if}
        </div>
      {/if}
      {#if safeItemHref || dearrowCanToggleOriginal}
        <div class="video-hero-actions">
          {#if safeItemHref}
            <a
              class="btn btn-primary"
              href={safeItemHref}
              target="_blank"
              rel="noopener noreferrer"
            >
              {isYouTubeVideo ? 'Watch on YouTube ↗' : 'Watch Video ↗'}
              <span class="sr-only"> (opens in new tab)</span>
            </a>
          {/if}
          {#if dearrowCanToggleOriginal && onToggleDeArrowOriginal}
            <DeArrowOriginalToggle
              showingOriginal={dearrowShowingOriginal}
              size="default"
              scope={dearrowOverrideScope}
              overrideSummary={dearrowOverrideSummary}
              onclick={onToggleDeArrowOriginal}
            />
          {/if}
        </div>
      {/if}
    </div>
  </div>
{/if}

<style>
  .video-embed-card {
    display: flex;
    flex-direction: column;
    gap: 0.7rem;
    border-radius: 2px;
  }

  .video-stage {
    position: relative;
    width: 100%;
    aspect-ratio: 16 / 9;
    background: #000;
    border-radius: 2px;
    border: 1px solid var(--rule);
    overflow: hidden;
  }

  .video-stage:has(.video-facade-btn:focus-visible),
  .video-stage:has(:global(.yt-embed-frame:focus-visible)) {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }

  .video-facade-btn {
    position: relative;
    display: block;
    width: 100%;
    height: 100%;
    padding: 0;
    border: 0;
    background: #000;
    cursor: pointer;
    overflow: hidden;
  }

  .video-facade-btn:focus-visible {
    outline: none;
    box-shadow: inset 0 0 0 2px #fbf7ed;
  }

  .video-facade-thumb {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
    transition: transform 180ms ease, filter 180ms ease;
  }

  .video-facade-btn:hover .video-facade-thumb,
  .video-facade-btn:focus-visible .video-facade-thumb {
    filter: brightness(0.9);
  }

  .video-facade-placeholder {
    width: 100%;
    height: 100%;
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    color: var(--ink-faint);
  }

  .video-facade-play {
    position: absolute;
    inset: 0;
    margin: auto;
    width: 4rem;
    height: 4rem;
    border-radius: 999px;
    background: rgba(20, 17, 13, 0.8);
    border: 2px solid rgba(251, 247, 237, 0.94);
    display: flex;
    align-items: center;
    justify-content: center;
    transition: transform 140ms ease, background-color 140ms ease;
  }

  .video-facade-play-triangle {
    width: 0;
    height: 0;
    margin-left: 0.25rem;
    border-style: solid;
    border-width: 0.72rem 0 0.72rem 1.25rem;
    border-color: transparent transparent transparent #fbf7ed;
  }

  .video-facade-btn:hover .video-facade-play,
  .video-facade-btn:focus-visible .video-facade-play {
    background: rgba(20, 17, 13, 0.94);
    transform: scale(1.06);
  }

  .video-facade-badge {
    position: absolute;
    bottom: 0.65rem;
    padding: 0.2rem 0.5rem;
    border-radius: 2px;
    background: rgba(20, 17, 13, 0.92);
    color: #fbf7ed;
    border: 1px solid rgba(251, 247, 237, 0.22);
    font-family: var(--mono);
    font-size: 0.78rem;
    font-variant-numeric: tabular-nums;
    line-height: 1.3;
    pointer-events: none;
  }

  .video-facade-cast {
    top: 0.65rem;
    left: 0.65rem;
    bottom: auto;
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    font-family: var(--serif);
    font-weight: 600;
    max-width: calc(100% - 1.3rem);
    white-space: nowrap;
    overflow: hidden;
  }

  .video-facade-cast :global(.icon) {
    flex-shrink: 0;
  }

  .video-facade-cast-label {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .video-facade-resume {
    left: 0.65rem;
  }

  .video-facade-duration {
    right: 0.65rem;
  }

  .video-embed-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 0.85rem;
  }

  .video-hero-card {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 1rem 1.25rem;
    border-radius: 2px;
  }

  .video-static-wrap {
    display: flex;
    flex-direction: column;
    gap: 0.7rem;
    padding: 0.55rem 0.85rem;
    border-radius: 2px;
  }

  .video-static-strip {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 0.85rem;
  }

  .video-static-stage {
    margin-bottom: 0.2rem;
  }

  .video-static-info {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.3rem 0.45rem;
    font-size: 0.84rem;
    color: var(--ink-soft);
    min-width: 0;
  }

  .video-static-label {
    color: var(--ink-soft);
  }

  .video-static-channel {
    font-family: var(--display);
    color: var(--ink);
  }

  .video-static-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }

  .video-hero-thumb-link {
    flex: 0 1 15rem;
    max-width: 100%;
    display: block;
    text-decoration: none;
  }

  .video-hero-thumb {
    width: 100%;
    aspect-ratio: 16 / 9;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    display: block;
  }

  .video-hero-thumb-placeholder {
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    color: var(--ink-faint);
  }

  .video-hero-body {
    flex: 1 1 12rem;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 0.65rem;
  }

  .video-hero-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem 0.5rem;
    font-size: 0.9rem;
    color: var(--ink-soft);
  }

  .video-hero-channel {
    font-family: var(--display);
    color: var(--ink);
  }

  .video-hero-duration {
    font-family: var(--mono);
    font-size: 0.82rem;
    font-variant-numeric: tabular-nums;
  }

  .video-hero-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
  }

  @media (max-width: 600px) {
    .video-embed-card {
      padding: 0.7rem;
    }
  }

  @media (forced-colors: active) {
    .video-stage:has(.video-facade-btn:focus-visible),
    .video-stage:has(:global(.yt-embed-frame:focus-visible)) {
      outline: 2px solid Highlight;
    }
    .video-facade-badge {
      border-color: CanvasText;
    }
  }
</style>
