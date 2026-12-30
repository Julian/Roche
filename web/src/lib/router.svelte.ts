// Lightweight History API router built with Svelte 5 runes.

import { WANT_TO_READ_COLLECTION_ID } from './api/types';
import { classifyReturnTo, safeDecodeSegment } from './returnTo';
import { confirmDialog } from './stores/confirm.svelte';
import { confirmDiscardBeforeNavigate, hasAnyUnsavedChanges } from './utils/unsavedChanges';

export type NavSection =
  | 'home'
  | 'boards'
  | 'starred'
  | 'feeds'
  | 'lists'
  | 'queue'
  | 'diary'
  | null;

export type PathRouteMatch =
  | { name: 'login' }
  | { name: 'home' }
  | { name: 'search' }
  | { name: 'feeds' }
  | { name: 'reader'; id: string }
  | { name: 'boards'; boardId: string | null }
  | { name: 'board_reader'; boardId: string; externalId: string }
  | { name: 'lists' }
  | { name: 'list_detail'; slug: string }
  | { name: 'entry_detail'; id: string }
  | { name: 'diary' }
  | { name: 'queue' }
  | { name: 'rank'; slug: string }
  | { name: 'not_found'; path: string };

export type RouteMatch = PathRouteMatch & { query: URLSearchParams };

export function canonicalizePath(pathname: string): string {
  const clean = pathname.length > 1 ? pathname.replace(/\/+$/, '') : pathname;
  if (clean === '/inbox') return '/';
  if (clean === '/starred') return '/lists/starred';
  if (clean === '/rank') return '/lists';
  return pathname;
}

export function matchPath(pathname: string): PathRouteMatch {
  const clean = pathname.length > 1 ? pathname.replace(/\/+$/, '') : pathname;

  if (clean === '/' || clean === '' || clean === '/inbox') return { name: 'home' };
  if (clean === '/login') return { name: 'login' };
  if (clean === '/search') return { name: 'search' };
  if (clean === '/starred') return { name: 'list_detail', slug: 'starred' };
  if (clean === '/feeds') return { name: 'feeds' };
  if (clean === '/boards') return { name: 'boards', boardId: null };
  if (clean === '/lists') return { name: 'lists' };
  if (clean === '/diary') return { name: 'diary' };
  if (clean === '/queue') return { name: 'queue' };
  if (clean === '/rank') return { name: 'lists' };

  const parts = clean.split('/').filter(Boolean);
  if (parts[0] === 'reader' && parts.length === 2 && parts[1]) {
    return { name: 'reader', id: safeDecodeSegment(parts[1]) };
  }
  if (parts[0] === 'boards' && parts.length === 2 && parts[1]) {
    return { name: 'boards', boardId: safeDecodeSegment(parts[1]) };
  }
  if (parts[0] === 'boards' && parts.length === 4 && parts[1] && parts[2] === 'read' && parts[3]) {
    return {
      name: 'board_reader',
      boardId: safeDecodeSegment(parts[1]),
      externalId: safeDecodeSegment(parts[3]),
    };
  }
  if (parts[0] === 'lists' && parts.length === 2 && parts[1]) {
    return { name: 'list_detail', slug: safeDecodeSegment(parts[1]) };
  }
  if (parts[0] === 'entries' && parts.length === 2 && parts[1]) {
    return { name: 'entry_detail', id: safeDecodeSegment(parts[1]) };
  }
  if (parts[0] === 'rank' && parts.length === 2 && parts[1]) {
    return { name: 'rank', slug: safeDecodeSegment(parts[1]) };
  }

  return { name: 'not_found', path: clean };
}

export function matchRoute(pathname: string, search: string): RouteMatch {
  return { ...matchPath(pathname), query: new URLSearchParams(search) };
}

function navSectionForReturnTo(
  rawReturnTo: string | null,
  fallback: NavSection,
  depth = 0,
): NavSection {
  if (!rawReturnTo || depth > 4) return fallback;
  const match = classifyReturnTo(rawReturnTo);
  switch (match.kind) {
    case 'home':
      return 'home';
    case 'boards':
    case 'board_reader':
      return 'boards';
    case 'queue':
      return 'queue';
    case 'diary':
      return 'diary';
    case 'starred':
      return 'starred';
    case 'lists':
    case 'list_detail':
      return 'lists';
    case 'reader': {
      const qIdx = rawReturnTo.indexOf('?');
      if (qIdx >= 0) {
        const inner = new URLSearchParams(rawReturnTo.slice(qIdx + 1)).get('return_to');
        if (inner) return navSectionForReturnTo(inner, fallback, depth + 1);
      }
      return fallback;
    }
    default:
      return fallback;
  }
}

