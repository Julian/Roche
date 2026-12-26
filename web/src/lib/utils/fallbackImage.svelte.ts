import { untrack } from 'svelte';
import { safeImageSrc } from './urlSecurity';

export interface FallbackImageOptions {
  getSrc: () => string | null | undefined;
  getFallbackSrc?: () => string | null | undefined;
  sanitize?: (raw: string | null | undefined) => string | null;
  onPrimaryFailed?: (failedSrc: string | null) => void;
}

/**
 * Reusable Svelte 5 rune state machine for primary -> fallback image loading with URL
 * sanitization, automatic reset when inputs change, and primary-failure tracking.
 */
export function createFallbackImageState(opts: FallbackImageOptions) {
  const sanitize = opts.sanitize ?? safeImageSrc;

  class FallbackImageState {
    #failedKey = $state('');
    #failedSrcs = $state<string[]>([]);

    safeSrc = $derived(sanitize(opts.getSrc()));
    safeFallbackSrc = $derived(sanitize(opts.getFallbackSrc?.()));
    #candidateKey = $derived(`${this.safeSrc ?? ''}\0${this.safeFallbackSrc ?? ''}`);
    #currentFailedSrcs = $derived(this.#failedKey === this.#candidateKey ? this.#failedSrcs : []);
    primaryFailed = $derived(
      Boolean(this.safeSrc && this.#currentFailedSrcs.includes(this.safeSrc)),
    );
    failedPrimarySrc = $derived(this.primaryFailed ? this.safeSrc : null);
    activeSrc = $derived.by(() => {
      if (this.safeSrc && !this.#currentFailedSrcs.includes(this.safeSrc)) return this.safeSrc;
      if (
        this.safeFallbackSrc &&
        this.safeFallbackSrc !== this.safeSrc &&
        !this.#currentFailedSrcs.includes(this.safeFallbackSrc)
      ) {
        return this.safeFallbackSrc;
      }
      return null;
    });
    hasImage = $derived(Boolean(this.activeSrc));
    hasAnyCandidate = $derived(Boolean(this.safeSrc || this.safeFallbackSrc));

    constructor() {
      if (opts.onPrimaryFailed) {
        const notify = opts.onPrimaryFailed;
        $effect(() => {
          const failedSrc = this.failedPrimarySrc;
          untrack(() => notify(failedSrc));
          return () => untrack(() => notify(null));
        });
      }
    }

    handleError = (expectedSrc: string): void => {
      if (this.activeSrc !== expectedSrc) return;
      const base = this.#failedKey === this.#candidateKey ? this.#failedSrcs : [];
      if (!base.includes(expectedSrc)) {
        this.#failedKey = this.#candidateKey;
        this.#failedSrcs = [...base, expectedSrc];
      }
    };

    reset = (): void => {
      this.#failedKey = '';
      this.#failedSrcs = [];
    };
  }

  return new FallbackImageState();
}

export type FallbackImageState = ReturnType<typeof createFallbackImageState>;
