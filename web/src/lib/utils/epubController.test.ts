import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { sendEpubProgressBeacon } from '../api/client';
import {
  READER_AUTO_READ_THRESHOLD,
  type EpubPackageResponse,
  type EpubRenderedChapter,
  type EpubSearchResponse,
} from '../api/types';
import { EpubReaderController, type EpubReaderApi } from './epubController.svelte';
import { MAX_NON_FINISH_PROGRESS } from './epubReader';
import { READER_SHORT_DWELL_MS, type ScrollProgressSnapshot } from './readerProgress';

function makePackageResponse(chapterCount = 3, weights?: number[]): EpubPackageResponse {
  const spine = Array.from({ length: chapterCount }, (_, index) => ({
    index,
    idref: `ch-${index}`,
    path: `OEBPS/ch${index}.xhtml`,
    media_type: 'application/xhtml+xml',
    linear: true,
  }));
  const toc = spine.map((s) => ({
    index: s.index,
    parent_index: null,
    depth: 0,
    label: `Chapter ${s.index + 1}`,
    href: s.path,
    spine_index: s.index,
    fragment: null,
  }));
  return {
    media_id: 'media-epub-1',
    package: {
      package_path: 'OEBPS/package.opf',
      metadata: {
        title: 'Test Novel',
        subtitle: null,
        authors: ['Jane Author'],
        contributors: [],
        description: null,
        publisher: null,
        language: 'en',
        published_at: null,
        release_year: 2025,
        isbn: null,
        identifiers: [],
        subjects: [],
        series_name: null,
        series_index: null,
        cover_path: null,
        cover_media_type: null,
        epub_version: 'epub3',
      },
      spine,
      toc,
      landmarks: {
        bodymatter_spine_index: 0,
        toc_spine_index: null,
        cover_spine_index: null,
      },
    },
    spine_weights: weights ?? Array.from({ length: chapterCount }, () => 1000),
    cover_media_id: 'media-cover-1',
  };
}

function makeChapter(spineIndex: number): EpubRenderedChapter {
  return {
    spine_index: spineIndex,
    path: `OEBPS/ch${spineIndex}.xhtml`,
    title: `Chapter ${spineIndex + 1}`,
    html: `<h1 id="prose-ch${spineIndex}">Chapter ${spineIndex + 1}</h1><p>Body text ${spineIndex}.</p>`,
    plain_char_count: 1000,
    word_count: 180,
    reading_minutes: 1,
  };
}

