import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { Feed, ItemDetail, ItemReaderPayload } from '../api/types';
import { router } from '../router.svelte';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { feedPrefs } from '../stores/feedPrefs.svelte';
import { player } from '../stores/player.svelte';
import { refresh } from '../stores/refresh.svelte';
import { smartTube } from '../cast/smarttube.svelte';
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
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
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
    linked_sources: [],
    audio_source: null,
    video_source: null,
    group_progress: 0,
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
    expect(feedPrefs.get('feed-1')).toEqual({
      custom_playback_speed: null,
      skip_intro_secs: 0,
      skip_ending_secs: 0,
      volume_boost: null,
    });
  });

  it('switches PDF mode locally when extracted and reloads when switching away from unextracted PDF', async () => {
    const replaceSearchSpy = vi.spyOn(router, 'replaceSearch').mockImplementation(() => {});
    const readerSpy = vi.spyOn(endpoints.items, 'reader');

    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    ctrl.data = makePayload({
      pdf_media_id: 'pdf-1',
      pdf_mode: 'extracted',
      pdf_unextracted: false,
    });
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
    expect(readerSpy).toHaveBeenCalledWith(
      'item-1',
      { view: 'extracted' },
      expect.any(AbortSignal),
    );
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

    const fetchFullSpy = vi.spyOn(endpoints.items, 'fetchFullContent').mockResolvedValueOnce(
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
    const undoPromise = Promise.resolve(capturedUndo!());
    resolveBeacon!();
    await undoPromise;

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
        fetch_error: {
          kind: 'bot_challenge',
          message: 'Cloudflare challenge',
          provider: 'Cloudflare',
        },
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

    // Invoking the stale undo callback from before fetchGen incremented must neither call unfinish nor suppress auto-finish
    const unfinishSpy = vi
      .spyOn(endpoints.items, 'unfinish')
      .mockResolvedValueOnce(makeDetail({ is_finished: false }));
    await staleUndo!();
    expect(unfinishSpy).not.toHaveBeenCalled();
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

  it('targets linked audio_source entry for Up Next queue and auto-finish notifications', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload({
      detail: makeDetail({
        id: 'yt-1',
        entry_kind: 'video',
        content_type: 'video',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
      audio_source: {
        entry_id: 'pod-1',
        feed_id: 'pod-feed',
        feed_title: 'Podcast Feed',
        audio_url: 'https://cdn.example/ep1.mp3',
        audio_media_id: null,
        artwork_url: null,
        duration: 1800,
        read_progress: 0.25,
        in_audio_queue: false,
      },
      group_progress: 0.25,
    });

    const addSpy = vi.spyOn(audioQueue, 'add').mockResolvedValue(true);
    const removeSpy = vi.spyOn(audioQueue, 'remove').mockResolvedValue(true);
    const hasSpy = vi.spyOn(audioQueue, 'has').mockReturnValue(false);

    await ctrl.handlePlayNextInQueue();
    expect(addSpy).toHaveBeenCalledWith('pod-1', 'next', null);

    await ctrl.handleToggleAudioQueue();
    expect(addSpy).toHaveBeenCalledWith('pod-1', 'end', null);

    hasSpy.mockReturnValue(true);
    await ctrl.handleToggleAudioQueue();
    expect(removeSpy).toHaveBeenCalledWith('pod-1');

    // Audio auto-finish for linked podcast entry marks the currently open YouTube reader finished
    ctrl.data = {
      ...ctrl.data,
      detail: { ...ctrl.data.detail, in_want_to_read: true, read_progress: 0.25 },
      linked_sources: [
        {
          entry_id: 'yt-1',
          feed_id: 'yt-feed',
          feed_title: 'YouTube',
          feed_type: 'youtube',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
          title: 'Ep 1 Video',
          entry_kind: 'video',
          content_type: 'video',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 1800,
          is_current: true,
          link_origin: null,
        },
        {
          entry_id: 'pod-1',
          feed_id: 'pod-feed',
          feed_title: 'Podcast Feed',
          feed_type: 'podcast',
          url: 'https://pod.example/ep1',
          title: 'Ep 1',
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 1800,
          is_current: false,
          link_origin: 'manual',
        },
        {
          entry_id: 'pod-2',
          feed_id: 'pod-feed-2',
          feed_title: 'Bonus Audio',
          feed_type: 'podcast',
          url: 'https://pod2.example/ep1',
          title: 'Ep 1 Alt',
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 1800,
          is_current: false,
          link_origin: 'manual',
        },
      ],
    };
    ctrl.handleAudioAutoFinished('pod-2');
    expect(ctrl.data.triage_state).toBe('finished');
    expect(ctrl.data.is_consumed).toBe(true);
    expect(ctrl.data.group_progress).toBe(1);
    expect(ctrl.data.detail.is_finished).toBe(true);
    expect(ctrl.data.detail.in_want_to_read).toBe(false);
    expect(ctrl.data.detail.read_progress).toBe(1);
  });

  it('prunes all linked sources from audioQueue, syncs queue, and focuses rank_entry_id on finish', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'yt-1', linked_count: 1, has_linked_audio: true }),
      linked_sources: [
        {
          entry_id: 'yt-1',
          feed_id: 'yt-feed',
          feed_title: 'YT',
          feed_type: 'youtube',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
          title: 'Video',
          entry_kind: 'video',
          content_type: 'video',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 1800,
          is_current: true,
          link_origin: null,
        },
        {
          entry_id: 'pod-1',
          feed_id: 'pod-feed',
          feed_title: 'Pod',
          feed_type: 'podcast',
          url: 'https://pod.example/1',
          title: 'Pod Ep',
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 1800,
          is_current: false,
          link_origin: 'manual',
        },
      ],
    });

    const pruneSpy = vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const queueLoadSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation(() => {});
    vi.spyOn(toast, 'show').mockReturnValue(1);
    vi.spyOn(endpoints.items, 'finish').mockResolvedValueOnce({
      item: makeDetail({ id: 'yt-1', is_finished: true }),
      rank_slug: 'podcast_episodes',
      rank_entry_id: 'pod-1',
    });

    await ctrl.handleFinishToggle(true);
    expect(pruneSpy).toHaveBeenCalledWith('yt-1');
    expect(pruneSpy).toHaveBeenCalledWith('pod-1');
    expect(queueLoadSpy).toHaveBeenCalledWith(true);
    expect(ctrl.data.group_progress).toBe(1);
    expect(ctrl.data.rank_entry_id).toBe('pod-1');
    expect(navSpy).toHaveBeenCalledWith('/rank/podcast_episodes?focus=pod-1');
  });

  it('links, unlinks, and splits simulcast counterparts with inline link errors, unread sync, and 3-way undo', async () => {
    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    const unlinkedPayload = makePayload({ detail: makeDetail({ id: 'pod-1' }) });
    const twoWaySources = [
      {
        entry_id: 'pod-1',
        feed_id: 'feed-1',
        feed_title: 'Podcast',
        feed_type: 'podcast' as const,
        url: 'https://pod.example/1',
        title: 'Ep 1',
        entry_kind: 'podcast_episode' as const,
        content_type: 'audio' as const,
        thumbnail_url: null,
        feed_thumbnail_url: null,
        favicon_candidates: [] as string[],
        duration: 1800,
        is_current: true,
        link_origin: null,
      },
      {
        entry_id: 'yt-1',
        feed_id: 'yt-feed',
        feed_title: 'YouTube',
        feed_type: 'youtube' as const,
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        title: 'Ep 1 Video',
        entry_kind: 'video' as const,
        content_type: 'video' as const,
        thumbnail_url: null,
        feed_thumbnail_url: null,
        favicon_candidates: [] as string[],
        duration: 1800,
        is_current: false,
        link_origin: 'manual' as const,
      },
    ];
    const threeWaySources = [
      ...twoWaySources,
      {
        entry_id: 'web-1',
        feed_id: 'web-feed',
        feed_title: 'Blog',
        feed_type: 'rss' as const,
        url: 'https://blog.example/1',
        title: 'Ep 1 Notes',
        entry_kind: 'article' as const,
        content_type: 'article' as const,
        thumbnail_url: null,
        feed_thumbnail_url: null,
        favicon_candidates: [] as string[],
        duration: null,
        is_current: false,
        link_origin: 'manual' as const,
      },
    ];
    const twoWayPayload = makePayload({
      detail: makeDetail({ id: 'pod-1', linked_count: 1, has_linked_video: true }),
      linked_sources: twoWaySources,
    });
    const threeWayPayload = makePayload({
      detail: makeDetail({ id: 'pod-1', linked_count: 2, has_linked_video: true }),
      linked_sources: threeWaySources,
    });
    ctrl.data = twoWayPayload;

    const syncUnreadSpy = vi.spyOn(refresh, 'syncUnread').mockResolvedValue(null);
    const invalidateSpy = vi.spyOn(refresh, 'invalidateData').mockImplementation(() => {});
    const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      if (opts?.onUndo) lastUndo = opts.onUndo;
      return 1;
    });
    let lastUndo: (() => void | Promise<void>) | undefined;
    vi.spyOn(router, 'setTitle').mockImplementation(() => {});

    // 1. Link failure returns inline error WITHOUT firing suppressed error toast
    const linkSpy = vi
      .spyOn(endpoints.simulcast, 'linkEntries')
      .mockRejectedValueOnce(new ApiError({ status: 400, message: 'Group limit reached' }));
    expect(await ctrl.linkCounterpart('web-1', 'Ep 1 Notes')).toEqual({
      ok: false,
      error: 'Group limit reached',
    });
    expect(toastSpy).not.toHaveBeenCalled();

    // 2. Link 3rd entry -> syncs unread, reloads, and Undo removes newly added entry
    linkSpy.mockResolvedValue({ entry_id: 'pod-1', linked_sources: threeWaySources });
    const unlinkSpy = vi
      .spyOn(endpoints.simulcast, 'unlinkEntryPair')
      .mockResolvedValue({ entry_id: 'pod-1', linked_sources: twoWaySources });
    const splitSpy = vi
      .spyOn(endpoints.simulcast, 'splitEntry')
      .mockResolvedValue({ entry_id: 'pod-1', linked_sources: [] });
    const readerSpy = vi
      .spyOn(endpoints.items, 'reader')
      .mockResolvedValueOnce(threeWayPayload)
      .mockResolvedValueOnce(twoWayPayload)
      .mockResolvedValueOnce(unlinkedPayload)
      .mockResolvedValueOnce(twoWayPayload)
      .mockResolvedValueOnce(unlinkedPayload);

    expect(await ctrl.linkCounterpart('web-1', 'Ep 1 Notes')).toEqual({ ok: true });
    expect(linkSpy).toHaveBeenCalledWith('pod-1', 'web-1');
    expect(syncUnreadSpy).toHaveBeenCalledTimes(1);
    expect(ctrl.data.linked_sources).toHaveLength(3);
    expect(lastUndo).toBeDefined();

    await lastUndo!();
    expect(unlinkSpy).toHaveBeenCalledWith('pod-1', 'web-1');
    expect(unlinkSpy).toHaveBeenCalledWith('yt-1', 'web-1');
    expect(unlinkSpy).not.toHaveBeenCalledWith('pod-1', 'yt-1');
    expect(unlinkSpy).not.toHaveBeenCalledWith('yt-1', 'pod-1');
    expect(syncUnreadSpy).toHaveBeenCalledTimes(2);
    expect(ctrl.data.linked_sources).toHaveLength(2);

    // 3. Unlink single source -> reloads & undo restores
    await ctrl.unlinkSource('yt-1', 'YouTube');
    expect(unlinkSpy).toHaveBeenCalledWith('pod-1', 'yt-1');
    expect(ctrl.data.linked_sources).toHaveLength(0);
    await lastUndo!();
    expect(linkSpy).toHaveBeenLastCalledWith('pod-1', 'yt-1');
    expect(ctrl.data.linked_sources).toHaveLength(2);

    // 4. Split entry, then destroy controller before Undo -> calls refresh.invalidateData()
    await ctrl.splitCurrentEntry();
    expect(splitSpy).toHaveBeenCalledWith('pod-1');
    expect(ctrl.data.linked_sources).toHaveLength(0);
    ctrl.destroy();
    await lastUndo!();
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(readerSpy).toHaveBeenCalledTimes(5);
  });

  it('delegates SmartTube video casting without synchronously pausing local audio before cast succeeds', () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'pod-1', content_type: 'audio', entry_kind: 'podcast_episode' }),
      audio_source: {
        entry_id: 'pod-1',
        feed_id: 'pod-feed',
        feed_title: 'Podcast',
        audio_url: 'https://cdn.example/ep.mp3',
        audio_media_id: null,
        artwork_url: null,
        duration: 1800,
        read_progress: 0.3,
        in_audio_queue: false,
      },
      video_source: {
        entry_id: 'yt-1',
        feed_id: 'yt-feed',
        feed_title: 'YouTube',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        youtube_video_id: 'dQw4w9WgXcQ',
        direct_video_url: null,
        video_media_id: null,
        thumbnail_url: null,
        duration: 1800,
        is_static_video: false,
      },
    });

    const pauseSpy = vi.spyOn(player, 'pause').mockImplementation(() => {});
    const tryPlaySpy = vi.spyOn(smartTube, 'tryPlayUrl').mockReturnValue(true);

    // Local audio (including same linked group) is paused by smartTube.playVideo only after cast succeeds
    player.track = {
      itemId: 'pod-1',
      feedId: 'pod-feed',
      title: 'Episode',
      titleHtml: null,
      feed: 'Podcast',
      src: '/api/v1/items/pod-1/audio',
      audioUrl: null,
      artworkUrl: null,
      mediaCategory: 'spoken_word',
      currentTime: 10,
      duration: 600,
      rate: 1,
    };
    player.isPlaying = true;
    ctrl.castCurrentVideo();
    expect(tryPlaySpy).toHaveBeenCalledTimes(1);
    expect(pauseSpy).not.toHaveBeenCalled();

    // Clean up player singleton state
    player.track = null;
    player.isPlaying = false;
  });

  it('forwards edition=exact on loadReader and supports rebroadcast link, unlink, and cue dismissal', async () => {
    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    const readerSpy = vi
      .spyOn(endpoints.items, 'reader')
      .mockResolvedValueOnce(
        makePayload({
          detail: makeDetail({ id: 'ep-1', entry_kind: 'podcast_episode' }),
          rebroadcast: {
            requested_entry_id: 'ep-1',
            resolved_entry_id: 'ep-1',
            redirected_to_latest: false,
            original_published_at: '2024-01-01T00:00:00Z',
            editions: [
              {
                entry_id: 'ep-1',
                title: 'Episode 1',
                published_at: '2024-01-01T00:00:00Z',
                duration: 1800,
                is_current: true,
                is_latest: false,
                is_consumed: true,
                has_updates: false,
                link_origin: null,
              },
              {
                entry_id: 'ep-2',
                title: 'Episode 1 (Update)',
                published_at: '2026-01-01T00:00:00Z',
                duration: 2100,
                is_current: false,
                is_latest: true,
                is_consumed: false,
                has_updates: true,
                link_origin: 'auto_match',
              },
            ],
            newer_unconsumed_edition: {
              entry_id: 'ep-2',
              title: 'Episode 1 (Update)',
              published_at: '2026-01-01T00:00:00Z',
              has_updates: true,
            },
          },
        }),
      )
      .mockResolvedValueOnce(
        makePayload({
          detail: makeDetail({ id: 'ep-1', entry_kind: 'podcast_episode' }),
          rebroadcast: null,
          standalone_rebroadcast: {
            cues: ['rebroadcast'],
            has_updates: false,
            original_air_hint: '2018',
          },
        }),
      );
    const unlinkSpy = vi.spyOn(endpoints.rebroadcast, 'unlinkEntry').mockResolvedValue({
      entry_id: 'ep-1',
      rebroadcast: null,
    });
    const dismissCueSpy = vi
      .spyOn(endpoints.rebroadcast, 'dismissCue')
      .mockResolvedValue(undefined);
    vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(refresh, 'syncUnread').mockResolvedValue(null);
    const invalidateSpy = vi.spyOn(refresh, 'invalidateData').mockImplementation(() => {});
    vi.spyOn(toast, 'show').mockReturnValue(1);

    await ctrl.loadReader('ep-1', null, 'exact');
    expect(readerSpy).toHaveBeenNthCalledWith(
      1,
      'ep-1',
      { view: null, edition: 'exact' },
      expect.any(AbortSignal),
    );

    await ctrl.unlinkRebroadcastEntry();
    expect(unlinkSpy).toHaveBeenCalledWith('ep-1');
    expect(readerSpy).toHaveBeenNthCalledWith(
      2,
      'ep-1',
      { view: null, edition: 'exact' },
      expect.any(AbortSignal),
    );

    await ctrl.dismissStandaloneRebroadcastCue();
    expect(dismissCueSpy).toHaveBeenCalledWith('ep-1');
    expect(ctrl.data?.standalone_rebroadcast).toBeNull();
    // Active Reader patches standalone cue in-place without triggering a disruptive full reload.
    expect(invalidateSpy).not.toHaveBeenCalled();

    // Error path surfaces toast error cleanly.
    const errToastSpy = vi.spyOn(toast, 'show').mockReturnValue(2);
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'ep-1', entry_kind: 'podcast_episode' }),
      standalone_rebroadcast: {
        cues: ['rebroadcast'],
        has_updates: false,
        original_air_hint: null,
      },
    });
    dismissCueSpy.mockRejectedValueOnce(new ApiError({ status: 500, message: 'Dismiss failed' }));
    await ctrl.dismissStandaloneRebroadcastCue();
    expect(errToastSpy).toHaveBeenCalledWith('Dismiss failed', { isError: true });
    ctrl.destroy();
  });

  it('handles linkRebroadcast, server redirect Undo, chain-merge Undo, and audio auto-finish on newer edition', async () => {
    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    const makeEdition = (
      entry_id: string,
      opts: {
        is_current?: boolean;
        is_latest?: boolean;
        has_updates?: boolean;
        is_consumed?: boolean;
      } = {},
    ) => ({
      entry_id,
      title: `Episode ${entry_id}`,
      published_at: '2025-01-01T00:00:00Z',
      duration: 1800,
      is_current: opts.is_current ?? false,
      is_latest: opts.is_latest ?? false,
      is_consumed: opts.is_consumed ?? false,
      has_updates: opts.has_updates ?? false,
      link_origin: 'manual' as const,
    });

    // 1. User opens unlinked older v1, links v1 -> newer v2 (hasUpdates=true).
    // Reloading requestedId='v1' redirects display to canonical latest v2 (`detail.id === 'v2'`).
    // Clicking Undo must unlink (v1, v2) and reload requestedId='v1' (not v2!).
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'v1', entry_kind: 'podcast_episode' }),
      rebroadcast: null,
    });
    const linkSpy = vi.spyOn(endpoints.rebroadcast, 'linkEntries').mockResolvedValueOnce({
      entry_id: 'v1',
      rebroadcast: {
        requested_entry_id: 'v1',
        resolved_entry_id: 'v1',
        redirected_to_latest: false,
        original_published_at: '2024-01-01T00:00:00Z',
        editions: [
          makeEdition('v1', { is_current: true }),
          makeEdition('v2', { is_latest: true, has_updates: true }),
        ],
        newer_unconsumed_edition: null,
      },
    });
    const unlinkPairSpy = vi
      .spyOn(endpoints.rebroadcast, 'unlinkPair')
      .mockResolvedValue({ entry_id: 'v1', rebroadcast: null });
    const readerSpy = vi
      .spyOn(endpoints.items, 'reader')
      .mockResolvedValueOnce(
        makePayload({
          detail: makeDetail({ id: 'v2', entry_kind: 'podcast_episode' }),
          rebroadcast: {
            requested_entry_id: 'v1',
            resolved_entry_id: 'v2',
            redirected_to_latest: true,
            original_published_at: '2024-01-01T00:00:00Z',
            editions: [
              makeEdition('v1'),
              makeEdition('v2', { is_current: true, is_latest: true, has_updates: true }),
            ],
            newer_unconsumed_edition: null,
          },
        }),
      )
      .mockResolvedValueOnce(
        makePayload({
          detail: makeDetail({ id: 'v1', entry_kind: 'podcast_episode' }),
          rebroadcast: null,
        }),
      );
    vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(refresh, 'syncUnread').mockResolvedValue(null);
    const invalidateSpy = vi.spyOn(refresh, 'invalidateData').mockImplementation(() => {});
    let capturedUndo: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      capturedUndo = opts?.onUndo;
      return 1;
    });

    const okRes = await ctrl.linkRebroadcast('v2', 'Episode v2', true);
    expect(okRes).toEqual({ ok: true });
    expect(linkSpy).toHaveBeenCalledWith('v1', 'v2', true);
    expect(ctrl.data?.detail.id).toBe('v2');
    expect(capturedUndo).toBeDefined();

    await capturedUndo!();
    expect(unlinkPairSpy).toHaveBeenCalledTimes(1);
    expect(unlinkPairSpy).toHaveBeenCalledWith('v1', 'v2');
    expect(readerSpy).toHaveBeenNthCalledWith(
      2,
      'v1',
      { view: null, edition: undefined },
      expect.any(AbortSignal),
    );
    expect(ctrl.data?.detail.id).toBe('v1');

    // 2. Inline API error returns `{ ok: false, error }` without crashing.
    linkSpy.mockRejectedValueOnce(new ApiError({ status: 400, message: 'Different feed' }));
    const errRes = await ctrl.linkRebroadcast('other-feed-ep', 'Other');
    expect(errRes).toEqual({ ok: false, error: 'Different feed' });

    // 3. Chain-merge Undo detaches merged editions and re-links pre-existing target chain [b1, b2].
    linkSpy.mockReset();
    unlinkPairSpy.mockReset().mockResolvedValue({ entry_id: 'v1', rebroadcast: null });
    readerSpy
      .mockReset()
      .mockResolvedValue(
        makePayload({ detail: makeDetail({ id: 'v1', entry_kind: 'podcast_episode' }) }),
      );
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'v1', entry_kind: 'podcast_episode' }),
      rebroadcast: null,
    });
    linkSpy.mockResolvedValueOnce({
      entry_id: 'v1',
      rebroadcast: {
        requested_entry_id: 'v1',
        resolved_entry_id: 'v1',
        redirected_to_latest: false,
        original_published_at: '2024-01-01T00:00:00Z',
        editions: [
          makeEdition('v1', { is_current: true }),
          makeEdition('b1'),
          makeEdition('b2', { is_latest: true, has_updates: true }),
        ],
        newer_unconsumed_edition: null,
      },
    });
    linkSpy.mockResolvedValueOnce({ entry_id: 'b1', rebroadcast: null });
    capturedUndo = undefined;
    await ctrl.linkRebroadcast('b1', 'Episode b1', false);
    // Navigate away before clicking Undo -> stale-item guard must invalidate instead of reloading.
    ctrl.data = makePayload({ detail: makeDetail({ id: 'other-id' }) });
    await capturedUndo!();
    expect(unlinkPairSpy).toHaveBeenCalledWith('v1', 'b1');
    expect(unlinkPairSpy).toHaveBeenCalledWith('v1', 'b2');
    expect(linkSpy).toHaveBeenLastCalledWith('b1', 'b2', true);
    expect(invalidateSpy).toHaveBeenCalled();

    // 4. Audio auto-finish on newer edition updates `editions[].is_consumed` and clears hint.
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'v1', entry_kind: 'podcast_episode' }),
      rebroadcast: {
        requested_entry_id: 'v1',
        resolved_entry_id: 'v1',
        redirected_to_latest: false,
        original_published_at: '2024-01-01T00:00:00Z',
        editions: [
          makeEdition('v1', { is_current: true, is_consumed: true }),
          makeEdition('v2', { is_latest: true, is_consumed: false, has_updates: true }),
        ],
        newer_unconsumed_edition: {
          entry_id: 'v2',
          title: 'Episode v2',
          published_at: '2025-01-01T00:00:00Z',
          has_updates: true,
        },
      },
    });
    ctrl.handleAudioAutoFinished('v2');
    expect(ctrl.data.rebroadcast?.newer_unconsumed_edition).toBeNull();
    expect(ctrl.data.rebroadcast?.editions.find((e) => e.entry_id === 'v2')?.is_consumed).toBe(
      true,
    );
    ctrl.destroy();
  });

  it('preserves per-edge has_updates flags when undoing rebroadcast unlink from older or middle editions', async () => {
    const ctrl = new ReaderController({ afterUpdate: async () => {} });
    const makeThreeEditionsPayload = (currentId: string) =>
      makePayload({
        detail: makeDetail({ id: currentId, entry_kind: 'podcast_episode' }),
        rebroadcast: {
          requested_entry_id: currentId,
          resolved_entry_id: currentId,
          redirected_to_latest: false,
          original_published_at: '2022-01-01T00:00:00Z',
          editions: [
            {
              entry_id: 'v1',
              title: 'Original',
              published_at: '2022-01-01T00:00:00Z',
              duration: 1800,
              is_current: currentId === 'v1',
              is_latest: false,
              is_consumed: false,
              has_updates: false,
              link_origin: null,
            },
            {
              entry_id: 'v2',
              title: 'Updated Rerun',
              published_at: '2024-01-01T00:00:00Z',
              duration: 2100,
              is_current: currentId === 'v2',
              is_latest: false,
              is_consumed: false,
              has_updates: true,
              link_origin: 'auto_match',
            },
            {
              entry_id: 'v3',
              title: 'Pure Rerun of Updated',
              published_at: '2026-01-01T00:00:00Z',
              duration: 2100,
              is_current: currentId === 'v3',
              is_latest: true,
              is_consumed: false,
              has_updates: false,
              link_origin: 'auto_match',
            },
          ],
          newer_unconsumed_edition: null,
        },
      });

    vi.spyOn(endpoints.items, 'reader').mockResolvedValue(
      makePayload({ detail: makeDetail({ id: 'v1', entry_kind: 'podcast_episode' }) }),
    );
    vi.spyOn(endpoints.rebroadcast, 'unlinkEntry').mockResolvedValue({
      entry_id: 'v1',
      rebroadcast: null,
    });
    const linkSpy = vi.spyOn(endpoints.rebroadcast, 'linkEntries').mockResolvedValue({
      entry_id: 'v1',
      rebroadcast: null,
    });
    vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(refresh, 'syncUnread').mockResolvedValue(null);
    let lastUndo: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      lastUndo = opts?.onUndo;
      return 1;
    });

    // 1. Unlink from v1 (has_updates=false) when v2 has has_updates=true -> Undo restores (v1, v2, true).
    ctrl.data = makeThreeEditionsPayload('v1');
    await ctrl.unlinkRebroadcastEntry('v1');
    expect(lastUndo).toBeDefined();
    await lastUndo!();
    expect(linkSpy).toHaveBeenCalledTimes(1);
    expect(linkSpy).toHaveBeenCalledWith('v1', 'v2', true);

    // 2. Unlink from middle v2 (has_updates=true, while v3 has has_updates=false) ->
    //    Undo restores (v2, v1, true) and (v2, v3, false).
    linkSpy.mockClear();
    lastUndo = undefined;
    ctrl.data = makeThreeEditionsPayload('v2');
    await ctrl.unlinkRebroadcastEntry('v2');
    expect(lastUndo).toBeDefined();
    await lastUndo!();
    expect(linkSpy).toHaveBeenCalledTimes(2);
    expect(linkSpy).toHaveBeenNthCalledWith(1, 'v2', 'v1', true);
    expect(linkSpy).toHaveBeenNthCalledWith(2, 'v2', 'v3', false);
    ctrl.destroy();
  });

  it('stops active playback for the entry or linked audio counterpart on reader finish and dismiss', async () => {
    const ctrl = new ReaderController();
    ctrl.data = makePayload({
      detail: makeDetail({ id: 'art-1', has_linked_audio: true, linked_count: 1 }),
      audio_source: {
        entry_id: 'pod-1',
        feed_id: 'feed-pod',
        title: 'Linked Podcast',
        feed_title: 'Show',
        audio_url: 'https://cdn.example/pod-1.mp3',
        duration: 1800,
        read_progress: 0.25,
        in_audio_queue: true,
        is_finished: false,
      } as never,
      linked_sources: [
        {
          entry_id: 'pod-1',
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          title: 'Linked Podcast',
          feed_title: 'Show',
          is_current: false,
        } as never,
      ],
    });
    const stopSpy = vi.spyOn(player, 'stopIfMatches').mockReturnValue(true);
    vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    vi.spyOn(router, 'navigate').mockImplementation(() => {});
    vi.spyOn(toast, 'show').mockReturnValue(1);

    vi.spyOn(endpoints.items, 'finish').mockResolvedValueOnce({
      item: makeDetail({ id: 'art-1', is_finished: true }),
    } as never);
    await ctrl.handleFinishToggle(false);
    expect(stopSpy).toHaveBeenCalledTimes(1);
    const finishIds = Array.from(stopSpy.mock.calls[0]![0] as Iterable<string>);
    expect(finishIds).toContain('art-1');
    expect(finishIds).toContain('pod-1');

    // Reset to unread and verify dismiss stops active playback too
    ctrl.data = { ...ctrl.data!, triage_state: 'new' };
    stopSpy.mockClear();
    vi.spyOn(endpoints.items, 'dismiss').mockResolvedValueOnce(makeDetail({ id: 'art-1' }));
    await ctrl.toggleDismiss();
    expect(stopSpy).toHaveBeenCalledTimes(1);
    const dismissIds = Array.from(stopSpy.mock.calls[0]![0] as Iterable<string>);
    expect(dismissIds).toContain('art-1');
    expect(dismissIds).toContain('pod-1');
    ctrl.destroy();
  });

  it('tracks EPUB auto-finish beacon ordering before Undo and awaits onBeforeTriage on finish/dismiss', async () => {
    const order: string[] = [];
    let resolveBeacon!: () => void;
    const beaconPromise = new Promise<void>((resolve) => {
      resolveBeacon = () => {
        order.push('beacon-done');
        resolve();
      };
    });

    const onBeforeTriage = vi.fn(async () => {
      order.push('before-triage');
    });
    const sendEpubProgress = vi.fn(() => beaconPromise);
    const ctrl = new ReaderController({ sendEpubProgress, onBeforeTriage });
    ctrl.data = makePayload({
      epub_media_id: 'epub-media-1',
      detail: makeDetail({ id: 'book-1', entry_kind: 'book', content_type: 'epub' }),
    });

    let undoCb: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      undoCb = opts?.onUndo;
      return 1;
    });
    const unfinishSpy = vi.spyOn(endpoints.items, 'unfinish').mockImplementation(async () => {
      order.push('unfinish');
      return makeDetail({
        id: 'book-1',
        entry_kind: 'book',
        content_type: 'epub',
        is_finished: false,
      });
    });

    ctrl.triggerEpubAutoFinish({ spine_index: 2, chapter_progress: 1, fragment: null });
    expect(ctrl.data.triage_state).toBe('finished');
    expect(sendEpubProgress).toHaveBeenCalledWith(
      'book-1',
      1,
      { spine_index: 2, chapter_progress: 1, fragment: null },
      true,
    );
    expect(undoCb).toBeDefined();

    // Clicking Undo while beacon is still in flight must wait for the beacon BEFORE calling unfinish
    const undoPromise = Promise.resolve(undoCb!());
    await Promise.resolve();
    expect(unfinishSpy).not.toHaveBeenCalled();

    resolveBeacon();
    await undoPromise;
    expect(order).toEqual(['before-triage', 'beacon-done', 'unfinish']);
    expect(ctrl.suppressAutoFinish).toBe(true);
    expect(ctrl.data.triage_state).toBe('new');

    // Subsequent auto-finish attempt while suppressed must be ignored
    sendEpubProgress.mockClear();
    ctrl.triggerEpubAutoFinish({ spine_index: 2, chapter_progress: 1, fragment: null });
    expect(sendEpubProgress).not.toHaveBeenCalled();

    ctrl.destroy();
  });
});
