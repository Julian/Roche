import { toast } from '../stores/toast.svelte';
import {
  advancePaginationState,
  computeNextInboxPage,
  shouldAutoLoadMore,
} from './infiniteScroll';
import { createRouteFetch, type RouteFetch } from './routeFetch.svelte';

export interface InfinitePagerConfig {
  perPage: number;
  fallbackError: string;
  itemLabelSingular: string;
  itemLabelPlural: string;
  endLabel: string;
}

export interface InfinitePageOutcome {
  freshCount: number;
  hasMore: boolean;
  requestedPage?: number;
  advanceMinNextPage?: boolean;
}

export interface LoadMoreParams {
  manual?: boolean;
  allowWhenNoMore?: boolean;
  hasMore: boolean;
  loading: boolean;
  loadedCount?: number;
  isStaleExtra?: () => boolean;
  run: (ctx: {
    requestedPage: number;
    signal: AbortSignal;
    isStale: () => boolean;
  }) => Promise<InfinitePageOutcome | null>;
}

class InfinitePager {
  #config: InfinitePagerConfig;
  #loadMoreFetch: RouteFetch;
  #epoch = 0;
  #removalVersion = 0;
  #minNextPage = 1;

  readonly excludedIds = new Set<string>();
  failed = $state(false);
  consecutiveZeroFresh = $state(0);
  statusAnnouncement = $state('');

  constructor(config: InfinitePagerConfig) {
    this.#config = config;
    this.#loadMoreFetch = createRouteFetch({ fallbackError: config.fallbackError });
  }

  get loadingMore(): boolean {
    return this.#loadMoreFetch.loading;
  }

  get epoch(): number {
    return this.#epoch;
  }

  reset(): number {
    this.#loadMoreFetch.reset();
    this.failed = false;
    this.#minNextPage = 1;
    this.consecutiveZeroFresh = 0;
    this.statusAnnouncement = '';
    this.excludedIds.clear();
    this.#epoch += 1;
    return this.#epoch;
  }

  isStale(expectedEpoch: number): boolean {
    return this.#epoch !== expectedEpoch;
  }

  markExcluded(id: string): void {
    this.excludedIds.add(id);
    this.#removalVersion += 1;
    this.#minNextPage = 1;
  }

  clearExcluded(): void {
    this.excludedIds.clear();
  }

  nextPage(loadedCount: number): number {
    return computeNextInboxPage({
      loadedCount,
      perPage: this.#config.perPage,
      minNextPage: this.#minNextPage,
    });
  }

  canAutoLoad(opts: { hasMore: boolean; loading: boolean; disabled?: boolean }): boolean {
    return shouldAutoLoadMore({
      hasMore: opts.hasMore,
      loading: opts.loading,
      loadingMore: this.loadingMore,
      failed: this.failed,
      consecutiveZeroFresh: this.consecutiveZeroFresh,
      disabled: opts.disabled,
    });
  }

  async loadMore(
    params: LoadMoreParams,
  ): Promise<{ freshCount: number; completed: boolean }> {
    const manual = Boolean(params.manual);
    if (params.loading || this.loadingMore) return { freshCount: 0, completed: false };
    if (!params.hasMore && !(manual && params.allowWhenNoMore)) {
      return { freshCount: 0, completed: false };
    }
    if (manual) {
      this.failed = false;
      this.consecutiveZeroFresh = 0;
    }

    const expectedEpoch = this.#epoch;
    const removalsAtStart = this.#removalVersion;
    const checkStale = () => this.#epoch !== expectedEpoch || Boolean(params.isStaleExtra?.());
    const initialRequestedPage = this.nextPage(params.loadedCount ?? 0);

    let result = { freshCount: 0, completed: false };
    await this.#loadMoreFetch.run(
      (signal) =>
        params.run({
          requestedPage: initialRequestedPage,
          signal,
          isStale: checkStale,
        }),
      {
        onSuccess: (outcome) => {
          if (!outcome || checkStale()) return;
          this.failed = false;
          const nextPageState = advancePaginationState({
            freshCount: outcome.freshCount,
            hasMore: outcome.hasMore,
            requestedPage: outcome.requestedPage ?? initialRequestedPage,
            minNextPage: this.#minNextPage,
            consecutiveZeroFresh: this.consecutiveZeroFresh,
            hadConcurrentRemoval: this.#removalVersion > removalsAtStart,
            advanceMinNextPage: outcome.advanceMinNextPage,
          });
          this.#minNextPage = nextPageState.minNextPage;
          this.consecutiveZeroFresh = nextPageState.consecutiveZeroFresh;

          if (outcome.freshCount > 0) {
            const noun =
              outcome.freshCount === 1
                ? this.#config.itemLabelSingular
                : this.#config.itemLabelPlural;
            this.statusAnnouncement = outcome.hasMore
              ? `Loaded ${outcome.freshCount} more ${noun}.`
              : `Loaded ${outcome.freshCount} more ${noun}. ${this.#config.endLabel}`;
          } else if (!outcome.hasMore) {
            this.statusAnnouncement = this.#config.endLabel;
          }
          result = { freshCount: outcome.freshCount, completed: true };
        },
        onError: (_err, msg) => {
          if (!checkStale()) {
            this.failed = true;
            toast.show(msg, { isError: true });
          }
          return false;
        },
      },
    );
    return result;
  }
}

export function createInfinitePager(config: InfinitePagerConfig): InfinitePager {
  return new InfinitePager(config);
}
