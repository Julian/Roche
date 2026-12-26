import {
  WANT_TO_READ_SLUG,
  type CollectionSummary,
  type EntryKind,
  type Feed,
  type FeedType,
  type TierLetter,
} from '../api/types';
import { shouldIgnoreGlobalShortcut } from './keyboard';
import { isUsableArtworkUrl } from './urlSecurity';

export type ViewMode = 'list' | 'grid';
export type ArtworkAspect = 'square' | 'portrait' | 'landscape';
export type WebGridVariant = 'default' | 'feeds' | 'stream';
export type WebTileDensity = 'regular' | 'compact' | 'micro';

export interface ViewModeConfig {
  mode: ViewMode;
  showLabels: boolean;
  columns: number | null;
}

export interface ViewModeOverride {
  mode?: ViewMode;
  showLabels?: boolean;
  columns?: number;
}

export const MIN_GRID_COLUMNS = 1;
export const MAX_GRID_COLUMNS = 12;
export const VIEW_MODE_STORAGE_PREFIX = 'roche_view_mode_v1:';

const MODE_TOKEN_PREFIX = 'm:';
const LABELS_TOKEN_PREFIX = 'l:';
const COLUMNS_TOKEN_PREFIX = 'c:';

const ENTRY_KIND_SET: ReadonlySet<EntryKind> = new Set<EntryKind>([
  'article',
  'paper',
  'video',
  'podcast_episode',
  'song',
  'movie',
  'book',
  'game',
  'album',
  'tv',
  'artist',
  'podcast',
  'publication',
  'channel',
  'collection',
]);

const FLEXIBLE_KIND_ALIASES: Readonly<Record<string, EntryKind>> = {
  // Wire values & system list slugs & display labels
  movie: 'movie',
  movies: 'movie',
  film: 'movie',
  films: 'movie',
  tv: 'tv',
  show: 'tv',
  shows: 'tv',
  series: 'tv',
  album: 'album',
  albums: 'album',
  artist: 'artist',
  artists: 'artist',
  song: 'song',
  songs: 'song',
  track: 'song',
  tracks: 'song',
  book: 'book',
  books: 'book',
  podcast: 'podcast',
  podcasts: 'podcast',
  podcast_show: 'podcast',
  podcast_shows: 'podcast',
  podcast_episode: 'podcast_episode',
  podcast_episodes: 'podcast_episode',
  episode: 'podcast_episode',
  episodes: 'podcast_episode',
  game: 'game',
  games: 'game',
  article: 'article',
  articles: 'article',
  paper: 'paper',
  papers: 'paper',
  video: 'video',
  videos: 'video',
  channel: 'channel',
  channels: 'channel',
  publication: 'publication',
  publications: 'publication',
  blog: 'publication',
  blogs: 'publication',
  collection: 'collection',
  collections: 'collection',
  list: 'collection',
  lists: 'collection',
};

const TIER_ORDER: ReadonlyArray<TierLetter> = ['S', 'A', 'B', 'C', 'D'];

export function clampGridColumns(raw: number): number {
  const rounded = Math.round(raw);
  if (!Number.isFinite(rounded)) return MIN_GRID_COLUMNS;
  return Math.max(MIN_GRID_COLUMNS, Math.min(MAX_GRID_COLUMNS, rounded));
}

export function parseGridColumns(raw: string | null | undefined): number | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const parsed = Number.parseInt(trimmed, 10);
  if (parsed < MIN_GRID_COLUMNS || parsed > MAX_GRID_COLUMNS) return null;
  return parsed;
}

export function parseShowLabelsParam(raw: string | null | undefined): boolean | null {
  if (!raw) return null;
  const norm = raw.trim().toLowerCase();
  if (norm === '1' || norm === 'true' || norm === 'on') return true;
  if (norm === '0' || norm === 'false' || norm === 'off') return false;
  return null;
}

export function nextViewMode(current: ViewMode): ViewMode {
  return current === 'list' ? 'grid' : 'list';
}

function normalizeViewOverride(
  override: ViewModeOverride | null | undefined,
): ViewModeOverride | null {
  if (!override) return null;
  const normalized: ViewModeOverride = {};
  if (override.mode === 'list' || override.mode === 'grid') {
    normalized.mode = override.mode;
  }
  if (typeof override.showLabels === 'boolean') {
    normalized.showLabels = override.showLabels;
  }
  if (typeof override.columns === 'number' && Number.isFinite(override.columns)) {
    normalized.columns = clampGridColumns(override.columns);
  }
  return Object.keys(normalized).length > 0 ? normalized : null;
}

