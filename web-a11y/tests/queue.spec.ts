import { test, expect } from '@playwright/test';
import { assertAccessible, flushCssTransitions, gotoAndAssertOk } from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';

describeRocheA11y('Roche Web Accessibility — Queue Workflows', (ctx) => {
  test('Queue Finish button turns into Rank button, preserves focus, and handles sibling dismiss + In Progress', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;
    const stamp = Date.now();
    const titleA = `Two-Step Finish Book A ${stamp}`;
    const titleB = `Two-Step Finish Book B ${stamp}`;
    const startedTitle = `Started In-Progress Book ${stamp}`;

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');
    for (const [title, action] of [
      [titleA, 'want'],
      [titleB, 'want'],
      [startedTitle, 'started'],
    ] as const) {
      await page.locator('#queue-add-title').fill(title);
      await page.locator('#queue-add-kind').selectOption('book');
      await page.locator('#queue-add-action').selectOption(action);
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/quick-log')
        ),
        page.locator('aside.queue-rail details form button[type="submit"]').click(),
      ]);
    }

    const rowA = page.locator('.queue-item-row', { hasText: titleA });
    const rowB = page.locator('.queue-item-row', { hasText: titleB });
    const startedRow = page.locator('.catalog-progress-row', { hasText: startedTitle });
    await expect(rowA).toBeVisible();
    await expect(rowB).toBeVisible();
    await expect(startedRow).toBeVisible();

    // 1. Finish the In Progress book -> turns into Rank and survives temporary search filter unmount
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/entries/') && r.url().endsWith('/log')
      ),
      startedRow.locator('button[data-queue-action="finish"]').click(),
    ]);
    await expect(startedRow.locator('button[data-queue-action="rank"]')).toBeVisible();

    const filterInput = page.locator('#queue-filter-input');
    await filterInput.fill(titleA);
    await expect(startedRow).toHaveCount(0);
    await filterInput.fill('');
    await expect(startedRow.locator('button[data-queue-action="rank"]')).toBeVisible();

    // Dismissing the finished In Progress row removes it locally without sending an abandoned log
    let unexpectedLogRequest = false;
    const onReq = (req: { method: () => string; url: () => string }) => {
      if (
        (req.method() === 'POST' && req.url().endsWith('/log')) ||
        (req.method() === 'DELETE' && req.url().includes('/api/v1/catalog/want/'))
      ) {
        unexpectedLogRequest = true;
      }
    };
    page.on('request', onReq);
    await startedRow.locator('button[data-queue-action="dismiss"]').click();
    await expect(startedRow).toHaveCount(0);

    // 2. Finish Book B and dismiss it locally while testing sibling survival
    page.off('request', onReq);
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/')
      ),
      rowB.locator('button[data-queue-action="finish"]').click(),
    ]);
    await expect(rowB.locator('button[data-queue-action="rank"]')).toBeVisible();

    // 3. Keyboard-only Finish -> Enter -> Rank focus retention on Book A
    const finishBtnA = rowA.locator('button[data-queue-action="finish"]');
    await finishBtnA.focus();
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/')
      ),
      page.keyboard.press('Enter'),
    ]);
    const rankBtnA = rowA.locator('button[data-queue-action="rank"]');
    await expect(rankBtnA).toBeVisible();
    await expect(rankBtnA).toHaveText(/Rank/);
    await expect(rankBtnA).toBeFocused();
    await flushCssTransitions(page);
    await assertAccessible(page, '/queue (after Finish -> Rank state)');

    // Dismissing finished Book B does not send DELETE and preserves Book A's Rank button
    page.on('request', onReq);
    await rowB.locator('button[data-queue-action="dismiss"]').click();
    await expect(rowB).toHaveCount(0);
    await expect(rankBtnA).toBeVisible();
    expect(unexpectedLogRequest).toBe(false);
    page.off('request', onReq);

    // Second Enter on focused Rank button navigates straight to ranking
    await rankBtnA.focus();
    await page.keyboard.press('Enter');
    await expect(page).toHaveURL(/\/rank\/books\?focus=/);
  });
});
