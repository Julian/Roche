import { describe, expect, it, vi } from 'vitest';
import {
  createPopoverHandlers,
  hasOpenAutoPopover,
  hasOpenModalDialog,
  hidePopoverSafely,
  isInteractivePopoverEl,
} from './popover';

describe('popover utilities', () => {
  it('safely returns false in non-DOM environments for open checks', () => {
    expect(hasOpenAutoPopover()).toBe(false);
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

  it('detects both native interactive popovers and open bits-ui floating popovers/menus', () => {
    const querySelector = vi.fn((sel: string) =>
      sel.includes('[data-bits-floating-content-wrapper] [data-state="open"]')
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
      expect(querySelector).toHaveBeenCalledWith(
        '[popover="auto"]:popover-open, [popover="manual"][data-popover-interactive]:popover-open, [data-bits-floating-content-wrapper] [data-state="open"]',
      );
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
});
