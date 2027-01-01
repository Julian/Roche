import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { endpoints } from '../api/endpoints';
import { dearrow, deriveDeArrowToggleState } from './dearrow.svelte';

describe('dearrow store', () => {
  const storage = new Map<string, string>();

  beforeEach(() => {
    vi.useFakeTimers();
    storage.clear();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => storage.get(k) ?? null,
      setItem: (k: string, v: string) => {
        storage.set(k, v);
      },
      removeItem: (k: string) => {
        storage.delete(k);
      },
      clear: () => {
        storage.clear();
      },
    });
    dearrow.resetForTests();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('persists global toggle in localStorage and returns originals when disabled', () => {
    expect(dearrow.enabled).toBe(false);
    const spy = vi.spyOn(endpoints.dearrow, 'branding');

    const off = dearrow.resolve({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      originalTitle: 'SHOCKING CLICKBAIT!!!',
      originalThumbnailUrl: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
      titleHtml: '<em>SHOCKING</em>',
    });
    expect(off.title).toBe('SHOCKING CLICKBAIT!!!');
    expect(off.titleHtml).toBe('<em>SHOCKING</em>');
    expect(off.thumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(off.hasOverride).toBe(false);
    expect(off.hasTitleOverride).toBe(false);
    expect(off.hasThumbnailOverride).toBe(false);
    expect(spy).not.toHaveBeenCalled();

    // Even when DeArrow is disabled, missing YouTube thumbnails deterministically fall back to hqdefault.jpg
    const offNoThumb = dearrow.resolve({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      originalTitle: 'No Stored Thumb',
      originalThumbnailUrl: null,
    });
    expect(offNoThumb.thumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(offNoThumb.fallbackThumbnailUrl).toBeNull();
    expect(offNoThumb.hasOverride).toBe(false);
    expect(spy).not.toHaveBeenCalled();

    dearrow.toggle();
    expect(dearrow.enabled).toBe(true);
    expect(localStorage.getItem('roche_dearrow_v1')).toBe('1');

    dearrow.resetForTests();
    dearrow.init();
    expect(dearrow.enabled).toBe(true);
  });

  it('batches lookups, applies crowdsourced and fallback branding, and supports per-item show original', async () => {
    const spy = vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
      entries: {
        dQw4w9WgXcQ: {
          video_id: 'dQw4w9WgXcQ',
          title: 'Rick Astley — Never Gonna Give You Up',
          title_is_original: false,
          thumbnail_timestamp: 43.5,
          thumbnail_is_original: false,
          thumbnail_is_crowdsourced: true,
          thumbnail_url:
            'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=43.5',
        },
      },
      failed_ids: [],
    });

    dearrow.setEnabled(true);

    // Non-YouTube URLs are ignored without scheduling any request.
    const nonYt = dearrow.resolve({
      url: 'https://example.com/article',
      originalTitle: 'WHY THIS ARTICLE ROCKS!!!',
    });
    expect(nonYt.videoId).toBeNull();
    expect(nonYt.title).toBe('WHY THIS ARTICLE ROCKS!!!');

    // Initial render while fetch is pending keeps originals to avoid double-flicker.
    const pending1 = dearrow.resolve({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      originalTitle: 'YOU WILL NOT BELIEVE THIS SONG!!!',
      originalThumbnailUrl: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
      titleHtml: 'YOU WILL NOT BELIEVE THIS SONG!!!',
    });
    const pending2 = dearrow.resolve({
      url: 'https://youtu.be/9bZkp7q19f0',
      originalTitle: 'WHY THIS DANCE IS INSANE!!!',
      originalThumbnailUrl: 'https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg',
    });
    expect(pending1.title).toBe('YOU WILL NOT BELIEVE THIS SONG!!!');
    expect(pending2.title).toBe('WHY THIS DANCE IS INSANE!!!');

    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(spy).toHaveBeenCalledWith(
      { video_ids: ['dQw4w9WgXcQ', '9bZkp7q19f0'] },
      expect.any(AbortSignal),
    );

    // Crowdsourced hit
    const hit = dearrow.resolve({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      originalTitle: 'YOU WILL NOT BELIEVE THIS SONG!!!',
      originalThumbnailUrl: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
      titleHtml: 'YOU WILL NOT BELIEVE THIS SONG!!!',
    });
    expect(hit.title).toBe('Rick Astley — Never Gonna Give You Up');
    expect(hit.titleHtml).toBeUndefined();
    expect(hit.thumbnailUrl).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=43.5',
    );
    expect(hit.fallbackThumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(hit.hasOverride).toBe(true);
    expect(hit.hasTitleOverride).toBe(true);
    expect(hit.hasThumbnailOverride).toBe(true);
    expect(hit.isShowingOriginal).toBe(false);

    // Side-effect-free peekTitle matches cached resolved title without fetching.
    expect(
      dearrow.peekTitle(
        'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        'YOU WILL NOT BELIEVE THIS SONG!!!',
      ),
    ).toBe('Rick Astley — Never Gonna Give You Up');
    expect(dearrow.peekTitle('https://youtu.be/aaaaaaaaaaa', 'UNCACHED TITLE!!!')).toBe(
      'UNCACHED TITLE!!!',
    );
    await vi.advanceTimersByTimeAsync(50);
    expect(spy).toHaveBeenCalledTimes(1);

    // 404 miss applies fallback title formatting + DeArrow fallback frame URL
    const miss = dearrow.resolve({
      url: 'https://youtu.be/9bZkp7q19f0',
      originalTitle: 'WHY THIS DANCE IS INSANE!!!',
      originalThumbnailUrl: 'https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg',
    });
    expect(miss.title).toBe('Why This Dance Is Insane');
    expect(miss.activeTitleSource).toBe('formatted');
    expect(miss.thumbnailUrl).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=9bZkp7q19f0',
    );
    expect(miss.fallbackThumbnailUrl).toBe('https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg');
    expect(miss.hasOverride).toBe(true);

    // Toggle per-item show original preserves hasTitleOverride/hasThumbnailOverride/hasOverride!
    dearrow.toggleShowOriginal('dQw4w9WgXcQ');
    const orig = dearrow.resolve({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      originalTitle: 'YOU WILL NOT BELIEVE THIS SONG!!!',
      originalThumbnailUrl: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
      titleHtml: 'YOU WILL NOT BELIEVE THIS SONG!!!',
    });
    expect(orig.title).toBe('YOU WILL NOT BELIEVE THIS SONG!!!');
    expect(orig.titleHtml).toBe('YOU WILL NOT BELIEVE THIS SONG!!!');
    expect(orig.thumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(orig.fallbackThumbnailUrl).toBeNull();
    expect(orig.hasOverride).toBe(true);
    expect(orig.hasTitleOverride).toBe(true);
    expect(orig.hasThumbnailOverride).toBe(true);
    expect(orig.isShowingOriginal).toBe(true);
  });

  it('chunks >100 IDs cleanly without duplicate fetches when chunk 1 settles', async () => {
    const requestedChunks: string[][] = [];
    const spy = vi.spyOn(endpoints.dearrow, 'branding').mockImplementation(async (body) => {
      requestedChunks.push([...body.video_ids]);
      // Simulate components for chunk 2 re-running resolve() right as chunk 1 finishes.
      if (requestedChunks.length === 1) {
        dearrow.resolve({
          url: 'https://youtu.be/vid00000105',
          originalTitle: 'CHUNK TWO VIDEO!!!',
        });
      }
      return { entries: {}, failed_ids: [] };
    });

    dearrow.setEnabled(true);
    for (let i = 0; i < 125; i += 1) {
      const id = `vid${String(i).padStart(8, '0')}`;
      dearrow.resolve({ url: `https://youtu.be/${id}`, originalTitle: `TITLE ${i}` });
    }

    await vi.advanceTimersByTimeAsync(50);
    expect(spy).toHaveBeenCalledTimes(2);
    expect(requestedChunks[0]).toHaveLength(100);
    expect(requestedChunks[1]).toHaveLength(25);
  });

  it('aborts in-flight multi-chunk batches immediately when setEnabled(false) is called', async () => {
    let capturedSignal: AbortSignal | undefined;
    let resolveFirst!: (val: { entries: Record<string, never>; failed_ids: string[] }) => void;
    const spy = vi.spyOn(endpoints.dearrow, 'branding').mockImplementation((_body, signal) => {
      capturedSignal = signal;
      return new Promise((resolve) => {
        resolveFirst = resolve;
      });
    });

    dearrow.setEnabled(true);
    for (let i = 0; i < 120; i += 1) {
      const id = `vid${String(i).padStart(8, '0')}`;
      dearrow.resolve({ url: `https://youtu.be/${id}`, originalTitle: `TITLE ${i}` });
    }
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(capturedSignal?.aborted).toBe(false);

    // Disabling DeArrow aborts chunk 1 and prevents chunk 2 from ever firing.
    dearrow.setEnabled(false);
    expect(capturedSignal?.aborted).toBe(true);
    resolveFirst({ entries: {}, failed_ids: [] });
    await vi.advanceTimersByTimeAsync(50);
    expect(spy).toHaveBeenCalledTimes(1);
  });

  it('handles HTTP 200 failed_ids without clobbering existing branding and retries after cooldown', async () => {
    const spy = vi
      .spyOn(endpoints.dearrow, 'branding')
      .mockResolvedValueOnce({
        entries: {
          dQw4w9WgXcQ: {
            video_id: 'dQw4w9WgXcQ',
            title: 'Cached Good Title',
            title_is_original: false,
            thumbnail_timestamp: null,
            thumbnail_is_original: true,
            thumbnail_is_crowdsourced: false,
            thumbnail_url: null,
          },
        },
        failed_ids: ['9bZkp7q19f0'],
      })
      .mockResolvedValueOnce({
        entries: {
          '9bZkp7q19f0': {
            video_id: '9bZkp7q19f0',
            title: 'Recovered After Failed IDs',
            title_is_original: false,
            thumbnail_timestamp: null,
            thumbnail_is_original: true,
            thumbnail_is_crowdsourced: false,
            thumbnail_url: null,
          },
        },
        failed_ids: [],
      });

    dearrow.setEnabled(true);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'SHOCKING VIDEO 1!!!' });
    dearrow.resolve({ url: 'https://youtu.be/9bZkp7q19f0', originalTitle: 'SHOCKING VIDEO 2!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(1);

    expect(
      dearrow.resolve({ url: 'https://youtu.be/9bZkp7q19f0', originalTitle: 'SHOCKING VIDEO 2!!!' })
        .title,
    ).toBe('Shocking Video 2');

    // Advance past 2-minute retry cooldown -> retry timer ticks -> next resolve re-fetches!
    await vi.advanceTimersByTimeAsync(2 * 60 * 1000 + 100);
    dearrow.resolve({ url: 'https://youtu.be/9bZkp7q19f0', originalTitle: 'SHOCKING VIDEO 2!!!' });
    await vi.advanceTimersByTimeAsync(30);

    expect(spy).toHaveBeenCalledTimes(2);
    expect(
      dearrow.resolve({ url: 'https://youtu.be/9bZkp7q19f0', originalTitle: 'SHOCKING VIDEO 2!!!' })
        .title,
    ).toBe('Recovered After Failed IDs');
  });

  it('skips network fetches while unauthenticated and resets cached session state on logout', async () => {
    const spy = vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
      entries: {
        dQw4w9WgXcQ: {
          video_id: 'dQw4w9WgXcQ',
          title: 'Session One Title',
          title_is_original: false,
          thumbnail_timestamp: null,
          thumbnail_is_original: true,
          thumbnail_is_crowdsourced: false,
          thumbnail_url: null,
        },
      },
      failed_ids: [],
    });

    dearrow.setEnabled(true);
    dearrow.setAuthenticated(false);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'RAW TITLE!!!' });
    await vi.advanceTimersByTimeAsync(50);
    expect(spy).not.toHaveBeenCalled();

    // Once authenticated, resolve triggers fetch normally.
    dearrow.setAuthenticated(true);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'RAW TITLE!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(
      dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'RAW TITLE!!!' }).title,
    ).toBe('Session One Title');

    // Logout clears cached entries while preserving the user's enabled toggle preference.
    dearrow.setAuthenticated(false);
    expect(dearrow.enabled).toBe(true);
    expect(dearrow.peekTitle('https://youtu.be/dQw4w9WgXcQ', 'RAW TITLE!!!')).toBe('RAW TITLE!!!');
  });

  it('aborts all overlapping flushes and prevents stale finally from clearing new-epoch inFlightIds', async () => {
    const signals: Array<AbortSignal | undefined> = [];
    const resolvers: Array<
      (val: { entries: Record<string, never>; failed_ids: string[] }) => void
    > = [];
    const spy = vi.spyOn(endpoints.dearrow, 'branding').mockImplementation((_body, signal) => {
      signals.push(signal);
      return new Promise((resolve) => {
        resolvers.push(resolve);
      });
    });

    dearrow.setEnabled(true);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'VIDEO A!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(1);

    // Overlapping Flush 2 for video B while Flush 1 is still pending.
    dearrow.resolve({ url: 'https://youtu.be/9bZkp7q19f0', originalTitle: 'VIDEO B!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(2);

    // Disabling must abort BOTH active controllers.
    dearrow.setEnabled(false);
    expect(signals[0]?.aborted).toBe(true);
    expect(signals[1]?.aborted).toBe(true);

    // Re-enabling starts Flush 3 for video A in a new epoch before Flush 1 resolves.
    dearrow.setEnabled(true);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'VIDEO A!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(3);

    // Settling stale Flush 1 must NOT remove video A from the new epoch's inFlightIds.
    resolvers[0]!({ entries: {}, failed_ids: [] });
    await Promise.resolve();
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'VIDEO A!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(3);

    resolvers[1]!({ entries: {}, failed_ids: [] });
    resolvers[2]!({ entries: {}, failed_ids: [] });
    await Promise.resolve();
  });

  it('re-arms transient-failure retry timers when toggling DeArrow OFF then ON', async () => {
    const spy = vi
      .spyOn(endpoints.dearrow, 'branding')
      .mockResolvedValueOnce({ entries: {}, failed_ids: ['dQw4w9WgXcQ'] })
      .mockResolvedValueOnce({
        entries: {
          dQw4w9WgXcQ: {
            video_id: 'dQw4w9WgXcQ',
            title: 'Recovered After Toggle',
            title_is_original: false,
            thumbnail_timestamp: null,
            thumbnail_is_original: true,
            thumbnail_is_crowdsourced: false,
            thumbnail_url: null,
          },
        },
        failed_ids: [],
      });

    dearrow.setEnabled(true);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'SHOCKING VIDEO!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(vi.getTimerCount()).toBe(1);

    // Toggle OFF cancels timers; toggling back ON before cooldown expiry must re-arm the retry timer.
    dearrow.setEnabled(false);
    expect(vi.getTimerCount()).toBe(0);
    dearrow.setEnabled(true);
    expect(vi.getTimerCount()).toBe(1);

    // Advancing past the 2-minute cooldown fires the re-armed retry timer and enables refetch.
    await vi.advanceTimersByTimeAsync(2 * 60 * 1000 + 50);
    dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'SHOCKING VIDEO!!!' });
    await vi.advanceTimersByTimeAsync(30);
    expect(spy).toHaveBeenCalledTimes(2);
    expect(
      dearrow.resolve({ url: 'https://youtu.be/dQw4w9WgXcQ', originalTitle: 'SHOCKING VIDEO!!!' })
        .title,
    ).toBe('Recovered After Toggle');
  });

  it('derives scoped toggle states and preserves toggle synchronously across showOriginal thumbnail errors', async () => {
    const dearrowThumb =
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=12';
    const origThumb = 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg';

    vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
      entries: {
        dQw4w9WgXcQ: {
          video_id: 'dQw4w9WgXcQ',
          title: null,
          title_is_original: true,
          thumbnail_timestamp: 12,
          thumbnail_is_original: false,
          thumbnail_is_crowdsourced: true,
          thumbnail_url: dearrowThumb,
        },
      },
      failed_ids: [],
    });

    dearrow.setEnabled(true);
    dearrow.resolve({
      url: 'https://youtu.be/dQw4w9WgXcQ',
      originalTitle: 'Already Clean Title',
      originalThumbnailUrl: origThumb,
    });
    await vi.advanceTimersByTimeAsync(30);

    const active = dearrow.resolve({
      url: 'https://youtu.be/dQw4w9WgXcQ',
      originalTitle: 'Already Clean Title',
      originalThumbnailUrl: origThumb,
    });

    // Thumbnail-only override with working DeArrow thumb -> scope is 'thumbnail'.
    expect(
      deriveDeArrowToggleState(active, {
        showTitle: true,
        showThumbnail: true,
        failedThumbnailSrc: null,
      }),
    ).toEqual({
      canToggle: true,
      scope: 'thumbnail',
      summary: 'crowdsourced thumbnail',
    });

    // If the DeArrow thumbnail itself fails, thumbnail-only toggle hides.
    expect(
      deriveDeArrowToggleState(active, {
        showTitle: true,
        showThumbnail: true,
        failedThumbnailSrc: dearrowThumb,
      }).canToggle,
    ).toBe(false);

    // If the user switches to "Show original" and the original thumbnail fails,
    // toggle stays mounted AND synchronously stays mounted when flipping back to DeArrow
    // (because failedThumbnailSrc === origThumb !== dearrowThumb).
    dearrow.toggleShowOriginal('dQw4w9WgXcQ');
    const showingOriginal = dearrow.resolve({
      url: 'https://youtu.be/dQw4w9WgXcQ',
      originalTitle: 'Already Clean Title',
      originalThumbnailUrl: origThumb,
    });
    expect(
      deriveDeArrowToggleState(showingOriginal, {
        showTitle: true,
        showThumbnail: true,
        failedThumbnailSrc: origThumb,
      }),
    ).toEqual({
      canToggle: true,
      scope: 'thumbnail',
      summary: 'crowdsourced thumbnail',
    });

    // Flip back to DeArrow before child $effect clears failedThumbnailSrc: must STILL stay mounted!
    dearrow.toggleShowOriginal('dQw4w9WgXcQ');
    const backToDeArrow = dearrow.resolve({
      url: 'https://youtu.be/dQw4w9WgXcQ',
      originalTitle: 'Already Clean Title',
      originalThumbnailUrl: origThumb,
    });
    expect(
      deriveDeArrowToggleState(backToDeArrow, {
        showTitle: true,
        showThumbnail: true,
        failedThumbnailSrc: origThumb,
      }),
    ).toEqual({
      canToggle: true,
      scope: 'thumbnail',
      summary: 'crowdsourced thumbnail',
    });

    // Title-only surface (like BoardReaderPage) hides thumbnail-only override cleanly.
    expect(
      deriveDeArrowToggleState(backToDeArrow, {
        showTitle: true,
        showThumbnail: false,
      }).canToggle,
    ).toBe(false);
  });

  it('prefetchUrls batches uncached YouTube URLs so peekTitle resolves without mounting rows', async () => {
    const spy = vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
      entries: {
        dQw4w9WgXcQ: {
          video_id: 'dQw4w9WgXcQ',
          title: 'Rust Memory Model Benchmarks',
          title_is_original: false,
          thumbnail_timestamp: null,
          thumbnail_is_original: true,
          thumbnail_is_crowdsourced: false,
          thumbnail_url: null,
        },
      },
      failed_ids: [],
    });

    // Disabled store ignores prefetch requests cleanly
    dearrow.prefetchUrls(['https://www.youtube.com/watch?v=dQw4w9WgXcQ']);
    await vi.advanceTimersByTimeAsync(50);
    expect(spy).not.toHaveBeenCalled();

    dearrow.setEnabled(true);
    dearrow.prefetchUrls([
      null,
      undefined,
      'https://example.org/not-youtube',
      'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    ]);
    await vi.advanceTimersByTimeAsync(50);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(
      dearrow.peekTitle('https://www.youtube.com/watch?v=dQw4w9WgXcQ', 'SHOCKING CLICKBAIT!!!'),
    ).toBe('Rust Memory Model Benchmarks');

    // Repeat prefetch for already-cached video ID does not schedule another request
    dearrow.prefetchUrls(['https://www.youtube.com/watch?v=dQw4w9WgXcQ']);
    await vi.advanceTimersByTimeAsync(50);
    expect(spy).toHaveBeenCalledTimes(1);
  });

  it('resolveEntry supports both per-entry string overrides and id-keyed maps identically', () => {
    const entry = {
      id: 'entry-42',
      title: 'Raw Title',
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      thumbnail_url: 'https://cdn.example/thumb.jpg',
    };

    const fromStrings = dearrow.resolveEntry(entry, 'Plain Title', '<em>Plain Title</em>');
    const fromMaps = dearrow.resolveEntry(
      entry,
      { 'entry-42': 'Plain Title' },
      { 'entry-42': '<em>Plain Title</em>' },
    );
    expect(fromStrings).toEqual(fromMaps);
    expect(fromStrings.title).toBe('Plain Title');
    expect(fromStrings.titleHtml).toBe('<em>Plain Title</em>');
    expect(fromStrings.thumbnailUrl).toBe('https://cdn.example/thumb.jpg');

    const fallback = dearrow.resolveEntry(entry, undefined, undefined);
    expect(fallback.title).toBe('Raw Title');
    expect(fallback.titleHtml).toBeUndefined();
  });
});
