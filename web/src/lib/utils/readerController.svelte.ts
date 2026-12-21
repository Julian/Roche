import { onDestroy, tick } from 'svelte';
import { ApiError, sendProgressBeacon } from '../api/client';
import { endpoints } from '../api/endpoints';
import type {
  FetchFullContentRequest,
  ItemDetail,
  ItemReaderPayload,
  PdfMode,
  ProgressSource,
  Tag,
} from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
import { returnToReaderBackLabel, safeLocalReturnTo } from '../returnTo';
import { router } from '../router.svelte';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { feedPrefs } from '../stores/feedPrefs.svelte';
import { player } from '../stores/player.svelte';
import {
  showOutroSkippedToast,
  undoAutoFinishedPodcastEpisode,
} from '../stores/player/trimLifecycle';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import { ProgressReporter, type ProgressSender } from './progressReporter';
import {
  buildSmartTubeVideoTarget,
  canAutoTrackReaderScroll,
  deriveReaderItemMeta,
  markReaderPayloadFinished,
  markReaderPayloadUnfinished,
  mergeReaderDetail,
  shouldReenableAutoFinishAfterFetch,
} from './readerItem';
import { computeScrollProgress, type ScrollProgressSnapshot } from './readerProgress';
import { RouteFetch } from './routeFetch.svelte';
import { addItemToQueue, removeItemFromQueue } from './video';

export interface ReaderControllerHooks {
  onBeforeLoad?: () => void;
  onAfterLoad?: () => void;
  onClearShortDwell?: () => void;
  onResetReadPct?: () => void;
  onRecomputeReadPct?: () => number;
  onScheduleShortDwell?: () => void;
  /** Injectable async settle hook for unit tests; defaults to Svelte `tick()`. */
  afterUpdate?: () => Promise<void>;
  /** Injectable viewport scroll reader for unit tests; defaults to `window`/`document`. */
  getScrollSnapshot?: () => ScrollProgressSnapshot;
  /** Injectable scroll-to-top hook for unit tests; defaults to `window.scrollTo`. */
  scrollToTop?: () => void;
  /** Injectable progress beacon sender for unit tests; defaults to `sendProgressBeacon`. */
  sendProgress?: ProgressSender;
}

function readViewportScrollSnapshot(): ScrollProgressSnapshot {
  if (typeof document === 'undefined' || typeof window === 'undefined') {
    return { maxScroll: 0, frac: 0, pct: 0, isShortPage: false };
  }
  return computeScrollProgress(
    window.scrollY,
    document.documentElement.scrollHeight,
    window.innerHeight,
  );
}

function defaultScrollToTop(): void {
  if (typeof window !== 'undefined') {
    window.scrollTo({ top: 0, behavior: 'auto' });
  }
}

/**
 * Svelte 5 rune state controller for `ReaderPage`: manages article loading, full-content fetching,
 * PDF view mode, scroll progress/auto-finish lifecycle, feed preference toggles, triage actions,
 * audio queue operations, and SmartTube / video-podcast callbacks.
 */
export class ReaderController {
  data = $state<ItemReaderPayload | null>(null);
  pdfMode = $state<PdfMode | null>(null);
  pdfIframeLoaded = $state(false);

  videoCurrentTime = $state(-1);
  videoPlaying = $state(false);
  videoResetKey = $state(0);

  triageBusy = $state(false);
  audioQueueBusy = $state(false);
  feedPrefBusy = $state(false);

