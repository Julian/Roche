import { describe, expect, it, vi } from 'vitest';
import {
  anchorPopoverFallback,
  computeAnchoredPopoverPosition,
  createPopoverHandlers,
  hasOpenAutoPopover,
  hasOpenModalDialog,
  hasOpenNativeAutoPopover,
  hidePopoverSafely,
  isInteractivePopoverEl,
  isPopoverHorizontallyStretched,
} from './popover';

describe('popover utilities', () => {
  it('safely returns false in non-DOM environments for open checks', () => {
    expect(hasOpenAutoPopover()).toBe(false);
    expect(hasOpenNativeAutoPopover()).toBe(false);
    expect(hasOpenModalDialog()).toBe(false);
  });

  it('distinguishes interactive popovers from non-interactive manual popovers', () => {
    const autoEl = {
      getAttribute: (name: string) => (name === 'popover' ? 'auto' : null),
      hasAttribute: () => false,
    } as unknown as HTMLElement;
    const interactiveManualEl = {
      getAttribute: (name: string) => (name === 'popover' ? 'manual' : null),
      hasAttribute: (name: string) => name === 'data-popover-interactive',
    } as unknown as HTMLElement;
    const toastManualEl = {
      getAttribute: (name: string) => (name === 'popover' ? 'manual' : null),
      hasAttribute: () => false,
    } as unknown as HTMLElement;

    expect(isInteractivePopoverEl(autoEl)).toBe(true);
    expect(isInteractivePopoverEl(interactiveManualEl)).toBe(true);
    expect(isInteractivePopoverEl(toastManualEl)).toBe(false);
    expect(isInteractivePopoverEl(null)).toBe(false);
  });

  it('detects native auto popovers separately from interactive manual popovers', () => {
    const querySelector = vi.fn((sel: string) =>
      sel.includes('[popover="manual"][data-popover-interactive]:popover-open')
        ? ({} as Element)
        : null,
    );
    const prevDocument = globalThis.document;
    Object.defineProperty(globalThis, 'document', {
      value: { querySelector },
      configurable: true,
      writable: true,
    });
    try {
      expect(hasOpenAutoPopover()).toBe(true);
      expect(hasOpenNativeAutoPopover()).toBe(false);
      expect(querySelector).toHaveBeenCalledWith(
        '[popover="auto"]:popover-open, [popover="manual"][data-popover-interactive]:popover-open',
      );
      expect(querySelector).toHaveBeenCalledWith('[popover="auto"]:popover-open');
    } finally {
      Object.defineProperty(globalThis, 'document', {
        value: prevDocument,
        configurable: true,
        writable: true,
      });
    }
  });

  it('calls hidePopover only when element matches :popover-open', () => {
    const hidePopover = vi.fn();
    const openEl = {
      matches: vi.fn((sel: string) => sel === ':popover-open'),
      hidePopover,
    } as unknown as HTMLElement;

    hidePopoverSafely(openEl);
    expect(hidePopover).toHaveBeenCalledTimes(1);

    const closedHide = vi.fn();
    const closedEl = {
      matches: vi.fn(() => false),
      hidePopover: closedHide,
    } as unknown as HTMLElement;

    hidePopoverSafely(closedEl);
    expect(closedHide).not.toHaveBeenCalled();

    // Ignores null, unsupported elements, and thrown errors gracefully
    expect(() => hidePopoverSafely(null)).not.toThrow();
    expect(() => hidePopoverSafely({} as HTMLElement)).not.toThrow();
    const throwingEl = {
      matches: () => {
        throw new Error('unsupported selector');
      },
      hidePopover: vi.fn(),
    } as unknown as HTMLElement;
    expect(() => hidePopoverSafely(throwingEl)).not.toThrow();
  });

  it('coordinates native popover open state, initial focus, and trigger focus restoration', () => {
    let open = false;
    const panelFocus = vi.fn();
    const triggerFocus = vi.fn();
    const hidePopover = vi.fn();
    const onBeforeOpen = vi.fn();

    const panelEl = {
      focus: panelFocus,
      matches: vi.fn((sel: string) => sel === ':popover-open' && open),
      hidePopover,
    } as unknown as HTMLElement;
    const triggerEl = { focus: triggerFocus } as unknown as HTMLElement;

    const handlers = createPopoverHandlers({
      getPopoverEl: () => panelEl,
      getTriggerEl: () => triggerEl,
      isOpen: () => open,
      setOpen: (next) => {
        open = next;
      },
      onBeforeOpen,
    });

    handlers.onbeforetoggle({ newState: 'open' } as ToggleEvent);
    expect(open).toBe(true);
    expect(onBeforeOpen).toHaveBeenCalledTimes(1);

    handlers.ontoggle({ newState: 'open' } as ToggleEvent);
    expect(panelFocus).toHaveBeenCalledTimes(1);

    handlers.close(true);
    expect(hidePopover).toHaveBeenCalledTimes(1);
    expect(open).toBe(false);
    expect(triggerFocus).toHaveBeenCalledTimes(1);

    // Closing without restoring focus does not focus trigger
    handlers.onbeforetoggle({ newState: 'open' } as ToggleEvent);
    handlers.close(false);
    expect(open).toBe(false);
    expect(triggerFocus).toHaveBeenCalledTimes(1);

    // Native light-dismiss closed toggle syncs state back to false
    open = true;
    handlers.ontoggle({ newState: 'closed' } as ToggleEvent);
    expect(open).toBe(false);
  });

  it('computes viewport-clamped anchored popover coordinates with bottom-edge flip', () => {
    // Standard right-aligned placement below trigger
    expect(
      computeAnchoredPopoverPosition(
        { top: 100, bottom: 132, left: 900, right: 980 },
        { width: 300, height: 220 },
        { width: 1280, height: 800 },
      ),
    ).toEqual({ top: 138, left: 680 });

    // Flips above trigger when below overflows bottom viewport margin
    expect(
      computeAnchoredPopoverPosition(
        { top: 640, bottom: 672, left: 900, right: 980 },
        { width: 300, height: 220 },
        { width: 1280, height: 800 },
      ),
    ).toEqual({ top: 414, left: 680 });

    // Clamps horizontally inside narrow mobile viewport
    expect(
      computeAnchoredPopoverPosition(
        { top: 80, bottom: 112, left: 16, right: 120 },
        { width: 300, height: 200 },
        { width: 360, height: 640 },
      ),
    ).toEqual({ top: 118, left: 12 });
  });

  it('detects mobile horizontally stretched popovers without falsely flagging desktop panels', () => {
    // Mobile 375px with 0.75rem (12.75px at 17px root) left/right stretch
    expect(isPopoverHorizontallyStretched({ left: 12.75, right: 362.25, width: 349.5 }, 375)).toBe(
      true,
    );
    // Mobile 880px at 24px scaled root font size (0.75rem = 18px)
    expect(isPopoverHorizontallyStretched({ left: 18, right: 862, width: 844 }, 880)).toBe(true);
    // Desktop 1280px fixed-width panel anchored near right edge
    expect(isPopoverHorizontallyStretched({ left: 952, right: 1256, width: 304 }, 1280)).toBe(false);
    // Desktop 881px fixed-width panel
    expect(isPopoverHorizontallyStretched({ left: 553, right: 857, width: 304 }, 881)).toBe(false);
  });

  it('positions popovers in anchorPopoverFallback without clobbering mobile full-width right inset', () => {
    const listeners = new Map<string, Set<EventListener>>();
    const frames = new Map<number, FrameRequestCallback>();
    let nextFrame = 1;
    let viewportWidth = 1280;
    const viewportHeight = 800;

    const fakeWindow = {
      get innerWidth() {
        return viewportWidth;
      },
      get innerHeight() {
        return viewportHeight;
      },
      addEventListener(type: string, cb: EventListener) {
        let set = listeners.get(type);
        if (!set) {
          set = new Set();
          listeners.set(type, set);
        }
        set.add(cb);
      },
      removeEventListener(type: string, cb: EventListener) {
        listeners.get(type)?.delete(cb);
      },
    };

    const prevWindow = globalThis.window;
    const prevCss = globalThis.CSS;
    const prevRaf = globalThis.requestAnimationFrame;
    const prevCaf = globalThis.cancelAnimationFrame;

    Object.defineProperty(globalThis, 'window', {
      value: fakeWindow,
      configurable: true,
      writable: true,
    });
    Object.defineProperty(globalThis, 'CSS', {
      value: { supports: () => false },
      configurable: true,
      writable: true,
    });
    Object.defineProperty(globalThis, 'requestAnimationFrame', {
      value: (cb: FrameRequestCallback) => {
        const id = nextFrame++;
        frames.set(id, cb);
        return id;
      },
      configurable: true,
      writable: true,
    });
    Object.defineProperty(globalThis, 'cancelAnimationFrame', {
      value: (id: number) => {
        frames.delete(id);
      },
      configurable: true,
      writable: true,
    });

    const flushFrames = () => {
      const pending = [...frames.values()];
      frames.clear();
      for (const cb of pending) cb(0);
    };

    try {
      const style = { top: '', left: '', right: '', bottom: '' };
      let triggerRect = { top: 100, bottom: 132, left: 900, right: 980 };
      const triggerEl = {
        getBoundingClientRect: () => triggerRect,
      } as unknown as HTMLElement;

      // Simulates real browser CSS: on mobile (<= 880px), left/right stretch ONLY applies
      // when inline `left`/`right` have been cleared first.
      const panelEl = {
        style,
        getBoundingClientRect: () => {
          if (viewportWidth <= 880 && style.right === '' && style.left === '') {
            return { left: 12.75, right: viewportWidth - 12.75, width: viewportWidth - 25.5, height: 240 };
          }
          return { left: 952, right: 1256, width: 304, height: 220 };
        },
      } as unknown as HTMLElement;

      const action = anchorPopoverFallback(panelEl, {
        trigger: triggerEl,
        open: true,
        gap: 6,
        margin: 12,
        align: 'right',
      });
      flushFrames();

      // Desktop: positions both top and left, overrides CSS right with 'auto'
      expect(style).toEqual({ top: '138px', left: '676px', right: 'auto', bottom: 'auto' });

      // Resize down to mobile (<= 880px): clears inline styles before measuring, detects
      // horizontal stretch, and leaves left/right empty so CSS full-width stretch stays intact
      viewportWidth = 375;
      triggerRect = { top: 70, bottom: 102, left: 260, right: 355 };
      for (const cb of listeners.get('resize') ?? []) cb(new Event('resize'));
      flushFrames();
      expect(style).toEqual({ top: '108px', left: '', right: '', bottom: 'auto' });

      // Closing clears inline styles and unregisters window listeners
      action.update({ trigger: triggerEl, open: false, gap: 6, margin: 12, align: 'right' });
      expect(style).toEqual({ top: '', left: '', right: '', bottom: '' });
      expect(listeners.get('resize')?.size ?? 0).toBe(0);
      expect(listeners.get('scroll')?.size ?? 0).toBe(0);

      action.destroy();
    } finally {
      Object.defineProperty(globalThis, 'window', {
        value: prevWindow,
        configurable: true,
        writable: true,
      });
      Object.defineProperty(globalThis, 'CSS', {
        value: prevCss,
        configurable: true,
        writable: true,
      });
      Object.defineProperty(globalThis, 'requestAnimationFrame', {
        value: prevRaf,
        configurable: true,
        writable: true,
      });
      Object.defineProperty(globalThis, 'cancelAnimationFrame', {
        value: prevCaf,
        configurable: true,
        writable: true,
      });
    }
  });
});
