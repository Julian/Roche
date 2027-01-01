export interface ConfirmOptions {
  title: string;
  message: string;
  confirmLabel?: string;
  cancelLabel?: string;
  destructive?: boolean;
  requireTypedText?: string;
  requireTypedLabel?: string;
  requireTypedInputMode?: 'numeric' | 'text';
  triggerEl?: HTMLElement | null;
  fallbackFocusEl?: HTMLElement | null;
}

export function normalizeTypedConfirmation(value: string): string {
  return value.replace(/[\s,]+/g, '').trim();
}

export function matchesTypedConfirmation(
  typedValue: string,
  requiredText: string | undefined,
): boolean {
  if (!requiredText) return true;
  const normalizedRequired = normalizeTypedConfirmation(requiredText);
  if (!normalizedRequired) return true;
  return normalizeTypedConfirmation(typedValue) === normalizedRequired;
}

class ConfirmDialogStore {
  open = $state(false);
  options = $state<ConfirmOptions | null>(null);

  #resolver: ((accepted: boolean) => void) | null = null;

  ask(opts: ConfirmOptions): Promise<boolean> {
    const priorTrigger = this.open ? (this.options?.triggerEl ?? null) : null;
    const priorFallback = this.open ? (this.options?.fallbackFocusEl ?? null) : null;

    if (this.#resolver) {
      const prev = this.#resolver;
      this.#resolver = null;
      prev(false);
    }

    const activeEl =
      typeof document !== 'undefined' && document.activeElement instanceof HTMLElement
        ? document.activeElement
        : null;
    const capturedTrigger = opts.triggerEl ?? priorTrigger ?? activeEl;
    const capturedFallback = opts.fallbackFocusEl ?? priorFallback;

    this.options = {
      ...opts,
      triggerEl: capturedTrigger,
      fallbackFocusEl: capturedFallback,
    };
    this.open = true;

    const { promise, resolve } = Promise.withResolvers<boolean>();
    this.#resolver = resolve;
    return promise;
  }

  accept(): void {
    this.#finish(true);
  }

  cancel(): void {
    this.#finish(false);
  }

  reset(): void {
    this.#finish(false);
    this.options = null;
  }

  #finish(result: boolean): void {
    this.open = false;
    const resolve = this.#resolver;
    this.#resolver = null;
    resolve?.(result);
  }
}

export const confirmDialog = new ConfirmDialogStore();