  readonly #readerFetch = new RouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load article.',
  });
  readonly #fetchFull = new RouteFetch({
    fallbackError: 'Unable to fetch full article from the original page.',
  });
  readonly #hooks: ReaderControllerHooks;
  readonly #readerProgress: ProgressReporter;

  loading = $derived(this.#readerFetch.loading);
  errorMsg = $derived(this.#readerFetch.error);
  fetchingFull = $derived(this.#fetchFull.loading);
  meta = $derived(deriveReaderItemMeta(this.data));
  returnTo = $derived.by(() => {
    const fallback = this.data?.detail.in_want_to_read ? '/queue' : '/';
    return safeLocalReturnTo(router.route.query.get('return_to'), fallback);
  });
  backLabel = $derived(returnToReaderBackLabel(this.returnTo));

  #suppressAutoFinish = false;
  #autoFinishTriggered = false;
  #autoFinishedFromQueue = false;
  #autoFinishToastId: number | null = null;
  #fetchGen = 0;
  #pendingProgressBeacon: Promise<void> | null = null;

  constructor(hooks: ReaderControllerHooks = {}) {
    this.#hooks = hooks;
    this.#readerProgress = new ProgressReporter({
      source: 'reader',
      minIntervalMs: 0,
      minPeriodicDelta: 0.05,
      minFlushDelta: 0.01,
      send: this.#sendTrackedProgress,
    });
  }

  get destroyed(): boolean {
    return this.#readerFetch.destroyed;
  }

  get suppressAutoFinish(): boolean {
    return this.#suppressAutoFinish;
  }

  get autoFinishTriggered(): boolean {
    return this.#autoFinishTriggered;
  }

  #sendTrackedProgress = (
    itemId: string,
    progress: number,
    source: ProgressSource | null,
    keepalive: boolean,
  ): void => {
    const sender = this.#hooks.sendProgress ?? sendProgressBeacon;
    const promise = Promise.resolve(sender(itemId, progress, source, keepalive));
    this.#pendingProgressBeacon = promise;
    void promise.finally(() => {
      if (this.#pendingProgressBeacon === promise) {
        this.#pendingProgressBeacon = null;
      }
    });
  };

  dismissAutoFinishToast = (): void => {
    if (this.#autoFinishToastId !== null) {
      toast.dismiss(this.#autoFinishToastId);
      this.#autoFinishToastId = null;
    }
  };

  resetForNavigation(): void {
    this.#suppressAutoFinish = false;
  }

  abortLoad(): void {
    this.#readerFetch.abort();
  }

  abortFetchFull(): void {
    this.#fetchFull.reset();
  }

  destroy(): void {
    this.#readerFetch.destroy();
    this.#fetchFull.destroy();
    this.dismissAutoFinishToast();
  }

  canAutoTrackScroll = (): boolean => {
    return canAutoTrackReaderScroll({
      data: this.data,
      fetchingFull: this.fetchingFull,
      directVideoUrl: this.meta.directVideoUrl,
      pdfMode: this.pdfMode,
      isAudioPlaying: this.data ? player.isItemPlaying(this.data.detail.id) : false,
    });
  };

  flushProgress = (keepalive: boolean): void => {
    if (!this.data || !this.canAutoTrackScroll() || this.data.triage_state !== 'new') return;
    const snap = (this.#hooks.getScrollSnapshot ?? readViewportScrollSnapshot)();
    if (snap.isShortPage || snap.frac <= 0.01) return;
    this.#readerProgress.flush(this.data.detail.id, snap.frac, keepalive);
  };

  handleScrollFraction = (frac: number): void => {
    if (!this.data || this.data.triage_state !== 'new') return;
    if (frac > this.#readerProgress.lastPostedProgress) {
      this.#readerProgress.reportPeriodic(this.data.detail.id, frac, false);
    }
  };

  triggerScrollAutoFinish = (): void => {
    if (
      this.#readerFetch.destroyed ||
      !this.data ||
      this.fetchingFull ||
      this.#autoFinishTriggered ||
      this.#suppressAutoFinish ||
      this.data.triage_state === 'finished' ||
      this.data.triage_state === 'dismissed'
    ) {
      return;
    }
    this.#autoFinishTriggered = true;
    this.#autoFinishedFromQueue = Boolean(this.data.detail.in_want_to_read);
    const itemId = this.data.detail.id;
    const snapGen = this.#fetchGen;
    this.#readerProgress.force(itemId, 1, true);
    this.data = markReaderPayloadFinished(this.data);
    this.dismissAutoFinishToast();
    this.#autoFinishToastId = toast.show('Marked finished', {
      onUndo: async () => {
        this.#autoFinishToastId = null;
        try {
          const updated = await endpoints.items.unfinish(itemId, { requeue: true });
          if (this.#readerFetch.destroyed || this.#fetchGen !== snapGen) return;
          this.#autoFinishTriggered = false;
          this.#autoFinishedFromQueue = false;
          this.#suppressAutoFinish = true;
          if (this.data && this.data.detail.id === itemId) {
            this.data = markReaderPayloadUnfinished(this.data, updated);
          }
          toast.show('Marked unfinished');
        } catch {
          if (!this.#readerFetch.destroyed) {
            toast.show('Could not undo Finished — please try again.', { isError: true });
          }
        }
      },
    });
  };

  async loadReader(itemId: string, viewParam?: string | null): Promise<void> {
    this.#autoFinishTriggered = false;
    this.#autoFinishedFromQueue = false;
    this.#readerProgress.reset(0);
    this.abortFetchFull();
    this.#hooks.onBeforeLoad?.();
    this.dismissAutoFinishToast();
    await this.#readerFetch.run(
      (signal) => endpoints.items.reader(itemId, { view: viewParam }, signal),
      {
        onSuccess: async (payload, signal) => {
          this.data = payload;
          if (payload.feed) {
            feedPrefs.syncSingleFeed(payload.feed);
          } else if (payload.detail.feed_id && !feedPrefs.loaded) {
            void feedPrefs.ensureLoaded();
          }
          this.videoCurrentTime = -1;
          this.videoPlaying = false;
          this.videoResetKey += 1;
          this.pdfMode = payload.pdf_mode;
          this.pdfIframeLoaded = payload.pdf_mode === 'pdf' || payload.pdf_mode === 'split';
          router.setTitle(payload.title_plain);
          await (this.#hooks.afterUpdate ?? tick)();
          if (signal.aborted || this.#readerFetch.destroyed) return;
          this.#hooks.onAfterLoad?.();
        },
      },
    );
  }

  switchPdfMode = async (mode: PdfMode): Promise<void> => {
    if (!this.data) return;
    if (mode !== 'pdf' && this.data.pdf_unextracted) {
      const sp = new URLSearchParams(router.search);
      sp.set('view', mode);
      router.replaceSearch(sp);
      await this.loadReader(this.data.detail.id, mode);
      return;
    }
    this.pdfMode = mode;
    if (mode === 'pdf' || mode === 'split') {
      this.pdfIframeLoaded = true;
    }
    const sp = new URLSearchParams(router.search);
    sp.set('view', mode);
    router.replaceSearch(sp);
  };

  handleFetchFullArticle = async (): Promise<void> => {
    if (!this.data || this.fetchingFull || this.triageBusy) return;
    this.#hooks.onClearShortDwell?.();
    const itemId = this.data.detail.id;
    const shouldUndoAutoFinish =
      this.#autoFinishTriggered && this.data.triage_state === 'finished';
    const requeueNonFeed = this.#autoFinishedFromQueue;
    if (shouldUndoAutoFinish) {
      this.dismissAutoFinishToast();
    }
    await this.#fetchFull.run(
      async (signal) => {
        // Wait for any in-flight progress beacon so it cannot race ahead of or after our reset.
        if (this.#pendingProgressBeacon) {
          await this.#pendingProgressBeacon;
        }
        if (signal.aborted || this.data?.detail.id !== itemId) return null;
        const body: FetchFullContentRequest = {
          undo_auto_finish: shouldUndoAutoFinish,
          requeue_non_feed: requeueNonFeed,
        };
        return endpoints.items.fetchFullContent(itemId, body, { signal });
      },
      {
        onSuccess: async (updated, signal) => {
          if (!updated || this.data?.detail.id !== itemId) return;
          this.#fetchGen += 1;
          this.data = updated;
          this.pdfMode = updated.pdf_mode;
          router.setTitle(updated.title_plain);
          this.#autoFinishTriggered = false;
          this.#autoFinishedFromQueue = false;
          this.#readerProgress.reset(0);
          this.#hooks.onResetReadPct?.();
          await (this.#hooks.afterUpdate ?? tick)();
          if (signal.aborted || this.#fetchFull.destroyed || this.data?.detail.id !== itemId) {
            return;
          }
          (this.#hooks.scrollToTop ?? defaultScrollToTop)();
          const maxScroll = this.#hooks.onRecomputeReadPct?.() ?? 0;
          const didUndoAutoFinish = shouldUndoAutoFinish && updated.triage_state !== 'finished';
          if (
            shouldReenableAutoFinishAfterFetch({
              maxScroll,
              shouldUndoAutoFinish,
              updatedTriageState: updated.triage_state,
            })
          ) {
            this.#suppressAutoFinish = false;
          }
          this.#hooks.onScheduleShortDwell?.();
          toast.show(
            didUndoAutoFinish ? 'Full article fetched — marked unread' : 'Full article fetched',
          );
        },
        onError: (_err, msg) => {
          // Intentionally keep shortDwellTimer cancelled on failed fetch so a paywalled/failed teaser
          // is not auto-finished behind the error toast.
          if (this.data?.detail.id === itemId) {
            toast.show(msg, { isError: true });
            if (!this.data.content_html && !this.data.summary_html) {
              const snapGen = this.#fetchGen;
              void endpoints.items
                .reader(itemId)
                .then((refreshed) => {
                  if (
                    this.#fetchGen === snapGen &&
                    !this.#readerFetch.destroyed &&
                    this.data?.detail.id === itemId &&
                    !this.data.content_html &&
                    !this.data.summary_html
                  ) {
                    this.data = {
                      ...this.data,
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
  };

  toggleFeedAutoFetch = async (): Promise<void> => {
    if (!this.data?.feed || this.feedPrefBusy) return;
    this.feedPrefBusy = true;
    const feedId = this.data.feed.id;
    const prevValue = Boolean(this.data.feed.fetch_full_content);
    const nextValue = !prevValue;
    try {
      const updatedFeed = await endpoints.feeds.update(
        feedId,
        { fetch_full_content: nextValue },
        { background: true },
      );
      feedPrefs.syncSingleFeed(updatedFeed);
      if (this.#readerFetch.destroyed || this.data?.feed?.id !== feedId) return;
      this.data = { ...this.data, feed: updatedFeed };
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
      if (!this.#readerFetch.destroyed && this.data?.feed?.id === feedId) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update feed setting.', {
          isError: true,
        });
      }
    } finally {
      this.feedPrefBusy = false;
    }
  };

  toggleFeedShowInInbox = async (): Promise<void> => {
    if (!this.data?.feed || this.feedPrefBusy) return;
    this.feedPrefBusy = true;
    const feedId = this.data.feed.id;
    const nextValue = !this.data.feed.show_in_inbox;
    try {
      const updatedFeed = await endpoints.feeds.update(feedId, { show_in_inbox: nextValue });
      feedPrefs.syncSingleFeed(updatedFeed);
      void refresh.syncUnread();
      if (this.#readerFetch.destroyed || this.data?.feed?.id !== feedId) return;
      this.data = { ...this.data, feed: updatedFeed };
      toast.show(
        updatedFeed.show_in_inbox
          ? 'Showing this feed in Inbox'
          : 'Hid this feed from Inbox',
      );
    } catch (err) {
      if (!this.#readerFetch.destroyed && this.data?.feed?.id === feedId) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update feed setting.', {
          isError: true,
        });
      }
    } finally {
      this.feedPrefBusy = false;
    }
  };

  toggleStar = async (): Promise<void> => {
    if (!this.data) return;
    const itemId = this.data.detail.id;
    const prev = this.data.detail.is_favorite;
    const next = !prev;
    this.data = { ...this.data, detail: { ...this.data.detail, is_favorite: next } };
    try {
      await endpoints.items.update(itemId, { is_favorite: next });
    } catch (err) {
      if (this.data && this.data.detail.id === itemId) {
        this.data = { ...this.data, detail: { ...this.data.detail, is_favorite: prev } };
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', {
        isError: true,
      });
    }
  };

  toggleQueue = async (): Promise<void> => {
    if (!this.data) return;
    const snapId = this.data.detail.id;
    const snapDetail = this.data.detail;
    const isVideo = this.meta.isVideo;
    const prev = this.data.detail.in_want_to_read;
    const next = !prev;
    this.data = { ...this.data, detail: { ...this.data.detail, in_want_to_read: next } };
    try {
      if (next) {
        await addItemToQueue(snapId, snapDetail);
        toast.show(isVideo ? 'Added to Video Queue' : 'Added to Queue');
      } else {
        await removeItemFromQueue(snapId, snapDetail);
        toast.show('Removed from Queue', {
          onUndo: async () => {
            await addItemToQueue(snapId, snapDetail);
            if (this.data && this.data.detail.id === snapId) {
              this.data = {
                ...this.data,
                detail: { ...this.data.detail, in_want_to_read: true },
              };
            }
          },
        });
      }
    } catch (err) {
      if (this.data && this.data.detail.id === snapId) {
        this.data = { ...this.data, detail: { ...this.data.detail, in_want_to_read: prev } };
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', {
        isError: true,
      });
    }
  };

  handleFinishToggle = async (rankAfter = false): Promise<void> => {
    if (!this.data || this.triageBusy || this.fetchingFull) return;
    const targetItemId = this.data.detail.id;
    const wasFinished = this.meta.isFinished;
    if (wasFinished) {
      const confirmed = await confirmDialog.ask({
        title: 'Undo Finished',
        message: 'Undo Finished and remove this item from your Diary?',
        confirmLabel: 'Undo Finished',
        destructive: true,
      });
      if (
        !confirmed ||
        !this.data ||
        this.data.detail.id !== targetItemId ||
        !this.meta.isFinished ||
        this.triageBusy ||
        this.fetchingFull
      ) {
        return;
      }
    }
    this.triageBusy = true;
    this.dismissAutoFinishToast();
    try {
      if (wasFinished) {
        const updated = await endpoints.items.unfinish(targetItemId, { requeue: true });
        void audioQueue.load(true);
        if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
          return;
        }
        this.#autoFinishTriggered = false;
        this.#autoFinishedFromQueue = false;
        this.#suppressAutoFinish = true;
        this.data = markReaderPayloadUnfinished(this.data, updated);
        toast.show('Marked unfinished');
      } else {
        const isVideo = this.meta.isVideo;
        const res = await endpoints.items.finish(targetItemId, {});
        audioQueue.pruneLocal(targetItemId);
        if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
          return;
        }
        this.#autoFinishTriggered = false;
        this.#autoFinishedFromQueue = false;
        this.data = {
          ...this.data,
          detail: mergeReaderDetail(this.data, res.item),
          triage_state: 'finished',
          is_consumed: true,
          rank_slug: res.rank_slug ?? this.data.rank_slug,
        };
        const msg = isVideo
          ? 'Marked watched & logged to Diary'
          : 'Marked finished & logged to Diary';
        toast.show(msg);
        if (rankAfter && res.rank_slug) {
          router.navigate(
            `/rank/${encodeURIComponent(res.rank_slug)}?focus=${encodeURIComponent(targetItemId)}`,
          );
        }
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update finished state.', {
        isError: true,
      });
    } finally {
      this.triageBusy = false;
    }
  };

  toggleDismiss = async (): Promise<void> => {
    if (!this.data || this.triageBusy || this.fetchingFull) return;
    const targetItemId = this.data.detail.id;
    const wasDismissed = this.meta.isDismissed;
    this.triageBusy = true;
    this.dismissAutoFinishToast();
    try {
      if (wasDismissed) {
        const updated = await endpoints.items.markNew(targetItemId);
        if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
          return;
        }
        this.#autoFinishTriggered = false;
        this.#autoFinishedFromQueue = false;
        this.#suppressAutoFinish = true;
        this.data = {
          ...this.data,
          detail: mergeReaderDetail(this.data, updated),
          triage_state: 'new',
        };
        toast.show('Put back to Inbox');
      } else {
        this.#autoFinishTriggered = false;
        this.#autoFinishedFromQueue = false;
        const snapReturnTo = this.returnTo;
        await endpoints.items.dismiss(targetItemId);
        audioQueue.pruneLocal(targetItemId);
        if (!this.#readerFetch.destroyed && this.data?.detail.id === targetItemId) {
          router.navigate(snapReturnTo);
        }
        toast.show('Dismissed', {
          onUndo: async () => {
            await endpoints.items.markNew(targetItemId);
            void audioQueue.load(true);
            router.navigate(
              `/reader/${encodeURIComponent(targetItemId)}?return_to=${encodeURIComponent(snapReturnTo)}`,
            );
          },
        });
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update item.', {
        isError: true,
      });
    } finally {
      this.triageBusy = false;
    }
  };

  handlePlayNextInQueue = async (): Promise<void> => {
    if (!this.data || this.audioQueueBusy) return;
    this.audioQueueBusy = true;
    try {
      await audioQueue.add(this.data.detail.id, 'next', player.track?.itemId ?? null);
    } finally {
      this.audioQueueBusy = false;
    }
  };

  handleToggleAudioQueue = async (): Promise<void> => {
    if (!this.data || this.audioQueueBusy) return;
    this.audioQueueBusy = true;
    try {
      if (audioQueue.has(this.data.detail.id)) {
        await audioQueue.remove(this.data.detail.id);
      } else {
        await audioQueue.add(this.data.detail.id, 'end', player.track?.itemId ?? null);
      }
    } finally {
      this.audioQueueBusy = false;
    }
  };

  updateTags = (tags: Tag[], updatedDetail?: ItemDetail): void => {
    if (!this.data) return;
    this.data = {
      ...this.data,
      detail: { ...this.data.detail, tags: updatedDetail?.tags ?? tags },
    };
  };

  resumeScroll = (): void => {
    if (!this.data || typeof window === 'undefined' || typeof document === 'undefined') return;
    const maxScroll = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    window.scrollTo({
      top: Math.round(maxScroll * this.data.detail.read_progress),
      behavior: 'smooth',
    });
  };

  castCurrentVideo = (): void => {
    if (!this.data) return;
    smartTube.tryPlayUrl(buildSmartTubeVideoTarget(this.data, this.meta.videoChannelName));
  };

  queueCurrentVideoOnTv = (): void => {
    if (!this.data || !this.meta.youtubeVideoId) return;
    void smartTube.queueVideo({
      videoId: this.meta.youtubeVideoId,
      itemId: this.data.detail.id,
      title: this.data.title_plain,
      channel: this.meta.videoChannelName,
    });
  };

  handleVideoLinkClick = (e: MouseEvent): void => {
    if (!this.data) return;
    smartTube.handleYouTubeLinkClick(
      e,
      buildSmartTubeVideoTarget(this.data, this.meta.videoChannelName),
    );
  };

  handleAudioAutoFinished = (finishedId: string): void => {
    if (this.data && this.data.detail.id === finishedId) {
      this.data = { ...this.data, triage_state: 'finished', is_consumed: true };
    }
  };

  handlePodcastVideoFinished = (opts: {
    skippedOutroSecs?: number;
    onUndoSuccess: () => void;
  }): void => {
    if (!this.data) return;
    const itemId = this.data.detail.id;
    const wasQueued = audioQueue.has(itemId);
    const snapGen = this.#fetchGen;
    audioQueue.pruneLocal(itemId);
    this.data = markReaderPayloadFinished(this.data);
    if (opts.skippedOutroSecs) {
      showOutroSkippedToast({
        skipEndingSecs: opts.skippedOutroSecs,
        onUndo: async () => {
          await undoAutoFinishedPodcastEpisode({
            itemId,
            wasQueued,
            onUnfinished: (updated) => {
              if (
                !this.#readerFetch.destroyed &&
                this.#fetchGen === snapGen &&
                this.data &&
                this.data.detail.id === itemId
              ) {
                opts.onUndoSuccess();
                this.data = markReaderPayloadUnfinished(this.data, updated);
              }
            },
          });
        },
      });
    }
  };
}

/**
 * Creates a component-scoped `ReaderController` that cleans up in-flight fetches and toasts on unmount.
 */
export function createReaderController(hooks: ReaderControllerHooks = {}): ReaderController {
  const controller = new ReaderController(hooks);
  onDestroy(() => controller.destroy());
  return controller;
}
