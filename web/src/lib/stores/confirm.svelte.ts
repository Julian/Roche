export interface ConfirmOptions {
  title: string;
  message: string;
  confirmLabel?: string;
  cancelLabel?: string;
  destructive?: boolean;
  triggerEl?: HTMLElement | null;
  fallbackFocusEl?: HTMLElement | null;
}

class ConfirmDialogStore {
  open = $state(false);
  options = $state<ConfirmOptions | null>(null);

  #resolver: ((accepted: boolean) => void) | null = null;

  ask(opts: ConfirmOptions): Promise<boolean> {
    if (this.#resolver) {
      const prev = this.#resolver;
      this.#resolver = null;
      prev(false);
    }

    const capturedTrigger =
      opts.triggerEl ??
      (typeof document !== 'undefined' && document.activeElement instanceof HTMLElement
        ? document.activeElement
        : null);

    this.options = {
      ...opts,
      triggerEl: capturedTrigger,
    };
    this.open = true;

    return new Promise<boolean>((resolve) => {
      this.#resolver = resolve;
    });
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
