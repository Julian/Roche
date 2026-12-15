import type { Component } from 'svelte';
import type { RouteMatch } from './router.svelte';

export interface LazyRoutePropsMap {
  search: Record<string, never>;
  feeds: Record<string, never>;
  reader: { id: string };
  boards: { boardId: string | null };
  board_reader: { boardId: string; externalId: string };
  lists: Record<string, never>;
  list_detail: { slug: string };
  entry_detail: { id: string };
  diary: Record<string, never>;
  queue: Record<string, never>;
  rank: { slug: string };
}

export type LazyRouteKey = keyof LazyRoutePropsMap;

type NonLazyRouteName = 'login' | 'home' | 'not_found';
type ExpectedLazyRouteName = Exclude<RouteMatch['name'], NonLazyRouteName>;
type AssertExactLazyRoutes = Exclude<ExpectedLazyRouteName, LazyRouteKey> extends never
  ? Exclude<LazyRouteKey, ExpectedLazyRouteName> extends never
    ? true
    : never
  : never;
const _EXHAUSTIVE_LAZY_ROUTES: AssertExactLazyRoutes = true;
void _EXHAUSTIVE_LAZY_ROUTES;

export type LazyRouteComponent<K extends LazyRouteKey> = Component<LazyRoutePropsMap[K]>;

export type LazyRouteComponentsMap = {
  [K in LazyRouteKey]: LazyRouteComponent<K>;
};

export type ModuleImporter<TComponent> = () => Promise<{ default: TComponent }>;

export type RouteImporterMap<TComponents extends Record<string, unknown>> = {
  [K in keyof TComponents & string]: ModuleImporter<TComponents[K]>;
};

export interface RouteLoader<TComponents extends Record<string, unknown>> {
  /** Synchronously returns a previously loaded component, or null if not yet cached. */
  getCached<K extends keyof TComponents & string>(key: K): TComponents[K] | null;
  /** Returns true when the component for `key` is already resolved in memory. */
  isCached(key: keyof TComponents & string): boolean;
  /**
   * Loads the component for `key`:
   * - Returns immediately from the in-memory cache when already loaded.
   * - Coalesces concurrent loads for the same `key` onto one in-flight Promise.
   * - Clears failed promises from the in-flight map so a subsequent retry re-runs `import()`.
   */
  load<K extends keyof TComponents & string>(key: K): Promise<TComponents[K]>;
  /** Clears cached and in-flight entries (primarily for tests). */
  clear(): void;
}

export type RouteLoadState<TComponent, TKey extends string = string> =
  | { status: 'ready'; key: TKey; component: TComponent; error: null }
  | { status: 'loading'; key: TKey; component: null; error: null }
  | { status: 'error'; key: TKey; component: null; error: string };

export interface RouteLoadController<TComponents extends Record<string, unknown>> {
  /** Activates `key`, emitting synchronously if cached or guarding async resolution against stale navigations. */
  activate<K extends keyof TComponents & string>(key: K): Promise<TComponents[K] | null>;
  /** Re-attempts loading the currently active route key after a failure. */
  retry(): Promise<TComponents[keyof TComponents & string] | null>;
  /** Returns the latest load state snapshot. */
  getState(): RouteLoadState<TComponents[keyof TComponents & string], keyof TComponents & string> | null;
  /** Invalidates any in-flight resolution so post-unmount callbacks are ignored. */
  dispose(): void;
}

export const DEFAULT_ROUTE_LOAD_ERROR =
  'This page could not be loaded. Check your connection and try again.';

const DYNAMIC_IMPORT_NETWORK_RE =
  /failed to fetch dynamically imported module|importing a module script failed|error loading dynamically imported module/i;

export function formatRouteLoadError(err: unknown): string {
  if (err instanceof Error) {
    const message = err.message.trim();
    if (message && !DYNAMIC_IMPORT_NETWORK_RE.test(message) && message.length <= 160) {
      return message;
    }
  }
  return DEFAULT_ROUTE_LOAD_ERROR;
}