export function encodeViewOverride(override: ViewModeOverride | null | undefined): string {
  const norm = normalizeViewOverride(override);
  if (!norm) return '';
  const parts: string[] = [];
  if (norm.mode !== undefined) parts.push(`${MODE_TOKEN_PREFIX}${norm.mode}`);
  if (norm.showLabels !== undefined) {
    parts.push(`${LABELS_TOKEN_PREFIX}${norm.showLabels ? '1' : '0'}`);
  }
  if (norm.columns !== undefined) parts.push(`${COLUMNS_TOKEN_PREFIX}${norm.columns}`);
  return parts.join(',');
}

export function decodeViewOverride(raw: string | null | undefined): ViewModeOverride | null {
  const clean = raw?.trim().toLowerCase() ?? '';
  if (!clean) return null;
  if (clean === 'list') return { mode: 'list' };
  if (clean === 'grid') return { mode: 'grid', showLabels: true };
  if (clean === 'gallery') return { mode: 'grid', showLabels: false };

  let mode: ViewMode | undefined;
  let explicitLabels: boolean | undefined;
  let legacyGalleryLabels = false;
  let columns: number | undefined;
  for (const part of clean.split(',')) {
    const token = part.trim();
    if (token.startsWith(MODE_TOKEN_PREFIX)) {
      const val = token.slice(MODE_TOKEN_PREFIX.length);
      if (val === 'gallery') {
        mode = 'grid';
        legacyGalleryLabels = true;
      } else if (val === 'list' || val === 'grid') {
        mode = val;
        legacyGalleryLabels = false;
      }
    } else if (token.startsWith(LABELS_TOKEN_PREFIX)) {
      const parsed = parseShowLabelsParam(token.slice(LABELS_TOKEN_PREFIX.length));
      if (parsed !== null) explicitLabels = parsed;
    } else if (token.startsWith(COLUMNS_TOKEN_PREFIX)) {
      const parsed = parseGridColumns(token.slice(COLUMNS_TOKEN_PREFIX.length));
      if (parsed !== null) columns = parsed;
    }
  }
  const showLabels = explicitLabels !== undefined ? explicitLabels : legacyGalleryLabels ? false : undefined;
  return normalizeViewOverride({ mode, showLabels, columns });
}

/** Parses URL query parameters (`?view=list|grid|gallery`, optional `?labels=0|1`, `?cols=1..12`). */
export function parseUrlViewOverride(query: URLSearchParams): ViewModeOverride | null {
  const rawView = query.get('view')?.trim().toLowerCase() ?? '';
  const override: ViewModeOverride = {};
  if (rawView === 'list') {
    override.mode = 'list';
  } else if (rawView === 'grid') {
    override.mode = 'grid';
  } else if (rawView === 'gallery') {
    override.mode = 'grid';
    override.showLabels = false;
  }

  const parsedLabels = parseShowLabelsParam(query.get('labels'));
  if (parsedLabels !== null) {
    override.showLabels = parsedLabels;
  }

  const parsedCols = parseGridColumns(query.get('cols'));
  if (parsedCols !== null) {
    override.columns = parsedCols;
  }

  return normalizeViewOverride(override);
}

export function resolveViewConfig(opts: {
  urlOverride?: ViewModeOverride | null;
  savedOverride?: ViewModeOverride | null;
  defaultConfig: ViewModeConfig;
}): ViewModeConfig {
  const url = normalizeViewOverride(opts.urlOverride);
  const saved = normalizeViewOverride(opts.savedOverride);
  return {
    mode: url?.mode ?? saved?.mode ?? opts.defaultConfig.mode,
    showLabels: url?.showLabels ?? saved?.showLabels ?? opts.defaultConfig.showLabels,
    columns: url?.columns ?? saved?.columns ?? opts.defaultConfig.columns,
  };
}

export function pruneViewOverride(
  override: ViewModeOverride | null | undefined,
  defaultConfig: ViewModeConfig,
  defaultColumns: number | null = null,
): ViewModeOverride | null {
  const norm = normalizeViewOverride(override);
  if (!norm) return null;
  const next: ViewModeOverride = { ...norm };
  if (next.mode === defaultConfig.mode) delete next.mode;
  if (next.showLabels === defaultConfig.showLabels) delete next.showLabels;
  if (defaultColumns !== null && next.columns === defaultColumns) delete next.columns;
  return normalizeViewOverride(next);
}

