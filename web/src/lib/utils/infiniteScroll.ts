import type { Attachment } from 'svelte/attachments';

export const MAX_CONSECUTIVE_ZERO_FRESH_PAGES = 2;

export interface AutoLoadMoreGuardInput {
  hasMore: boolean;
  loading: boolean;
  loadingMore: boolean;
  failed: boolean;
  consecutiveZeroFresh: number;
  disabled?: boolean;
}

/**
 * Pure guard for scroll-triggered pagination sentinels.
 * Prevents duplicate concurrent fetches, tight retry loops on errors,
 * and infinite spinning if the server returns only already-loaded items.
 */
export function shouldAutoLoadMore(input: AutoLoadMoreGuardInput): boolean {
  if (input.disabled) return false;
  if (!input.hasMore || input.loading || input.loadingMore) return false;
  if (input.failed) return false;
  if (input.consecutiveZeroFresh >= MAX_CONSECUTIVE_ZERO_FRESH_PAGES) return false;
  return true;
}

/**
 * Computes the next 1-based DB page to request for an append-on-scroll stream.
 *
 * Uses `loadedCount` so locally dismissed items (which shrink the server's
 * matching result set) pull the shifted-in items without skipping any, while
 * `minNextPage` advances past pages that returned zero fresh items (e.g. when
 * newly polled items arrived at the top of the stream).
 */
export function computeNextInboxPage(input: {
  loadedCount: number;
  perPage: number;
  minNextPage: number;
}): number {
  const safePerPage = Math.max(1, Math.floor(input.perPage));
  const safeLoaded = Math.max(0, Math.floor(input.loadedCount));
  const offsetBasedPage = Math.floor(safeLoaded / safePerPage) + 1;
  return Math.max(1, offsetBasedPage, Math.floor(input.minNextPage));
}

/**
 * Deduplicates and appends incoming items onto an existing list while skipping
 * any IDs already present or locally removed while the fetch was in flight.
 * Preserves the original array reference when no fresh items are added.
 */
export function mergeAppendItems<T>(
  existing: T[],
  incoming: readonly T[],
  getId: (item: T) => string,
  excludedIds?: ReadonlySet<string>,
): { items: T[]; fresh: T[] } {
  const seen = new Set<string>();
  for (const item of existing) {
    seen.add(getId(item));
  }
  const fresh: T[] = [];
  for (const item of incoming) {
    const id = getId(item);
    if (seen.has(id) || excludedIds?.has(id)) continue;
    seen.add(id);
    fresh.push(item);
  }
  return {
    items: fresh.length > 0 ? [...existing, ...fresh] : existing,
    fresh,
  };
}

/**
 * Computes a page-1 reload window that preserves the user's scrolled list
 * (clamped to the server's max `per_page`) during in-place refreshes.
 */
export function computeReloadWindowPerPage(
  loadedCount: number,
  perPage: number,
  maxPerPage = 200,
): number {
  const safePerPage = Math.max(1, Math.floor(perPage));
  const safeMax = Math.max(safePerPage, Math.floor(maxPerPage));
  const safeLoaded = Math.max(0, Math.floor(loadedCount));
  const rounded = Math.ceil(safeLoaded / safePerPage) * safePerPage;
  return Math.min(safeMax, Math.max(safePerPage, rounded));
}

export interface AdvancePaginationInput {
  freshCount: number;
  hasMore: boolean;
  requestedPage: number;
  minNextPage: number;
  consecutiveZeroFresh: number;
  hadConcurrentRemoval?: boolean;
  advanceMinNextPage?: boolean;
}

/**
 * Updates `minNextPage` and `consecutiveZeroFresh` after merging a paginated batch.
 */
export function advancePaginationState(input: AdvancePaginationInput): {
  minNextPage: number;
  consecutiveZeroFresh: number;
} {
  const shouldAdvancePage = input.advanceMinNextPage ?? true;
  if (input.freshCount > 0) {
    const nextMinPage = shouldAdvancePage
      ? input.hadConcurrentRemoval
        ? Math.max(1, input.requestedPage - 1)
        : Math.max(input.minNextPage, input.requestedPage)
      : input.minNextPage;
    return { minNextPage: nextMinPage, consecutiveZeroFresh: 0 };
  }
  if (input.hasMore) {
    const nextMinPage = shouldAdvancePage
      ? input.hadConcurrentRemoval
        ? Math.max(1, input.requestedPage - 1)
        : Math.max(input.minNextPage, input.requestedPage + 1)
      : input.minNextPage;
    return {
      minNextPage: nextMinPage,
      consecutiveZeroFresh: input.consecutiveZeroFresh + 1,
    };
  }
  return { minNextPage: 1, consecutiveZeroFresh: 0 };
}

export interface ObserveIntersectionParams {
  enabled: boolean;
  onIntersect: () => void;
  rootMargin?: string;
  reobserveKey?: unknown;
}

/**
 * Svelte attachment that observes a sentinel element with IntersectionObserver while `enabled`
 * is true, disconnecting immediately upon intersection and re-observing whenever reactive params
 * (`enabled`, `rootMargin`, or `reobserveKey`) change.
 */
export function observeIntersection(
  params: ObserveIntersectionParams,
): Attachment<HTMLElement> {
  const { enabled, rootMargin = '320px 0px', reobserveKey, onIntersect } = params;
  void reobserveKey;
  return (node) => {
    if (!enabled || typeof IntersectionObserver === 'undefined') {
      return undefined;
    }
    let observer: IntersectionObserver | null = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) {
          observer?.disconnect();
          observer = null;
          onIntersect();
        }
      },
      { rootMargin },
    );
    observer.observe(node);
    return () => {
      observer?.disconnect();
      observer = null;
    };
  };
}
