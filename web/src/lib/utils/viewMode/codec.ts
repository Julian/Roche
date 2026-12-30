import type { EntryKind, FeedType } from '../../api/types';
import { shouldIgnoreGlobalShortcut } from '../keyboard';
import { parseEntryKind } from './inference';

export type ViewMode = 'list' | 'grid';
export type ArtworkAspect = 'square' | 'portrait' | 'landscape';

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
  const showLabels =
    explicitLabels !== undefined ? explicitLabels : legacyGalleryLabels ? false : undefined;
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

export function queueViewScopeKey(kindParam?: string | null): string {
  const parsed = parseEntryKind(kindParam);
  return parsed ? `queue:kind:${parsed}` : 'queue:all';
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
