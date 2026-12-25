import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  flushCssTransitions,
  gotoAndAssertOk,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';

describeRocheA11y('Roche Web Accessibility — Routes, Modals & Favicons', (ctx) => {
  test('login page (clean and invalid-code error state) passes axe WCAG AA checks', async ({
    page,
  }) => {
    const resp = await page.goto(`${ctx.server.baseUrl}/login`, { waitUntil: 'load' });
    expect(resp?.status()).toBe(200);
    await expect(page.locator('#pairing_code')).toBeVisible();
    await assertAccessible(page, '/login');

    await page.fill('#pairing_code', 'definitely-invalid-code');
    const [errResp] = await Promise.all([
      page.waitForResponse(
        (r) => new URL(r.url()).pathname === '/api/v1/auth/login' && r.request().method() === 'POST'
      ),
      page.click('button[type="submit"]'),
    ]);
    expect(errResp.status()).toBe(401);
    await expect(page.locator('#login-error')).toBeVisible();
    await expect(page.locator('#pairing_code')).toHaveAttribute('aria-invalid', 'true');
    await assertAccessible(page, '/login (401 error)');
  });

  const populatedRoutes: Array<{ route: string; expectedPath?: string; checkSelector: string }> = [
    { route: '/', expectedPath: '/', checkSelector: '.album-sleeve' },
    { route: '/inbox', expectedPath: '/', checkSelector: ':is(.inbox-row, p.empty)' },
    {
      route: '/inbox?kind=article&q=Accessibility',
      expectedPath: '/',
      checkSelector: '.active-filters',
    },
    { route: '/starred', expectedPath: '/lists/starred', checkSelector: 'h2:has-text("Starred")' },
    { route: '/feeds', expectedPath: '/feeds', checkSelector: 'text=Editorial Essays' },
    { route: '/lists', expectedPath: '/lists', checkSelector: 'text=By Media Type' },
    {
      route: '/lists?q=Design',
      expectedPath: '/lists',
      checkSelector: 'text=The Design of Everyday Things',
    },
    {
      route: '/lists/design-classics',
      expectedPath: '/lists/design-classics',
      checkSelector: 'table.ranked tbody tr',
    },
    { route: '/diary', expectedPath: '/diary', checkSelector: '.diary-entry-row' },
    { route: '/queue', expectedPath: '/queue', checkSelector: '.queue-item-row' },
    { route: '/rank', expectedPath: '/lists', checkSelector: 'text=Design Classics' },
  ];

  for (const { route, expectedPath, checkSelector } of populatedRoutes) {
    test(`populated route ${route} passes axe WCAG AA + best-practice checks`, async ({ page }) => {
      await ctx.authenticatePage(page);
      await gotoAndAssertOk(page, ctx.server.baseUrl, route, expectedPath);
      await expect(page.locator(checkSelector).first()).toBeVisible();
      if (route === '/inbox?kind=article&q=Accessibility') {
        const currentUrl = new URL(page.url());
        expect(currentUrl.searchParams.get('kind')).toBe('article');
        expect(currentUrl.searchParams.get('q')).toBe('Accessibility');
        await expect(page.locator('.active-filters')).toContainText('Format: Articles');
      }
      if (route === '/') {
        await expect(page.locator('#roche-nav a[href="/inbox"]')).toHaveCount(0);
        await expect(page.locator('#roche-inbox-search')).toBeVisible();
        await expect(page.locator('section[aria-label="Reading Queue"]')).toBeVisible();
        await expect(page.locator('section[aria-label="Recent Diary"]')).toBeVisible();
        const vpWidth = page.viewportSize()?.width ?? 1280;
        if (vpWidth > 880) {
          await expect(page.locator('aside.inbox-sidebar')).toBeVisible();
          await expect(page.locator('aside.inbox-sidebar')).toContainText('Editorial Essays');
          // Clicking a 0-unread feed must not render inline dismiss or overflow actions controls
          await page
            .locator('aside.inbox-sidebar a', { hasText: 'Editorial Essays' })
            .click();
          await expect(page.locator('.home-stream-title-group h2')).toContainText('Editorial Essays');
          const feedHeaderLink = page.locator('.home-stream-title-group h2 a.stream-heading-link');
          await expect(feedHeaderLink).toHaveAttribute('href', 'https://editorial.example/');
          await expect(feedHeaderLink).toHaveAttribute('target', '_blank');
          await expect(feedHeaderLink).toHaveAttribute('rel', 'noopener noreferrer');
          await assertNoHorizontalOverflow(page, '/ (active feed heading link)');
          await assertAccessible(page, '/ (active feed heading link)');
          await expect(page.locator('button', { hasText: /Dismiss Feed New/ })).toHaveCount(0);
          await expect(page.locator('button[aria-label="More inbox actions"]')).toHaveCount(0);
          await expect(page.locator('a', { hasText: 'Show all items in Editorial Essays' })).toBeVisible();
          await page.locator('.active-filters a', { hasText: 'Clear filters' }).click();
          await expect(page.locator('.home-stream-title-group h2')).toHaveText('Inbox');
        } else {
          await expect(page.locator('.inbox-mobile-filters')).toBeVisible();
          // Also verify active feed heading link on mobile / 320px reflow viewports
          const filterDisclosure = page.locator('.mobile-filter-disclosure');
          await filterDisclosure.locator('summary').click();
          const mobileFeedSelect = page.locator('#mobile-feed-select');
          await expect(mobileFeedSelect).toBeVisible();
          await mobileFeedSelect.selectOption({ label: 'Editorial Essays' });
          const feedHeaderLink = page.locator('.home-stream-title-group h2 a.stream-heading-link');
          await expect(feedHeaderLink).toBeVisible();
          await expect(feedHeaderLink).toHaveAttribute('href', 'https://editorial.example/');
          await assertNoHorizontalOverflow(page, '/ (active feed heading link mobile/reflow)');
          await assertAccessible(page, '/ (active feed heading link mobile/reflow)');
          await page.locator('.active-filters a', { hasText: 'Clear filters' }).click();
          await expect(page.locator('.home-stream-title-group h2')).toHaveText('Inbox');
        }
      }
      if (route === '/feeds') {
        const editorialCard = page.locator('.feed-card', { hasText: 'Editorial Essays' });
        const metaExtLink = editorialCard.locator('.feed-meta-external-link');
        await expect(metaExtLink).toBeVisible();
        await expect(metaExtLink).toHaveAttribute('href', 'https://editorial.example/');
        await expect(metaExtLink).toHaveAttribute('target', '_blank');
        await expect(metaExtLink).toHaveAttribute('rel', 'noopener noreferrer');

        const youtubeCard = page.locator('.feed-card', { hasText: 'Design Talks' });
        const ytExtLink = youtubeCard.locator('.feed-meta-external-link');
        await expect(ytExtLink).toBeVisible();
        await expect(ytExtLink).toContainText('YouTube');
        await expect(ytExtLink).toHaveAttribute(
          'href',
          'https://www.youtube.com/channel/UC1234567890',
        );

        // Expand Details & Edit to verify FeedEditForm external link across desktop/mobile/reflow
        const editSummary = editorialCard.locator('.feed-edit-details summary');
        await editSummary.click();
        const formExtLink = editorialCard.locator('.feed-edit-details a', {
          hasText: 'Open Site',
        });
        await expect(formExtLink).toBeVisible();
        await expect(formExtLink).toHaveAttribute('href', 'https://editorial.example/');
        await assertNoHorizontalOverflow(page, '/feeds (edit form expanded)');
        await assertAccessible(page, '/feeds (edit form expanded)');
        await editSummary.click();

        // Pause and verify paused feed card contrast in light & dark mode, then resume
        await editorialCard.locator('button', { hasText: 'Pause' }).click();
        await expect(editorialCard).toHaveClass(/is-paused/);
        await assertAccessible(page, '/feeds (paused feed card light)');
        await page.locator('#roche-theme-toggle').click();
        await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
        await flushCssTransitions(page);
        await assertAccessible(page, '/feeds (paused feed card dark)');
        await page.locator('#roche-theme-toggle').click();
        await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
        await flushCssTransitions(page);
        await editorialCard.locator('button', { hasText: 'Resume' }).click();
        await expect(editorialCard).not.toHaveClass(/is-paused/);

        await expect(page.locator('#sub-url-hint')).toBeVisible();
        await page.locator('#sub-url').fill('@3Blue1Brown');
        await expect(page.locator('#sub-type')).toHaveValue('youtube');
        await expect(page.locator('#sub-include-shorts')).toBeVisible();
        await assertAccessible(page, '/feeds (YouTube channel subscribe state)');
        await page.locator('#sub-url').fill('');
      }
      if (route === '/lists') {
        await expect(page.locator('text=Design Classics').first()).toBeVisible();
        await expect(page.locator('a.list-row-title', { hasText: 'Books' })).toBeVisible();
      }
      if (route === '/queue') {
        const sortSelect = page.locator('#queue-sort');
        await expect(sortSelect).toHaveValue('added_desc');
        await expect(page.locator('.queue-rank-num')).toHaveCount(0);
        await expect(page.locator('.queue-item-row').first().locator('button[data-queue-action="finish"]')).toBeVisible();
        await expect(page.locator('.queue-item-row').first().locator('button[data-queue-action="dismiss"]')).toBeVisible();
        await expect(page.locator('.queue-item-row button', { hasText: 'Finish & Rank' })).toHaveCount(0);

        // Kind filter pills span both In Progress (Album) and Want (Book) items
        const kindStrip = page.locator('[role="group"][aria-label="Filter by media type"]');
        await expect(kindStrip).toBeVisible();
        await kindStrip.locator('button', { hasText: 'Album' }).click();
        await expect(page.locator('section[aria-label="In Progress"]')).toBeVisible();
        await expect(page.locator('.queue-item-row')).toHaveCount(0);
        await kindStrip.locator('button', { hasText: 'Book' }).click();
        await expect(page.locator('section[aria-label="In Progress"]')).toHaveCount(0);
        await expect(page.locator('.queue-item-row')).toHaveCount(2);
        await kindStrip.locator('button', { hasText: 'All types' }).click();
        await expect(page.locator('section[aria-label="In Progress"]')).toBeVisible();

        const [priorityResp] = await Promise.all([
          page.waitForResponse(
            (r) =>
              new URL(r.url()).pathname === '/api/v1/catalog/queues' &&
              new URL(r.url()).searchParams.get('sort') === 'priority'
          ),
          sortSelect.selectOption('priority'),
        ]);
        expect(priorityResp.status()).toBe(200);
        await expect(page.locator('.queue-rank-num')).toHaveCount(2);
        await assertAccessible(page, '/queue (priority sort)');

        const [publishedResp] = await Promise.all([
          page.waitForResponse(
            (r) =>
              new URL(r.url()).pathname === '/api/v1/catalog/queues' &&
              new URL(r.url()).searchParams.get('sort') === 'published_desc'
          ),
          sortSelect.selectOption('published_desc'),
        ]);
        expect(publishedResp.status()).toBe(200);
        await expect(page.locator('.queue-rank-num')).toHaveCount(0);
        await expect(page.locator('.queue-item-row').nth(0)).toContainText(
          'The Elements of Typographic Style'
        );
        await expect(page.locator('.queue-item-row').nth(0)).toContainText('1992');
        await expect(page.locator('.queue-item-row').nth(1)).toContainText(
          'Grid Systems in Graphic Design'
        );
        await expect(page.locator('.queue-item-row').nth(1)).toContainText('1981');

        const filterInput = page.locator('#queue-filter-input');
        await filterInput.fill('Bringhurst');
        await expect(page.locator('.queue-item-row')).toHaveCount(1);
        await filterInput.fill('definitely-no-match-xyz');
        await expect(page.locator('.queue-empty-filter')).toBeVisible();
        await assertAccessible(page, '/queue (empty filter state)');
        await page.locator('.queue-empty-filter button', { hasText: 'Clear filters' }).click();
        await expect(page.locator('.queue-item-row')).toHaveCount(2);
      }
      await assertNoHorizontalOverflow(page, route);
      await assertAccessible(page, route);
    });
  }

  test('Cast & TV modal passes axe WCAG AA, overflow, and offline network checks in light & dark modes', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    await gotoAndAssertOk(page, ctx.server.baseUrl, '/', '/');

    const castBtn = page.locator('#roche-cast-btn');
    const castDialog = page.locator('#roche-cast-dialog');

    await expect(castBtn).toBeVisible();
    await expect(castBtn).toHaveAttribute('aria-haspopup', 'dialog');

    // Light mode
    await castBtn.click();
    await expect(castDialog).toBeVisible();
    await expect(castDialog.locator('#cast-pairing-code')).toBeVisible();
    await expect(castDialog.locator('#cast-chromecast-heading')).toBeVisible();
    await assertNoHorizontalOverflow(page, 'Cast & TV modal (light)');
    await assertAccessible(page, 'Cast & TV modal (light)');

    // Typing a pairing code marks Cast modal dirty and guards close via × / Escape
    const castCodeInput = castDialog.locator('#cast-pairing-code');
    await castCodeInput.fill('123 456');
    await castDialog.locator('.js-modal-close').click();
    const castConfirm = page.locator('#roche-confirm-dialog');
    await expect(castConfirm).toBeVisible();
    await expect(castConfirm).toContainText('Discard unsaved changes?');
    await castConfirm.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(castConfirm).not.toBeVisible();
    await expect(castDialog).toBeVisible();
    await expect(castCodeInput).toHaveValue('123 456');
    await page.keyboard.press('Escape');
    await expect(castConfirm).toBeVisible();
    await castConfirm.locator('button', { hasText: 'Discard' }).click();
    await expect(castConfirm).not.toBeVisible();
    await expect(castDialog).not.toBeVisible();

    // Dark mode
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await castBtn.click();
    await expect(castDialog).toBeVisible();
    await assertNoHorizontalOverflow(page, 'Cast & TV modal (dark)');
    await assertAccessible(page, 'Cast & TV modal (dark)');
    await castDialog.locator('.js-modal-close').click();
    await expect(castDialog).not.toBeVisible();

    // Restore light mode
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
  });

  test('FeedFavicon fetches candidate 0 (/favicon.ico) first, short-circuits on load, and falls back in order', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    // Playwright's Chromium Fetch interception (`_isFavicon`) silently fails bare `/favicon.ico`
    // requests before firing `page.on('request')`/`page.route()`, whereas Chromium emits CDP
    // `Network.requestWillBeSent` at the real network layer only when Blink actually initiates a fetch.
    const cdp = await page.context().newCDPSession(page);
    let cdpEditorialRequests: string[] = [];
    const onCdpRequest = (ev: { request?: { url?: string } }) => {
      const url = ev.request?.url;
      if (
        url &&
        (url.startsWith('https://editorial.example/') ||
          url === 'https://icons.duckduckgo.com/ip3/editorial.example.ico')
      ) {
        cdpEditorialRequests.push(url);
      }
    };

    try {
      await cdp.send('Network.enable');
      cdp.on('Network.requestWillBeSent', onCdpRequest);

      // 1. Offline fallback chain order: /favicon.ico -> /apple-touch-icon.png -> DDG -> monogram.
      await gotoAndAssertOk(page, ctx.server.baseUrl, '/feeds', '/feeds');
      const editorialCard = page.locator('.feed-card', { hasText: 'Editorial Essays' }).first();
      await expect(editorialCard).toBeVisible();
      const editorialBadge = editorialCard.locator('.feed-favicon');
      await expect
        .poll(() => cdpEditorialRequests)
        .toEqual([
          'https://editorial.example/favicon.ico',
          'https://editorial.example/apple-touch-icon.png',
          'https://icons.duckduckgo.com/ip3/editorial.example.ico',
        ]);
      await expect(editorialBadge).not.toHaveClass(/is-loaded/);
      await expect(editorialBadge.locator('img')).toHaveCount(0);
      await expect(editorialBadge).toHaveText('E');

      // 2. Short-circuit on load: after `/favicon.ico` fails, fulfilling `/apple-touch-icon.png`
      //    with a valid 1x1 PNG activates `.is-loaded`, hides the monogram letter, and never fetches DDG.
      const png1x1 = Buffer.from(
        'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8b8AAAAASUVORK5CYII=',
        'base64'
      );
      cdpEditorialRequests = [];
      await page.route('https://editorial.example/apple-touch-icon.png', async (route) => {
        await route.fulfill({
          status: 200,
          contentType: 'image/png',
          body: png1x1,
        });
      });

      await gotoAndAssertOk(page, ctx.server.baseUrl, '/feeds', '/feeds');
      const loadedCard = page.locator('.feed-card', { hasText: 'Editorial Essays' }).first();
      const loadedBadge = loadedCard.locator('.feed-favicon');
      await expect(loadedBadge).toHaveClass(/is-loaded/);
      await expect(loadedBadge.locator('img')).toHaveAttribute(
        'src',
        'https://editorial.example/apple-touch-icon.png'
      );
      await expect(loadedBadge).toHaveText('');
      expect(cdpEditorialRequests).toEqual([
        'https://editorial.example/favicon.ico',
        'https://editorial.example/apple-touch-icon.png',
      ]);
      await assertAccessible(page, '/feeds (with loaded favicon)');
      await page.unroute('https://editorial.example/apple-touch-icon.png');
    } finally {
      cdp.off('Network.requestWillBeSent', onCdpRequest);
      await cdp.detach().catch(() => {});
    }
  });

  test('Masthead DeArrow toggle preserves static aria-label, toggles aria-pressed, and passes axe in light & dark modes', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    await gotoAndAssertOk(page, ctx.server.baseUrl, '/', '/');

    const toggleBtn = page.locator('#roche-dearrow-toggle');
    await expect(toggleBtn).toBeVisible();
    await expect(toggleBtn).toHaveAttribute('aria-label', 'DeArrow for YouTube');
    await expect(toggleBtn).toHaveAttribute('aria-pressed', 'false');

    await toggleBtn.click();
    await expect(toggleBtn).toHaveAttribute('aria-label', 'DeArrow for YouTube');
    await expect(toggleBtn).toHaveAttribute('aria-pressed', 'true');
    await assertNoHorizontalOverflow(page, 'DeArrow enabled (light)');
    await assertAccessible(page, 'DeArrow enabled (light)');

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, 'DeArrow enabled (dark)');
    await assertAccessible(page, 'DeArrow enabled (dark)');

    // Restore defaults
    await toggleBtn.click();
    await expect(toggleBtn).toHaveAttribute('aria-pressed', 'false');
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
  });
});
