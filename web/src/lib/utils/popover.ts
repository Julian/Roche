/** Returns true when an element is an interactive popover (`auto` or interactive `manual`). */
export function isInteractivePopoverEl(el: HTMLElement | null): boolean {
  if (!el) return false;
  const mode = el.getAttribute('popover');
  return mode === 'auto' || (mode === 'manual' && el.hasAttribute('data-popover-interactive'));
}

/** Returns true when a native `popover="auto"` element is currently open. */
export function hasOpenNativeAutoPopover(): boolean {
  if (typeof document === 'undefined') return false;
  try {
    return document.querySelector('[popover="auto"]:popover-open') !== null;
  } catch {
    return false;
  }
}

/** Returns true when an interactive top-layer popover is currently open. */
export function hasOpenAutoPopover(): boolean {
  if (typeof document === 'undefined') return false;
  try {
    return (
      document.querySelector(
        '[popover="auto"]:popover-open, [popover="manual"][data-popover-interactive]:popover-open',
      ) !== null
    );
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

/** Returns `true` when the browser supports CSS Anchor Positioning (`anchor-name` + `anchor()`). */
function supportsCssAnchorPositioning(): boolean {
  return (
    typeof CSS !== 'undefined' &&
    typeof CSS.supports === 'function' &&
    CSS.supports('anchor-name', '--a') &&
    CSS.supports('top', 'anchor(bottom)')
  );
}

export interface AnchoredPopoverPosition {
  top: number;
  left: number;
}

/**
 * Pure viewport-clamped positioning math for anchoring a fixed popover to a trigger element
 * (flips above trigger when space below is insufficient).
 */
export function computeAnchoredPopoverPosition(
  triggerRect: Pick<DOMRect, 'top' | 'bottom' | 'left' | 'right'>,
  panelSize: { width: number; height: number },
  viewport: { width: number; height: number },
  opts: { gap?: number; margin?: number; align?: 'right' | 'left' } = {},
): AnchoredPopoverPosition {
  const gap = opts.gap ?? 6;
  const margin = opts.margin ?? 12;
  const align = opts.align ?? 'right';

  const preferredLeft = align === 'right' ? triggerRect.right - panelSize.width : triggerRect.left;
  const maxLeft = Math.max(margin, viewport.width - panelSize.width - margin);
  const left = Math.max(margin, Math.min(preferredLeft, maxLeft));

  const belowTop = triggerRect.bottom + gap;
  const fitsBelow = belowTop + panelSize.height + margin <= viewport.height;
  const aboveTop = triggerRect.top - gap - panelSize.height;
  const top = fitsBelow
    ? belowTop
    : aboveTop >= margin
      ? aboveTop
      : Math.max(margin, Math.min(belowTop, viewport.height - panelSize.height - margin));

  return { top: Math.round(top), left: Math.round(left) };
}

/**
 * Detects when CSS already stretches a fixed popover symmetrically across the viewport
 * (e.g., mobile `left: 0.75rem; right: 0.75rem; width: auto`), so the JS fallback only
 * positions `top`/`bottom` instead of clobbering `right` with `auto`.
 */
export function isPopoverHorizontallyStretched(
  panelRect: Pick<DOMRect, 'left' | 'right' | 'width'>,
  viewportWidth: number,
  margin = 12,
): boolean {
  if (viewportWidth <= 0 || panelRect.width <= 0) return false;
  const leftGap = panelRect.left;
  const rightGap = viewportWidth - panelRect.right;
  const maxInset = Math.max(margin * 2, 48);
  return (
    leftGap >= 0 &&
    rightGap >= 0 &&
    leftGap <= maxInset &&
    rightGap <= maxInset &&
    Math.abs(leftGap - rightGap) <= 2 &&
    panelRect.width >= viewportWidth - maxInset * 2 - 2
  );
}

export interface AnchorPopoverFallbackParams {
  trigger: HTMLElement | null;
  open: boolean;
  gap?: number;
  margin?: number;
  align?: 'right' | 'left';
}

/**
 * Zero-dep `getBoundingClientRect` positioning fallback action for popovers on browsers
 * lacking CSS Anchor Positioning. Complete no-op when CSS Anchor Positioning is supported.
 */
export function anchorPopoverFallback(
  node: HTMLElement,
  initial: AnchorPopoverFallbackParams,
): { update: (next: AnchorPopoverFallbackParams) => void; destroy: () => void } {
  if (supportsCssAnchorPositioning() || typeof window === 'undefined') {
    return { update() {}, destroy() {} };
  }

  let params = initial;
  let frameId: number | null = null;
  let listening = false;

  const clearInline = () => {
    node.style.top = '';
    node.style.left = '';
    node.style.right = '';
    node.style.bottom = '';
  };

  const applyPosition = () => {
    if (!params.open || !params.trigger) return;
    // Clear prior inline offsets before measuring so responsive CSS rules (such as mobile
    // full-width `left`/`right` insets) take effect across viewport resizes.
    clearInline();
    const panelRect = node.getBoundingClientRect();
    if (panelRect.width === 0 && panelRect.height === 0) return;
    const viewportWidth =
      (typeof document !== 'undefined' && document.documentElement?.clientWidth) ||
      window.innerWidth;
    const viewportHeight = window.innerHeight;
    const margin = params.margin ?? 12;
    const pos = computeAnchoredPopoverPosition(
      params.trigger.getBoundingClientRect(),
      { width: panelRect.width, height: panelRect.height },
      { width: viewportWidth, height: viewportHeight },
      { gap: params.gap, margin, align: params.align },
    );
    node.style.top = `${pos.top}px`;
    node.style.bottom = 'auto';
    if (isPopoverHorizontallyStretched(panelRect, viewportWidth, margin)) {
      node.style.left = '';
      node.style.right = '';
    } else {
      node.style.left = `${pos.left}px`;
      node.style.right = 'auto';
    }
  };

  const schedulePosition = () => {
    if (frameId !== null) cancelAnimationFrame(frameId);
    frameId = requestAnimationFrame(() => {
      frameId = null;
      applyPosition();
    });
  };

  const stop = () => {
    if (frameId !== null) {
      cancelAnimationFrame(frameId);
      frameId = null;
    }
    if (listening) {
      window.removeEventListener('resize', schedulePosition);
      window.removeEventListener('scroll', schedulePosition, true);
      listening = false;
    }
    clearInline();
  };

  const sync = () => {
    if (params.open && params.trigger) {
      if (!listening) {
        window.addEventListener('resize', schedulePosition, { passive: true });
        window.addEventListener('scroll', schedulePosition, { passive: true, capture: true });
        listening = true;
      }
      applyPosition();
      schedulePosition();
    } else {
      stop();
    }
  };

  sync();

  return {
    update(next) {
      params = next;
      sync();
    },
    destroy() {
      stop();
    },
  };
}
