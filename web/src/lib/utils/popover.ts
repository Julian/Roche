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
