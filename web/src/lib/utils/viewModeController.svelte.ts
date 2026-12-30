import { router } from '../router.svelte';
import {
  clampGridColumns,
  computeAutoWebColumns,
  estimateDefaultWebColumns,
  parseUrlViewOverride,
  readSavedViewOverride,
  registerViewModeShortcut,
  resolveEmittedViewParam,
  resolveMaxWebColumns,
  resolveViewConfig,
  resolveWebTileDensity,
  updateOverrideColumns,
  updateOverrideMode,
  updateOverrideShowLabels,
  writeSavedViewOverride,
  type ArtworkAspect,
  type ObservedGridLayout,
  type ViewMode,
  type ViewModeConfig,
  type ViewModeOverride,
  type WebGridVariant,
  type WebTileDensity,
} from './viewMode';

const DEFAULT_LIST_CONFIG: ViewModeConfig = { mode: 'list', showLabels: true, columns: null };

export interface ScopedViewModeOptions {
  getScopeKey?: () => string | null;
  getDefaultConfig?: () => ViewModeConfig;
  getAspect?: () => ArtworkAspect;
  variant?: WebGridVariant;
  /** When returning true, preserves the existing `?view=` param (e.g. BoardsPage `?view=dismissed`). */
  preserveViewParam?: (query: URLSearchParams) => boolean;
}

export interface EmittedViewQueryParams {
  view: ViewMode | undefined;
  labels: string | undefined;
  cols: string | undefined;
}

