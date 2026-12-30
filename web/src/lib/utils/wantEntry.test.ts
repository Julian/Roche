import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  type CatalogEntry,
} from '../api/types';
import { audioQueue } from '../stores/audioQueue.svelte';
import { toast } from '../stores/toast.svelte';
import {
  buildQuickLogRankHref,
  completeHomeQueueEntry,
  completeWantToastMessage,
  deriveWantEntryMeta,
  removeHomeQueueEntry,
} from './wantEntry';

function makeEntry(overrides: Partial<CatalogEntry> = {}): CatalogEntry {
  return {
    id: 'entry-1',
    kind: 'article',
    title: 'Design Patterns',
    creators: ['Ada Lovelace'],
    release_year: 2024,
    published_at: null,
    summary: null,
    url: 'https://example.com/design',
    thumbnail_url: null,
    identifiers: [],
    metadata: {},
    merged_into_id: null,
    created_at: '2026-06-01T12:00:00Z',
    updated_at: '2026-06-01T12:00:00Z',
    ...overrides,
  };
}

describe('deriveWantEntryMeta', () => {
  it('routes subscribed podcasts to episodes href while preserving catalog detailsHref', () => {
    const podcast = makeEntry({ id: 'pod-42', kind: 'podcast', title: 'Deep Cuts' });

    const viaSet = deriveWantEntryMeta({
      entry: podcast,
      isReader: true,
      subscribedFeedIds: new Set(['pod-42']),
      returnTo: '/queue',
    });
    expect(viaSet.isPodcastFeed).toBe(true);
    expect(viaSet.primaryHref).toBe('/?status=all&feed=pod-42');
    expect(viaSet.detailsHref).toBe('/entries/pod-42?return_to=%2Fqueue');

    const viaFlag = deriveWantEntryMeta({
      entry: podcast,
      isSubscribedFeed: true,
    });
    expect(viaFlag.isPodcastFeed).toBe(true);
    expect(viaFlag.primaryHref).toBe('/?status=all&feed=pod-42');
    expect(viaFlag.detailsHref).toBe('/entries/pod-42');

    // Non-podcast kind should never be treated as a subscribed podcast even if ID matches.
    const nonPodcast = makeEntry({ id: 'pod-42', kind: 'book' });
    const bookMeta = deriveWantEntryMeta({
      entry: nonPodcast,
      isSubscribedFeed: true,
      subscribedFeedIds: new Set(['pod-42']),
    });
    expect(bookMeta.isPodcastFeed).toBe(false);
    expect(bookMeta.primaryHref).toBe('/entries/pod-42');
  });

  it('routes embeddable YouTube videos in-app with TV cast metadata while keeping non-YouTube videos external', () => {
    const yt = makeEntry({
      id: 'vid-1',
      kind: 'video',
      title: 'Math Talk <i>Live</i>',
      creators: ['3Blue1Brown'],
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      metadata: { duration_seconds: 125 },
    });

    const meta = deriveWantEntryMeta({
      entry: yt,
      titlePlain: 'Clean DeArrow Title',
      castTitle: 'Math Talk Live',
      isReader: true,
      returnTo: '/queue?q=math',
      inProgressFraction: 0.42,
      hasActiveTvDevice: true,
    });

    expect(meta.plainTitle).toBe('Clean DeArrow Title');
    expect(meta.detailsHref).toBe('/reader/vid-1?return_to=%2Fqueue%3Fq%3Dmath');
    expect(meta.isVideo).toBe(true);
    expect(meta.opensExternally).toBe(false);
    expect(meta.primaryHref).toBe('/reader/vid-1?return_to=%2Fqueue%3Fq%3Dmath');
    expect(meta.ytVideoId).toBe('dQw4w9WgXcQ');
    expect(meta.canCastTv).toBe(true);
    expect(meta.durationSeconds).toBe(125);
    expect(meta.videoDuration).toBe('2:05');
    expect(meta.tvCastTarget).toEqual({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      kind: 'video',
      itemId: 'vid-1',
      title: 'Math Talk Live',
      channel: '3Blue1Brown',
      readProgress: 0.42,
      duration: 125,
      preferServerResume: true,
    });
    expect(meta.hasProgressBar).toBe(true);
    expect(meta.progressPct).toBe(42);

    // Non-YouTube external videos still open in a new tab with Details link
    const vimeo = makeEntry({
      id: 'vid-2',
      kind: 'video',
      title: 'Vimeo Short',
      url: 'https://vimeo.com/123456',
      metadata: { duration_seconds: 90 },
    });
    const vimeoMeta = deriveWantEntryMeta({
      entry: vimeo,
      isReader: true,
      returnTo: '/queue',
    });
    expect(vimeoMeta.isVideo).toBe(true);
    expect(vimeoMeta.opensExternally).toBe(true);
    expect(vimeoMeta.primaryHref).toBe('https://vimeo.com/123456');
    expect(vimeoMeta.videoDuration).toBe('1:30');

    // Catalog-only (non-reader) YouTube video routes to /entries/{id} when no TV is active
    const catalogMeta = deriveWantEntryMeta({
      entry: yt,
      isReader: false,
      hasActiveTvDevice: false,
    });
    expect(catalogMeta.opensExternally).toBe(false);
    expect(catalogMeta.canCastTv).toBe(false);
    expect(catalogMeta.primaryHref).toBe('/entries/vid-1');

    // Channel entries never classify as videos or castable TV targets (even with a watch URL)
    const channelMeta = deriveWantEntryMeta({
      entry: makeEntry({
        id: 'chan-1',
        kind: 'channel',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
      hasActiveTvDevice: true,
    });
    expect(channelMeta.isVideo).toBe(false);
    expect(channelMeta.ytVideoId).toBeNull();
    expect(channelMeta.canCastTv).toBe(false);
    expect(channelMeta.opensExternally).toBe(false);
    expect(channelMeta.primaryHref).toBe('/entries/chan-1');
  });

  it('respects duration precedence, publishedLabel fallback, and progress bar bounds', () => {
    const entryWithDuration = makeEntry({
      published_at: null,
      release_year: 1999,
      metadata: { duration: 600, duration_seconds: 900 },
    });

    const fromMeta = deriveWantEntryMeta({
      entry: entryWithDuration,
      inProgressFraction: 0.01,
    });
    expect(fromMeta.durationSeconds).toBe(600);
    expect(fromMeta.publishedLabel).toBe('1999');
    expect(fromMeta.hasProgressBar).toBe(false);
    expect(fromMeta.progressPct).toBe(0);

    const finished = deriveWantEntryMeta({
      entry: entryWithDuration,
      durationSeconds: 300,
      inProgressFraction: 0.5,
      isFinished: true,
    });
    expect(finished.durationSeconds).toBe(300);
    expect(finished.hasProgressBar).toBe(false);
    expect(finished.progressPct).toBe(0);

    const nearComplete = deriveWantEntryMeta({
      entry: entryWithDuration,
      inProgressFraction: 0.98,
    });
    expect(nearComplete.hasProgressBar).toBe(false);
  });

  it('derives shared sourceLabel, compactSourceLabel, durationLabel, showDetailsLink, and channel cleanly', () => {
    const podcastEp = makeEntry({
      id: 'pod-ep-1',
      kind: 'podcast_episode',
      title: 'Episode 12',
      creators: ['Host Name'],
      url: 'https://podcast.example/ep12',
      metadata: { duration_seconds: 2520 },
    });
    const epMeta = deriveWantEntryMeta({
      entry: podcastEp,
      feedTitle: 'Design Systems FM',
      isReader: true,
    });
    expect(epMeta.durationLabel).toBe('42m');
    expect(epMeta.sourceLabel).toBe('Design Systems FM');
    expect(epMeta.compactSourceLabel).toBe('Design Systems FM');
    expect(epMeta.showSourceFavicon).toBe(true);
    expect(epMeta.showDetailsLink).toBe(false);
    expect(epMeta.channel).toBe('Host Name');

    // Catalog book with external URL omits raw host on compactSourceLabel while keeping sourceLabel
    const book = makeEntry({
      id: 'book-1',
      kind: 'book',
      title: 'Grid Systems',
      creators: ['Josef Müller-Brockmann'],
      url: 'https://www.goodreads.com/book/show/123',
      release_year: 1981,
    });
    const bookMeta = deriveWantEntryMeta({ entry: book, isReader: false });
    expect(bookMeta.sourceLabel).toBe('goodreads.com');
    expect(bookMeta.compactSourceLabel).toBeNull();
    expect(bookMeta.showSourceFavicon).toBe(false);
    expect(bookMeta.showDetailsLink).toBe(false);

    expect(completeWantToastMessage('Short Film', true)).toBe(
      "Watched 'Short Film' & logged to Diary",
    );
    expect(
      completeWantToastMessage(
        'A Very Long Essay Title Exceeding Forty-Eight Characters Easily Here',
        false,
      ),
    ).toBe("Finished 'A Very Long Essay Title Exceeding Forty-Eight Ch…' & logged to Diary");
  });
});

describe('Home Queue mutation helpers', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('completes reader items with unfinish Undo and prunes/reloads audioQueue for podcasts', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      logged: { id: 'log-1' },
      rank_slug: null,
    });
    const pruneSpy = vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    const loadAudioSpy = vi.spyOn(audioQueue, 'load').mockResolvedValue(undefined);
    let undoCb: (() => void | Promise<void>) | undefined;
    const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      undoCb = opts?.onUndo;
      return 1;
    });
    const onCompleted = vi.fn();
    const onRestored = vi.fn();

    const ok = await completeHomeQueueEntry(
      { id: 'pod-1', kind: 'podcast_episode' },
      {
        plainTitle: 'Episode 12',
        isVideo: false,
        isReader: true,
        onCompleted,
        onRestored,
      },
    );
    expect(ok).toBe(true);
    expect(postSpy).toHaveBeenCalledWith(
      `/api/v1/catalog/want/${encodeURIComponent(WANT_TO_READ_SLUG)}/complete/pod-1`,
      { rank_after: false },
    );
    expect(pruneSpy).toHaveBeenCalledWith('pod-1');
    expect(loadAudioSpy).toHaveBeenCalledWith(true);
    expect(onCompleted).toHaveBeenCalledWith('pod-1');
    expect(toastSpy).toHaveBeenCalledWith(
      "Finished 'Episode 12' & logged to Diary",
      expect.objectContaining({ onUndo: expect.any(Function) }),
    );

    postSpy.mockResolvedValueOnce({}).mockResolvedValueOnce(undefined);
    await undoCb?.();
    expect(postSpy).toHaveBeenNthCalledWith(2, '/api/v1/items/pod-1/unfinish', { requeue: true });
    expect(postSpy).toHaveBeenNthCalledWith(
      3,
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_READ_COLLECTION_ID)}/entries`,
      { entry_id: 'pod-1' },
    );
    expect(onRestored).toHaveBeenCalledTimes(1);
  });

  it('completes catalog-only entries with deleteDiaryLog + idempotent addItemToQueue Undo', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      logged: { id: 'log-book-9' },
      rank_slug: null,
    });
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce(undefined);
    vi.spyOn(audioQueue, 'pruneLocal').mockImplementation(() => {});
    let undoCb: (() => void | Promise<void>) | undefined;
    vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      undoCb = opts?.onUndo;
      return 1;
    });
    const onRestored = vi.fn();

    const ok = await completeHomeQueueEntry(
      { id: 'book-9', kind: 'book' },
      {
        plainTitle: 'Grid Systems',
        isVideo: false,
        isReader: false,
        onRestored,
      },
    );
    expect(ok).toBe(true);

    postSpy.mockResolvedValueOnce(undefined);
    await undoCb?.();
    expect(deleteSpy).toHaveBeenCalledWith('/api/v1/catalog/diary/log-book-9');
    expect(postSpy).toHaveBeenLastCalledWith(
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_READ_COLLECTION_ID)}/entries`,
      { entry_id: 'book-9' },
    );
    expect(onRestored).toHaveBeenCalledTimes(1);
  });

  it('removes Home Queue entries with idempotent addItemToQueue Undo and surfaces API errors', async () => {
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce({});
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(undefined);
    let undoCb: (() => void | Promise<void>) | undefined;
    const toastSpy = vi.spyOn(toast, 'show').mockImplementation((_msg, opts) => {
      undoCb = opts?.onUndo;
      return 1;
    });
    const onRemoved = vi.fn();
    const onRestored = vi.fn();

    expect(
      await removeHomeQueueEntry('mov-1', {
        plainTitle: 'Stalker',
        onRemoved,
        onRestored,
      }),
    ).toBe(true);
    expect(deleteSpy).toHaveBeenCalledWith(
      `/api/v1/catalog/want/${encodeURIComponent(WANT_TO_READ_SLUG)}/mov-1`,
    );
    expect(onRemoved).toHaveBeenCalledWith('mov-1');

    await undoCb?.();
    expect(postSpy).toHaveBeenCalledWith(
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_READ_COLLECTION_ID)}/entries`,
      { entry_id: 'mov-1' },
    );
    expect(onRestored).toHaveBeenCalledTimes(1);

    deleteSpy.mockRejectedValueOnce(new ApiError({ status: 503, message: 'Unavailable' }));
    expect(await removeHomeQueueEntry('mov-2', { plainTitle: 'Solaris' })).toBe(false);
    expect(toastSpy).toHaveBeenLastCalledWith('Unavailable', { isError: true });
  });

  it('builds QuickLog rank URLs from server-returned entry kind rather than reset form default', () => {
    const bookEntry = makeEntry({ id: 'book-42', kind: 'book' });

    // Filtered to Books on /queue?kind=book (even when form defaultKind="movie"): emits &kind=book
    expect(
      buildQuickLogRankHref(
        { rank_slug: 'queue', rank_want: true, entry: bookEntry },
        'book',
      ),
    ).toBe('/rank/queue?want=true&kind=book&focus=book-42');

    // Filtered to Movies on /queue?kind=movie while submitting a Book: omits &kind=
    expect(
      buildQuickLogRankHref(
        { rank_slug: 'queue', rank_want: true, entry: bookEntry },
        'movie',
      ),
    ).toBe('/rank/queue?want=true&focus=book-42');

    // Non-want ranking ignores wantRankKind
    expect(
      buildQuickLogRankHref(
        { rank_slug: 'books', rank_want: false, entry: bookEntry },
        'book',
      ),
    ).toBe('/rank/books?focus=book-42');

    expect(
      buildQuickLogRankHref({ rank_slug: null, rank_want: false, entry: bookEntry }, 'book'),
    ).toBeNull();
  });
});
