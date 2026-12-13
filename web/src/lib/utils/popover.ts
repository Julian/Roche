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
