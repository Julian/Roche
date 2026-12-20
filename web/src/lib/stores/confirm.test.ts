import { afterEach, describe, expect, it } from 'vitest';
import { confirmDialog } from './confirm.svelte';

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

  it('resolves any prior pending confirmation as false when a new confirmation opens', async () => {
    const first = confirmDialog.ask({ title: 'First', message: 'First message' });
    const second = confirmDialog.ask({ title: 'Second', message: 'Second message' });

    await expect(first).resolves.toBe(false);
    expect(confirmDialog.open).toBe(true);
    expect(confirmDialog.options?.title).toBe('Second');

    confirmDialog.accept();
    await expect(second).resolves.toBe(true);
  });
});
