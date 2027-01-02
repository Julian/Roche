import { READER_AUTO_READ_THRESHOLD } from '../api/types';
import { shouldIgnoreGlobalShortcut } from './keyboard';

export const READER_FONT_KEY = 'roche_reader_font_v1';
export const MIN_READER_FONT = 0;
export const MAX_READER_FONT = 3;
export const DEFAULT_READER_FONT = 1;
export const READER_SHORT_DWELL_MS = 4_000;
export const READER_SHORT_PAGE_MAX_SCROLL = 8;
export const READER_AUTO_FINISH_FRAC = READER_AUTO_READ_THRESHOLD;

export function clampReaderFontSize(idx: number): number {
  if (!Number.isFinite(idx)) return DEFAULT_READER_FONT;
  return Math.max(MIN_READER_FONT, Math.min(MAX_READER_FONT, Math.round(idx)));
}

export function loadReaderFontSize(
  storage: Pick<Storage, 'getItem'> | null = typeof localStorage !== 'undefined'
    ? localStorage
    : null,
): number {
  if (!storage) return DEFAULT_READER_FONT;
  try {
    const saved = Number.parseInt(
      storage.getItem(READER_FONT_KEY) ?? String(DEFAULT_READER_FONT),
      10,
    );
    if (Number.isFinite(saved) && saved >= MIN_READER_FONT && saved <= MAX_READER_FONT) {
      return saved;
    }
  } catch {
    // Ignore storage access failures
  }
  return DEFAULT_READER_FONT;
}

export function saveReaderFontSize(
  idx: number,
  storage: Pick<Storage, 'setItem'> | null = typeof localStorage !== 'undefined'
    ? localStorage
    : null,
): number {
  const clamped = clampReaderFontSize(idx);
  if (storage) {
    try {
      storage.setItem(READER_FONT_KEY, String(clamped));
    } catch {
      // Ignore storage access failures
    }
  }
  return clamped;
}

export interface ScrollProgressSnapshot {
  maxScroll: number;
  frac: number;
  pct: number;
  isShortPage: boolean;
}

export function computeScrollProgress(
  scrollY: number,
  scrollHeight: number,
  innerHeight: number,
): ScrollProgressSnapshot {
  const maxScroll = Math.max(0, scrollHeight - innerHeight);
  const isShortPage = maxScroll <= READER_SHORT_PAGE_MAX_SCROLL;
  const frac = isShortPage ? 1 : Math.max(0, Math.min(1, scrollY / maxScroll));
  return {
    maxScroll,
    frac,
    pct: Math.round(frac * 100),
    isShortPage,
  };
}

export function readViewportScrollSnapshot(): ScrollProgressSnapshot {
  if (typeof document === 'undefined' || typeof window === 'undefined') {
    return { maxScroll: 0, frac: 0, pct: 0, isShortPage: false };
  }
  return computeScrollProgress(
    window.scrollY,
    document.documentElement.scrollHeight,
    window.innerHeight,
  );
}

export interface ReaderKeyDownContext {
  modalOpen: boolean;
  showProseTools: boolean;
  adjustFont: (delta: number) => void;
  onStar: () => void;
  onQueue: () => void;
  onDismiss: () => void;
  getDiscussionHref: () => string | null;
  onBack: () => void;
  onPrevChapter?: () => void;
  onNextChapter?: () => void;
  onOpenSearch?: () => void;
  closeSearchPanel?: () => boolean;
  openExternal?: (href: string) => void;
  closeOpenDetails?: () => boolean;
}

export function handleReaderKeyDown(
  e: Pick<KeyboardEvent, 'key' | 'metaKey' | 'ctrlKey' | 'altKey' | 'target' | 'preventDefault'>,
  ctx: ReaderKeyDownContext,
): boolean {
  if (shouldIgnoreGlobalShortcut(e, ctx.modalOpen)) return false;

  if (e.key === '[' && ctx.showProseTools) {
    e.preventDefault();
    ctx.adjustFont(-1);
    return true;
  }
  if (e.key === ']' && ctx.showProseTools) {
    e.preventDefault();
    ctx.adjustFont(1);
    return true;
  }
  if (e.key === 'p' && ctx.onPrevChapter) {
    e.preventDefault();
    ctx.onPrevChapter();
    return true;
  }
  if (e.key === 'n' && ctx.onNextChapter) {
    e.preventDefault();
    ctx.onNextChapter();
    return true;
  }
  if (e.key === 'f' && ctx.onOpenSearch) {
    e.preventDefault();
    ctx.onOpenSearch();
    return true;
  }
  if (e.key === 's') {
    e.preventDefault();
    ctx.onStar();
    return true;
  }
  if (e.key === 'q') {
    e.preventDefault();
    ctx.onQueue();
    return true;
  }
  if (e.key === 'e') {
    e.preventDefault();
    ctx.onDismiss();
    return true;
  }
  if (e.key === 'd') {
    const discHref = ctx.getDiscussionHref();
    if (discHref) {
      e.preventDefault();
      if (ctx.openExternal) {
        ctx.openExternal(discHref);
      } else if (typeof window !== 'undefined') {
        window.open(discHref, '_blank', 'noopener,noreferrer');
      }
      return true;
    }
    return false;
  }
  if (e.key === 'Escape') {
    if (ctx.closeSearchPanel?.()) {
      return true;
    }
    const closedDetails = ctx.closeOpenDetails
      ? ctx.closeOpenDetails()
      : (() => {
          if (typeof document === 'undefined') return false;
          const openDetails = document.querySelector('main details[open]');
          if (openDetails) {
            openDetails.removeAttribute('open');
            return true;
          }
          return false;
        })();
    if (!closedDetails) {
      ctx.onBack();
    }
    return true;
  }
  return false;
}
