<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import type { PodcastChapter } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import {
    dearrow,
    deriveDeArrowToggleState,
  } from '../lib/stores/dearrow.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { safeHttpHref, safeImageSrc } from '../lib/utils/format';
  import { createReaderController } from '../lib/utils/readerController.svelte';
  import { createReaderDwell } from '../lib/utils/readerDwell.svelte';
  import {
    buildAudioPlayPayload,
    resolveActiveChapterIndex,
    resolveVideoPodcastPlayback,
  } from '../lib/utils/readerItem';
  import { watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import { isUnmodifiedPrimaryClick } from '../lib/utils/video';
  import EpisodeChapters from '../components/EpisodeChapters.svelte';
  import Icons from '../components/Icons.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';
  import ReaderVideoPlayer from '../components/ReaderVideoPlayer.svelte';
  import LinkEntryModal from '../components/reader/LinkEntryModal.svelte';
  import ReaderArticleWorkspace from '../components/reader/ReaderArticleWorkspace.svelte';
  import ReaderFeedPrefsControls from '../components/reader/ReaderFeedPrefsControls.svelte';
  import ReaderFooterActions from '../components/reader/ReaderFooterActions.svelte';
  import ReaderItemHeader from '../components/reader/ReaderItemHeader.svelte';
  import ReaderPdfToolbar from '../components/reader/ReaderPdfToolbar.svelte';
  import ReaderSideRail from '../components/reader/ReaderSideRail.svelte';
  import ReaderVideoHero from '../components/reader/ReaderVideoHero.svelte';

  interface Props {
    id: string;
  }

  let { id }: Props = $props();

  let proseEl = $state<HTMLElement | null>(null);
  let videoPlayerRef = $state<ReturnType<typeof ReaderVideoPlayer> | null>(null);
  let videoHeroRef = $state<ReturnType<typeof ReaderVideoHero> | null>(null);
  let videoEmbedActive = $state(false);
  let failedHeroThumbSrc = $state<string | null>(null);
  let linkModalOpen = $state(false);
  let linkModalTriggerEl = $state<HTMLElement | null>(null);

  const ctrl = createReaderController({
    onBeforeLoad: () => reader.clearShortDwell(),
    onAfterLoad: () => {
      reader.recomputeReadPct();
      reader.scheduleShortDwell();
    },
    onClearShortDwell: () => reader.clearShortDwell(),
    onResetReadPct: () => reader.resetReadPct(),
    onRecomputeReadPct: () => reader.recomputeReadPct(),
    onScheduleShortDwell: () => reader.scheduleShortDwell(),
  });

  let data = $derived(ctrl.data);
  let meta = $derived(ctrl.meta);
  let dearrowState = $derived.by(() => {
    if (!data) return null;
    const videoUrl = meta.videoHref ?? data.detail.url;
    return dearrow.resolve({
      videoId: meta.youtubeVideoId,
      url: videoUrl,
      originalTitle: data.title_plain,
      originalThumbnailUrl: meta.videoThumbnailUrl,
      titleHtml: data.title_html,
    });
  });
  let displayTitlePlain = $derived(
    meta.isPrimaryTitleYouTube && dearrowState ? dearrowState.title : (data?.title_plain ?? ''),
  );
  let displayTitleHtml = $derived(
    meta.isPrimaryTitleYouTube && dearrowState ? dearrowState.titleHtml : data?.title_html,
  );
  let dearrowToggle = $derived(
    deriveDeArrowToggleState(dearrowState, {
      showTitle: meta.isPrimaryTitleYouTube,
      showThumbnail:
        !meta.isStaticVideo && Boolean(meta.videoSrc || (meta.hasVideoHero && !videoEmbedActive)),
      failedThumbnailSrc: failedHeroThumbSrc,
      ignoreThumbnailFailure: Boolean(meta.videoSrc),
    }),
  );
  let safeDeArrowPoster = $derived(
    dearrowState?.hasThumbnailOverride && !dearrowState.isShowingOriginal
      ? safeImageSrc(dearrowState.thumbnailUrl)
      : null,
  );
  let showAudioCoverHero = $derived(
    Boolean(data && meta.hasAudio && !meta.videoSrc && !meta.hasVideoHero),
  );
  const audioCoverImg = createFallbackImageState({
    getSrc: () => (showAudioCoverHero ? meta.audioArtworkUrl : null),
    getFallbackSrc: () => (showAudioCoverHero ? meta.audioArtworkFallbackUrl : null),
  });
  let audioHeroShowTitle = $derived(
    data?.audio_source?.feed_title?.trim() || meta.feedLabelText || meta.detailFeedTitle || '',
  );
  $effect(() => {
    if (data && meta.isPrimaryTitleYouTube && displayTitlePlain) {
      router.setTitle(displayTitlePlain);
    }
  });
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && meta.youtubeVideoId));
  let activeTvDeviceName = $derived(smartTube.activeDevice?.name ?? null);
  let activeTvLabel = $derived(activeTvDeviceName?.trim() || 'TV');
  let isCastingThisVideo = $derived(
    Boolean(
      meta.youtubeVideoId &&
        smartTube.activePlayback?.videoId === meta.youtubeVideoId &&
        smartTube.activePlayback.state !== 'idle',
    ),
  );
  let isTvVideoPlaying = $derived(
    isCastingThisVideo &&
      (smartTube.activePlayback?.state === 'playing' ||
        smartTube.activePlayback?.state === 'buffering'),
  );
  let useTvChapterState = $derived(isCastingThisVideo && !ctrl.videoPlaying && !videoEmbedActive);
  let videoFeedPref = $derived(meta.isVideoPodcast ? feedPrefs.get(meta.videoFeedId) : null);
  let videoPlayback = $derived(
    resolveVideoPodcastPlayback({
      isVideoPodcast: meta.isVideoPodcast,
      feedPref: videoFeedPref,
      globalRate: player.globalRate,
    }),
  );
  let audioTargetId = $derived(meta.audioEntryId ?? data?.detail.id ?? null);
  let inAudioQueue = $derived(
    audioTargetId
      ? audioQueue.has(audioTargetId) ||
          (!audioQueue.loaded && Boolean(data?.audio_source?.in_audio_queue))
      : false,
  );
  let isAudioLoaded = $derived(audioTargetId ? player.isItemLoaded(audioTargetId) : false);
  let isPlayingAudio = $derived(audioTargetId ? player.isItemPlaying(audioTargetId) : false);
  let activeChapterIndex = $derived(
    resolveActiveChapterIndex({
      hasData: Boolean(data),
      chapters: meta.chapters,
      isAudioLoaded,
      isAudioPlaying: isPlayingAudio,
      audioCurrentTime: player.track?.currentTime ?? null,
      hasVideoSrc: Boolean(meta.videoSrc || meta.youtubeVideoId),
      isVideoPlaying: useTvChapterState ? isTvVideoPlaying : ctrl.videoPlaying,
      videoCurrentTime: useTvChapterState
        ? (smartTube.activePlayback?.currentTime ?? -1)
        : ctrl.videoCurrentTime,
    }),
  );
  let isChapterMediaPlaying = $derived(
    (useTvChapterState && isTvVideoPlaying) ||
      ctrl.videoPlaying ||
      (isAudioLoaded && isPlayingAudio),
  );
  let showProseTools = $derived(Boolean(data?.content_html) && ctrl.pdfMode !== 'pdf');

  const reader = createReaderDwell({
    showProseTools: () => showProseTools,
    canAutoTrackScroll: ctrl.canAutoTrackScroll,
    hasDwellContent: () => Boolean(data && (data.content_html || data.summary_html)),
    onAutoFinish: ctrl.triggerScrollAutoFinish,
    onScrollFraction: ctrl.handleScrollFraction,
    onFlushProgress: ctrl.flushProgress,
    onStar: ctrl.toggleStar,
    onQueue: ctrl.toggleQueue,
    onDismiss: ctrl.toggleDismiss,
    getDiscussionHref: () => data?.discussions.map((d) => safeHttpHref(d.url)).find(Boolean) ?? null,
    onBack: () => router.navigate(ctrl.returnTo),
    onProseVideoPlay: () => {
      videoPlayerRef?.pause();
      videoHeroRef?.pause();
    },
  });

  let proseHtml = $derived(data?.content_html ?? data?.summary_html ?? null);
  let hasVisibleToc = $derived(reader.tocItems.length > 0 && ctrl.pdfMode !== 'pdf');

  $effect(() =>
    reader.bindProse(proseEl, proseHtml, {
      idPrefix: 'sec',
      getFallbackTitle: () => data?.title_plain ?? null,
    }),
  );

  $effect(() => {
    if (ctrl.videoPlaying && untrack(() => isTvVideoPlaying)) {
      void smartTube.control('pause');
    }
  });

  $effect(() => {
    const currentId = id;
    linkModalOpen = false;
    linkModalTriggerEl = null;
    ctrl.resetForNavigation();
    const initialView = untrack(() => router.route.query.get('view'));
    untrack(() => {
      void ctrl.loadReader(currentId, initialView);
    });
    return () => ctrl.abortLoad();
  });

  watchDataRevision(() => {
    if (!ctrl.fetchingFull) {
      void ctrl.loadReader(id, ctrl.pdfMode);
    }
  });

  onMount(() => player.onAudioAutoFinished(ctrl.handleAudioAutoFinished));

  function openLinkModal(triggerEl: HTMLElement | null): void {
    linkModalTriggerEl = triggerEl;
    linkModalOpen = true;
  }

  function playCurrentAudio(triggerEl: HTMLElement, startTimeSeconds?: number): void {
    if (!data) return;
    videoPlayerRef?.pause();
    videoHeroRef?.pause();
    reader.pauseProseVideos();
    if (isCastingThisVideo && isTvVideoPlaying) {
      void smartTube.control('pause');
    }
    player.playOrToggle(
      buildAudioPlayPayload({
        data,
        meta,
        triggerEl,
        startTimeSeconds,
        titleOverride: meta.isPrimaryTitleYouTube ? displayTitlePlain : undefined,
        titleHtmlOverride: meta.isPrimaryTitleYouTube ? (displayTitleHtml ?? null) : undefined,
      }),
    );
  }

  function handleVideoLinkClick(e: MouseEvent): void {
    if (canCastYouTube && isUnmodifiedPrimaryClick(e)) {
      e.preventDefault();
      handleCastCurrentVideo(videoHeroRef?.teardownForCast());
      return;
    }
    ctrl.handleVideoLinkClick(e);
    if (e.defaultPrevented) {
      videoPlayerRef?.pause();
      videoHeroRef?.teardownForCast();
      reader.pauseProseVideos();
    }
  }

  function handleCastCurrentVideo(startSeconds?: number): void {
    const resolvedStart = startSeconds ?? videoHeroRef?.teardownForCast();
    videoPlayerRef?.pause();
    reader.pauseProseVideos();
    ctrl.castCurrentVideo(resolvedStart);
  }

  function handleSelectChapter(
    chapter: PodcastChapter,
    _index: number,
    triggerEl: HTMLElement,
  ): void {
    if (!data) return;
    const startSec = chapter.start_ms / 1000;
    if (useTvChapterState && !isPlayingAudio) {
      smartTube.seekTo(startSec);
      return;
    }
    if (
      canCastYouTube &&
      !videoPlayerRef &&
      !videoEmbedActive &&
      !meta.hasAudio &&
      meta.youtubeVideoId
    ) {
      reader.pauseProseVideos();
      void smartTube.playVideo({
        videoId: meta.youtubeVideoId,
        itemId: meta.videoEntryId ?? data.detail.id,
        title: data.title_plain,
        channel: meta.videoChannelName,
        startSeconds: startSec,
        duration: data.video_source?.duration ?? (meta.isVideo ? data.detail.duration : null),
      });
      return;
    }
    const activeVideoPlayer = videoPlayerRef ?? (meta.youtubeVideoId ? videoHeroRef : null);
    if (activeVideoPlayer && (!meta.hasAudio || ctrl.videoPlaying)) {
      activeVideoPlayer.seekAndPlay(startSec);
      return;
    }
    if (meta.hasAudio) {
      playCurrentAudio(triggerEl, startSec);
      return;
    }
    activeVideoPlayer?.seekAndPlay(startSec);
  }