export function createScopedViewMode(opts: ScopedViewModeOptions = {}) {
  const gridVariant: WebGridVariant = opts.variant ?? 'default';

  class ScopedViewModeController {
    #savedOverrides = $state<Record<string, ViewModeOverride | null>>({});
    #containerWidths = $state<Record<string, number>>({});
    #observedAutoColumns = $state<Record<string, number>>({});

    urlOverride = $derived(parseUrlViewOverride(router.route.query));
    scopeKey = $derived(opts.getScopeKey ? opts.getScopeKey() : null);
    defaultConfig = $derived<ViewModeConfig>(
      opts.getDefaultConfig ? opts.getDefaultConfig() : DEFAULT_LIST_CONFIG,
    );
    aspect = $derived<ArtworkAspect>(opts.getAspect ? opts.getAspect() : 'square');
    savedOverride = $derived(this.#readSaved(this.scopeKey));
    config = $derived<ViewModeConfig>(
      resolveViewConfig({
        urlOverride: this.urlOverride,
        savedOverride: this.savedOverride,
        defaultConfig: this.defaultConfig,
      }),
    );
    mode = $derived<ViewMode>(this.config.mode);
    showLabels = $derived<boolean>(this.config.showLabels);
    maxColumns = $derived<number>(this.#maxColumns(this.scopeKey, this.showLabels));
    effectiveCustomColumns = $derived<number | null>(
      this.#effectiveCustomColumns(this.scopeKey, this.config),
    );
    effectiveColumns = $derived<number>(
      this.#effectiveColumns(this.scopeKey, this.config, this.aspect),
    );
    tileDensity = $derived<WebTileDensity>(
      this.#tileDensity(this.scopeKey, this.effectiveColumns, this.showLabels),
    );
    #emittedViewParam = $derived(
      resolveEmittedViewParam({
        mode: this.mode,
        defaultMode: this.defaultConfig.mode,
        savedMode: this.savedOverride?.mode ?? null,
      }),
    );
    #emittedLabelsParam = $derived<string | undefined>(
      this.mode === 'grid' && this.urlOverride?.showLabels !== undefined
        ? this.urlOverride.showLabels
          ? '1'
          : '0'
        : undefined,
    );
    #emittedColsParam = $derived<string | undefined>(
      this.mode === 'grid' && this.urlOverride?.columns !== undefined
        ? String(this.urlOverride.columns)
        : undefined,
    );

    #readSaved(scopeKey: string | null): ViewModeOverride | null {
      if (!scopeKey) return null;
      if (scopeKey in this.#savedOverrides) {
        return this.#savedOverrides[scopeKey] ?? null;
      }
      return readSavedViewOverride(scopeKey);
    }

    #viewportWidth(): number {
      return typeof window !== 'undefined' && window.innerWidth > 0 ? window.innerWidth : 960;
    }

    #rootFontSizePx(): number {
      if (typeof window === 'undefined' || typeof document === 'undefined') return 17;
      const parsed = Number.parseFloat(
        window.getComputedStyle(document.documentElement).fontSize,
      );
      return Number.isFinite(parsed) && parsed > 0 ? parsed : 17;
    }

    #containerWidthFor(scopeKey: string | null): number | null {
      if (!scopeKey) return null;
      return this.#containerWidths[scopeKey] ?? null;
    }

    #maxColumns(scopeKey: string | null, showLabels: boolean): number {
      const width = this.#containerWidthFor(scopeKey) ?? this.#viewportWidth();
      return resolveMaxWebColumns(width, showLabels);
    }

    #autoColumnsKey(scopeKey: string, showLabels: boolean, aspect: ArtworkAspect): string {
      return `${scopeKey}:${showLabels ? 1 : 0}:${aspect}`;
    }

    #autoColumns(
      scopeKey: string | null,
      config: ViewModeConfig,
      aspect: ArtworkAspect,
    ): number {
      if (scopeKey && config.columns === null) {
        const observed =
          this.#observedAutoColumns[this.#autoColumnsKey(scopeKey, config.showLabels, aspect)];
        if (observed !== undefined) return observed;
      }
      const containerW = this.#containerWidthFor(scopeKey);
      const viewportW = this.#viewportWidth();
      if (containerW !== null) {
        return computeAutoWebColumns({
          containerWidthPx: containerW,
          viewportWidthPx: viewportW,
          rootFontSizePx: this.#rootFontSizePx(),
          aspect,
          showLabels: config.showLabels,
          variant: gridVariant,
        });
      }
      return estimateDefaultWebColumns(viewportW, aspect, config.showLabels, gridVariant);
    }

    #effectiveCustomColumns(scopeKey: string | null, config: ViewModeConfig): number | null {
      if (config.columns === null) return null;
      return Math.min(config.columns, this.#maxColumns(scopeKey, config.showLabels));
    }

    #effectiveColumns(
      scopeKey: string | null,
      config: ViewModeConfig,
      aspect: ArtworkAspect,
    ): number {
      const custom = this.#effectiveCustomColumns(scopeKey, config);
      if (custom !== null) return custom;
      return Math.min(
        this.#autoColumns(scopeKey, config, aspect),
        this.#maxColumns(scopeKey, config.showLabels),
      );
    }

    #tileDensity(
      scopeKey: string | null,
      columns: number,
      showLabels: boolean,
    ): WebTileDensity {
      const width = this.#containerWidthFor(scopeKey) ?? this.#viewportWidth();
      return resolveWebTileDensity(width, columns, showLabels);
    }

    recordGridLayout = (layout: ObservedGridLayout): void => {
      const scopeKey = this.scopeKey;
      const config = this.config;
      const aspect = this.aspect;
      if (!scopeKey || layout.containerWidth <= 0) return;
      const widthChanged = this.#containerWidths[scopeKey] !== layout.containerWidth;
      if (widthChanged) {
        this.#containerWidths = { ...this.#containerWidths, [scopeKey]: layout.containerWidth };
        const prefix = `${scopeKey}:`;
        const pruned: Record<string, number> = {};
        let removedAny = false;
        for (const [k, v] of Object.entries(this.#observedAutoColumns)) {
          if (k.startsWith(prefix)) {
            removedAny = true;
          } else {
            pruned[k] = v;
          }
        }
        if (removedAny) {
          this.#observedAutoColumns = pruned;
        }
      }
      if (config.columns === null && layout.renderedColumns !== null) {
        const clamped = clampGridColumns(layout.renderedColumns);
        const key = this.#autoColumnsKey(scopeKey, config.showLabels, aspect);
        if (this.#observedAutoColumns[key] !== clamped) {
          this.#observedAutoColumns = { ...this.#observedAutoColumns, [key]: clamped };
        }
      }
    };

    #persistOverride(scopeKey: string, next: ViewModeOverride | null): void {
      writeSavedViewOverride(scopeKey, next);
      this.#savedOverrides = { ...this.#savedOverrides, [scopeKey]: next };
    }

    emittedQueryParams(params?: { scopeChanged?: boolean }): EmittedViewQueryParams {
      if (params?.scopeChanged) {
        return { view: undefined, labels: undefined, cols: undefined };
      }
      return {
        view: this.#emittedViewParam,
        labels: this.#emittedLabelsParam,
        cols: this.#emittedColsParam,
      };
    }

    #syncUrlForMode(nextMode: ViewMode): void {
      const sp = new URLSearchParams(router.route.query);
      if (opts.preserveViewParam?.(sp)) {
        if (nextMode === 'list' && (sp.has('labels') || sp.has('cols'))) {
          sp.delete('labels');
          sp.delete('cols');
          router.replaceSearch(sp);
        }
        return;
      }
      if (nextMode === 'list') {
        sp.delete('labels');
        sp.delete('cols');
      }
      const emitted = resolveEmittedViewParam({
        mode: nextMode,
        defaultMode: this.defaultConfig.mode,
        savedMode: nextMode === this.defaultConfig.mode ? null : nextMode,
      });
      if (emitted) {
        sp.set('view', emitted);
      } else {
        sp.delete('view');
      }
      router.replaceSearch(sp);
    }

    setMode = (nextMode: ViewMode): void => {
      if (!this.scopeKey) return;
      const next = updateOverrideMode(this.#readSaved(this.scopeKey), nextMode, this.defaultConfig);
      this.#persistOverride(this.scopeKey, next);
      this.#syncUrlForMode(nextMode);
    };

    setShowLabels = (nextShowLabels: boolean): void => {
      if (!this.scopeKey) return;
      const next = updateOverrideShowLabels(
        this.#readSaved(this.scopeKey),
        nextShowLabels,
        this.defaultConfig,
      );
      this.#persistOverride(this.scopeKey, next);
      const sp = new URLSearchParams(router.route.query);
      const isLegacyGalleryParam = sp.get('view')?.trim().toLowerCase() === 'gallery';
      if (sp.has('labels') || isLegacyGalleryParam) {
        sp.delete('labels');
        if (isLegacyGalleryParam) {
          const savedAfter = this.#readSaved(this.scopeKey);
          const emitted = resolveEmittedViewParam({
            mode: 'grid',
            defaultMode: this.defaultConfig.mode,
            savedMode: savedAfter?.mode ?? null,
          });
          if (emitted) {
            sp.set('view', emitted);
          } else {
            sp.delete('view');
          }
        }
        router.replaceSearch(sp);
      }
    };

    setColumns = (nextColumns: number): void => {
      if (!this.scopeKey) return;
      const maxCols = this.#maxColumns(this.scopeKey, this.config.showLabels);
      const bounded = Math.min(clampGridColumns(nextColumns), maxCols);
      const autoCols = this.#autoColumns(
        this.scopeKey,
        { ...this.config, columns: null },
        this.aspect,
      );
      const next = updateOverrideColumns(
        this.#readSaved(this.scopeKey),
        bounded,
        this.defaultConfig,
        autoCols,
      );
      this.#persistOverride(this.scopeKey, next);
      const sp = new URLSearchParams(router.route.query);
      if (sp.has('cols')) {
        sp.delete('cols');
        router.replaceSearch(sp);
      }
    };

    registerShortcut(shortcutOpts?: {
      isEnabled?: () => boolean;
      isModalOpen?: () => boolean;
    }): () => void {
      return registerViewModeShortcut({
        getCurrentMode: () => this.mode,
        onCycle: this.setMode,
        isEnabled: shortcutOpts?.isEnabled,
        isModalOpen: shortcutOpts?.isModalOpen,
      });
    }
  }

  return new ScopedViewModeController();
}

export type ScopedViewMode = ReturnType<typeof createScopedViewMode>;
