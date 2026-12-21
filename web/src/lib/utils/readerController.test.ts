import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { Feed, ItemDetail, ItemReaderPayload } from '../api/types';
import { router } from '../router.svelte';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { feedPrefs } from '../stores/feedPrefs.svelte';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import { ReaderController } from './readerController.svelte';

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-1',
    feed_type: 'rss',
    title: 'Editorial Essays',
    url: 'https://editorial.example/rss.xml',
    site_url: 'https://editorial.example',
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    unread_count: 0,
    consumed_count: 0,
    entry_count: 0,
    latest_entry_at: null,
    created_at: '2026-01-01T00:00:00Z',
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
    volume_boost: null,
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: null,
    ...overrides,
  };
}

function makeDetail(overrides: Partial<ItemDetail> = {}): ItemDetail {
  return {
    id: 'item-1',
    entry_kind: 'article',
    feed_id: 'feed-1',
    feed_url: 'https://editorial.example/rss.xml',
    feed_site_url: 'https://editorial.example',
    feed_title: 'Editorial Essays',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    title: 'On Clean Architecture',
    url: 'https://editorial.example/clean-arch',
    author: 'Ada Lovelace',
    published_at: '2026-10-01T00:00:00Z',
    created_at: '2026-10-01T00:00:00Z',
    summary: 'Summary',
    content_html: '<p>Teaser</p>',
    thumbnail_url: null,
    audio_url: null,
    video_url: null,
    content_type: 'article',
    status: 'unread',
    inbox_state: 'unread',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    tag_names: [],
    discussions: [],
    tags: [],
    media: [],
    metadata: null,
    ...overrides,
  };
}

function makePayload(overrides: Partial<ItemReaderPayload> = {}): ItemReaderPayload {
  return {
    detail: makeDetail(),
    feed: makeFeed(),
    feed_title_plain: 'Editorial Essays',
    title_html: 'On Clean Architecture',
    title_plain: 'On Clean Architecture',
    favicon_candidates: [],
    summary_html: null,
    content_html: '<p>Teaser</p>',
    reading_minutes: 3,
    triage_state: 'new',
    is_consumed: false,
    can_rank: true,
    rank_slug: 'articles',
    entry_release_year: null,
    entry_arxiv_id: null,
    pdf_media_id: null,
    video_media_id: null,
    audio_media_id: null,
    video_url: null,
    metadata: null,
    fetch_error: null,
    chapters: [],
    pdf_mode: null,
    pdf_unextracted: false,
    discussions: [],
    ...overrides,
  };
}