</script>

{#snippet railLinksExtra()}
  {#if meta.canLinkMoreSources}
    <button
      type="button"
      class="reader-rail-link reader-rail-link-btn"
      disabled={ctrl.linkBusy}
      onclick={(e) => openLinkModal(e.currentTarget as HTMLElement)}
    >
      {meta.hasLinkedSources ? 'Link another source…' : 'Link counterpart…'}
    </button>
  {/if}
  {#if data?.feed}
    <ReaderFeedPrefsControls
      feed={data.feed}
      canToggleFullContent={meta.canToggleFeedFullContent}
      busy={ctrl.feedPrefBusy}
      variant="rail"
      onToggleAutoFetch={ctrl.toggleFeedAutoFetch}
      onToggleShowInInbox={ctrl.toggleFeedShowInInbox}
    />
  {/if}
{/snippet}

<ReaderShell
  loading={ctrl.loading}
  ready={Boolean(data)}
  loadingLabel="Loading reader…"
  errorMsg={ctrl.errorMsg}
  readPct={reader.readPct}
  fontSizeIdx={reader.fontSizeIdx}
  {hasVisibleToc}
  articleItemId={data?.detail.id ?? ''}
  pdfMode={ctrl.pdfMode}
>
  {#if data}
    <ReaderItemHeader
      {data}
      {meta}
      {displayTitlePlain}
      {displayTitleHtml}
      dearrowCanToggleOriginal={Boolean((meta.videoSrc || !meta.hasVideoHero) && dearrowToggle.canToggle)}
      dearrowShowingOriginal={Boolean(dearrowState?.isShowingOriginal)}
      dearrowOverrideScope={dearrowToggle.scope}
      dearrowOverrideSummary={dearrowToggle.summary}
      onToggleDeArrowOriginal={() => {
        if (dearrowState?.videoId) {
          dearrow.toggleShowOriginal(dearrowState.videoId);
        }
      }}
      backHref={ctrl.returnTo}
      backLabel={ctrl.backLabel}
      {showProseTools}
      {hasVisibleToc}
      fontSizeIdx={reader.fontSizeIdx}
      tocItems={reader.tocItems}
      activeTocId={reader.activeTocId}
      {canCastYouTube}
      {activeTvDeviceName}
      {isPlayingAudio}
      {inAudioQueue}
      audioQueueBusy={ctrl.audioQueueBusy}
      fetchingFull={ctrl.fetchingFull}
      triageBusy={ctrl.triageBusy}
      feedPrefBusy={ctrl.feedPrefBusy}
      linkBusy={ctrl.linkBusy}
      onAdjustFont={reader.adjustFont}
      onToggleStar={ctrl.toggleStar}
      onToggleQueue={ctrl.toggleQueue}
      onResumeScroll={ctrl.resumeScroll}
      onVideoLinkClick={handleVideoLinkClick}
      onPlayAudio={playCurrentAudio}
      onPlayNextInQueue={ctrl.handlePlayNextInQueue}
      onToggleAudioQueue={ctrl.handleToggleAudioQueue}
      onFetchFullArticle={ctrl.handleFetchFullArticle}
      onToggleFeedAutoFetch={ctrl.toggleFeedAutoFetch}
      onToggleFeedShowInInbox={ctrl.toggleFeedShowInInbox}
      onOpenLinkModal={openLinkModal}
      onUnlinkSource={ctrl.unlinkSource}
      onSplitEntry={ctrl.splitCurrentEntry}
      onBeforeCastLinkedSource={() => {
        videoPlayerRef?.pause();
        videoHeroRef?.pause();
        reader.pauseProseVideos();
      }}
    />

    {#if data.pdf_media_id}
      <ReaderPdfToolbar
        pdfMediaId={data.pdf_media_id}
        pdfMode={ctrl.pdfMode}
        onSwitchMode={ctrl.switchPdfMode}
      />
    {/if}

    {#if meta.videoSrc}
      <ReaderVideoPlayer
        bind:this={videoPlayerRef}
        bind:currentTime={ctrl.videoCurrentTime}
        bind:playing={ctrl.videoPlaying}
        itemId={meta.videoEntryId ?? data.detail.id}
        src={meta.videoSrc}
        fallbackHref={meta.directVideoUrl ?? meta.videoSrc}
        poster={safeDeArrowPoster ?? meta.videoPoster}
        readProgress={meta.effectiveProgress}
        isVideoPodcast={meta.isVideoPodcast}
        playbackRate={videoPlayback.playbackRate}
        skipIntroSecs={videoPlayback.skipIntroSecs}
        skipEndingSecs={videoPlayback.skipEndingSecs}
        resetKey={ctrl.videoResetKey}
        onPodcastFinished={ctrl.handlePodcastVideoFinished}
      />
      {#if canCastYouTube}
        <div class="reader-simulcast-tv-bar" role="region" aria-label="Cast linked YouTube video to TV">
          <button
            type="button"
            class="btn btn-small btn-primary"
            onclick={() =>
              handleCastCurrentVideo(
                Number.isFinite(ctrl.videoCurrentTime) && ctrl.videoCurrentTime > 0
                  ? Math.floor(ctrl.videoCurrentTime)
                  : undefined,
              )}
          >
            <Icons name="tv" />
            <span>Cast to {activeTvLabel}</span>
          </button>
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={ctrl.queueCurrentVideoOnTv}
          >
            + TV Queue
          </button>
        </div>
      {/if}
    {:else if meta.hasVideoHero}
      <ReaderVideoHero
        bind:this={videoHeroRef}
        bind:currentTime={ctrl.videoCurrentTime}
        bind:playing={ctrl.videoPlaying}
        bind:embedActive={videoEmbedActive}
        thumbnailUrl={dearrowState?.thumbnailUrl ?? meta.videoThumbnailUrl}
        fallbackThumbnailUrl={dearrowState?.fallbackThumbnailUrl ?? meta.videoThumbnailFallbackUrl}
        itemHref={meta.videoHref}
        channelName={meta.videoHeroChannelName}
        durationDisplay={meta.videoDurationDisplay}
        isYouTubeVideo={meta.isYouTubeVideo}
        youtubeVideoId={meta.youtubeVideoId}
        titlePlain={displayTitlePlain || data.title_plain}
        itemId={meta.videoEntryId ?? data.detail.id}
        readProgress={meta.effectiveProgress}
        durationSeconds={data.video_source?.duration ?? (meta.isVideo ? data.detail.duration : null)}
        resetKey={ctrl.videoResetKey}
        isStaticVideo={meta.isStaticVideo}
        {canCastYouTube}
        {activeTvDeviceName}
        dearrowCanToggleOriginal={dearrowToggle.canToggle}
        dearrowShowingOriginal={Boolean(dearrowState?.isShowingOriginal)}
        dearrowOverrideScope={dearrowToggle.scope}
        dearrowOverrideSummary={dearrowToggle.summary}
        onPrimaryThumbnailFailed={(failedSrc) => {
          failedHeroThumbSrc = failedSrc;
        }}
        onToggleDeArrowOriginal={() => {
          if (dearrowState?.videoId) {
            dearrow.toggleShowOriginal(dearrowState.videoId);
          }
        }}
        onVideoLinkClick={handleVideoLinkClick}
        onCastVideo={handleCastCurrentVideo}
        onQueueVideoOnTv={ctrl.queueCurrentVideoOnTv}
        onPlayStart={() => reader.pauseProseVideos()}
      />
    {:else if showAudioCoverHero && audioCoverImg.hasImage && audioCoverImg.activeSrc}
      <div class="reader-media-box audio-hero-card" role="region" aria-label="Audio episode artwork and playback">
        {#key audioCoverImg.activeSrc}
          {@const expectedSrc = audioCoverImg.activeSrc}
          <img
            class="audio-hero-cover"
            src={expectedSrc}
            alt=""
            loading="lazy"
            decoding="async"
            draggable="false"
            referrerpolicy="no-referrer"
            onerror={() => audioCoverImg.handleError(expectedSrc)}
          />
        {/key}
        <div class="audio-hero-body">
          {#if audioHeroShowTitle || meta.durationDisplay}
            <div class="audio-hero-meta">
              {#if audioHeroShowTitle}
                <span class="audio-hero-show">{audioHeroShowTitle}</span>
              {/if}
              {#if audioHeroShowTitle && meta.durationDisplay}
                <span aria-hidden="true">·</span>
              {/if}
              {#if meta.durationDisplay}
                <span class="audio-hero-duration">{meta.durationDisplay}</span>
              {/if}
            </div>
          {/if}
          <div class="audio-hero-actions">
            <button
              type="button"
              class="btn btn-primary"
              aria-pressed={isPlayingAudio}
              onclick={(e) => playCurrentAudio(e.currentTarget as HTMLElement)}
            >
              <span aria-hidden="true">{isPlayingAudio ? '❚❚' : '▶'}</span>
              {isPlayingAudio ? 'Pause Episode' : 'Play Episode'}
            </button>
          </div>
        </div>
      </div>
    {/if}

    {#if meta.chapters.length > 0 && ctrl.pdfMode !== 'pdf'}
      <EpisodeChapters
        itemId={meta.audioEntryId ?? meta.videoEntryId ?? data.detail.id}
        chapters={meta.chapters}
        activeIndex={activeChapterIndex}
        isPlaying={isChapterMediaPlaying}
        onSelectChapter={handleSelectChapter}
      />
    {/if}

    <ReaderArticleWorkspace
      bind:proseEl
      contentHtml={data.content_html}
      summaryHtml={data.summary_html}
      pdfMediaId={data.pdf_media_id}
      pdfIframeLoaded={ctrl.pdfIframeLoaded}
      titlePlain={data.title_plain}
      thumbnailUrl={!meta.videoSrc && !meta.hasVideoHero && !showAudioCoverHero ? meta.articleLeadThumbnailUrl : null}
      fallbackThumbnailUrl={!meta.videoSrc && !meta.hasVideoHero && !showAudioCoverHero ? meta.articleLeadFallbackThumbnailUrl : null}
      hasVideoSrc={Boolean(meta.videoSrc)}
      isVideo={meta.isVideo}
      fetchErrorNotice={meta.fetchErrorNotice}
      itemHref={meta.itemHref}
      canFetchFullArticle={meta.canFetchFullArticle}
      fetchingFull={ctrl.fetchingFull}
      triageBusy={ctrl.triageBusy}
      onRetryFetch={ctrl.handleFetchFullArticle}
    />

    <ReaderFooterActions
      isFinished={meta.isFinished}
      isDismissed={meta.isDismissed}
      finishedLabel={meta.isVideo ? '✓ Watched' : '✓ Finished'}
      markFinishedLabel={meta.isVideo ? 'Mark Watched' : 'Mark Finished'}
      restoreLabel="Put Back to Inbox"
      endPrompt={meta.isVideo && !meta.isFinished ? 'Finished watching?' : null}
      triageDisabled={ctrl.triageBusy || ctrl.fetchingFull}
      canRank={Boolean(data.can_rank)}
      compareHref={meta.compareHref}
      onFinishToggle={ctrl.handleFinishToggle}
      onToggleDismiss={ctrl.toggleDismiss}
      tags={data.detail.tags}
      tagItemId={data.detail.id}
      tagInputId="reader-add-tag"
      onTagsUpdated={ctrl.updateTags}
    />

    <LinkEntryModal
      open={linkModalOpen}
      entryId={data.detail.id}
      entryTitle={displayTitlePlain || data.title_plain}
      busy={ctrl.linkBusy}
      returnFocusEl={linkModalTriggerEl}
      onLink={ctrl.linkCounterpart}
      onClose={() => {
        linkModalOpen = false;
      }}
    />
  {/if}

  {#snippet rail()}
    {#if data}
      <ReaderSideRail
        {hasVisibleToc}
        tocItems={reader.tocItems}
        activeTocId={reader.activeTocId}
        {showProseTools}
        fontSizeIdx={reader.fontSizeIdx}
        onAdjustFont={reader.adjustFont}
        isStarred={Boolean(data.detail.is_favorite)}
        onToggleStar={ctrl.toggleStar}
        isInQueue={Boolean(data.detail.in_want_to_read)}
        onToggleQueue={ctrl.toggleQueue}
        editMetadataHref={`/entries/${encodeURIComponent(data.detail.id)}?edit=1`}
        historyHref={`/entries/${encodeURIComponent(data.detail.id)}`}
        isFinished={meta.isFinished}
        compareHref={meta.compareHref}
        railLinksExtra={data.feed || meta.canLinkMoreSources ? railLinksExtra : undefined}
      />
    {/if}
  {/snippet}
</ReaderShell>

<style>
  .audio-hero-card {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 1rem 1.25rem;
    border-radius: 2px;
  }

  .audio-hero-cover {
    width: 6rem;
    height: 6rem;
    border-radius: 3px;
    border: 1px solid var(--rule);
    background: var(--paper);
    object-fit: cover;
    display: block;
    flex-shrink: 0;
    user-select: none;
    -webkit-user-drag: none;
  }

  .audio-hero-body {
    flex: 1 1 12rem;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 0.6rem;
  }

  .audio-hero-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem 0.5rem;
    font-size: 0.9rem;
    color: var(--ink-soft);
  }

  .audio-hero-show {
    font-family: var(--display);
    color: var(--ink);
  }

  .audio-hero-duration {
    font-family: var(--mono);
    font-size: 0.82rem;
    font-variant-numeric: tabular-nums;
  }

  .audio-hero-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.5rem;
  }

  .reader-simulcast-tv-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    margin: -0.4rem 0 1.25rem;
  }

  @media (max-width: 600px) {
    .audio-hero-cover {
      width: 4.5rem;
      height: 4.5rem;
    }
  }
</style>
