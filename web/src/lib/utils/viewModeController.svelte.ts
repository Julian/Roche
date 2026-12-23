import { router } from '../router.svelte';
import {
  clearSavedViewMode,
  parseViewMode,
  readSavedViewMode,
  registerViewModeShortcut,
  resolveEmittedViewParam,
  resolveViewMode,
  writeSavedViewMode,
  type ViewMode,
} from './viewMode';

export interface ScopedViewModeOptions {
  getScopeKey?: () => string | null;
  getDefaultMode?: () => ViewMode;
  isEnabled?: () => boolean;
  onSyncUrl?: (nextMode: ViewMode) => void;
}

export function createScopedViewMode(opts: ScopedViewModeOptions = {}) {
  class ScopedViewModeController {
    #savedViewOverrides = $state<Record<string, ViewMode | null>>({});

    urlParam = $derived(parseViewMode(router.route.query.get('view')));
    scopeKey = $derived(opts.getScopeKey ? opts.getScopeKey() : null);
    defaultMode = $derived<ViewMode>(opts.getDefaultMode ? opts.getDefaultMode() : 'list');
    savedMode = $derived(this.readSavedFor(this.scopeKey));
    #enabled = $derived(opts.isEnabled ? opts.isEnabled() : true);
    mode = $derived<ViewMode>(
      this.#enabled
        ? resolveViewMode({
            urlParam: this.urlParam,
            savedMode: this.savedMode,
            defaultMode: this.defaultMode,
          })
        : 'list',
    );
    emittedViewParam = $derived(
      resolveEmittedViewParam({
        mode: this.mode,
        defaultMode: this.defaultMode,
        savedMode: this.savedMode,
      }),
    );

    readSavedFor(scopeKey: string | null): ViewMode | null {
      if (!scopeKey) return null;
      if (scopeKey in this.#savedViewOverrides) {
        return this.#savedViewOverrides[scopeKey] ?? null;
      }
      return readSavedViewMode(scopeKey);
    }

    resolveFor(
      scopeKey: string | null,
      defaultMode: ViewMode,
      effectiveUrlParam: ViewMode | null = this.urlParam,
    ): ViewMode {
      return resolveViewMode({
        urlParam: effectiveUrlParam,
        savedMode: this.readSavedFor(scopeKey),
        defaultMode,
      });
    }

    saveFor(scopeKey: string, defaultMode: ViewMode, nextMode: ViewMode): void {
      if (nextMode === defaultMode) {
        clearSavedViewMode(scopeKey);
        this.#savedViewOverrides = { ...this.#savedViewOverrides, [scopeKey]: null };
      } else {
        writeSavedViewMode(scopeKey, nextMode);
        this.#savedViewOverrides = { ...this.#savedViewOverrides, [scopeKey]: nextMode };
      }
    }

    emittedParamFor(params: {
      scopeKey: string | null;
      defaultMode: ViewMode;
      explicitView?: ViewMode | null;
      reset?: boolean;
      fallbackMode?: ViewMode;
    }): ViewMode | undefined {
      const saved = this.readSavedFor(params.scopeKey);
      const resolved = params.explicitView
        ? params.explicitView
        : params.reset
          ? (saved ?? params.defaultMode)
          : (params.fallbackMode ?? this.resolveFor(params.scopeKey, params.defaultMode));
      return resolveEmittedViewParam({
        mode: resolved,
        defaultMode: params.defaultMode,
        savedMode:
          params.explicitView && params.explicitView === params.defaultMode ? null : saved,
      });
    }

    setMode = (nextMode: ViewMode): void => {
      if (!this.scopeKey) return;
      this.saveFor(this.scopeKey, this.defaultMode, nextMode);
      if (opts.onSyncUrl) {
        opts.onSyncUrl(nextMode);
        return;
      }
      const sp = new URLSearchParams(router.route.query);
      const emitted = resolveEmittedViewParam({
        mode: nextMode,
        defaultMode: this.defaultMode,
        savedMode: nextMode === this.defaultMode ? null : nextMode,
      });
      if (emitted) {
        sp.set('view', emitted);
      } else {
        sp.delete('view');
      }
      router.replaceSearch(sp);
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