describe('ReaderController', () => {
  beforeEach(() => {
    feedPrefs.reset();
    toast.items = [];
  });

  afterEach(() => {
    feedPrefs.reset();
    toast.items = [];
    vi.restoreAllMocks();
  });

  it('loads reader payload, syncs feed prefs, resets video state, and triggers lifecycle hooks', async () => {
    const payload = makePayload({
      pdf_media_id: 'pdf-1',
      pdf_mode: 'split',
    });
    vi.spyOn(endpoints.items, 'reader').mockResolvedValueOnce(payload);
    const setTitleSpy = vi.spyOn(router, 'setTitle').mockImplementation(() => {});
    const onBeforeLoad = vi.fn();
    const onAfterLoad = vi.fn();

    const ctrl = new ReaderController({
      onBeforeLoad,
      onAfterLoad,
      afterUpdate: async () => {},
    });
    ctrl.videoCurrentTime = 42;
    ctrl.videoPlaying = true;

    await ctrl.loadReader('item-1', 'split');

    expect(onBeforeLoad).toHaveBeenCalledTimes(1);
    expect(onAfterLoad).toHaveBeenCalledTimes(1);
    expect(ctrl.loading).toBe(false);
    expect(ctrl.errorMsg).toBeNull();
    expect(ctrl.data?.detail.id).toBe('item-1');
    expect(ctrl.pdfMode).toBe('split');
    expect(ctrl.pdfIframeLoaded).toBe(true);
    expect(ctrl.videoCurrentTime).toBe(-1);
    expect(ctrl.videoPlaying).toBe(false);
    expect(ctrl.videoResetKey).toBe(1);
    expect(setTitleSpy).toHaveBeenCalledWith('On Clean Architecture');
    expect(feedPrefs.get('feed-1')?.title).toBe('Editorial Essays');
  });

  it('switches PDF mode locally when extracted and reloads when switching away from unextracted PDF', async () => {
    const replaceSearchSpy = vi.spyOn(router, 'replaceSearch').mockImplementation(() => {});
    const readerSpy = vi.spyOn(endpoints.items, 'reader');

    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    ctrl.data = makePayload({ pdf_media_id: 'pdf-1', pdf_mode: 'extracted', pdf_unextracted: false });
    ctrl.pdfMode = 'extracted';
    ctrl.pdfIframeLoaded = false;

    await ctrl.switchPdfMode('split');
    expect(ctrl.pdfMode).toBe('split');
    expect(ctrl.pdfIframeLoaded).toBe(true);
    expect(readerSpy).not.toHaveBeenCalled();
    expect(replaceSearchSpy).toHaveBeenCalledTimes(1);

    // Unextracted PDF triggers reload when switching to extracted/split
    const extractedPayload = makePayload({
      pdf_media_id: 'pdf-1',
      pdf_mode: 'extracted',
      pdf_unextracted: false,
    });
    readerSpy.mockResolvedValueOnce(extractedPayload);
    ctrl.data = makePayload({ pdf_media_id: 'pdf-1', pdf_mode: 'pdf', pdf_unextracted: true });
    ctrl.pdfMode = 'pdf';

    await ctrl.switchPdfMode('extracted');
    expect(readerSpy).toHaveBeenCalledWith('item-1', { view: 'extracted' }, expect.any(AbortSignal));
    expect(ctrl.pdfMode).toBe('extracted');
  });

  it('auto-finishes on scroll, suppresses re-auto-finish after undo, and guards stale undo after full fetch', async () => {
    let resolveBeacon: (() => void) | null = null;
    const sendProgress = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          resolveBeacon = resolve;
        }),
    );
    const scrollToTop = vi.fn();
    const onClearShortDwell = vi.fn();
    const onResetReadPct = vi.fn();
    const onScheduleShortDwell = vi.fn();

    const ctrl = new ReaderController({
      sendProgress,
      scrollToTop,
      onClearShortDwell,
      onResetReadPct,
      onRecomputeReadPct: () => 500,
      onScheduleShortDwell,
      afterUpdate: async () => {},
    });
    ctrl.data = makePayload({ detail: makeDetail({ in_want_to_read: true }) });

    // Trigger scroll auto-finish
    ctrl.triggerScrollAutoFinish();
    expect(ctrl.data.triage_state).toBe('finished');
    expect(ctrl.autoFinishTriggered).toBe(true);
    expect(sendProgress).toHaveBeenCalledWith('item-1', 1, 'reader', true);

    const fetchFullSpy = vi
      .spyOn(endpoints.items, 'fetchFullContent')
      .mockResolvedValueOnce(
        makePayload({
          content_html: '<p>Full long article</p>',
          triage_state: 'new',
          is_consumed: false,
        }),
      );
    vi.spyOn(router, 'setTitle').mockImplementation(() => {});

    // Full article fetch must await in-flight progress beacon before posting
    const fetchPromise = ctrl.handleFetchFullArticle();
    expect(fetchFullSpy).not.toHaveBeenCalled();
    resolveBeacon!();
    await fetchPromise;

    expect(fetchFullSpy).toHaveBeenCalledWith(
      'item-1',
      { undo_auto_finish: true, requeue_non_feed: true },
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(ctrl.data.triage_state).toBe('new');
    expect(ctrl.autoFinishTriggered).toBe(false);
    expect(ctrl.suppressAutoFinish).toBe(false);
    expect(scrollToTop).toHaveBeenCalledTimes(1);
    expect(onClearShortDwell).toHaveBeenCalledTimes(1);
    expect(onResetReadPct).toHaveBeenCalledTimes(1);
    expect(onScheduleShortDwell).toHaveBeenCalledTimes(1);

    // Trigger again and explicitly undo via toast callback
    const unfinishSpy = vi
      .spyOn(endpoints.items, 'unfinish')
      .mockResolvedValueOnce(makeDetail({ is_finished: false }));
    let capturedUndo: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) capturedUndo = opts.onUndo;
      return 99;
    });

    ctrl.triggerScrollAutoFinish();
    expect(capturedUndo).toBeDefined();
    await capturedUndo!();

    expect(unfinishSpy).toHaveBeenCalledWith('item-1', { requeue: true });
    expect(ctrl.data.triage_state).toBe('new');
    expect(ctrl.suppressAutoFinish).toBe(true);

    // Suppressed auto-finish does not fire again
    ctrl.triggerScrollAutoFinish();
    expect(ctrl.data.triage_state).toBe('new');
  });

  it('refreshes fetch_error metadata silently when full-article fetch fails on empty article', async () => {
    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    ctrl.data = makePayload({ content_html: null, summary_html: null });

    vi.spyOn(endpoints.items, 'fetchFullContent').mockRejectedValueOnce(
      new ApiError({ status: 502, message: 'Upstream blocked' }),
    );
    vi.spyOn(endpoints.items, 'reader').mockResolvedValueOnce(
      makePayload({
        content_html: null,
        summary_html: null,
        fetch_error: { kind: 'bot_challenge', message: 'Cloudflare challenge', provider: 'Cloudflare' },
        metadata: { description: 'Updated meta' },
      }),
    );
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

    await ctrl.handleFetchFullArticle();
    await Promise.resolve();
    await Promise.resolve();

    expect(toastSpy).toHaveBeenCalledWith('Upstream blocked', { isError: true });
    expect(ctrl.data.fetch_error?.kind).toBe('bot_challenge');
    expect(ctrl.data.metadata).toEqual({ description: 'Updated meta' });
  });

  it('toggles star and queue optimistically and rolls back on failure', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload();
    const toastSpy = vi.spyOn(toast, 'show').mockReturnValue(1);

    vi.spyOn(endpoints.items, 'update').mockRejectedValueOnce(
      new ApiError({ status: 500, message: 'Star failed' }),
    );
    await ctrl.toggleStar();
    expect(ctrl.data.detail.is_favorite).toBe(false);
    expect(toastSpy).toHaveBeenCalledWith('Star failed', { isError: true });

    vi.spyOn(endpoints.catalog, 'addListEntry').mockResolvedValueOnce({} as never);
    await ctrl.toggleQueue();
    expect(ctrl.data.detail.in_want_to_read).toBe(true);
    expect(toastSpy).toHaveBeenCalledWith('Added to Queue');
  });

  it('handles finish + rank navigation, confirmed unfinish, and dismiss + undo', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload();
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation(() => {});
    const pruneSpy = vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const loadQueueSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(toast, 'show').mockReturnValue(1);

    vi.spyOn(endpoints.items, 'finish').mockResolvedValueOnce({
      item: makeDetail({ is_finished: true }),
      rank_slug: 'articles',
    } as never);

    await ctrl.handleFinishToggle(true);
    expect(ctrl.data.triage_state).toBe('finished');
    expect(pruneSpy).toHaveBeenCalledWith('item-1');
    expect(navSpy).toHaveBeenCalledWith('/rank/articles?focus=item-1');

    // Declining confirmation leaves finished untouched
    vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(false);
    const unfinishSpy = vi.spyOn(endpoints.items, 'unfinish');
    await ctrl.handleFinishToggle(false);
    expect(unfinishSpy).not.toHaveBeenCalled();

    // Confirming unfinish marks unfinished and suppresses auto-finish
    vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);
    unfinishSpy.mockResolvedValueOnce(makeDetail({ is_finished: false }));
    await ctrl.handleFinishToggle(false);
    expect(ctrl.data.triage_state).toBe('new');
    expect(ctrl.suppressAutoFinish).toBe(true);
    expect(loadQueueSpy).toHaveBeenCalledWith(true);

    // Dismiss navigates away and exposes undo
    vi.spyOn(endpoints.items, 'dismiss').mockResolvedValueOnce(makeDetail());
    await ctrl.toggleDismiss();
    expect(navSpy).toHaveBeenCalledWith('/');
  });

  it('updates feed preferences and syncs refresh/unread stores', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload();
    const pollSpy = vi.spyOn(refresh, 'startPolling').mockImplementation(() => {});
    const unreadSpy = vi.spyOn(refresh, 'syncUnread').mockResolvedValue(null);
    vi.spyOn(toast, 'show').mockReturnValue(1);

    vi.spyOn(endpoints.feeds, 'update')
      .mockResolvedValueOnce(makeFeed({ fetch_full_content: true }))
      .mockResolvedValueOnce(makeFeed({ fetch_full_content: true, show_in_inbox: false }));

    await ctrl.toggleFeedAutoFetch();
    expect(ctrl.data.feed?.fetch_full_content).toBe(true);
    expect(pollSpy).toHaveBeenCalledTimes(1);

    await ctrl.toggleFeedShowInInbox();
    expect(ctrl.data.feed?.show_in_inbox).toBe(false);
    expect(unreadSpy).toHaveBeenCalledTimes(1);
  });

  it('marks matching item finished on audio auto-finish and supports video podcast outro undo', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload();

    ctrl.handleAudioAutoFinished('other-item');
    expect(ctrl.data.triage_state).toBe('new');

    ctrl.handleAudioAutoFinished('item-1');
    expect(ctrl.data.triage_state).toBe('finished');

    // Reset and test video podcast outro finish + undo
    ctrl.data = makePayload({ triage_state: 'new', is_consumed: false });
    vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    let undoFn: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) undoFn = opts.onUndo;
      return 1;
    });
    vi.spyOn(endpoints.items, 'unfinish').mockResolvedValueOnce(makeDetail({ is_finished: false }));
    const onUndoSuccess = vi.fn();

    ctrl.handlePodcastVideoFinished({ skippedOutroSecs: 30, onUndoSuccess });
    expect(ctrl.data.triage_state).toBe('finished');
    expect(undoFn).toBeDefined();

    await undoFn!();
    expect(onUndoSuccess).toHaveBeenCalledTimes(1);
    expect(ctrl.data.triage_state).toBe('new');
  });

  it('reports monotonic scroll progress and gates flushProgress on short pages, threshold, and PDF mode', () => {
    const sendProgress = vi.fn();
    let snap = { maxScroll: 1000, frac: 0.25, pct: 25, isShortPage: false };
    const ctrl = new ReaderController({
      sendProgress,
      getScrollSnapshot: () => snap,
    });
    ctrl.data = makePayload();

    ctrl.handleScrollFraction(0.1);
    expect(sendProgress).toHaveBeenCalledWith('item-1', 0.1, 'reader', false);

    // Backwards scroll never posts
    ctrl.handleScrollFraction(0.05);
    expect(sendProgress).toHaveBeenCalledTimes(1);

    // Flushing with keepalive posts current scroll progress
    ctrl.flushProgress(true);
    expect(sendProgress).toHaveBeenLastCalledWith('item-1', 0.25, 'reader', true);

    // Short pages, sub-threshold fractions, and PDF-only mode do not flush
    snap = { maxScroll: 0, frac: 1, pct: 100, isShortPage: true };
    ctrl.flushProgress(true);
    expect(sendProgress).toHaveBeenCalledTimes(2);

    snap = { maxScroll: 1000, frac: 0.005, pct: 1, isShortPage: false };
    ctrl.flushProgress(true);
    expect(sendProgress).toHaveBeenCalledTimes(2);

    snap = { maxScroll: 1000, frac: 0.6, pct: 60, isShortPage: false };
    ctrl.pdfMode = 'pdf';
    ctrl.flushProgress(true);
    expect(sendProgress).toHaveBeenCalledTimes(2);
  });

  it('ignores stale scroll auto-finish undo callbacks after a full-article fetch increments fetchGen', async () => {
    const sendProgress = vi.fn();
    const ctrl = new ReaderController({
      sendProgress,
      scrollToTop: vi.fn(),
      onRecomputeReadPct: () => 500,
      afterUpdate: async () => {},
    });
    ctrl.data = makePayload();

    let staleUndo: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) staleUndo = opts.onUndo;
      return 7;
    });
    vi.spyOn(router, 'setTitle').mockImplementation(() => {});

    ctrl.triggerScrollAutoFinish();
    expect(staleUndo).toBeDefined();

    vi.spyOn(endpoints.items, 'fetchFullContent').mockResolvedValueOnce(
      makePayload({ content_html: '<p>Full text</p>', triage_state: 'new' }),
    );
    await ctrl.handleFetchFullArticle();

    // Invoking the stale undo callback from before fetchGen incremented must not suppress auto-finish
    vi.spyOn(endpoints.items, 'unfinish').mockResolvedValueOnce(makeDetail({ is_finished: false }));
    await staleUndo!();
    expect(ctrl.suppressAutoFinish).toBe(false);
  });

  it('handles audio queue add/remove, tag updates, and restoring dismissed items', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload({ triage_state: 'dismissed' });
    const addSpy = vi.spyOn(audioQueue, 'add').mockResolvedValue(true);
    const removeSpy = vi.spyOn(audioQueue, 'remove').mockResolvedValue(true);
    const hasSpy = vi.spyOn(audioQueue, 'has').mockReturnValue(false);
    vi.spyOn(toast, 'show').mockReturnValue(1);

    await ctrl.handlePlayNextInQueue();
    expect(addSpy).toHaveBeenCalledWith('item-1', 'next', null);

    await ctrl.handleToggleAudioQueue();
    expect(addSpy).toHaveBeenCalledWith('item-1', 'end', null);

    hasSpy.mockReturnValue(true);
    await ctrl.handleToggleAudioQueue();
    expect(removeSpy).toHaveBeenCalledWith('item-1');

    const nextTag = {
      id: 't1',
      name: 'systems',
      color: null,
      created_at: '2026-01-01T00:00:00Z',
      unread_count: 0,
    };
    ctrl.updateTags([nextTag]);
    expect(ctrl.data.detail.tags).toEqual([nextTag]);

    vi.spyOn(endpoints.items, 'markNew').mockResolvedValueOnce(makeDetail());
    await ctrl.toggleDismiss();
    expect(ctrl.data.triage_state).toBe('new');
    expect(ctrl.suppressAutoFinish).toBe(true);
  });
});