export function updateOverrideMode(
  current: ViewModeOverride | null | undefined,
  nextMode: ViewMode,
  defaultConfig: ViewModeConfig,
): ViewModeOverride | null {
  const base = normalizeViewOverride(current) ?? {};
  return pruneViewOverride({ ...base, mode: nextMode }, defaultConfig);
}

export function updateOverrideShowLabels(
  current: ViewModeOverride | null | undefined,
  nextShowLabels: boolean,
  defaultConfig: ViewModeConfig,
): ViewModeOverride | null {
  const base = normalizeViewOverride(current) ?? {};
  return pruneViewOverride({ ...base, showLabels: nextShowLabels }, defaultConfig);
}

export function updateOverrideColumns(
  current: ViewModeOverride | null | undefined,
  nextColumns: number,
  defaultConfig: ViewModeConfig,
  defaultColumns: number | null,
): ViewModeOverride | null {
  const clamped = clampGridColumns(nextColumns);
  const base = normalizeViewOverride(current) ?? {};
  return pruneViewOverride({ ...base, columns: clamped }, defaultConfig, defaultColumns);
}

export function listViewScopeKey(collectionId: string, kind?: EntryKind | null): string {
  return kind ? `list:${collectionId}:${kind}` : `list:${collectionId}`;
}

export function feedsViewScopeKey(kindFilter: 'all' | FeedType): string {
  return `feeds:${kindFilter}`;
}

export function inboxViewScopeKey(opts: {
  feedId?: string | null;
  kindParam?: string | null;
  tagId?: string | null;
}): string {
  const cleanFeedId = opts.feedId?.trim();
  if (cleanFeedId) return `inbox:feed:${cleanFeedId}`;
  const cleanTagId = opts.tagId?.trim();
  if (cleanTagId) return `inbox:tag:${cleanTagId}`;
  const cleanKind = opts.kindParam?.trim().toLowerCase();
  if (cleanKind) return `inbox:kind:${cleanKind}`;
  return 'inbox:all';
}

export function boardsViewScopeKey(boardId?: string | null): string {
  const cleanBoardId = boardId?.trim();
  return cleanBoardId ? `boards:${cleanBoardId}` : 'boards';
}

export function wantQueueViewScopeKey(collectionId: string): string {
  return `queue:${collectionId}`;
}

export function diaryViewScopeKey(kindParam?: string | null): string {
  const clean = kindParam?.trim().toLowerCase();
  if (clean === 'all') return 'diary:all';
  return `diary:${parseEntryKind(clean) ?? 'default'}`;
}

function defaultStorage(): Storage | null {
  try {
    return typeof localStorage !== 'undefined' ? localStorage : null;
  } catch {
    return null;
  }
}

export function readSavedViewOverride(
  scopeKey: string,
  storage: Pick<Storage, 'getItem'> | null = defaultStorage(),
): ViewModeOverride | null {
  if (!scopeKey || !storage) return null;
  try {
    return decodeViewOverride(storage.getItem(`${VIEW_MODE_STORAGE_PREFIX}${scopeKey}`));
  } catch {
    return null;
  }
}

export function writeSavedViewOverride(
  scopeKey: string,
  override: ViewModeOverride | null,
  storage: Pick<Storage, 'setItem' | 'removeItem'> | null = defaultStorage(),
): void {
  if (!scopeKey || !storage) return;
  try {
    const encoded = encodeViewOverride(override);
    if (!encoded) {
      storage.removeItem(`${VIEW_MODE_STORAGE_PREFIX}${scopeKey}`);
    } else {
      storage.setItem(`${VIEW_MODE_STORAGE_PREFIX}${scopeKey}`, encoded);
    }
  } catch {
    // Ignore storage quota/privacy mode failures
  }
}

const DEFAULT_ROOT_FONT_PX = 17;
const MIN_MAX_GRID_COLUMNS = 2;
const MIN_LABELED_TILE_PX = 68;
const MIN_COVER_WALL_TILE_PX = 54;
const MICRO_TILE_THRESHOLD_PX = 96;
const COMPACT_TILE_THRESHOLD_PX = 138;

/**
 * Computes the maximum column count that fits inside `containerWidthPx` without horizontal
 * overflow or unreadable sub-50px tiles (always at least `2` and at most `MAX_GRID_COLUMNS`).
 */
