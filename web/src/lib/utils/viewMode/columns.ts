import {
  MAX_GRID_COLUMNS,
  MIN_GRID_COLUMNS,
  clampGridColumns,
  type ArtworkAspect,
} from './codec';

export type WebGridVariant = 'default' | 'feeds' | 'stream';
export type WebTileDensity = 'regular' | 'compact' | 'micro';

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
 * inside a viewport of `viewportWidthPx`, mirroring `visual-grid.css` and component overrides.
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