export function createRouteLoader<TComponents extends Record<string, unknown>>(
  importers: RouteImporterMap<TComponents>,
): RouteLoader<TComponents> {
  const resolved = new Map<string, unknown>();
  const inFlight = new Map<string, Promise<unknown>>();

  return {
    getCached<K extends keyof TComponents & string>(key: K): TComponents[K] | null {
      return resolved.has(key) ? (resolved.get(key) as TComponents[K]) : null;
    },

    isCached(key: keyof TComponents & string): boolean {
      return resolved.has(key);
    },

    load<K extends keyof TComponents & string>(key: K): Promise<TComponents[K]> {
      if (resolved.has(key)) {
        return Promise.resolve(resolved.get(key) as TComponents[K]);
      }

      const existing = inFlight.get(key);
      if (existing) {
        return existing as Promise<TComponents[K]>;
      }

      const importer = importers[key];
      if (!importer) {
        return Promise.reject(new Error(`Unknown lazy route "${key}".`));
      }

      let rawPromise: Promise<{ default: TComponents[K] }>;
      try {
        rawPromise = importer();
      } catch (err) {
        return Promise.reject(err);
      }

      const pending = rawPromise.then(
        (mod) => {
          const isCurrent = inFlight.get(key) === pending;
          if (isCurrent) {
            inFlight.delete(key);
          }
          if (!mod || mod.default == null) {
            throw new Error(`Route module "${key}" did not export a default component.`);
          }
          if (isCurrent) {
            resolved.set(key, mod.default);
          }
          return mod.default;
        },
        (err: unknown) => {
          if (inFlight.get(key) === pending) {
            inFlight.delete(key);
          }
          throw err;
        },
      );

      inFlight.set(key, pending);
      return pending;
    },

    clear(): void {
      resolved.clear();
      inFlight.clear();
    },
  };
}

export function createRouteLoadController<TComponents extends Record<string, unknown>>(
  loader: RouteLoader<TComponents>,
  onStateChange?: (
    state: RouteLoadState<TComponents[keyof TComponents & string], keyof TComponents & string>,
  ) => void,
): RouteLoadController<TComponents> {
  type Key = keyof TComponents & string;
  type AnyComp = TComponents[Key];

  let generation = 0;
  let activeKey: Key | null = null;
  let disposed = false;
  let state: RouteLoadState<AnyComp, Key> | null = null;

  function emit(next: RouteLoadState<AnyComp, Key>): void {
    state = next;
    onStateChange?.(next);
  }

  function activate<K extends Key>(key: K): Promise<TComponents[K] | null> {
    if (disposed) {
      return Promise.resolve(null);
    }

    const myGeneration = ++generation;
    activeKey = key;

    const cached = loader.getCached(key);
    if (cached !== null) {
      emit({ status: 'ready', key, component: cached, error: null });
      return Promise.resolve(cached);
    }

    emit({ status: 'loading', key, component: null, error: null });

    return loader.load(key).then(
      (component) => {
        if (disposed || generation !== myGeneration || activeKey !== key) {
          return null;
        }
        emit({ status: 'ready', key, component, error: null });
        return component;
      },
      (err: unknown) => {
        if (disposed || generation !== myGeneration || activeKey !== key) {
          return null;
        }
        emit({ status: 'error', key, component: null, error: formatRouteLoadError(err) });
        return null;
      },
    );
  }

  return {
    activate,

    retry(): Promise<AnyComp | null> {
      if (disposed || activeKey === null) {
        return Promise.resolve(null);
      }
      return activate(activeKey);
    },

    getState(): RouteLoadState<AnyComp, Key> | null {
      return state;
    },

    dispose(): void {
      disposed = true;
      generation += 1;
    },
  };
}

export const LAZY_ROUTE_KEYS: readonly LazyRouteKey[] = [
  'search',
  'feeds',
  'reader',
  'boards',
  'board_reader',
  'lists',
  'list_detail',
  'entry_detail',
  'diary',
  'queue',
  'rank',
] as const;

const LAZY_ROUTE_IMPORTERS: RouteImporterMap<LazyRouteComponentsMap> = {
  search: () => import('../routes/SearchPage.svelte'),
  feeds: () => import('../routes/FeedsPage.svelte'),
  reader: () => import('../routes/ReaderPage.svelte'),
  boards: () => import('../routes/BoardsPage.svelte'),
  board_reader: () => import('../routes/BoardReaderPage.svelte'),
  lists: () => import('../routes/ListsPage.svelte'),
  list_detail: () => import('../routes/ListDetailPage.svelte'),
  entry_detail: () => import('../routes/EntryDetailPage.svelte'),
  diary: () => import('../routes/DiaryPage.svelte'),
  queue: () => import('../routes/QueuePage.svelte'),
  rank: () => import('../routes/RankPage.svelte'),
};

export const routeLoader: RouteLoader<LazyRouteComponentsMap> =
  createRouteLoader(LAZY_ROUTE_IMPORTERS);
