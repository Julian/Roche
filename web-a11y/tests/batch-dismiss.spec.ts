import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  flushCssTransitions,
  gotoAndAssertOk,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import { makeFeedSyncEntry, pairSyncToken, pushPeerSync } from './fixtures/seed';

const DAY_MS = 24 * 60 * 60 * 1000;

interface BatchDismissApiResponse {
  archived_count: number;
  archived_ids: string[];
  protected_count: number;
  remaining_count: number;
}

describeRocheA11y('Roche Web Accessibility — Safe Reversible Batch Dismiss', (ctx) => {
  test('overflow menu demotion, pinned dry-run commit, protected items, red destructive confirm (light & dark), and real batch Undo', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-batch-seeder');

    const nowMs = Date.now();
    const oldIsoA = new Date(nowMs - 14 * DAY_MS).toISOString();
    const oldIsoB = new Date(nowMs - 15 * DAY_MS).toISOString();
    const oldIsoProg = new Date(nowMs - 16 * DAY_MS).toISOString();
    const oldIsoPod = new Date(nowMs - 17 * DAY_MS).toISOString();
    const recentIso = new Date(nowMs - 1 * DAY_MS).toISOString();
    const hlcMs = String(nowMs).padStart(15, '0');

    const rssFeedId = 'a11y-batch-rss-feed';
    const podFeedId = 'a11y-batch-pod-feed';
    const podEpId = 'a11y-batch-queued-ep';

    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-batch-seeder',
      entries: [
        makeFeedSyncEntry({
          id: rssFeedId,
          kind: 'publication',
          sourceType: 'rss',
          title: 'Batch Review RSS',
          url: 'https://batch-rss.example.org/feed.xml',
          createdAt: oldIsoPod,
          hlc: `${hlcMs}-0001-a11y-batch`,
        }),
        makeFeedSyncEntry({
          id: podFeedId,
          kind: 'podcast',
          sourceType: 'podcast',
          title: 'Batch Review Podcast',
          url: 'https://batch-pod.example.org/feed.xml',
          createdAt: oldIsoPod,
          hlc: `${hlcMs}-0002-a11y-batch`,
        }),
        {
          id: 'a11y-batch-old-a',
          kind: 'article',
          title: 'Old Eligible Essay A',
          url: 'https://batch-rss.example.org/old-a',
          summary: 'Published two weeks ago.',
          published_at: oldIsoA,
          created_at: oldIsoA,
          updated_at: oldIsoA,
          hlc: `${hlcMs}-0010-a11y-batch`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Old Essay A body.</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: oldIsoA,
            hlc: `${hlcMs}-0010-a11y-batch`,
          },
        },
        {
          id: 'a11y-batch-old-b',
          kind: 'article',
          title: 'Old Eligible Essay B',
          url: 'https://batch-rss.example.org/old-b',
          summary: 'Published fifteen days ago.',
          published_at: oldIsoB,
          created_at: oldIsoB,
          updated_at: oldIsoB,
          hlc: `${hlcMs}-0011-a11y-batch`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Old Essay B body.</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: oldIsoB,
            hlc: `${hlcMs}-0011-a11y-batch`,
          },
        },
        {
          id: 'a11y-batch-recent-c',
          kind: 'article',
          title: 'Recent Eligible Essay C',
          url: 'https://batch-rss.example.org/recent-c',
          summary: 'Published yesterday.',
          published_at: recentIso,
          created_at: recentIso,
          updated_at: recentIso,
          hlc: `${hlcMs}-0012-a11y-batch`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Recent Essay C body.</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: recentIso,
            hlc: `${hlcMs}-0012-a11y-batch`,
          },
        },
        {
          id: 'a11y-batch-in-progress',
          kind: 'article',
          title: 'Old In-Progress Monograph',
          url: 'https://batch-rss.example.org/in-progress',
          summary: 'Halfway read monograph.',
          published_at: oldIsoProg,
          created_at: oldIsoProg,
          updated_at: oldIsoProg,
          hlc: `${hlcMs}-0013-a11y-batch`,
          content: {
            content_type: 'article',
            content_html: '<article><p>In-progress body.</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.45,
            interaction_updated_at: oldIsoProg,
            hlc: `${hlcMs}-0013-a11y-batch`,
          },
        },
        {
          id: podEpId,
          kind: 'podcast_episode',
          title: 'Queued Podcast Episode',
          url: 'https://batch-pod.example.org/ep-1',
          summary: 'Queued in Audio Up Next.',
          published_at: oldIsoPod,
          created_at: oldIsoPod,
          updated_at: oldIsoPod,
          hlc: `${hlcMs}-0014-a11y-batch`,
          content: {
            content_type: 'audio',
            audio_url: 'https://batch-pod.example.org/ep-1.mp3',
            duration: 1800,
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: oldIsoPod,
            hlc: `${hlcMs}-0014-a11y-batch`,
          },
        },
      ],
      collection_entries: [
        {
          collection_id: rssFeedId,
          entry_id: 'a11y-batch-old-a',
          added_at: oldIsoA,
          hlc: `${hlcMs}-0101-a11y-batch`,
        },
        {
          collection_id: rssFeedId,
          entry_id: 'a11y-batch-old-b',
          added_at: oldIsoB,
          hlc: `${hlcMs}-0102-a11y-batch`,
        },
        {
          collection_id: rssFeedId,
          entry_id: 'a11y-batch-recent-c',
          added_at: recentIso,
          hlc: `${hlcMs}-0103-a11y-batch`,
        },
        {
          collection_id: rssFeedId,
          entry_id: 'a11y-batch-in-progress',
          added_at: oldIsoProg,
          hlc: `${hlcMs}-0104-a11y-batch`,
        },
        {
          collection_id: podFeedId,
          entry_id: podEpId,
          added_at: oldIsoPod,
          hlc: `${hlcMs}-0105-a11y-batch`,
        },
      ],
    });

    // Resolve the server-assigned UUID for the podcast episode and queue it in Audio Up Next
    // so it is protected from batch dismiss
    const seededInboxRes = await fetch(`${baseUrl}/api/v1/items/inbox?per_page=50`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(seededInboxRes.status).toBe(200);
    const seededInbox = (await seededInboxRes.json()) as {
      items: Array<{ id: string; title: string }>;
    };
    const podEpisode = seededInbox.items.find((i) => i.title === 'Queued Podcast Episode');
    expect(podEpisode).toBeTruthy();

    const queueRes = await fetch(`${baseUrl}/api/v1/audio-queue/items`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({ entry_id: podEpisode!.id, placement: 'end' }),
    });
    expect(queueRes.status).toBe(200);

    await gotoAndAssertOk(page, baseUrl, '/', '/');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Old Eligible Essay A' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Recent Eligible Essay C' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Queued Podcast Episode' })
    ).toBeVisible();

    // 1. No bare inline "Dismiss All New" button in toolbar; overflow menu replaces it
    await expect(
      page.locator('.inbox-toolbar-actions > button', {
        hasText: /Dismiss (All|Feed|Shown) New/i,
      })
    ).toHaveCount(0);

    const overflowTrigger = page.locator('button[aria-label="More inbox actions"]');
    const overflowPanel = page.locator('#roche-inbox-actions-popover');
    await expect(overflowTrigger).toBeVisible();
    await expect(overflowTrigger).toHaveAttribute('aria-expanded', 'false');
    await expect(overflowPanel).toBeHidden();

    // 2. Open overflow menu, check viewport bounds & axe accessibility
    await overflowTrigger.click();
    await expect(overflowPanel).toBeVisible();
    await expect(overflowTrigger).toHaveAttribute('aria-expanded', 'true');
    await expect(overflowPanel).toContainText('Dismiss older than 7 days…');
    await expect(overflowPanel).toContainText('Dismiss older than 30 days…');
    await expect(overflowPanel).toContainText('Dismiss all new in Inbox…');
    await expect(overflowPanel).toContainText('In-progress & Up Next items are kept.');

    const vpWidth = page.viewportSize()?.width ?? 1280;
    const panelBox = await overflowPanel.boundingBox();
    expect(panelBox).toBeTruthy();
    expect(panelBox!.x).toBeGreaterThanOrEqual(0);
    expect(panelBox!.x + panelBox!.width).toBeLessThanOrEqual(vpWidth + 1);
    await assertNoHorizontalOverflow(page, '/ (inbox overflow menu open)');
    await assertAccessible(page, '/ (inbox overflow menu open)');

    // 3. Dry-run with 0 matches ("older than 30 days") shows informative toast & skips modal
    const [dry30Resp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss older than 30 days…' }).click(),
    ]);
    expect(dry30Resp.status()).toBe(200);
    expect(dry30Resp.request().postDataJSON()).toMatchObject({
      all_unread: true,
      older_than_days: 30,
      dry_run: true,
    });
    const confirmDialog = page.locator('#roche-confirm-dialog');
    await expect(confirmDialog).not.toBeVisible();
    await expect(page.locator('#roche-toast-region')).toContainText(
      'No new items older than 30 days'
    );
    await page.locator('#roche-toast-region .roche-toast-close').first().click();

    // 4. Dry-run for "older than 7 days" opens red destructive confirm modal with Cancel focused
    await overflowTrigger.click();
    await expect(overflowPanel).toBeVisible();
    const [dry7Resp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss older than 7 days…' }).click(),
    ]);
    expect(dry7Resp.status()).toBe(200);
    expect(dry7Resp.request().postDataJSON()).toMatchObject({
      all_unread: true,
      older_than_days: 7,
      dry_run: true,
    });
    const dry7Body = (await dry7Resp.json()) as BatchDismissApiResponse;
    expect(dry7Body.archived_count).toBe(2);
    expect(dry7Body.archived_ids).toHaveLength(2);
    expect(dry7Body.protected_count).toBe(2);
    expect(dry7Body.remaining_count).toBe(0);

    await expect(overflowPanel).toBeHidden();
    await expect(confirmDialog).toBeVisible();
    await expect(confirmDialog).toContainText('Dismiss 2 new items older than 7 days in Inbox?');
    await expect(confirmDialog).toContainText('2 in-progress or Up Next items will be kept.');

    const cancelBtn = confirmDialog.locator('button', { hasText: 'Cancel' });
    const confirmBtn = confirmDialog.locator('button.btn-danger', { hasText: 'Dismiss 2 Items' });
    await expect(confirmBtn).toBeVisible();
    await expect(cancelBtn).toBeFocused();
    await assertNoHorizontalOverflow(page, '/ (batch dismiss confirm modal light)');
    await assertAccessible(page, '/ (batch dismiss confirm modal light)');

    // Pressing Enter while Cancel is focused cancels safely and restores focus to trigger
    await page.keyboard.press('Enter');
    await expect(confirmDialog).not.toBeVisible();
    await expect(overflowTrigger).toBeFocused();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Old Eligible Essay A' })
    ).toBeVisible();

    // 5. Verify confirm modal contrast in dark mode, then confirm pinned commit & verify protection
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);

    await overflowTrigger.click();
    await expect(overflowPanel).toBeVisible();
    await assertAccessible(page, '/ (inbox overflow menu open dark)');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss older than 7 days…' }).click(),
    ]);
    await expect(confirmDialog).toBeVisible();
    await flushCssTransitions(page);
    await assertAccessible(page, '/ (batch dismiss confirm modal dark)');

    const [commit7Resp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      confirmBtn.click(),
    ]);
    expect(commit7Resp.status()).toBe(200);
    // Commit pins the exact dry-run preview IDs with all_unread: false (zero TOCTOU race)
    expect(commit7Resp.request().postDataJSON()).toMatchObject({
      item_ids: dry7Body.archived_ids,
      all_unread: false,
      older_than_days: 7,
      dry_run: false,
    });
    const commit7Body = (await commit7Resp.json()) as BatchDismissApiResponse;
    expect(commit7Body.archived_count).toBe(2);
    expect(commit7Body.archived_ids).toHaveLength(2);

    // Eligible old essays are dismissed; recent, in-progress, and Up Next episode stay intact
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Old Eligible Essay A' })
    ).toHaveCount(0);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Old Eligible Essay B' })
    ).toHaveCount(0);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Recent Eligible Essay C' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Queued Podcast Episode' })
    ).toBeVisible();
    await expect(page.locator('.inbox-row', { hasText: 'Old In-Progress Monograph' })).toBeVisible();

    const toastRegion = page.locator('#roche-toast-region');
    const undoBtn = toastRegion.locator('.roche-toast-undo').last();
    await expect(toastRegion).toContainText('Dismissed 2 items');
    await expect(undoBtn).toBeVisible();
    await assertAccessible(page, '/ (batch dismiss undo toast dark)');

    // 6. Clicking Undo calls restore-batch and restores both dismissed essays back into Inbox
    const [restoreResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/restore-batch')
      ),
      undoBtn.click(),
    ]);
    expect(restoreResp.status()).toBe(200);
    await expect(toastRegion).toContainText('Restored 2 items');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Old Eligible Essay A' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Old Eligible Essay B' })
    ).toBeVisible();

    // Restore light mode
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
  });

  test('narrowed-filter Dismiss shown new (N)… dismisses only eligible shown items and supports Undo', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-narrow-seeder');

    const nowMs = Date.now();
    const iso1 = new Date(nowMs - 60_000).toISOString();
    const iso2 = new Date(nowMs - 120_000).toISOString();
    const iso3 = new Date(nowMs - 180_000).toISOString();
    const iso4 = new Date(nowMs - 240_000).toISOString();
    const hlcMs = String(nowMs).padStart(15, '0');
    const feedId = 'a11y-narrow-feed';

    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-narrow-seeder',
      entries: [
        makeFeedSyncEntry({
          id: feedId,
          kind: 'publication',
          sourceType: 'rss',
          title: 'Narrow Filter Review',
          url: 'https://narrow.example.org/feed.xml',
          createdAt: iso4,
          hlc: `${hlcMs}-0001-a11y-narrow`,
        }),
        {
          id: 'a11y-narrow-alpha',
          kind: 'article',
          title: 'NarrowTarget Dispatch Alpha',
          url: 'https://narrow.example.org/alpha',
          summary: 'Eligible matching item alpha.',
          published_at: iso1,
          created_at: iso1,
          updated_at: iso1,
          hlc: `${hlcMs}-0010-a11y-narrow`,
          content: {
            content_type: 'article',
            content_html: '<article><p>NarrowTarget Alpha</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: iso1,
            hlc: `${hlcMs}-0010-a11y-narrow`,
          },
        },
        {
          id: 'a11y-narrow-beta',
          kind: 'article',
          title: 'NarrowTarget Dispatch Beta',
          url: 'https://narrow.example.org/beta',
          summary: 'Eligible matching item beta.',
          published_at: iso2,
          created_at: iso2,
          updated_at: iso2,
          hlc: `${hlcMs}-0011-a11y-narrow`,
          content: {
            content_type: 'article',
            content_html: '<article><p>NarrowTarget Beta</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: iso2,
            hlc: `${hlcMs}-0011-a11y-narrow`,
          },
        },
        {
          id: 'a11y-narrow-inprog',
          kind: 'article',
          title: 'NarrowTarget In-Progress Gamma',
          url: 'https://narrow.example.org/gamma',
          summary: 'Protected matching item gamma.',
          published_at: iso3,
          created_at: iso3,
          updated_at: iso3,
          hlc: `${hlcMs}-0012-a11y-narrow`,
          content: {
            content_type: 'article',
            content_html: '<article><p>NarrowTarget Gamma</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.35,
            interaction_updated_at: iso3,
            hlc: `${hlcMs}-0012-a11y-narrow`,
          },
        },
        {
          id: 'a11y-narrow-other',
          kind: 'article',
          title: 'Unrelated Background Essay',
          url: 'https://narrow.example.org/other',
          summary: 'An unrelated essay about typography.',
          published_at: iso4,
          created_at: iso4,
          updated_at: iso4,
          hlc: `${hlcMs}-0013-a11y-narrow`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Unrelated essay</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: iso4,
            hlc: `${hlcMs}-0013-a11y-narrow`,
          },
        },
      ],
      collection_entries: [
        {
          collection_id: feedId,
          entry_id: 'a11y-narrow-alpha',
          added_at: iso1,
          hlc: `${hlcMs}-0101-a11y-narrow`,
        },
        {
          collection_id: feedId,
          entry_id: 'a11y-narrow-beta',
          added_at: iso2,
          hlc: `${hlcMs}-0102-a11y-narrow`,
        },
        {
          collection_id: feedId,
          entry_id: 'a11y-narrow-inprog',
          added_at: iso3,
          hlc: `${hlcMs}-0103-a11y-narrow`,
        },
        {
          collection_id: feedId,
          entry_id: 'a11y-narrow-other',
          added_at: iso4,
          hlc: `${hlcMs}-0104-a11y-narrow`,
        },
      ],
    });

    const narrowInboxRes = await fetch(
      `${baseUrl}/api/v1/items/inbox?search=NarrowTarget&per_page=50`,
      { headers: { Authorization: `Bearer ${token}` } }
    );
    expect(narrowInboxRes.status).toBe(200);
    const narrowInbox = (await narrowInboxRes.json()) as {
      items: Array<{ id: string; title: string; read_progress: number }>;
    };
    const alphaItem = narrowInbox.items.find((i) => i.title === 'NarrowTarget Dispatch Alpha');
    const betaItem = narrowInbox.items.find((i) => i.title === 'NarrowTarget Dispatch Beta');
    const gammaItem = narrowInbox.items.find((i) => i.title === 'NarrowTarget In-Progress Gamma');
    expect(alphaItem).toBeTruthy();
    expect(betaItem).toBeTruthy();
    expect(gammaItem?.read_progress).toBeCloseTo(0.35, 2);

    await gotoAndAssertOk(page, baseUrl, '/?q=NarrowTarget', '/');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget Dispatch Alpha' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget Dispatch Beta' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget In-Progress Gamma' })
    ).toBeVisible();

    const overflowTrigger = page.locator('button[aria-label="More inbox actions"]');
    const overflowPanel = page.locator('#roche-inbox-actions-popover');
    await overflowTrigger.click();
    await expect(overflowPanel).toBeVisible();
    await expect(overflowPanel).toContainText('Dismiss shown new (2)…');
    await expect(overflowPanel).not.toContainText('Dismiss older than 7 days…');
    await expect(overflowPanel).not.toContainText('Dismiss all new in Inbox…');
    await assertAccessible(page, '/?q=NarrowTarget (narrowed overflow menu)');

    const [dryShownResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss shown new (2)…' }).click(),
    ]);
    expect(dryShownResp.status()).toBe(200);
    const dryShownPayload = dryShownResp.request().postDataJSON() as {
      item_ids: string[];
      all_unread: boolean;
      dry_run: boolean;
    };
    expect(dryShownPayload.all_unread).toBe(false);
    expect(dryShownPayload.dry_run).toBe(true);
    expect([...dryShownPayload.item_ids].sort()).toEqual(
      [alphaItem!.id, betaItem!.id].sort()
    );

    const confirmDialog = page.locator('#roche-confirm-dialog');
    await expect(confirmDialog).toBeVisible();
    await expect(confirmDialog).toContainText('Dismiss 2 shown new items?');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      confirmDialog.locator('button.btn-danger', { hasText: 'Dismiss 2 Items' }).click(),
    ]);

    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget Dispatch Alpha' })
    ).toHaveCount(0);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget Dispatch Beta' })
    ).toHaveCount(0);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget In-Progress Gamma' })
    ).toBeVisible();

    const toastRegion = page.locator('#roche-toast-region');
    await expect(toastRegion).toContainText('Dismissed 2 items');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/restore-batch')
      ),
      toastRegion.locator('.roche-toast-undo').last().click(),
    ]);
    await expect(toastRegion).toContainText('Restored 2 items');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget Dispatch Alpha' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'NarrowTarget Dispatch Beta' })
    ).toBeVisible();
  });

  test('cross-route Undo after navigating / -> /feeds -> / immediately refreshes Inbox without reload', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-crossroute-seeder');

    const nowMs = Date.now();
    const iso1 = new Date(nowMs - 30_000).toISOString();
    const iso2 = new Date(nowMs - 60_000).toISOString();
    const iso3 = new Date(nowMs - 90_000).toISOString();
    const hlcMs = String(nowMs).padStart(15, '0');
    const feedId = 'a11y-crossroute-feed';

    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-crossroute-seeder',
      entries: [
        makeFeedSyncEntry({
          id: feedId,
          kind: 'publication',
          sourceType: 'rss',
          title: 'Cross-Route Dispatch',
          url: 'https://crossroute.example.org/feed.xml',
          createdAt: iso3,
          hlc: `${hlcMs}-0001-a11y-xroute`,
        }),
        {
          id: 'a11y-xroute-one',
          kind: 'article',
          title: 'Cross-Route Essay One',
          url: 'https://crossroute.example.org/one',
          summary: 'First cross-route undo essay.',
          published_at: iso1,
          created_at: iso1,
          updated_at: iso1,
          hlc: `${hlcMs}-0010-a11y-xroute`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Cross-Route One</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: iso1,
            hlc: `${hlcMs}-0010-a11y-xroute`,
          },
        },
        {
          id: 'a11y-xroute-two',
          kind: 'article',
          title: 'Cross-Route Essay Two',
          url: 'https://crossroute.example.org/two',
          summary: 'Second cross-route undo essay.',
          published_at: iso2,
          created_at: iso2,
          updated_at: iso2,
          hlc: `${hlcMs}-0011-a11y-xroute`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Cross-Route Two</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.0,
            interaction_updated_at: iso2,
            hlc: `${hlcMs}-0011-a11y-xroute`,
          },
        },
        {
          id: 'a11y-xroute-inprog',
          kind: 'article',
          title: 'Cross-Route In-Progress Three',
          url: 'https://crossroute.example.org/three',
          summary: 'Protected in-progress essay.',
          published_at: iso3,
          created_at: iso3,
          updated_at: iso3,
          hlc: `${hlcMs}-0012-a11y-xroute`,
          content: {
            content_type: 'article',
            content_html: '<article><p>Cross-Route Three</p></article>',
          },
          state: {
            inbox_state: 'unread',
            progress: 0.35,
            interaction_updated_at: iso3,
            hlc: `${hlcMs}-0012-a11y-xroute`,
          },
        },
      ],
      collection_entries: [
        {
          collection_id: feedId,
          entry_id: 'a11y-xroute-one',
          added_at: iso1,
          hlc: `${hlcMs}-0101-a11y-xroute`,
        },
        {
          collection_id: feedId,
          entry_id: 'a11y-xroute-two',
          added_at: iso2,
          hlc: `${hlcMs}-0102-a11y-xroute`,
        },
        {
          collection_id: feedId,
          entry_id: 'a11y-xroute-inprog',
          added_at: iso3,
          hlc: `${hlcMs}-0103-a11y-xroute`,
        },
      ],
    });

    await gotoAndAssertOk(page, baseUrl, '/', '/');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay One' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay Two' })
    ).toBeVisible();

    const overflowTrigger = page.locator('button[aria-label="More inbox actions"]');
    const overflowPanel = page.locator('#roche-inbox-actions-popover');
    await overflowTrigger.click();
    const [dryAllResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss all new in Inbox…' }).click(),
    ]);
    expect(dryAllResp.status()).toBe(200);
    const dryAllBody = (await dryAllResp.json()) as BatchDismissApiResponse;
    expect(dryAllBody.archived_count).toBeGreaterThanOrEqual(2);

    const confirmDialog = page.locator('#roche-confirm-dialog');
    await expect(confirmDialog).toBeVisible();
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      confirmDialog.locator('button.btn-danger').click(),
    ]);

    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay One' })
    ).toHaveCount(0);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay Two' })
    ).toHaveCount(0);

    const toastRegion = page.locator('#roche-toast-region');
    const undoBtn = toastRegion.locator('.roche-toast-undo').last();
    await expect(undoBtn).toBeVisible();

    // SPA-navigate away to /feeds, then back to / while the 15s Undo toast remains open
    await page.locator('#roche-nav a[href="/feeds"]').click();
    await expect(page).toHaveURL(/\/feeds$/);
    await expect(page.locator('text=Editorial Essays').first()).toBeVisible();
    await expect(undoBtn).toBeVisible();

    await page.locator('header.masthead h1 a[href="/"]').click();
    await expect(page).toHaveURL(/\/$/);
    await expect(page.locator('.home-stream-title-group h2')).toHaveText('Inbox');
    await expect(
      page.locator('.inbox-row', { hasText: 'Cross-Route In-Progress Three' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay One' })
    ).toHaveCount(0);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay Two' })
    ).toHaveCount(0);

    // Clicking Undo on the persisted toast from the prior HomePage instance invalidates data
    // and immediately repopulates the newly mounted Inbox without manual reload
    const [restoreResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/restore-batch')
      ),
      undoBtn.click(),
    ]);
    expect(restoreResp.status()).toBe(200);
    await expect(toastRegion).toContainText(`Restored ${dryAllBody.archived_count} items`);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay One' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Cross-Route Essay Two' })
    ).toBeVisible();
  });

  test('high-threshold (>50 items) typed confirmation guard (light & dark), disabled hover contrast, Enter-key safety, and 375px bounds', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-bulk-seeder');

    const bulkFeedId = 'a11y-bulk-guard-feed';
    const baseMs = Date.now() - 60_000;
    const snapIso = new Date(baseMs).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');
    const itemCount = 52;
    const bulkItems = Array.from({ length: itemCount }, (_, idx) => {
      const num = idx + 1;
      const iso = new Date(baseMs - idx * 60_000).toISOString();
      return {
        id: `a11y-bulk-item-${String(num).padStart(2, '0')}`,
        kind: 'article',
        title: `Bulk Guard Dispatch #${String(num).padStart(2, '0')}`,
        url: `https://bulk-guard.example.org/item-${num}`,
        summary: `Summary for bulk dispatch #${num}.`,
        published_at: iso,
        created_at: iso,
        updated_at: iso,
        hlc: `${hlcMs}-${String(num + 10).padStart(4, '0')}-a11y-bulk`,
        content: {
          content_type: 'article',
          content_html: `<article><p>Bulk body #${num}.</p></article>`,
        },
        state: {
          inbox_state: 'unread',
          progress: 0.0,
          interaction_updated_at: iso,
          hlc: `${hlcMs}-${String(num + 10).padStart(4, '0')}-a11y-bulk`,
        },
      };
    });

    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-bulk-seeder',
      entries: [
        makeFeedSyncEntry({
          id: bulkFeedId,
          kind: 'publication',
          sourceType: 'rss',
          title: 'Bulk Guard Feed',
          url: 'https://bulk-guard.example.org/feed.xml',
          createdAt: snapIso,
          hlc: `${hlcMs}-0001-a11y-bulk`,
        }),
        ...bulkItems,
      ],
      collection_entries: bulkItems.map((entry, idx) => ({
        collection_id: bulkFeedId,
        entry_id: entry.id,
        added_at: entry.created_at,
        hlc: `${hlcMs}-${String(idx + 100).padStart(4, '0')}-a11y-bulk`,
      })),
    });

    const feedsRes = await fetch(`${baseUrl}/api/v1/feeds`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(feedsRes.status).toBe(200);
    const { feeds: syncedFeeds } = (await feedsRes.json()) as {
      feeds: Array<{ id: string; title: string }>;
    };
    const bulkFeed = syncedFeeds.find((f) => f.title === 'Bulk Guard Feed');
    expect(bulkFeed).toBeTruthy();

    await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(bulkFeed!.id)}`, '/');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Bulk Guard Dispatch #01' })
    ).toBeVisible();

    const overflowTrigger = page.locator('button[aria-label="More inbox actions"]');
    const overflowPanel = page.locator('#roche-inbox-actions-popover');

    // On desktop, also explicitly test 375px narrow viewport popover fit
    const origViewport = page.viewportSize();
    if (origViewport && origViewport.width > 880) {
      await page.setViewportSize({ width: 375, height: 812 });
      await overflowTrigger.click();
      await expect(overflowPanel).toBeVisible();
      const box375 = await overflowPanel.boundingBox();
      expect(box375).toBeTruthy();
      expect(box375!.x).toBeGreaterThanOrEqual(0);
      expect(box375!.x + box375!.width).toBeLessThanOrEqual(376);
      await assertNoHorizontalOverflow(page, '/?feed=... (overflow popover at 375px)');
      await page.keyboard.press('Escape');
      await expect(overflowPanel).toBeHidden();
      await page.setViewportSize(origViewport);
    }

    await overflowTrigger.click();
    await expect(overflowPanel).toBeVisible();
    const [dryBulkResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss all new in feed…' }).click(),
    ]);
    expect(dryBulkResp.status()).toBe(200);
    const dryBulkBody = (await dryBulkResp.json()) as BatchDismissApiResponse;
    expect(dryBulkBody.archived_count).toBe(52);
    expect(dryBulkBody.archived_ids).toHaveLength(52);

    const confirmDialog = page.locator('#roche-confirm-dialog');
    const typedInput = confirmDialog.locator('#roche-confirm-typed-input');
    const confirmBtn = confirmDialog.locator('button.btn-danger', { hasText: 'Dismiss 52 Items' });
    const cancelBtn = confirmDialog.locator('button', { hasText: 'Cancel' });

    await expect(confirmDialog).toBeVisible();
    await expect(typedInput).toBeFocused();
    await expect(typedInput).toHaveAttribute('inputmode', 'numeric');
    await expect(confirmDialog).toContainText('Type 52 to confirm');
    await expect(confirmBtn).toBeDisabled();

    // Hovering disabled .btn-danger must retain light --danger-on-fill text color (never dark --ink)
    const disabledColorBeforeHover = await confirmBtn.evaluate(
      (el) => getComputedStyle(el).color
    );
    await confirmBtn.hover({ force: true });
    const disabledColorOnHover = await confirmBtn.evaluate((el) => getComputedStyle(el).color);
    expect(disabledColorOnHover).toBe('rgb(251, 247, 237)');
    expect(disabledColorOnHover).toBe(disabledColorBeforeHover);

    await assertNoHorizontalOverflow(page, '/?feed=... (typed confirm guard light)');
    await assertAccessible(page, '/?feed=... (typed confirm guard light)');

    // Pressing Enter immediately or with incomplete text must NOT submit
    await typedInput.focus();
    await typedInput.press('Enter');
    await expect(confirmDialog).toBeVisible();
    await typedInput.fill('5');
    await expect(confirmBtn).toBeDisabled();
    await typedInput.press('Enter');
    await expect(confirmDialog).toBeVisible();

    // Cancel, switch to dark mode, and verify typed-confirmation modal accessibility & hover contrast in dark mode
    await cancelBtn.click();
    await expect(confirmDialog).not.toBeVisible();
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);

    await overflowTrigger.click();
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      overflowPanel.locator('button', { hasText: 'Dismiss all new in feed…' }).click(),
    ]);
    await expect(confirmDialog).toBeVisible();
    await expect(typedInput).toBeFocused();
    await expect(confirmBtn).toBeDisabled();
    await flushCssTransitions(page);
    await confirmBtn.hover({ force: true });
    await expect(confirmBtn).toHaveCSS('color', 'rgb(251, 247, 237)');
    await assertAccessible(page, '/?feed=... (typed confirm guard dark)');

    // Matching count (with surrounding whitespace) enables confirm and allows Enter to submit pinned IDs
    await typedInput.fill(' 52 ');
    await expect(confirmBtn).toBeEnabled();
    const [commitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/dismiss-batch')
      ),
      typedInput.press('Enter'),
    ]);
    expect(commitResp.status()).toBe(200);
    expect(commitResp.request().postDataJSON()).toMatchObject({
      item_ids: dryBulkBody.archived_ids,
      feed_id: bulkFeed!.id,
      all_unread: false,
      dry_run: false,
    });
    await expect(confirmDialog).not.toBeVisible();
    await expect(page.locator('#roche-toast-region')).toContainText('Dismissed 52 items');
    await expect(page.locator('.home-stream-list .inbox-row')).toHaveCount(0);
    // Focus falls back cleanly to the stream heading when the overflow menu unmounts
    await expect(page.locator('.home-stream-title-group h2')).toBeFocused();

    // Undo restores all 52 items cleanly
    const [undoResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/items/restore-batch')
      ),
      page.locator('#roche-toast-region .roche-toast-undo').last().click(),
    ]);
    expect(undoResp.status()).toBe(200);
    await expect(page.locator('#roche-toast-region')).toContainText('Restored 52 items');
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Bulk Guard Dispatch #01' })
    ).toBeVisible();

    // Restore light mode
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
  });
});