export function resolveMaxWebColumns(
  containerWidthPx: number | null | undefined,
  showLabels: boolean,
): number {
  const safeWidth =
    typeof containerWidthPx === 'number' && Number.isFinite(containerWidthPx) && containerWidthPx > 0
      ? containerWidthPx
      : 960;
  const minTrackPx = showLabels ? MIN_LABELED_TILE_PX : MIN_COVER_WALL_TILE_PX;
  const fit = Math.floor(safeWidth / minTrackPx);
  return Math.max(MIN_MAX_GRID_COLUMNS, Math.min(MAX_GRID_COLUMNS, fit));
}

/**
 * Classifies rendered tile density from container width and column count so CSS can tighten
 * gutters, caption typography, and overlay chrome at dense column counts.
 */
export function resolveWebTileDensity(
  containerWidthPx: number | null | undefined,
  columns: number,
  showLabels: boolean,
): WebTileDensity {
  const safeWidth =
    typeof containerWidthPx === 'number' && Number.isFinite(containerWidthPx) && containerWidthPx > 0
      ? containerWidthPx
      : 960;
  const safeCols = Math.max(MIN_GRID_COLUMNS, Math.round(columns));
  const gapPx = showLabels ? 10 : 3;
  const tileWidthPx = (safeWidth - gapPx * (safeCols - 1)) / safeCols;
  if (tileWidthPx < MICRO_TILE_THRESHOLD_PX) return 'micro';
  if (tileWidthPx < COMPACT_TILE_THRESHOLD_PX) return 'compact';
  return 'regular';
}

/**
 * Computes the responsive CSS auto-fill column count for a grid container of `containerWidthPx`
 * inside a viewport of `viewportWidthPx`, mirroring `primitives.css` and component overrides.
 */
export function computeAutoWebColumns(opts: {
  containerWidthPx: number;
  viewportWidthPx?: number;
  rootFontSizePx?: number;
  aspect: ArtworkAspect;
  showLabels: boolean;
  variant?: WebGridVariant;
}): number {
  const containerW =
    Number.isFinite(opts.containerWidthPx) && opts.containerWidthPx > 0
      ? opts.containerWidthPx
      : 960;
  const viewportW =
    typeof opts.viewportWidthPx === 'number' &&
    Number.isFinite(opts.viewportWidthPx) &&
    opts.viewportWidthPx > 0
      ? opts.viewportWidthPx
      : containerW;
  const rootFontPx =
    typeof opts.rootFontSizePx === 'number' &&
    Number.isFinite(opts.rootFontSizePx) &&
    opts.rootFontSizePx > 0
      ? opts.rootFontSizePx
      : DEFAULT_ROOT_FONT_PX;
  const variant = opts.variant ?? 'default';

  if (viewportW <= 360) {
    if (opts.aspect === 'landscape') return 1;
    if (opts.showLabels && variant === 'stream' && opts.aspect === 'square') return 1;
    return 2;
  }
  if (viewportW <= 380 && opts.showLabels && variant === 'stream' && opts.aspect === 'square') {
    return 1;
  }
  if (viewportW <= 600) {
    if (opts.showLabels) {
      return opts.aspect === 'landscape' ? 1 : 2;
    }
    return opts.aspect === 'landscape' ? 2 : 3;
  }

  let minTrackRem: number;
  let gapPx: number;
  if (opts.showLabels) {
    gapPx = 0.95 * rootFontPx;
    if (variant === 'feeds') {
      minTrackRem = 9.75;
    } else if (variant === 'stream') {
      minTrackRem =
        opts.aspect === 'landscape' ? 14.5 : opts.aspect === 'portrait' ? 9 : 10.5;
    } else {
      minTrackRem =
        opts.aspect === 'landscape' ? 14 : opts.aspect === 'portrait' ? 8.75 : 9.5;
    }
  } else {
    gapPx = 3;
    minTrackRem = opts.aspect === 'landscape' ? 14.5 : opts.aspect === 'portrait' ? 10 : 10.5;
  }

  const minTrackPx = minTrackRem * rootFontPx;
  const autoCols = Math.floor((containerW + gapPx) / (minTrackPx + gapPx));
  return clampGridColumns(Math.max(MIN_GRID_COLUMNS, autoCols));
}

/** Fallback column count estimate when a grid container hasn't been measured yet. */
export function estimateDefaultWebColumns(
  viewportWidthPx: number,
  aspect: ArtworkAspect,
  showLabels: boolean,
  variant: WebGridVariant = 'default',
): number {
  const safeWidth = Number.isFinite(viewportWidthPx) && viewportWidthPx > 0 ? viewportWidthPx : 960;
  return computeAutoWebColumns({
    containerWidthPx: safeWidth,
    viewportWidthPx: safeWidth,
    aspect,
    showLabels,
    variant,
  });
}

