<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import type { PodcastChapter } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { createEpubReaderController } from '../lib/utils/epubController.svelte';
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { safeHttpHref, safeImageSrc } from '../lib/utils/format';
  import { createReaderController } from '../lib/utils/readerController.svelte';
  import { createReaderDwell } from '../lib/utils/readerDwell.svelte';
  import { createReaderLinks } from '../lib/utils/readerLinks.svelte';
  import {
    buildAudioPlayPayload,
    resolveActiveChapterIndex,
    resolveVideoPodcastPlayback,
  } from '../lib/utils/readerItem';
  import { watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import { resolveLocalThumbnailUrl } from '../lib/utils/thumbnails';
  import { createVideoHeroController } from '../lib/utils/videoHero.svelte';
  import EpisodeChapters from '../components/EpisodeChapters.svelte';
  import FallbackImg from '../components/FallbackImg.svelte';
  import Icons from '../components/Icons.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';
  import ReaderVideoPlayer from '../components/ReaderVideoPlayer.svelte';
  import LinkEntryModal from '../components/reader/LinkEntryModal.svelte';
  import ReaderArticleWorkspace from '../components/reader/ReaderArticleWorkspace.svelte';
  import ReaderEpubSearchPanel from '../components/reader/ReaderEpubSearchPanel.svelte';
  import ReaderEpubTocList from '../components/reader/ReaderEpubTocList.svelte';
  import ReaderEpubToolbar from '../components/reader/ReaderEpubToolbar.svelte';
  import ReaderEpubWorkspace from '../components/reader/ReaderEpubWorkspace.svelte';
  import ReaderFallbackCard from '../components/reader/ReaderFallbackCard.svelte';
  import ReaderFeedPrefsControls from '../components/reader/ReaderFeedPrefsControls.svelte';
  import ReaderFooterActions from '../components/reader/ReaderFooterActions.svelte';
  import ReaderItemHeader from '../components/reader/ReaderItemHeader.svelte';
  import ReaderLinkOverlay from '../components/reader/ReaderLinkOverlay.svelte';
  import ReaderPdfToolbar from '../components/reader/ReaderPdfToolbar.svelte';
  import ReaderRebroadcastBar from '../components/reader/ReaderRebroadcastBar.svelte';
  import ReaderSideRail from '../components/reader/ReaderSideRail.svelte';
  import ReaderVideoHero from '../components/reader/ReaderVideoHero.svelte';

  interface Props {
    id: string;
  }

  let { id }: Props = $props();

  let proseEl = $state<HTMLElement | null>(null);
  let fallbackSummaryEl = $state<HTMLElement | null>(null);
  let epubProseEl = $state<HTMLElement | null>(null);
  let epubChapterRegionEl = $state<HTMLElement | null>(null);
  let epubSearchBtnEl = $state<HTMLButtonElement | null>(null);
  let videoPlayerRef = $state<ReturnType<typeof ReaderVideoPlayer> | null>(null);
  let linkModalOpen = $state(false);
  let linkModalMode = $state<'simulcast' | 'rebroadcast'>('simulcast');
  let linkModalTriggerEl = $state<HTMLElement | null>(null);
  let loadedEpubKey: string | null = null;

  const ctrl = createReaderController({
    onBeforeLoad: () => reader.clearShortDwell(),
    onBeforeTriage: () => epub.waitForPendingPersist(),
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
  let hasEpubMedia = $derived(Boolean(data?.epub_media_id));
  const epub = createEpubReaderController({
    canPersistProgress: () =>
      Boolean(ctrl.data && ctrl.data.triage_state === 'new' && !ctrl.triageBusy),
    canAutoFinish: () =>
      Boolean(
        ctrl.data &&
        ctrl.data.triage_state === 'new' &&
        !ctrl.triageBusy &&
        !ctrl.suppressAutoFinish,
      ),
    onAutoFinish: (position) => ctrl.triggerEpubAutoFinish(position),
    onFocusChapter: () => epubChapterRegionEl?.focus({ preventScroll: true }),
  });
  let hasLoadedEpub = $derived(Boolean(hasEpubMedia && epub.pkg));
  let epubCoverUrl = $derived(
    hasEpubMedia
      ? resolveLocalThumbnailUrl(epub.coverMediaId ?? data?.detail.thumbnail_media_id)
      : null,
  );
  let epubBookMetaLine = $derived.by(() => {
    const md = epub.pkg?.metadata;
    if (!hasLoadedEpub || !md) return null;
    const parts: string[] = [];
    if (md.series_name?.trim()) {
      const idx = md.series_index?.trim();
      parts.push(idx ? `${md.series_name.trim()} #${idx}` : md.series_name.trim());
    }
    if (md.publisher?.trim()) {
      parts.push(md.publisher.trim());
    }
    return parts.length > 0 ? parts.join(' · ') : null;
  });
  const videoHero = createVideoHeroController({
    getSource: () => {
      if (!data) return null;
      return {
        url: meta.videoHref ?? data.detail.url,
        itemHref: meta.videoHref,
        youtubeVideoId: meta.youtubeVideoId,
        isYouTubeVideo: meta.isYouTubeVideo,
        originalTitle: data.title_plain,
        titleHtml: data.title_html,
        applyDeArrowTitle: meta.isPrimaryTitleYouTube,
        originalThumbnailUrl: meta.videoThumbnailUrl,
        fallbackThumbnailUrl: meta.videoThumbnailFallbackUrl,
        heroChannelName: meta.videoHeroChannelName,
        castChannelName: meta.videoChannelName,
        itemId: meta.videoEntryId ?? data.detail.id,
        readProgress: meta.effectiveProgress,
        durationSeconds:
          data.video_source?.duration ?? (meta.isVideo ? data.detail.duration : null),
        isStaticVideo: meta.isStaticVideo,
        ignoreThumbnailFailure: Boolean(meta.videoSrc),
        resetKey: ctrl.videoResetKey,
      };
    },
    isThumbnailVisible: (embedActive) =>
      !meta.isStaticVideo && Boolean(meta.videoSrc || (meta.hasVideoHero && !embedActive)),
    onPauseOtherMedia: () => {
      videoPlayerRef?.pause();
      reader.pauseProseVideos();
    },
    onCast: (startSeconds) => ctrl.castCurrentVideo(startSeconds),
  });
  let safeDeArrowPoster = $derived(
    videoHero.dearrowState?.hasThumbnailOverride && !videoHero.dearrowState.isShowingOriginal
      ? safeImageSrc(videoHero.dearrowState.thumbnailUrl)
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
    if (data && meta.isPrimaryTitleYouTube && videoHero.displayTitlePlain) {
      router.setTitle(videoHero.displayTitlePlain);
    }
  });
  let activeTvLabel = $derived(videoHero.activeTvDeviceName?.trim() || 'TV');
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
  let useTvChapterState = $derived(
    isCastingThisVideo && !ctrl.videoPlaying && !videoHero.embedActive,
  );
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
  let showProseTools = $derived(
    Boolean(
      hasLoadedEpub || (!hasEpubMedia && data?.content_html?.trim() && ctrl.pdfMode !== 'pdf'),
    ),
  );
  let editionParam = $derived(router.route.query.get('edition'));
  let readerHeadingEl = $state<HTMLElement | null>(null);

  const reader = createReaderDwell({
    showProseTools: () => showProseTools,
    canAutoTrackScroll: ctrl.canAutoTrackScroll,
    hasDwellContent: () =>
      Boolean(
        data &&
        !hasEpubMedia &&
        !meta.isEpub &&
        (data.content_html?.trim() || (!meta.isPaper && data.summary_html?.trim())),
      ),
    onAutoFinish: ctrl.triggerScrollAutoFinish,
    onScrollSnapshot: (snap) => {
      if (hasEpubMedia) {
        epub.handleScrollSnapshot(snap);
      }
    },
    onScrollFraction: ctrl.handleScrollFraction,
    onFlushProgress: (keepalive) => {
      if (hasEpubMedia) {
        epub.flushProgress(keepalive);
      } else {
        ctrl.flushProgress(keepalive);
      }
    },
    onStar: ctrl.toggleStar,
    onQueue: ctrl.toggleQueue,
    onDismiss: ctrl.toggleDismiss,
    getDiscussionHref: () =>
      data?.discussions.map((d) => safeHttpHref(d.url)).find(Boolean) ?? null,
    onBack: () => router.navigate(ctrl.returnTo),
    hasChapterNav: () => hasLoadedEpub,
    onPrevChapter: () => epub.goToPrevChapter(),
    onNextChapter: () => epub.goToNextChapter(),
    onOpenSearch: () => epub.openSearch(),
    closeSearchPanel: () => {
      const closed = epub.closeSearch();
      if (closed) {
        epubSearchBtnEl?.focus();
      }
      return closed;
    },
    onProseVideoPlay: () => {
      videoPlayerRef?.pause();
      videoHero.pause();
    },
  });

  let proseHtml = $derived(
    data?.content_html?.trim()
      ? data.content_html
      : data?.summary_html?.trim()
        ? data.summary_html
        : null,
  );
  let linksProseEl = $derived(hasEpubMedia ? epubProseEl : (proseEl ?? fallbackSummaryEl));
  let proseLinksKey = $derived(
    hasEpubMedia
      ? data && epub.chapter
        ? `${data.detail.id}:epub:${epub.chapter.spine_index}`
        : null
      : data && proseHtml
        ? `${data.detail.id}:${proseHtml}`
        : null,
  );
  let hasVisibleToc = $derived(
    hasEpubMedia ? epub.toc.length > 0 : reader.tocItems.length > 0 && ctrl.pdfMode !== 'pdf',
  );

  const revisionWatcher = watchDataRevision(() => {
    readerLinks.clearCache();
    if (!ctrl.fetchingFull) {
      if (hasEpubMedia && (epub.errorMsg || epub.chapterError)) {
        loadedEpubKey = null;
      }
      void ctrl.loadReader(id, ctrl.pdfMode, editionParam);
    }
  });

  const readerLinks = createReaderLinks({
    getOrigin: () => ({
      source: data
        ? {
            entry_id: data.detail.id,
            title: data.title_plain,
            url: safeHttpHref(data.detail.url) ?? null,
            source_name: data.feed_title_plain ?? null,
          }
        : null,
      selfEntryIds: data
        ? [
            data.detail.id,
            ...data.linked_sources.map((s) => s.entry_id),
            ...(data.rebroadcast?.editions.map((e) => e.entry_id) ?? []),
            ...(data.rebroadcast?.requested_entry_id ? [data.rebroadcast.requested_entry_id] : []),
          ]
        : [],
      selfUrls: data ? [data.detail.url, ...data.linked_sources.map((s) => s.url)] : [],
    }),
    getReturnTo: () => router.fullPath,
    onBeforeCast: () => pauseActiveMediaForCast(),
    onMutated: () => {
      refresh.invalidateData();
      revisionWatcher.sync();
    },
  });

  $effect(() =>
    reader.bindProse(hasEpubMedia ? null : proseEl, hasEpubMedia ? null : proseHtml, {
      idPrefix: 'sec',
      getFallbackTitle: () => data?.title_plain ?? null,
    }),
  );

  $effect(() => {
    const itemId = data?.detail.id ?? null;
    const epubMediaId = data?.epub_media_id ?? null;
    const nextKey = itemId && epubMediaId ? `${itemId}:${epubMediaId}` : null;
    if (nextKey === loadedEpubKey) return;
    loadedEpubKey = nextKey;
    if (!nextKey || !itemId) {
      untrack(() => epub.reset());
      return;
    }
    const savedPos = untrack(() => data?.epub_position ?? null);
    untrack(() => {
      void epub.loadPackage(itemId, savedPos);
    });
  });

  $effect(() => {
    const el = linksProseEl;
    const key = proseLinksKey;
    return untrack(() => readerLinks.bindProse(el, key));
  });

  $effect(() => {
    if (ctrl.videoPlaying && untrack(() => isTvVideoPlaying)) {
      void smartTube.control('pause');
    }
  });

  $effect(() => {
    const currentId = id;
    const currentEdition = editionParam;
    linkModalOpen = false;
    linkModalTriggerEl = null;
    untrack(() => {
      loadedEpubKey = null;
      epub.reset();
      readerLinks.close();
      readerLinks.clearCache();
      ctrl.resetForNavigation();
    });
    const initialView = untrack(() => router.route.query.get('view'));
    untrack(() => {
      void ctrl.loadReader(currentId, initialView, currentEdition);
    });
    return () => ctrl.abortLoad();
  });

  onMount(() => player.onAudioAutoFinished(ctrl.handleAudioAutoFinished));

  function handleCloseEpubSearch(): void {
    epub.closeSearch();
    epubSearchBtnEl?.focus();
  }

  function openDocumentUploadModal(): void {
    modals.openQuickLog('upload');
  }

  function openLinkModal(
    triggerEl: HTMLElement | null,
    mode: 'simulcast' | 'rebroadcast' = 'simulcast',
  ): void {
    linkModalMode = mode;
    linkModalTriggerEl = triggerEl;
    linkModalOpen = true;
  }

  function openRebroadcastLinkModal(triggerEl: HTMLElement | null): void {
    openLinkModal(triggerEl, 'rebroadcast');
  }

  function pauseActiveMediaForCast(): void {
    videoPlayerRef?.pause();
    videoHero.pause();
    reader.pauseProseVideos();
  }

  function playCurrentAudio(triggerEl: HTMLElement, startTimeSeconds?: number): void {
    if (!data) return;
    videoPlayerRef?.pause();
    videoHero.pause();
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
        titleOverride: meta.isPrimaryTitleYouTube ? videoHero.displayTitlePlain : undefined,
        titleHtmlOverride: meta.isPrimaryTitleYouTube
          ? (videoHero.displayTitleHtml ?? null)
          : undefined,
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
    if (useTvChapterState && !isPlayingAudio) {
      smartTube.seekTo(startSec);
      return;
    }
    if (
      videoHero.canCastYouTube &&
      !videoPlayerRef &&
      !videoHero.embedActive &&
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
        explicitStart: true,
        duration: data.video_source?.duration ?? (meta.isVideo ? data.detail.duration : null),
      });
      return;
    }
    const activeVideoPlayer = videoPlayerRef ?? (meta.youtubeVideoId ? videoHero : null);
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

{#snippet epubTocContent()}
  <ReaderEpubTocList
    entries={epub.toc}
    activeIndex={epub.activeTocIndex}
    onSelect={epub.selectTocEntry}
  />
{/snippet}

{#snippet missingEpubActions()}
  <button type="button" class="btn btn-primary" onclick={openDocumentUploadModal}>
    Upload EPUB…
  </button>
  {#if meta.itemHref}
    <a class="btn btn-ghost" href={meta.itemHref} target="_blank" rel="noopener noreferrer">
      Open Original ↗<span class="sr-only">(opens in new tab)</span>
    </a>
  {/if}
{/snippet}

{#snippet railLinksExtra()}
  {#if meta.canLinkMoreSources}
    <button
      type="button"
      class="reader-rail-link reader-rail-link-btn"
      disabled={ctrl.linkBusy}
      onclick={(e) => openLinkModal(e.currentTarget, 'simulcast')}
    >
      {meta.hasLinkedSources ? 'Link another source…' : 'Link counterpart…'}
    </button>
  {/if}
  {#if meta.canLinkRebroadcast}
    <button
      type="button"
      class="reader-rail-link reader-rail-link-btn"
      disabled={ctrl.linkBusy}
      onclick={(e) => openRebroadcastLinkModal(e.currentTarget)}
    >
      Link rebroadcast…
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
  showProgressBar={hasEpubMedia ? hasLoadedEpub : ctrl.canAutoTrackScroll()}
  readPct={hasEpubMedia ? epub.bookProgressPct : reader.readPct}
  fontSizeIdx={reader.fontSizeIdx}
  {hasVisibleToc}
  articleItemId={data?.detail.id ?? ''}
  pdfMode={hasEpubMedia ? null : ctrl.pdfMode}
>
  {#if data}
    <ReaderItemHeader
      bind:headingEl={readerHeadingEl}
      {data}
      {ctrl}
      {reader}
      {showProseTools}
      {hasVisibleToc}
      tocContent={hasEpubMedia && epub.toc.length > 0 ? epubTocContent : undefined}
      tocCount={hasEpubMedia ? epub.toc.length : undefined}
      readingTimeLabel={
        hasEpubMedia && epub.chapter?.reading_minutes
          ? `${epub.chapter.reading_minutes} min chapter`
          : null
      }
      bookMetaLine={epubBookMetaLine}
      dearrow={{
        titlePlain: videoHero.displayTitlePlain,
        titleHtml: videoHero.displayTitleHtml,
        canToggleOriginal: Boolean(
          (meta.videoSrc || !meta.hasVideoHero) && videoHero.dearrowToggle.canToggle,
        ),
        showingOriginal: Boolean(videoHero.dearrowState?.isShowingOriginal),
        overrideScope: videoHero.dearrowToggle.scope,
        overrideSummary: videoHero.dearrowToggle.summary,
        onToggleOriginal: videoHero.toggleDeArrowOriginal,
      }}
      audio={{
        isPlaying: isPlayingAudio,
        inQueue: inAudioQueue,
        onPlay: playCurrentAudio,
      }}
      cast={{
        canCastYouTube: videoHero.canCastYouTube,
        activeTvDeviceName: videoHero.activeTvDeviceName,
        onVideoLinkClick: videoHero.handleVideoLinkClick,
        onBeforeCastLinkedSource: pauseActiveMediaForCast,
      }}
      onOpenLinkModal={openLinkModal}
      onOpenRebroadcastLinkModal={openRebroadcastLinkModal}
    />

    {#if data.rebroadcast || data.standalone_rebroadcast}
      <ReaderRebroadcastBar
        rebroadcast={data.rebroadcast}
        standalone={data.standalone_rebroadcast}
        returnTo={ctrl.returnTo}
        busy={ctrl.linkBusy}
        canLinkEdition={meta.canLinkRebroadcast}
        onUnlinkEntry={ctrl.unlinkRebroadcastEntry}
        onDismissCue={async () => {
          await ctrl.dismissStandaloneRebroadcastCue();
          if (!ctrl.data?.standalone_rebroadcast) {
            readerHeadingEl?.focus({ preventScroll: true });
          }
        }}
        onOpenLinkModal={openRebroadcastLinkModal}
      />
    {/if}

    {#if hasEpubMedia && data.epub_media_id && hasLoadedEpub}
      <ReaderEpubToolbar
        bind:searchBtnEl={epubSearchBtnEl}
        epubMediaId={data.epub_media_id}
        chapterTitle={epub.chapterTitle}
        linearPosition={epub.linearPosition}
        bookProgressPct={epub.bookProgressPct}
        remainingMinutes={epub.remainingMinutes}
        canGoPrev={epub.prevSpineIndex !== null}
        canGoNext={epub.nextSpineIndex !== null}
        canGoBack={epub.canGoBack}
        lastJumpLabel={epub.lastJumpLabel}
        searchOpen={epub.searchOpen}
        loading={epub.loading || epub.chapterLoading}
        onPrev={epub.goToPrevChapter}
        onNext={epub.goToNextChapter}
        onGoBack={epub.goBackJump}
        onToggleSearch={epub.toggleSearch}
      />

      {#if epub.searchOpen}
        <ReaderEpubSearchPanel {epub} onClose={handleCloseEpubSearch} />
      {/if}
    {:else if !hasEpubMedia && data.pdf_media_id}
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
      {#if videoHero.canCastYouTube}
        <div
          class="reader-simulcast-tv-bar"
          role="region"
          aria-label="Cast linked YouTube video to TV"
        >
          <button
            type="button"
            class="btn btn-small btn-primary"
            onclick={() =>
              videoHero.castVideo(
                Number.isFinite(ctrl.videoCurrentTime) && ctrl.videoCurrentTime > 0
                  ? Math.floor(ctrl.videoCurrentTime)
                  : undefined,
              )
            }
          >
            <Icons name="tv" />
            <span>Cast to {activeTvLabel}</span>
          </button>
          <button type="button" class="btn btn-small btn-ghost" onclick={videoHero.queueVideoOnTv}>
            + TV Queue
          </button>
        </div>
      {/if}
    {:else if meta.hasVideoHero}
      <ReaderVideoHero
        hero={videoHero}
        bind:currentTime={ctrl.videoCurrentTime}
        bind:playing={ctrl.videoPlaying}
      />
    {:else if showAudioCoverHero && audioCoverImg.hasImage && audioCoverImg.activeSrc}
      <div
        class="reader-media-box audio-hero-card"
        role="region"
        aria-label="Audio episode artwork and playback"
      >
        <FallbackImg state={audioCoverImg} class="audio-hero-cover" draggable={false} />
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
              onclick={(e) => playCurrentAudio(e.currentTarget)}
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

    {#if hasEpubMedia}
      <ReaderEpubWorkspace
        {epub}
        onReupload={openDocumentUploadModal}
        bind:proseEl={epubProseEl}
        bind:chapterRegionEl={epubChapterRegionEl}
      />
    {:else if meta.isEpub}
      <ReaderFallbackCard
        class="reader-fetch-fallback"
        ariaLabel="Missing EPUB file"
        thumbnailUrl={meta.articleLeadThumbnailUrl}
        fallbackThumbnailUrl={meta.articleLeadFallbackThumbnailUrl}
        kicker="EPUB book"
        message={
          meta.fetchErrorNotice?.message ??
          'The EPUB archive for this book is not stored on this server. Upload the DRM-free .epub file to read it here.'
        }
        summaryHtml={data.summary_html?.trim() ? data.summary_html : null}
        bind:summaryEl={fallbackSummaryEl}
        actions={missingEpubActions}
      />
    {:else}
      <ReaderArticleWorkspace
        bind:proseEl
        bind:fallbackSummaryEl
        contentHtml={data.content_html}
        summaryHtml={data.summary_html}
        pdfMediaId={data.pdf_media_id}
        pdfIframeLoaded={ctrl.pdfIframeLoaded}
        titlePlain={data.title_plain}
        thumbnailUrl={
          !meta.videoSrc && !meta.hasVideoHero && !showAudioCoverHero
            ? meta.articleLeadThumbnailUrl
            : null
        }
        fallbackThumbnailUrl={
          !meta.videoSrc && !meta.hasVideoHero && !showAudioCoverHero
            ? meta.articleLeadFallbackThumbnailUrl
            : null
        }
        hasVideoSrc={Boolean(meta.videoSrc)}
        isPaper={meta.isPaper}
        isVideo={meta.isVideo}
        fetchErrorNotice={meta.fetchErrorNotice}
        itemHref={meta.itemHref}
        canFetchFullArticle={meta.canFetchFullArticle}
        fetchingFull={ctrl.fetchingFull}
        triageBusy={ctrl.triageBusy}
        onRetryFetch={ctrl.handleFetchFullArticle}
      />
    {/if}

    <ReaderFooterActions
      isFinished={meta.isFinished}
      isDismissed={meta.isDismissed}
      finishedLabel={meta.isVideo ? '✓ Watched' : '✓ Finished'}
      markFinishedLabel={meta.isVideo ? 'Mark Watched' : 'Mark Finished'}
      restoreLabel="Put Back to Inbox"
      endPrompt={
        meta.isVideo && !meta.isFinished
          ? 'Finished watching?'
          : hasLoadedEpub && epub.isLastLinearChapter && !meta.isFinished
            ? 'Finished reading this book?'
            : null
      }
      subdueFinish={Boolean(hasLoadedEpub && !epub.isLastLinearChapter)}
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

    <ReaderLinkOverlay links={readerLinks} fallbackFocusEl={readerHeadingEl} />

    <LinkEntryModal
      open={linkModalOpen}
      entryId={data.detail.id}
      entryTitle={videoHero.heroTitlePlain}
      mode={linkModalMode}
      busy={ctrl.linkBusy}
      returnFocusEl={linkModalTriggerEl}
      fallbackFocusEl={readerHeadingEl}
      onLink={linkModalMode === 'rebroadcast' ? ctrl.linkRebroadcast : ctrl.linkCounterpart}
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
        tocContent={hasEpubMedia && epub.toc.length > 0 ? epubTocContent : undefined}
        coverUrl={epubCoverUrl}
        coverAlt={data.title_plain ? `Cover of ${data.title_plain}` : ''}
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
        railLinksExtra={
          data.feed || meta.canLinkMoreSources || meta.canLinkRebroadcast
            ? railLinksExtra
            : undefined
        }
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

  .audio-hero-card :global(.audio-hero-cover) {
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
    .audio-hero-card :global(.audio-hero-cover) {
      width: 4.5rem;
      height: 4.5rem;
    }
  }
</style>