export function activeNavForRoute(route: RouteMatch): NavSection {
  switch (route.name) {
    case 'home':
      return 'home';
    case 'boards':
    case 'board_reader':
      return 'boards';
    case 'feeds':
      return 'feeds';
    case 'lists':
      return 'lists';
    case 'entry_detail':
      return navSectionForReturnTo(route.query.get('return_to'), 'lists');
    case 'list_detail':
      return route.slug === 'starred' ? 'starred' : 'lists';
    case 'diary':
      return 'diary';
    case 'queue':
      return 'queue';
    case 'rank': {
      const slugLower = route.slug.trim().toLowerCase();
      return route.query.get('want') === 'true' ||
        slugLower === 'queue' ||
        slugLower.startsWith('want:') ||
        slugLower === WANT_TO_READ_COLLECTION_ID
        ? 'queue'
        : 'lists';
    }
    case 'reader':
      return navSectionForReturnTo(route.query.get('return_to'), 'home');
    case 'search':
    case 'login':
    case 'not_found':
      return null;
  }
}

const DEFAULT_SCROLL_RESTORE_TIMEOUT_MS = 2_500;
const SCROLL_INTERRUPT_KEYS = new Set([
  'ArrowUp',
  'ArrowDown',
  'PageUp',
  'PageDown',
  'Home',
  'End',
  ' ',
]);

export interface ScrollRestoreEnvironment {
  getMaxScroll: () => number;
  scrollTo: (top: number) => void;
  scheduleFrame: (cb: () => void) => number;
  cancelFrame: (id: number) => void;
  setTimeoutFn: (cb: () => void, ms: number) => ReturnType<typeof setTimeout>;
  clearTimeoutFn: (id: ReturnType<typeof setTimeout>) => void;
  observeLayout?: (onChange: () => void) => () => void;
  observeUserInterrupt?: (onInterrupt: () => void) => () => void;
  timeoutMs?: number;
}

function defaultScrollRestoreEnv(): ScrollRestoreEnvironment {
  return {
    getMaxScroll: () => Math.max(0, document.documentElement.scrollHeight - window.innerHeight),
    scrollTo: (top) => window.scrollTo({ top, behavior: 'auto' }),
    scheduleFrame: (cb) => requestAnimationFrame(cb),
    cancelFrame: (id) => cancelAnimationFrame(id),
    setTimeoutFn: (cb, ms) => setTimeout(cb, ms),
    clearTimeoutFn: (id) => clearTimeout(id),
    observeLayout: (onChange) => {
      const cleanups: Array<() => void> = [];
      if (typeof ResizeObserver !== 'undefined') {
        const ro = new ResizeObserver(onChange);
        ro.observe(document.documentElement);
        if (document.body) ro.observe(document.body);
        cleanups.push(() => ro.disconnect());
      } else if (typeof MutationObserver !== 'undefined' && document.body) {
        const mo = new MutationObserver(onChange);
        mo.observe(document.body, { childList: true, subtree: true });
        cleanups.push(() => mo.disconnect());
      }
      return () => {
        for (const fn of cleanups) fn();
      };
    },
    observeUserInterrupt: (onInterrupt) => {
      const onKeyDown = (e: KeyboardEvent) => {
        if (SCROLL_INTERRUPT_KEYS.has(e.key)) {
          onInterrupt();
        }
      };
      const opts: AddEventListenerOptions = { passive: true };
      window.addEventListener('wheel', onInterrupt, opts);
      window.addEventListener('touchstart', onInterrupt, opts);
      window.addEventListener('pointerdown', onInterrupt, opts);
      window.addEventListener('keydown', onKeyDown);
      return () => {
        window.removeEventListener('wheel', onInterrupt);
        window.removeEventListener('touchstart', onInterrupt);
        window.removeEventListener('pointerdown', onInterrupt);
        window.removeEventListener('keydown', onKeyDown);
      };
    },
  };
}

