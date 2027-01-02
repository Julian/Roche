import { afterEach, describe, expect, it, vi } from 'vitest';
import { READER_SHORT_DWELL_MS, type ScrollProgressSnapshot } from './readerProgress';
import { ReaderDwellController } from './readerDwell.svelte';

function makeController(
  overrides: {
    snapshot?: () => ScrollProgressSnapshot;
    visible?: () => boolean;
    canAutoTrackScroll?: () => boolean;
    hasDwellContent?: () => boolean;
    onAutoFinish?: () => void;
    onScrollFraction?: (frac: number, maxScroll: number) => void;
    onFlushProgress?: (keepalive: boolean) => void;
  } = {},
) {
  const onAutoFinish = overrides.onAutoFinish ?? vi.fn();
  const onScrollFraction = overrides.onScrollFraction ?? vi.fn();
  const onFlushProgress = overrides.onFlushProgress ?? vi.fn();
  const store = new Map<string, string>();
  const storage = {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => {
      store.set(k, v);
    },
  };
  const ctrl = new ReaderDwellController({
    showProseTools: () => true,
    canAutoTrackScroll: overrides.canAutoTrackScroll ?? (() => true),
    hasDwellContent: overrides.hasDwellContent ?? (() => true),
    onAutoFinish,
    onScrollFraction,
    onFlushProgress,
    onStar: vi.fn(),
    onQueue: vi.fn(),
    onDismiss: vi.fn(),
    onBack: vi.fn(),
    getScrollSnapshot:
      overrides.snapshot ?? (() => ({ maxScroll: 1000, frac: 0.4, pct: 40, isShortPage: false })),
    isDocumentVisible: overrides.visible ?? (() => true),
    storage,
  });
  return { ctrl, onAutoFinish, onScrollFraction, onFlushProgress, store };
}

describe('ReaderDwellController', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('tracks scroll progress, triggers auto-finish at 98%, and reports intermediate fractions', () => {
    let snap: ScrollProgressSnapshot = { maxScroll: 1000, frac: 0.42, pct: 42, isShortPage: false };
    const { ctrl, onAutoFinish, onScrollFraction } = makeController({ snapshot: () => snap });

    ctrl.handleScroll();
    expect(ctrl.readPct).toBe(42);
    expect(onScrollFraction).toHaveBeenCalledWith(0.42, 1000);
    expect(onAutoFinish).not.toHaveBeenCalled();

    snap = { maxScroll: 1000, frac: 0.99, pct: 99, isShortPage: false };
    ctrl.handleScroll();
    expect(ctrl.readPct).toBe(99);
    expect(onAutoFinish).toHaveBeenCalledTimes(1);

    ctrl.resetReadPct();
    expect(ctrl.readPct).toBe(0);
    expect(ctrl.recomputeReadPct()).toBe(1000);
    expect(ctrl.readPct).toBe(99);
  });

  it('auto-finishes short pages after dwell when visible and cancels cleanly on clear/destroy', () => {
    vi.useFakeTimers();
    let visible = true;
    const { ctrl, onAutoFinish, onFlushProgress } = makeController({
      snapshot: () => ({ maxScroll: 0, frac: 1, pct: 100, isShortPage: true }),
      visible: () => visible,
    });

    // Hidden tab must not auto-finish
    visible = false;
    ctrl.scheduleShortDwell();
    vi.advanceTimersByTime(READER_SHORT_DWELL_MS);
    expect(onAutoFinish).not.toHaveBeenCalled();

    // Visible short page triggers auto-finish after dwell duration
    visible = true;
    ctrl.scheduleShortDwell();
    vi.advanceTimersByTime(READER_SHORT_DWELL_MS - 1);
    expect(onAutoFinish).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(onAutoFinish).toHaveBeenCalledTimes(1);

    // Clearing or destroying prevents pending dwell callback and flushes progress
    ctrl.scheduleShortDwell();
    ctrl.clearShortDwell();
    vi.advanceTimersByTime(READER_SHORT_DWELL_MS);
    expect(onAutoFinish).toHaveBeenCalledTimes(1);

    ctrl.scheduleShortDwell();
    ctrl.destroy();
    expect(onFlushProgress).toHaveBeenCalledWith(true);
    vi.advanceTimersByTime(READER_SHORT_DWELL_MS);
    expect(onAutoFinish).toHaveBeenCalledTimes(1);
  });

  it('clamps font size adjustments within bounds', () => {
    const { ctrl } = makeController();
    ctrl.adjustFont(10);
    expect(ctrl.fontSizeIdx).toBe(3);
    ctrl.adjustFont(-10);
    expect(ctrl.fontSizeIdx).toBe(0);
  });

  it('gates EPUB chapter shortcuts behind hasChapterNav and skips readPct mutation during EPUB scroll', () => {
    let epubActive = false;
    const onScrollSnapshot = vi.fn();
    const onPrevChapter = vi.fn();
    const onNextChapter = vi.fn();
    const onOpenSearch = vi.fn();
    const ctrl = new ReaderDwellController({
      showProseTools: () => true,
      canAutoTrackScroll: () => !epubActive,
      hasDwellContent: () => false,
      onAutoFinish: vi.fn(),
      onScrollSnapshot,
      onStar: vi.fn(),
      onQueue: vi.fn(),
      onDismiss: vi.fn(),
      onBack: vi.fn(),
      hasChapterNav: () => epubActive,
      onPrevChapter,
      onNextChapter,
      onOpenSearch,
      getScrollSnapshot: () => ({ maxScroll: 1000, frac: 0.6, pct: 60, isShortPage: false }),
      isDocumentVisible: () => true,
    });

    const makeEv = (key: string) =>
      ({
        key,
        metaKey: false,
        ctrlKey: false,
        altKey: false,
        target: { closest: () => null },
        preventDefault: vi.fn(),
      }) as unknown as KeyboardEvent;

    // When hasChapterNav is false, p/n/f must not fire
    ctrl.handleKeyDown(makeEv('n'));
    ctrl.handleKeyDown(makeEv('p'));
    ctrl.handleKeyDown(makeEv('f'));
    expect(onNextChapter).not.toHaveBeenCalled();
    expect(onPrevChapter).not.toHaveBeenCalled();
    expect(onOpenSearch).not.toHaveBeenCalled();

    // When hasChapterNav is true, p/n/f route cleanly and scroll forwards snapshot without mutating readPct
    epubActive = true;
    ctrl.handleKeyDown(makeEv('n'));
    ctrl.handleKeyDown(makeEv('p'));
    ctrl.handleKeyDown(makeEv('f'));
    expect(onNextChapter).toHaveBeenCalledTimes(1);
    expect(onPrevChapter).toHaveBeenCalledTimes(1);
    expect(onOpenSearch).toHaveBeenCalledTimes(1);

    ctrl.readPct = 12;
    ctrl.handleScroll();
    expect(ctrl.readPct).toBe(12);
    expect(onScrollSnapshot).toHaveBeenCalledWith({
      maxScroll: 1000,
      frac: 0.6,
      pct: 60,
      isShortPage: false,
    });
  });
});
