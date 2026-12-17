/** Returns true when a top-layer `popover="auto"` element is currently open. */
export function hasOpenAutoPopover(): boolean {
  if (typeof document === 'undefined') return false;
  try {
    return document.querySelector('[popover="auto"]:popover-open') !== null;
  } catch {
    return false;
  }
}

/** Returns true when a modal `<dialog>` (`showModal()`) is currently open. */
export function hasOpenModalDialog(): boolean {
  if (typeof document === 'undefined') return false;
  try {
    return document.querySelector('dialog:modal') !== null;
  } catch {
    return false;
  }
}

/** Hides a native Popover element when currently open, ignoring unsupported or closed states. */
export function hidePopoverSafely(el: HTMLElement | null): void {
  if (!el || typeof el.hidePopover !== 'function') return;
  try {
    if (el.matches(':popover-open')) {
      el.hidePopover();
    }
  } catch {
    // Ignore if popover is already closed or unsupported
  }
}

export interface PopoverFocusOptions {
  getPopoverEl: () => HTMLElement | null;
  getTriggerEl: () => HTMLElement | null;
  isOpen: () => boolean;
  setOpen: (open: boolean) => void;
  onBeforeOpen?: () => void;
}

export interface PopoverFocusHandlers {
  onbeforetoggle: (e: ToggleEvent) => void;
  ontoggle: (e: ToggleEvent) => void;
  close: (restoreFocus?: boolean) => void;
}

/**
 * Coordinates native `popover="auto"` open state, initial panel focus, and
 * optional trigger focus restoration on close.
 */
export function createPopoverHandlers(options: PopoverFocusOptions): PopoverFocusHandlers {
  return {
    onbeforetoggle(e: ToggleEvent): void {
      const opening = e.newState === 'open';
      options.setOpen(opening);
      if (opening) {
        options.onBeforeOpen?.();
      }
    },
    ontoggle(e: ToggleEvent): void {
      if (e.newState === 'open' && options.isOpen()) {
        options.getPopoverEl()?.focus();
      } else if (e.newState === 'closed') {
        options.setOpen(false);
      }
    },
    close(restoreFocus = false): void {
      hidePopoverSafely(options.getPopoverEl());
      options.setOpen(false);
      if (restoreFocus) {
        options.getTriggerEl()?.focus();
      }
    },
  };
}
