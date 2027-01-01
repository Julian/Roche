import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  flushCssTransitions,
  gotoAndAssertOk,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import { makeFeedSyncEntry, pairSyncToken, pushPeerSync } from './fixtures/seed';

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
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/quick-log'),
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
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/entries/') &&
          r.url().endsWith('/log'),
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
          r.url().includes('/complete/'),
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
          r.url().includes('/complete/'),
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

  test('Unified Home Queue widget and kind-scoped Prioritize workflow pass axe AA with zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;
    const stamp = Date.now();
    const movieA = `Prioritize Film Alpha ${stamp}`;
    const movieB = `Prioritize Film Beta ${stamp}`;

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');
    for (const title of [movieA, movieB]) {
      await page.locator('#queue-add-title').fill(title);
      await page.locator('#queue-add-kind').selectOption('movie');
      await page.locator('#queue-add-action').selectOption('want');
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/quick-log'),
        ),
        page.locator('aside.queue-rail details form button[type="submit"]').click(),
      ]);
    }

    // Filter unified Queue by Movie via compact <select>, then Prioritize scoped to movies
    const kindSelect = page.locator('#queue-kind');
    await kindSelect.selectOption('movie');
    await expect(page).toHaveURL(/kind=movie/);
    const prioritizeLink = page.locator('.queue-prioritize-link');
    await expect(prioritizeLink).toHaveText('Prioritize Movies →');
    await expect(prioritizeLink).toHaveAttribute('href', '/rank/queue?want=true&kind=movie');
    await prioritizeLink.click();

    await expect(page).toHaveURL(/\/rank\/queue\?want=true&kind=movie/);
    const crumb = page.locator('nav.rank-crumb');
    await expect(crumb).toContainText('Queue');
    await expect(crumb).toContainText('Movies');
    await expect(crumb).toContainText('Prioritize');
    await expect(page.locator('#roche-nav a[href="/queue"]')).toHaveAttribute(
      'aria-current',
      'page',
    );
    await assertNoHorizontalOverflow(page, '/rank/queue?want=true&kind=movie');
    await assertAccessible(page, '/rank/queue?want=true&kind=movie');

    // Done returns directly to /queue?kind=movie
    await page.locator('.rank-studio-head-actions a', { hasText: 'Done' }).click();
    await expect(page).toHaveURL(/\/queue\?kind=movie/);

    // Uppercase ?kind=MOVIE and legacy ?queue=want:book normalize cleanly while keeping #queue-kind visible
    await gotoAndAssertOk(page, baseUrl, '/queue?kind=MOVIE', '/queue');
    await expect(page).toHaveURL(/kind=movie/);
    await expect(page.locator('#queue-kind')).toBeVisible();
    await expect(page.locator('#queue-kind')).toHaveValue('movie');

    await gotoAndAssertOk(page, baseUrl, '/queue?queue=want:book', '/queue');
    await expect(page).toHaveURL(/kind=book/);
    await expect(page).not.toHaveURL(/queue=/);
    await expect(page.locator('#queue-kind')).toBeVisible();
    await expect(page.locator('#queue-kind')).toHaveValue('book');

    // Home Queue widget shows mixed kinds (movies + books) and supports Remove + Undo & Finish + Undo
    await gotoAndAssertOk(page, baseUrl, '/', '/');
    const homeQueue = page.locator('section[aria-label="Queue"]');
    await expect(homeQueue).toBeVisible();
    const movieRowB = homeQueue.locator('.home-queue-row', { hasText: movieB });
    await expect(movieRowB).toBeVisible();
    await expect(movieRowB).toContainText('Movie');
    await assertNoHorizontalOverflow(page, '/ (Home unified Queue widget)');
    await assertAccessible(page, '/ (Home unified Queue widget)');

    await movieRowB.locator('button[data-item-action="more"]').click();
    const rowMenu = page.locator('[role="menu"][data-state="open"]');
    await expect(rowMenu).toBeVisible();
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'DELETE' && r.url().includes('/api/v1/catalog/want/'),
      ),
      rowMenu.locator('button[data-item-action="queue"]').click(),
    ]);
    await expect(movieRowB).toHaveCount(0);

    // Undo restores the removed item cleanly via idempotent addListEntry
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/lists/'),
      ),
      page.locator('#roche-toast-region .roche-toast-undo').last().click(),
    ]);
    await expect(homeQueue.locator('.home-queue-row', { hasText: movieB })).toBeVisible();

    // Finish (✓) from Home Queue widget logs to Diary, hands focus to sibling row, and Undo restores it
    const movieRowA = homeQueue.locator('.home-queue-row', { hasText: movieA });
    await expect(movieRowA).toBeVisible();
    await movieRowA.locator('button[data-queue-action="finish"]').focus();
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/'),
      ),
      page.keyboard.press('Enter'),
    ]);
    await expect(movieRowA).toHaveCount(0);
    await expect(homeQueue.locator('.home-queue-title:focus')).toHaveCount(1);

    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'DELETE' && r.url().includes('/api/v1/catalog/diary/'),
      ),
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/lists/'),
      ),
      page.locator('#roche-toast-region .roche-toast-undo').last().click(),
    ]);
    await expect(homeQueue.locator('.home-queue-row', { hasText: movieA })).toBeVisible();
  });

  test('Direct /rank/starred error recovery, mixed-kind custom list gating, and Audio Up Next + Queued heading pass axe AA', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-queue-review-gaps');
    const stamp = Date.now();

    // 1. Direct /rank/starred renders editorial error card with Back to Starred recovery link
    await gotoAndAssertOk(page, baseUrl, '/rank/starred', '/rank/starred');
    const errorCard = page.locator('.rank-error-card');
    await expect(errorCard).toBeVisible();
    await expect(errorCard.locator('[role="alert"]')).toBeVisible();
    const backToStarred = errorCard.locator('a', { hasText: 'Back to Starred' });
    await expect(backToStarred).toHaveAttribute('href', '/lists/starred');
    await assertNoHorizontalOverflow(page, '/rank/starred (error recovery)');
    await assertAccessible(page, '/rank/starred (error recovery)');
    await backToStarred.click();
    await expect(page).toHaveURL(/\/lists\/starred$/);

    // 2. Mixed-kind custom list hides unfiltered Rank with guidance, enables Rank when filtered by kind
    const mixedSlug = `mixed-showcase-${stamp}`;
    const createListRes = await fetch(`${baseUrl}/api/v1/catalog/lists`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({ title: `Mixed Showcase ${stamp}`, slug: mixedSlug }),
    });
    expect([200, 201]).toContain(createListRes.status);
    const createdList = (await createListRes.json()) as { slug?: string | null; id: string };
    const canonicalMixedSlug = createdList.slug ?? mixedSlug;
    for (const [title, kind] of [
      [`Mixed Book One ${stamp}`, 'book'],
      [`Mixed Book Two ${stamp}`, 'book'],
      [`Mixed Film One ${stamp}`, 'movie'],
    ] as const) {
      const addRes = await fetch(
        `${baseUrl}/api/v1/catalog/lists/${encodeURIComponent(canonicalMixedSlug)}/entries/resolve`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
          body: JSON.stringify({ title_or_id: title, kind }),
        },
      );
      expect([200, 201]).toContain(addRes.status);
    }

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/lists/${canonicalMixedSlug}`,
      `/lists/${canonicalMixedSlug}`,
    );
    await expect(page.locator('a[href^="/rank/"]')).toHaveCount(0);
    await expect(page.locator('aside.lists-rail')).toContainText(
      'Filter by a media type to rank works in this mixed list.',
    );
    await assertNoHorizontalOverflow(page, `/lists/${canonicalMixedSlug} (unfiltered mixed list)`);
    await assertAccessible(page, `/lists/${canonicalMixedSlug} (unfiltered mixed list)`);

    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Book/ }).click();
    await expect(page).toHaveURL(/kind=book/);
    const rankBtn = page.locator('.list-detail-head-actions a', { hasText: 'Rank' });
    await expect(rankBtn).toBeVisible();
    await expect(rankBtn).toHaveAttribute('href', `/rank/${canonicalMixedSlug}?kind=book`);
    await rankBtn.click();
    await expect(page).toHaveURL(new RegExp(`/rank/${canonicalMixedSlug}\\?kind=book`));
    await expect(page.locator('nav.rank-crumb a', { hasText: 'Books' })).toHaveAttribute(
      'href',
      `/lists/${canonicalMixedSlug}?kind=book`,
    );
    await page.locator('.rank-studio-head-actions a', { hasText: 'Done' }).click();
    await expect(page).toHaveURL(new RegExp(`/lists/${canonicalMixedSlug}\\?kind=book`));

    // 3. Audio Up Next + Queued heading appear together clearly when a podcast episode is in Audio Up Next
    const podFeedId = `a11y-q-pod-feed-${stamp}`;
    const podEpId = `a11y-q-pod-ep-${stamp}`;
    const podEpTitle = `Queue Audio Episode ${stamp}`;
    const nowIso = '2026-12-28T10:00:00Z';
    const hlc = `${stamp}-0001-a11y`;
    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-queue-audio-peer',
      entries: [
        makeFeedSyncEntry({
          id: podFeedId,
          kind: 'podcast',
          sourceType: 'podcast',
          title: 'Queue Audio Show',
          url: `https://audio.example/feed-${stamp}.xml`,
          createdAt: nowIso,
          hlc,
        }),
        {
          id: podEpId,
          kind: 'podcast_episode',
          title: podEpTitle,
          url: `https://audio.example/ep-${stamp}`,
          published_at: nowIso,
          created_at: nowIso,
          updated_at: nowIso,
          hlc,
          content: {
            content_type: 'audio',
            audio_url: `https://audio.example/ep-${stamp}.mp3`,
            duration: 1800,
          },
          state: {
            inbox_state: 'unread',
            progress: 0,
            interaction_updated_at: nowIso,
            hlc,
          },
        },
      ],
      collection_entries: [
        {
          collection_id: podFeedId,
          entry_id: podEpId,
          added_at: nowIso,
          hlc,
        },
      ],
    });
    const inboxRes = await fetch(`${baseUrl}/api/v1/items/inbox?per_page=50`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(inboxRes.status).toBe(200);
    const inboxJson = (await inboxRes.json()) as {
      items: Array<{ id: string; title: string }>;
    };
    const resolvedPodEp = inboxJson.items.find((i) => i.title === podEpTitle);
    expect(resolvedPodEp).toBeTruthy();

    const aqRes = await fetch(`${baseUrl}/api/v1/audio-queue/items`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({ entry_id: resolvedPodEp!.id, placement: 'end' }),
    });
    expect(aqRes.status).toBe(200);

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');
    await expect(page.locator('section[aria-label="Audio Up Next"]')).toBeVisible();
    await expect(page.locator('section[aria-label="Queued items"] h3')).toContainText('Queued');
    await assertNoHorizontalOverflow(page, '/queue (Audio Up Next + Queued heading)');
    await assertAccessible(page, '/queue (Audio Up Next + Queued heading)');

    // Clean up Audio Up Next so sibling tests stay isolated
    await fetch(`${baseUrl}/api/v1/audio-queue`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${token}` },
    });
  });
});
