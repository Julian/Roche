import { describe, expect, it, vi } from 'vitest';
import { hasOpenAutoPopover, hasOpenModalDialog, hidePopoverSafely } from './popover';

describe('popover utilities', () => {
  it('safely returns false in non-DOM environments for open checks', () => {
    expect(hasOpenAutoPopover()).toBe(false);
    expect(hasOpenModalDialog()).toBe(false);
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
});
