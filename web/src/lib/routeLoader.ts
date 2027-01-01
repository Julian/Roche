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

type ExpectedLazyRouteName = Exclude<RouteMatch['name'], 'login' | 'home' | 'not_found'>;
type AssertExactLazyRoutes =
  Exclude<ExpectedLazyRouteName, LazyRouteKey> extends never
    ? Exclude<LazyRouteKey, ExpectedLazyRouteName> extends never
      ? true
      : never
    : never;
const _EXHAUSTIVE_LAZY_ROUTES: AssertExactLazyRoutes = true;
void _EXHAUSTIVE_LAZY_ROUTES;

export type LazyRouteComponentsMap = {
  [K in LazyRouteKey]: Component<LazyRoutePropsMap[K]>;
};

export type RouteImporterMap<T extends Record<string, unknown>> = {
  [K in keyof T & string]: () => Promise<{ default: T[K] }>;
};

export interface RouteLoader<T extends Record<string, unknown>> {
  getCached<K extends keyof T & string>(key: K): T[K] | null;
  load<K extends keyof T & string>(key: K): Promise<T[K]>;
  clear(): void;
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

export function createRouteLoader<T extends Record<string, unknown>>(
  importers: RouteImporterMap<T>,
): RouteLoader<T> {
  const resolved = new Map<string, unknown>();
  const inFlight = new Map<string, Promise<unknown>>();

  return {
    getCached<K extends keyof T & string>(key: K): T[K] | null {
      return resolved.has(key) ? (resolved.get(key) as T[K]) : null;
    },

    load<K extends keyof T & string>(key: K): Promise<T[K]> {
      if (resolved.has(key)) return Promise.resolve(resolved.get(key) as T[K]);
      const existing = inFlight.get(key);
      if (existing) return existing as Promise<T[K]>;

      const importer = importers[key];
      if (!importer) return Promise.reject(new Error(`Unknown lazy route "${key}".`));

      let raw: Promise<{ default: T[K] }>;
      try {
        raw = importer();
      } catch (err) {
        return Promise.reject(err);
      }

      const pending = raw.then(
        (mod) => {
          const isCurrent = inFlight.get(key) === pending;
          if (isCurrent) inFlight.delete(key);
          if (!mod || mod.default == null) {
            throw new Error(`Route module "${key}" did not export a default component.`);
          }
          if (isCurrent) resolved.set(key, mod.default);
          return mod.default;
        },
        (err: unknown) => {
          if (inFlight.get(key) === pending) inFlight.delete(key);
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

export const routeLoader: RouteLoader<LazyRouteComponentsMap> = createRouteLoader({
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
});
