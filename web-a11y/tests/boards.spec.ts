import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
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

describeRocheA11y('Roche Web Accessibility — Boards & Reader', (ctx) => {
  test('boards empty onboarding, populated ranked stream, backfill/undo, reader, and dark mode pass axe WCAG AA checks', async ({
    page,
  }) => {
    test.setTimeout(120_000);
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;

    // 1. Empty Boards onboarding state passes axe WCAG 2.1/2.2 AA
    await gotoAndAssertOk(page, baseUrl, '/boards', '/boards');
    await expect(page.locator('.board-empty-onboarding')).toBeVisible();
    await expect(page.locator('.board-quick-add-btn')).toHaveCount(4);
    await assertAccessible(page, '/boards (empty onboarding)');

    // 2. Seed a deterministic populated Hacker News board via authenticated peer sync API
    //    (zero external network calls; includes Ask HN self-post, PDF fallback item, and 32 stories for backfill)
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-seeder');

    const snapIso = new Date(Date.now() - 5 * 60_000).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');
    const snapshotItems = [
      {
        external_id: '40001',
        rank: 1,
        title: 'Ask HN: Accessible editorial web typography patterns?',
        url: 'https://news.ycombinator.com/item?id=40001',
        discussion_url: 'https://news.ycombinator.com/item?id=40001',
        author: 'alice',
        domain: null,
        published_at: snapIso,
        score: 245,
        comment_count: 38,
        summary:
          'Collecting favorite print-inspired type scales, contrast rules, and reading layouts.',
        self_text_html:
          '<h3>Background</h3><p>Collecting favorite print-inspired type scales and contrast rules.</p><h3>Questions</h3><p>What serif stacks age best across macOS, Linux, and mobile?</p>',
        metadata_json: '{}',
        fetched_at: snapIso,
      },
      {
        external_id: '40002',
        rank: 2,
        title: 'A Note on Distributed Systems Typography (PDF)',
        url: 'https://example.org/papers/distributed-typography.pdf',
        discussion_url: 'https://news.ycombinator.com/item?id=40002',
        author: 'bob',
        domain: 'example.org',
        published_at: snapIso,
        score: 192,
        comment_count: 64,
        summary: null,
        self_text_html: null,
        metadata_json: '{}',
        fetched_at: snapIso,
      },
      ...Array.from({ length: 31 }, (_, idx) => {
        const rank = idx + 3;
        const extId = String(40000 + rank);
        return {
          external_id: extId,
          rank,
          title: `Ranked Engineering Story #${rank}`,
          url: `https://stories.example.org/post-${rank}`,
          discussion_url: `https://news.ycombinator.com/item?id=${extId}`,
          author: 'builder',
          domain: 'stories.example.org',
          published_at: snapIso,
          score: 180 - idx * 3,
          comment_count: 10 + idx,
          summary: null,
          self_text_html: null,
          metadata_json: '{}',
          fetched_at: snapIso,
        };
      }),
    ];

    const feedId = 'a11y-feed-systems-digest';
    const feedUnreadEntryId = 'a11y-feed-entry-40005';
    const feedDismissedEntryId = 'a11y-feed-entry-40033';

    const syncData = await pushPeerSync<{ boards: Array<{ id: string }> }>(baseUrl, token, {
      peer_id: 'a11y-seeder',
      entries: [
        makeFeedSyncEntry({
          id: feedId,
          kind: 'publication',
          sourceType: 'rss',
          title: 'Systems Digest',
          url: 'https://stories.example.org/feed.xml',
          createdAt: snapIso,
          hlc: `${hlcMs}-0002-a11y-seeder`,
        }),
        makeArticleSyncEntry({
          id: feedUnreadEntryId,
          title: 'Ranked Engineering Story #5',
          url: 'https://www.stories.example.org/post-5/?utm_source=rss',
          summary: 'Subscribed feed version of story #5.',
          contentHtml:
            '<article><p>Subscribed feed essay with live Hacker News comments link.</p></article>',
          createdAt: snapIso,
          hlc: `${hlcMs}-0003-a11y-seeder`,
          progress: 0.42,
        }),
        makeArticleSyncEntry({
          id: feedDismissedEntryId,
          title: 'Ranked Engineering Story #33',
          url: 'https://stories.example.org/post-33',
          summary: 'Dismissed in feed inbox before opening board.',
          contentHtml: '<article><p>Dismissed in feed inbox.</p></article>',
          createdAt: snapIso,
          hlc: `${hlcMs}-0004-a11y-seeder`,
          inboxState: 'dismissed',
        }),
      ],
      collection_entries: [
        {
          collection_id: feedId,
          entry_id: feedUnreadEntryId,
          added_at: snapIso,
          hlc: `${hlcMs}-0005-a11y-seeder`,
        },
        {
          collection_id: feedId,
          entry_id: feedDismissedEntryId,
          added_at: snapIso,
          hlc: `${hlcMs}-0006-a11y-seeder`,
        },
      ],
      boards: [
        {
          id: '',
          adapter_type: 'hacker_news',
          source_key: 'top',
          source_url: 'https://news.ycombinator.com/',
          source_config_json: '{"section":"top"}',
          title: 'Hacker News',
          order_mode: 'ranked',
          poll_interval: 30,
          is_active: true,
          last_polled_at: snapIso,
          last_polled_by: 'a11y-seeder',
          snapshot_fetched_at: snapIso,
          snapshot_hlc: `${hlcMs}-0001-a11y-seeder`,
          created_at: snapIso,
          updated_at: snapIso,
          hlc: `${hlcMs}-0000-a11y-seeder`,
          snapshot_items: snapshotItems,
        },
      ],
    });
    const boardId = syncData.boards[0]?.id;
    expect(boardId).toBeTruthy();

    // 3. Populated unified Home `/` (in-progress dedup) and feed-filtered stream with excerpts pass axe WCAG AA
    await gotoAndAssertOk(page, baseUrl, '/', '/');
    const inProgressStory = page.locator('.home-main .inbox-row', {
      hasText: 'Ranked Engineering Story #5',
    });
    await expect(inProgressStory).toBeVisible();
    await expect(page.locator('.home-stream-region')).toContainText(
      'All unread items are currently in progress above.',
    );
    await assertNoHorizontalOverflow(page, '/ (populated with in-progress item)');
    await assertAccessible(page, '/ (populated with in-progress item)');

    const systemsFeedHref = await inProgressStory
      .locator('a.feed-byline-link', { hasText: 'Systems Digest' })
      .getAttribute('href');
    expect(systemsFeedHref).toBeTruthy();
    const canonicalFeedId = new URL(systemsFeedHref!, baseUrl).searchParams.get('feed');
    expect(canonicalFeedId).toBeTruthy();

    await gotoAndAssertOk(page, baseUrl, `/?status=all&feed=${canonicalFeedId}`, '/');
    await expect(page.locator('.home-stream-list .inbox-row')).toHaveCount(2);
    await expect(page.locator('.home-stream-list .inbox-excerpt').first()).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-title-line button[data-item-action="queue"]'),
    ).toHaveCount(2);
    await expect(
      page.locator('.home-stream-list .inbox-controls button[data-item-action="queue"]'),
    ).toHaveCount(0);
    await assertNoHorizontalOverflow(page, '/?status=all&feed=... (populated stream)');
    await assertAccessible(page, '/?status=all&feed=... (populated stream)');

    // 4. Populated /boards view passes axe WCAG AA (light & dark themes) + zero overflow + ViewMode + Settings popover
    await gotoAndAssertOk(page, baseUrl, `/boards/${boardId}`, `/boards/${boardId}`);
    const boardHeadingLink = page.locator('.board-toolbar-title h2 a.stream-heading-link');
    await expect(boardHeadingLink).toBeVisible();
    await expect(boardHeadingLink).toContainText('Hacker News');
    await expect(boardHeadingLink).toHaveAttribute('href', 'https://news.ycombinator.com/');
    await expect(boardHeadingLink).toHaveAttribute('target', '_blank');
    await expect(boardHeadingLink).toHaveAttribute('rel', 'noopener noreferrer');
    await expect(page.locator('#roche-board-list .board-row')).toHaveCount(30);
    await expect(page.locator('.board-comments-link').first()).toContainText('38 comments');
    const feedMatchedRow = page.locator('#roche-board-list .board-row[data-external-id="40005"]');
    await expect(feedMatchedRow).toHaveClass(/board-in-feed/);
    await expect(feedMatchedRow.locator('.board-feed-pill')).toContainText('Systems Digest');
    await expect(feedMatchedRow.locator('.board-meta-progress')).toContainText('42% read');
    // Non-feed stories display domain favicons inline in byline
    const domainStoryRow = page.locator('#roche-board-list .board-row[data-external-id="40003"]');
    await expect(domainStoryRow.locator('.board-meta-domain .feed-favicon')).toHaveCount(1);
    await assertNoHorizontalOverflow(page, '/boards (populated)');
    await assertAccessible(page, '/boards (populated light)');

    // Boards List <-> Grid (Labels ON & OFF) switches cleanly with zero overflow, no refetch, & WCAG AA
    const boardViewSwitch = page.locator('[aria-label="Board view mode"]');
    await expect(boardViewSwitch).toHaveAttribute('data-view-mode', 'list');
    let boardReloadRequests = 0;
    const onBoardReloadRequest = (req: { method: () => string; url: () => string }) => {
      if (req.method() === 'GET' && req.url().includes('/api/v1/boards')) {
        boardReloadRequests += 1;
      }
    };
    page.on('request', onBoardReloadRequest);
    try {
      await boardViewSwitch.locator('[data-view-option="grid"]').click();
      await expect(page.locator('[data-boards-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await assertNoHorizontalOverflow(page, '/boards (labeled grid, light)');
      await assertAccessible(page, '/boards (labeled grid, light)');
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-boards-view="grid"][data-grid-labels="off"]')).toBeVisible();
      await assertNoHorizontalOverflow(page, '/boards (unlabeled wall, light)');
      await assertAccessible(page, '/boards (unlabeled wall, light)');
      await page.locator('[data-grid-labels-toggle]').click();
      await boardViewSwitch.locator('[data-view-option="list"]').click();
      await expect(page.locator('#roche-board-list .board-row')).toHaveCount(30);
    } finally {
      page.off('request', onBoardReloadRequest);
    }
    expect(
      boardReloadRequests,
      'Switching Board List <-> Grid must not re-fetch /api/v1/boards',
    ).toBe(0);

    await page.locator('.board-settings-trigger').click();
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    await assertNoHorizontalOverflow(page, '/boards (settings popover open)');
    const settingsBox = await page.locator('.board-settings-panel').boundingBox();
    const viewportWidth = await page.evaluate(() => document.documentElement.clientWidth);
    expect(settingsBox).toBeTruthy();
    expect(settingsBox!.x).toBeGreaterThanOrEqual(0);
    expect(settingsBox!.x + settingsBox!.width).toBeLessThanOrEqual(viewportWidth + 1);
    await assertAccessible(page, '/boards (settings popover open)');
    await page.keyboard.press('Escape');
    await expect(page.locator('.board-settings-panel')).toBeHidden();

    // Dirty board settings popover guards against silent outside-click, nav-link click, right-click, Pause, trigger toggle, & Escape discard
    await page.locator('.board-settings-trigger').click();
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    const boardTitleInput = page.locator('#board-edit-title');
    await boardTitleInput.fill('Unsaved Board Name');
    // Right-clicking outside does not dismiss or prompt
    await page.mouse.click(8, 8, { button: 'right' });
    const confirmDialog = page.locator('#roche-confirm-dialog');
    await expect(confirmDialog).not.toBeVisible();
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    // Clicking an interactive outside nav link is suppressed so no navigation occurs while dirty
    const feedsNavLink = page.locator('nav.primary-nav a[href="/feeds"]');
    if (await feedsNavLink.isVisible()) {
      await feedsNavLink.click();
    } else {
      await page.mouse.click(8, 8);
    }
    await expect(confirmDialog).toBeVisible();
    await expect(confirmDialog).toContainText('Discard unsaved changes?');
    await expect(page).toHaveURL(new RegExp(`/boards/${boardId}`));
    await confirmDialog.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(confirmDialog).not.toBeVisible();
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    await expect(boardTitleInput).toHaveValue('Unsaved Board Name');
    // Pausing/Resuming while dirty keeps the popover open and preserves the unsaved draft
    await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/archive')),
      page.locator('.board-settings-panel button', { hasText: 'Pause' }).click(),
    ]);
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    await expect(boardTitleInput).toHaveValue('Unsaved Board Name');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/unarchive'),
      ),
      page.locator('.board-settings-panel button', { hasText: 'Resume' }).click(),
    ]);
    await expect(boardTitleInput).toHaveValue('Unsaved Board Name');
    // Clicking the Settings trigger while dirty prompts instead of silently closing
    await page.locator('.board-settings-trigger').click();
    await expect(confirmDialog).toBeVisible();
    await confirmDialog.locator('button', { hasText: 'Keep Editing' }).click();
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    // Escape while dirty prompts, and Discard closes popover
    await page.keyboard.press('Escape');
    await expect(confirmDialog).toBeVisible();
    await confirmDialog.locator('button', { hasText: 'Discard' }).click();
    await expect(confirmDialog).not.toBeVisible();
    await expect(page.locator('.board-settings-panel')).toBeHidden();

    await withDarkTheme(page, async () => {
      await expect(page.locator('nav.primary-nav a.is-active')).toHaveCSS(
        'color',
        'rgb(229, 112, 104)',
      );
      await expect(page.locator('.board-comments-link').first()).toHaveCSS(
        'color',
        'rgb(230, 157, 103)',
      );
      await expect(page.locator('.board-comments-link').first()).toHaveCSS(
        'background-color',
        'rgb(33, 29, 24)',
      );
      await assertAccessible(page, '/boards (populated dark)');

      // Dark-mode Boards Grid (Labels ON & OFF) passes zero overflow & WCAG AA
      await boardViewSwitch.locator('[data-view-option="grid"]').click();
      await expect(page.locator('[data-boards-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await flushCssTransitions(page);
      await assertNoHorizontalOverflow(page, '/boards (labeled grid, dark)');
      await assertAccessible(page, '/boards (labeled grid, dark)');
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-boards-view="grid"][data-grid-labels="off"]')).toBeVisible();
      await flushCssTransitions(page);
      await assertNoHorizontalOverflow(page, '/boards (unlabeled wall, dark)');
      await assertAccessible(page, '/boards (unlabeled wall, dark)');
      await page.locator('[data-grid-labels-toggle]').click();
      await boardViewSwitch.locator('[data-view-option="list"]').click();
      await expect(page.locator('#roche-board-list .board-row')).toHaveCount(30);
    });
    await expect(page.locator('nav.primary-nav a.is-active')).toHaveCSS(
      'color',
      'rgb(143, 29, 24)',
    );
    await expect(page.locator('.board-comments-link').first()).toHaveCSS(
      'color',
      'rgb(124, 53, 18)',
    );

    // 5. Instant dismiss + backfill of #31 + Undo, then concurrent double-dismiss backfilling #31 & #32
    const thirdRow = page.locator('#roche-board-list .board-row[data-external-id="40003"]');
    const fourthRow = page.locator('#roche-board-list .board-row[data-external-id="40004"]');
    await thirdRow.locator('button[data-board-action="board-dismiss"]').click();
    await expect(thirdRow).toBeHidden();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40031"]'),
    ).toBeVisible();
    const undoBtn = page.locator('#roche-toast-region .roche-toast-undo');
    await expect(undoBtn).toBeVisible();
    await undoBtn.click();
    await expect(thirdRow).toBeVisible();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40031"]'),
    ).toHaveCount(0);

    // Trigger two simultaneous dismisses in the same tick to exercise pendingBackfills tracking
    await page.evaluate(() => {
      const b3 = document.querySelector(
        '#roche-board-list .board-row[data-external-id="40003"] button[data-board-action="board-dismiss"]',
      ) as HTMLButtonElement | null;
      const b4 = document.querySelector(
        '#roche-board-list .board-row[data-external-id="40004"] button[data-board-action="board-dismiss"]',
      ) as HTMLButtonElement | null;
      b3?.click();
      b4?.click();
    });
    await expect(thirdRow).toBeHidden();
    await expect(fourthRow).toBeHidden();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40031"]'),
    ).toBeVisible();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40032"]'),
    ).toBeVisible();
    await expect(page.locator('#roche-board-list .board-row:not([hidden])')).toHaveCount(30);
    await expect(undoBtn).toHaveCount(2);
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/undismiss-view'),
      ),
      undoBtn.last().click(),
    ]);
    await expect(page.locator('#roche-board-list .board-row:not([hidden])')).toHaveCount(30);

    // 6. Optimistic Star & + Queue toggles persist across reload and pass axe WCAG AA
    const firstRow = page.locator('#roche-board-list .board-row[data-external-id="40001"]');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/promote-view'),
      ),
      firstRow.locator('.inbox-star-btn').click(),
    ]);
    await expect(firstRow.locator('.inbox-star-btn')).toHaveAttribute('aria-pressed', 'true');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/promote-view'),
      ),
      firstRow.locator('button[data-board-action="board-queue"]').click(),
    ]);
    await expect(
      firstRow.locator('.board-title-line button[data-board-action="unqueue"]'),
    ).toHaveAttribute('aria-pressed', 'true');
    await assertAccessible(page, '/boards (after star & queue)');

    // Reload and verify Star + Queue hydrated accurately from server `is_favorite` / `in_want_to_read`
    await page.reload({ waitUntil: 'load' });
    const reloadedFirstRow = page.locator('#roche-board-list .board-row[data-external-id="40001"]');
    await expect(reloadedFirstRow.locator('.inbox-star-btn')).toHaveAttribute(
      'aria-pressed',
      'true',
    );
    await expect(
      reloadedFirstRow.locator('.board-title-line button[data-board-action="unqueue"]'),
    ).toHaveAttribute('aria-pressed', 'true');

    // 6b. Mark finished directly from the Board ⋯ overflow menu (List, Grid & Gallery) + keyboard/focus + dark mode + Undo
    const linkedRow = page.locator('#roche-board-list .board-row[data-external-id="40005"]');
    const linkedMoreBtn = linkedRow.locator('button[data-board-action="board-more"]');
    const linkedMenu = page.locator('[role="menu"][data-state="open"]');

    // Keyboard: ArrowDown on trigger opens menu and focuses first menuitem; ArrowDown cycles; Escape restores trigger focus
    await linkedMoreBtn.focus();
    await page.keyboard.press('ArrowDown');
    await expect(linkedMenu).toBeVisible();
    const finishMenuBtn = linkedMenu.locator('button[data-board-action="board-finish"]');
    const openOrigLink = linkedMenu.locator('a[data-board-action="board-open-original"]');
    await expect(finishMenuBtn).toBeFocused();
    await expect(finishMenuBtn).toContainText('Mark finished');
    await expect(openOrigLink).toContainText('Open original');
    await page.keyboard.press('ArrowDown');
    await expect(openOrigLink).toBeFocused();
    await assertNoHorizontalOverflow(page, '/boards (story ⋯ menu open, light)');
    const menuBox = await linkedMenu.boundingBox();
    const boardViewport = await page.evaluate(() => ({
      width: document.documentElement.clientWidth,
      height: window.innerHeight,
    }));
    expect(menuBox).toBeTruthy();
    expect(menuBox!.x).toBeGreaterThanOrEqual(0);
    expect(menuBox!.x + menuBox!.width).toBeLessThanOrEqual(boardViewport.width + 1);
    expect(menuBox!.y).toBeGreaterThanOrEqual(0);
    expect(menuBox!.y + menuBox!.height).toBeLessThanOrEqual(boardViewport.height + 1);
    await assertAccessible(page, '/boards (story ⋯ menu open, light)');
    // Tab past last menuitem closes the popover cleanly (tested while menu is genuinely open)
    await page.keyboard.press('Tab');
    await expect(linkedMenu).toBeHidden();
    // Dark-mode open-menu accessibility check: enter dark theme first, then open menu
    await withDarkTheme(page, async () => {
      await linkedMoreBtn.click();
      await expect(linkedMenu).toBeVisible();
      await assertAccessible(page, '/boards (story ⋯ menu open, dark)');
      await page.keyboard.press('Escape');
      await expect(linkedMenu).toBeHidden();
    });
    // Re-open with ArrowUp -> focuses last menuitem, Escape restores trigger focus
    await linkedMoreBtn.focus();
    await page.keyboard.press('ArrowUp');
    await expect(openOrigLink).toBeFocused();
    await page.keyboard.press('Escape');
    await expect(linkedMenu).toBeHidden();
    await expect(linkedMoreBtn).toBeFocused();

    // Mark finished from List menu + Undo toast
    await linkedMoreBtn.click();
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/promote-view'),
      ),
      finishMenuBtn.click(),
    ]);
    await expect(linkedRow.locator('.badge-finished')).toBeVisible();
    await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/unfinish')),
      page.locator('#roche-toast-region .roche-toast-undo').last().click(),
    ]);
    await expect(linkedRow.locator('.badge-finished')).toHaveCount(0);

    // Also verify ⋯ menu Mark finished + Undo finished confirmation focus return in Grid & Gallery views
    await boardViewSwitch.locator('[data-view-option="grid"]').click();
    const linkedTile = page.locator('#roche-board-list .board-tile[data-external-id="40005"]');
    const linkedTileMoreBtn = linkedTile.locator('button[data-board-action="board-more"]');
    await linkedTileMoreBtn.click();
    const tileMenu = page.locator('[role="menu"][data-state="open"]');
    await expect(tileMenu).toBeVisible();
    const gridMenuBox = await tileMenu.boundingBox();
    expect(gridMenuBox).toBeTruthy();
    expect(gridMenuBox!.x).toBeGreaterThanOrEqual(0);
    expect(gridMenuBox!.x + gridMenuBox!.width).toBeLessThanOrEqual(boardViewport.width + 1);
    await assertNoHorizontalOverflow(page, '/boards (grid story ⋯ menu open)');
    await assertAccessible(page, '/boards (grid story ⋯ menu open)');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/promote-view'),
      ),
      tileMenu.locator('button[data-board-action="board-finish"]').click(),
    ]);
    await expect(linkedTile.locator('.badge-finished')).toBeVisible();

    // Gallery mode (labels OFF): open ⋯ menu verifies Open discussion + Undo finished + axe AA
    await page.locator('[data-grid-labels-toggle]').click();
    await expect(page.locator('[data-boards-view="grid"][data-grid-labels="off"]')).toBeVisible();
    const wallTile = page.locator('#roche-board-list .board-tile[data-external-id="40005"]');
    const wallMoreBtn = wallTile.locator('button[data-board-action="board-more"]');
    await wallMoreBtn.focus();
    await page.keyboard.press('Enter');
    const wallMenu = page.locator('[role="menu"][data-state="open"]');
    await expect(wallMenu).toBeVisible();
    await expect(wallMenu.locator('a[data-board-action="board-discussion"]')).toContainText(
      'Open discussion',
    );
    await assertNoHorizontalOverflow(page, '/boards (gallery story ⋯ menu open)');
    await assertAccessible(page, '/boards (gallery story ⋯ menu open)');
    await page.keyboard.press('Escape');
    await expect(wallMenu).toBeHidden();
    await page.locator('[data-grid-labels-toggle]').click();

    // Cancel on Undo Finished confirmation restores focus to ⋯ trigger; confirming unfinishes cleanly
    await linkedTileMoreBtn.click();
    await expect(tileMenu).toBeVisible();
    await tileMenu.locator('button[data-board-action="board-unfinish"]').click();
    await expect(confirmDialog).toBeVisible();
    await confirmDialog.locator('button', { hasText: 'Cancel' }).click();
    await expect(confirmDialog).not.toBeVisible();
    await expect(linkedTileMoreBtn).toBeFocused();

    await linkedTileMoreBtn.click();
    await expect(tileMenu).toBeVisible();
    await tileMenu.locator('button[data-board-action="board-unfinish"]').click();
    await expect(confirmDialog).toBeVisible();
    await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/unfinish')),
      confirmDialog.locator('button', { hasText: 'Undo Finished' }).click(),
    ]);
    await expect(linkedTile.locator('.badge-finished')).toHaveCount(0);
    await boardViewSwitch.locator('[data-view-option="list"]').click();

    // 7. Dismissed view shows both board-dismissed and feed-dismissed stories, passes axe WCAG AA,
    //    and restoring all dismissed stories reveals empty state cleanly
    await gotoAndAssertOk(page, baseUrl, `/boards/${boardId}?view=dismissed`, `/boards/${boardId}`);
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40033"]'),
    ).toBeVisible();
    const restoreBtns = page.locator('#roche-board-list button[data-board-action="board-restore"]');
    await expect(restoreBtns).toHaveCount(2);
    await assertAccessible(page, '/boards (dismissed view)');

    // Switching List <-> Grid in ?view=dismissed preserves ?view=dismissed and passes overflow & WCAG AA
    await boardViewSwitch.locator('[data-view-option="grid"]').click();
    await expect(page).toHaveURL(new RegExp(`/boards/${boardId}\\?view=dismissed$`));
    await expect(page.locator('[data-boards-view="grid"][data-grid-labels="on"]')).toBeVisible();
    await expect(restoreBtns).toHaveCount(2);
    await assertNoHorizontalOverflow(page, '/boards?view=dismissed (labeled grid)');
    await assertAccessible(page, '/boards?view=dismissed (labeled grid)');
    await page.locator('[data-grid-labels-toggle]').click();
    await expect(page.locator('[data-boards-view="grid"][data-grid-labels="off"]')).toBeVisible();
    await assertNoHorizontalOverflow(page, '/boards?view=dismissed (unlabeled wall)');
    await assertAccessible(page, '/boards?view=dismissed (unlabeled wall)');
    await page.locator('[data-grid-labels-toggle]').click();
    await boardViewSwitch.locator('[data-view-option="list"]').click();
    await expect(page).toHaveURL(new RegExp(`/boards/${boardId}\\?view=dismissed$`));
    await expect(restoreBtns).toHaveCount(2);

    await restoreBtns.first().click();
    await expect(restoreBtns).toHaveCount(1);
    await restoreBtns.first().click();
    await expect(page.locator('#roche-board-dismissed-empty')).toBeVisible();
    await assertAccessible(page, '/boards (dismissed empty after restore)');

    // 8. Feed-backed board story routes directly to regular Reader with live HN discussion link
    await gotoAndAssertOk(page, baseUrl, `/boards/${boardId}`, `/boards/${boardId}`);
    const linkedStoryTitle = page.locator(
      '#roche-board-list .board-row[data-external-id="40005"] .board-title',
    );
    await expect(linkedStoryTitle).toHaveAttribute('href', /^\/reader\/[^/?]+\?return_to=/);
    await linkedStoryTitle.click();
    await expect(page).toHaveURL(/\/reader\/[^/?]+/);
    await expect(page.locator('.reader-prose')).toContainText('live Hacker News comments link');
    await expect(page.locator('.reader-discussion-link')).toContainText(
      'Hacker News (12 comments)',
    );
    await assertNoHorizontalOverflow(page, '/reader (feed-backed entry)');
    const readerProseBox = await page.locator('.reader-prose').boundingBox();
    expect(readerProseBox).toBeTruthy();
    expect(readerProseBox!.width).toBeLessThanOrEqual(960);
    await assertAccessible(page, '/reader (feed-backed entry with live board discussion)');

    // Wide-viewport (1920x1080) prose measure bound check at max font size (data-reader-size="3")
    const originalViewport = page.viewportSize();
    try {
      await page.setViewportSize({ width: 1920, height: 1080 });
      const incBtn = page.locator('.reader-rail .js-font-inc');
      while ((await page.locator('.reader-article').getAttribute('data-reader-size')) !== '3') {
        await incBtn.click();
      }
      await expect(page.locator('.reader-article')).toHaveAttribute('data-reader-size', '3');
      const wideProseBox = await page.locator('.reader-prose').boundingBox();
      expect(wideProseBox).toBeTruthy();
      expect(wideProseBox!.width).toBeLessThanOrEqual(960);
      const decBtn = page.locator('.reader-rail .js-font-dec');
      while ((await page.locator('.reader-article').getAttribute('data-reader-size')) !== '1') {
        await decBtn.click();
      }
    } finally {
      if (originalViewport) {
        await page.setViewportSize(originalViewport);
      }
    }

    // 9. On-demand Board Reader: Ask HN prose view + tailored PDF fallback card pass axe WCAG AA
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${boardId}/read/40001`,
      `/boards/${boardId}/read/40001`,
    );
    await expect(page.locator('.reader-prose')).toContainText('print-inspired type scales');
    await expect(page.locator('.reader-discussion-link')).toContainText(
      'Hacker News (38 comments)',
    );
    await expect(page.locator('.reader-star-btn')).toHaveAttribute('aria-pressed', 'true');
    await expect(page.locator('.reader-quick-tools')).toContainText('In Queue');
    const boardViewportWidth = page.viewportSize()?.width ?? 1280;
    if (boardViewportWidth <= 1020) {
      await expect(page.locator('.reader-compact-tools')).toBeVisible();
      await page.locator('.reader-compact-toc > summary').click();
      await expect(page.locator('.reader-compact-toc .reader-toc')).toBeVisible();
    }
    await assertNoHorizontalOverflow(page, '/boards/{id}/read/40001 (Ask HN prose)');
    const boardProseBox = await page.locator('.reader-prose').boundingBox();
    expect(boardProseBox).toBeTruthy();
    expect(boardProseBox!.width).toBeLessThanOrEqual(960);
    await assertAccessible(page, '/boards/{id}/read/40001 (Ask HN prose)');

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${boardId}/read/40002`,
      `/boards/${boardId}/read/40002`,
    );
    await expect(page.locator('.board-reader-fallback')).toBeVisible();
    await expect(page.locator('.board-reader-fallback')).toContainText('PDF document');
    await expect(page.locator('.board-reader-fallback')).toContainText('Open PDF');
    await expect(page.locator('.board-reader-fallback')).toContainText(
      'Open Hacker News Discussion (64 comments)',
    );
    await expect(page.locator('.js-font-dec')).toHaveCount(0);
    await expect(page.locator('.js-font-inc')).toHaveCount(0);
    await assertAccessible(page, '/boards/{id}/read/40002 (PDF fallback card)');
  });
});