describe('EpubReaderController', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('loads package, restores fractional progress even if a stale fragment was saved, prefetches next chapter, and evicts LRU cache cleanly', async () => {
    const pkgResp = makePackageResponse(10);
    const epubChapter = vi.fn(async (_id: string, idx: number) => makeChapter(idx));
    const api: EpubReaderApi = {
      epubPackage: vi.fn(async () => pkgResp),
      epubChapter,
      epubSearch: vi.fn(async (): Promise<EpubSearchResponse> => ({ matches: [] })),
    };

    const scrollToY = vi.fn();
    const scrollToFragment = vi.fn(() => true);
    const sendProgress = vi.fn<typeof sendEpubProgressBeacon>(async () => {});
    const snap: ScrollProgressSnapshot = {
      maxScroll: 1000,
      frac: 0.85,
      pct: 85,
      isShortPage: false,
    };

    const ctrl = new EpubReaderController({
      api,
      afterUpdate: async () => {},
      getScrollSnapshot: () => snap,
      scrollToY,
      scrollToFragment,
      sendProgress,
    });

    // Saved chapter_progress = 0.85 WITH a stale footnote fragment must restore via 85% scroll, NOT snap back to fragment
    await ctrl.loadPackage('item-1', {
      spine_index: 1,
      chapter_progress: 0.85,
      fragment: 'prose-fn1',
    });
    await vi.advanceTimersByTimeAsync(0);

    expect(ctrl.activeSpineIndex).toBe(1);
    expect(scrollToY).toHaveBeenCalledWith(850, 'auto');
    expect(scrollToFragment).not.toHaveBeenCalled();
    expect(epubChapter).toHaveBeenCalledWith('item-1', 1, expect.any(AbortSignal));
    expect(epubChapter).toHaveBeenCalledWith('item-1', 2, expect.any(AbortSignal));
    expect(ctrl.cachedChapterCount).toBe(2);
    expect(sendProgress).not.toHaveBeenCalled();

    // Navigating to prefetched chapter 2 is served from cache
    const callsBefore = epubChapter.mock.calls.length;
    await ctrl.goToChapter(2);
    // Only prefetch of chapter 3 may be triggered; chapter 2 itself was cached
    expect(epubChapter.mock.calls.slice(callsBefore).some(([, idx]) => idx === 2)).toBe(false);

    // Visiting all 10 chapters caps LRU cache at 8
    for (let i = 3; i < 10; i += 1) {
      await ctrl.goToChapter(i);
      await vi.advanceTimersByTimeAsync(0);
    }
    expect(ctrl.cachedChapterCount).toBeLessThanOrEqual(8);

    ctrl.destroy();
  });

  it('intercepts internal EPUB links, ignores unmatched fragments, clears ephemeral footnotes on scroll, and restores Back location', async () => {
    const pkgResp = makePackageResponse(3);
    const api: EpubReaderApi = {
      epubPackage: vi.fn(async () => pkgResp),
      epubChapter: vi.fn(async (_id: string, idx: number) => makeChapter(idx)),
      epubSearch: vi.fn(async () => ({ matches: [] })),
    };

    const scrollToFragment = vi.fn((frag: string) => frag !== 'prose-missing');
    const scrollToY = vi.fn();
    const ctrl = new EpubReaderController({
      api,
      afterUpdate: async () => {},
      getScrollSnapshot: () => ({ maxScroll: 1000, frac: 0.25, pct: 25, isShortPage: false }),
      scrollToFragment,
      scrollToY,
      sendProgress: vi.fn(async () => {}),
    });

    await ctrl.loadPackage('item-1');
    vi.advanceTimersByTime(100);

    const makeClick = (href: string) => {
      const preventDefault = vi.fn();
      const anchor = { getAttribute: (name: string) => (name === 'href' ? href : null) };
      const ev = {
        defaultPrevented: false,
        metaKey: false,
        ctrlKey: false,
        shiftKey: false,
        altKey: false,
        target: { closest: () => anchor },
        preventDefault,
      } as unknown as MouseEvent;
      return { ev, preventDefault };
    };

    // External link is untouched
    const ext = makeClick('https://example.com/essay');
    expect(ctrl.handleProseClick(ext.ev)).toBe(false);
    expect(ext.preventDefault).not.toHaveBeenCalled();

    // Missing same-chapter fragment must not push jumpHistory
    const missing = makeClick('#prose-missing');
    expect(ctrl.handleProseClick(missing.ev)).toBe(true);
    expect(ctrl.canGoBack).toBe(false);

    // Valid same-chapter footnote jump
    const same = makeClick('#prose-fn1');
    expect(ctrl.handleProseClick(same.ev)).toBe(true);
    expect(scrollToFragment).toHaveBeenCalledWith('prose-fn1', 'smooth');
    expect(ctrl.canGoBack).toBe(true);
    expect(ctrl.activeFragment).toBe('prose-fn1');

    // Manual scrolling after smooth guard clears ephemeral footnote fragment
    vi.advanceTimersByTime(500);
    ctrl.handleScrollSnapshot({ maxScroll: 1000, frac: 0.6, pct: 60, isShortPage: false });
    expect(ctrl.activeFragment).toBeNull();

    // Cross-chapter link jump
    const cross = makeClick('#epub-spine-2--prose-endnote');
    expect(ctrl.handleProseClick(cross.ev)).toBe(true);
    await vi.advanceTimersByTimeAsync(0);
    expect(ctrl.activeSpineIndex).toBe(2);
    expect(scrollToFragment).toHaveBeenCalledWith('prose-endnote', 'auto');

    // Back jump restores previous chapter
    ctrl.goBackJump();
    await vi.advanceTimersByTimeAsync(0);
    expect(ctrl.activeSpineIndex).toBe(0);

    ctrl.destroy();
  });

  it('strictly clamps non-auto-finish progress saves below 0.98 and respects Undo auto-finish suppression', async () => {
    // 2 chapters where chapter 0 is 99% of book weight and chapter 1 is a 1% colophon
    const pkgResp = makePackageResponse(2, [9900, 100]);
    const api: EpubReaderApi = {
      epubPackage: vi.fn(async () => pkgResp),
      epubChapter: vi.fn(async (_id: string, idx: number) => makeChapter(idx)),
      epubSearch: vi.fn(async () => ({ matches: [] })),
    };

    const sendProgress = vi.fn<typeof sendEpubProgressBeacon>(async () => {});
    const onAutoFinish = vi.fn();
    let allowAutoFinish = true;
    let currentSnap: ScrollProgressSnapshot = {
      maxScroll: 1000,
      frac: 0,
      pct: 0,
      isShortPage: false,
    };

    const ctrl = new EpubReaderController({
      api,
      afterUpdate: async () => {},
      getScrollSnapshot: () => currentSnap,
      scrollToY: vi.fn(),
      sendProgress,
      canAutoFinish: () => allowAutoFinish,
      onAutoFinish,
      isDocumentVisible: () => true,
    });

    await ctrl.loadPackage('item-1');
    vi.advanceTimersByTime(100);

    // Chapter 0 at 99% -> raw weighted book progress is 0.9801 >= 0.98, MUST clamp below 0.98!
    currentSnap = { maxScroll: 1000, frac: 0.99, pct: 99, isShortPage: false };
    ctrl.handleScrollSnapshot(currentSnap);
    expect(onAutoFinish).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1300);

    expect(sendProgress).toHaveBeenCalledWith(
      'item-1',
      MAX_NON_FINISH_PROGRESS,
      { spine_index: 0, chapter_progress: 0.99, fragment: null },
      false,
    );
    expect(sendProgress.mock.calls[0]![1]).toBeLessThan(READER_AUTO_READ_THRESHOLD);

    // Move to final chapter (colophon) -> scrolling past 98% triggers explicit auto-finish
    currentSnap = { maxScroll: 1000, frac: 0, pct: 0, isShortPage: false };
    await ctrl.goToChapter(1);
    vi.advanceTimersByTime(100);

    currentSnap = { maxScroll: 1000, frac: 0.99, pct: 99, isShortPage: false };
    ctrl.handleScrollSnapshot(currentSnap);
    expect(onAutoFinish).toHaveBeenCalledTimes(1);

    // Simulate user clicking Undo -> canAutoFinish becomes false; further scroll must NOT re-trigger
    // auto-finish and must still clamp persisted progress strictly below 0.98
    allowAutoFinish = false;
    sendProgress.mockClear();
    currentSnap = { maxScroll: 1000, frac: 0.985, pct: 99, isShortPage: false };
    ctrl.handleScrollSnapshot(currentSnap);
    expect(onAutoFinish).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(1300);
    expect(sendProgress.mock.calls.every((call) => call[1] < READER_AUTO_READ_THRESHOLD)).toBe(
      true,
    );

    // Short last chapter schedules dwell timer instead of instant finish
    const onShortFinish = vi.fn();
    const shortCtrl = new EpubReaderController({
      api,
      afterUpdate: async () => {},
      getScrollSnapshot: () => ({ maxScroll: 0, frac: 1, pct: 100, isShortPage: true }),
      scrollToY: vi.fn(),
      sendProgress: vi.fn(async () => {}),
      onAutoFinish: onShortFinish,
      isDocumentVisible: () => true,
    });
    await shortCtrl.loadPackage('item-1', { spine_index: 1, chapter_progress: 0, fragment: null });
    expect(onShortFinish).not.toHaveBeenCalled();
    vi.advanceTimersByTime(READER_SHORT_DWELL_MS);
    expect(onShortFinish).toHaveBeenCalledTimes(1);

    ctrl.destroy();
    shortCtrl.destroy();
  });

  it('never flushes unloaded or failed chapters and ignores stale chapter/restore/search races', async () => {
    const pkgResp = makePackageResponse(3);
    let resolveSlowChapter!: (ch: EpubRenderedChapter) => void;
    const slowPromise = new Promise<EpubRenderedChapter>((resolve) => {
      resolveSlowChapter = resolve;
    });
    let failChapter2 = false;

    const epubChapter = vi.fn((_id: string, idx: number, signal?: AbortSignal) => {
      if (idx === 1 && !signal?.aborted) {
        return slowPromise;
      }
      if (idx === 2 && failChapter2) {
        return Promise.reject(new Error('Network offline'));
      }
      return Promise.resolve(makeChapter(idx));
    });

    const sendProgress = vi.fn<typeof sendEpubProgressBeacon>(async () => {});
    const scrollToY = vi.fn();
    const api: EpubReaderApi = {
      epubPackage: vi.fn(async () => pkgResp),
      epubChapter,
      epubSearch: vi.fn(async (_id: string, q: string) => ({
        matches: [
          {
            spine_index: 2,
            chapter_title: 'Chapter 3',
            snippet: `Match for ${q}`,
            char_offset: 142,
          },
          {
            spine_index: 2,
            chapter_title: 'Chapter 3',
            snippet: `Second match for ${q}`,
            char_offset: 890,
          },
        ],
      })),
    };

    const ctrl = new EpubReaderController({
      api,
      afterUpdate: async () => {},
      getScrollSnapshot: () => ({ maxScroll: 1000, frac: 0.4, pct: 40, isShortPage: false }),
      scrollToY,
      sendProgress,
    });

    await ctrl.loadPackage('item-1');
    vi.advanceTimersByTime(100);

    // Start slow load of chapter 1 -> flushProgress while loading must NOT persist spine_index=1!
    const nav1 = ctrl.goToChapter(1);
    sendProgress.mockClear();
    ctrl.flushProgress(true);
    expect(sendProgress).not.toHaveBeenCalled();

    // Immediately fail chapter 2 -> flushProgress while chapterError is set must NOT persist spine_index=2!
    failChapter2 = true;
    await ctrl.goToChapter(2);
    expect(ctrl.chapterError).toBeTruthy();
    sendProgress.mockClear();
    ctrl.flushProgress(true);
    expect(sendProgress).not.toHaveBeenCalled();

    // Resolve slow chapter 1 after chapter 2 failed -> must be ignored as stale!
    resolveSlowChapter(makeChapter(1));
    await nav1;
    expect(ctrl.activeSpineIndex).toBe(2);

    // Retry chapter 2 succeeds cleanly
    failChapter2 = false;
    await ctrl.retryCurrentChapter();
    expect(ctrl.chapterError).toBeNull();
    expect(ctrl.chapter?.spine_index).toBe(2);

    // Search jump must NOT call scrollToY(0) and must pass charOffset + monotonic seq for repeat hits!
    ctrl.openSearch();
    await ctrl.runSearch('whale');
    expect(ctrl.searchResults).toHaveLength(2);

    scrollToY.mockClear();
    ctrl.jumpToSearchMatch(ctrl.searchResults[0]!);
    await vi.advanceTimersByTimeAsync(0);
    expect(scrollToY).not.toHaveBeenCalledWith(0, expect.anything());
    expect(ctrl.activeSearchHighlight).toMatchObject({
      spineIndex: 2,
      query: 'whale',
      charOffset: 142,
    });
    const firstSeq = ctrl.activeSearchHighlight!.seq;

    // Clicking 2nd match in the SAME chapter increments seq with new charOffset and still avoids scrollToY(0)
    ctrl.jumpToSearchMatch(ctrl.searchResults[1]!);
    await vi.advanceTimersByTimeAsync(0);
    expect(scrollToY).not.toHaveBeenCalledWith(0, expect.anything());
    expect(ctrl.activeSearchHighlight).toMatchObject({
      spineIndex: 2,
      query: 'whale',
      charOffset: 890,
    });
    expect(ctrl.activeSearchHighlight!.seq).toBeGreaterThan(firstSeq);

    expect(ctrl.closeSearch()).toBe(true);
    expect(ctrl.activeSearchHighlight).toBeNull();
    ctrl.destroy();
  });

  it('handles empty spine and supports retryPackage after transient package error', async () => {
    let attempt = 0;
    const api: EpubReaderApi = {
      epubPackage: vi.fn(async () => {
        attempt += 1;
        if (attempt === 1) throw new Error('Server busy');
        return makePackageResponse(0);
      }),
      epubChapter: vi.fn(async (_id: string, idx: number) => makeChapter(idx)),
      epubSearch: vi.fn(async () => ({ matches: [] })),
    };

    const ctrl = new EpubReaderController({
      api,
      afterUpdate: async () => {},
      getScrollSnapshot: () => ({ maxScroll: 0, frac: 0, pct: 0, isShortPage: true }),
      scrollToY: vi.fn(),
      sendProgress: vi.fn(async () => {}),
    });

    await ctrl.loadPackage('item-empty');
    expect(ctrl.errorMsg).toBeTruthy();

    await ctrl.retryPackage();
    expect(ctrl.errorMsg).toBeNull();
    expect(ctrl.chapterError).toContain('no readable chapters');
    ctrl.destroy();
  });
});
