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
              progress: 0.0,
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

  test('Artist Discography bookplate tiles, v shortcut, ShortcutsModal, and GalleryDensitySwitch pass WCAG AA & persist', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;
    const vpWidth = page.viewportSize()?.width ?? 1280;

    // 1. v keyboard shortcut on /lists/albums (gallery -> list -> grid -> gallery), ignored in search
    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    const listSwitch = page.locator('[aria-label="List view mode"]');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'gallery');

    await page.keyboard.press('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'list');
    await page.keyboard.press('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');
    await page.keyboard.press('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'gallery');

    const searchInput = page.locator('#roche-list-search');
    await searchInput.focus();
    await page.keyboard.type('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await searchInput.fill('');
    await searchInput.blur();

    // 2. ShortcutsModal documents <kbd>v</kbd>, ignores v while open, and passes axe
    await page.keyboard.press('?');
    const shortcutsDialog = page.locator('#roche-shortcuts-dialog');
    await expect(shortcutsDialog).toBeVisible();
    await expect(shortcutsDialog).toContainText('Cycle List / Grid / Gallery view (visual views)');
    await page.keyboard.press('v');
    await assertNoHorizontalOverflow(page, 'ShortcutsModal (light)');
    await assertAccessible(page, 'ShortcutsModal (light)');
    await shortcutsDialog.locator('.js-modal-close').click();
    await expect(shortcutsDialog).not.toBeVisible();
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'gallery');

    // 3. GalleryDensitySwitch: visible on desktop Gallery only, changes tile width, persists across reload & SPA routes
    const densitySwitch = page.locator('[aria-label="Gallery cover size"]');
    const catalogGallery = page.locator('[data-catalog-view="gallery"]');
    if (vpWidth > 600) {
      await expect(densitySwitch).toBeVisible();
      await expect(catalogGallery).toHaveAttribute('data-gallery-density', 'standard');
      const firstTile = page.locator('.catalog-tile.is-gallery').first();
      const standardWidth = (await firstTile.boundingBox())?.width ?? 0;

      await densitySwitch.locator('[data-density-option="compact"]').click();
      await expect(catalogGallery).toHaveAttribute('data-gallery-density', 'compact');
      await expect(densitySwitch.locator('[data-density-option="compact"]')).toHaveAttribute(
        'aria-pressed',
        'true',
      );
      const compactWidth = (await firstTile.boundingBox())?.width ?? 0;
      expect(compactWidth).toBeGreaterThan(0);
      expect(compactWidth).toBeLessThan(standardWidth);
      await assertAccessible(page, '/lists/albums (gallery compact density)');

      await densitySwitch.locator('[data-density-option="large"]').click();
      await expect(catalogGallery).toHaveAttribute('data-gallery-density', 'large');
      const largeWidth = (await firstTile.boundingBox())?.width ?? 0;
      expect(largeWidth).toBeGreaterThan(standardWidth);

      // Persists across page reload
      await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
      await expect(page.locator('[data-catalog-view="gallery"]')).toHaveAttribute(
        'data-gallery-density',
        'large',
      );

      // Syncs reactively across SPA route transitions without reload
      await page.locator('#roche-nav a[href="/diary"]').click();
      await expect(page).toHaveURL(/\/diary/);
      await page.locator('[aria-label="Diary view mode"] [data-view-option="gallery"]').click();
      await expect(page.locator('[data-diary-view="gallery"]')).toHaveAttribute(
        'data-gallery-density',
        'large',
      );

      // Reset density to standard & diary back to list
      await page.locator('[aria-label="Gallery cover size"] [data-density-option="standard"]').click();
      await expect(page.locator('[data-diary-view="gallery"]')).toHaveAttribute(
        'data-gallery-density',
        'standard',
      );
      await page.locator('[aria-label="Diary view mode"] [data-view-option="list"]').click();
    } else {
      await expect(densitySwitch).not.toBeVisible();
    }

    // 3b. v shortcut is disabled on mixed Home Inbox (/) where switcher is hidden
    await gotoAndAssertOk(page, baseUrl, '/', '/');
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveCount(0);
    await page.keyboard.press('v');
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveCount(0);

    // 4. Unified frameless editorial bookplate discography on Artist entry detail page
    await gotoAndAssertOk(page, baseUrl, '/lists/albums?view=grid', '/lists/albums');
    const artistLink = page.locator('.catalog-meta-text a', { hasText: 'Miles Davis' }).first();
    await expect(artistLink).toBeVisible();
    await artistLink.click();
    await expect(page).toHaveURL(/\/entries\//);
    await expect(page.locator('#heading-discography')).toBeVisible();
    await expect(page.locator('.disco-tile .art-frame').first()).toBeVisible();
    await expect(page.locator('.disco-card')).toHaveCount(0);
    const kindOfBlueLink = page.locator('.disco-tile a[data-disco-entry-id]').first();
    await expect(kindOfBlueLink).toContainText('Kind of Blue');
    await assertNoHorizontalOverflow(page, 'Artist Entry discography (light)');
    await assertAccessible(page, 'Artist Entry discography (light)');

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, 'Artist Entry discography (dark)');
    await assertAccessible(page, 'Artist Entry discography (dark)');
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);

    // 5. /lists/starred kind-scoped defaults: ?kind=album (Gallery 1:1), ?kind=podcast (image-only Gallery),
    //    ?kind=artist (circular Grid), without leaking overrides back to /lists/starred
    const starBtnArtist = page.locator('.entry-actions button', { hasText: /\bStar(red)?\b/ });
    await expect(starBtnArtist).toBeVisible();
    if ((await starBtnArtist.getAttribute('aria-pressed')) !== 'true') {
      await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/starred/')),
        starBtnArtist.click(),
      ]);
    }

    await kindOfBlueLink.click();
    await expect(page).toHaveURL(/\/entries\//);
    const starBtnAlbum = page.locator('.entry-actions button', { hasText: /\bStar(red)?\b/ });
    await expect(starBtnAlbum).toBeVisible();
    if ((await starBtnAlbum.getAttribute('aria-pressed')) !== 'true') {
      await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/starred/')),
        starBtnAlbum.click(),
      ]);
    }

    const { serverBin, dataDir } = ctx.server;
    const starToken = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-starred-parity');
    const podEntryRes = await fetch(`${baseUrl}/api/v1/catalog/entries`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${starToken}`,
      },
      body: JSON.stringify({
        kind: 'podcast',
        title: 'Starred Design Show',
      }),
    });
    expect([200, 201]).toContain(podEntryRes.status);
    const createdStarPodcast = (await podEntryRes.json()) as { id: string };
    const starPodRes = await fetch(`${baseUrl}/api/v1/catalog/lists/starred/entries`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${starToken}`,
      },
      body: JSON.stringify({ entry_id: createdStarPodcast.id }),
    });
    expect([200, 201, 204]).toContain(starPodRes.status);

    await gotoAndAssertOk(page, baseUrl, '/lists/design-classics?view=list', '/lists/design-classics');
    await page.locator('table.ranked a', { hasText: 'The Design of Everyday Things' }).first().click();
    await expect(page).toHaveURL(/\/entries\//);
    const starBtnBook = page.locator('.entry-actions button', { hasText: /\bStar(red)?\b/ });
    await expect(starBtnBook).toBeVisible();
    if ((await starBtnBook.getAttribute('aria-pressed')) !== 'true') {
      await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/starred/')),
        starBtnBook.click(),
      ]);
    }

    await gotoAndAssertOk(page, baseUrl, '/lists/starred', '/lists/starred');
    const starredSwitch = page.locator('[aria-label="List view mode"]');
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'list');
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Album/ }).click();
    await expect(page).toHaveURL(/kind=album/);
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await expect(
      page
        .locator(
          '[data-catalog-view="gallery"].visual-grid-list, [data-catalog-view="gallery"] .visual-grid-list',
        )
        .first(),
    ).toHaveClass(/is-aspect-square/);
    await flushCssTransitions(page);
    await assertAccessible(page, '/lists/starred?kind=album (default gallery)');

    // Override /lists/starred?kind=album to grid and verify it does NOT leak to /lists/starred
    await starredSwitch.locator('[data-view-option="grid"]').click();
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');

    // /lists/starred?kind=podcast -> image-only Gallery default (zero .catalog-caption underneath)
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Podcast Show/ }).click();
    await expect(page).toHaveURL(/kind=podcast/);
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await expect(page.locator('[data-catalog-view="gallery"]')).toHaveCount(1);
    await expect(page.locator('.catalog-caption')).toHaveCount(0);
    await flushCssTransitions(page);
    await assertAccessible(page, '/lists/starred?kind=podcast (image-only gallery)');

    // /lists/starred?kind=artist -> Grid default with circular artist portrait frame
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Artist/ }).click();
    await expect(page).toHaveURL(/kind=artist/);
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(
      page.locator('.catalog-tile.is-circular-artist .art-frame.is-circular').first(),
    ).toBeVisible();
    await flushCssTransitions(page);
    await assertAccessible(page, '/lists/starred?kind=artist (circular grid)');

    await page.locator('[aria-label="Filter by media type"] a', { hasText: 'All types' }).click();
    await expect(page).not.toHaveURL(/kind=/);
    await expect(page).not.toHaveURL(/view=/);
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'list');
  });

  test('QueuePage Want queues support List · Grid · Gallery with Finish/Remove, touch-safe Gallery actions, & zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;
    const stamp = Date.now();
    const tempBookTitle = `Visual Queue Temp Book ${stamp}`;
    const tempGalleryBookTitle = `Visual Gallery Temp Book ${stamp}`;

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');

    // want:book has 0% artwork coverage -> defaults to List (preserving existing tests)
    const wantSwitch = page.locator('[aria-label="Want to Read (Books) view mode"]');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(page.locator('.queue-item-row').first()).toBeVisible();

    // v shortcut cycles the visible Want queue (list -> grid -> gallery -> list) and ignores search input
    await page.keyboard.press('v');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'grid');
    await page.keyboard.press('v');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await page.keyboard.press('v');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'list');

    const queueSearch = page.locator('#queue-filter-input');
    await queueSearch.focus();
    await page.keyboard.type('v');
    await expect(queueSearch).toHaveValue('v');
    await queueSearch.fill('');
    await queueSearch.blur();
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'list');

    // Add disposable books to test Finish -> Rank & Remove inside Grid and Gallery modes
    for (const title of [tempBookTitle, tempGalleryBookTitle]) {
      await page.locator('#queue-add-title').fill(title);
      await page.locator('#queue-add-kind').selectOption('book');
      await page.locator('#queue-add-action').selectOption('want');
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/quick-log'),
        ),
        page.locator('aside.queue-rail details form button[type="submit"]').click(),
      ]);
    }

    // Switch both Want queues to Grid -> check accessibility, zero overflow, Finish -> Rank, Remove
    const tempQueueSwitch = page.locator('[aria-label="Want: Book view mode"]');
    await wantSwitch.locator('[data-view-option="grid"]').click();
    await tempQueueSwitch.locator('[data-view-option="grid"]').click();
    await expect(page.locator('[data-queue-view="grid"]').first()).toBeVisible();
    await assertNoHorizontalOverflow(page, '/queue (want grid, light)');
    await assertAccessible(page, '/queue (want grid, light)');

    const tempTile = page.locator('.want-tile.is-grid', { hasText: tempBookTitle });
    await expect(tempTile).toBeVisible();
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/'),
      ),
      tempTile.locator('button[data-queue-action="finish"]').click(),
    ]);
    await expect(tempTile.locator('button[data-queue-action="rank"]')).toBeVisible();
    await tempTile.locator('button[data-queue-action="dismiss"]').click();
    await expect(tempTile).toHaveCount(0);

    // Dark mode Grid check
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/queue (want grid, dark)');
    await assertAccessible(page, '/queue (want grid, dark)');

    // Switch both Want queues to Gallery -> verify touch-safe pointer-events: none until focused
    await wantSwitch.locator('[data-view-option="gallery"]').click();
    await tempQueueSwitch.locator('[data-view-option="gallery"]').click();
    await expect(page.locator('[data-queue-view="gallery"]').first()).toBeVisible();
    const galleryActions = page.locator('.want-gallery-actions').first();
    await expect(galleryActions).toHaveCSS('pointer-events', 'none');
    await assertNoHorizontalOverflow(page, '/queue (want gallery, dark)');
    await assertAccessible(page, '/queue (want gallery, dark)');

    await page.locator('.want-gallery-cover-link').first().focus();
    await flushCssTransitions(page);
    await expect(galleryActions).toHaveCSS('pointer-events', 'auto');
    await assertAccessible(page, '/queue (want gallery focused, dark)');

    // Finish -> Rank focus retention + visible finished scrim in Gallery mode
    const tempGalleryTile = page.locator('.want-tile.is-gallery', {
      hasText: tempGalleryBookTitle,
    });
    const galleryFinishBtn = tempGalleryTile.locator('button[data-queue-action="finish"]');
    await galleryFinishBtn.focus();
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/'),
      ),
      page.keyboard.press('Enter'),
    ]);
    const galleryRankBtn = tempGalleryTile.locator('button[data-queue-action="rank"]');
    await expect(galleryRankBtn).toBeVisible();
    await expect(galleryRankBtn).toBeFocused();
    await galleryRankBtn.blur();
    await flushCssTransitions(page);
    await expect(tempGalleryTile.locator('.visual-gallery-scrim')).toHaveCSS('opacity', '1');
    await expect(tempGalleryTile.locator('.visual-gallery-scrim')).toContainText('Finished');
    await expect(tempGalleryTile.locator('.want-gallery-actions')).toHaveCSS(
      'pointer-events',
      'auto',
    );
    await assertAccessible(page, '/queue (want gallery finished state, dark)');
    await tempGalleryTile.locator('button[data-queue-action="dismiss"]').click();
    await expect(tempGalleryTile).toHaveCount(0);

    // Light mode Gallery check
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/queue (want gallery, light)');
    await assertAccessible(page, '/queue (want gallery, light)');

    // Return Want queue to default List
    await wantSwitch.locator('[data-view-option="list"]').click();
    await expect(page.locator('.queue-item-row').first()).toBeVisible();
  });

  test('DiaryPage supports Month-grouped Grid & Gallery walls with kind-aware aspect ratios & zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;

    await gotoAndAssertOk(page, baseUrl, '/diary', '/diary');
    const diarySwitch = page.locator('[aria-label="Diary view mode"]');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(page.locator('.diary-entry-row').first()).toBeVisible();

    // v shortcut cycles Diary views and ignores search input
    await page.keyboard.press('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'grid');
    await page.keyboard.press('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'gallery');
    await page.keyboard.press('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');

    const diarySearch = page.locator('#roche-diary-search');
    await diarySearch.focus();
    await page.keyboard.type('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');
    await diarySearch.fill('');
    await diarySearch.blur();

    // Switch status to All so Books, Started Album, and Skipped Movie all render across months
    await page.locator('[aria-label="Filter by status"] a', { hasText: 'All' }).click();
    await expect(page).toHaveURL(/status=all/);
    await flushCssTransitions(page);

    // Grid mode: month <h3> headings + bookplate tiles + status/tier badges
    await diarySwitch.locator('[data-view-option="grid"]').click();
    const diaryGrid = page.locator('[data-diary-view="grid"]');
    await expect(diaryGrid).toBeVisible();
    await expect(page.locator('h3.diary-month-head').first()).toBeVisible();
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary (grid, light)');
    await assertAccessible(page, '/diary (grid, light)');

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary (grid, dark)');
    await assertAccessible(page, '/diary (grid, dark)');

    // Gallery mode: month-grouped borderless cover wall + sleeve fallback + dark scrim contrast
    await diarySwitch.locator('[data-view-option="gallery"]').click();
    const diaryGallery = page.locator('[data-diary-view="gallery"]');
    await expect(diaryGallery).toBeVisible();
    await expect(page.locator('.diary-month-head').first()).toBeVisible();
    await expect(page.locator('.art-sleeve').first()).toBeVisible();
    await page.locator('.diary-gallery-cover-link').first().focus();
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary (gallery, dark)');
    await assertAccessible(page, '/diary (gallery, dark)');

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary (gallery, light)');
    await assertAccessible(page, '/diary (gallery, light)');

    // Filter Diary to Albums -> resets ?view= to diary:album default (list), then Gallery gives 1:1 square wall
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Album/ }).click();
    await expect(page).toHaveURL(/kind=album/);
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');
    await diarySwitch.locator('[data-view-option="gallery"]').click();
    const albumWall = page.locator('[data-diary-view="gallery"]');
    await expect(albumWall).toHaveAttribute('data-diary-aspect', 'square');
    await expect(page.locator('.art-sleeve')).toContainText('Kind of Blue');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary?status=all&kind=album (1:1 gallery, light)');
    await assertAccessible(page, '/diary?status=all&kind=album (1:1 gallery, light)');

    // Reset back to list
    await diarySwitch.locator('[data-view-option="list"]').click();
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
  });

  test('Multi-queue v shortcut preserves focused-queue targeting across presses & Movie/Book hero uses true 2:3 poster aspect', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-phase3-regression');

    // 1. Seed want:podcasts, want:albums (Gallery default), and want:artists (circular Grid default)
    //    alongside want:book (List default) via catalog quick-log API
    for (const [title, kind] of [
      ['Architecture FM', 'podcast'],
      ['In a Silent Way', 'album'],
      ['Bill Evans', 'artist'],
    ] as const) {
      const queueRes = await fetch(`${baseUrl}/api/v1/catalog/quick-log`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
        },
        body: JSON.stringify({ title, kind, action: 'want' }),
      });
      expect(queueRes.status).toBe(201);
    }

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');
    const booksSection = page.locator('section.queue-section[data-want-queue-id]', {
      hasText: 'Want to Read (Books)',
    });
    const podcastsSection = page.locator('section.queue-section[data-want-queue-id]', {
      hasText: 'Architecture FM',
    });
    const albumsSection = page.locator('section.queue-section[data-want-queue-id]', {
      hasText: 'In a Silent Way',
    });
    const artistsSection = page.locator('section.queue-section[data-want-queue-id]', {
      hasText: 'Bill Evans',
    });
    await expect(booksSection).toBeVisible();
    await expect(podcastsSection).toBeVisible();
    await expect(albumsSection).toBeVisible();
    await expect(artistsSection).toBeVisible();

    const booksSwitch = booksSection.locator('.view-mode-switch');
    const podcastsSwitch = podcastsSection.locator('.view-mode-switch');
    const albumsSwitch = albumsSection.locator('.view-mode-switch');
    const artistsSwitch = artistsSection.locator('.view-mode-switch');

    // Cross-stack defaults: want:book -> List; want:podcasts & want:albums -> Gallery (zero caption);
    // want:artists -> Grid with circular artist portrait
    await expect(booksSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(podcastsSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await expect(podcastsSection.locator('[data-queue-view="gallery"]')).toBeVisible();
    await expect(podcastsSection.locator('.want-caption')).toHaveCount(0);
    await expect(albumsSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await expect(albumsSection.locator('[data-queue-view="gallery"]')).toBeVisible();
    await expect(albumsSection.locator('.want-caption')).toHaveCount(0);
    await expect(artistsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(
      artistsSection.locator('.want-tile.is-circular-artist .art-frame.is-circular').first(),
    ).toBeVisible();
    await assertNoHorizontalOverflow(page, '/queue (multi-queue defaults, light)');
    await assertAccessible(page, '/queue (multi-queue defaults, light)');

    // Focus an item inside want:podcasts and press v TWICE:
    // ONLY want:podcasts cycles gallery -> list -> grid while sibling queues stay untouched & focus stays inside it
    await podcastsSection.locator('.want-gallery-cover-link').first().focus();
    await page.keyboard.press('v');
    await expect(podcastsSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(booksSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(albumsSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await expect(artistsSwitch).toHaveAttribute('data-view-mode', 'grid');

    const activeQueueIdAfterFirst = await page.evaluate(
      () =>
        document.activeElement?.closest<HTMLElement>('[data-want-queue-id]')?.dataset.wantQueueId ??
        null,
    );
    const podcastsQueueId = await podcastsSection.getAttribute('data-want-queue-id');
    expect(activeQueueIdAfterFirst).toBe(podcastsQueueId);

    await page.keyboard.press('v');
    await expect(podcastsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(booksSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(albumsSwitch).toHaveAttribute('data-view-mode', 'gallery');
    await expect(artistsSwitch).toHaveAttribute('data-view-mode', 'grid');

    const activeQueueIdAfterSecond = await page.evaluate(
      () =>
        document.activeElement?.closest<HTMLElement>('[data-want-queue-id]')?.dataset.wantQueueId ??
        null,
    );
    expect(activeQueueIdAfterSecond).toBe(podcastsQueueId);

    // Restore podcasts queue back to default gallery
    await page.keyboard.press('v');
    await expect(podcastsSwitch).toHaveAttribute('data-view-mode', 'gallery');

    // 2. Movie/Book/TV/Game EntryHero renders portrait poster artwork at true 2:3 aspect (height/width ≈ 1.5)
    const posterUrl = `${baseUrl}/__test-poster-ratio.png`;
    const movieRes = await fetch(`${baseUrl}/api/v1/catalog/entries`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        kind: 'movie',
        title: 'Poster Ratio Test Film',
        creators: ['Andrei Tarkovsky'],
        release_year: 1979,
        thumbnail_url: posterUrl,
      }),
    });
    expect([200, 201]).toContain(movieRes.status);
    const createdMovie = (await movieRes.json()) as { id: string };
    expect(createdMovie.id).toBeTruthy();

    // Fulfill posterUrl with a 1x1 square PNG so aspect ratio 2:3 comes strictly from CSS `.entry-art.is-poster`
    const png1x1 = Buffer.from(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8b8AAAAASUVORK5CYII=',
      'base64',
    );
    await page.route(posterUrl, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'image/png',
        body: png1x1,
      });
    });

    try {
      await gotoAndAssertOk(
        page,
        baseUrl,
        `/entries/${encodeURIComponent(createdMovie.id)}`,
        `/entries/${encodeURIComponent(createdMovie.id)}`,
      );
      const posterImg = page.locator('img.entry-art.is-poster');
      await expect(posterImg).toBeVisible();
      const box = await posterImg.boundingBox();
      expect(box).not.toBeNull();
      const aspectRatio = (box?.height ?? 0) / (box?.width ?? 1);
      expect(aspectRatio).toBeGreaterThan(1.48);
      expect(aspectRatio).toBeLessThan(1.52);
      await assertNoHorizontalOverflow(page, 'Movie Entry 2:3 poster hero (light)');
      await assertAccessible(page, 'Movie Entry 2:3 poster hero (light)');
    } finally {
      await page.unroute(posterUrl);
    }
  });
});
