import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MAX_CONSECUTIVE_ZERO_FRESH_PAGES,
  advancePaginationState,
  computeNextInboxPage,
  computeReloadWindowPerPage,
  mergeAppendItems,
  observeIntersection,
  shouldAutoLoadMore,
} from './infiniteScroll';

describe('infiniteScroll helpers', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('guards scroll-triggered pagination against loading, errors, disabled state, and zero-fresh spin', () => {
    const base = {
      hasMore: true,
      loading: false,
      loadingMore: false,
      failed: false,
      consecutiveZeroFresh: 0,
    };

    expect(shouldAutoLoadMore(base)).toBe(true);
    expect(shouldAutoLoadMore({ ...base, disabled: false })).toBe(true);
    expect(shouldAutoLoadMore({ ...base, disabled: true })).toBe(false);
    expect(shouldAutoLoadMore({ ...base, hasMore: false })).toBe(false);
    expect(shouldAutoLoadMore({ ...base, loading: true })).toBe(false);
    expect(shouldAutoLoadMore({ ...base, loadingMore: true })).toBe(false);
    expect(shouldAutoLoadMore({ ...base, failed: true })).toBe(false);
    expect(shouldAutoLoadMore({ ...base, consecutiveZeroFresh: 1 })).toBe(true);
    expect(
      shouldAutoLoadMore({ ...base, consecutiveZeroFresh: MAX_CONSECUTIVE_ZERO_FRESH_PAGES }),
    ).toBe(false);
    expect(
      shouldAutoLoadMore({ ...base, consecutiveZeroFresh: MAX_CONSECUTIVE_ZERO_FRESH_PAGES + 3 }),
    ).toBe(false);
  });

  it('computes the next inbox page cleanly across normal scroll, dismissals, right-drift, and clamps', () => {
    // Normal 40-item pages and boundaries
    expect(computeNextInboxPage({ loadedCount: 39, perPage: 40, minNextPage: 1 })).toBe(1);
    expect(computeNextInboxPage({ loadedCount: 40, perPage: 40, minNextPage: 1 })).toBe(2);
    expect(computeNextInboxPage({ loadedCount: 41, perPage: 40, minNextPage: 1 })).toBe(2);
    expect(computeNextInboxPage({ loadedCount: 80, perPage: 40, minNextPage: 1 })).toBe(3);

    // 10 items dismissed from page 1 -> re-fetch page 1 so shifted-in items #41..#50 are not skipped
    expect(computeNextInboxPage({ loadedCount: 30, perPage: 40, minNextPage: 1 })).toBe(1);

    // All items on page 1 cleared -> re-fetch page 1
    expect(computeNextInboxPage({ loadedCount: 0, perPage: 40, minNextPage: 1 })).toBe(1);

    // 5 items dismissed out of 80 -> re-fetch page 2 to pick up shifted-in items
    expect(computeNextInboxPage({ loadedCount: 75, perPage: 40, minNextPage: 1 })).toBe(2);

    // Boards ?q= initial 90-item load -> page 4 with 30-item pages (skips redundant pages 2-3)
    expect(computeNextInboxPage({ loadedCount: 90, perPage: 30, minNextPage: 1 })).toBe(4);

    // Right-drift: previous fetch returned 0 fresh items, minNextPage advances past it
    expect(computeNextInboxPage({ loadedCount: 40, perPage: 40, minNextPage: 3 })).toBe(3);

    // Defensive clamps against invalid inputs
    expect(computeNextInboxPage({ loadedCount: -5, perPage: 0, minNextPage: 0 })).toBe(1);
  });

  it('deduplicates appended items, filters locally removed IDs, and preserves identity on zero fresh', () => {
    const existing = [{ id: 'a' }, { id: 'b' }];
    const incoming = [{ id: 'b' }, { id: 'c' }, { id: 'd' }, { id: 'c' }, { id: 'e' }];
    const excluded = new Set(['d']);

    const merged = mergeAppendItems(existing, incoming, (x) => x.id, excluded);
    expect(merged.fresh).toEqual([{ id: 'c' }, { id: 'e' }]);
    expect(merged.items).toEqual([{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'e' }]);

    // Without excludedIds
    const withoutExcluded = mergeAppendItems(existing, [{ id: 'b' }, { id: 'f' }], (x) => x.id);
    expect(withoutExcluded.fresh).toEqual([{ id: 'f' }]);
    expect(withoutExcluded.items).toEqual([{ id: 'a' }, { id: 'b' }, { id: 'f' }]);

    // Zero fresh items preserves original array reference
    const noFresh = mergeAppendItems(existing, [{ id: 'a' }, { id: 'b' }], (x) => x.id);
    expect(noFresh.fresh).toEqual([]);
    expect(noFresh.items).toBe(existing);
  });

  it('computes a clamped reload window that preserves scrolled stream length', () => {
    expect(computeReloadWindowPerPage(0, 40)).toBe(40);
    expect(computeReloadWindowPerPage(-10, 40)).toBe(40);
    expect(computeReloadWindowPerPage(25, 40)).toBe(40);
    expect(computeReloadWindowPerPage(40, 40)).toBe(40);
    expect(computeReloadWindowPerPage(75, 40)).toBe(80);
    expect(computeReloadWindowPerPage(240, 40)).toBe(200);
    expect(computeReloadWindowPerPage(240, 40, 120)).toBe(120);
  });

  it('advances minNextPage and consecutiveZeroFresh consistently across fresh, zero-fresh, removal, and end states', () => {
    expect(
      advancePaginationState({
        freshCount: 12,
        hasMore: true,
        requestedPage: 2,
        minNextPage: 1,
        consecutiveZeroFresh: 1,
      }),
    ).toEqual({ minNextPage: 2, consecutiveZeroFresh: 0 });

    expect(
      advancePaginationState({
        freshCount: 12,
        hasMore: true,
        requestedPage: 3,
        minNextPage: 2,
        consecutiveZeroFresh: 0,
        hadConcurrentRemoval: true,
      }),
    ).toEqual({ minNextPage: 2, consecutiveZeroFresh: 0 });

    expect(
      advancePaginationState({
        freshCount: 0,
        hasMore: true,
        requestedPage: 2,
        minNextPage: 2,
        consecutiveZeroFresh: 0,
      }),
    ).toEqual({ minNextPage: 3, consecutiveZeroFresh: 1 });

    expect(
      advancePaginationState({
        freshCount: 0,
        hasMore: false,
        requestedPage: 4,
        minNextPage: 4,
        consecutiveZeroFresh: 1,
      }),
    ).toEqual({ minNextPage: 1, consecutiveZeroFresh: 0 });

    expect(
      advancePaginationState({
        freshCount: 0,
        hasMore: true,
        requestedPage: 2,
        minNextPage: 1,
        consecutiveZeroFresh: 0,
        advanceMinNextPage: false,
      }),
    ).toEqual({ minNextPage: 1, consecutiveZeroFresh: 1 });
  });

  it('observes sentinel intersection once per enabled cycle and re-observes on reobserveKey updates', () => {
    type Cb = (entries: Array<{ isIntersecting: boolean }>) => void;
    const instances: Array<{
      cb: Cb;
      observe: ReturnType<typeof vi.fn>;
      disconnect: ReturnType<typeof vi.fn>;
    }> = [];

    class MockIntersectionObserver {
      observe = vi.fn();
      disconnect = vi.fn();
      cb: Cb;
      constructor(cb: Cb) {
        this.cb = cb;
        instances.push(this);
      }
    }

    vi.stubGlobal('IntersectionObserver', MockIntersectionObserver);
    const node = {} as HTMLElement;
    const onIntersect = vi.fn();

    const cleanup1 = observeIntersection({
      enabled: true,
      rootMargin: '320px 0px',
      reobserveKey: 0,
      onIntersect,
    })(node);
    expect(instances).toHaveLength(1);
    expect(instances[0]?.observe).toHaveBeenCalledWith(node);

    // Intersecting disconnects and invokes callback
    instances[0]?.cb([{ isIntersecting: true }]);
    expect(instances[0]?.disconnect).toHaveBeenCalledTimes(1);
    expect(onIntersect).toHaveBeenCalledTimes(1);

    // Re-attaching with a new reobserveKey while enabled sets up a fresh observer
    cleanup1?.();
    const cleanup2 = observeIntersection({
      enabled: true,
      rootMargin: '320px 0px',
      reobserveKey: 1,
      onIntersect,
    })(node);
    expect(instances).toHaveLength(2);

    // Cleaning up and re-attaching while disabled disconnects without creating a new observer
    cleanup2?.();
    expect(instances[1]?.disconnect).toHaveBeenCalledTimes(1);
    const cleanup3 = observeIntersection({
      enabled: false,
      rootMargin: '320px 0px',
      reobserveKey: 1,
      onIntersect,
    })(node);
    expect(instances).toHaveLength(2);
    expect(cleanup3).toBeUndefined();
  });
});