export interface ObservedGridLayout {
  containerWidth: number;
  renderedColumns: number | null;
}

export interface ObserveGridColumnsParams {
  onLayout?: (layout: ObservedGridLayout) => void;
  key?: string;
}

function parseResolvedColumnCount(template: string): number | null {
  const trimmed = template.trim();
  if (!trimmed || trimmed === 'none' || trimmed.includes('(')) return null;
  const count = trimmed.split(/\s+/).filter(Boolean).length;
  return count >= MIN_GRID_COLUMNS ? clampGridColumns(count) : null;
}

/**
 * Svelte action observing a `ul.visual-grid-list`'s actual width and computed CSS grid column
 * tracks so auto-column defaults, max-column caps, and dense tile styling stay aligned live.
 */
export function observeGridColumns(
  node: HTMLElement,
  params?: ObserveGridColumnsParams,
): { update: (next?: ObserveGridColumnsParams) => void; destroy: () => void } {
  let callback = params?.onLayout;
  let lastWidth = -1;
  let lastCols: number | null = null;
  let rafId = 0;

  function measure(): void {
    if (!callback || typeof window === 'undefined') return;
    const rectWidth = node.getBoundingClientRect().width;
    const width = Math.round((rectWidth > 0 ? rectWidth : node.clientWidth) * 10) / 10;
    if (width <= 0) return;
    const renderedColumns = parseResolvedColumnCount(
      window.getComputedStyle(node).gridTemplateColumns,
    );
    if (width !== lastWidth || renderedColumns !== lastCols) {
      lastWidth = width;
      lastCols = renderedColumns;
      callback({ containerWidth: width, renderedColumns });
    }
  }

  function scheduleMeasure(): void {
    if (typeof requestAnimationFrame !== 'undefined') {
      if (rafId) cancelAnimationFrame(rafId);
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        measure();
      });
    } else {
      measure();
    }
  }

  let observer: ResizeObserver | null = null;
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(() => measure());
    observer.observe(node);
  }
  scheduleMeasure();

  return {
    update(next?: ObserveGridColumnsParams): void {
      callback = next?.onLayout;
      lastWidth = -1;
      lastCols = null;
      scheduleMeasure();
    },
    destroy(): void {
      if (rafId && typeof cancelAnimationFrame !== 'undefined') {
        cancelAnimationFrame(rafId);
      }
      observer?.disconnect();
    },
  };
}

export interface KeydownTarget {
  addEventListener(type: 'keydown', listener: (event: Event) => void): void;
  removeEventListener(type: 'keydown', listener: (event: Event) => void): void;
}

export interface ViewModeShortcutOptions {
  getCurrentMode: () => ViewMode;
  onCycle: (next: ViewMode) => void;
  isEnabled?: () => boolean;
  isModalOpen?: () => boolean;
  target?: KeydownTarget | null;
}

/**
 * Attaches the `v` keyboard shortcut to toggle List <-> Grid,
 * guarding against editable inputs, open modals/popovers, and modifier keys.
 */
export function registerViewModeShortcut(opts: ViewModeShortcutOptions): () => void {
  const target: KeydownTarget | null =
    opts.target !== undefined ? opts.target : typeof window !== 'undefined' ? window : null;
  if (!target) return () => {};

  const onKeyDown = (event: Event): void => {
    const e = event as KeyboardEvent;
    if (e.key !== 'v' || e.shiftKey || e.repeat) return;
    if (shouldIgnoreGlobalShortcut(e, opts.isModalOpen?.() ?? false)) return;
    if (opts.isEnabled && !opts.isEnabled()) return;
    e.preventDefault();
    opts.onCycle(nextViewMode(opts.getCurrentMode()));
  };

  target.addEventListener('keydown', onKeyDown);
  return () => {
    target.removeEventListener('keydown', onKeyDown);
  };
}

/**
 * Returns the `?view=` query parameter to emit in URLs:
 * - Emits `mode` when it differs from `defaultMode`.
 * - Also emits `mode` when a `localStorage` override (`savedMode`) differs from `mode`,
 *   so an explicit `?view=<default>` link stays pinned across pagination/filter clicks
 *   instead of snapping back to the saved override.
 */
export function resolveEmittedViewParam(opts: {
  mode: ViewMode;
  defaultMode: ViewMode;
  savedMode?: ViewMode | null;
}): ViewMode | undefined {
  if (opts.mode !== opts.defaultMode) return opts.mode;
  if (opts.savedMode && opts.savedMode !== opts.mode) return opts.mode;
  return undefined;
}

