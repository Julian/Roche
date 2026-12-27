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

describeRocheA11y('Roche Web Accessibility — Inbox Feed Read-Fraction Affinity Hints', (ctx) => {
  test('hints high and warm feeds in mixed Inbox List, Grid, and Gallery views (light & dark) and suppresses hints in single-feed, dismissed, finished, or selected states', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;

    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-affinity-seeder');
    const nowMs = Date.now();
    const hlcMs = String(nowMs).padStart(15, '0');
    const nowIso = new Date(nowMs - 5 * 60_000).toISOString();

    const favFeedId = 'a11y-affinity-fav-feed';
    const warmFeedId = 'a11y-affinity-warm-feed';
    const lowFeedId = 'a11y-affinity-low-feed';
    const favUnreadId = 'a11y-affinity-fav-new';
    const warmUnreadId = 'a11y-affinity-warm-new';
    const lowUnreadId = 'a11y-affinity-low-new';

    const entries: unknown[] = [
      makeFeedSyncEntry({
        id: favFeedId,
        kind: 'publication',
        sourceType: 'rss',
        title: 'Must-Read Quarterly',
        url: 'https://mustread.example/rss.xml',
        createdAt: nowIso,
        hlc: `${hlcMs}-0001-a11y-aff`,
      }),
      makeFeedSyncEntry({
        id: warmFeedId,
        kind: 'publication',
        sourceType: 'rss',
        title: 'Warm Weekly Notes',
        url: 'https://warmnotes.example/rss.xml',
        createdAt: nowIso,
        hlc: `${hlcMs}-0002-a11y-aff`,
      }),
      makeFeedSyncEntry({
        id: lowFeedId,
        kind: 'publication',
        sourceType: 'rss',
        title: 'Skimmed Firehose',
        url: 'https://firehose.example/rss.xml',
        createdAt: nowIso,
        hlc: `${hlcMs}-0003-a11y-aff`,
      }),
      makeArticleSyncEntry({
        id: favUnreadId,
        title: 'Fresh Must-Read Essay',
        url: 'https://mustread.example/essays/fresh',
        summary: 'A newly published essay from a feed where every prior article was read.',
        contentHtml: '<p>A newly published essay.</p>',
        publishedAt: nowIso,
        createdAt: nowIso,
        hlc: `${hlcMs}-0004-a11y-aff`,
        inboxState: 'unread',
      }),
      makeArticleSyncEntry({
        id: warmUnreadId,
        title: 'Warm Weekly Dispatch',
        url: 'https://warmnotes.example/posts/fresh',
        summary: 'A post from a feed read most of the time.',
        contentHtml: '<p>Warm dispatch.</p>',
        publishedAt: new Date(nowMs - 6 * 60_000).toISOString(),
        createdAt: new Date(nowMs - 6 * 60_000).toISOString(),
        hlc: `${hlcMs}-0005-a11y-aff`,
        inboxState: 'unread',
      }),
      makeArticleSyncEntry({
        id: lowUnreadId,
        title: 'Unopened Firehose Post',
        url: 'https://firehose.example/posts/fresh',
        summary: 'A post from a feed with zero consumed history.',
        contentHtml: '<p>An unopened post.</p>',
        publishedAt: new Date(nowMs - 7 * 60_000).toISOString(),
        createdAt: new Date(nowMs - 7 * 60_000).toISOString(),
        hlc: `${hlcMs}-0006-a11y-aff`,
        inboxState: 'unread',
      }),
    ];

    const collectionEntries: unknown[] = [
      {
        collection_id: favFeedId,
        entry_id: favUnreadId,
        added_at: nowIso,
        hlc: `${hlcMs}-0010-a11y-aff`,
      },
      {
        collection_id: warmFeedId,
        entry_id: warmUnreadId,
        added_at: nowIso,
        hlc: `${hlcMs}-0011-a11y-aff`,
      },
      {
        collection_id: lowFeedId,
        entry_id: lowUnreadId,
        added_at: nowIso,
        hlc: `${hlcMs}-0012-a11y-aff`,
      },
    ];

    const consumptionLog: unknown[] = [];

    // Seed 10 consumed articles for Must-Read Quarterly (10 of 11 -> 91%, score 10/13 = 0.769 -> 'high')
    for (let i = 1; i <= 10; i += 1) {
      const id = `a11y-affinity-fav-old-${i}`;
      const ts = new Date(nowMs - (i + 1) * 86_400_000).toISOString();
      const seq = String(100 + i).padStart(4, '0');
      entries.push(
        makeArticleSyncEntry({
          id,
          title: `Must-Read Archive ${i}`,
          url: `https://mustread.example/essays/archive-${i}`,
          summary: 'Previously consumed essay.',
          contentHtml: `<p>Archive ${i}.</p>`,
          publishedAt: ts,
          createdAt: ts,
          hlc: `${hlcMs}-${seq}-a11y-aff`,
          inboxState: 'dismissed',
          progress: 1.0,
        }),
      );
      collectionEntries.push({
        collection_id: favFeedId,
        entry_id: id,
        added_at: ts,
        hlc: `${hlcMs}-${seq}-a11y-aff`,
      });
      consumptionLog.push({
        id: `a11y-affinity-log-${i}`,
        entry_id: id,
        ts,
        status: 'consumed',
        created_at: ts,
        hlc: `${hlcMs}-${seq}-a11y-aff`,
      });
    }

    // Seed 8 consumed + 2 dismissed articles for Warm Weekly Notes (8 of 11 -> 73%, score 8/13 = 0.615 -> 'warm')
    for (let i = 1; i <= 10; i += 1) {
      const id = `a11y-affinity-warm-old-${i}`;
      const ts = new Date(nowMs - (i + 2) * 86_400_000).toISOString();
      const seq = String(200 + i).padStart(4, '0');
      const consumed = i <= 8;
      entries.push(
        makeArticleSyncEntry({
          id,
          title: consumed ? `Warm Archive Consumed ${i}` : `Warm Archive Dismissed ${i}`,
          url: `https://warmnotes.example/posts/archive-${i}`,
          summary: consumed ? 'Previously consumed note.' : 'Previously dismissed note.',
          contentHtml: `<p>Warm archive ${i}.</p>`,
          publishedAt: ts,
          createdAt: ts,
          hlc: `${hlcMs}-${seq}-a11y-aff`,
          inboxState: 'dismissed',
          progress: consumed ? 1.0 : 0.0,
        }),
      );
      collectionEntries.push({
        collection_id: warmFeedId,
        entry_id: id,
        added_at: ts,
        hlc: `${hlcMs}-${seq}-a11y-aff`,
      });
      if (consumed) {
        consumptionLog.push({
          id: `a11y-affinity-warm-log-${i}`,
          entry_id: id,
          ts,
          status: 'consumed',
          created_at: ts,
          hlc: `${hlcMs}-${seq}-a11y-aff`,
        });
      }
    }

    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-affinity-seeder',
      entries,
      collection_entries: collectionEntries,
      consumption_log: consumptionLog,
    });

    // 1. Mixed Inbox List mode (light & dark)
    await gotoAndAssertOk(page, baseUrl, '/?view=list', '/');
    const favRow = page.locator('li.inbox-row', { hasText: 'Fresh Must-Read Essay' });
    const warmRow = page.locator('li.inbox-row', { hasText: 'Warm Weekly Dispatch' });
    const lowRow = page.locator('li.inbox-row', { hasText: 'Unopened Firehose Post' });
    await expect(favRow).toBeVisible();
    await expect(warmRow).toBeVisible();
    await expect(lowRow).toBeVisible();

    await expect(favRow).toHaveAttribute('data-feed-affinity', 'high');
    await expect(favRow.locator('.feed-byline-link')).toHaveClass(/is-affinity-high/);
    await expect(favRow.locator('.feed-byline-link')).toHaveAttribute(
      'title',
      '10 of 11 consumed (91%)',
    );
    await expect(warmRow).toHaveAttribute('data-feed-affinity', 'warm');
    await expect(warmRow.locator('.feed-byline-link')).toHaveClass(/is-affinity-warm/);
    await expect(warmRow.locator('.feed-byline-link')).toHaveAttribute(
      'title',
      '8 of 11 consumed (73%)',
    );
    await expect(lowRow).not.toHaveAttribute('data-feed-affinity', /.+/);

    const favFeedHref = await favRow.locator('.feed-byline-link').getAttribute('href');
    expect(favFeedHref).toMatch(/^\/\?feed=/);

    await assertNoHorizontalOverflow(page, '/ (feed affinity list light)');
    await assertAccessible(page, '/ (feed affinity list light)');

    // Keyboard selection ('j') overrides the affinity wash cleanly
    await page.keyboard.press('j');
    await expect(favRow).toHaveClass(/is-selected/);
    await expect(favRow).toHaveCSS('background-image', 'none');

    await withDarkTheme(page, async () => {
      await flushCssTransitions(page);
      await assertAccessible(page, '/ (feed affinity list dark)');
    });

    // 2. Mixed Inbox Grid mode (labels on) — light & dark
    await gotoAndAssertOk(page, baseUrl, '/?view=grid&labels=1', '/');
    const favGridTile = page.locator('li.stream-tile.is-grid', {
      hasText: 'Fresh Must-Read Essay',
    });
    const warmGridTile = page.locator('li.stream-tile.is-grid', {
      hasText: 'Warm Weekly Dispatch',
    });
    const lowGridTile = page.locator('li.stream-tile.is-grid', {
      hasText: 'Unopened Firehose Post',
    });
    await expect(favGridTile).toBeVisible();
    await expect(warmGridTile).toBeVisible();
    await expect(lowGridTile).toBeVisible();
    await expect(favGridTile).toHaveAttribute('data-feed-affinity', 'high');
    await expect(favGridTile.locator('.stream-feed-link')).toHaveClass(/is-affinity-high/);
    await expect(favGridTile.locator('.stream-feed-link')).toHaveAttribute(
      'title',
      '10 of 11 consumed (91%)',
    );
    await expect(warmGridTile).toHaveAttribute('data-feed-affinity', 'warm');
    await expect(warmGridTile.locator('.stream-feed-link')).toHaveClass(/is-affinity-warm/);
    await expect(lowGridTile).not.toHaveAttribute('data-feed-affinity', /.+/);
    await assertNoHorizontalOverflow(page, '/ (feed affinity grid light)');
    await assertAccessible(page, '/ (feed affinity grid light)');

    await withDarkTheme(page, async () => {
      await flushCssTransitions(page);
      await assertAccessible(page, '/ (feed affinity grid dark)');
    });

    // 3. Mixed Inbox Gallery mode (labels off) — light & dark
    await gotoAndAssertOk(page, baseUrl, '/?view=grid&labels=0', '/');
    const favGalleryTile = page.locator('li.stream-tile.is-gallery', {
      hasText: 'Fresh Must-Read Essay',
    });
    const warmGalleryTile = page.locator('li.stream-tile.is-gallery', {
      hasText: 'Warm Weekly Dispatch',
    });
    const lowGalleryTile = page.locator('li.stream-tile.is-gallery', {
      hasText: 'Unopened Firehose Post',
    });
    await expect(favGalleryTile).toBeVisible();
    await expect(warmGalleryTile).toBeVisible();
    await expect(lowGalleryTile).toBeVisible();
    await expect(favGalleryTile).toHaveAttribute('data-feed-affinity', 'high');
    await expect(favGalleryTile.locator('.stream-affinity-pip')).toHaveCount(1);
    await expect(favGalleryTile.locator('.art-sleeve')).toHaveClass(/has-top-end-dot/);
    await expect(warmGalleryTile).toHaveAttribute('data-feed-affinity', 'warm');
    await expect(warmGalleryTile.locator('.stream-affinity-pip')).toHaveCount(0);
    await expect(warmGalleryTile.locator('.visual-scrim-sub')).toHaveClass(/is-affinity-warm/);
    await expect(lowGalleryTile.locator('.stream-affinity-pip')).toHaveCount(0);
    await assertNoHorizontalOverflow(page, '/ (feed affinity gallery light)');
    await assertAccessible(page, '/ (feed affinity gallery light)');

    await withDarkTheme(page, async () => {
      await flushCssTransitions(page);
      await assertNoHorizontalOverflow(page, '/ (feed affinity gallery dark)');
      await assertAccessible(page, '/ (feed affinity gallery dark)');
    });

    // 4. Single-feed view suppresses row affinity hints across List, Grid, and Gallery
    await gotoAndAssertOk(page, baseUrl, `${favFeedHref}&view=list`, '/');
    const singleFeedRow = page.locator('li.inbox-row', { hasText: 'Fresh Must-Read Essay' });
    await expect(singleFeedRow).toBeVisible();
    await expect(singleFeedRow).not.toHaveAttribute('data-feed-affinity', /.+/);

    await gotoAndAssertOk(page, baseUrl, `${favFeedHref}&view=grid&labels=1`, '/');
    const singleFeedGrid = page.locator('li.stream-tile.is-grid', {
      hasText: 'Fresh Must-Read Essay',
    });
    await expect(singleFeedGrid).toBeVisible();
    await expect(singleFeedGrid).not.toHaveAttribute('data-feed-affinity', /.+/);

    await gotoAndAssertOk(page, baseUrl, `${favFeedHref}&view=grid&labels=0`, '/');
    const singleFeedGallery = page.locator('li.stream-tile.is-gallery', {
      hasText: 'Fresh Must-Read Essay',
    });
    await expect(singleFeedGallery).toBeVisible();
    await expect(singleFeedGallery).not.toHaveAttribute('data-feed-affinity', /.+/);
    await expect(singleFeedGallery.locator('.stream-affinity-pip')).toHaveCount(0);

    // 5. Status=all hints unread rows while suppressing finished & dismissed rows in the same list
    await gotoAndAssertOk(page, baseUrl, '/?status=all&view=list', '/');
    await expect(page.locator('li.inbox-row', { hasText: 'Fresh Must-Read Essay' })).toHaveAttribute(
      'data-feed-affinity',
      'high',
    );
    const finishedInAll = page.locator('li.inbox-row', { hasText: 'Must-Read Archive 10' });
    await expect(finishedInAll).toBeVisible();
    await expect(finishedInAll).not.toHaveAttribute('data-feed-affinity', /.+/);
    const dismissedInAll = page.locator('li.inbox-row', { hasText: 'Warm Archive Dismissed 9' });
    await expect(dismissedInAll).toBeVisible();
    await expect(dismissedInAll).not.toHaveAttribute('data-feed-affinity', /.+/);

    // 6. Finished & Dismissed tabs suppress row affinity hints
    await gotoAndAssertOk(page, baseUrl, '/?status=finished&view=list', '/');
    const finishedRow = page.locator('li.inbox-row', { hasText: 'Must-Read Archive 10' });
    await expect(finishedRow).toBeVisible();
    await expect(finishedRow).not.toHaveAttribute('data-feed-affinity', /.+/);

    await gotoAndAssertOk(page, baseUrl, '/?status=dismissed&view=list', '/');
    const dismissedRow = page.locator('li.inbox-row', { hasText: 'Warm Archive Dismissed 9' });
    await expect(dismissedRow).toBeVisible();
    await expect(dismissedRow).not.toHaveAttribute('data-feed-affinity', /.+/);
  });
});
