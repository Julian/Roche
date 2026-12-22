import { hasOpenAutoPopover, hasOpenModalDialog } from './popover';

const INPUT_EDITABLE_SELECTOR =
  'input, textarea, select, [contenteditable]:not([contenteditable="false"])';
const EDITABLE_SELECTOR = `${INPUT_EDITABLE_SELECTOR}, dialog[open]`;
const INTERACTIVE_ENTER_SELECTOR = 'a, button, summary';

function isEditableTarget(target: EventTarget | null, allowInsideDialog = false): boolean {
  if (!target || typeof (target as Element).closest !== 'function') return false;
  return Boolean(
    (target as Element).closest(allowInsideDialog ? INPUT_EDITABLE_SELECTOR : EDITABLE_SELECTOR),
  );
}

export function isInteractiveEnterTarget(target: EventTarget | null): boolean {
  if (!target || typeof (target as Element).closest !== 'function') return false;
  return Boolean((target as Element).closest(INTERACTIVE_ENTER_SELECTOR));
}

export function shouldIgnoreGlobalShortcut(
  e: Pick<KeyboardEvent, 'metaKey' | 'ctrlKey' | 'altKey' | 'target'>,
  modalOpen: boolean,
  opts?: { allowInsideDialog?: boolean },
): boolean {
  if (modalOpen || hasOpenAutoPopover()) return true;
  if (!opts?.allowInsideDialog && hasOpenModalDialog()) return true;
  if (e.metaKey || e.ctrlKey || e.altKey) return true;
  return isEditableTarget(e.target, opts?.allowInsideDialog);
}
