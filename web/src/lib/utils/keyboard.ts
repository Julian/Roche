import { hasOpenAutoPopover } from './popover';

const EDITABLE_SELECTOR = 'input, textarea, select, dialog[open], [contenteditable="true"]';
const INTERACTIVE_ENTER_SELECTOR = 'a, button, summary';

export function isEditableTarget(target: EventTarget | null): boolean {
  if (!target || typeof (target as Element).closest !== 'function') return false;
  return Boolean((target as Element).closest(EDITABLE_SELECTOR));
}

export function isInteractiveEnterTarget(target: EventTarget | null): boolean {
  if (!target || typeof (target as Element).closest !== 'function') return false;
  return Boolean((target as Element).closest(INTERACTIVE_ENTER_SELECTOR));
}

export function shouldIgnoreGlobalShortcut(
  e: Pick<KeyboardEvent, 'metaKey' | 'ctrlKey' | 'altKey' | 'target'>,
  modalOpen: boolean,
): boolean {
  if (modalOpen || hasOpenAutoPopover()) return true;
  if (e.metaKey || e.ctrlKey || e.altKey) return true;
  return isEditableTarget(e.target);
}