/**
 * Restores `targetY` after `popstate`, waiting for lazy route chunks and async page data
 * to expand document height rather than clamping to 0 on the first frame. Cancels cleanly
 * on user scroll input, subsequent navigation, or timeout.
 */
export function restoreScrollPosition(
  targetY: number,
  env: ScrollRestoreEnvironment = defaultScrollRestoreEnv(),
): () => void {
  if (!Number.isFinite(targetY) || targetY <= 0) {
    const frameId = env.scheduleFrame(() => env.scrollTo(0));
    return () => env.cancelFrame(frameId);
  }

  let settled = false;
  let frameId: number | null = null;
  let timerId: ReturnType<typeof setTimeout> | null = null;
  let stopLayout: (() => void) | null = null;
  let stopInterrupt: (() => void) | null = null;

  const cleanup = () => {
    if (frameId !== null) {
      env.cancelFrame(frameId);
      frameId = null;
    }
    if (timerId !== null) {
      env.clearTimeoutFn(timerId);
      timerId = null;
    }
    stopLayout?.();
    stopLayout = null;
    stopInterrupt?.();
    stopInterrupt = null;
  };

  const cancel = () => {
    if (settled) return;
    settled = true;
    cleanup();
  };

  const attempt = (): boolean => {
    if (settled) return true;
    const maxScroll = Math.max(0, env.getMaxScroll());
    if (maxScroll >= targetY) {
      settled = true;
      cleanup();
      env.scrollTo(targetY);
      return true;
    }
    return false;
  };

  frameId = env.scheduleFrame(() => {
    frameId = null;
    if (attempt()) return;
    stopLayout = env.observeLayout?.(() => {
      attempt();
    }) ?? null;
    if (settled) {
      cleanup();
      return;
    }
    stopInterrupt = env.observeUserInterrupt?.(cancel) ?? null;
    if (settled) {
      cleanup();
      return;
    }
    timerId = env.setTimeoutFn(() => {
      timerId = null;
      if (settled) return;
      const maxScroll = Math.max(0, env.getMaxScroll());
      settled = true;
      cleanup();
      if (maxScroll > 0) {
        env.scrollTo(Math.min(targetY, maxScroll));
      }
    }, env.timeoutMs ?? DEFAULT_SCROLL_RESTORE_TIMEOUT_MS);
  });

  return cancel;
}

class RouterStore {
  pathname = $state(typeof window !== 'undefined' ? window.location.pathname : '/');
  search = $state(typeof window !== 'undefined' ? window.location.search : '');
  navVersion = $state(0);
  #lastPathKey: string | null = null;
  #lastPathMatch: PathRouteMatch | null = null;
  /** Path-only route match (`pathname` without `search`), stable across `replaceSearch()` calls. */
  pathRoute = $derived.by((): PathRouteMatch => {
    const currentPath = this.pathname;
    if (this.#lastPathKey === currentPath && this.#lastPathMatch !== null) {
      return this.#lastPathMatch;
    }
    const next = matchPath(currentPath);
    this.#lastPathKey = currentPath;
    this.#lastPathMatch = next;
    return next;
  });
  route = $derived<RouteMatch>({ ...this.pathRoute, query: new URLSearchParams(this.search) });
  activeNav = $derived(activeNavForRoute(this.route));
  fullPath = $derived(`${this.pathname}${this.search}`);
  #initialized = false;
  #cancelScrollRestore: (() => void) | null = null;

