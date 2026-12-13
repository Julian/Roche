import { isInteractiveEnterTarget, shouldIgnoreGlobalShortcut } from './keyboard';
import { hasOpenAutoPopover } from './popover';

export interface ListKeyDownContext<T> {
  items: readonly T[];
  selectedIdx: number;
  modalOpen: boolean;
  setSelectedIdx: (idx: number) => void;
  scrollIntoView: (item: T, idx: number) => void;
  onOpen: (item: T) => void;
  onDismissOrRestore: (item: T) => void;
  onStar: (item: T) => void;
  onQueue: (item: T) => void;
  onDiscussion?: (item: T) => boolean;
  onBeforeEscape?: () => boolean;
}

/**
 * Shared Vim-style list keyboard navigation handler (`j`/`k`/`o`/`Enter`/`e`/`q`/`s`/`d`/`Escape`)
 * used by Home and Boards streams.
 */
export function handleListKeyDown<T>(
  e: Pick<KeyboardEvent, 'key' | 'metaKey' | 'ctrlKey' | 'altKey' | 'target' | 'preventDefault'>,
  ctx: ListKeyDownContext<T>,
): boolean {
  if (ctx.modalOpen || hasOpenAutoPopover()) return false;

  if (e.key === 'Escape' && ctx.onBeforeEscape?.()) {
    e.preventDefault();
    return true;
  }

  if (shouldIgnoreGlobalShortcut(e, ctx.modalOpen)) return false;

  if (e.key === 'Escape') {
    if (ctx.selectedIdx >= 0) {
      e.preventDefault();
      ctx.setSelectedIdx(-1);
      return true;
    }
    return false;
  }

  if (e.key === 'j') {
    e.preventDefault();
    if (ctx.items.length > 0) {
      const next = Math.min(ctx.items.length - 1, ctx.selectedIdx + 1);
      ctx.setSelectedIdx(next);
      const item = ctx.items[next];
      if (item !== undefined) ctx.scrollIntoView(item, next);
    }
    return true;
  }

  if (e.key === 'k') {
    e.preventDefault();
    if (ctx.items.length > 0) {
      const next = Math.max(0, ctx.selectedIdx - 1);
      ctx.setSelectedIdx(next);
      const item = ctx.items[next];
      if (item !== undefined) ctx.scrollIntoView(item, next);
    }
    return true;
  }

  const selected = ctx.selectedIdx >= 0 ? ctx.items[ctx.selectedIdx] : undefined;
  if (selected === undefined) return false;

  if (e.key === 'o' || e.key === 'Enter') {
    if (e.key === 'Enter' && isInteractiveEnterTarget(e.target)) {
      return false;
    }
    e.preventDefault();
    ctx.onOpen(selected);
    return true;
  }

  if (e.key === 'e') {
    e.preventDefault();
    ctx.onDismissOrRestore(selected);
    return true;
  }

  if (e.key === 'q') {
    e.preventDefault();
    ctx.onQueue(selected);
    return true;
  }

  if (e.key === 's') {
    e.preventDefault();
    ctx.onStar(selected);
    return true;
  }

  if (e.key === 'd') {
    if (ctx.onDiscussion?.(selected)) {
      e.preventDefault();
      return true;
    }
    return false;
  }

  return false;
}
