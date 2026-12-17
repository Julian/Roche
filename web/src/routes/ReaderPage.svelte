<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { ApiError, sendProgressBeacon } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    FetchFullContentRequest,
    ItemDetail,
    ItemReaderPayload,
    PodcastChapter,
  } from '../lib/api/types';
  import { returnToReaderBackLabel, safeLocalReturnTo } from '../lib/returnTo';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { isPlayableAudioItem } from '../lib/utils/audio';
  import {
    feedLabel,
    formatClockDuration,
    formatDuration,
    formatShortDate,
    resolveItemAudioArtworkUrl,
    safeHttpHref,
  } from '../lib/utils/format';
  import { findActiveChapterIndex } from '../lib/utils/chapters';
  import {
    clampPlaybackSpeed,
    formatTrimClock,
    isInsideSkipEndingZone,
    resolveSkipIntroTarget,
    shouldTriggerSkipEnding,
  } from '../lib/utils/playbackTrim';
  import { ProgressReporter } from '../lib/utils/progressReporter';
  import { computeScrollProgress, READER_SHORT_PAGE_MAX_SCROLL } from '../lib/utils/readerProgress';
  import {
    addItemToQueue,
    extractYouTubeVideoId,
    isVideoItem,
    isYouTubeUrl,
    removeItemFromQueue,
    resolveDirectVideoUrl,
  } from '../lib/utils/video';
  import EpisodeChapters from '../components/EpisodeChapters.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';

  interface Props {
    id: string;
  }

  let { id }: Props = $props();

  let data = $state<ItemReaderPayload | null>(null);
  let loading = $state(true);
  let errorMsg = $state<string | null>(null);

  let pdfMode = $state<'extracted' | 'pdf' | 'split' | null>(null);
  let pdfIframeLoaded = $state(false);
  let suppressAutoFinish = $state(false);
  let autoFinishTriggered = $state(false);

  let shellRef = $state<ReturnType<typeof ReaderShell> | null>(null);
  let proseEl = $state<HTMLElement | null>(null);
  let videoEl = $state<HTMLVideoElement | null>(null);
  let videoCurrentTime = $state(-1);
  let videoPlaying = $state(false);
  let videoError = $state(false);
  let pendingVideoSeekSec = $state<number | null>(null);
  let videoAutoFinishSent = false;
  let videoSkipEndingBypassed = false;
  let videoIntroApplied = false;
  let pendingVideoIntroOnPlay = false;
  let expectedVideoInternalSeek: number | null = null;

  let triageBusy = $state(false);
  let audioQueueBusy = $state(false);
  let fetchingFull = $state(false);
  let feedPrefBusy = $state(false);
  let loadController: AbortController | null = null;
  let fetchFullController: AbortController | null = null;
  let lastSentPct = 0;
  let autoFinishToastId: number | null = null;
  let autoFinishedFromQueue = false;
  let fetchGen = 0;
  let destroyed = false;
  let pendingProgressBeacon: Promise<void> | null = null;
  const videoProgress = new ProgressReporter({
    source: 'video',
    minIntervalMs: 5_000,
    minPeriodicDelta: 0,
    minFlushDelta: 0,
  });

  function dismissAutoFinishToast(): void {
    if (autoFinishToastId !== null) {
      toast.dismiss(autoFinishToastId);
      autoFinishToastId = null;
    }
  }

  function abortFetchFull(): void {
    if (fetchFullController !== null) {
      fetchFullController.abort();
      fetchFullController = null;
    }
    fetchingFull = false;
  }

  function sendTrackedProgress(
    itemId: string,
    progress: number,
    source: 'reader' | 'audio' | 'video' | null,
    keepalive: boolean,
  ): void {
    const p = sendProgressBeacon(itemId, progress, source, keepalive);
    pendingProgressBeacon = p;
    void p.finally(() => {
      if (pendingProgressBeacon === p) {
        pendingProgressBeacon = null;
      }
    });
  }

  function canAutoTrackScroll(): boolean {
    return Boolean(
      data &&
        !fetchingFull &&
        (data.detail.content_type === 'article' || data.detail.content_type === 'paper') &&
        !isVideoItem(data.detail) &&
        !directVideoUrl &&
        pdfMode !== 'pdf' &&
        !player.isItemPlaying(data.detail.id),
    );
  }

  function flushProgress(keepalive: boolean): void {
    if (!data) return;
    if (
      !videoAutoFinishSent &&
      videoEl &&
      Number.isFinite(videoEl.duration) &&
      videoEl.duration > 0 &&
      videoEl.currentTime > 0
    ) {
      sendProgressBeacon(
        data.detail.id,
        Math.max(0, Math.min(1, videoEl.currentTime / videoEl.duration)),
        'video',
        keepalive,
      );
      return;
    }
    if (!canAutoTrackScroll() || data.triage_state !== 'new') return;
    const snap = computeScrollProgress(
      window.scrollY,
      document.documentElement.scrollHeight,
      window.innerHeight,
    );
    if (snap.isShortPage) return;
    if (snap.frac > 0.01 && Math.abs(snap.frac - lastSentPct) >= 0.01) {
      lastSentPct = snap.frac;
      sendTrackedProgress(data.detail.id, snap.frac, 'reader', keepalive);
    }
  }

  function handleScrollFraction(frac: number): void {
    if (!data || data.triage_state !== 'new') return;
    if (frac - lastSentPct >= 0.05) {
      lastSentPct = frac;
      sendTrackedProgress(data.detail.id, frac, 'reader', false);
    }
  }

  function triggerScrollAutoFinish(): void {
    if (
      destroyed ||
      !data ||
      fetchingFull ||
      autoFinishTriggered ||
      suppressAutoFinish ||
      data.triage_state === 'finished' ||
      data.triage_state === 'dismissed'
    ) {
      return;
    }
    autoFinishTriggered = true;
    autoFinishedFromQueue = Boolean(data.detail.in_want_to_read);
    const itemId = data.detail.id;
    const snapGen = fetchGen;
    sendTrackedProgress(itemId, 1, 'reader', true);
    data = {
      ...data,
      triage_state: 'finished',
      is_consumed: true,
      detail: { ...data.detail, is_finished: true, read_progress: 1, in_want_to_read: false },
    };
    dismissAutoFinishToast();
    autoFinishToastId = toast.show('Marked finished', {
      onUndo: async () => {
        autoFinishToastId = null;
        try {
          const updated = await endpoints.items.unfinish(itemId, { requeue: true });
          if (destroyed || fetchGen !== snapGen) return;
          autoFinishTriggered = false;
          autoFinishedFromQueue = false;
          suppressAutoFinish = true;
          if (data && data.detail.id === itemId) {
            data = {
              ...data,
              detail: mergeReaderDetail(data, updated),
              triage_state: 'new',
              is_consumed: false,
            };
          }
          toast.show('Marked unfinished');
        } catch {
          if (!destroyed) {
            toast.show('Could not undo Finished — please try again.', { isError: true });
          }
        }
      },
    });
  }

  function mergeReaderDetail(current: ItemReaderPayload, updated: ItemDetail): ItemDetail {
    return {
      ...updated,
      video_url: current.detail.video_url,
      metadata: current.detail.metadata,
      author: current.detail.author,
      feed_title: current.detail.feed_title,
    };
  }

  let returnTo = $derived.by(() => {
    const fallback = data?.detail.in_want_to_read ? '/queue' : '/';
    return safeLocalReturnTo(router.route.query.get('return_to'), fallback);
  });
  let backLabel = $derived(returnToReaderBackLabel(returnTo));

  let isFinished = $derived(data?.triage_state === 'finished');
  let isDismissed = $derived(data?.triage_state === 'dismissed');
  let isVideo = $derived(isVideoItem(data?.detail));
  let isYouTubeVideo = $derived(isYouTubeUrl(data?.detail.url));
  let youtubeVideoId = $derived(extractYouTubeVideoId(data?.detail.url));
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && youtubeVideoId));
  let durationDisplay = $derived(
    isVideo ? formatClockDuration(data?.detail.duration) : formatDuration(data?.detail.duration),
  );
  let feedLabelText = $derived(
    data?.feed ? feedLabel(data.feed, data.feed_title_plain) : null,
  );
  let feedPlainTitle = $derived((data?.feed_title_plain ?? data?.feed?.title ?? '').trim());
  let authorText = $derived(data?.detail.author?.trim() ?? '');
  let detailFeedTitle = $derived(data?.detail.feed_title?.trim() ?? '');
  let videoChannelName = $derived(feedPlainTitle || detailFeedTitle || authorText || null);
  let showAuthor = $derived.by(() => {
    if (!authorText) return false;
    if (feedPlainTitle && authorText.toLowerCase() === feedPlainTitle.toLowerCase()) {
      return false;
    }
    return true;
  });
  let videoHeroChannelName = $derived.by(() => {
    const name = videoChannelName?.trim();
    if (!name) return null;
    const lower = name.toLowerCase();
    if (feedLabelText && feedLabelText.toLowerCase() === lower) return null;
    if (showAuthor && authorText.toLowerCase() === lower) return null;
    return name;
  });
  let directVideoUrl = $derived(resolveDirectVideoUrl(data));
  let videoSrc = $derived(
    data?.video_media_id ? endpoints.media.url(data.video_media_id) : directVideoUrl,
  );
  let videoPoster = $derived(
    resolveItemAudioArtworkUrl(
      data?.detail.thumbnail_url,
      data?.feed?.thumbnail_url,
      data?.detail.entry_kind,
      data?.feed?.feed_type,
    ),
  );
  let isVideoPodcast = $derived(
    Boolean(data && videoSrc && data.detail.entry_kind === 'podcast_episode'),
  );
  let videoFeedId = $derived(data?.detail.feed_id ?? data?.feed?.id ?? null);
  let videoFeedPref = $derived(isVideoPodcast ? feedPrefs.get(videoFeedId) : null);
  let effectiveVideoRate = $derived(
    isVideoPodcast
      ? clampPlaybackSpeed(videoFeedPref?.custom_playback_speed ?? player.globalRate)
      : 1,
  );
  let videoSkipIntroSecs = $derived(isVideoPodcast ? (videoFeedPref?.skip_intro_secs ?? 0) : 0);
  let videoSkipEndingSecs = $derived(isVideoPodcast ? (videoFeedPref?.skip_ending_secs ?? 0) : 0);
  let isPlayableAudio = $derived(isPlayableAudioItem(data?.detail, data?.audio_media_id));
  let inAudioQueue = $derived(data ? audioQueue.has(data.detail.id) : false);
  let hasAudio = $derived(
    Boolean(
      data &&
        isPlayableAudio &&
        !(
          videoSrc &&
          !data.detail.audio_url &&
          !data.audio_media_id &&
          data.detail.content_type === 'video'
        ),
    ),
  );
  let itemHref = $derived(safeHttpHref(data?.detail.url));
  let isAudioLoaded = $derived(data ? player.isItemLoaded(data.detail.id) : false);
  let isPlayingAudio = $derived(data ? player.isItemPlaying(data.detail.id) : false);
  let chapters = $derived(data?.chapters ?? []);
  let activeChapterIndex = $derived.by(() => {
    if (!data || chapters.length === 0) return -1;
    if (isAudioLoaded && player.track) {
      return findActiveChapterIndex(chapters, player.track.currentTime);
    }
    if (videoSrc && videoCurrentTime >= 0) {
      return findActiveChapterIndex(chapters, videoCurrentTime);
    }
    return -1;
  });
  let isChapterMediaPlaying = $derived(isAudioLoaded ? isPlayingAudio : videoPlaying);
  let showProseTools = $derived(Boolean(data?.content_html) && pdfMode !== 'pdf');
  let canFetchFullArticle = $derived(
    Boolean(
      data &&
        itemHref &&
        !isVideo &&
        !hasAudio &&
        !directVideoUrl &&
        !data.pdf_media_id &&
        (data.detail.content_type === 'article' || data.detail.content_type === 'paper'),
    ),
  );
  let canToggleFeedFullContent = $derived(
    Boolean(canFetchFullArticle && data?.feed && data.feed.feed_type === 'rss'),
  );
  let compareHref = $derived(
    data && data.rank_slug
      ? `/rank/${encodeURIComponent(data.rank_slug)}?focus=${encodeURIComponent(data.detail.id)}`
      : null,
  );

  async function loadReader(viewParam?: string | null, signal?: AbortSignal): Promise<void> {
    let localController: AbortController | null = null;
    if (!signal) {
      loadController?.abort();
      localController = new AbortController();
      loadController = localController;
    }
    const activeSignal = signal ?? localController!.signal;

    loading = true;
    errorMsg = null;
    autoFinishTriggered = false;
    autoFinishedFromQueue = false;
    lastSentPct = 0;
    videoCurrentTime = -1;
    videoPlaying = false;
    videoError = false;
    pendingVideoSeekSec = null;
    videoAutoFinishSent = false;
    videoSkipEndingBypassed = false;
    videoIntroApplied = false;
    pendingVideoIntroOnPlay = false;
    expectedVideoInternalSeek = null;
    videoProgress.reset(0);
    abortFetchFull();
    shellRef?.clearShortDwell();
    dismissAutoFinishToast();
    try {
      const payload = await endpoints.items.reader(id, { view: viewParam }, activeSignal);
      if (destroyed || activeSignal.aborted) return;
      data = payload;
      if (payload.feed) {
        feedPrefs.syncSingleFeed(payload.feed);
      } else if (payload.detail.feed_id && !feedPrefs.loaded) {
        void feedPrefs.ensureLoaded();
      }
      pdfMode = payload.pdf_mode;
      pdfIframeLoaded = payload.pdf_mode === 'pdf' || payload.pdf_mode === 'split';
      router.setTitle(payload.title_plain);
      await tick();
      if (destroyed || activeSignal.aborted) return;
      shellRef?.recomputeReadPct();
      shellRef?.scheduleShortDwell();
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      errorMsg = err instanceof ApiError ? err.message : 'Unable to load article.';
    } finally {
      if (!activeSignal.aborted) {
        loading = false;
      }
    }
  }

  $effect(() => {
    void id;
    suppressAutoFinish = false;
    videoError = false;
    pendingVideoSeekSec = null;
    videoAutoFinishSent = false;
    videoProgress.reset(0);
    const initialView = untrack(() => router.route.query.get('view'));
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    void loadReader(initialView, controller.signal);
    return () => controller.abort();
  });

  $effect(() => {
    void directVideoUrl;
    videoError = false;
  });

  $effect(() => {
    if (player.isPlaying && videoEl && !videoEl.paused) {
      videoEl.pause();
    }
  });

  let lastDataRevision = untrack(() => refresh.dataRevision);
  $effect(() => {
    const rev = refresh.dataRevision;
    if (rev !== lastDataRevision) {
      lastDataRevision = rev;
      untrack(() => {
        if (!fetchingFull) {
          void loadReader(pdfMode);
        }
      });
    }
  });

  onMount(() => {
    const unsubAudio = player.onAudioAutoFinished((finishedId) => {
      if (data && data.detail.id === finishedId) {
        data = { ...data, triage_state: 'finished', is_consumed: true };
      }
    });

    return () => {
      destroyed = true;
      unsubAudio();
      loadController?.abort();
      abortFetchFull();
      dismissAutoFinishToast();
    };
  });

  async function switchPdfMode(mode: 'extracted' | 'pdf' | 'split'): Promise<void> {
    if (!data) return;
    if (mode !== 'pdf' && data.pdf_unextracted) {
      const sp = new URLSearchParams(router.search);
      sp.set('view', mode);
      router.replaceSearch(sp);
      await loadReader(mode);
      return;
    }
    pdfMode = mode;
    if (mode === 'pdf' || mode === 'split') {
      pdfIframeLoaded = true;
    }
    const sp = new URLSearchParams(router.search);
    sp.set('view', mode);
    router.replaceSearch(sp);
  }

  async function handleFetchFullArticle(): Promise<void> {
    if (!data || fetchingFull || triageBusy) return;
    fetchingFull = true;
    shellRef?.clearShortDwell();
    const itemId = data.detail.id;
    const shouldUndoAutoFinish = autoFinishTriggered && data.triage_state === 'finished';
    const requeueNonFeed = autoFinishedFromQueue;
    if (shouldUndoAutoFinish) {
      dismissAutoFinishToast();
    }
    fetchFullController?.abort();
    const controller = new AbortController();
    fetchFullController = controller;
    try {
      // Wait for any in-flight progress beacon so it cannot race ahead of or after our reset.
      if (pendingProgressBeacon) {
        await pendingProgressBeacon;
      }
      if (destroyed || controller.signal.aborted || data?.detail.id !== itemId) return;
      const body: FetchFullContentRequest = {
        undo_auto_finish: shouldUndoAutoFinish,
        requeue_non_feed: requeueNonFeed,
      };
      const updated = await endpoints.items.fetchFullContent(itemId, body, {
        signal: controller.signal,
      });
      if (destroyed || controller.signal.aborted || data?.detail.id !== itemId) return;
      fetchGen += 1;
      data = updated;
      pdfMode = updated.pdf_mode;
      router.setTitle(updated.title_plain);
      autoFinishTriggered = false;
      autoFinishedFromQueue = false;
      lastSentPct = 0;
      shellRef?.resetReadPct();
      await tick();
      if (destroyed || controller.signal.aborted || data?.detail.id !== itemId) return;
      window.scrollTo({ top: 0, behavior: 'auto' });
      const maxScroll = shellRef?.recomputeReadPct() ?? 0;
      const didUndoAutoFinish = shouldUndoAutoFinish && updated.triage_state !== 'finished';
      // Only re-enable auto-finish if the fetched article is scrollable (or we just reversed an
      // automatic teaser finish); if the user explicitly clicked Undo and the fetched page still
      // fits in one viewport, keep suppressAutoFinish=true to avoid re-auto-finishing 4s later.
      if (maxScroll > READER_SHORT_PAGE_MAX_SCROLL || didUndoAutoFinish) {
        suppressAutoFinish = false;
      }
      shellRef?.scheduleShortDwell();
      toast.show(
        didUndoAutoFinish ? 'Full article fetched — marked unread' : 'Full article fetched',
      );
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      if (destroyed || data?.detail.id !== itemId) return;
      // Intentionally keep shortDwellTimer cancelled on failed fetch so a paywalled/failed teaser
      // is not auto-finished behind the error toast.
      toast.show(
        err instanceof ApiError
          ? err.message
          : 'Unable to fetch full article from the original page.',
        { isError: true },
      );
    } finally {
      if (fetchFullController === controller) {
        fetchFullController = null;
        fetchingFull = false;
      }
    }
  }

  async function toggleFeedAutoFetch(): Promise<void> {
    if (!data?.feed || feedPrefBusy) return;
    feedPrefBusy = true;
    const feedId = data.feed.id;
    const prevValue = Boolean(data.feed.fetch_full_content);
    const nextValue = !prevValue;
    try {
      const updatedFeed = await endpoints.feeds.update(
        feedId,
        { fetch_full_content: nextValue },
        { background: true },
      );
      feedPrefs.syncSingleFeed(updatedFeed);
      if (destroyed || data?.feed?.id !== feedId) return;
      data = { ...data, feed: updatedFeed };
      const nowEnabled = Boolean(updatedFeed.fetch_full_content);
      if (!prevValue && nowEnabled && updatedFeed.is_active) {
        refresh.startPolling();
      }
      toast.show(
        nowEnabled
          ? 'Always fetching full articles for this feed'
          : 'Stopped auto-fetching full articles for this feed',
      );
    } catch (err) {
      if (!destroyed && data?.feed?.id === feedId) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update feed setting.', {
          isError: true,
        });
      }
    } finally {
      feedPrefBusy = false;
    }
  }

  async function toggleFeedShowInInbox(): Promise<void> {
    if (!data?.feed || feedPrefBusy) return;
    feedPrefBusy = true;
    const feedId = data.feed.id;
    const nextValue = !data.feed.show_in_inbox;
    try {
      const updatedFeed = await endpoints.feeds.update(feedId, { show_in_inbox: nextValue });
      feedPrefs.syncSingleFeed(updatedFeed);
      void refresh.syncUnread();
      if (destroyed || data?.feed?.id !== feedId) return;
      data = { ...data, feed: updatedFeed };
      toast.show(
        updatedFeed.show_in_inbox
          ? 'Showing this feed in Inbox'
          : 'Hid this feed from Inbox',
      );
    } catch (err) {
      if (!destroyed && data?.feed?.id === feedId) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update feed setting.', {
          isError: true,
        });
      }
    } finally {
      feedPrefBusy = false;
    }
  }

  async function toggleStar(): Promise<void> {
    if (!data) return;
    const prev = data.detail.is_favorite;
    const next = !prev;
    data = { ...data, detail: { ...data.detail, is_favorite: next } };
    try {
      await endpoints.items.update(data.detail.id, { is_favorite: next });
    } catch (err) {
      data = { ...data, detail: { ...data.detail, is_favorite: prev } };
      toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', { isError: true });
    }
  }

  async function toggleQueue(): Promise<void> {
    if (!data) return;
    const prev = data.detail.in_want_to_read;
    const next = !prev;
    data = { ...data, detail: { ...data.detail, in_want_to_read: next } };
    try {
      if (next) {
        await addItemToQueue(data.detail.id, data.detail);
        toast.show(isVideo ? 'Added to Video Queue' : 'Added to Queue');
      } else {
        const snapId = data.detail.id;
        const snapDetail = data.detail;
        await removeItemFromQueue(snapId, snapDetail);
        toast.show('Removed from Queue', {
          onUndo: async () => {
            await addItemToQueue(snapId, snapDetail);
            if (data && data.detail.id === snapId) {
              data = { ...data, detail: { ...data.detail, in_want_to_read: true } };
            }
          },
        });
      }
    } catch (err) {
      data = { ...data, detail: { ...data.detail, in_want_to_read: prev } };
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', { isError: true });
    }
  }

  async function handleFinishToggle(rankAfter = false): Promise<void> {
    if (!data || triageBusy || fetchingFull) return;
    triageBusy = true;
    dismissAutoFinishToast();
    try {
      if (isFinished) {
        if (!window.confirm('Undo Finished and remove this item from your Diary?')) return;
        const updated = await endpoints.items.unfinish(data.detail.id, { requeue: true });
        void audioQueue.load(true);
        autoFinishTriggered = false;
        autoFinishedFromQueue = false;
        suppressAutoFinish = true;
        data = {
          ...data,
          detail: mergeReaderDetail(data, updated),
          triage_state: 'new',
          is_consumed: false,
        };
        toast.show('Marked unfinished');
      } else {
        const res = await endpoints.items.finish(data.detail.id, {});
        audioQueue.pruneLocal(data.detail.id);
        autoFinishTriggered = false;
        autoFinishedFromQueue = false;
        data = {
          ...data,
          detail: mergeReaderDetail(data, res.item),
          triage_state: 'finished',
          is_consumed: true,
          rank_slug: res.rank_slug ?? data.rank_slug,
        };
        if (rankAfter && res.rank_slug) {
          toast.show(isVideo ? 'Marked watched & logged to Diary' : 'Marked finished & logged to Diary');
          router.navigate(
            `/rank/${encodeURIComponent(res.rank_slug)}?focus=${encodeURIComponent(data.detail.id)}`,
          );
        } else {
          toast.show(isVideo ? 'Marked watched & logged to Diary' : 'Marked finished & logged to Diary');
        }
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update finished state.', {
        isError: true,
      });
    } finally {
      triageBusy = false;
    }
  }

  async function toggleDismiss(): Promise<void> {
    if (!data || triageBusy || fetchingFull) return;
    triageBusy = true;
    dismissAutoFinishToast();
    try {
      if (isDismissed) {
        const updated = await endpoints.items.markNew(data.detail.id);
        autoFinishTriggered = false;
        autoFinishedFromQueue = false;
        suppressAutoFinish = true;
        data = { ...data, detail: mergeReaderDetail(data, updated), triage_state: 'new' };
        toast.show('Put back to Inbox');
      } else {
        autoFinishTriggered = false;
        autoFinishedFromQueue = false;
        const snapId = data.detail.id;
        const snapReturnTo = returnTo;
        await endpoints.items.dismiss(snapId);
        audioQueue.pruneLocal(snapId);
        router.navigate(snapReturnTo);
        toast.show('Dismissed', {
          onUndo: async () => {
            await endpoints.items.markNew(snapId);
            void audioQueue.load(true);
            router.navigate(
              `/reader/${encodeURIComponent(snapId)}?return_to=${encodeURIComponent(snapReturnTo)}`,
            );
          },
        });
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update item.', { isError: true });
    } finally {
      triageBusy = false;
    }
  }

  async function handlePlayNextInQueue(): Promise<void> {
    if (!data || audioQueueBusy) return;
    audioQueueBusy = true;
    try {
      await audioQueue.add(data.detail.id, 'next', player.track?.itemId ?? null);
    } finally {
      audioQueueBusy = false;
    }
  }

  async function handleToggleAudioQueue(): Promise<void> {
    if (!data || audioQueueBusy) return;
    audioQueueBusy = true;
    try {
      if (inAudioQueue) {
        await audioQueue.remove(data.detail.id);
      } else {
        await audioQueue.add(data.detail.id, 'end', player.track?.itemId ?? null);
      }
    } finally {
      audioQueueBusy = false;
    }
  }

  function resumeScroll(): void {
    if (!data) return;
    const maxScroll = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    window.scrollTo({ top: Math.round(maxScroll * data.detail.read_progress), behavior: 'smooth' });
  }

  function castCurrentVideo(): void {
    if (!data) return;
    smartTube.tryPlayUrl({
      url: data.detail.url,
      itemId: data.detail.id,
      title: data.title_plain,
      channel: videoChannelName,
      readProgress: data.detail.read_progress,
      duration: data.detail.duration,
    });
  }

  function handleVideoLinkClick(e: MouseEvent): void {
    if (!data) return;
    smartTube.handleYouTubeLinkClick(e, {
      url: data.detail.url,
      itemId: data.detail.id,
      title: data.title_plain,
      channel: videoChannelName,
      readProgress: data.detail.read_progress,
      duration: data.detail.duration,
    });
  }

  function seekAndPlayVideo(startSec: number): void {
    if (!videoEl) return;
    if (player.isPlaying) {
      player.pause();
    }
    videoError = false;
    videoIntroApplied = true;
    pendingVideoIntroOnPlay = false;
    expectedVideoInternalSeek = null;
    if (videoEl.readyState >= 1) {
      const clamped =
        Number.isFinite(videoEl.duration) && videoEl.duration > 0
          ? Math.max(0, Math.min(startSec, Math.max(0, videoEl.duration - 1)))
          : startSec;
      videoEl.currentTime = clamped;
      videoCurrentTime = clamped;
      if (isVideoPodcast && Number.isFinite(videoEl.duration) && videoEl.duration > 0) {
        videoSkipEndingBypassed = isInsideSkipEndingZone(
          clamped,
          videoEl.duration,
          videoSkipEndingSecs,
        );
      }
      pendingVideoSeekSec = null;
    } else {
      pendingVideoSeekSec = startSec;
      videoCurrentTime = startSec;
    }
    void videoEl.play().catch(() => {});
  }

  function playCurrentAudio(triggerEl: HTMLElement, startTimeSeconds?: number): void {
    if (!data) return;
    if (videoEl && !videoEl.paused) {
      videoEl.pause();
    }
    player.playOrToggle({
      itemId: data.detail.id,
      feedId: data.detail.feed_id ?? data.feed?.id ?? null,
      title: data.title_plain,
      titleHtml: data.title_html,
      feed: feedLabelText ?? (detailFeedTitle || null),
      audioUrl: data.detail.audio_url,
      artworkUrl: resolveItemAudioArtworkUrl(
        data.detail.thumbnail_url,
        data.feed?.thumbnail_url,
        data.detail.entry_kind,
        data.feed?.feed_type,
      ),
      progress: data.detail.read_progress,
      durationSeconds: data.detail.duration,
      isFinished,
      isArchived: isDismissed || data.detail.status === 'archived',
      ...(startTimeSeconds !== undefined ? { startTimeSeconds } : {}),
      triggerEl,
    });
  }

  function handleSelectChapter(
    chapter: PodcastChapter,
    _index: number,
    triggerEl: HTMLElement,
  ): void {
    if (!data) return;
    const startSec = chapter.start_ms / 1000;
    if (videoEl && (!hasAudio || !videoEl.paused)) {
      seekAndPlayVideo(startSec);
      return;
    }
    if (hasAudio) {
      playCurrentAudio(triggerEl, startSec);
      return;
    }
    if (videoEl) {
      seekAndPlayVideo(startSec);
    }
  }

  function markVideoEpisodeFinished(opts?: { skippedOutroSecs?: number }): void {
    if (!data || videoAutoFinishSent) return;
    videoAutoFinishSent = true;
    const itemId = data.detail.id;
    const wasQueued = audioQueue.has(itemId);
    const snapGen = fetchGen;
    videoProgress.force(itemId, 1, true);
    audioQueue.pruneLocal(itemId);
    data = {
      ...data,
      triage_state: 'finished',
      is_consumed: true,
      detail: { ...data.detail, is_finished: true, read_progress: 1, in_want_to_read: false },
    };
    if (opts?.skippedOutroSecs) {
      if (videoEl && !videoEl.paused) {
        videoEl.pause();
      }
      videoPlaying = false;
      toast.show(`Skipped ${formatTrimClock(opts.skippedOutroSecs)} outro · Finished episode`, {
        onUndo: async () => {
          const updated = await endpoints.items.unfinish(itemId, { requeue: true });
          if (!destroyed && fetchGen === snapGen && data && data.detail.id === itemId) {
            videoAutoFinishSent = false;
            videoSkipEndingBypassed = true;
            data = { ...data, detail: updated, triage_state: 'new', is_consumed: false };
          }
          if (wasQueued) {
            await audioQueue.add(itemId, 'top', null, { silent: true });
          }
          toast.show('Marked unfinished');
        },
      });
    }
  }

  function applyVideoSkipIntroIfEligible(): void {
    if (
      !videoEl ||
      !data ||
      !isVideoPodcast ||
      videoIntroApplied ||
      videoSkipIntroSecs <= 0 ||
      data.detail.read_progress >= 0.01
    ) {
      return;
    }
    const dur = Number.isFinite(videoEl.duration) && videoEl.duration > 0 ? videoEl.duration : 0;
    if (videoEl.readyState < 1 || dur <= 0) {
      pendingVideoIntroOnPlay = true;
      return;
    }
    videoIntroApplied = true;
    pendingVideoIntroOnPlay = false;
    const introTarget = resolveSkipIntroTarget({
      skipIntroSecs: videoSkipIntroSecs,
      durationSecs: dur,
      progress: data.detail.read_progress,
    });
    if (introTarget !== null) {
      const itemId = data.detail.id;
      const snapGen = fetchGen;
      expectedVideoInternalSeek = introTarget;
      videoEl.currentTime = introTarget;
      videoCurrentTime = introTarget;
      toast.show(`Skipped ${formatTrimClock(introTarget)} intro`, {
        undoLabel: 'Start at 0:00',
        onUndo: () => {
          if (!videoEl || destroyed || fetchGen !== snapGen || data?.detail.id !== itemId) {
            return;
          }
          expectedVideoInternalSeek = null;
          videoEl.currentTime = 0;
          videoCurrentTime = 0;
          videoSkipEndingBypassed = false;
        },
      });
    }
  }

  function handleVideoLoadedMetadata(): void {
    if (!videoEl || !data) return;
    if (isVideoPodcast) {
      videoEl.playbackRate = effectiveVideoRate;
    }
    const dur = Number.isFinite(videoEl.duration) && videoEl.duration > 0 ? videoEl.duration : 0;
    if (pendingVideoSeekSec !== null) {
      const target =
        dur > 0
          ? Math.max(0, Math.min(pendingVideoSeekSec, Math.max(0, dur - 1)))
          : pendingVideoSeekSec;
      expectedVideoInternalSeek = target;
      videoEl.currentTime = target;
      videoCurrentTime = target;
      videoIntroApplied = true;
      pendingVideoIntroOnPlay = false;
      if (isVideoPodcast && dur > 0) {
        videoSkipEndingBypassed = isInsideSkipEndingZone(target, dur, videoSkipEndingSecs);
      }
      pendingVideoSeekSec = null;
      return;
    }
    if (
      data.detail.read_progress >= 0.01 &&
      data.detail.read_progress < 0.98 &&
      dur > 0
    ) {
      const resumeSec = dur * data.detail.read_progress;
      expectedVideoInternalSeek = resumeSec;
      videoEl.currentTime = resumeSec;
      videoCurrentTime = resumeSec;
      videoIntroApplied = true;
      pendingVideoIntroOnPlay = false;
      if (isVideoPodcast) {
        videoSkipEndingBypassed = isInsideSkipEndingZone(resumeSec, dur, videoSkipEndingSecs);
      }
      return;
    }
    if (pendingVideoIntroOnPlay && videoEl.currentTime < 1) {
      applyVideoSkipIntroIfEligible();
    }
  }

  function handleVideoSeeked(): void {
    if (!videoEl || !data) return;
    const ct = videoEl.currentTime;
    const dur = videoEl.duration;
    if (
      expectedVideoInternalSeek !== null &&
      Number.isFinite(ct) &&
      Math.abs(ct - expectedVideoInternalSeek) < 1.5
    ) {
      expectedVideoInternalSeek = null;
      return;
    }
    expectedVideoInternalSeek = null;
    videoIntroApplied = true;
    pendingVideoIntroOnPlay = false;
    if (Number.isFinite(ct) && Number.isFinite(dur) && dur > 0) {
      videoCurrentTime = ct;
      if (isVideoPodcast) {
        videoSkipEndingBypassed = isInsideSkipEndingZone(ct, dur, videoSkipEndingSecs);
      }
    }
  }
  function handleVideoTimeUpdate(): void {
    if (!videoEl || !data) return;
    if (Number.isFinite(videoEl.currentTime)) {
      videoCurrentTime = videoEl.currentTime;
    }
    if (!Number.isFinite(videoEl.duration) || videoEl.duration <= 0) return;
    if (
      isVideoPodcast &&
      !videoAutoFinishSent &&
      shouldTriggerSkipEnding({
        currentTimeSecs: videoEl.currentTime,
        durationSecs: videoEl.duration,
        skipEndingSecs: videoSkipEndingSecs,
        bypassed: videoSkipEndingBypassed,
      })
    ) {
      markVideoEpisodeFinished({ skippedOutroSecs: videoSkipEndingSecs });
      return;
    }
    const frac = Math.max(0, Math.min(1, videoEl.currentTime / videoEl.duration));
    if (frac >= 0.98) {
      if (!videoAutoFinishSent) {
        if (isVideoPodcast) {
          markVideoEpisodeFinished();
        } else {
          videoAutoFinishSent = true;
          videoProgress.force(data.detail.id, frac, false);
        }
      }
      return;
    }
    videoProgress.reportPeriodic(data.detail.id, frac, false);
  }

  $effect(() => {
    if (!videoEl || !isVideoPodcast) return;
    videoEl.playbackRate = effectiveVideoRate;
  });
</script>

{#snippet compactToolsFeedPrefs()}
  {#if data?.feed}
    <div class="reader-compact-feed-prefs">
      {#if canToggleFeedFullContent}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          aria-pressed={Boolean(data.feed.fetch_full_content)}
          aria-busy={feedPrefBusy}
          disabled={feedPrefBusy}
          onclick={() => void toggleFeedAutoFetch()}
        >
          {#if data.feed.fetch_full_content}<span aria-hidden="true">✓ </span>{/if}Auto-fetch full articles
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        aria-pressed={Boolean(data.feed.show_in_inbox)}
        aria-busy={feedPrefBusy}
        disabled={feedPrefBusy}
        onclick={() => void toggleFeedShowInInbox()}
      >
        {#if data.feed.show_in_inbox}<span aria-hidden="true">✓ </span>{/if}Show in Inbox
      </button>
    </div>
  {/if}
{/snippet}

{#snippet railLinksFeedPrefs()}
  {#if data?.feed}
    {#if canToggleFeedFullContent}
      <button
        type="button"
        class="reader-rail-link reader-rail-link-btn"
        aria-pressed={Boolean(data.feed.fetch_full_content)}
        aria-busy={feedPrefBusy}
        disabled={feedPrefBusy}
        onclick={() => void toggleFeedAutoFetch()}
      >
        {#if data.feed.fetch_full_content}<span aria-hidden="true">✓ </span>{/if}Always fetch full articles for feed
      </button>
    {/if}
    <button
      type="button"
      class="reader-rail-link reader-rail-link-btn"
      aria-pressed={Boolean(data.feed.show_in_inbox)}
      aria-busy={feedPrefBusy}
      disabled={feedPrefBusy}
      onclick={() => void toggleFeedShowInInbox()}
    >
      {#if data.feed.show_in_inbox}<span aria-hidden="true">✓ </span>{/if}Show feed in Inbox
    </button>
  {/if}
{/snippet}

<ReaderShell
  bind:this={shellRef}
  {loading}
  ready={Boolean(data)}
  loadingLabel="Loading reader…"
  {errorMsg}
  articleItemId={data?.detail.id ?? ''}
  {pdfMode}
  hideToc={pdfMode === 'pdf'}
  {showProseTools}
  {proseEl}
  contentHtml={data?.content_html}
  headingPrefix="sec"
  fallbackTitle={data ? data.title_plain : null}
  backHref={returnTo}
  {backLabel}
  isStarred={Boolean(data?.detail.is_favorite)}
  starLabel="Star item"
  onToggleStar={toggleStar}
  isInQueue={Boolean(data?.detail.in_want_to_read)}
  queueButtonLabel={isPlayableAudio ? '+ Want List' : '+ Queue'}
  inQueueButtonLabel={isPlayableAudio ? '✓ Want List' : '✓ In Queue'}
  queueButtonTitle={isPlayableAudio
    ? data?.detail.in_want_to_read
      ? 'Remove from Want queue (reading/media backlog)'
      : 'Add to Want queue (reading/media backlog)'
    : undefined}
  onToggleQueue={toggleQueue}
  {isFinished}
  {isDismissed}
  finishedLabel={isVideo ? '✓ Watched' : '✓ Finished'}
  markFinishedLabel={isVideo ? 'Mark Watched' : 'Mark Finished'}
  restoreLabel="Put Back to Inbox"
  endPrompt={isVideo && !isFinished ? 'Finished watching?' : null}
  triageDisabled={triageBusy || fetchingFull}
  canRank={Boolean(data?.can_rank)}
  {compareHref}
  historyHref={data ? `/entries/${encodeURIComponent(data.detail.id)}` : null}
  editMetadataHref={data ? `/entries/${encodeURIComponent(data.detail.id)}?edit=1` : null}
  onFinishToggle={handleFinishToggle}
  onToggleDismiss={toggleDismiss}
  {canAutoTrackScroll}
  hasDwellContent={() => Boolean(data && (data.content_html || data.summary_html))}
  onAutoFinish={triggerScrollAutoFinish}
  onScrollFraction={handleScrollFraction}
  onFlushProgress={flushProgress}
  getDiscussionHref={() => data?.discussions.map((d) => safeHttpHref(d.url)).find(Boolean) ?? null}
  tags={data?.detail.tags ?? []}
  tagItemId={data?.detail.id ?? null}
  tagInputId="reader-add-tag"
  onTagsUpdated={(tags, updatedDetail) => {
    if (!data) return;
    data = { ...data, detail: { ...data.detail, tags: updatedDetail?.tags ?? tags } };
  }}
  compactToolsExtra={data?.feed ? compactToolsFeedPrefs : undefined}
  railLinksExtra={data?.feed ? railLinksFeedPrefs : undefined}
>
  {#snippet crumbMeta()}
    {#if data}
      {#if data.reading_minutes && !isVideo}
        <span>{data.reading_minutes} min read</span>
      {/if}
      {#if durationDisplay && !isVideo}
        <span>{durationDisplay}</span>
      {/if}
      {#if (data.detail.content_type === 'article' || data.detail.content_type === 'paper') && data.detail.read_progress >= 0.05 && data.detail.read_progress < 0.95}
        <button type="button" class="link-btn" onclick={resumeScroll}>
          Resume at {Math.round(data.detail.read_progress * 100)}%
        </button>
      {/if}
      {#each data.discussions as disc (disc.url)}
        {@const discHref = safeHttpHref(disc.url)}
        {#if discHref}
          <a
            class="reader-discussion-link"
            href={discHref}
            target="_blank"
            rel="noopener noreferrer"
          >
            {disc.label} ↗
          </a>
        {/if}
      {/each}
    {/if}
  {/snippet}

  {#snippet title()}
    {#if data}
      {#if itemHref}
        <a
          class="reader-title-link"
          href={itemHref}
          target={isVideo && canCastYouTube ? undefined : '_blank'}
          rel="noopener noreferrer"
          onclick={isVideo ? handleVideoLinkClick : undefined}
        >
          <MathTitle html={data.title_html} text={data.title_plain} />{#if isVideo && canCastYouTube}<span class="title-ext-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else}<span class="title-ext-mark" aria-hidden="true">↗</span>{/if}
        </a>
      {:else}
        <MathTitle html={data.title_html} text={data.title_plain} />
      {/if}
    {/if}
  {/snippet}

  {#snippet metaItems()}
    {#if data}
      {#if data.feed && feedLabelText}
        <a
          class="feed-meta-link"
          href={`/?status=all&feed=${encodeURIComponent(data.feed.id)}`}
        >
          <FeedFavicon
            title={feedLabelText}
            candidates={data.favicon_candidates}
            size="sm"
          />
          <span>{feedLabelText}</span>
        </a>
      {/if}
      {#if showAuthor && authorText}
        <span>{authorText}</span>
      {/if}
      {#if data.detail.published_at}
        <span>{formatShortDate(data.detail.published_at)}</span>
      {:else if data.entry_release_year}
        <span>{data.entry_release_year}</span>
      {/if}
    {/if}
  {/snippet}

  {#snippet quickToolsBefore()}
    {#if data}
      {#if hasAudio}
        <button
          type="button"
          class="btn btn-small btn-primary"
          aria-pressed={isPlayingAudio}
          onclick={(e) => playCurrentAudio(e.currentTarget as HTMLElement)}
        >
          <span aria-hidden="true">{isPlayingAudio ? '❚❚' : '▶'}</span>
          {isPlayingAudio ? 'Pause' : 'Listen'}
        </button>
      {/if}
      {#if isPlayableAudio}
        {#if !isFinished && !isDismissed}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            title="Play next in Up Next"
            aria-label="Play episode next"
            disabled={audioQueueBusy}
            onclick={() => void handlePlayNextInQueue()}
          >
            Play Next
          </button>
        {/if}
        {#if (!isFinished && !isDismissed) || inAudioQueue}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            class:is-in-queue={inAudioQueue}
            title={inAudioQueue ? 'Remove from Up Next' : 'Add to Up Next'}
            aria-label={inAudioQueue ? 'Remove episode from Up Next' : 'Add episode to Up Next'}
            aria-pressed={inAudioQueue}
            disabled={audioQueueBusy}
            onclick={() => void handleToggleAudioQueue()}
          >
            {inAudioQueue ? '✓ Up Next' : '+ Up Next'}
          </button>
        {/if}
      {/if}
      {#if canFetchFullArticle}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          disabled={fetchingFull || triageBusy}
          aria-busy={fetchingFull}
          onclick={() => void handleFetchFullArticle()}
        >
          {fetchingFull ? 'Fetching…' : 'Fetch Full Article'}
        </button>
      {/if}
    {/if}
  {/snippet}

  {#if data}
    {#if data.pdf_media_id}
      <div class="reader-pdf-toolbar">
        <div class="view-mode-switch" role="group" aria-label="PDF view mode">
          {#each [
            { mode: 'extracted', label: 'Extracted' },
            { mode: 'split', label: 'Split' },
            { mode: 'pdf', label: 'PDF' },
          ] as opt (opt.mode)}
            <button
              type="button"
              class="btn btn-small btn-ghost"
              class:is-active={pdfMode === opt.mode}
              aria-pressed={pdfMode === opt.mode}
              onclick={() => void switchPdfMode(opt.mode as 'extracted' | 'pdf' | 'split')}
            >
              {opt.label}
            </button>
          {/each}
        </div>
        <a
          href={endpoints.media.url(data.pdf_media_id)}
          target="_blank"
          rel="noopener noreferrer"
          data-native-nav="1"
        >
          Open PDF ↗
        </a>
      </div>
    {/if}

    {#if videoSrc}
      <div class="reader-media-box">
        {#if videoError}
          <div class="video-error-fallback" role="alert">
            <p class="video-error-msg">Unable to play video stream in this browser.</p>
            <a
              class="btn btn-small btn-ghost"
              href={directVideoUrl ?? videoSrc}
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
            poster={videoPoster ?? undefined}
            src={videoSrc}
            onloadedmetadata={handleVideoLoadedMetadata}
            onseeked={handleVideoSeeked}
            onplay={() => {
              videoPlaying = true;
              if (player.isPlaying) {
                player.pause();
              }
              if (videoEl && videoEl.currentTime < 1) {
                applyVideoSkipIntroIfEligible();
              }
            }}
            ontimeupdate={handleVideoTimeUpdate}
            onpause={() => {
              videoPlaying = false;
              if (
                !videoAutoFinishSent &&
                videoEl &&
                data &&
                Number.isFinite(videoEl.duration) &&
                videoEl.duration > 0
              ) {
                sendProgressBeacon(
                  data.detail.id,
                  videoEl.currentTime / videoEl.duration,
                  'video',
                  true,
                );
              }
            }}
            onended={() => {
              videoPlaying = false;
              if (!data || videoAutoFinishSent) return;
              if (isVideoPodcast) {
                markVideoEpisodeFinished();
              } else {
                videoAutoFinishSent = true;
                sendProgressBeacon(data.detail.id, 1, 'video', true);
              }
            }}
            onerror={() => {
              videoError = true;
              videoPlaying = false;
            }}
          >
            <track kind="captions" />
          </video>
        {/if}
      </div>
    {:else if isVideo}
      <div class="reader-media-box video-hero-card">
        {#if data.detail.thumbnail_url}
          {#if itemHref}
            <a
              class="video-hero-thumb-link"
              href={itemHref}
              target={canCastYouTube ? undefined : '_blank'}
              rel="noopener noreferrer"
              tabindex="-1"
              aria-hidden="true"
              onclick={handleVideoLinkClick}
            >
              <img
                class="video-hero-thumb"
                src={data.detail.thumbnail_url}
                alt=""
                loading="lazy"
                referrerpolicy="no-referrer"
              />
            </a>
          {:else}
            <div class="video-hero-thumb-link">
              <img
                class="video-hero-thumb"
                src={data.detail.thumbnail_url}
                alt=""
                loading="lazy"
                referrerpolicy="no-referrer"
              />
            </div>
          {/if}
        {/if}
        <div class="video-hero-body">
          {#if videoHeroChannelName || durationDisplay}
            <div class="video-hero-meta">
              {#if videoHeroChannelName}
                <span class="video-hero-channel">{videoHeroChannelName}</span>
              {/if}
              {#if videoHeroChannelName && durationDisplay}
                <span aria-hidden="true">·</span>
              {/if}
              {#if durationDisplay}
                <span class="video-hero-duration">{durationDisplay}</span>
              {/if}
            </div>
          {/if}
          {#if itemHref || canCastYouTube}
            <div class="video-hero-actions">
              {#if canCastYouTube && youtubeVideoId}
                <button
                  type="button"
                  class="btn btn-primary"
                  onclick={castCurrentVideo}
                >
                  <Icons name="tv" />
                  <span>Cast to {smartTube.activeDevice?.name}</span>
                </button>
                <button
                  type="button"
                  class="btn btn-ghost"
                  onclick={() => {
                    if (!data || !youtubeVideoId) return;
                    void smartTube.queueVideo({
                      videoId: youtubeVideoId,
                      itemId: data.detail.id,
                      title: data.title_plain,
                      channel: videoChannelName,
                    });
                  }}
                >
                  + TV Queue
                </button>
              {/if}
              {#if itemHref}
                <a
                  class="btn"
                  class:btn-primary={!canCastYouTube}
                  class:btn-ghost={canCastYouTube}
                  href={itemHref}
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  {isYouTubeVideo ? 'Watch on YouTube ↗' : 'Watch Video ↗'}
                  <span class="sr-only"> (opens in new tab)</span>
                </a>
              {/if}
            </div>
          {/if}
        </div>
      </div>
    {/if}

    {#if chapters.length > 0 && pdfMode !== 'pdf'}
      <EpisodeChapters
        itemId={data.detail.id}
        {chapters}
        activeIndex={activeChapterIndex}
        isPlaying={isChapterMediaPlaying}
        onSelectChapter={handleSelectChapter}
      />
    {/if}

    <div class="reader-pdf-workspace">
      {#if data.content_html}
        <div bind:this={proseEl} class="reader-prose">
          {@html data.content_html}
        </div>
      {:else if data.summary_html}
        <div class="reader-prose">
          {@html data.summary_html}
        </div>
      {:else if !data.pdf_media_id && !videoSrc}
        <p class="empty">
          {isVideo
            ? 'No video description available.'
            : 'No extracted text available. Open the original link above to read.'}
        </p>
      {/if}

      {#if data.pdf_media_id}
        <div class="reader-media-box reader-pdf-box">
          {#if pdfIframeLoaded}
            <iframe
              class="reader-pdf-frame"
              title={data.title_plain}
              src={endpoints.media.url(data.pdf_media_id)}
            ></iframe>
          {/if}
        </div>
      {/if}
    </div>
  {/if}
</ReaderShell>

<style>
  .feed-meta-link {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .reader-compact-feed-prefs {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
  }

  .reader-pdf-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 1rem;
    margin: 0 0 1.25rem;
    padding-bottom: 0.7rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .view-mode-switch {
    display: inline-flex;
    gap: 0.3rem;
  }

  .view-mode-switch button.is-active {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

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

  .video-hero-card {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 1rem 1.25rem;
    border-radius: 2px;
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

  .reader-pdf-box {
    padding: 0.65rem 0.75rem;
  }

  .reader-pdf-frame {
    width: 100%;
    height: 78vh;
    min-height: 36rem;
    border: 1px solid var(--rule);
    border-radius: 2px;
    background: var(--paper);
    display: block;
  }

  :global(.reader-layout[data-pdf-mode="extracted"]) .reader-pdf-box {
    display: none;
  }

  :global(.reader-layout[data-pdf-mode="pdf"] article.reader-article) {
    max-width: none;
  }

  :global(.reader-layout[data-pdf-mode="pdf"]) .reader-prose {
    display: none;
  }

  :global(.reader-layout[data-pdf-mode="split"]) {
    grid-template-columns: minmax(0, 1fr) clamp(11rem, 15vw, 14rem);
    gap: clamp(1.25rem, 2vw, 2rem);
  }

  :global(.reader-layout[data-pdf-mode="split"] article.reader-article) {
    max-width: none;
  }

  :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-workspace {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    gap: 1.5rem;
    align-items: start;
  }

  :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-box {
    position: sticky;
    top: 1rem;
    margin: 0;
  }

  :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-frame {
    height: calc(100vh - 5.5rem);
    min-height: 32rem;
  }

  @media (max-width: 1120px) {
    :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-workspace {
      grid-template-columns: 1fr;
    }
    :global(.reader-layout[data-pdf-mode="split"]) .reader-pdf-box {
      position: static;
      margin-bottom: 1.5rem;
    }
  }

  @media (max-width: 1020px) {
    :global(.reader-layout[data-pdf-mode="split"]) {
      grid-template-columns: minmax(0, 1fr);
    }
  }
</style>