/** Formats an unread count badge for compact overlay pills, capping at `99+`. */
export function formatUnreadBadgeCount(count: number): string {
  if (!Number.isFinite(count) || count <= 0) return '';
  return count > 99 ? '99+' : String(Math.floor(count));
}

export function parseEntryKind(raw: string | null | undefined): EntryKind | null {
  if (!raw) return null;
  const norm = raw.trim().toLowerCase() as EntryKind;
  return ENTRY_KIND_SET.has(norm) ? norm : null;
}

/**
 * Extracts the single `EntryKind` from a dynamic collection `rule_json`
 * (e.g. `{"kind":"album"}` with no non-empty `kinds` array).
 */
export function parseSingleKindFromRuleJson(
  ruleJson: string | null | undefined,
): EntryKind | null {
  const trimmed = ruleJson?.trim();
  if (!trimmed) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return null;
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
  const record = parsed as Record<string, unknown>;
  const rawKinds = record.kinds;
  if (rawKinds !== undefined && rawKinds !== null) {
    if (!Array.isArray(rawKinds) || rawKinds.length > 0) return null;
  }
  return parseEntryKind(typeof record.kind === 'string' ? record.kind : null);
}

function inferKindFromCollectionToken(raw: string): EntryKind | null {
  const normalized = raw.trim().toLowerCase().replace(/-/g, '_').replace(/\s+/g, '_');
  if (!normalized) return null;

  let stripped = normalized;
  if (stripped.startsWith('want:')) {
    stripped = stripped.slice('want:'.length);
  }
  stripped = stripped.replace(/^_+/, '');
  if (stripped.startsWith('want_to_')) {
    stripped = stripped.slice('want_to_'.length);
  } else if (stripped.startsWith('want_')) {
    stripped = stripped.slice('want_'.length);
  }
  stripped = stripped.replace(/^_+|_+$/g, '');

  switch (stripped) {
    case 'watch':
    case 'to_watch':
      return 'movie';
    case 'listen':
    case 'to_listen':
      return 'album';
    case 'play':
    case 'to_play':
      return 'game';
    case 'read_books':
      return 'book';
    case 'read':
    case 'to_read':
      return 'article';
    default:
      return FLEXIBLE_KIND_ALIASES[stripped] ?? FLEXIBLE_KIND_ALIASES[normalized] ?? null;
  }
}

/**
 * Mirrors Android's `EntryKind.inferForCollectionMeta` for empty collections,
 * checking `slug` first and falling back to `title`.
 */
export function inferKindForCollectionMeta(
  slug: string | null | undefined,
  title: string | null | undefined,
): EntryKind | null {
  for (const token of [slug, title]) {
    if (!token) continue;
    const inferred = inferKindFromCollectionToken(token);
    if (inferred) return inferred;
  }
  return null;
}

/**
 * Resolves the dominant `EntryKind` for a Catalog List:
 * 1. Dynamic single-kind `rule_json` -> that `EntryKind`.
 * 2. From `kindCounts`: if top kind is >= 80% of total entries -> that `EntryKind`.
 * 3. If list is empty: infer from collection `slug` / `title`.
 * 4. Otherwise: `null` (Mixed).
 */
export function resolveDominantListKind(opts: {
  ruleJson?: string | null;
  kindCounts?: ReadonlyArray<readonly [EntryKind, number]>;
  slug?: string | null;
  title?: string | null;
}): EntryKind | null {
  const ruleKind = parseSingleKindFromRuleJson(opts.ruleJson);
  if (ruleKind) return ruleKind;

  const counts = opts.kindCounts ?? [];
  let total = 0;
  let topKind: EntryKind | null = null;
  let topCount = 0;
  for (const [kind, rawCount] of counts) {
    if (!Number.isFinite(rawCount) || rawCount <= 0) continue;
    total += rawCount;
    if (rawCount > topCount) {
      topCount = rawCount;
      topKind = kind;
    }
  }

  if (total > 0) {
    // Exact >= 80% check without floating-point rounding ambiguity (4/5 = 0.8)
    return topKind && topCount * 5 >= total * 4 ? topKind : null;
  }

  return inferKindForCollectionMeta(opts.slug, opts.title);
}

/** Computes fraction `[0, 1]` of rows carrying usable artwork URLs. */
export function computeArtworkCoverage(
  rows: ReadonlyArray<{ entry: { thumbnail_url?: string | null } }>,
): number {
  if (rows.length === 0) return 0;
  let withArt = 0;
  for (const row of rows) {
    if (isUsableArtworkUrl(row.entry.thumbnail_url)) {
      withArt += 1;
    }
  }
  return withArt / rows.length;
}

