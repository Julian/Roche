import { router } from '../router.svelte';
import {
  clampGridColumns,
  clearSavedViewOverride,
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
  isEnabled?: () => boolean;
  onSyncUrl?: (nextMode: ViewMode) => void;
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
    savedOverride = $derived(this.readSavedFor(this.scopeKey));
    #enabled = $derived(opts.isEnabled ? opts.isEnabled() : true);
    config = $derived<ViewModeConfig>(
      this.#enabled
        ? resolveViewConfig({
            urlOverride: this.urlOverride,
            savedOverride: this.savedOverride,
            defaultConfig: this.defaultConfig,
          })
        : DEFAULT_LIST_CONFIG,
    );
    mode = $derived<ViewMode>(this.config.mode);
    showLabels = $derived<boolean>(this.config.showLabels);
    columns = $derived<number | null>(this.config.columns);
    maxColumns = $derived<number>(this.maxColumnsFor(this.scopeKey, this.showLabels));
    effectiveCustomColumns = $derived<number | null>(
      this.effectiveCustomColumnsFor(this.scopeKey, this.config),
    );
    effectiveColumns = $derived<number>(
      this.effectiveColumnsFor(this.scopeKey, this.config, this.aspect),
    );
    tileDensity = $derived<WebTileDensity>(
      this.tileDensityFor(this.scopeKey, this.effectiveColumns, this.showLabels),
    );
    emittedViewParam = $derived(
      resolveEmittedViewParam({
        mode: this.mode,
        defaultMode: this.defaultConfig.mode,
        savedMode: this.savedOverride?.mode ?? null,
      }),
    );
    emittedLabelsParam = $derived<string | undefined>(
      this.mode === 'grid' && this.urlOverride?.showLabels !== undefined
        ? this.urlOverride.showLabels
          ? '1'
          : '0'
        : undefined,
    );
    emittedColsParam = $derived<string | undefined>(
      this.mode === 'grid' && this.urlOverride?.columns !== undefined
        ? String(this.urlOverride.columns)
        : undefined,
    );

    readSavedFor(scopeKey: string | null): ViewModeOverride | null {
      if (!scopeKey) return null;
      if (scopeKey in this.#savedOverrides) {
        return this.#savedOverrides[scopeKey] ?? null;
      }
      return readSavedViewOverride(scopeKey);
    }

    resolveFor(
      scopeKey: string | null,
      defaultConfig: ViewModeConfig,
      effectiveUrlOverride: ViewModeOverride | null = this.urlOverride,
    ): ViewModeConfig {
      return resolveViewConfig({
        urlOverride: effectiveUrlOverride,
        savedOverride: this.readSavedFor(scopeKey),
        defaultConfig,
      });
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

    maxColumnsFor(scopeKey: string | null, showLabels: boolean): number {
      const width = this.#containerWidthFor(scopeKey) ?? this.#viewportWidth();
      return resolveMaxWebColumns(width, showLabels);
    }

    #autoColumnsKey(scopeKey: string, showLabels: boolean, aspect: ArtworkAspect): string {
      return `${scopeKey}:${showLabels ? 1 : 0}:${aspect}`;
    }

    autoColumnsFor(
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

    effectiveCustomColumnsFor(scopeKey: string | null, config: ViewModeConfig): number | null {
      if (config.columns === null) return null;
      return Math.min(config.columns, this.maxColumnsFor(scopeKey, config.showLabels));
    }

    effectiveColumnsFor(
      scopeKey: string | null,
      config: ViewModeConfig,
      aspect: ArtworkAspect,
    ): number {
      const custom = this.effectiveCustomColumnsFor(scopeKey, config);
      if (custom !== null) return custom;
      return Math.min(
        this.autoColumnsFor(scopeKey, config, aspect),
        this.maxColumnsFor(scopeKey, config.showLabels),
      );
    }

    tileDensityFor(
      scopeKey: string | null,
      columns: number,
      showLabels: boolean,
    ): WebTileDensity {
      const width = this.#containerWidthFor(scopeKey) ?? this.#viewportWidth();
      return resolveWebTileDensity(width, columns, showLabels);
    }

    recordGridLayoutFor(
      scopeKey: string | null,
      config: ViewModeConfig,
      aspect: ArtworkAspect,
      layout: ObservedGridLayout,
    ): void {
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
    }

    recordGridLayout = (layout: ObservedGridLayout): void => {
      this.recordGridLayoutFor(this.scopeKey, this.config, this.aspect, layout);
    };

    #persistOverride(scopeKey: string, next: ViewModeOverride | null): void {
      if (!next) {
        clearSavedViewOverride(scopeKey);
      } else {
        writeSavedViewOverride(scopeKey, next);
      }
      this.#savedOverrides = { ...this.#savedOverrides, [scopeKey]: next };
    }

    saveModeFor(scopeKey: string, defaultConfig: ViewModeConfig, nextMode: ViewMode): void {
      const next = updateOverrideMode(this.readSavedFor(scopeKey), nextMode, defaultConfig);
      this.#persistOverride(scopeKey, next);
    }

    saveShowLabelsFor(
      scopeKey: string,
      defaultConfig: ViewModeConfig,
      nextShowLabels: boolean,
    ): void {
      const next = updateOverrideShowLabels(
        this.readSavedFor(scopeKey),
        nextShowLabels,
        defaultConfig,
      );
      this.#persistOverride(scopeKey, next);
    }

    saveColumnsFor(
      scopeKey: string,
      defaultConfig: ViewModeConfig,
      config: ViewModeConfig,
      aspect: ArtworkAspect,
      nextColumns: number,
    ): void {
      const maxCols = this.maxColumnsFor(scopeKey, config.showLabels);
      const bounded = Math.min(clampGridColumns(nextColumns), maxCols);
      const autoCols = this.autoColumnsFor(scopeKey, { ...config, columns: null }, aspect);
      const next = updateOverrideColumns(
        this.readSavedFor(scopeKey),
        bounded,
        defaultConfig,
        autoCols,
      );
      this.#persistOverride(scopeKey, next);
    }

    emittedParamFor(params: {
      scopeKey: string | null;
      defaultConfig: ViewModeConfig;
      explicitView?: ViewMode | null;
      reset?: boolean;
      fallbackMode?: ViewMode;
    }): ViewMode | undefined {
      const saved = this.readSavedFor(params.scopeKey);
      const savedMode = saved?.mode ?? null;
      const resolved = params.explicitView
        ? params.explicitView
        : params.reset
          ? (savedMode ?? params.defaultConfig.mode)
          : (params.fallbackMode ?? this.resolveFor(params.scopeKey, params.defaultConfig).mode);
      return resolveEmittedViewParam({
        mode: resolved,
        defaultMode: params.defaultConfig.mode,
        savedMode:
          params.explicitView && params.explicitView === params.defaultConfig.mode
            ? null
            : savedMode,
      });
    }

    #syncUrlForMode(nextMode: ViewMode): void {
      if (opts.onSyncUrl) {
        opts.onSyncUrl(nextMode);
        return;
      }
      const sp = new URLSearchParams(router.route.query);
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
      this.saveModeFor(this.scopeKey, this.defaultConfig, nextMode);
      this.#syncUrlForMode(nextMode);
    };

    setShowLabels = (nextShowLabels: boolean): void => {
      if (!this.scopeKey) return;
      this.saveShowLabelsFor(this.scopeKey, this.defaultConfig, nextShowLabels);
      const sp = new URLSearchParams(router.route.query);
      const isLegacyGalleryParam = sp.get('view')?.trim().toLowerCase() === 'gallery';
      if (sp.has('labels') || isLegacyGalleryParam) {
        sp.delete('labels');
        if (isLegacyGalleryParam) {
          const savedAfter = this.readSavedFor(this.scopeKey);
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
      this.saveColumnsFor(
        this.scopeKey,
        this.defaultConfig,
        this.config,
        this.aspect,
        nextColumns,
      );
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
        isEnabled: () =>
          this.#enabled && (shortcutOpts?.isEnabled ? shortcutOpts.isEnabled() : true),
        isModalOpen: shortcutOpts?.isModalOpen,
      });
    }
  }

  return new ScopedViewModeController();
}
