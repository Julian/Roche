<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import type { PodcastChapter } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { safeHttpHref } from '../lib/utils/format';
  import { createReaderController } from '../lib/utils/readerController.svelte';
  import { createReaderDwell } from '../lib/utils/readerDwell.svelte';
  import {
    buildAudioPlayPayload,
    resolveActiveChapterIndex,
    resolveVideoPodcastPlayback,
  } from '../lib/utils/readerItem';
  import { watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import EpisodeChapters from '../components/EpisodeChapters.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';
  import ReaderVideoPlayer from '../components/ReaderVideoPlayer.svelte';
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
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && meta.youtubeVideoId));
  let activeTvDeviceName = $derived(smartTube.activeDevice?.name ?? null);
  let videoFeedPref = $derived(meta.isVideoPodcast ? feedPrefs.get(meta.videoFeedId) : null);
  let videoPlayback = $derived(
    resolveVideoPodcastPlayback({
      isVideoPodcast: meta.isVideoPodcast,
      feedPref: videoFeedPref,
      globalRate: player.globalRate,
    }),
  );
  let inAudioQueue = $derived(data ? audioQueue.has(data.detail.id) : false);
  let isAudioLoaded = $derived(data ? player.isItemLoaded(data.detail.id) : false);
  let isPlayingAudio = $derived(data ? player.isItemPlaying(data.detail.id) : false);
  let activeChapterIndex = $derived(
    resolveActiveChapterIndex({
      hasData: Boolean(data),
      chapters: meta.chapters,
      isAudioLoaded,
      audioCurrentTime: player.track?.currentTime ?? null,
      hasVideoSrc: Boolean(meta.videoSrc),
      videoCurrentTime: ctrl.videoCurrentTime,
    }),
  );
  let isChapterMediaPlaying = $derived(isAudioLoaded ? isPlayingAudio : ctrl.videoPlaying);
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
  });

  let contentHtml = $derived(data?.content_html ?? null);
  let hasVisibleToc = $derived(reader.tocItems.length > 0 && ctrl.pdfMode !== 'pdf');

  $effect(() =>
    reader.bindProse(proseEl, contentHtml, {
      idPrefix: 'sec',
      getFallbackTitle: () => (data ? data.title_plain : null),
    }),
  );

  $effect(() => {
    const currentId = id;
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

  function playCurrentAudio(triggerEl: HTMLElement, startTimeSeconds?: number): void {
    if (!data) return;
    videoPlayerRef?.pause();
    player.playOrToggle(
      buildAudioPlayPayload({
        data,
        meta,
        triggerEl,
        startTimeSeconds,
      }),
    );
  }

  function handleSelectChapter(
    chapter: PodcastChapter,
    _index: number,
    triggerEl: HTMLElement,
  ): void {
    if (!data) return;
    const startSec = chapter.start_ms / 1000;
    if (videoPlayerRef && (!meta.hasAudio || ctrl.videoPlaying)) {
      videoPlayerRef.seekAndPlay(startSec);
      return;
    }
    if (meta.hasAudio) {
      playCurrentAudio(triggerEl, startSec);
      return;
    }
    videoPlayerRef?.seekAndPlay(startSec);
  }
</script>

{#snippet railLinksFeedPrefs()}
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
      onAdjustFont={reader.adjustFont}
      onToggleStar={ctrl.toggleStar}
      onToggleQueue={ctrl.toggleQueue}
      onResumeScroll={ctrl.resumeScroll}
      onVideoLinkClick={ctrl.handleVideoLinkClick}
      onPlayAudio={playCurrentAudio}
      onPlayNextInQueue={ctrl.handlePlayNextInQueue}
      onToggleAudioQueue={ctrl.handleToggleAudioQueue}
      onFetchFullArticle={ctrl.handleFetchFullArticle}
      onToggleFeedAutoFetch={ctrl.toggleFeedAutoFetch}
      onToggleFeedShowInInbox={ctrl.toggleFeedShowInInbox}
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
        itemId={data.detail.id}
        src={meta.videoSrc}
        fallbackHref={meta.directVideoUrl ?? meta.videoSrc}
        poster={meta.videoPoster}
        readProgress={data.detail.read_progress}
        isVideoPodcast={meta.isVideoPodcast}
        playbackRate={videoPlayback.playbackRate}
        skipIntroSecs={videoPlayback.skipIntroSecs}
        skipEndingSecs={videoPlayback.skipEndingSecs}
        resetKey={ctrl.videoResetKey}
        onPodcastFinished={ctrl.handlePodcastVideoFinished}
      />
    {:else if meta.isVideo}
      <ReaderVideoHero
        thumbnailUrl={data.detail.thumbnail_url}
        itemHref={meta.itemHref}
        channelName={meta.videoHeroChannelName}
        durationDisplay={meta.durationDisplay}
        isYouTubeVideo={meta.isYouTubeVideo}
        {canCastYouTube}
        {activeTvDeviceName}
        onVideoLinkClick={ctrl.handleVideoLinkClick}
        onCastVideo={ctrl.castCurrentVideo}
        onQueueVideoOnTv={ctrl.queueCurrentVideoOnTv}
      />
    {/if}

    {#if meta.chapters.length > 0 && ctrl.pdfMode !== 'pdf'}
      <EpisodeChapters
        itemId={data.detail.id}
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
        railLinksExtra={data.feed ? railLinksFeedPrefs : undefined}
      />
    {/if}
  {/snippet}
</ReaderShell>
