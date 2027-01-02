import { describe, expect, it, vi } from 'vitest';
import {
  DEFAULT_READER_FONT,
  MAX_READER_FONT,
  MIN_READER_FONT,
  READER_FONT_KEY,
  clampReaderFontSize,
  computeScrollProgress,
  handleReaderKeyDown,
  loadReaderFontSize,
  saveReaderFontSize,
} from './readerProgress';

function makeKeyEvent(
  key: string,
  opts: { metaKey?: boolean; ctrlKey?: boolean; altKey?: boolean; closestMatch?: boolean } = {},
) {
  const preventDefault = vi.fn();
  const target = {
    closest: () => (opts.closestMatch ? {} : null),
  } as unknown as EventTarget;
  return {
    key,
    metaKey: Boolean(opts.metaKey),
    ctrlKey: Boolean(opts.ctrlKey),
    altKey: Boolean(opts.altKey),
    target,
    preventDefault,
  };
}

describe('readerProgress utilities', () => {
  it('clamps, loads, and persists reader font sizes safely', () => {
    expect(clampReaderFontSize(-5)).toBe(MIN_READER_FONT);
    expect(clampReaderFontSize(99)).toBe(MAX_READER_FONT);
    expect(clampReaderFontSize(Number.NaN)).toBe(DEFAULT_READER_FONT);

    const store = new Map<string, string>();
    const storage = {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
    };

    expect(loadReaderFontSize(storage)).toBe(DEFAULT_READER_FONT);
    expect(saveReaderFontSize(3, storage)).toBe(3);
    expect(store.get(READER_FONT_KEY)).toBe('3');
    expect(loadReaderFontSize(storage)).toBe(3);

    store.set(READER_FONT_KEY, '999');
    expect(loadReaderFontSize(storage)).toBe(DEFAULT_READER_FONT);

    const brokenStorage = {
      getItem: () => {
        throw new Error('denied');
      },
      setItem: () => {
        throw new Error('denied');
      },
    };
    expect(loadReaderFontSize(brokenStorage)).toBe(DEFAULT_READER_FONT);
    expect(saveReaderFontSize(2, brokenStorage)).toBe(2);
  });

  it('computes scroll progress and detects short single-viewport pages', () => {
    expect(computeScrollProgress(0, 800, 800)).toEqual({
      maxScroll: 0,
      frac: 1,
      pct: 100,
      isShortPage: true,
    });
    expect(computeScrollProgress(0, 808, 800).isShortPage).toBe(true);
    expect(computeScrollProgress(500, 1800, 800)).toEqual({
      maxScroll: 1000,
      frac: 0.5,
      pct: 50,
      isShortPage: false,
    });
    expect(computeScrollProgress(1200, 1800, 800)).toEqual({
      maxScroll: 1000,
      frac: 1,
      pct: 100,
      isShortPage: false,
    });
  });

  it('routes reader keyboard shortcuts and respects prose-tools, modals, editable targets, and details escape', () => {
    const adjustFont = vi.fn();
    const onStar = vi.fn();
    const onQueue = vi.fn();
    const onDismiss = vi.fn();
    const onBack = vi.fn();
    const openExternal = vi.fn();
    let hasOpenDetails = true;

    const baseCtx = {
      modalOpen: false,
      showProseTools: true,
      adjustFont,
      onStar,
      onQueue,
      onDismiss,
      getDiscussionHref: () => 'https://news.ycombinator.com/item?id=1',
      onBack,
      openExternal,
      closeOpenDetails: () => {
        if (!hasOpenDetails) return false;
        hasOpenDetails = false;
        return true;
      },
    };

    const decEv = makeKeyEvent('[');
    expect(handleReaderKeyDown(decEv, baseCtx)).toBe(true);
    expect(adjustFont).toHaveBeenCalledWith(-1);
    expect(decEv.preventDefault).toHaveBeenCalledTimes(1);

    const incHiddenEv = makeKeyEvent(']');
    expect(handleReaderKeyDown(incHiddenEv, { ...baseCtx, showProseTools: false })).toBe(false);
    expect(adjustFont).toHaveBeenCalledTimes(1);

    expect(handleReaderKeyDown(makeKeyEvent('s'), baseCtx)).toBe(true);
    expect(onStar).toHaveBeenCalledTimes(1);

    expect(handleReaderKeyDown(makeKeyEvent('q'), baseCtx)).toBe(true);
    expect(onQueue).toHaveBeenCalledTimes(1);

    expect(handleReaderKeyDown(makeKeyEvent('e'), baseCtx)).toBe(true);
    expect(onDismiss).toHaveBeenCalledTimes(1);

    expect(handleReaderKeyDown(makeKeyEvent('d'), baseCtx)).toBe(true);
    expect(openExternal).toHaveBeenCalledWith('https://news.ycombinator.com/item?id=1');

    // First Escape closes open <details>, second navigates back
    expect(handleReaderKeyDown(makeKeyEvent('Escape'), baseCtx)).toBe(true);
    expect(onBack).not.toHaveBeenCalled();
    expect(handleReaderKeyDown(makeKeyEvent('Escape'), baseCtx)).toBe(true);
    expect(onBack).toHaveBeenCalledTimes(1);

    // Ignored when modal open, modifier pressed, or focus inside input
    expect(handleReaderKeyDown(makeKeyEvent('s'), { ...baseCtx, modalOpen: true })).toBe(false);
    expect(handleReaderKeyDown(makeKeyEvent('s', { ctrlKey: true }), baseCtx)).toBe(false);
    expect(handleReaderKeyDown(makeKeyEvent('s', { closestMatch: true }), baseCtx)).toBe(false);
    expect(onStar).toHaveBeenCalledTimes(1);
  });

  it('routes optional EPUB chapter navigation, search shortcut, and Escape closing search panel first', () => {
    const onPrevChapter = vi.fn();
    const onNextChapter = vi.fn();
    const onOpenSearch = vi.fn();
    const onBack = vi.fn();
    let searchOpen = true;

    const epubCtx = {
      modalOpen: false,
      showProseTools: true,
      adjustFont: vi.fn(),
      onStar: vi.fn(),
      onQueue: vi.fn(),
      onDismiss: vi.fn(),
      getDiscussionHref: () => null,
      onBack,
      onPrevChapter,
      onNextChapter,
      onOpenSearch,
      closeSearchPanel: () => {
        if (!searchOpen) return false;
        searchOpen = false;
        return true;
      },
      closeOpenDetails: () => false,
    };

    expect(handleReaderKeyDown(makeKeyEvent('p'), epubCtx)).toBe(true);
    expect(onPrevChapter).toHaveBeenCalledTimes(1);

    expect(handleReaderKeyDown(makeKeyEvent('n'), epubCtx)).toBe(true);
    expect(onNextChapter).toHaveBeenCalledTimes(1);

    expect(handleReaderKeyDown(makeKeyEvent('f'), epubCtx)).toBe(true);
    expect(onOpenSearch).toHaveBeenCalledTimes(1);

    // First Escape closes search panel instead of navigating back
    expect(handleReaderKeyDown(makeKeyEvent('Escape'), epubCtx)).toBe(true);
    expect(onBack).not.toHaveBeenCalled();

    // Second Escape navigates back
    expect(handleReaderKeyDown(makeKeyEvent('Escape'), epubCtx)).toBe(true);
    expect(onBack).toHaveBeenCalledTimes(1);
  });
});
