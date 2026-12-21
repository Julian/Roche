<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { ApiError, sendProgressBeacon } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    FetchFullContentRequest,
    ItemDetail,
    ItemReaderPayload,
    PodcastChapter,
    ProgressSource,
  } from '../lib/api/types';
  import { returnToReaderBackLabel, safeLocalReturnTo } from '../lib/returnTo';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import {
    showOutroSkippedToast,
    undoAutoFinishedPodcastEpisode,
  } from '../lib/stores/player/trimLifecycle';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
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
  import { clampPlaybackSpeed } from '../lib/utils/playbackTrim';
  import { ProgressReporter } from '../lib/utils/progressReporter';
  import { createReaderDwell } from '../lib/utils/readerDwell.svelte';
  import { resolveReaderFetchErrorNotice } from '../lib/utils/readerFetchError';
  import { computeScrollProgress, READER_SHORT_PAGE_MAX_SCROLL } from '../lib/utils/readerProgress';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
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
  import ReaderVideoPlayer from '../components/ReaderVideoPlayer.svelte';
  import ReaderFooterActions from '../components/reader/ReaderFooterActions.svelte';
  import ReaderSideRail from '../components/reader/ReaderSideRail.svelte';
  import ReaderTopBar from '../components/reader/ReaderTopBar.svelte';

  interface Props {
    id: string;
  }

  let { id }: Props = $props();

  const readerFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load article.',
  });
  const fetchFull = createRouteFetch({
    fallbackError: 'Unable to fetch full article from the original page.',
  });

  let data = $state<ItemReaderPayload | null>(null);
  let loading = $derived(readerFetch.loading);
  let errorMsg = $derived(readerFetch.error);

  let pdfMode = $state<'extracted' | 'pdf' | 'split' | null>(null);
  let pdfIframeLoaded = $state(false);
  let suppressAutoFinish = $state(false);
  let autoFinishTriggered = $state(false);

  let proseEl = $state<HTMLElement | null>(null);
  let videoPlayerRef = $state<ReturnType<typeof ReaderVideoPlayer> | null>(null);
  let videoCurrentTime = $state(-1);
  let videoPlaying = $state(false);
  let videoResetKey = $state(0);

  let triageBusy = $state(false);
  let audioQueueBusy = $state(false);
  let fetchingFull = $derived(fetchFull.loading);
  let feedPrefBusy = $state(false);
  let autoFinishToastId: number | null = null;
  let autoFinishedFromQueue = false;
  let fetchGen = 0;
  let pendingProgressBeacon: Promise<void> | null = null;

  function dismissAutoFinishToast(): void {
    if (autoFinishToastId !== null) {
      toast.dismiss(autoFinishToastId);
      autoFinishToastId = null;
    }
  }

  function abortFetchFull(): void {
    fetchFull.reset();
  }

  function sendTrackedProgress(
    itemId: string,
    progress: number,
    source: ProgressSource | null,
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

  const readerProgress = new ProgressReporter({
    source: 'reader',
    minIntervalMs: 0,
    minPeriodicDelta: 0.05,
    minFlushDelta: 0.01,
    send: sendTrackedProgress,
  });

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
    if (!data || !canAutoTrackScroll() || data.triage_state !== 'new') return;
    const snap = computeScrollProgress(
      window.scrollY,
      document.documentElement.scrollHeight,
      window.innerHeight,
    );
    if (snap.isShortPage || snap.frac <= 0.01) return;
    readerProgress.flush(data.detail.id, snap.frac, keepalive);
  }

  function handleScrollFraction(frac: number): void {
    if (!data || data.triage_state !== 'new') return;
    if (frac > readerProgress.lastPostedProgress) {
      readerProgress.reportPeriodic(data.detail.id, frac, false);
    }
  }

  function triggerScrollAutoFinish(): void {
    if (
      readerFetch.destroyed ||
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
    readerProgress.force(itemId, 1, true);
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
          if (readerFetch.destroyed || fetchGen !== snapGen) return;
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
          if (!readerFetch.destroyed) {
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

  const reader = createReaderDwell({
    showProseTools: () => showProseTools,
    canAutoTrackScroll,
    hasDwellContent: () => Boolean(data && (data.content_html || data.summary_html)),
    onAutoFinish: triggerScrollAutoFinish,
    onScrollFraction: handleScrollFraction,
    onFlushProgress: flushProgress,
    onStar: toggleStar,
    onQueue: toggleQueue,
    onDismiss: toggleDismiss,
    getDiscussionHref: () => data?.discussions.map((d) => safeHttpHref(d.url)).find(Boolean) ?? null,
    onBack: () => router.navigate(returnTo),
  });

  let contentHtml = $derived(data?.content_html ?? null);
  let fetchErrorNotice = $derived(resolveReaderFetchErrorNotice(data?.fetch_error));
  let hasVisibleToc = $derived(reader.tocItems.length > 0 && pdfMode !== 'pdf');

  $effect(() =>
    reader.bindProse(proseEl, contentHtml, {
      idPrefix: 'sec',
      getFallbackTitle: () => (data ? data.title_plain : null),
    }),
  );

  async function loadReader(viewParam?: string | null): Promise<void> {
    autoFinishTriggered = false;
    autoFinishedFromQueue = false;
    readerProgress.reset(0);
    abortFetchFull();
    reader.clearShortDwell();
    dismissAutoFinishToast();
    await readerFetch.run(
      (signal) => endpoints.items.reader(id, { view: viewParam }, signal),
      {
        onSuccess: async (payload, signal) => {
          data = payload;
          if (payload.feed) {
            feedPrefs.syncSingleFeed(payload.feed);
          } else if (payload.detail.feed_id && !feedPrefs.loaded) {
            void feedPrefs.ensureLoaded();
          }
          videoCurrentTime = -1;
          videoPlaying = false;
          videoResetKey += 1;
          pdfMode = payload.pdf_mode;
          pdfIframeLoaded = payload.pdf_mode === 'pdf' || payload.pdf_mode === 'split';
          router.setTitle(payload.title_plain);
          await tick();
          if (signal.aborted || readerFetch.destroyed) return;
          reader.recomputeReadPct();
          reader.scheduleShortDwell();
        },
      },
    );
  }

  $effect(() => {
    void id;
    suppressAutoFinish = false;
    const initialView = untrack(() => router.route.query.get('view'));
    untrack(() => {
      void loadReader(initialView);
    });
    return () => readerFetch.abort();
  });

  watchDataRevision(() => {
    if (!fetchingFull) {
      void loadReader(pdfMode);
    }
  });

  onMount(() => {
    const unsubAudio = player.onAudioAutoFinished((finishedId) => {
      if (data && data.detail.id === finishedId) {
        data = { ...data, triage_state: 'finished', is_consumed: true };
      }
    });

    return () => {
      unsubAudio();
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
    reader.clearShortDwell();
    const itemId = data.detail.id;
    const shouldUndoAutoFinish = autoFinishTriggered && data.triage_state === 'finished';
    const requeueNonFeed = autoFinishedFromQueue;
    if (shouldUndoAutoFinish) {
      dismissAutoFinishToast();
    }
    await fetchFull.run(
      async (signal) => {
        // Wait for any in-flight progress beacon so it cannot race ahead of or after our reset.
        if (pendingProgressBeacon) {
          await pendingProgressBeacon;
        }
        if (signal.aborted || data?.detail.id !== itemId) return null;
        const body: FetchFullContentRequest = {
          undo_auto_finish: shouldUndoAutoFinish,
          requeue_non_feed: requeueNonFeed,
        };
        return endpoints.items.fetchFullContent(itemId, body, { signal });
      },
      {
        onSuccess: async (updated, signal) => {
          if (!updated || data?.detail.id !== itemId) return;
          fetchGen += 1;
          data = updated;
          pdfMode = updated.pdf_mode;
          router.setTitle(updated.title_plain);
          autoFinishTriggered = false;
          autoFinishedFromQueue = false;
          readerProgress.reset(0);
          reader.resetReadPct();
          await tick();
          if (signal.aborted || fetchFull.destroyed || data?.detail.id !== itemId) return;
          window.scrollTo({ top: 0, behavior: 'auto' });
          const maxScroll = reader.recomputeReadPct();
          const didUndoAutoFinish = shouldUndoAutoFinish && updated.triage_state !== 'finished';
          // Only re-enable auto-finish if the fetched article is scrollable (or we just reversed an
          // automatic teaser finish); if the user explicitly clicked Undo and the fetched page still
          // fits in one viewport, keep suppressAutoFinish=true to avoid re-auto-finishing 4s later.
          if (maxScroll > READER_SHORT_PAGE_MAX_SCROLL || didUndoAutoFinish) {
            suppressAutoFinish = false;
          }
          reader.scheduleShortDwell();
          toast.show(
            didUndoAutoFinish ? 'Full article fetched — marked unread' : 'Full article fetched',
          );
        },
        onError: (_err, msg) => {
          // Intentionally keep shortDwellTimer cancelled on failed fetch so a paywalled/failed teaser
          // is not auto-finished behind the error toast.
          if (data?.detail.id === itemId) {
            toast.show(msg, { isError: true });
            if (!data.content_html && !data.summary_html) {
              const snapGen = fetchGen;
              void endpoints.items
                .reader(itemId)
                .then((refreshed) => {
                  if (
                    fetchGen === snapGen &&
                    !readerFetch.destroyed &&
                    data?.detail.id === itemId &&
                    !data.content_html &&
                    !data.summary_html
                  ) {
                    data = {
                      ...data,
                      fetch_error: refreshed.fetch_error,
                      metadata: refreshed.metadata,
                    };
                  }
                })
                .catch(() => {});
            }
          }
          return false;
        },
      },
    );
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
      if (readerFetch.destroyed || data?.feed?.id !== feedId) return;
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
      if (!readerFetch.destroyed && data?.feed?.id === feedId) {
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
      if (readerFetch.destroyed || data?.feed?.id !== feedId) return;
      data = { ...data, feed: updatedFeed };
      toast.show(
        updatedFeed.show_in_inbox
          ? 'Showing this feed in Inbox'
          : 'Hid this feed from Inbox',
      );
    } catch (err) {
      if (!readerFetch.destroyed && data?.feed?.id === feedId) {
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
    if (isFinished) {
      const targetItemId = data.detail.id;
      const confirmed = await confirmDialog.ask({
        title: 'Undo Finished',
        message: 'Undo Finished and remove this item from your Diary?',
        confirmLabel: 'Undo Finished',
        destructive: true,
      });
      if (
        !confirmed ||
        !data ||
        data.detail.id !== targetItemId ||
        !isFinished ||
        triageBusy ||
        fetchingFull
      ) {
        return;
      }
    }
    triageBusy = true;
    dismissAutoFinishToast();
    try {
      if (isFinished) {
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

  function playCurrentAudio(triggerEl: HTMLElement, startTimeSeconds?: number): void {
    if (!data) return;
    videoPlayerRef?.pause();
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
    if (videoPlayerRef && (!hasAudio || videoPlaying)) {
      videoPlayerRef.seekAndPlay(startSec);
      return;
    }
    if (hasAudio) {
      playCurrentAudio(triggerEl, startSec);
      return;
    }
    videoPlayerRef?.seekAndPlay(startSec);
  }

  function handlePodcastVideoFinished(opts: {
    skippedOutroSecs?: number;
    onUndoSuccess: () => void;
  }): void {
    if (!data) return;
    const itemId = data.detail.id;
    const wasQueued = audioQueue.has(itemId);
    const snapGen = fetchGen;
    audioQueue.pruneLocal(itemId);
    data = {
      ...data,
      triage_state: 'finished',
      is_consumed: true,
      detail: { ...data.detail, is_finished: true, read_progress: 1, in_want_to_read: false },
    };
    if (opts.skippedOutroSecs) {
      showOutroSkippedToast({
        skipEndingSecs: opts.skippedOutroSecs,
        onUndo: async () => {
          await undoAutoFinishedPodcastEpisode({
            itemId,
            wasQueued,
            onUnfinished: (updated) => {
              if (!readerFetch.destroyed && fetchGen === snapGen && data && data.detail.id === itemId) {
                opts.onUndoSuccess();
                data = {
                  ...data,
                  detail: mergeReaderDetail(data, updated),
                  triage_state: 'new',
                  is_consumed: false,
                };
              }
            },
          });
        },
      });
    }
  }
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
  {loading}
  ready={Boolean(data)}
  loadingLabel="Loading reader…"
  {errorMsg}
  readPct={reader.readPct}
  fontSizeIdx={reader.fontSizeIdx}
  {hasVisibleToc}
  articleItemId={data?.detail.id ?? ''}
  {pdfMode}
>
  <ReaderTopBar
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
    {showProseTools}
    {hasVisibleToc}
    fontSizeIdx={reader.fontSizeIdx}
    onAdjustFont={reader.adjustFont}
    tocItems={reader.tocItems}
    activeTocId={reader.activeTocId}
    compactToolsExtra={data?.feed ? compactToolsFeedPrefs : undefined}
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
  </ReaderTopBar>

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
      <ReaderVideoPlayer
        bind:this={videoPlayerRef}
        bind:currentTime={videoCurrentTime}
        bind:playing={videoPlaying}
        itemId={data.detail.id}
        src={videoSrc}
        fallbackHref={directVideoUrl ?? videoSrc}
        poster={videoPoster}
        readProgress={data.detail.read_progress}
        {isVideoPodcast}
        playbackRate={effectiveVideoRate}
        skipIntroSecs={videoSkipIntroSecs}
        skipEndingSecs={videoSkipEndingSecs}
        resetKey={videoResetKey}
        onPodcastFinished={handlePodcastVideoFinished}
      />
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
        {#if !isVideo && fetchErrorNotice}
          <section class="reader-fetch-fallback" aria-label="Article fetch error">
            <div class="fallback-kicker">{fetchErrorNotice.kicker}</div>
            <p class="fallback-msg">{fetchErrorNotice.message}</p>
            <div class="flex-row">
              {#if itemHref}
                <a
                  class="btn btn-primary"
                  href={itemHref}
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  Open Original ↗<span class="sr-only"> (opens in new tab)</span>
                </a>
              {/if}
              {#if canFetchFullArticle}
                <button
                  type="button"
                  class="btn btn-ghost"
                  disabled={fetchingFull || triageBusy}
                  aria-busy={fetchingFull}
                  onclick={() => void handleFetchFullArticle()}
                >
                  {fetchingFull ? 'Fetching…' : 'Retry Fetch'}
                </button>
              {/if}
            </div>
          </section>
        {:else}
          <p class="empty">
            {isVideo
              ? 'No video description available.'
              : 'No extracted text available. Open the original link above to read.'}
          </p>
        {/if}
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

  <ReaderFooterActions
    {isFinished}
    {isDismissed}
    finishedLabel={isVideo ? '✓ Watched' : '✓ Finished'}
    markFinishedLabel={isVideo ? 'Mark Watched' : 'Mark Finished'}
    restoreLabel="Put Back to Inbox"
    endPrompt={isVideo && !isFinished ? 'Finished watching?' : null}
    triageDisabled={triageBusy || fetchingFull}
    canRank={Boolean(data?.can_rank)}
    {compareHref}
    onFinishToggle={handleFinishToggle}
    onToggleDismiss={toggleDismiss}
    tags={data?.detail.tags ?? []}
    tagItemId={data?.detail.id ?? null}
    tagInputId="reader-add-tag"
    onTagsUpdated={(tags, updatedDetail) => {
      if (!data) return;
      data = { ...data, detail: { ...data.detail, tags: updatedDetail?.tags ?? tags } };
    }}
  />

  {#snippet rail()}
    <ReaderSideRail
      {hasVisibleToc}
      tocItems={reader.tocItems}
      activeTocId={reader.activeTocId}
      {showProseTools}
      fontSizeIdx={reader.fontSizeIdx}
      onAdjustFont={reader.adjustFont}
      isStarred={Boolean(data?.detail.is_favorite)}
      onToggleStar={toggleStar}
      isInQueue={Boolean(data?.detail.in_want_to_read)}
      onToggleQueue={toggleQueue}
      editMetadataHref={data ? `/entries/${encodeURIComponent(data.detail.id)}?edit=1` : null}
      historyHref={data ? `/entries/${encodeURIComponent(data.detail.id)}` : null}
      {isFinished}
      {compareHref}
      railLinksExtra={data?.feed ? railLinksFeedPrefs : undefined}
    />
  {/snippet}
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

  .reader-fetch-fallback {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-left: 3px solid var(--accent);
    border-radius: 2px;
    padding: 1.15rem 1.25rem;
    margin: 0 0 1.5rem;
  }

  .fallback-kicker {
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--accent);
    margin-bottom: 0.4rem;
  }

  .fallback-msg {
    margin: 0 0 0.85rem;
    color: var(--ink-soft);
    font-size: 0.94rem;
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
