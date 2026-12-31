const OPEN_INTERACTIVE_POPOVER_SELECTOR =
  '[popover="auto"]:popover-open, [popover="manual"][data-popover-interactive]:popover-open, [data-bits-floating-content-wrapper] [data-state="open"]';

/** Returns true when an element is an interactive native popover (`auto` or interactive `manual`). */
export function isInteractivePopoverEl(el: HTMLElement | null): boolean {
  if (!el) return false;
  const mode = el.getAttribute('popover');
  return mode === 'auto' || (mode === 'manual' && el.hasAttribute('data-popover-interactive'));
}

/** Returns true when an interactive popover or floating menu is currently open. */
export function hasOpenAutoPopover(): boolean {
  if (typeof document === 'undefined') return false;
  try {
    return document.querySelector(OPEN_INTERACTIVE_POPOVER_SELECTOR) !== null;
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
 * optional trigger focus restoration on close (used by bottom-docked drawers).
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
