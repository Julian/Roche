import { untrack } from 'svelte';
import type { Attachment } from 'svelte/attachments';

class PageSearchStore {
  #pageInputs = $state<HTMLInputElement[]>([]);
  #globalInput: HTMLInputElement | null = null;

  activePageSearchEl = $derived<HTMLInputElement | null>(this.#pageInputs.at(-1) ?? null);
  hasActivePageSearch = $derived(this.activePageSearchEl !== null);

  registerPageInput(el: HTMLInputElement): () => void {
    untrack(() => {
      const filtered = this.#pageInputs.filter((item) => item !== el);
      this.#pageInputs = [...filtered, el];
    });
    return () => {
      untrack(() => {
        this.#pageInputs = this.#pageInputs.filter((item) => item !== el);
      });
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
    const candidate = this.#pageInputs.findLast((el) => el.isConnected !== false);
    if (candidate) {
      candidate.focus();
      candidate.select();
      return true;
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

/** Svelte attachment that registers a route-local search input as the `/` shortcut target. */
export const registerPageSearch: Attachment<HTMLInputElement> = (node) =>
  pageSearch.registerPageInput(node);

/** Svelte attachment that registers the global masthead search input as the `/` fallback target. */
export const registerGlobalSearch: Attachment<HTMLInputElement> = (node) =>
  pageSearch.registerGlobalInput(node);