  #abortScrollRestore(): void {
    this.#cancelScrollRestore?.();
    this.#cancelScrollRestore = null;
  }

  init(): void {
    if (this.#initialized || typeof window === 'undefined') return;
    this.#initialized = true;

    if ('scrollRestoration' in window.history) {
      try {
        window.history.scrollRestoration = 'manual';
      } catch {
        // Ignore restricted history environments
      }
    }

    // Canonicalize legacy redirect aliases on initial load.
    const canonical = canonicalizePath(window.location.pathname);
    if (canonical !== window.location.pathname) {
      window.history.replaceState(null, '', `${canonical}${window.location.search}${window.location.hash}`);
      this.#syncFromWindow();
    }

    window.addEventListener('popstate', (event: PopStateEvent) => {
      confirmDialog.reset();
      this.#abortScrollRestore();
      this.#syncFromWindow();
      const savedY =
        event.state && typeof (event.state as { scrollY?: unknown }).scrollY === 'number'
          ? (event.state as { scrollY: number }).scrollY
          : null;
      if (savedY !== null) {
        this.#cancelScrollRestore = restoreScrollPosition(savedY);
      }
    });

    // Global delegated click interception for internal SPA links.
    document.addEventListener('click', (event: MouseEvent) => {
      if (
        event.defaultPrevented ||
        event.button !== 0 ||
        event.metaKey ||
        event.ctrlKey ||
        event.shiftKey ||
        event.altKey
      ) {
        return;
      }
      const target = event.target as HTMLElement | null;
      const anchor = target?.closest('a[href]') as HTMLAnchorElement | null;
      if (!anchor) return;
      if (
        anchor.target &&
        anchor.target !== '_self'
      ) {
        return;
      }
      if (anchor.hasAttribute('download') || anchor.getAttribute('data-native-nav') === '1') {
        return;
      }
      const rawHref = anchor.getAttribute('href');
      if (!rawHref || rawHref.startsWith('#') || rawHref.startsWith('mailto:') || rawHref.startsWith('tel:')) {
        return;
      }
      let parsed: URL;
      try {
        parsed = new URL(anchor.href, window.location.origin);
      } catch {
        return;
      }
      if (parsed.origin !== window.location.origin) return;
      if (parsed.pathname.startsWith('/api/') || parsed.pathname.startsWith('/assets/')) return;
      // Same-page hash jump: let browser handle natively.
      if (
        parsed.pathname === window.location.pathname &&
        parsed.search === window.location.search &&
        parsed.hash
      ) {
        return;
      }
      event.preventDefault();
      const dest = parsed.pathname + parsed.search + parsed.hash;
      if (hasAnyUnsavedChanges()) {
        void confirmDiscardBeforeNavigate().then((ok) => {
          if (ok) {
            this.navigate(dest);
          }
        });
        return;
      }
      this.navigate(dest);
    });
  }

  #syncFromWindow(): void {
    this.pathname = window.location.pathname;
    this.search = window.location.search;
    this.navVersion += 1;
  }

  navigate(to: string, opts: { replace?: boolean; preserveScroll?: boolean } = {}): void {
    if (typeof window === 'undefined') return;
    confirmDialog.reset();
    this.#abortScrollRestore();
    let parsed: URL;
    try {
      parsed = new URL(to, window.location.origin);
    } catch {
      return;
    }
    const nextPath = canonicalizePath(parsed.pathname);
    const nextUrl = `${nextPath}${parsed.search}${parsed.hash}`;
    const currentUrl = `${window.location.pathname}${window.location.search}${window.location.hash}`;

    if (opts.replace || nextUrl === currentUrl) {
      window.history.replaceState({ scrollY: window.scrollY }, '', nextUrl);
    } else {
      // Save current scroll position into the departing entry before pushing.
      try {
        window.history.replaceState({ scrollY: window.scrollY }, '', currentUrl);
      } catch {
        // Ignore SecurityError on exotic origins
      }
      window.history.pushState({ scrollY: 0 }, '', nextUrl);
    }
    this.#syncFromWindow();

    if (!opts.preserveScroll) {
      if (parsed.hash) {
        const targetId = parsed.hash.slice(1);
        const tryScroll = () => {
          const el = document.getElementById(targetId);
          if (el) {
            el.scrollIntoView();
            return true;
          }
          return false;
        };
        if (!tryScroll()) {
          requestAnimationFrame(() => {
            if (!tryScroll()) {
              window.scrollTo({ top: 0, behavior: 'auto' });
            }
          });
        }
        return;
      }
      window.scrollTo({ top: 0, behavior: 'auto' });
    }
  }

  replaceSearch(params: URLSearchParams): void {
    const q = params.toString();
    const nextSearch = q ? `?${q}` : '';
    if (nextSearch === this.search) return;
    if (typeof window !== 'undefined') {
      const next = q ? `${this.pathname}?${q}` : this.pathname;
      try {
        window.history.replaceState(window.history.state, '', next);
      } catch {
        // Ignore history restrictions on exotic origins
      }
    }
    this.search = nextSearch;
  }

  setTitle(pageTitle: string | null): void {
    if (typeof document === 'undefined') return;
    const clean = pageTitle ? pageTitle.trim() : '';
    document.title = clean && clean !== 'Roche' ? `${clean} — Roche` : 'Roche';
  }
}

export const router = new RouterStore();