/** Tallies `EntryKind` counts across entry rows for dominant-kind and aspect helpers. */
export function countRowKinds(
  rows: ReadonlyArray<{ entry: { kind: EntryKind } }>,
): Array<[EntryKind, number]> {
  const counts = new Map<EntryKind, number>();
  for (const row of rows) {
    counts.set(row.entry.kind, (counts.get(row.entry.kind) ?? 0) + 1);
  }
  return [...counts.entries()];
}

/** Default Web view config for a Catalog List by dominant kind and baseline artwork coverage. */
export function defaultListViewConfig(
  dominantKind: EntryKind | null,
  artworkCoverage: number,
): ViewModeConfig {
  if (!dominantKind) return { mode: 'list', showLabels: true, columns: null };
  switch (dominantKind) {
    case 'album':
    case 'podcast':
      return { mode: 'grid', showLabels: false, columns: null };
    case 'artist':
    case 'channel':
    case 'video':
      return { mode: 'grid', showLabels: true, columns: null };
    case 'movie':
    case 'tv':
    case 'book':
    case 'game':
      return {
        mode: Number.isFinite(artworkCoverage) && artworkCoverage >= 0.5 ? 'grid' : 'list',
        showLabels: true,
        columns: null,
      };
    case 'song':
    case 'podcast_episode':
    case 'article':
    case 'paper':
    case 'publication':
    case 'collection':
      return { mode: 'list', showLabels: true, columns: null };
  }
}

/** Default Web view config for a Want Queue section using baseline unfiltered rows & coverage. */
export function defaultWantQueueViewConfig(
  collection: Pick<CollectionSummary, 'slug' | 'title' | 'rule_json'>,
  rows: ReadonlyArray<{ entry: { kind: EntryKind } }>,
  baselineCoverage: number,
): ViewModeConfig {
  if (collection.slug?.trim().toLowerCase() === WANT_TO_READ_SLUG) {
    return { mode: 'list', showLabels: true, columns: null };
  }
  const dominantKind = resolveDominantListKind({
    ruleJson: collection.rule_json,
    kindCounts: countRowKinds(rows),
    slug: collection.slug,
    title: collection.title,
  });
  if (dominantKind === 'article' || dominantKind === 'paper') {
    return { mode: 'list', showLabels: true, columns: null };
  }
  return defaultListViewConfig(dominantKind, baselineCoverage);
}

/** Default Web view config for the Feeds Directory by active `kindFilter`. */
export function defaultFeedsViewConfig(kindFilter: 'all' | FeedType): ViewModeConfig {
  switch (kindFilter) {
    case 'podcast':
      return { mode: 'grid', showLabels: false, columns: null };
    case 'youtube':
      return { mode: 'grid', showLabels: true, columns: null };
    case 'all':
    case 'rss':
    case 'arxiv':
      return { mode: 'list', showLabels: true, columns: null };
  }
}

/** Default Web view config for the Inbox / Feed Stream. */
export function defaultInboxViewConfig(opts: {
  activeFeed?: Pick<Feed, 'feed_type'> | null;
  kindParam?: string | null;
}): ViewModeConfig {
  if (opts.kindParam?.trim().toLowerCase() === 'video') {
    return { mode: 'grid', showLabels: true, columns: null };
  }
  if (opts.activeFeed?.feed_type === 'youtube') {
    return { mode: 'grid', showLabels: true, columns: null };
  }
  return { mode: 'list', showLabels: true, columns: null };
}

/** Artwork aspect ratio for a single entry kind. */
export function aspectForEntryKind(kind: EntryKind): ArtworkAspect {
  switch (kind) {
    case 'movie':
    case 'tv':
    case 'book':
    case 'game':
      return 'portrait';
    case 'video':
    case 'article':
      return 'landscape';
    case 'album':
    case 'podcast':
    case 'artist':
    case 'channel':
    case 'song':
    case 'podcast_episode':
    case 'paper':
    case 'publication':
    case 'collection':
      return 'square';
  }
}

/**
 * Resolves the tile aspect ratio for a collection:
 * - Single/dominant kind -> `aspectForEntryKind(dominantKind)`
 * - Mixed collection -> dominant aspect if >= 85% of entries share it, else `'square'`.
 */
