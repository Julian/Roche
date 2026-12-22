import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  flushCssTransitions,
  gotoAndAssertOk,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import { pairSyncToken } from './fixtures/seed';

describeRocheA11y('Roche Web Accessibility — 3-Mode Views (List · Grid · Gallery)', (ctx) => {
  let podcastFeedId = '';
  let youtubeFeedId = '';

  test('Catalog Lists, Feeds Directory, and Inbox Video/Feed streams support List · Grid · Gallery with WCAG AA contrast & zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;

    // Seed deterministic podcast feeds (primary + disposable for delete focus test) + unread episode
    // and a YouTube channel + 2 video items via offline peer sync (zero external network requests).
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-view-seeder');
    const nowIso = new Date(Date.now() - 10 * 60_000).toISOString();
    const earlierIso = new Date(Date.now() - 2 * 86_400_000).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');

    const podId = 'a11y-view-podcast-feed';
    const podDisposableId = 'a11y-view-podcast-disposable';
    const podEpId = 'a11y-view-podcast-ep-1';
    const ytId = 'a11y-view-youtube-feed';
    const ytVid1Id = 'a11y-view-youtube-vid-1';
    const ytVid2Id = 'a11y-view-youtube-vid-2';

    const syncRes = await fetch(`${baseUrl}/api/v1/sync/peer`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        peer_id: 'a11y-view-seeder',
        since_seq: 0,
        entries: [
          {
            id: podId,
            kind: 'podcast',
            title: 'Design Radio',
            url: 'https://designradio.example/feed.xml',
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${hlcMs}-0001-a11y-view`,
            collection_spec: { role: 'feed' },
            feed_source: {
              feed_url: 'https://designradio.example/feed.xml',
              source_type: 'podcast',
              feed_title: 'Design Radio',
              poll_interval: 60,
              is_active: true,
              hlc: `${hlcMs}-0001-a11y-view`,
            },
          },
          {
            id: podDisposableId,
            kind: 'podcast',
            title: 'Disposable Show',
            url: 'https://disposable.example/feed.xml',
            created_at: earlierIso,
            updated_at: earlierIso,
            hlc: `${hlcMs}-0006-a11y-view`,
            collection_spec: { role: 'feed' },
            feed_source: {
              feed_url: 'https://disposable.example/feed.xml',
              source_type: 'podcast',
              feed_title: 'Disposable Show',
              poll_interval: 60,
              is_active: true,
              hlc: `${hlcMs}-0006-a11y-view`,
            },
          },
          {
            id: podEpId,
            kind: 'podcast_episode',
            title: 'Episode 12: Archival Grids',
            url: 'https://designradio.example/episodes/12',
            summary: 'A conversation on warm editorial grids and dense contact sheets.',
            published_at: nowIso,
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${hlcMs}-0002-a11y-view`,
            content: {
              content_type: 'audio',
              audio_url: 'https://designradio.example/audio/ep12.mp3',
              duration: 1860,
            },
            state: {
              inbox_state: 'unread',
              progress: 0.25,
              interaction_updated_at: nowIso,
              hlc: `${hlcMs}-0002-a11y-view`,
            },
          },
          {
            id: ytId,
            kind: 'channel',
            title: 'Systems Channel',
            url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCVIEWMODE000000000001',
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${hlcMs}-0003-a11y-view`,
            collection_spec: { role: 'feed' },
            feed_source: {
              feed_url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCVIEWMODE000000000001',
              source_type: 'youtube',
              feed_title: 'Systems Channel',
              poll_interval: 60,
              is_active: true,
              hlc: `${hlcMs}-0003-a11y-view`,
            },
          },
          {
            id: ytVid1Id,
            kind: 'video',
            title: 'Typography & Grid Proportions Explained',
            url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
            summary: 'Walkthrough of portrait, square, and landscape cover framing.',
            published_at: nowIso,
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${hlcMs}-0004-a11y-view`,
            content: {
              content_type: 'video',
              duration: 942,
            },
            state: {
              inbox_state: 'unread',
              progress: 0.45,
              interaction_updated_at: nowIso,
              hlc: `${hlcMs}-0004-a11y-view`,
            },
          },
          {
            id: ytVid2Id,
            kind: 'video',
            title: 'Designing High-Contrast Scrims',
            url: 'https://www.youtube.com/watch?v=jNQXAC9IVRw',
            summary: 'Ensuring WCAG AA contrast over dark gradients.',
            published_at: earlierIso,
            created_at: earlierIso,
            updated_at: earlierIso,
            hlc: `${hlcMs}-0005-a11y-view`,
            content: {
              content_type: 'video',
              duration: 515,
            },
            state: {
              inbox_state: 'unread',
              progress: 0.0,
              interaction_updated_at: earlierIso,
              hlc: `${hlcMs}-0005-a11y-view`,
            },
          },
        ],
        collection_entries: [
          {
            collection_id: podId,
            entry_id: podEpId,
            added_at: nowIso,
            hlc: `${hlcMs}-0010-a11y-view`,
          },
          {
            collection_id: ytId,
            entry_id: ytVid1Id,
            added_at: nowIso,
            hlc: `${hlcMs}-0011-a11y-view`,
          },
          {
            collection_id: ytId,
            entry_id: ytVid2Id,
            added_at: earlierIso,
            hlc: `${hlcMs}-0012-a11y-view`,
          },
        ],
      }),
    });
    expect(syncRes.status).toBe(200);

    const feedsRes = await fetch(`${baseUrl}/api/v1/feeds`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(feedsRes.status).toBe(200);
    const { feeds: allFeeds } = (await feedsRes.json()) as {
      feeds: Array<{ id: string; title: string }>;
    };
    podcastFeedId = allFeeds.find((f) => f.title === 'Design Radio')?.id ?? '';
    youtubeFeedId = allFeeds.find((f) => f.title === 'Systems Channel')?.id ?? '';
    expect(podcastFeedId).toBeTruthy();
    expect(youtubeFeedId).toBeTruthy();

    // -------------------------------------------------------------------------
    // 1. Catalog List: /lists/albums defaults to Gallery + switches to Grid & List
    //    + clickable artistLinks + ?view=<default> overriding localStorage
    // -------------------------------------------------------------------------
    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    const listSwitch = page.locator('[aria-label="List view mode"]');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'gallery');
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
    await expect(page.locator('[data-catalog-view="gallery"]')).toHaveCount(1);
    await expect(page.locator('.art-sleeve')).toContainText('Kind of Blue');
    await expect(page.locator('.art-sleeve')).toContainText('Miles Davis');
    await assertNoHorizontalOverflow(page, '/lists/albums (default gallery, light)');
    await assertAccessible(page, '/lists/albums (default gallery, light)');

    // Keyboard focus reveals gallery dark bottom scrim with AA contrast
    await page.locator('.catalog-gallery-cover-link').first().focus();
    await flushCssTransitions(page);
    await assertAccessible(page, '/lists/albums (gallery scrim focused, light)');

    // Switch to Grid -> verify clickable artist link (Miles Davis) + WCAG 2.2 AA target-size
    await listSwitch.locator('[data-view-option="grid"]').click();
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');
    expect(new URL(page.url()).searchParams.get('view')).toBe('grid');
    await expect(page.locator('[data-catalog-view="grid"]')).toHaveCount(1);
    await expect(page.locator('.catalog-title-link')).toContainText('Kind of Blue');
    await expect(page.locator('.catalog-meta-text a', { hasText: 'Miles Davis' })).toBeVisible();
    await assertNoHorizontalOverflow(page, '/lists/albums (grid, light)');
    await assertAccessible(page, '/lists/albums (grid, light)');

    // Switch to List -> persists in localStorage across reload
    await listSwitch.locator('[data-view-option="list"]').click();
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'list');
    expect(new URL(page.url()).searchParams.get('view')).toBe('list');
    await expect(page.locator('table.ranked')).toBeVisible();

    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'list',
    );

    // Explicit ?view=gallery (default) overriding localStorage 'list' MUST survive status filter clicks
    await gotoAndAssertOk(page, baseUrl, '/lists/albums?view=gallery', '/lists/albums');
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'gallery',
    );
    await page.locator('[aria-label="Filter by status"] a', { hasText: 'Started' }).last().click();
    await expect(page).toHaveURL(/[?&]view=gallery/);
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'gallery',
    );

    // Clicking Grid then returning to default Gallery clears localStorage override and removes ?view= from URL
    await page.locator('[aria-label="List view mode"] [data-view-option="grid"]').click();
    expect(new URL(page.url()).searchParams.get('view')).toBe('grid');
    await page.locator('[aria-label="List view mode"] [data-view-option="gallery"]').click();
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'gallery',
    );

    // -------------------------------------------------------------------------
    // 2. Ranked Catalog List: submit comparison on /rank/design-classics so
    //    /lists/design-classics is ranked (defaults to List due to 0% artwork),
    //    and groups by Tier in Grid & Gallery with semantic <h3> headings
    // -------------------------------------------------------------------------
    await gotoAndAssertOk(page, baseUrl, '/rank/design-classics', '/rank/design-classics');
    await expect(page.locator('.js-rank-card').first()).toBeVisible();
    const [submitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit'),
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(submitResp.status()).toBe(201);

    await gotoAndAssertOk(page, baseUrl, '/lists/design-classics', '/lists/design-classics');
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'list',
    );
    await expect(page.locator('table.ranked')).toBeVisible();

    await page.locator('[aria-label="List view mode"] [data-view-option="grid"]').click();
    await expect(page.locator('h3.tier-divider-head').first()).toBeVisible();
    await expect(page.locator('[data-catalog-view="grid"]')).toHaveCount(1);
    await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked grid, light)');
    await assertAccessible(page, '/lists/design-classics (ranked grid, light)');

    // Dark mode check for ranked Grid & Gallery
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked grid, dark)');
    await assertAccessible(page, '/lists/design-classics (ranked grid, dark)');

    await page.locator('[aria-label="List view mode"] [data-view-option="gallery"]').click();
    await expect(page.locator('h3.tier-divider-head').first()).toBeVisible();
    await expect(page.locator('[data-catalog-view="gallery"]')).toHaveCount(1);
    await page.locator('.catalog-gallery-cover-link').first().focus();
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked gallery, dark)');
    await assertAccessible(page, '/lists/design-classics (ranked gallery, dark)');

    // Restore default List & light mode
    await page.locator('[aria-label="List view mode"] [data-view-option="list"]').click();
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);

    // Subscribed podcasts catalog list (/lists/podcasts?status=all) defaults to Gallery and gates
    // hidden .catalog-gallery-actions with pointer-events: none until focused
    await gotoAndAssertOk(page, baseUrl, '/lists/podcasts?status=all', '/lists/podcasts');
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'gallery',
    );
    const catalogActions = page.locator('.catalog-gallery-actions').first();
    await expect(catalogActions).toHaveCSS('pointer-events', 'none');
    await page.locator('.catalog-gallery-cover-link').first().focus();
    await expect(catalogActions).toHaveCSS('pointer-events', 'auto');
    await assertAccessible(page, '/lists/podcasts (default gallery, focused)');

    // -------------------------------------------------------------------------
    // 3. Feeds Directory: All -> List, YouTube -> Grid, Podcast -> Gallery + Edit Modal
    //    + Pause preserving draft, Cancel resetting draft, Delete restoring focus cleanly
    // -------------------------------------------------------------------------
    await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
    const feedsSwitch = page.locator('[aria-label="Feeds view mode"]');
    await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(page.locator('ul.feeds-list')).toBeVisible();
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();

    // Manually select Gallery on All feeds -> verifies asset-aware emblem+title plate for RSS
    await feedsSwitch.locator('[data-view-option="gallery"]').click();
    await expect(page.locator('[data-feeds-view="gallery"]')).toBeVisible();
    await expect(page.locator('.feed-emblem-plate.is-gallery-plate').first()).toBeVisible();
    await assertNoHorizontalOverflow(page, '/feeds (all gallery emblem plates, light)');
    await assertAccessible(page, '/feeds (all gallery emblem plates, light)');
    await feedsSwitch.locator('[data-view-option="list"]').click();

    // YouTube kindFilter defaults to Grid
    await page.locator('#roche-feeds-kind').selectOption('youtube');
    await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'grid');
    expect(new URL(page.url()).searchParams.get('kind')).toBe('youtube');
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
    await expect(page.locator('[data-feeds-view="grid"]')).toBeVisible();
    await expect(page.locator('.feed-tile-title', { hasText: 'Systems Channel' })).toBeVisible();
    await assertNoHorizontalOverflow(page, '/feeds?kind=youtube (default grid, light)');
    await assertAccessible(page, '/feeds?kind=youtube (default grid, light)');

    // Podcast kindFilter defaults to Gallery with unread pill + shared Edit Modal
    await page.locator('#roche-feeds-kind').selectOption('podcast');
    await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'gallery');
    expect(new URL(page.url()).searchParams.get('kind')).toBe('podcast');
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
    await expect(page.locator('[data-feeds-view="gallery"]')).toBeVisible();
    await expect(page.locator('.feed-gallery-unread').first()).toHaveText('1');
    await assertNoHorizontalOverflow(page, '/feeds?kind=podcast (default gallery, light)');
    await assertAccessible(page, '/feeds?kind=podcast (default gallery, light)');

    // Open Edit modal on Design Radio -> verify hidden ⋯ button uses pointer-events: none until focused,
    // Pause preserves unsaved draft & Cancel resets it
    const editTrigger = page.locator('button[aria-label="Edit Design Radio"]');
    await expect(editTrigger).toHaveCSS('pointer-events', 'none');
    await editTrigger.focus();
    await expect(editTrigger).toHaveCSS('pointer-events', 'auto');
    await editTrigger.click();
    const editDialog = page.locator('#roche-feed-edit-dialog');
    await expect(editDialog).toBeVisible();
    await expect(editDialog.locator('button', { hasText: 'Save Changes' })).toBeVisible();
    await expect(editDialog.locator('.podcast-settings-group')).toBeVisible();
    await assertNoHorizontalOverflow(page, '/feeds (edit modal, light)');
    await assertAccessible(page, '/feeds (edit modal, light)');

    const modalTitleInput = editDialog.locator('input[id$="-title"]');
    await modalTitleInput.fill('Unsaved Draft Title');
    await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/archive')),
      editDialog.locator('button', { hasText: 'Pause' }).click(),
    ]);
    await expect(editDialog.locator('button', { hasText: 'Resume' })).toBeVisible();
    await expect(modalTitleInput).toHaveValue('Unsaved Draft Title');

    // Close modal without saving -> verify Paused badge renders cleanly & draft resets on reopen
    await editDialog.locator('.js-modal-close').click();
    await expect(editDialog).not.toBeVisible();
    await expect(editTrigger).toBeFocused();
    await expect(page.locator('.feed-gallery-paused').first()).toBeVisible();
    await assertAccessible(page, '/feeds?kind=podcast (paused badge in gallery, light)');

    await editTrigger.focus();
    await editTrigger.click();
    await expect(editDialog).toBeVisible();
    await expect(editDialog.locator('input[id$="-title"]')).toHaveValue('Design Radio');
    await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/unarchive')),
      editDialog.locator('button', { hasText: 'Resume' }).click(),
    ]);
    await editDialog.locator('.js-modal-close').click();
    await expect(editDialog).not.toBeVisible();

    // Delete Disposable Show from Edit Modal -> focus must move cleanly to Feeds heading (not body)
    const disposableEdit = page.locator('button[aria-label="Edit Disposable Show"]');
    await disposableEdit.focus();
    await disposableEdit.click();
    await expect(editDialog).toBeVisible();
    await editDialog.locator('button[aria-label="Delete Disposable Show"]').click();
    const confirmModal = page.locator('#roche-confirm-dialog');
    await expect(confirmModal).toBeVisible();
    await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'DELETE' && r.url().includes('/api/v1/feeds/')),
      confirmModal.locator('button', { hasText: 'Delete Feed' }).click(),
    ]);
    await expect(editDialog).not.toBeVisible();
    await expect(page.locator('button[aria-label="Edit Disposable Show"]')).toHaveCount(0);
    const activeTagAfterDelete = await page.evaluate(() => document.activeElement?.tagName ?? '');
    expect(activeTagAfterDelete).toBe('H2');

    // Dark mode check on Feeds Podcast Gallery + Edit Modal
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/feeds?kind=podcast (gallery, dark)');
    await assertAccessible(page, '/feeds?kind=podcast (gallery, dark)');

    await editTrigger.focus();
    await editTrigger.click();
    await expect(editDialog).toBeVisible();
    await assertNoHorizontalOverflow(page, '/feeds (edit modal, dark)');
    await assertAccessible(page, '/feeds (edit modal, dark)');
    await editDialog.locator('.js-modal-close').click();
    await expect(editDialog).not.toBeVisible();

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);

    // -------------------------------------------------------------------------
    // 4. Inbox & Single Feed Streams: Mixed Inbox has no switcher;
    //    Video filter & YouTube feed default to continuous 16:9 Grid (no day headings!)
    //    + keyboard j/k navigation + 375px narrow viewport overflow check
    // -------------------------------------------------------------------------
    await gotoAndAssertOk(page, baseUrl, '/', '/');
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveCount(0);

    // Video filter -> continuous 16:9 Grid with duration badge + progress hairline
    await gotoAndAssertOk(page, baseUrl, '/?kind=video', '/');
    const streamSwitch = page.locator('[aria-label="Stream view mode"]');
    await expect(streamSwitch).toHaveAttribute('data-view-mode', 'grid');
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
    await expect(page.locator('[data-stream-view="grid"]')).toBeVisible();
    await expect(page.locator('.day-heading')).toHaveCount(0);
    await expect(page.locator('.stream-duration-pill').first()).toHaveText('15:42');
    await expect(page.locator('.art-progress-track').first()).toBeVisible();
    await assertNoHorizontalOverflow(page, '/?kind=video (default grid, light)');
    await assertAccessible(page, '/?kind=video (default grid, light)');

    // Keyboard j/k/Escape navigation works cleanly in StreamVisualGrid (Grid & Gallery)
    await page.keyboard.press('j');
    await expect(page.locator('.stream-tile').nth(0)).toHaveClass(/is-selected/);
    await page.keyboard.press('j');
    await expect(page.locator('.stream-tile').nth(1)).toHaveClass(/is-selected/);
    await page.keyboard.press('k');
    await expect(page.locator('.stream-tile').nth(0)).toHaveClass(/is-selected/);
    await page.keyboard.press('Escape');
    await expect(page.locator('.stream-tile.is-selected')).toHaveCount(0);

    // Switch Video filter to Gallery & verify hidden actions use pointer-events: none until selected/focused
    await streamSwitch.locator('[data-view-option="gallery"]').click();
    await expect(page.locator('[data-stream-view="gallery"]')).toBeVisible();
    expect(new URL(page.url()).searchParams.get('view')).toBe('gallery');
    const firstStreamActions = page.locator('.stream-gallery-actions').first();
    await expect(firstStreamActions).toHaveCSS('pointer-events', 'none');
    await page.keyboard.press('j');
    await expect(page.locator('.stream-tile.is-gallery.is-selected')).toHaveCount(1);
    await expect(firstStreamActions).toHaveCSS('pointer-events', 'auto');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/?kind=video (gallery, light)');
    await assertAccessible(page, '/?kind=video (gallery, light)');
    await page.keyboard.press('Escape');
    await expect(firstStreamActions).toHaveCSS('pointer-events', 'none');

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/?kind=video (gallery, dark)');
    await assertAccessible(page, '/?kind=video (gallery, dark)');
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);

    // Restore default Grid on video filter
    await streamSwitch.locator('[data-view-option="grid"]').click();
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();

    // Single YouTube feed defaults directly to Grid (no List flash)
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/?feed=${encodeURIComponent(youtubeFeedId)}`,
      '/',
    );
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveAttribute(
      'data-view-mode',
      'grid',
    );
    await expect(page.locator('[data-stream-view="grid"]')).toBeVisible();
    await expect(page.locator('.day-heading')).toHaveCount(0);

    // Single Podcast feed defaults to List and switches cleanly to Grid (1:1) with Play & Want queue
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/?feed=${encodeURIComponent(podcastFeedId)}`,
      '/',
    );
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveAttribute(
      'data-view-mode',
      'list',
    );
    await page.locator('[aria-label="Stream view mode"] [data-view-option="grid"]').click();
    await expect(page.locator('[data-stream-view="grid"]')).toBeVisible();
    await expect(
      page.locator('button[aria-label="Play Episode 12: Archival Grids"]'),
    ).toBeVisible();
    await expect(
      page.locator('button[aria-label="Add Episode 12: Archival Grids to Want queue"]'),
    ).toBeVisible();
    await assertNoHorizontalOverflow(page, '/?feed=<podcast> (grid, light)');
    await assertAccessible(page, '/?feed=<podcast> (grid, light)');

    // Explicit 375px narrow-phone check on desktop project to guarantee 1-col square grid has 0 overflow
    const origViewport = page.viewportSize();
    if (origViewport && origViewport.width >= 1000) {
      try {
        await page.setViewportSize({ width: 375, height: 667 });
        await assertNoHorizontalOverflow(page, '/?feed=<podcast> (grid, 375px)');
        await assertAccessible(page, '/?feed=<podcast> (grid, 375px)');
      } finally {
        await page.setViewportSize(origViewport);
      }
    }
  });
});
