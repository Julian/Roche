export type RankDropZone = 'before' | 'tie' | 'after';

export interface RankDropCandidate {
  id: string;
  top: number;
  height: number;
}

export interface ListDropCandidate {
  idx: number;
  top: number;
  height: number;
}

const DRAG_THRESHOLD_PX = 4;
const INTERACTIVE_DESCENDANT_SELECTOR =
  'button, a, input, select, textarea, [contenteditable="true"]';

/**
 * Resolves the target card and drop zone (`before` | `tie` | `after`) for a pointer Y coordinate
 * across ordered rank cards. Returns `null` when hovering over the dragged card itself or no targets exist.
 */
export function hitTestRankDrop(
  clientY: number,
  draggedId: string,
  candidates: readonly RankDropCandidate[],
): { targetId: string; zone: RankDropZone } | null {
  if (!Number.isFinite(clientY) || candidates.length === 0) return null;

  for (const c of candidates) {
    if (clientY >= c.top && clientY <= c.top + c.height) {
      if (c.id === draggedId) return null;
      const relY = (clientY - c.top) / Math.max(1, c.height);
      const zone: RankDropZone = relY < 0.27 ? 'before' : relY > 0.73 ? 'after' : 'tie';
      return { targetId: c.id, zone };
    }
  }

  const others = candidates.filter((c) => c.id !== draggedId);
  if (others.length === 0) return null;

  const first = others[0]!;
  if (clientY < first.top) {
    return { targetId: first.id, zone: 'before' };
  }
  const last = others[others.length - 1]!;
  if (clientY > last.top + last.height) {
    return { targetId: last.id, zone: 'after' };
  }

  // Pointer is in a gap between two cards: snap to the nearest card edge.
  let nearest = others[0]!;
  let minDist = Number.POSITIVE_INFINITY;
  for (const c of others) {
    const mid = c.top + c.height / 2;
    const dist = Math.abs(clientY - mid);
    if (dist < minDist) {
      minDist = dist;
      nearest = c;
    }
  }
  const mid = nearest.top + nearest.height / 2;
  return { targetId: nearest.id, zone: clientY < mid ? 'before' : 'after' };
}

/**
 * Resolves the target insertion index for a pointer Y coordinate across an ordered list.
 * Returns `null` when dropping back onto `fromIdx` or when no candidates exist.
 */
export function hitTestListDrop(
  clientY: number,
  fromIdx: number,
  candidates: readonly ListDropCandidate[],
): number | null {
  if (!Number.isFinite(clientY) || candidates.length === 0) return null;

  const first = candidates[0]!;
  if (clientY <= first.top) {
    return first.idx === fromIdx ? null : first.idx;
  }
  const last = candidates[candidates.length - 1]!;
  if (clientY >= last.top + last.height) {
    return last.idx === fromIdx ? null : last.idx;
  }

  let best = first;
  let minDist = Number.POSITIVE_INFINITY;
  for (const c of candidates) {
    if (clientY >= c.top && clientY <= c.top + c.height) {
      return c.idx === fromIdx ? null : c.idx;
    }
    const mid = c.top + c.height / 2;
    const dist = Math.abs(clientY - mid);
    if (dist < minDist) {
      minDist = dist;
      best = c;
    }
  }
  return best.idx === fromIdx ? null : best.idx;
}

export interface PointerReorderOptions {
  /** CSS selector matching the drag grip handle inside the item (required for touch drags). */
  handleSelector: string;
  /** Called once pointer movement exceeds the drag threshold. */
  onStart: () => void;
  /** Called continuously while dragging with the pointer's viewport Y coordinate. */
  onMove: (clientY: number) => void;
  /** Called when the pointer releases after an active drag. */
  onCommit: () => void;
  /** Called when an active drag is cancelled (Escape, pointercancel, or abort). */
  onCancel: () => void;
}

