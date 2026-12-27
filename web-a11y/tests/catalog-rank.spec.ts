import { test, expect } from '@playwright/test';
import { assertAccessible, assertNoHorizontalOverflow, gotoAndAssertOk } from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';

describeRocheA11y('Roche Web Accessibility — Catalog, Lists & Rank Board', (ctx) => {
  test('entry detail, list creation/add form, and interactive rank board pass axe + keyboard focus checks', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;

    // 1. Entry detail page from populated list
    await gotoAndAssertOk(page, baseUrl, '/lists/design-classics', '/lists/design-classics');
    const firstEntryLink = page.locator('table.ranked a[href^="/entries/"]').first();
    await expect(firstEntryLink).toBeVisible();
    const entryHref = await firstEntryLink.getAttribute('href');
    expect(entryHref).toBeTruthy();
    await gotoAndAssertOk(page, baseUrl, entryHref!, entryHref!);
    await expect(page.locator('main#roche-main h2')).toBeVisible();
    await assertAccessible(page, entryHref!);

    // Entry edit drawer protects unsaved edits on Escape, Edit toggle, nav link click, & Cancel
    await page.locator('button[aria-label="Edit entry metadata"]').click();
    const entryTitleInput = page.locator('#edit-title');
    await expect(entryTitleInput).toBeVisible();
    const origEntryTitle = await entryTitleInput.inputValue();
    await entryTitleInput.fill(`${origEntryTitle} (Draft)`);
    await page.keyboard.press('Escape');
    const confirmDialog = page.locator('#roche-confirm-dialog');
    await expect(confirmDialog).toBeVisible();
    await expect(confirmDialog).toContainText('Discard unsaved changes?');
    await confirmDialog.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(confirmDialog).not.toBeVisible();
    await expect(entryTitleInput).toHaveValue(`${origEntryTitle} (Draft)`);
    // Clicking the Edit toggle button while dirty also asks before closing
    await page.locator('button[aria-label="Edit entry metadata"]').click();
    await expect(confirmDialog).toBeVisible();
    await confirmDialog.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(entryTitleInput).toHaveValue(`${origEntryTitle} (Draft)`);
    // Clicking a navigation link while dirty triggers the SPA navigation discard guard
    const navLink = page.locator('nav.primary-nav a[href="/feeds"]');
    if (await navLink.isVisible()) {
      await navLink.click();
      await expect(confirmDialog).toBeVisible();
      await confirmDialog.locator('button', { hasText: 'Keep Editing' }).click();
      await expect(confirmDialog).not.toBeVisible();
      await expect(page).toHaveURL(new RegExp(entryHref!.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')));
      await expect(entryTitleInput).toHaveValue(`${origEntryTitle} (Draft)`);
    }
    await page.locator('#entry-edit-drawer button', { hasText: 'Cancel' }).click();
    await expect(confirmDialog).toBeVisible();
    await confirmDialog.locator('button', { hasText: 'Discard' }).click();
    await expect(confirmDialog).not.toBeVisible();
    await expect(page.locator('#entry-edit-drawer')).toBeHidden();

    // 2. Real form flow: create a manual list and add a work via the actual template controls
    await gotoAndAssertOk(page, baseUrl, '/lists', '/lists');
    const createToggle = page.locator('button.js-new-list-toggle', {
      hasText: 'New List',
    });
    await expect(createToggle).toBeVisible();
    await createToggle.click();
    const listTitleInput = page.locator('#list-title');
    await expect(listTitleInput).toBeVisible();
    await listTitleInput.fill('Accessibility Audit List');
    await Promise.all([
      page.waitForURL((url) => url.pathname.startsWith('/lists/') && url.pathname !== '/lists/'),
      page.locator('form[data-list-form="create"] button[type="submit"]').click(),
    ]);
    const createdListPath = new URL(page.url()).pathname;
    await expect(page.locator('main#roche-main h2')).toContainText('Accessibility Audit List');
    await assertAccessible(page, `${createdListPath} (empty manual list)`);

    const addTitleInput = page.locator('#add-title');
    await expect(addTitleInput).toBeVisible();
    await addTitleInput.fill('A Pattern Language');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/entries/resolve')
      ),
      page.locator('form[data-list-form="add"] button[type="submit"]').click(),
    ]);
    await expect(page.locator('table.ranked')).toContainText('A Pattern Language');
    await assertAccessible(page, `${createdListPath} (populated manual list)`);

    // 3. Interactive rank board: axe audit + keyboard focus preservation + tie toggle Label-in-Name
    await gotoAndAssertOk(page, baseUrl, '/rank/design-classics', '/rank/design-classics');
    await expect(page.locator('.js-rank-card').first()).toBeVisible();
    await expect(page.locator('.js-rank-card').first().locator('.js-card-up')).toBeDisabled();
    await expect(page.locator('.js-rank-card').last().locator('.js-card-down')).toBeDisabled();
    await assertAccessible(page, '/rank/design-classics (initial)');

    // Focus card #2's Move Up button, activate it, and verify focus stays inside the card (transfers cleanly when Move Up disables at top)
    const secondCardUpBtn = page.locator('.js-rank-card').nth(1).locator('.js-card-up');
    await secondCardUpBtn.focus();
    await secondCardUpBtn.click();
    const activeIsStillMoveButton = await page.evaluate(() => {
      const el = document.activeElement;
      return Boolean(el && (el.classList.contains('js-card-up') || el.classList.contains('js-card-down')));
    });
    expect(activeIsStillMoveButton, 'Focus was lost after reordering rank card').toBe(true);

    // Toggle Tie on card #2 and re-run axe to verify Untie state passes Label-in-Name & ARIA checks
    const secondCardTieBtn = page.locator('.js-rank-card').nth(1).locator('.js-card-tie');
    await secondCardTieBtn.click();
    await expect(secondCardTieBtn).toHaveAttribute('aria-pressed', 'true');
    await expect(secondCardTieBtn).toHaveText('Untie');
    await assertNoHorizontalOverflow(page, '/rank/design-classics (after move & tie)');
    await assertAccessible(page, '/rank/design-classics (after move & tie)');

    // Dynamically reduce cluster size from 4 -> 3, verify Skip button remains enabled and excluded tray appears,
    // then manually exclude 1 more card down to floor 2, then restore all and verify size pill syncs back to 4
    const size3Pill = page.locator('.js-rank-size-opt[data-rank-k="3"]');
    await expect(size3Pill).toBeVisible();
    await size3Pill.click();
    await expect(page.locator('.js-rank-card')).toHaveCount(3);
    await expect(page.locator('.js-rank-excluded-tray')).toBeVisible();
    await expect(page.locator('.js-rank-excluded-label')).toContainText('Set aside at this size (1)');
    await expect(page.locator('.js-rank-restore-chip')).toHaveCount(1);
    await expect(page.locator('#rank-skip-form button[type="submit"]')).toBeEnabled();
    await assertAccessible(page, '/rank/design-classics (resized to 3)');

    await page.locator('.js-rank-card').last().locator('.js-card-exclude').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(2);
    await expect(page.locator('.js-rank-card').first().locator('.js-card-exclude')).toBeDisabled();
    await expect(page.locator('.js-rank-excluded-label')).toContainText('Left out of this comparison (2)');
    await expect(page.locator('.js-rank-restore-chip')).toHaveCount(2);
    await assertAccessible(page, '/rank/design-classics (excluded down to 2)');

    await page.locator('.js-rank-restore-all').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(4);
    await expect(page.locator('.js-rank-excluded-tray')).toBeHidden();
    await expect(page.locator('.js-rank-size-opt[data-rank-k="4"]')).toHaveAttribute(
      'aria-current',
      'true'
    );
    await page.keyboard.press('+');
    await expect(page.locator('.js-rank-card')).toHaveCount(4);

    // Skipping when all items in the list are already shown stays on the board without falsely settling
    await page.locator('#rank-skip-form button[type="submit"]').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(4);
    await expect(page.locator('.settled-card')).toHaveCount(0);
    await expect(page.locator('#roche-toast-region')).toContainText(
      'All items are shown — lower Compare size to swap items',
    );
    await page.locator('#roche-toast-region .roche-toast-close').first().click();

    // Submit the comparison, verify Undo banner, then verify RankedTable renders numeric ScoreMark values cleanly
    const [submitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit')
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(submitResp.status()).toBe(201);
    await expect(page.locator('.undo-banner')).toBeVisible();

    await gotoAndAssertOk(page, baseUrl, '/lists/design-classics', '/lists/design-classics');
    await expect(page.locator('table.ranked tbody tr').first()).toBeVisible();
    const scoreCells = page.locator('table.ranked .score-num');
    await expect(scoreCells).toHaveCount(4);
    const firstScoreText = (await scoreCells.first().textContent())?.trim() ?? '';
    expect(firstScoreText).toMatch(/^\d+\.\d$/);
    const vpWidth = page.viewportSize()?.width ?? 1280;
    if (vpWidth > 600) {
      await expect(scoreCells.first()).toBeVisible();
    }
    await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked with ScoreMark)');
    await assertAccessible(page, '/lists/design-classics (ranked with ScoreMark)');

    // 3b. Focused ranking board (k=2 on the #1 tied book so Round 2 stays deterministically active):
    //     Placing badge, de-emphasized round badge, quiet provisional rank, "Stop Placing" preserving Undo,
    //     and "Keep Refining" with min_rounds + max_rounds and clean covered/skip/random params
    const topRankedHref = await page
      .locator('table.ranked tbody tr')
      .first()
      .locator('a[href^="/entries/"]')
      .first()
      .getAttribute('href');
    expect(topRankedHref).toBeTruthy();
    const focusEntryId = topRankedHref!.replace(/^\/entries\//, '').split('?')[0]!;
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/rank/design-classics?focus=${encodeURIComponent(focusEntryId)}&k=2`,
      '/rank/design-classics',
    );
    await expect(page.locator('.js-rank-card')).toHaveCount(2);
    await expect(page.locator('.js-rank-card .badge', { hasText: 'Placing' })).toHaveCount(1);
    const roundBadge = page.locator('.rank-round-badge');
    await expect(roundBadge).toHaveText('Round 1');
    await expect(roundBadge).not.toContainText('of ');
    await expect(page.locator('.rank-provisional')).toContainText(/Provisional ~#\d+ of \d+/);
    await assertNoHorizontalOverflow(page, '/rank/design-classics (focused round 1)');
    await assertAccessible(page, '/rank/design-classics (focused round 1)');

    // Tie the pair in Round 1 so the focused item keeps a confusable neighbor for Round 2
    await page.locator('.js-rank-card').nth(1).locator('.js-card-tie').click();
    const [focusSubmitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(focusSubmitResp.status()).toBe(201);
    await expect(roundBadge).toHaveText('Round 2');
    const stopPlacingLink = page.locator('.rank-rail a', { hasText: 'Stop Placing' });
    await expect(stopPlacingLink).toBeVisible();
    await expect(page.locator('.rank-rail a', { hasText: 'Done Placing' })).toHaveCount(0);
    await stopPlacingLink.click();

    await expect(page.locator('.settled-card')).toBeVisible();
    await expect(page.locator('.undo-banner')).toBeVisible();
    await expect(roundBadge).toHaveText('1 round');
    await expect(page.locator('.settled-card')).toContainText('after 1 comparison round.');
    const keepRefiningLink = page.locator('.settled-card a', { hasText: 'Keep Refining' });
    await expect(keepRefiningLink).toBeVisible();
    const keepRefiningHref = await keepRefiningLink.getAttribute('href');
    expect(keepRefiningHref).toContain('min_rounds=3');
    expect(keepRefiningHref).toContain('max_rounds=6');
    expect(keepRefiningHref).not.toContain('covered=');
    expect(keepRefiningHref).not.toContain('skip=');
    expect(keepRefiningHref).not.toContain('random=');
    await assertNoHorizontalOverflow(page, '/rank/design-classics (focused settled)');
    await assertAccessible(page, '/rank/design-classics (focused settled)');

    // Clicking "Keep Refining" resumes active comparison rounds instead of re-settling
    await keepRefiningLink.click();
    await expect(page.locator('.js-rank-card')).toHaveCount(2);
    await expect(roundBadge).toHaveText('Round 2');

    // 3c. Focused "Keep Refining" at default k on the 4-item list stays active across refinement rounds
    await page.evaluate(() => {
      document.cookie = 'roche_rank_k=5; Path=/; Max-Age=31536000; SameSite=Lax';
    });
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/rank/design-classics?focus=${encodeURIComponent(focusEntryId)}`,
      '/rank/design-classics',
    );
    await expect(page.locator('.js-rank-card').nth(1)).toBeVisible();
    const tieAllBtn = page.locator('.rank-actions button', { hasText: 'Tie All' });
    await expect(tieAllBtn).toHaveAttribute('aria-pressed', 'false');
    await tieAllBtn.click();
    await expect(tieAllBtn).toHaveAttribute('aria-pressed', 'true');
    const [defaultKSubmitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.waitForResponse(
        (r) =>
          r.request().method() === 'GET' &&
          r.url().includes('/session') &&
          r.url().includes('round=1'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(defaultKSubmitResp.status()).toBe(201);
    await expect(page.locator('.undo-banner')).toBeVisible();
    await expect(page.locator('.settled-card, .rank-rail a:has-text("Stop Placing")')).toBeVisible();
    if ((await page.locator('.settled-card').count()) === 0) {
      await page.locator('.rank-rail a', { hasText: 'Stop Placing' }).click();
    }
    await expect(page.locator('.settled-card')).toBeVisible();
    await expect(page.locator('.undo-banner')).toBeVisible();
    await page.locator('.settled-card a', { hasText: 'Keep Refining' }).click();
    await expect(page.locator('.settled-card')).toHaveCount(0);
    await expect(page.locator('.js-rank-card').nth(1)).toBeVisible();
    await expect(roundBadge).toHaveText('Round 2');
    await page.locator('.rank-actions button', { hasText: 'Tie All' }).click();
    const [refineRoundSubmitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(refineRoundSubmitResp.status()).toBe(201);
    await expect(page.locator('.settled-card')).toHaveCount(0);
    await expect(page.locator('.js-rank-card').nth(1)).toBeVisible();
    await expect(roundBadge).toHaveText('Round 3');
    await page.locator('.rank-rail a', { hasText: 'Stop Placing' }).click();
    await expect(page.locator('.settled-card')).toBeVisible();
    await expect(page.locator('.undo-banner')).toBeVisible();
    await expect(roundBadge).toHaveText('2 rounds');
    await expect(page.locator('.settled-card')).toContainText('after 2 comparison rounds.');

    // 3d. Manual exclude (`×`) + Submit preserves Compare size (k=4) instead of shrinking to 3
    await gotoAndAssertOk(page, baseUrl, '/rank/design-classics?k=4', '/rank/design-classics');
    await expect(page.locator('.js-rank-card').nth(2)).toBeVisible();
    const initialCardsBeforeExclude = await page.locator('.js-rank-card').count();
    await page.locator('.js-rank-card').last().locator('.js-card-exclude').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(initialCardsBeforeExclude - 1);
    await expect(page.locator('.js-rank-size-opt[data-rank-k="4"]')).toHaveAttribute(
      'aria-current',
      'true',
    );
    await expect(page.locator('.js-rank-size-note')).toContainText('(1 excluded)');
    const [excludeSubmitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(excludeSubmitResp.status()).toBe(201);
    const excludeSubmitPayload = excludeSubmitResp.request().postDataJSON() as { k?: number } | null;
    expect(excludeSubmitPayload?.k).toBe(4);
    await expect(page.locator('.js-rank-card').nth(1)).toBeVisible();
    await expect(page.locator('.js-rank-size-opt[data-rank-k="4"]')).toHaveAttribute(
      'aria-current',
      'true',
    );
    expect(new URL(page.url()).searchParams.get('k')).toBe('4');
    expect(await page.evaluate(() => document.cookie)).toContain('roche_rank_k=4');

    // 3e & 3f. Dedicated fresh 7-book list for deterministic Stop Placing k-preservation and
    //          well-calibrated unfocused Keep Comparing (random=1 -> submit clears random)
    const sessionAuthResp = await page.request.get(`${baseUrl}/api/v1/auth/session`);
    expect(sessionAuthResp.ok()).toBe(true);
    const sessionAuthJson = (await sessionAuthResp.json()) as { csrf_token?: string };
    expect(sessionAuthJson.csrf_token).toBeTruthy();
    const csrfHeaders = { 'X-Roche-Csrf': sessionAuthJson.csrf_token! };

    const createCalListResp = await page.request.post(`${baseUrl}/api/v1/catalog/lists`, {
      headers: csrfHeaders,
      data: { title: 'Calibration Smoke List' },
    });
    expect(createCalListResp.ok()).toBe(true);
    const calListJson = (await createCalListResp.json()) as { slug?: string | null; id: string };
    const calSlug = calListJson.slug || calListJson.id;
    const calIds: string[] = [];
    for (const title of [
      'Calibration Book Alpha',
      'Calibration Book Beta',
      'Calibration Book Gamma',
      'Calibration Book Delta',
      'Calibration Book Epsilon',
      'Calibration Book Zeta',
      'Calibration Book Eta',
    ]) {
      const addResp = await page.request.post(
        `${baseUrl}/api/v1/catalog/lists/${encodeURIComponent(calSlug)}/entries/resolve`,
        {
          headers: csrfHeaders,
          data: { title_or_id: title, kind: 'book' },
        },
      );
      expect(addResp.ok()).toBe(true);
      const addJson = (await addResp.json()) as { entry: { id: string } };
      calIds.push(addJson.entry.id);
    }

    // Seed the 6 peer books as compared anchors (tied) so focused placement of Alpha at k=4
    // deals 3 peers in Round 1 and the remaining 3 peers in Round 2 (guaranteed active Round 2).
    const seedPeersResp = await page.request.post(
      `${baseUrl}/api/v1/catalog/rank/${encodeURIComponent(calSlug)}/submit`,
      {
        headers: csrfHeaders,
        data: { ordering: [calIds.slice(1)], want: false, k: 4 },
      },
    );
    expect(seedPeersResp.status()).toBe(201);

    // 3e. Focused in-memory Compare size shrink (`k=4 -> Compare 2`) is preserved across
    //     `Stop Placing -> Keep Refining` instead of snapping back to URL `k=4`
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/rank/${encodeURIComponent(calSlug)}?focus=${encodeURIComponent(calIds[0]!)}&k=4`,
      `/rank/${encodeURIComponent(calSlug)}`,
    );
    await expect(page.locator('.js-rank-card')).toHaveCount(4);
    await page.locator('.rank-actions button', { hasText: 'Tie All' }).click();
    const [shrinkFocusSubmitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.waitForResponse(
        (r) =>
          r.request().method() === 'GET' &&
          r.url().includes('/session') &&
          r.url().includes('round=1'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(shrinkFocusSubmitResp.status()).toBe(201);
    await expect(roundBadge).toHaveText('Round 2');
    await expect(page.locator('.js-rank-card')).toHaveCount(4);
    expect(new URL(page.url()).searchParams.get('k')).toBe('4');
    await page.locator('.js-rank-size-opt[data-rank-k="2"]').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(2);
    // URL still has k=4 during in-memory shrink; Stop Placing must emit k=2
    expect(new URL(page.url()).searchParams.get('k')).toBe('4');
    const shrinkStopPlacing = page.locator('.rank-rail a', { hasText: 'Stop Placing' });
    await expect(shrinkStopPlacing).toHaveAttribute('href', /[?&]k=2(?:&|$)/);
    await shrinkStopPlacing.click();
    await expect(page.locator('.settled-card')).toBeVisible();
    expect(new URL(page.url()).searchParams.get('k')).toBe('2');
    await page.locator('.settled-card a', { hasText: 'Keep Refining' }).click();
    await expect(page.locator('.settled-card')).toHaveCount(0);
    await expect(page.locator('.js-rank-card')).toHaveCount(2);
    await expect(page.locator('.js-rank-size-opt[data-rank-k="2"]')).toHaveAttribute(
      'aria-current',
      'true',
    );
    expect(new URL(page.url()).searchParams.get('k')).toBe('2');

    // 3f. Well-calibrated settled unfocused list: `Keep Comparing` (`random=1`) deals a board
    //     instead of bouncing back to settled, and submitting drops `random` from the URL
    const strictOrdering = calIds.map((id) => [id]);
    for (let i = 0; i < 16; i++) {
      const calResp = await page.request.post(
        `${baseUrl}/api/v1/catalog/rank/${encodeURIComponent(calSlug)}/submit`,
        {
          headers: csrfHeaders,
          data: { ordering: strictOrdering, want: false, k: 4 },
        },
      );
      expect(calResp.status()).toBe(201);
    }

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/rank/${encodeURIComponent(calSlug)}?k=4`,
      `/rank/${encodeURIComponent(calSlug)}`,
    );
    await expect(page.locator('.settled-card')).toBeVisible();
    await expect(page.locator('.settled-card')).toContainText('Rankings are well-calibrated.');
    const keepComparingLink = page.locator('.settled-card a', { hasText: 'Keep Comparing' });
    await expect(keepComparingLink).toBeVisible();
    await expect(keepComparingLink).toHaveAttribute('href', /[?&]random=1(?:&|$)/);
    await keepComparingLink.click();

    await expect(page.locator('.settled-card')).toHaveCount(0);
    await expect(page.locator('.js-rank-card')).toHaveCount(4);
    expect(new URL(page.url()).searchParams.get('random')).toBe('1');
    const [keepComparingSubmitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(keepComparingSubmitResp.status()).toBe(201);
    await expect(page.locator('.undo-banner')).toBeVisible();
    expect(new URL(page.url()).searchParams.has('random')).toBe(false);

    // 4. Global search (/search), masthead + Log modal, unified Diary status labels
    await gotoAndAssertOk(page, baseUrl, '/search?q=Design', '/search');
    await expect(page.locator('#roche-global-search')).toHaveValue('Design');
    const jumpNav = page.locator('nav.pill-bar[aria-label="Jump to result group"]');
    await expect(jumpNav).toBeVisible();
    const firstJumpPill = jumpNav.locator('a.pill').first();
    await expect(firstJumpPill).toHaveAttribute('href', '#search-feeds');
    await expect(firstJumpPill).toHaveText('Feeds (1)');
    const feedsSection = page.locator('#search-feeds');
    await expect(feedsSection).toBeVisible();
    await expect(feedsSection).toHaveAttribute('aria-labelledby', 'search-feeds-heading');
    const feedsHeading = page.locator('#search-feeds-heading');
    await expect(feedsHeading).toHaveText('Feeds (1)');
    await expect(feedsHeading).toHaveAttribute('tabindex', '-1');
    await firstJumpPill.click();
    await expect(feedsHeading).toBeFocused();
    const designTalksRow = feedsSection.locator('.search-feed-row', { hasText: 'Design Talks' });
    await expect(designTalksRow).toBeVisible();
    await expect(
      designTalksRow.locator('.search-feed-avatar :is(.feed-list-avatar, .feed-favicon)'),
    ).toBeVisible();
    const designTalksLink = designTalksRow.locator('a.result-title');
    await expect(designTalksLink).toHaveText('Design Talks');
    await expect(designTalksLink).toHaveAttribute('href', /^\/\?status=(?:new|all)&feed=[^&]+$/);
    await expect(designTalksRow.locator('.badge', { hasText: 'YouTube' })).toBeVisible();
    await expect(designTalksRow.locator('.result-meta')).toContainText('youtube.com');
    const catalogSection = page.locator('#search-catalog');
    await expect(catalogSection).toBeVisible();
    await expect(catalogSection).toHaveAttribute('aria-labelledby', 'search-catalog-heading');
    await expect(catalogSection).not.toContainText('Design Talks');
    await expect(catalogSection.locator('a.result-title').first()).toHaveAttribute(
      'href',
      /return_to=%2Fsearch%3Fq%3DDesign/,
    );
    const feedsBeforeCatalog = await page.evaluate(() => {
      const feeds = document.getElementById('search-feeds');
      const catalog = document.getElementById('search-catalog');
      return Boolean(
        feeds &&
          catalog &&
          (feeds.compareDocumentPosition(catalog) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0,
      );
    });
    expect(feedsBeforeCatalog, '#search-feeds should render before #search-catalog').toBe(true);
    await assertNoHorizontalOverflow(page, '/search?q=Design');
    await assertAccessible(page, '/search?q=Design');

    // Clicking a matched feed opens its filtered inbox view directly
    await Promise.all([
      page.waitForURL((url) => url.pathname === '/' && url.searchParams.has('feed')),
      designTalksLink.click(),
    ]);
    await expect(page.locator('.home-stream-title-group h2')).toContainText('Design Talks');

    // Pause an RSS feed and verify /search renders both RSS + Paused badges & favicon cleanly
    await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
    const editorialCard = page.locator('.feed-card', { hasText: 'Editorial Essays' });
    await expect(editorialCard).toBeVisible();
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/feeds/') &&
          r.url().endsWith('/archive') &&
          r.ok(),
      ),
      editorialCard.locator('button', { hasText: 'Pause' }).click(),
    ]);
    await expect(editorialCard).toHaveClass(/is-paused/);

    await gotoAndAssertOk(page, baseUrl, '/search?q=Editorial', '/search');
    const editorialSearchRow = page.locator('#search-feeds .search-feed-row', {
      hasText: 'Editorial Essays',
    });
    await expect(editorialSearchRow).toBeVisible();
    await expect(editorialSearchRow).toHaveClass(/is-paused/);
    await expect(editorialSearchRow.locator('.search-feed-avatar .feed-favicon')).toBeVisible();
    await expect(editorialSearchRow.locator('.badge', { hasText: 'RSS' })).toBeVisible();
    await expect(
      editorialSearchRow.locator('.badge.badge-dismissed', { hasText: 'Paused' }),
    ).toBeVisible();
    await expect(editorialSearchRow.locator('.result-meta')).toContainText('editorial.example');
    await assertNoHorizontalOverflow(page, '/search?q=Editorial (paused RSS feed)');
    await assertAccessible(page, '/search?q=Editorial (paused RSS feed)');

    await page.locator('#roche-quick-log-btn').click();
    const qlDialog = page.locator('#roche-quick-log-dialog');
    await expect(qlDialog).toBeVisible();
    await assertAccessible(page, 'Quick Log modal (Media tab)');
    await page.locator('#qlm-title').fill('Unsaved Quick Log Entry');
    await page.locator('#roche-ql-tab-url').click();
    await expect(page.locator('#qlm-url')).toBeVisible();
    await assertAccessible(page, 'Quick Log modal (Save URL tab)');
    // Unsaved dot indicator appears on the dirty Media tab while viewing Save URL tab
    await expect(page.locator('#roche-ql-tab-media')).toContainText('(unsaved draft)');
    // Switching back preserves typed media draft and backdrop click asks before discarding
    await page.locator('#roche-ql-tab-media').click();
    await expect(page.locator('#qlm-title')).toHaveValue('Unsaved Quick Log Entry');
    await page.mouse.click(8, 8);
    const qlConfirm = page.locator('#roche-confirm-dialog');
    await expect(qlConfirm).toBeVisible();
    await qlConfirm.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(qlConfirm).not.toBeVisible();
    await expect(qlDialog).toBeVisible();
    await expect(page.locator('#qlm-title')).toHaveValue('Unsaved Quick Log Entry');
    // Bottom Cancel button while dirty also prompts
    await qlDialog.locator('button', { hasText: 'Cancel' }).first().click();
    await expect(qlConfirm).toBeVisible();
    await qlConfirm.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(qlDialog).toBeVisible();
    await qlDialog.locator('.js-modal-close').first().click();
    await expect(qlConfirm).toBeVisible();
    await qlConfirm.locator('button', { hasText: 'Discard' }).click();
    await expect(qlConfirm).not.toBeVisible();
    await expect(qlDialog).not.toBeVisible();

    // Reopening after Discard starts completely clean, and submitting Media with numeric year
    // while Save URL tab is dirty keeps modal open and switches to the unsaved Save URL tab
    await page.locator('#roche-quick-log-btn').click();
    await expect(qlDialog).toBeVisible();
    await expect(page.locator('#qlm-title')).toHaveValue('');
    await page.locator('#roche-ql-tab-url').click();
    await page.locator('#qlm-url').fill('https://example.org/unsaved-article');
    await page.locator('#roche-ql-tab-media').click();
    await expect(page.locator('#roche-ql-tab-url')).toContainText('(unsaved draft)');
    await page.locator('#qlm-title').fill('Logged With Numeric Year');
    await page.locator('#qlm-year').fill('2024');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/quick-log'),
      ),
      page.locator('#roche-ql-panel-media button[type="submit"]').click(),
    ]);
    // Modal stays open and switches to dirty Save URL tab with its draft intact
    await expect(qlDialog).toBeVisible();
    await expect(page.locator('#qlm-url')).toBeVisible();
    await expect(page.locator('#qlm-url')).toHaveValue('https://example.org/unsaved-article');
    // Clear Save URL draft so modal is clean, then verify clean close dismisses immediately
    await page.locator('#qlm-url').fill('');
    await qlDialog.locator('.js-modal-close').first().click();
    await expect(qlConfirm).not.toBeVisible();
    await expect(qlDialog).not.toBeVisible();

    await gotoAndAssertOk(page, baseUrl, '/diary', '/diary');
    await expect(page.locator('nav.diary-toolbar-pills')).toContainText('Finished');
    await expect(page.locator('nav.diary-toolbar-pills')).toContainText('Skipped');
    await expect(page.locator('nav.pill-bar[aria-label="Filter by media type"]')).toBeVisible();
    const diarySearch = page.locator('#roche-diary-search');
    await diarySearch.fill('norman');
    await expect(page.locator('.list-detail-title-group .list-count-badge')).toHaveText(/^1 of \d+$/);
    await expect(page.locator('.diary-entry-row')).toHaveCount(1);
    await diarySearch.fill('');
    await assertAccessible(page, '/diary (unified status labels)');
    const firstDiaryEdit = page.locator('.diary-entry-row .log-edit-details summary').first();
    await firstDiaryEdit.click();
    await expect(page.locator('.diary-entry-row .log-edit-details[open]').first()).toBeVisible();
    await assertNoHorizontalOverflow(page, '/diary (with edit drawer open)');
    await assertAccessible(page, '/diary (with edit drawer open)');
  });
});
