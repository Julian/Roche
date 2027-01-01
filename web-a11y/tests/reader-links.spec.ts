import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  flushCssTransitions,
  gotoAndAssertOk,
  withDarkTheme,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import {
  makeArticleSyncEntry,
  makeFeedSyncEntry,
  pairSyncToken,
  pushPeerSync,
} from './fixtures/seed';

describeRocheA11y('Roche Web Accessibility — Inline Reader Link Queueing & Provenance', (ctx) => {
  test('hover popover, keyboard Tab/Escape, + Queue, Alt+Click/Undo, Found In chips, and touch sheet work in light & dark modes', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;

    const feedId = '71000000-0000-4000-8000-000000000001';
    const sourceId = '71000000-0000-4000-8000-000000000002';
    const targetId = '71000000-0000-4000-8000-000000000003';
    const sourceUrl = 'https://editorial.example/on-systems-typography';
    const targetUrl = 'https://editorial.example/referenced-essay';
    const brandNewUrl = 'https://external.example/unseen-follow-up';
    const createdAt = new Date(Date.now() - 5 * 60_000).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');

    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-reader-links-peer');
    const syncRes = await pushPeerSync<{
      entries?: Array<{ id: string; url?: string | null }>;
    }>(baseUrl, token, {
      peer_id: 'a11y-reader-links-peer',
      entries: [
        makeFeedSyncEntry({
          id: feedId,
          kind: 'publication',
          sourceType: 'rss',
          title: 'Systems Journal',
          url: 'https://editorial.example/systems-rss.xml',
          createdAt,
          hlc: `${hlcMs}-0001-rl`,
        }),
        makeArticleSyncEntry({
          id: sourceId,
          title: 'On Systems Typography',
          url: sourceUrl,
          summary: 'Notes on editorial layout systems.',
          contentHtml:
            `<p>Before diving into optical grids, read <a href="${targetUrl}">this article</a> for background.</p>` +
            `<p>For a fresh external reference not yet in your library, see <a href="${brandNewUrl}">another follow-up</a>.</p>`,
          createdAt,
          hlc: `${hlcMs}-0002-rl`,
        }),
        makeArticleSyncEntry({
          id: targetId,
          title: 'Grid Composition Notes',
          url: targetUrl,
          summary: 'Foundational grid ratios and baselines.',
          contentHtml: '<p>Full text of Grid Composition Notes.</p>',
          createdAt,
          hlc: `${hlcMs}-0003-rl`,
        }),
      ],
      collection_entries: [
        {
          collection_id: feedId,
          entry_id: sourceId,
          added_at: createdAt,
          hlc: `${hlcMs}-0004-rl`,
        },
        {
          collection_id: feedId,
          entry_id: targetId,
          added_at: createdAt,
          hlc: `${hlcMs}-0005-rl`,
        },
      ],
    });

    const resolvedSourceId = syncRes.entries?.find((e) => e.url === sourceUrl)?.id ?? sourceId;
    const resolvedTargetId = syncRes.entries?.find((e) => e.url === targetUrl)?.id ?? targetId;

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/reader/${resolvedSourceId}?return_to=%2F`,
      `/reader/${resolvedSourceId}`,
    );
    const prose = page.locator('.reader-prose');
    const inlineLink = prose.locator('a', { hasText: 'this article' });
    const newExternalLink = prose.locator('a', { hasText: 'another follow-up' });
    await expect(inlineLink).toBeVisible();
    await expect(newExternalLink).toBeVisible();

    // Regression guard: hovering/focusing/queuing inline links must NEVER trigger a reader reload.
    let readerReloadCount = 0;
    const onReaderReq = (req: { method: () => string; url: () => string }) => {
      if (
        req.method() === 'GET' &&
        req.url().includes(`/api/v1/items/${resolvedSourceId}/reader`)
      ) {
        readerReloadCount += 1;
      }
    };
    page.on('request', onReaderReq);

    // 1. Hover an uncached external link -> floating popover opens with "+ Queue" & "Copy" and stays open.
    const [newLookupRes] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'GET' && r.url().includes('/api/v1/items/lookup'),
      ),
      newExternalLink.hover(),
    ]);
    expect(newLookupRes.status()).toBe(200);

    const popover = page.locator('.reader-link-popover');
    await expect(popover).toBeVisible();
    await expect(popover.getByRole('button', { name: '+ Queue' })).toBeVisible();
    await expect(popover.getByRole('button', { name: 'Copy' })).toBeVisible();
    // Wait briefly to guarantee Svelte 5 $effect does not auto-close the popover or reload the reader.
    await page.waitForTimeout(150);
    await expect(popover).toBeVisible();
    expect(readerReloadCount).toBe(0);

    await assertAccessible(page, '/reader (link popover light)');
    await withDarkTheme(page, async () => {
      await newExternalLink.hover();
      await expect(popover).toBeVisible();
      await assertAccessible(page, '/reader (link popover dark)');
    });

    // 2. Keyboard Tab enters popover controls, and Escape closes cleanly without re-opening or navigating back.
    await expect(popover).toHaveCount(0);
    await newExternalLink.focus();
    await expect(popover).toBeVisible();
    await page.keyboard.press('Tab');
    await expect(popover.getByRole('button', { name: '+ Queue' })).toBeFocused();
    await page.keyboard.press('Escape');
    await expect(popover).toHaveCount(0);
    await expect(page).toHaveURL(new RegExp(`/reader/${resolvedSourceId}`));
    await expect(newExternalLink).toBeFocused();
    await page.waitForTimeout(100);
    await expect(popover).toHaveCount(0);

    // 3. Hover an existing Inbox link ("this article") -> shows "In Inbox", "+ Queue", "Open in Reader".
    const [existingLookupRes] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'GET' && r.url().includes('/api/v1/items/lookup'),
      ),
      inlineLink.hover(),
    ]);
    expect(existingLookupRes.status()).toBe(200);
    await expect(popover).toBeVisible();
    await expect(popover).toContainText('In Inbox');
    await expect(popover.getByRole('button', { name: '+ Queue' })).toBeVisible();
    await expect(popover.getByRole('link', { name: 'Open in Reader' })).toBeVisible();

    // Click "+ Queue" -> attaches found_in provenance + adds to Queue without reloading the article.
    const [attachRes] = await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes(`/api/v1/items/${resolvedTargetId}/found-in`),
      ),
      popover.getByRole('button', { name: '+ Queue' }).click(),
    ]);
    expect(attachRes.status()).toBe(200);
    await expect(popover).toContainText('✓ In Queue');
    await expect(popover.getByRole('button', { name: 'Remove from Queue' })).toBeVisible();
    await expect(page.locator('#roche-toast-region')).toContainText('Added to Queue');
    expect(readerReloadCount).toBe(0);

    // 4. Remove from Queue via popover, then re-queue with Alt+Click and test toast Undo.
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'DELETE' && r.url().includes(`/entries/${resolvedTargetId}`),
      ),
      popover.getByRole('button', { name: 'Remove from Queue' }).click(),
    ]);
    await expect(popover.getByRole('button', { name: '+ Queue' })).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(popover).toHaveCount(0);

    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes(`/api/v1/items/${resolvedTargetId}/found-in`),
      ),
      inlineLink.click({ modifiers: ['Alt'] }),
    ]);
    await expect(page.locator('#roche-toast-region')).toContainText('Added to Queue');
    expect(readerReloadCount).toBe(0);

    // Clicking Undo on the toast calls /undo-queue cleanly without leaving the article.
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes(`/api/v1/items/${resolvedTargetId}/undo-queue`),
      ),
      page.locator('#roche-toast-region .roche-toast-undo').last().click(),
    ]);
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes(`/api/v1/items/${resolvedTargetId}/found-in`),
      ),
      inlineLink.click({ modifiers: ['Alt'] }),
    ]);
    await expect(page.locator('#roche-toast-region')).toContainText('Added to Queue');

    // 5. Touch tap opens accessible Link Action Sheet (#roche-reader-link-sheet) and passes Axe.
    await inlineLink.evaluate((el) => {
      el.dispatchEvent(
        new PointerEvent('pointerdown', {
          bubbles: true,
          cancelable: true,
          pointerType: 'touch',
        }),
      );
      el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }));
    });
    const sheet = page.locator('#roche-reader-link-sheet');
    await expect(sheet).toBeVisible();
    await expect(sheet).toContainText('Grid Composition Notes');
    await expect(sheet).toContainText('✓ In Queue');
    await expect(sheet.getByRole('link', { name: 'Open in Reader' })).toBeVisible();
    await assertAccessible(page, '/reader (touch link sheet light)');
    await page.keyboard.press('Escape');
    await expect(sheet).not.toBeVisible();
    await page.waitForTimeout(100);
    await expect(popover).toHaveCount(0);
    expect(readerReloadCount).toBe(0);

    page.off('request', onReaderReq);

    // 6. Queue page displays "via On Systems Typography" provenance cue and passes Axe.
    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');
    const queueRow = page.locator('.queue-item-row', { hasText: 'Grid Composition Notes' });
    await expect(queueRow).toBeVisible();
    await expect(queueRow).toContainText('via On Systems Typography');
    await assertAccessible(page, '/queue (FoundInCue light)');
    await withDarkTheme(page, async () => {
      await assertAccessible(page, '/queue (FoundInCue dark)');
    });

    // 7. Queued article Reader header displays "Found in On Systems Typography" chip, passes Axe,
    //    and clicking it jumps straight back to the source article with "Back to Previous".
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/reader/${resolvedTargetId}?return_to=%2Fqueue`,
      `/reader/${resolvedTargetId}`,
    );
    const foundInLink = page.locator('a.reader-found-in-chip', {
      hasText: 'Found in On Systems Typography',
    });
    await expect(foundInLink).toBeVisible();
    await assertAccessible(page, '/reader (Found In header chip light)');
    await withDarkTheme(page, async () => {
      await assertAccessible(page, '/reader (Found In header chip dark)');
    });

    await foundInLink.click();
    await expect(page).toHaveURL(new RegExp(`/reader/${resolvedSourceId}`));
    await expect(page.getByRole('link', { name: /Back to Previous/ })).toBeVisible();
    await flushCssTransitions(page);
  });
});