/**
 * Starts a unified mouse/pen/touch pointer-event drag session without HTML5 DnD or external libs.
 * Touch drags only initiate from `handleSelector` (styled with `touch-action: none`) so vertical
 * scrolling remains unaffected on card bodies; mouse/pen drags initiate from any non-interactive area.
 * Returns an abort function, or `null` if the pointerdown should not start a reorder gesture.
 */
export function startPointerReorder(
  e: PointerEvent,
  opts: PointerReorderOptions,
): (() => void) | null {
  if (!e.isPrimary) return null;
  if (e.pointerType === 'mouse' && e.button !== 0) return null;

  const target = e.target instanceof Element ? e.target : null;
  const fromHandle = Boolean(target?.closest(opts.handleSelector));

  if (e.pointerType === 'touch' && !fromHandle) {
    return null;
  }
  if (!fromHandle && target?.closest(INTERACTIVE_DESCENDANT_SELECTOR)) {
    return null;
  }

  const pointerId = e.pointerId;
  const startX = e.clientX;
  const startY = e.clientY;
  const captureEl = e.currentTarget instanceof HTMLElement ? e.currentTarget : null;
  let active = false;
  let finished = false;
  let prevUserSelect = '';

  const cleanup = () => {
    window.removeEventListener('pointermove', onPointerMove);
    window.removeEventListener('pointerup', onPointerUp);
    window.removeEventListener('pointercancel', onPointerCancel);
    window.removeEventListener('keydown', onKeyDown);
    if (active && typeof document !== 'undefined') {
      document.body.style.userSelect = prevUserSelect;
    }
    if (captureEl && typeof captureEl.releasePointerCapture === 'function') {
      try {
        if (captureEl.hasPointerCapture(pointerId)) {
          captureEl.releasePointerCapture(pointerId);
        }
      } catch {
        // Ignore if pointer capture was already released
      }
    }
  };

  const activate = (clientY: number) => {
    active = true;
    if (typeof document !== 'undefined') {
      prevUserSelect = document.body.style.userSelect;
      document.body.style.userSelect = 'none';
    }
    if (captureEl && typeof captureEl.setPointerCapture === 'function') {
      try {
        captureEl.setPointerCapture(pointerId);
      } catch {
        // Ignore synthetic or detached targets
      }
    }
    opts.onStart();
    opts.onMove(clientY);
  };

  const onPointerMove = (ev: PointerEvent) => {
    if (finished || ev.pointerId !== pointerId) return;
    if (!active) {
      if (Math.hypot(ev.clientX - startX, ev.clientY - startY) < DRAG_THRESHOLD_PX) {
        return;
      }
      activate(ev.clientY);
      return;
    }
    if (ev.cancelable) ev.preventDefault();
    opts.onMove(ev.clientY);
  };

  const onPointerUp = (ev: PointerEvent) => {
    if (finished || ev.pointerId !== pointerId) return;
    finished = true;
    const wasActive = active;
    cleanup();
    if (wasActive) {
      opts.onCommit();
    }
  };

  const onPointerCancel = (ev: PointerEvent) => {
    if (finished || ev.pointerId !== pointerId) return;
    finished = true;
    const wasActive = active;
    cleanup();
    if (wasActive) {
      opts.onCancel();
    }
  };

  const onKeyDown = (ev: KeyboardEvent) => {
    if (finished || ev.key !== 'Escape') return;
    finished = true;
    const wasActive = active;
    cleanup();
    if (wasActive) {
      ev.preventDefault();
      opts.onCancel();
    }
  };

  if (e.pointerType === 'touch' && fromHandle && e.cancelable) {
    e.preventDefault();
  }

  window.addEventListener('pointermove', onPointerMove, { passive: false });
  window.addEventListener('pointerup', onPointerUp);
  window.addEventListener('pointercancel', onPointerCancel);
  window.addEventListener('keydown', onKeyDown);

  return () => {
    if (finished) return;
    finished = true;
    const wasActive = active;
    cleanup();
    if (wasActive) {
      opts.onCancel();
    }
  };
}
