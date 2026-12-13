import type { ActionReturn } from 'svelte/action';

class PageSearchStore {
  #pageInputs = $state<HTMLInputElement[]>([]);
  #globalInput: HTMLInputElement | null = null;

  activePageSearchEl = $derived<HTMLInputElement | null>(
    this.#pageInputs.length > 0 ? (this.#pageInputs[this.#pageInputs.length - 1] ?? null) : null,
  );
  hasActivePageSearch = $derived(this.activePageSearchEl !== null);

  registerPageInput(el: HTMLInputElement): () => void {
    const filtered = this.#pageInputs.filter((item) => item !== el);
    this.#pageInputs = [...filtered, el];
    return () => {
      this.#pageInputs = this.#pageInputs.filter((item) => item !== el);
    };
  }

  registerGlobalInput(el: HTMLInputElement): () => void {
    this.#globalInput = el;
    return () => {
      if (this.#globalInput === el) {
        this.#globalInput = null;
      }
    };
  }

  focusSearch(): boolean {
    for (let i = this.#pageInputs.length - 1; i >= 0; i--) {
      const candidate = this.#pageInputs[i];
      if (candidate && candidate.isConnected !== false) {
        candidate.focus();
        candidate.select();
        return true;
      }
    }
    if (this.#globalInput && this.#globalInput.isConnected !== false) {
      this.#globalInput.focus();
      this.#globalInput.select();
      return true;
    }
    return false;
  }
}

export const pageSearch = new PageSearchStore();

/** Svelte action that registers a route-local search input as the `/` shortcut target. */
export function registerPageSearch(node: HTMLInputElement): ActionReturn<undefined> {
  const unregister = pageSearch.registerPageInput(node);
  return {
    destroy() {
      unregister();
    },
  };
}

/** Svelte action that registers the global masthead search input as the `/` fallback target. */
export function registerGlobalSearch(node: HTMLInputElement): ActionReturn<undefined> {
  const unregister = pageSearch.registerGlobalInput(node);
  return {
    destroy() {
      unregister();
    },
  };
}
