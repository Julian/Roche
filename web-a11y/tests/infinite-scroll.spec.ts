import { test, expect, type Route } from '@playwright/test';
import { assertAccessible, flushCssTransitions, gotoAndAssertOk } from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import { pairSyncToken } from './fixtures/seed';

describeRocheA11y('Roche Web Accessibility — Infinite Scroll & Pagination', (ctx) => {
  test('Inbox and Boards automatically append older pages on scroll, handle retry without spinning, and pass axe checks', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;

    // Seed a dedicated feed with 45 unread items (40 on page 1, 5 remaining)
    // plus a 60-story board (30 on page 1, 30 buffered on page 2).
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-scroll-seeder');

    const feedId = 'a11y-feed-autoscroll';
    const baseMs = Date.now() - 60_000;
    const snapIso = new Date(baseMs).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');
    const itemCount = 45;
    const seededItems = Array.from({ length: itemCount }, (_, idx) => {
      const num = idx + 1;
      const iso = new Date(baseMs - idx * 60_000).toISOString();
      return {
        id: `a11y-scroll-item-${String(num).padStart(2, '0')}`,
        kind: 'article',
        title: `Auto-Scroll Dispatch #${num}`,
        url: `https://scroll.example.org/dispatch-${num}`,
        summary: `Summary for dispatch #${num}.`,
        published_at: iso,
        created_at: iso,
        updated_at: iso,
        hlc: `${hlcMs}-${String(num + 10).padStart(4, '0')}-a11y-scroll`,
        content: {
          content_type: 'article',
          content_html: `<article><p>Body for dispatch #${num}.</p></article>`,
        },
        state: {
          inbox_state: 'unread',
          progress: 0.0,
          interaction_updated_at: iso,
          hlc: `${hlcMs}-${String(num + 10).padStart(4, '0')}-a11y-scroll`,
        },
      };
    });

    const boardStories = Array.from({ length: 60 }, (_, idx) => {
      const rank = idx + 1;
      const extId = String(50000 + rank);
      return {
        external_id: extId,
        rank,
        title: `Auto-Scroll Board Story #${rank}`,
        url: `https://board-scroll.example.org/story-${rank}`,
        discussion_url: `https://news.ycombinator.com/item?id=${extId}`,
        author: 'scroller',
        domain: 'board-scroll.example.org',
        published_at: snapIso,
        score: 300 - idx * 4,
        comment_count: 15 + idx,
        summary: null,
        self_text_html: null,
        metadata_json: '{}',
        fetched_at: snapIso,
      };
    });

    const syncRes = await fetch(`${baseUrl}/api/v1/sync/peer`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        peer_id: 'a11y-scroll-seeder',
        since_seq: 0,
        entries: [
          {
            id: feedId,
            kind: 'publication',
            title: 'Scroll Dispatch',
            url: 'https://scroll.example.org/feed.xml',
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0001-a11y-scroll`,
            collection_spec: { role: 'feed' },
            feed_source: {
              feed_url: 'https://scroll.example.org/feed.xml',
              source_type: 'rss',
              feed_title: 'Scroll Dispatch',
              poll_interval: 60,
              is_active: true,
              hlc: `${hlcMs}-0001-a11y-scroll`,
            },
          },
          ...seededItems,
        ],
        collection_entries: seededItems.map((entry, idx) => ({
          collection_id: feedId,
          entry_id: entry.id,
          added_at: entry.created_at,
          hlc: `${hlcMs}-${String(idx + 100).padStart(4, '0')}-a11y-scroll`,
        })),
        boards: [
          {
            id: '',
            adapter_type: 'hacker_news',
            source_key: 'best',
            source_url: 'https://news.ycombinator.com/best',
            source_config_json: '{"section":"best"}',
            title: 'HN Best Auto-Scroll',
            poll_interval: 30,
            order_mode: 'ranked',
            is_active: true,
            last_polled_at: snapIso,
            last_polled_by: 'a11y-scroll-seeder',
            snapshot_fetched_at: snapIso,
            snapshot_hlc: `${hlcMs}-0201-a11y-scroll`,
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0200-a11y-scroll`,
            snapshot_items: boardStories,
          },
        ],
      }),
    });
    expect(syncRes.status).toBe(200);

    const feedsRes = await fetch(`${baseUrl}/api/v1/feeds`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(feedsRes.status).toBe(200);
    const { feeds: syncedFeeds } = (await feedsRes.json()) as {
      feeds: Array<{ id: string; title: string }>;
    };
    const scrollFeed = syncedFeeds.find((f) => f.title === 'Scroll Dispatch');
    expect(scrollFeed).toBeTruthy();

    // 1. Legacy ?page=2 is canonicalized away; page 1 renders 40 items + visible load-more sentinel.
    await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(scrollFeed!.id)}&page=2`, '/');
    await expect(page).not.toHaveURL(/[?&]page=/);
    const streamRows = page.locator('.home-stream-list .inbox-row');
    await expect(streamRows).toHaveCount(40);
    await expect(page.locator('.inbox-load-more-footer')).toBeVisible();
    await expect(page.locator('nav.pager')).toHaveCount(0);
    await assertAccessible(page, '/?feed=... (with visible load-more footer)');

    // 2. Dismiss item #1 before scrolling so offset drift is exercised.
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/items/') && r.url().endsWith('/dismiss')
      ),
      streamRows.first().locator('button[data-item-action="dismiss"]').click(),
    ]);
    await expect(streamRows).toHaveCount(39);

    // 3. Verify failed auto-load shows Retry without tight-looping, then recovers on manual click.
    let failedAttempts = 0;
    const failInboxRoute = async (route: Route) => {
      failedAttempts += 1;
      await route.fulfill({
        status: 500,
        contentType: 'application/json',
        body: JSON.stringify({ title: 'Temporary error', detail: 'Simulated pagination failure' }),
      });
    };
    await page.route('**/api/v1/items/inbox*', failInboxRoute);
    await page.locator('.inbox-load-more-footer').scrollIntoViewIfNeeded();
    const retryBtn = page.locator('.inbox-load-more-btn');
    await expect(retryBtn).toHaveText('Retry loading more');
    await page.waitForTimeout(300);
    expect(failedAttempts).toBe(1);
    await page.unroute('**/api/v1/items/inbox*', failInboxRoute);

    await retryBtn.click();
    await expect(streamRows).toHaveCount(44);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Auto-Scroll Dispatch #41' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Auto-Scroll Dispatch #45' })
    ).toBeVisible();
    await expect(page.locator('.inbox-load-more-footer')).toHaveCount(0);

    await flushCssTransitions(page);
    await assertAccessible(page, '/?feed=... (after auto-scroll append)');

    // 4. Verify Boards auto-scroll appends buffered page 2 on scroll without clicking the button.
    const boardsRes = await fetch(`${baseUrl}/api/v1/boards`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(boardsRes.status).toBe(200);
    const { boards: syncedBoards } = (await boardsRes.json()) as {
      boards: Array<{ id: string; title: string }>;
    };
    const scrollBoard = syncedBoards.find((b) => b.title === 'HN Best Auto-Scroll');
    expect(scrollBoard).toBeTruthy();

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${encodeURIComponent(scrollBoard!.id)}`,
      `/boards/${encodeURIComponent(scrollBoard!.id)}`
    );
    const boardRows = page.locator('#roche-board-list .board-row');
    await expect(boardRows).toHaveCount(30);
    await expect(page.locator('.board-load-more .js-board-load-more')).toBeVisible();
    await assertAccessible(page, '/boards (with visible load-more sentinel)');

    await page.locator('.board-load-more').scrollIntoViewIfNeeded();
    await expect(boardRows).toHaveCount(60);
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="50031"]')
    ).toBeVisible();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="50060"]')
    ).toHaveCount(1);
    await flushCssTransitions(page);
    await assertAccessible(page, '/boards (after auto-scroll append)');
  });
});
