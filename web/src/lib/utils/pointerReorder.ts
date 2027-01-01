export type RankDropZone = 'before' | 'tie' | 'after';

export interface RankDropCandidate {
  id: string;
  left: number;
  width: number;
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

function zoneForY(clientY: number, top: number, height: number): RankDropZone {
  const relY = (clientY - top) / Math.max(1, height);
  return relY < 0.27 ? 'before' : relY > 0.73 ? 'after' : 'tie';
}

function horizontalDistanceToRect(clientX: number, left: number, width: number): number {
  const right = left + width;
  if (clientX < left) return left - clientX;
  if (clientX > right) return clientX - right;
  return 0;
}

function pickNearestHorizontally(
  clientX: number,
  candidates: readonly RankDropCandidate[],
): RankDropCandidate {
  let best = candidates[0]!;
  let bestEdgeDist = Number.POSITIVE_INFINITY;
  let bestCenterDist = Number.POSITIVE_INFINITY;
  for (const c of candidates) {
    const edgeDist = horizontalDistanceToRect(clientX, c.left, c.width);
    const centerDist = Math.abs(clientX - (c.left + c.width / 2));
    if (edgeDist < bestEdgeDist || (edgeDist === bestEdgeDist && centerDist < bestCenterDist)) {
      bestEdgeDist = edgeDist;
      bestCenterDist = centerDist;
      best = c;
    }
  }
  return best;
}

/**
 * Resolves the target card and drop zone (`before` | `tie` | `after`) for a 2D pointer coordinate
 * across ordered rank cards (including horizontally side-by-side tied cards).
 * Returns `null` when hovering over the dragged card itself or no targets exist.
 */
export function hitTestRankDrop(
  clientX: number,
  clientY: number,
  draggedId: string,
  candidates: readonly RankDropCandidate[],
): { targetId: string; zone: RankDropZone } | null {
  if (!Number.isFinite(clientX) || !Number.isFinite(clientY) || candidates.length === 0) {
    return null;
  }

  // 1. Exact 2D containment check (distinguishes side-by-side tied cards cleanly).
  for (const c of candidates) {
    if (
      clientX >= c.left &&
      clientX <= c.left + c.width &&
      clientY >= c.top &&
      clientY <= c.top + c.height
    ) {
      if (c.id === draggedId) return null;
      return { targetId: c.id, zone: zoneForY(clientY, c.top, c.height) };
    }
  }

  // 2. Pointer Y is within a row of cards (e.g. horizontal gap between tied cards or row margins).
  const sameRow = candidates.filter((c) => clientY >= c.top && clientY <= c.top + c.height);
  if (sameRow.length > 0) {
    const nearestInRow = pickNearestHorizontally(clientX, sameRow);
    if (nearestInRow.id === draggedId) return null;
    return {
      targetId: nearestInRow.id,
      zone: zoneForY(clientY, nearestInRow.top, nearestInRow.height),
    };
  }

  const others = candidates.filter((c) => c.id !== draggedId);
  if (others.length === 0) return null;

  // 3. Above top-most row or below bottom-most row of remaining cards.
  let minTop = Number.POSITIVE_INFINITY;
  let maxBottom = Number.NEGATIVE_INFINITY;
  for (const c of others) {
    if (c.top < minTop) minTop = c.top;
    const bottom = c.top + c.height;
    if (bottom > maxBottom) maxBottom = bottom;
  }

  if (clientY < minTop) {
    const topRow = others.filter((c) => c.top <= minTop + 2);
    const target = pickNearestHorizontally(clientX, topRow);
    return { targetId: target.id, zone: 'before' };
  }
  if (clientY > maxBottom) {
    const bottomRow = others.filter((c) => c.top + c.height >= maxBottom - 2);
    const target = pickNearestHorizontally(clientX, bottomRow);
    return { targetId: target.id, zone: 'after' };
  }

  // 4. Pointer is in a vertical gap between rows: snap to nearest row edge, breaking ties horizontally.
  let nearest = others[0]!;
  let minVertDist = Number.POSITIVE_INFINITY;
  let minHorizDist = Number.POSITIVE_INFINITY;
  for (const c of others) {
    const midY = c.top + c.height / 2;
    const vertDist = Math.abs(clientY - midY);
    const horizDist = Math.abs(clientX - (c.left + c.width / 2));
    if (
      vertDist < minVertDist - 1 ||
      (Math.abs(vertDist - minVertDist) <= 1 && horizDist < minHorizDist)
    ) {
      minVertDist = vertDist;
      minHorizDist = horizDist;
      nearest = c;
    }
  }
  const midY = nearest.top + nearest.height / 2;
  return { targetId: nearest.id, zone: clientY < midY ? 'before' : 'after' };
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
  /** Called continuously while dragging with the pointer's viewport (X, Y) coordinates. */
  onMove: (clientX: number, clientY: number) => void;
  /** Called when the pointer releases after an active drag. */
  onCommit: () => void;
  /** Called when an active drag is cancelled (Escape, pointercancel, window blur, or abort). */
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

  const target =
    e.target && typeof (e.target as Element).closest === 'function' ? (e.target as Element) : null;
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
  const captureEl =
    e.currentTarget && typeof (e.currentTarget as HTMLElement).setPointerCapture === 'function'
      ? (e.currentTarget as HTMLElement)
      : null;
  let active = false;
  let finished = false;
  let prevUserSelect = '';

  const cleanup = () => {
    window.removeEventListener('pointermove', onPointerMove);
    window.removeEventListener('pointerup', onPointerUp);
    window.removeEventListener('pointercancel', onPointerCancel);
    window.removeEventListener('blur', onWindowBlur);
    window.removeEventListener('keydown', onKeyDown, true);
    if (active && typeof document !== 'undefined' && document.body) {
      document.body.style.userSelect = prevUserSelect;
    }
    if (captureEl && typeof captureEl.releasePointerCapture === 'function') {
      try {
        if (
          typeof captureEl.hasPointerCapture !== 'function' ||
          captureEl.hasPointerCapture(pointerId)
        ) {
          captureEl.releasePointerCapture(pointerId);
        }
      } catch {
        // Ignore if pointer capture was already released
      }
    }
  };

  const activate = (clientX: number, clientY: number) => {
    active = true;
    if (typeof document !== 'undefined' && document.body) {
      prevUserSelect = document.body.style.userSelect;
      document.body.style.userSelect = 'none';
    }
    if (captureEl) {
      try {
        captureEl.setPointerCapture(pointerId);
      } catch {
        // Ignore synthetic or detached targets
      }
    }
    opts.onStart();
    opts.onMove(clientX, clientY);
  };

  const cancelSession = () => {
    if (finished) return;
    finished = true;
    const wasActive = active;
    cleanup();
    if (wasActive) {
      opts.onCancel();
    }
  };

  const onPointerMove = (ev: PointerEvent) => {
    if (finished || ev.pointerId !== pointerId) return;
    if (!active) {
      if (Math.hypot(ev.clientX - startX, ev.clientY - startY) < DRAG_THRESHOLD_PX) {
        return;
      }
      activate(ev.clientX, ev.clientY);
      return;
    }
    if (ev.cancelable) ev.preventDefault();
    opts.onMove(ev.clientX, ev.clientY);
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
    cancelSession();
  };

  const onWindowBlur = () => {
    cancelSession();
  };

  const onKeyDown = (ev: KeyboardEvent) => {
    if (finished || ev.key !== 'Escape') return;
    const wasActive = active;
    finished = true;
    cleanup();
    if (wasActive) {
      ev.preventDefault();
      ev.stopPropagation();
      opts.onCancel();
    }
  };

  if (e.pointerType === 'touch' && fromHandle && e.cancelable) {
    e.preventDefault();
  }

  window.addEventListener('pointermove', onPointerMove, { passive: false });
  window.addEventListener('pointerup', onPointerUp);
  window.addEventListener('pointercancel', onPointerCancel);
  window.addEventListener('blur', onWindowBlur);
  window.addEventListener('keydown', onKeyDown, true);

  return cancelSession;
}