export function resolveCollectionAspect(
  dominantKind: EntryKind | null,
  kindCounts?: ReadonlyArray<readonly [EntryKind, number]>,
): ArtworkAspect {
  if (dominantKind) return aspectForEntryKind(dominantKind);
  const counts = kindCounts ?? [];
  const aspectTotals: Record<ArtworkAspect, number> = {
    portrait: 0,
    landscape: 0,
    square: 0,
  };
  let total = 0;
  for (const [kind, rawCount] of counts) {
    if (!Number.isFinite(rawCount) || rawCount <= 0) continue;
    aspectTotals[aspectForEntryKind(kind)] += rawCount;
    total += rawCount;
  }
  if (total === 0) return 'square';

  for (const aspect of ['portrait', 'landscape', 'square'] as const) {
    // Exact >= 85% check (17/20 = 0.85)
    if (aspectTotals[aspect] * 20 >= total * 17) {
      return aspect;
    }
  }
  return 'square';
}

/** Artwork aspect ratio for the Inbox / Feed Stream visual modes. */
export function aspectForInboxStream(opts: {
  activeFeed?: Pick<Feed, 'feed_type'> | null;
  kindParam?: string | null;
}): ArtworkAspect {
  const cleanKind = opts.kindParam?.trim().toLowerCase();
  if (cleanKind === 'video' || cleanKind === 'article') return 'landscape';
  if (cleanKind === 'podcast' || cleanKind === 'audio' || cleanKind === 'paper' || cleanKind === 'pdf') {
    return 'square';
  }
  switch (opts.activeFeed?.feed_type) {
    case 'youtube':
    case 'rss':
      return 'landscape';
    case 'podcast':
    case 'arxiv':
      return 'square';
    default:
      return 'landscape';
  }
}

/** Portrait-focal framing (`object-position: center 20%`) for people/avatars. */
export function isPortraitFocalKind(kind: EntryKind): boolean {
  return kind === 'artist' || kind === 'channel';
}

export interface EntryTileFraming {
  aspect: ArtworkAspect;
  fit: 'cover' | 'contain';
  focalTop: boolean;
  circular: boolean;
}

/**
 * Resolves `ArtworkTileFrame` framing props for a catalog/diary/queue entry tile:
 * circular square avatars for labeled artist grids, `contain` letterboxing when a labeled
 * tile's natural kind aspect differs from the grid aspect, and top-focal framing for portraits.
 */
export function resolveEntryTileFraming(opts: {
  entryKind: EntryKind;
  gridAspect: ArtworkAspect;
  showLabels: boolean;
  circularArtist?: boolean;
}): EntryTileFraming {
  const circular = Boolean(opts.circularArtist && opts.showLabels && opts.entryKind === 'artist');
  const itemAspect = aspectForEntryKind(opts.entryKind);
  const fit = opts.showLabels && !circular && itemAspect !== opts.gridAspect ? 'contain' : 'cover';
  return {
    aspect: circular ? 'square' : opts.gridAspect,
    fit,
    focalTop: isPortraitFocalKind(opts.entryKind),
    circular,
  };
}

/**
 * Returns true when a feed has genuine cover/avatar artwork suitable for a full tile
 * (never upscaling RSS/arXiv favicons or icon assets).
 */
export function hasFeedCoverArt(
  feed: Pick<Feed, 'feed_type' | 'thumbnail_url'>,
): boolean {
  if (feed.feed_type === 'rss' || feed.feed_type === 'arxiv') return false;
  return isUsableArtworkUrl(feed.thumbnail_url);
}

export interface TierGroup<T> {
  key: string;
  tier: TierLetter | null;
  label: string;
  rows: T[];
}

/** Partitions ranked rows into S, A, B, C, D, and Unranked groups, omitting empty buckets. */
export function groupRowsByTier<T extends { tier: TierLetter | null; is_unranked?: boolean }>(
  rows: readonly T[],
): TierGroup<T>[] {
  const buckets: Record<TierLetter, T[]> = { S: [], A: [], B: [], C: [], D: [] };
  const unranked: T[] = [];

  for (const row of rows) {
    const effectiveTier = row.is_unranked ? null : row.tier;
    if (effectiveTier && effectiveTier in buckets) {
      buckets[effectiveTier].push(row);
    } else {
      unranked.push(row);
    }
  }

  const groups: TierGroup<T>[] = [];
  for (const tier of TIER_ORDER) {
    if (buckets[tier].length > 0) {
      groups.push({ key: tier, tier, label: `Tier ${tier}`, rows: buckets[tier] });
    }
  }
  if (unranked.length > 0) {
    groups.push({ key: 'unranked', tier: null, label: 'Unranked', rows: unranked });
  }
  return groups;
}
