import { onDestroy, tick } from 'svelte';
import { apiErrorMessage, sendEpubProgressBeacon, sendProgressBeacon } from '../api/client';
import { endpoints } from '../api/endpoints';
import type {
  EpubReadingPosition,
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
import { feedPrefs } from '../stores/feedPrefs.svelte';
import { player } from '../stores/player.svelte';
import {
  showOutroSkippedToast,
  undoAutoFinishedPodcastEpisode,
} from '../stores/player/trimLifecycle';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import { toggleItemStar } from './itemActions';
import { ProgressReporter, type ProgressSender } from './progressReporter';
import { ReaderAutoFinishController } from './readerAutoFinish';
import {
  buildSmartTubeVideoTarget,
  canAutoTrackReaderScroll,
  deriveReaderItemMeta,
  markReaderPayloadFinished,
  markReaderPayloadUnfinished,
  markReaderRebroadcastEditionConsumed,
  mergeReaderDetail,
  shouldReenableAutoFinishAfterFetch,
} from './readerItem';
import { readViewportScrollSnapshot, type ScrollProgressSnapshot } from './readerProgress';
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
  /** Injectable EPUB progress beacon sender for unit tests; defaults to `sendEpubProgressBeacon`. */
  sendEpubProgress?: typeof sendEpubProgressBeacon;
  /** Optional barrier awaited before triage mutations (`finish`, `unfinish`, `dismiss`). */
  onBeforeTriage?: () => void | Promise<void>;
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
  linkBusy = $state(false);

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

  readonly #autoFinish = new ReaderAutoFinishController();
  #fetchGen = 0;
  #editionParam: string | null = null;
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
    return this.#autoFinish.suppressed;
  }

  get autoFinishTriggered(): boolean {
    return this.#autoFinish.triggered;
  }

  #trackProgressPromise(promise: Promise<void>): void {
    this.#pendingProgressBeacon = promise;
    void promise.finally(() => {
      if (this.#pendingProgressBeacon === promise) {
        this.#pendingProgressBeacon = null;
      }
    });
  }

  #sendTrackedProgress = (
    itemId: string,
    progress: number,
    source: ProgressSource | null,
    keepalive: boolean,
  ): void => {
    const sender = this.#hooks.sendProgress ?? sendProgressBeacon;
    this.#trackProgressPromise(Promise.resolve(sender(itemId, progress, source, keepalive)));
  };

  #sendTrackedEpubProgress(
    itemId: string,
    progress: number,
    position: EpubReadingPosition,
    keepalive: boolean,
  ): void {
    const sender = this.#hooks.sendEpubProgress ?? sendEpubProgressBeacon;
    this.#trackProgressPromise(Promise.resolve(sender(itemId, progress, position, keepalive)));
  }

  async #waitForPendingProgress(): Promise<void> {
    await this.#hooks.onBeforeTriage?.();
    if (this.#pendingProgressBeacon) {
      await this.#pendingProgressBeacon;
    }
  }

  resetForNavigation(): void {
    this.#autoFinish.resetForNavigation();
  }

  abortLoad(): void {
    this.#readerFetch.abort();
  }

  destroy(): void {
    this.#readerFetch.destroy();
    this.#fetchFull.destroy();
    this.#autoFinish.destroy();
  }

  canAutoTrackScroll = (): boolean => {
    const audioId = this.meta.audioEntryId ?? this.data?.detail.id ?? null;
    return canAutoTrackReaderScroll({
      data: this.data,
      fetchingFull: this.fetchingFull,
      directVideoUrl: this.meta.directVideoUrl,
      pdfMode: this.pdfMode,
      isAudioPlaying: audioId ? player.isItemPlaying(audioId) : false,
      isVideoPlaying: this.videoPlaying,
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

  #triggerReaderAutoFinish(opts: {
    extraCanTrigger: () => boolean;
    commit: (itemId: string) => void;
  }): void {
    const itemId = this.data?.detail.id;
    const snapGen = this.#fetchGen;
    void this.#autoFinish.trigger({
      canTrigger: () =>
        !this.#readerFetch.destroyed &&
        Boolean(this.data) &&
        opts.extraCanTrigger() &&
        this.data?.triage_state !== 'finished' &&
        this.data?.triage_state !== 'dismissed',
      fromQueue: Boolean(this.data?.detail.in_want_to_read),
      commitFinish: () => {
        if (!this.data || !itemId) return null;
        opts.commit(itemId);
        return itemId;
      },
      requeueOnUndo: true,
      isStale: () => this.#fetchGen !== snapGen,
      isDestroyed: () => this.#readerFetch.destroyed,
      onBeforeUndo: () => this.#waitForPendingProgress(),
      onUndoApplied: (updated) => {
        if (this.data && this.data.detail.id === itemId) {
          this.data = markReaderPayloadUnfinished(this.data, updated);
        }
      },
    });
  }

  triggerScrollAutoFinish = (): void => {
    this.#triggerReaderAutoFinish({
      extraCanTrigger: () => !this.fetchingFull,
      commit: (itemId) => {
        if (!this.data) return;
        this.#readerProgress.force(itemId, 1, true);
        this.data = markReaderPayloadFinished(this.data);
      },
    });
  };

  triggerEpubAutoFinish = (finalPosition: EpubReadingPosition): void => {
    this.#triggerReaderAutoFinish({
      extraCanTrigger: () => Boolean(this.data?.epub_media_id) && !this.triageBusy,
      commit: (itemId) => {
        if (!this.data) return;
        this.#sendTrackedEpubProgress(itemId, 1, finalPosition, true);
        this.data = {
          ...markReaderPayloadFinished(this.data),
          epub_position: finalPosition,
        };
      },
    });
  };

  async loadReader(
    itemId: string,
    viewParam?: string | null,
    editionParam?: string | null,
  ): Promise<void> {
    this.#autoFinish.resetForReload();
    this.#readerProgress.reset(0);
    this.#editionParam = editionParam ?? null;
    this.#fetchFull.reset();
    this.#hooks.onBeforeLoad?.();
    await this.#readerFetch.run(
      (signal) =>
        endpoints.items.reader(
          itemId,
          { view: viewParam, edition: editionParam ?? undefined },
          signal,
        ),
      {
        onSuccess: async (payload, signal) => {
          this.data = payload;
          if (payload.feed) {
            feedPrefs.syncSingleFeed(payload.feed);
          }
          const needsOtherFeedPrefs = Boolean(
            !feedPrefs.loaded &&
            ((!payload.feed && payload.detail.feed_id) ||
              (payload.audio_source?.feed_id &&
                payload.audio_source.feed_id !== payload.feed?.id) ||
              (payload.video_source?.feed_id && payload.video_source.feed_id !== payload.feed?.id)),
          );
          if (needsOtherFeedPrefs) {
            void feedPrefs.load();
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
      await this.loadReader(this.data.detail.id, mode, this.#editionParam);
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
      this.#autoFinish.triggered && this.data.triage_state === 'finished';
    const requeueNonFeed = this.#autoFinish.triggeredFromQueue;
    if (shouldUndoAutoFinish) {
      this.#autoFinish.dismissToast();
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
          this.#autoFinish.resetForReload();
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
            this.#autoFinish.allowAutoFinish();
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
                .reader(itemId, { edition: this.#editionParam ?? undefined })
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
        toast.show(apiErrorMessage(err, 'Unable to update feed setting.'), {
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
        updatedFeed.show_in_inbox ? 'Showing this feed in Inbox' : 'Hid this feed from Inbox',
      );
    } catch (err) {
      if (!this.#readerFetch.destroyed && this.data?.feed?.id === feedId) {
        toast.show(apiErrorMessage(err, 'Unable to update feed setting.'), {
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
    const applyFavorite = (value: boolean) => {
      if (this.data && this.data.detail.id === itemId) {
        this.data = { ...this.data, detail: { ...this.data.detail, is_favorite: value } };
      }
    };
    await toggleItemStar(this.data.detail, {
      onOptimistic: applyFavorite,
      onRevert: applyFavorite,
    });
  };

  toggleQueue = async (): Promise<void> => {
    if (!this.data) return;
    const snapId = this.data.detail.id;
    const snapDetail = this.data.detail;
    const prev = this.data.detail.in_want_to_read;
    const next = !prev;
    this.data = { ...this.data, detail: { ...this.data.detail, in_want_to_read: next } };
    try {
      if (next) {
        await addItemToQueue(snapId, snapDetail);
        toast.show('Added to Queue');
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
      toast.show(apiErrorMessage(err, 'Unable to update queue.'), {
        isError: true,
      });
    }
  };

  handleFinishToggle = async (rankAfter = false): Promise<void> => {
    if (!this.data || this.triageBusy || this.fetchingFull) return;
    const targetItemId = this.data.detail.id;
    const wasFinished = this.meta.isFinished;
    if (wasFinished) {
      const confirmed = await this.#autoFinish.confirmUndoFinished();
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
    this.#autoFinish.dismissToast();
    try {
      await this.#waitForPendingProgress();
      if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
        return;
      }
      if (wasFinished) {
        const updated = await endpoints.items.unfinish(targetItemId, { requeue: true });
        void audioQueue.load(true);
        if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
          return;
        }
        this.#autoFinish.markExplicitlyUnfinished();
        this.data = markReaderPayloadUnfinished(this.data, updated);
        toast.show('Marked unfinished');
      } else {
        const isVideo = this.meta.isVideo;
        const res = await endpoints.items.finish(targetItemId, {});
        const groupIds = this.#collectGroupEntryIds(targetItemId);
        if (res.rank_entry_id) groupIds.add(res.rank_entry_id);
        player.stopIfMatches(groupIds);
        this.#pruneAudioQueueForGroup(targetItemId, groupIds);
        if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
          return;
        }
        this.#autoFinish.clearTriggered();
        const rankFocusId = res.rank_entry_id ?? targetItemId;
        this.data = {
          ...markReaderPayloadFinished(this.data, targetItemId),
          detail: mergeReaderDetail(this.data, res.item),
          rank_slug: res.rank_slug ?? this.data.rank_slug,
          rank_entry_id: res.rank_entry_id ?? this.data.rank_entry_id ?? targetItemId,
        };
        const msg = isVideo
          ? 'Marked watched & logged to Diary'
          : 'Marked finished & logged to Diary';
        toast.show(msg);
        if (rankAfter && res.rank_slug) {
          router.navigate(
            `/rank/${encodeURIComponent(res.rank_slug)}?focus=${encodeURIComponent(rankFocusId)}`,
          );
        }
      }
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to update finished state.'), {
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
    this.#autoFinish.dismissToast();
    try {
      await this.#waitForPendingProgress();
      if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
        return;
      }
      if (wasDismissed) {
        const updated = await endpoints.items.markNew(targetItemId);
        if (this.#readerFetch.destroyed || !this.data || this.data.detail.id !== targetItemId) {
          return;
        }
        this.#autoFinish.markExplicitlyUnfinished();
        this.data = {
          ...this.data,
          detail: mergeReaderDetail(this.data, updated),
          triage_state: 'new',
        };
        toast.show('Put back to Inbox');
      } else {
        this.#autoFinish.clearTriggered();
        const snapReturnTo = this.returnTo;
        const snapEdition = this.#editionParam;
        await endpoints.items.dismiss(targetItemId);
        const groupIds = this.#collectGroupEntryIds(targetItemId);
        player.stopIfMatches(groupIds);
        this.#pruneAudioQueueForGroup(targetItemId, groupIds);
        if (!this.#readerFetch.destroyed && this.data?.detail.id === targetItemId) {
          router.navigate(snapReturnTo);
        }
        toast.show('Dismissed', {
          onUndo: async () => {
            await endpoints.items.markNew(targetItemId);
            void audioQueue.load(true);
            const editionPart =
              snapEdition === 'exact' ? `&edition=${encodeURIComponent(snapEdition)}` : '';
            router.navigate(
              `/reader/${encodeURIComponent(targetItemId)}?return_to=${encodeURIComponent(snapReturnTo)}${editionPart}`,
            );
          },
        });
      }
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to update item.'), {
        isError: true,
      });
    } finally {
      this.triageBusy = false;
    }
  };

  #collectGroupEntryIds(primaryId: string): Set<string> {
    const ids = new Set<string>([primaryId]);
    if (this.meta.audioEntryId) ids.add(this.meta.audioEntryId);
    if (this.meta.videoEntryId) ids.add(this.meta.videoEntryId);
    for (const src of this.meta.linkedSources) {
      if (src.entry_id) ids.add(src.entry_id);
    }
    return ids;
  }

  #pruneAudioQueueForGroup(primaryId: string, precomputedIds?: Set<string>): void {
    const ids = precomputedIds ?? this.#collectGroupEntryIds(primaryId);
    for (const id of ids) {
      audioQueue.pruneLocal(id);
    }
    if (
      this.meta.hasLinkedSources ||
      Boolean(this.data?.detail.linked_count) ||
      Boolean(this.data?.detail.has_linked_audio) ||
      Boolean(this.data?.rebroadcast)
    ) {
      void audioQueue.load(true);
    }
  }

  handlePlayNextInQueue = async (): Promise<void> => {
    if (!this.data || this.audioQueueBusy) return;
    const targetId = this.meta.audioEntryId ?? this.data.detail.id;
    this.audioQueueBusy = true;
    try {
      await audioQueue.add(targetId, 'next', player.track?.itemId ?? null);
    } finally {
      this.audioQueueBusy = false;
    }
  };

  handleToggleAudioQueue = async (): Promise<void> => {
    if (!this.data || this.audioQueueBusy) return;
    const targetId = this.meta.audioEntryId ?? this.data.detail.id;
    const isQueued =
      audioQueue.has(targetId) ||
      (!audioQueue.loaded && Boolean(this.data.audio_source?.in_audio_queue));
    this.audioQueueBusy = true;
    try {
      if (isQueued) {
        await audioQueue.remove(targetId);
      } else {
        await audioQueue.add(targetId, 'end', player.track?.itemId ?? null);
      }
    } finally {
      this.audioQueueBusy = false;
    }
  };

  async #reloadOrInvalidate(itemId: string, reloadTargetId = itemId): Promise<boolean> {
    void refresh.syncUnread();
    if (!this.#readerFetch.destroyed && this.data?.detail.id === itemId) {
      await this.loadReader(reloadTargetId, this.pdfMode, this.#editionParam);
      return true;
    }
    refresh.invalidateData();
    return false;
  }

  async #runLinkUndo(
    expectedItemId: string,
    opts: {
      reloadTargetId?: string;
      run: (markMutated: () => void) => Promise<void>;
      successMsg: string;
      errorFallback: string;
    },
  ): Promise<void> {
    if (this.linkBusy) return;
    this.linkBusy = true;
    let mutated = false;
    const markMutated = () => {
      mutated = true;
    };
    try {
      await opts.run(markMutated);
      toast.show(opts.successMsg);
    } catch (err) {
      toast.show(apiErrorMessage(err, opts.errorFallback), {
        isError: true,
      });
    } finally {
      this.linkBusy = false;
      if (mutated) {
        await this.#reloadOrInvalidate(expectedItemId, opts.reloadTargetId ?? expectedItemId);
      }
    }
  }

  linkCounterpart = async (
    targetEntryId: string,
    candidateTitle?: string,
  ): Promise<{ ok: true } | { ok: false; error: string }> => {
    if (!this.data || this.linkBusy) {
      return { ok: false, error: 'A link update is already in progress.' };
    }
    const currentId = this.data.detail.id;
    const prevGroupIds = new Set<string>([
      currentId,
      ...this.data.linked_sources.map((s) => s.entry_id),
    ]);
    this.linkBusy = true;
    try {
      const res = await endpoints.simulcast.linkEntries(currentId, targetEntryId);
      const newlyAddedIds = res.linked_sources
        .map((s) => s.entry_id)
        .filter((id) => !prevGroupIds.has(id));
      const undoIds = newlyAddedIds.length > 0 ? newlyAddedIds : [targetEntryId];
      if (!(await this.#reloadOrInvalidate(currentId))) {
        return { ok: true };
      }
      const label = candidateTitle?.trim();
      const shortLabel = label && label.length > 48 ? `${label.slice(0, 47).trimEnd()}…` : label;
      toast.show(shortLabel ? `Linked with “${shortLabel}”` : 'Linked counterpart', {
        onUndo: () =>
          this.#runLinkUndo(currentId, {
            run: async (markMutated) => {
              for (const prevId of prevGroupIds) {
                for (const addedId of undoIds) {
                  await endpoints.simulcast.unlinkEntryPair(prevId, addedId);
                  markMutated();
                }
              }
            },
            successMsg: 'Unlinked counterpart',
            errorFallback: 'Unable to undo link.',
          }),
      });
      return { ok: true };
    } catch (err) {
      const error = apiErrorMessage(err, 'Unable to link counterpart.');
      return { ok: false, error };
    } finally {
      this.linkBusy = false;
    }
  };

  unlinkSource = async (targetEntryId: string, sourceLabel?: string): Promise<void> => {
    if (!this.data || this.linkBusy) return;
    const currentId = this.data.detail.id;
    this.linkBusy = true;
    try {
      await endpoints.simulcast.unlinkEntryPair(currentId, targetEntryId);
      if (!(await this.#reloadOrInvalidate(currentId))) {
        return;
      }
      const label = sourceLabel?.trim();
      toast.show(label ? `Unlinked ${label}` : 'Unlinked source', {
        onUndo: () =>
          this.#runLinkUndo(currentId, {
            run: async (markMutated) => {
              await endpoints.simulcast.linkEntries(currentId, targetEntryId);
              markMutated();
            },
            successMsg: 'Restored link',
            errorFallback: 'Unable to restore link.',
          }),
      });
    } catch (err) {
      if (!this.#readerFetch.destroyed) {
        toast.show(apiErrorMessage(err, 'Unable to unlink source.'), {
          isError: true,
        });
      }
    } finally {
      this.linkBusy = false;
    }
  };

  splitCurrentEntry = async (): Promise<void> => {
    if (!this.data || this.linkBusy) return;
    const currentId = this.data.detail.id;
    const prevSiblingIds = this.data.linked_sources
      .filter((s) => !s.is_current)
      .map((s) => s.entry_id);
    this.linkBusy = true;
    try {
      await endpoints.simulcast.splitEntry(currentId);
      if (!(await this.#reloadOrInvalidate(currentId))) {
        return;
      }
      toast.show(
        'Split entry from linked sources',
        prevSiblingIds.length > 0
          ? {
              onUndo: () =>
                this.#runLinkUndo(currentId, {
                  run: async (markMutated) => {
                    for (const siblingId of prevSiblingIds) {
                      await endpoints.simulcast.linkEntries(currentId, siblingId);
                      markMutated();
                    }
                  },
                  successMsg: 'Restored linked sources',
                  errorFallback: 'Unable to restore linked sources.',
                }),
            }
          : {},
      );
    } catch (err) {
      if (!this.#readerFetch.destroyed) {
        toast.show(apiErrorMessage(err, 'Unable to split entry.'), {
          isError: true,
        });
      }
    } finally {
      this.linkBusy = false;
    }
  };

  linkRebroadcast = async (
    targetEntryId: string,
    candidateTitle?: string,
    hasUpdates = false,
  ): Promise<{ ok: true } | { ok: false; error: string }> => {
    if (!this.data || this.linkBusy) {
      return { ok: false, error: 'A link update is already in progress.' };
    }
    const currentId = this.data.detail.id;
    const requestedId = this.data.rebroadcast?.requested_entry_id ?? currentId;
    const prevEditionIds = new Set<string>([
      currentId,
      ...(this.data.rebroadcast?.editions.map((e) => e.entry_id) ?? []),
    ]);
    this.linkBusy = true;
    try {
      const res = await endpoints.rebroadcast.linkEntries(currentId, targetEntryId, hasUpdates);
      void audioQueue.load(true);
      const addedEditions = (res.rebroadcast?.editions ?? []).filter(
        (e) => !prevEditionIds.has(e.entry_id),
      );
      const undoIds =
        addedEditions.length > 0 ? addedEditions.map((e) => e.entry_id) : [targetEntryId];
      if (!(await this.#reloadOrInvalidate(currentId, requestedId))) {
        return { ok: true };
      }
      const activeAfterReloadId = this.data?.detail.id ?? requestedId;
      const label = candidateTitle?.trim();
      const shortLabel = label && label.length > 48 ? `${label.slice(0, 47).trimEnd()}…` : label;
      toast.show(shortLabel ? `Linked rebroadcast “${shortLabel}”` : 'Linked rebroadcast edition', {
        onUndo: () =>
          this.#runLinkUndo(activeAfterReloadId, {
            reloadTargetId: requestedId,
            run: async (markMutated) => {
              for (const addedId of undoIds) {
                await endpoints.rebroadcast.unlinkPair(currentId, addedId);
                markMutated();
              }
              if (addedEditions.length > 1) {
                for (let idx = 1; idx < addedEditions.length; idx += 1) {
                  const prevEd = addedEditions[idx - 1];
                  const nextEd = addedEditions[idx];
                  if (prevEd && nextEd) {
                    await endpoints.rebroadcast.linkEntries(
                      prevEd.entry_id,
                      nextEd.entry_id,
                      Boolean(nextEd.has_updates),
                    );
                  }
                }
              }
              void audioQueue.load(true);
            },
            successMsg: 'Unlinked rebroadcast',
            errorFallback: 'Unable to undo rebroadcast link.',
          }),
      });
      return { ok: true };
    } catch (err) {
      const error = apiErrorMessage(err, 'Unable to link rebroadcast edition.');
      return { ok: false, error };
    } finally {
      this.linkBusy = false;
    }
  };

  unlinkRebroadcastEntry = async (entryId?: string): Promise<void> => {
    if (!this.data || this.linkBusy) return;
    const currentId = this.data.detail.id;
    const targetId = entryId ?? currentId;
    const requestedId = this.data.rebroadcast?.requested_entry_id ?? currentId;
    const editions = this.data.rebroadcast?.editions ?? [];
    const targetIdx = editions.findIndex((e) => e.entry_id === targetId);
    const restorePairs: Array<{ peerId: string; hasUpdates: boolean }> = [];
    const targetEd = targetIdx >= 0 ? editions[targetIdx] : undefined;
    const prevEd = targetIdx > 0 ? editions[targetIdx - 1] : undefined;
    const nextEd = targetIdx >= 0 ? editions[targetIdx + 1] : undefined;
    if (prevEd && targetEd) {
      restorePairs.push({
        peerId: prevEd.entry_id,
        hasUpdates: Boolean(targetEd.has_updates),
      });
    }
    if (nextEd) {
      restorePairs.push({
        peerId: nextEd.entry_id,
        hasUpdates: Boolean(nextEd.has_updates),
      });
    }
    this.linkBusy = true;
    try {
      await endpoints.rebroadcast.unlinkEntry(targetId);
      void audioQueue.load(true);
      if (!(await this.#reloadOrInvalidate(currentId, requestedId))) {
        return;
      }
      const activeAfterReloadId = this.data?.detail.id ?? requestedId;
      toast.show(
        'Marked as not a rebroadcast',
        restorePairs.length > 0
          ? {
              onUndo: () =>
                this.#runLinkUndo(activeAfterReloadId, {
                  reloadTargetId: requestedId,
                  run: async (markMutated) => {
                    for (const pair of restorePairs) {
                      await endpoints.rebroadcast.linkEntries(
                        targetId,
                        pair.peerId,
                        pair.hasUpdates,
                      );
                      markMutated();
                    }
                    void audioQueue.load(true);
                  },
                  successMsg: 'Restored rebroadcast link',
                  errorFallback: 'Unable to restore rebroadcast link.',
                }),
            }
          : {},
      );
    } catch (err) {
      if (!this.#readerFetch.destroyed) {
        toast.show(apiErrorMessage(err, 'Unable to unlink rebroadcast.'), {
          isError: true,
        });
      }
    } finally {
      this.linkBusy = false;
    }
  };

  dismissStandaloneRebroadcastCue = async (): Promise<void> => {
    if (!this.data || this.linkBusy) return;
    const currentId = this.data.detail.id;
    this.linkBusy = true;
    try {
      await endpoints.rebroadcast.dismissCue(currentId);
      void refresh.syncUnread();
      if (!this.#readerFetch.destroyed && this.data?.detail.id === currentId) {
        this.data = {
          ...this.data,
          standalone_rebroadcast: null,
          detail: {
            ...this.data.detail,
            is_rebroadcast: false,
            is_updated_rebroadcast: false,
          },
        };
      } else {
        refresh.invalidateData();
      }
      toast.show('Dismissed rebroadcast label');
    } catch (err) {
      if (!this.#readerFetch.destroyed) {
        toast.show(apiErrorMessage(err, 'Unable to dismiss rebroadcast label.'), {
          isError: true,
        });
      }
    } finally {
      this.linkBusy = false;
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

  castCurrentVideo = (startSeconds?: number): void => {
    if (!this.data) return;
    if (typeof startSeconds === 'number' && Number.isFinite(startSeconds) && startSeconds >= 0) {
      const videoId = this.meta.youtubeVideoId;
      if (!videoId || !smartTube.activeDevice) return;
      void smartTube.playVideo({
        videoId,
        itemId: this.meta.videoEntryId ?? this.data.detail.id,
        title: this.data.title_plain,
        channel: this.meta.videoChannelName,
        startSeconds,
        explicitStart: true,
        duration:
          this.data.video_source?.duration ??
          (this.meta.isVideo ? this.data.detail.duration : null),
      });
      return;
    }
    smartTube.tryPlayUrl(buildSmartTubeVideoTarget(this.data, this.meta.videoChannelName));
  };

  handleAudioAutoFinished = (finishedId: string): void => {
    if (!this.data) return;
    const matchesCurrentGroup =
      this.data.detail.id === finishedId ||
      this.meta.audioEntryId === finishedId ||
      this.data.linked_sources.some((s) => s.entry_id === finishedId);
    if (matchesCurrentGroup) {
      this.data = markReaderPayloadFinished(this.data, this.data.detail.id);
      return;
    }
    if (this.data.rebroadcast?.editions.some((ed) => ed.entry_id === finishedId)) {
      this.data = markReaderRebroadcastEditionConsumed(this.data, finishedId);
    }
  };

  handlePodcastVideoFinished = (opts: {
    skippedOutroSecs?: number;
    onUndoSuccess: () => void;
  }): void => {
    if (!this.data) return;
    const currentId = this.data.detail.id;
    const videoItemId = this.meta.videoEntryId ?? currentId;
    const wasQueued = audioQueue.has(videoItemId);
    const snapGen = this.#fetchGen;
    this.#pruneAudioQueueForGroup(currentId);
    this.data = markReaderPayloadFinished(this.data);
    if (opts.skippedOutroSecs) {
      showOutroSkippedToast({
        skipEndingSecs: opts.skippedOutroSecs,
        onUndo: async () => {
          await undoAutoFinishedPodcastEpisode({
            itemId: videoItemId,
            wasQueued,
            onUnfinished: (updated) => {
              if (
                !this.#readerFetch.destroyed &&
                this.#fetchGen === snapGen &&
                this.data &&
                this.data.detail.id === currentId
              ) {
                opts.onUndoSuccess();
                if (videoItemId === currentId) {
                  this.data = markReaderPayloadUnfinished(this.data, updated);
                } else {
                  this.data = {
                    ...this.data,
                    triage_state: 'new',
                    is_consumed: false,
                    group_progress: 0,
                    detail: {
                      ...this.data.detail,
                      is_finished: false,
                      read_progress: 0,
                    },
                  };
                }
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
