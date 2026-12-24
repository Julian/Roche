import { afterEach, describe, expect, it } from 'vitest';
import {
  confirmDialog,
  matchesTypedConfirmation,
  normalizeTypedConfirmation,
} from './confirm.svelte';

describe('ConfirmDialogStore', () => {
  afterEach(() => {
    confirmDialog.reset();
  });

  it('resolves true on accept and false on cancel while tracking open state', async () => {
    const p1 = confirmDialog.ask({
      title: 'Delete feed?',
      message: "Delete feed 'Example' and stop polling it?",
      confirmLabel: 'Delete',
      destructive: true,
    });
    expect(confirmDialog.open).toBe(true);
    expect(confirmDialog.options?.title).toBe('Delete feed?');
    expect(confirmDialog.options?.destructive).toBe(true);

    confirmDialog.accept();
    await expect(p1).resolves.toBe(true);
    expect(confirmDialog.open).toBe(false);

    const p2 = confirmDialog.ask({
      title: 'Undo Finished?',
      message: 'Remove this item from your Diary?',
    });
    expect(confirmDialog.open).toBe(true);
    confirmDialog.cancel();
    await expect(p2).resolves.toBe(false);
    expect(confirmDialog.open).toBe(false);
  });

  it('resolves any prior pending confirmation as false and preserves outer trigger focus when replacing an open modal', async () => {
    const outerTrigger = { id: 'trigger' } as unknown as HTMLElement;
    const outerFallback = { id: 'fallback' } as unknown as HTMLElement;
    const first = confirmDialog.ask({
      title: 'First',
      message: 'First message',
      triggerEl: outerTrigger,
      fallbackFocusEl: outerFallback,
    });
    const second = confirmDialog.ask({ title: 'Second', message: 'Second message' });

    await expect(first).resolves.toBe(false);
    expect(confirmDialog.open).toBe(true);
    expect(confirmDialog.options?.title).toBe('Second');
    expect(confirmDialog.options?.triggerEl).toBe(outerTrigger);
    expect(confirmDialog.options?.fallbackFocusEl).toBe(outerFallback);

    confirmDialog.accept();
    await expect(second).resolves.toBe(true);
  });

  it('reset resolves pending confirmation as false and clears options', async () => {
    const pending = confirmDialog.ask({ title: 'Pending', message: 'Navigate away?' });
    confirmDialog.reset();
    await expect(pending).resolves.toBe(false);
    expect(confirmDialog.open).toBe(false);
    expect(confirmDialog.options).toBeNull();
  });

  it('stores typed confirmation options and normalizes spaces and commas cleanly', async () => {
    const pending = confirmDialog.ask({
      title: 'Dismiss 247 New Items',
      message: 'Dismiss all 247 new items in Inbox?',
      confirmLabel: 'Dismiss 247 Items',
      destructive: true,
      requireTypedText: '247',
      requireTypedLabel: 'Type 247 to confirm',
      requireTypedInputMode: 'numeric',
    });

    expect(confirmDialog.options?.requireTypedText).toBe('247');
    expect(confirmDialog.options?.requireTypedLabel).toBe('Type 247 to confirm');
    expect(confirmDialog.options?.requireTypedInputMode).toBe('numeric');

    confirmDialog.cancel();
    await expect(pending).resolves.toBe(false);

    expect(normalizeTypedConfirmation(' 1,247 ')).toBe('1247');
    expect(normalizeTypedConfirmation('2 4 7')).toBe('247');
    expect(normalizeTypedConfirmation(' , , ')).toBe('');

    expect(matchesTypedConfirmation('', undefined)).toBe(true);
    expect(matchesTypedConfirmation('', '   ')).toBe(true);
    expect(matchesTypedConfirmation('', ' , , ')).toBe(true);
    expect(matchesTypedConfirmation('', '247')).toBe(false);
    expect(matchesTypedConfirmation('24', '247')).toBe(false);
    expect(matchesTypedConfirmation('247', '247')).toBe(true);
    expect(matchesTypedConfirmation(' 247 ', '247')).toBe(true);
    expect(matchesTypedConfirmation('1,247', '1247')).toBe(true);
    expect(matchesTypedConfirmation('1 247', '1247')).toBe(true);
  });
});
