import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  clearViewModeStorage,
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

describeRocheA11y(
  'Roche Web Accessibility — Unified List · Grid Views (Columns & Labels)',
  (ctx) => {
    let token = '';
    let earlierIso = '';
    let hlcMs = '';
    let podcastFeedId = '';
    let youtubeFeedId = '';

    test.beforeAll(async () => {
      const { baseUrl, serverBin, dataDir } = ctx.server;

      token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-view-seeder');
      const nowIso = new Date(Date.now() - 10 * 60_000).toISOString();
      earlierIso = new Date(Date.now() - 2 * 86_400_000).toISOString();
      hlcMs = String(Date.now()).padStart(15, '0');

      const podId = 'a11y-view-podcast-feed';
      const podDisposableId = 'a11y-view-podcast-disposable';
      const podEpId = 'a11y-view-podcast-ep-1';
      const ytId = 'a11y-view-youtube-feed';
      const ytVid1Id = 'a11y-view-youtube-vid-1';
      const ytVid2Id = 'a11y-view-youtube-vid-2';

      await pushPeerSync(baseUrl, token, {
        peer_id: 'a11y-view-seeder',
        entries: [
          makeFeedSyncEntry({
            id: podId,
            kind: 'podcast',
            sourceType: 'podcast',
            title: 'Design Radio',
            url: 'https://designradio.example/feed.xml',
            createdAt: nowIso,
            hlc: `${hlcMs}-0001-a11y-view`,
          }),
          makeFeedSyncEntry({
            id: podDisposableId,
            kind: 'podcast',
            sourceType: 'podcast',
            title: 'Disposable Show',
            url: 'https://disposable.example/feed.xml',
            createdAt: earlierIso,
            hlc: `${hlcMs}-0006-a11y-view`,
          }),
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
          makeFeedSyncEntry({
            id: ytId,
            kind: 'channel',
            sourceType: 'youtube',
            title: 'Systems Channel',
            url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCVIEWMODE000000000001',
            createdAt: nowIso,
            hlc: `${hlcMs}-0003-a11y-view`,
          }),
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
      });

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
    });

    test('Catalog Lists (/lists/albums, ranked /lists/design-classics, /lists/podcasts) support List · Grid + Labels with WCAG AA contrast & zero overflow', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl } = ctx.server;

      // -------------------------------------------------------------------------
      // 1. Catalog List: /lists/albums defaults to Grid (labels off) + toggles Labels ON
      //    (preserving clickable artistLinks & bookplate framing) + switches to List
      //    + ?view=grid overriding localStorage
      // -------------------------------------------------------------------------
      await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
      const listSwitch = page.locator('[aria-label="List view mode"]');
      const labelsToggle = page.locator('[data-grid-labels-toggle]');
      await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(labelsToggle).toHaveAttribute('aria-pressed', 'false');
      expect(new URL(page.url()).searchParams.get('view')).toBeNull();
      await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="off"]')).toHaveCount(
        1,
      );
      await expect(page.locator('.art-sleeve')).toContainText('Kind of Blue');
      await expect(page.locator('.art-sleeve')).toContainText('Miles Davis');
      await assertNoHorizontalOverflow(page, '/lists/albums (default wall, light)');
      await assertAccessible(page, '/lists/albums (default wall, light)');

      // Keyboard focus reveals cover-wall dark bottom scrim with AA contrast
      await page.locator('.catalog-gallery-cover-link').first().focus();
      await flushCssTransitions(page);
      await assertAccessible(page, '/lists/albums (wall scrim focused, light)');

      // Toggle Labels ON -> verify clickable artist link (Miles Davis) + bookplate captions
      await labelsToggle.click();
      await expect(labelsToggle).toHaveAttribute('aria-pressed', 'true');
      await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="on"]')).toHaveCount(
        1,
      );
      await expect(page.locator('.catalog-title-link')).toContainText('Kind of Blue');
      await expect(page.locator('.catalog-meta-text a', { hasText: 'Miles Davis' })).toBeVisible();
      await assertNoHorizontalOverflow(page, '/lists/albums (labeled grid, light)');
      await assertAccessible(page, '/lists/albums (labeled grid, light)');

      // Toggle Labels back OFF to restore clean default before testing List override
      await labelsToggle.click();
      await expect(labelsToggle).toHaveAttribute('aria-pressed', 'false');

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

      // Explicit ?view=grid (default) overriding localStorage 'list' MUST survive status filter clicks
      await gotoAndAssertOk(page, baseUrl, '/lists/albums?view=grid', '/lists/albums');
      await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );
      await page
        .locator('[aria-label="Filter by status"] a', { hasText: 'Started' })
        .last()
        .click();
      await expect(page).toHaveURL(/[?&]view=grid/);
      await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );

      // Legacy ?view=gallery URL while localStorage holds 'list' still renders Grid with labels OFF,
      // and toggling Labels ON keeps ?view=grid instead of kicking back to List
      await gotoAndAssertOk(page, baseUrl, '/lists/albums?view=gallery', '/lists/albums');
      await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'false',
      );
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'true',
      );
      expect(new URL(page.url()).searchParams.get('view')).toBe('grid');
      // Restore Labels OFF before clearing List override
      await page.locator('[data-grid-labels-toggle]').click();

      // Explicit ?view=grid&labels=1&cols=4 survives status filter clicks
      await gotoAndAssertOk(
        page,
        baseUrl,
        '/lists/albums?view=grid&labels=1&cols=4',
        '/lists/albums',
      );
      await page
        .locator('[aria-label="Filter by status"] a', { hasText: 'Started' })
        .last()
        .click();
      await expect(page).toHaveURL(/[?&]labels=1/);
      await expect(page).toHaveURL(/[?&]cols=4/);

      // Clicking List clears stale labels/cols params & sets ?view=list; returning to default Grid
      // clears localStorage override and removes ?view= from URL
      await page.locator('[aria-label="List view mode"] [data-view-option="list"]').click();
      expect(new URL(page.url()).searchParams.get('view')).toBe('list');
      expect(new URL(page.url()).searchParams.get('labels')).toBeNull();
      expect(new URL(page.url()).searchParams.get('cols')).toBeNull();
      await page.locator('[aria-label="List view mode"] [data-view-option="grid"]').click();
      expect(new URL(page.url()).searchParams.get('view')).toBeNull();
      await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
      await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );

      // -------------------------------------------------------------------------
      // 2. Ranked Catalog List: submit comparison on /rank/design-classics so
      //    /lists/design-classics is ranked (defaults to List due to 0% artwork),
      //    and groups by Tier in Grid (labels ON & OFF) with semantic <h3> headings
      // -------------------------------------------------------------------------
      await gotoAndAssertOk(page, baseUrl, '/rank/design-classics', '/rank/design-classics');
      await expect(page.locator('.js-rank-card').first()).toBeVisible();
      const [submitResp] = await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/submit')),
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
      await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="on"]')).toHaveCount(
        1,
      );
      await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked grid, light)');
      await assertAccessible(page, '/lists/design-classics (ranked grid, light)');

      // Dark mode check for ranked Grid (labels ON & OFF)
      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked grid, dark)');
        await assertAccessible(page, '/lists/design-classics (ranked grid, dark)');

        await page.locator('[data-grid-labels-toggle]').click();
        await expect(page.locator('h3.tier-divider-head').first()).toBeVisible();
        await expect(
          page.locator('[data-catalog-view="grid"][data-grid-labels="off"]'),
        ).toHaveCount(1);
        await page.locator('.catalog-gallery-cover-link').first().focus();
        await flushCssTransitions(page);
        await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked wall, dark)');
        await assertAccessible(page, '/lists/design-classics (ranked wall, dark)');
      });

      // Restore Labels ON & default List
      await page.locator('[data-grid-labels-toggle]').click();
      await page.locator('[aria-label="List view mode"] [data-view-option="list"]').click();

      // Subscribed podcasts catalog list (/lists/podcasts?status=all) defaults to Grid (labels OFF)
      // and gates hidden .catalog-gallery-actions with pointer-events: none until focused
      await gotoAndAssertOk(page, baseUrl, '/lists/podcasts?status=all', '/lists/podcasts');
      await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'false',
      );
      const catalogActions = page.locator('.catalog-gallery-actions').first();
      await expect(catalogActions).toHaveCSS('pointer-events', 'none');
      await page.locator('.catalog-gallery-cover-link').first().focus();
      await expect(catalogActions).toHaveCSS('pointer-events', 'auto');
      await assertAccessible(page, '/lists/podcasts (default wall, focused)');
    });

    test('Feeds Directory (All, YouTube, Podcast) supports List · Grid + Labels, Edit Modal dirty guards, and Pause/Resume/Delete focus', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl } = ctx.server;

      // -------------------------------------------------------------------------
      // 3. Feeds Directory: All -> List, YouTube -> Grid (labels ON),
      //    Podcast -> Grid (labels OFF) + Edit Modal + Pause/Resume/Delete focus
      // -------------------------------------------------------------------------
      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      const feedsSwitch = page.locator('[aria-label="Feeds view mode"]');
      await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'list');
      await expect(page.locator('ul.feeds-list')).toBeVisible();
      expect(new URL(page.url()).searchParams.get('view')).toBeNull();

      // Manually select Grid + hide labels on All feeds -> verifies asset-aware emblem+title plate for RSS
      await feedsSwitch.locator('[data-view-option="grid"]').click();
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-feeds-view="grid"][data-grid-labels="off"]')).toBeVisible();
      await expect(page.locator('.feed-emblem-plate.is-gallery-plate').first()).toBeVisible();
      await assertNoHorizontalOverflow(page, '/feeds (all wall emblem plates, light)');
      await assertAccessible(page, '/feeds (all wall emblem plates, light)');
      await page.locator('[data-grid-labels-toggle]').click();
      await feedsSwitch.locator('[data-view-option="list"]').click();

      // YouTube kindFilter defaults to Grid (labels ON)
      await page.locator('#roche-feeds-kind').selectOption('youtube');
      await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'true',
      );
      expect(new URL(page.url()).searchParams.get('kind')).toBe('youtube');
      expect(new URL(page.url()).searchParams.get('view')).toBeNull();
      await expect(page.locator('[data-feeds-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await expect(page.locator('.feed-tile-title', { hasText: 'Systems Channel' })).toBeVisible();
      await assertNoHorizontalOverflow(page, '/feeds?kind=youtube (default labeled grid, light)');
      await assertAccessible(page, '/feeds?kind=youtube (default labeled grid, light)');

      // Podcast kindFilter defaults to Grid (labels OFF) with unread pill + shared Edit Modal
      await page.locator('#roche-feeds-kind').selectOption('podcast');
      await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'false',
      );
      expect(new URL(page.url()).searchParams.get('kind')).toBe('podcast');
      expect(new URL(page.url()).searchParams.get('view')).toBeNull();
      await expect(page.locator('[data-feeds-view="grid"][data-grid-labels="off"]')).toBeVisible();
      await expect(page.locator('.feed-gallery-unread').first()).toHaveText('1');
      await assertNoHorizontalOverflow(page, '/feeds?kind=podcast (default wall, light)');
      await assertAccessible(page, '/feeds?kind=podcast (default wall, light)');

      // Open Edit modal on Design Radio -> verify hidden ⋯ button uses pointer-events: none until focused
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
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/archive'),
        ),
        editDialog.locator('button', { hasText: 'Pause' }).click(),
      ]);
      await expect(editDialog.locator('button', { hasText: 'Resume' })).toBeVisible();
      await expect(modalTitleInput).toHaveValue('Unsaved Draft Title');

      // Dragging pointer from inside the modal out onto the backdrop (e.g. text selection) does not dismiss or prompt
      const titleBox = await modalTitleInput.boundingBox();
      expect(titleBox).toBeTruthy();
      await page.mouse.move(titleBox!.x + titleBox!.width / 2, titleBox!.y + titleBox!.height / 2);
      await page.mouse.down();
      await page.mouse.move(8, 8);
      await page.mouse.up();
      const confirmModal = page.locator('#roche-confirm-dialog');
      await expect(confirmModal).not.toBeVisible();
      await expect(editDialog).toBeVisible();

      // Clicking inside the dialog's own edge/border (within bounding box) does not trigger backdrop discard
      const dialogBox = await editDialog.boundingBox();
      expect(dialogBox).toBeTruthy();
      await page.mouse.click(
        dialogBox!.x + dialogBox!.width - 2,
        dialogBox!.y + dialogBox!.height / 2,
      );
      await expect(confirmModal).not.toBeVisible();
      await expect(editDialog).toBeVisible();

      // Clicking an internal navigation link inside the dirty modal ("Open Stream →") triggers SPA navigation guard
      await editDialog.locator('a', { hasText: 'Open Stream' }).click();
      await expect(confirmModal).toBeVisible();
      await expect(confirmModal).toContainText('Discard unsaved changes?');
      await confirmModal.locator('button', { hasText: 'Keep Editing' }).click();
      await expect(confirmModal).not.toBeVisible();
      await expect(page).toHaveURL(/\/feeds/);
      await expect(editDialog).toBeVisible();
      await expect(modalTitleInput).toHaveValue('Unsaved Draft Title');

      // Clicking outside the modal backdrop while dirty must NOT silently discard edits
      await page.mouse.click(8, 8);
      await expect(confirmModal).toBeVisible();
      await expect(confirmModal).toContainText('Discard unsaved changes?');
      // Pressing Escape on the confirm dialog itself cancels confirmation and keeps edit modal open
      await page.keyboard.press('Escape');
      await expect(confirmModal).not.toBeVisible();
      await expect(editDialog).toBeVisible();
      await expect(modalTitleInput).toHaveValue('Unsaved Draft Title');

      // Pressing Escape while dirty also asks for confirmation and preserves draft on Keep Editing
      await page.keyboard.press('Escape');
      await expect(confirmModal).toBeVisible();
      await confirmModal.locator('button', { hasText: 'Keep Editing' }).click();
      await expect(confirmModal).not.toBeVisible();
      await expect(editDialog).toBeVisible();
      await expect(modalTitleInput).toHaveValue('Unsaved Draft Title');

      // Closing with × while dirty prompts, and confirming Discard closes and restores trigger focus
      await editDialog.locator('.js-modal-close').click();
      await expect(confirmModal).toBeVisible();
      await confirmModal.locator('button', { hasText: 'Discard' }).click();
      await expect(confirmModal).not.toBeVisible();
      await expect(editDialog).not.toBeVisible();
      await expect(editTrigger).toBeFocused();
      await expect(page.locator('.feed-gallery-paused').first()).toBeVisible();
      await assertAccessible(page, '/feeds?kind=podcast (paused badge in wall, light)');

      await editTrigger.focus();
      await editTrigger.click();
      await expect(editDialog).toBeVisible();
      await expect(editDialog.locator('input[id$="-title"]')).toHaveValue('Design Radio');
      // Dragging out onto backdrop on a clean modal does NOT dismiss it either
      const cleanTitleBox = await editDialog.locator('input[id$="-title"]').boundingBox();
      expect(cleanTitleBox).toBeTruthy();
      await page.mouse.move(
        cleanTitleBox!.x + cleanTitleBox!.width / 2,
        cleanTitleBox!.y + cleanTitleBox!.height / 2,
      );
      await page.mouse.down();
      await page.mouse.move(8, 8);
      await page.mouse.up();
      await expect(editDialog).toBeVisible();

      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/unarchive'),
        ),
        editDialog.locator('button', { hasText: 'Resume' }).click(),
      ]);
      // Clean close dismisses immediately with no confirmation dialog
      await editDialog.locator('.js-modal-close').click();
      await expect(confirmModal).not.toBeVisible();
      await expect(editDialog).not.toBeVisible();

      // Switching from List inline <details> draft to Grid modal preserves draft, and Discard resets it
      await page.locator('[aria-label="Feeds view mode"] [data-view-option="list"]').click();
      const listFeedRow = page.locator('li.feed-card', { hasText: 'Design Radio' });
      await listFeedRow.locator('details.feed-edit-details > summary').click();
      const inlineTitleInput = listFeedRow.locator('input[id$="-title"]');
      await inlineTitleInput.fill('List Draft Title');
      await expect(listFeedRow.locator('.feed-draft-unsaved')).toBeVisible();
      await page.locator('[aria-label="Feeds view mode"] [data-view-option="grid"]').click();
      await editTrigger.focus();
      await editTrigger.click();
      await expect(editDialog).toBeVisible();
      await expect(editDialog.locator('input[id$="-title"]')).toHaveValue('List Draft Title');
      await editDialog.locator('.js-modal-close').click();
      await expect(confirmModal).toBeVisible();
      await confirmModal.locator('button', { hasText: 'Discard' }).click();
      await expect(editDialog).not.toBeVisible();
      await editTrigger.focus();
      await editTrigger.click();
      await expect(editDialog.locator('input[id$="-title"]')).toHaveValue('Design Radio');
      await editDialog.locator('.js-modal-close').click();
      await expect(editDialog).not.toBeVisible();

      const disposableEdit = page.locator('button[aria-label="Edit Disposable Show"]');
      await disposableEdit.focus();
      await disposableEdit.click();
      await expect(editDialog).toBeVisible();
      await editDialog.locator('button[aria-label="Delete Disposable Show"]').click();
      await expect(confirmModal).toBeVisible();
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'DELETE' && r.url().includes('/api/v1/feeds/'),
        ),
        confirmModal.locator('button', { hasText: 'Delete Feed' }).click(),
      ]);
      await expect(editDialog).not.toBeVisible();
      await expect(page.locator('button[aria-label="Edit Disposable Show"]')).toHaveCount(0);
      const activeTagAfterDelete = await page.evaluate(() => document.activeElement?.tagName ?? '');
      expect(activeTagAfterDelete).toBe('H2');

      // Dark mode check on Feeds Podcast Wall + Edit Modal
      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/feeds?kind=podcast (wall, dark)');
        await assertAccessible(page, '/feeds?kind=podcast (wall, dark)');

        await editTrigger.focus();
        await editTrigger.click();
        await expect(editDialog).toBeVisible();
        await assertNoHorizontalOverflow(page, '/feeds (edit modal, dark)');
        await assertAccessible(page, '/feeds (edit modal, dark)');
        await editDialog.locator('.js-modal-close').click();
        await expect(editDialog).not.toBeVisible();
      });
    });

    test('Inbox Mixed/Video streams, YouTube feed Grid, click-to-play embed recovery, and inline prose video embeds pass WCAG AA', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl } = ctx.server;

      // -------------------------------------------------------------------------
      // 4. Inbox & Single Feed Streams: Mixed Inbox supports List <-> Grid (defaults to List);
      //    Video filter & YouTube feed default to continuous 16:9 Grid (labels ON)
      // -------------------------------------------------------------------------
      await gotoAndAssertOk(page, baseUrl, '/', '/');
      const mixedInboxSwitch = page.locator('[aria-label="Stream view mode"]');
      await expect(mixedInboxSwitch).toHaveAttribute('data-view-mode', 'list');
      await mixedInboxSwitch.locator('[data-view-option="grid"]').click();
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await assertNoHorizontalOverflow(page, '/ (mixed inbox grid, light)');
      await assertAccessible(page, '/ (mixed inbox grid, light)');
      await mixedInboxSwitch.locator('[data-view-option="list"]').click();
      await expect(mixedInboxSwitch).toHaveAttribute('data-view-mode', 'list');

      await gotoAndAssertOk(page, baseUrl, '/?kind=video', '/');
      const streamSwitch = page.locator('[aria-label="Stream view mode"]');
      await expect(streamSwitch).toHaveAttribute('data-view-mode', 'grid');
      expect(new URL(page.url()).searchParams.get('view')).toBeNull();
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await expect(page.locator('.day-heading')).toHaveCount(0);
      await expect(page.locator('.stream-duration-pill').first()).toHaveText('15:42');
      await expect(page.locator('.art-progress-track').first()).toBeVisible();
      await assertNoHorizontalOverflow(page, '/?kind=video (default labeled grid, light)');
      await assertAccessible(page, '/?kind=video (default labeled grid, light)');

      // Keyboard j/k/Escape navigation works cleanly in StreamVisualGrid
      await page.keyboard.press('j');
      await expect(page.locator('.stream-tile').nth(0)).toHaveClass(/is-selected/);
      await page.keyboard.press('j');
      await expect(page.locator('.stream-tile').nth(1)).toHaveClass(/is-selected/);
      await page.keyboard.press('k');
      await expect(page.locator('.stream-tile').nth(0)).toHaveClass(/is-selected/);
      await page.keyboard.press('Escape');
      await expect(page.locator('.stream-tile.is-selected')).toHaveCount(0);

      // Toggle Labels OFF on Video filter & verify hidden actions use pointer-events: none until selected
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="off"]')).toBeVisible();
      const firstStreamActions = page.locator('.stream-gallery-actions').first();
      await expect(firstStreamActions).toHaveCSS('pointer-events', 'none');
      await page.keyboard.press('j');
      await expect(page.locator('.stream-tile.is-gallery.is-selected')).toHaveCount(1);
      await expect(firstStreamActions).toHaveCSS('pointer-events', 'auto');
      await flushCssTransitions(page);
      await assertNoHorizontalOverflow(page, '/?kind=video (wall, light)');
      await assertAccessible(page, '/?kind=video (wall, light)');
      await page.keyboard.press('Escape');
      await expect(firstStreamActions).toHaveCSS('pointer-events', 'none');

      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/?kind=video (wall, dark)');
        await assertAccessible(page, '/?kind=video (wall, dark)');
      });

      // Restore default Labels ON on video filter
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();

      // Single YouTube feed defaults directly to Grid (labels ON) and routes clicks in-app to the click-to-play embed
      await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(youtubeFeedId)}`, '/');
      await expect(page.locator('[aria-label="Stream view mode"]')).toHaveAttribute(
        'data-view-mode',
        'grid',
      );
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await expect(page.locator('.day-heading')).toHaveCount(0);

      // Video cards keep Mark watched inside the ⋯ menu rather than an inconsistent inline Done button
      const firstYtTile = page.locator('.stream-tile').first();
      await expect(
        firstYtTile.locator('.stream-card-actions > button[data-item-action="done"]'),
      ).toHaveCount(0);
      await firstYtTile.locator('button[data-item-action="more"]').click();
      const ytTileMenu = page.locator('[role="menu"][data-state="open"]');
      await expect(ytTileMenu).toBeVisible();
      await expect(ytTileMenu.locator('button[data-item-action="done"]')).toContainText(
        'Mark watched',
      );
      await page.keyboard.press('Escape');
      await expect(ytTileMenu).toBeHidden();

      // Clicking a YouTube video opens /reader/{id} in-app with a click-to-play youtube-nocookie facade
      const firstYtTitleLink = page.locator('.stream-title-link').first();
      await expect(firstYtTitleLink).not.toHaveAttribute('target', '_blank');
      await firstYtTitleLink.click();
      await page.waitForURL((u) => u.pathname.startsWith('/reader/'));
      const realYtEntryId = decodeURIComponent(
        new URL(page.url()).pathname.replace(/^\/reader\//, ''),
      );
      expect(realYtEntryId).toBeTruthy();
      const facadeBtn = page.locator('.video-facade-btn');
      await expect(facadeBtn).toBeVisible();
      await expect(page.locator('.video-facade-resume')).toHaveText('Resume 7:03');
      await expect(page.locator('iframe.yt-embed-frame')).toHaveCount(0);
      await assertNoHorizontalOverflow(page, '/reader/<youtube> (click-to-play facade, light)');
      await assertAccessible(page, '/reader/<youtube> (click-to-play facade, light)');

      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/reader/<youtube> (click-to-play facade, dark)');
        await assertAccessible(page, '/reader/<youtube> (click-to-play facade, dark)');
      });

      let embedLoadCount = 0;
      const releaseYtMock = await ctx.mockExternalRoute(
        page,
        (req) =>
          req.resourceType() === 'document' &&
          req.url().startsWith('https://www.youtube-nocookie.com/embed/'),
        async (route) => {
          embedLoadCount += 1;
          // First load verifies live embed + postMessage error recovery (code 150); second load succeeds.
          const script =
            embedLoadCount === 1
              ? `<script>window.addEventListener('message', (ev) => {
                if (typeof ev.data === 'string' && ev.data.includes('"listening"')) {
                  window.parent.postMessage(JSON.stringify({ event: 'onError', info: 150 }), '*');
                }
              });</script>`
              : '';
          await route.fulfill({
            status: 200,
            contentType: 'text/html',
            body: `<!doctype html><html lang="en"><body>stub player${script}</body></html>`,
          });
        },
      );
      try {
        // Activate facade via keyboard Enter and verify focus transfers to the mounted iframe
        await facadeBtn.focus();
        await page.keyboard.press('Enter');
        const embedFrame = page.locator('iframe.yt-embed-frame');
        const errorAlert = page.locator('.yt-embed-error[role="alert"]');
        // First load immediately posts onError: 150 after listening handshake -> surfaces fallback card with focus
        await expect(errorAlert).toBeVisible();
        await expect(errorAlert).toBeFocused();
        await expect(errorAlert).toContainText('disabled embedded playback');
        await expect(errorAlert.locator('a', { hasText: 'Watch on YouTube' })).toHaveAttribute(
          'target',
          '_blank',
        );
        await assertNoHorizontalOverflow(page, '/reader/<youtube> (embed error fallback, light)');
        await assertAccessible(page, '/reader/<youtube> (embed error fallback, light)');

        await withDarkTheme(page, async () => {
          await assertAccessible(page, '/reader/<youtube> (embed error fallback, dark)');

          // Clicking "Try Again" remounts the iframe with resume timestamp, sandbox, & referrer policy and moves focus
          await errorAlert.locator('button', { hasText: 'Try Again' }).click();
          await expect(embedFrame).toBeVisible();
          await expect(embedFrame).toHaveAttribute(
            'src',
            /^https:\/\/www\.youtube-nocookie\.com\/embed\/[A-Za-z0-9_-]{11}\?.*enablejsapi=1.*autoplay=1.*start=423/,
          );
          await expect(embedFrame).toHaveAttribute(
            'referrerpolicy',
            'strict-origin-when-cross-origin',
          );
          await expect(embedFrame).toHaveAttribute('sandbox', /allow-scripts/);
          await expect(embedFrame).toBeFocused();
          await assertNoHorizontalOverflow(page, '/reader/<youtube> (active embed, dark)');
          await assertAccessible(page, '/reader/<youtube> (active embed, dark)');
        });
        await assertNoHorizontalOverflow(page, '/reader/<youtube> (active embed, light)');
        await assertAccessible(page, '/reader/<youtube> (active embed, light)');

        // Entry Detail page (/entries/<id>) renders the click-to-play YouTube embed even with DeArrow OFF
        await gotoAndAssertOk(
          page,
          baseUrl,
          `/entries/${encodeURIComponent(realYtEntryId)}`,
          `/entries/${encodeURIComponent(realYtEntryId)}`,
        );
        await expect(page.locator('.video-facade-btn')).toBeVisible();
        await expect(page.locator('iframe.yt-embed-frame')).toHaveCount(0);
        await assertNoHorizontalOverflow(
          page,
          '/entries/<youtube> (click-to-play facade, DeArrow off)',
        );
        await assertAccessible(page, '/entries/<youtube> (click-to-play facade, DeArrow off)');

        // Inline prose <figure class="video-embed"> upgrades in-place on keyboard Enter, passes axe, and closes cleanly
        const proseEmbedId = 'a11y-view-prose-embed-article';
        await pushPeerSync(baseUrl, token, {
          peer_id: 'a11y-view-seeder',
          entries: [
            makeArticleSyncEntry({
              id: proseEmbedId,
              title: 'Article with Embedded Talk',
              url: 'https://editorial.example/posts/embedded-talk',
              summary: 'An essay featuring an inline YouTube video embed.',
              publishedAt: earlierIso,
              createdAt: earlierIso,
              hlc: `${hlcMs}-0020-a11y-view`,
              contentHtml:
                '<p>Introductory essay paragraph.</p>' +
                '<figure class="video-embed">' +
                '<a href="https://www.youtube.com/watch?v=dQw4w9WgXcQ">' +
                '<img src="https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg" alt="Watch on YouTube">' +
                '</a>' +
                '<figcaption><a href="https://www.youtube.com/watch?v=dQw4w9WgXcQ">Inline Talk · Watch on YouTube</a></figcaption>' +
                '</figure>',
              inboxState: 'dismissed',
            }),
          ],
        });
        const proseLookupRes = await fetch(
          `${baseUrl}/api/v1/items/inbox?status=all&q=${encodeURIComponent('Article with Embedded Talk')}`,
          { headers: { Authorization: `Bearer ${token}` } },
        );
        expect(proseLookupRes.status).toBe(200);
        const proseLookupJson = (await proseLookupRes.json()) as {
          items: Array<{ id: string; title: string }>;
        };
        const realProseEmbedId =
          proseLookupJson.items.find((i) => i.title === 'Article with Embedded Talk')?.id ?? '';
        expect(realProseEmbedId).toBeTruthy();
        await gotoAndAssertOk(
          page,
          baseUrl,
          `/reader/${encodeURIComponent(realProseEmbedId)}`,
          `/reader/${encodeURIComponent(realProseEmbedId)}`,
        );
        const prosePosterLink = page.locator('figure.video-embed > a');
        const proseCaptionLink = page.locator('figure.video-embed figcaption a');
        await expect(prosePosterLink).toBeVisible();
        await expect(prosePosterLink).not.toHaveAttribute('target', '_blank');
        await expect(prosePosterLink).toHaveAttribute('aria-label', 'Play video: Inline Talk');
        await expect(proseCaptionLink).toHaveAttribute('target', '_blank');
        await assertAccessible(page, '/reader/<prose-embed> (poster facade, light)');

        await prosePosterLink.focus();
        await page.keyboard.press('Enter');
        const proseFrame = page.locator('iframe.video-embed-iframe');
        await expect(proseFrame).toBeVisible();
        await expect(proseFrame).toHaveAttribute(
          'src',
          /^https:\/\/www\.youtube-nocookie\.com\/embed\/dQw4w9WgXcQ\?.*enablejsapi=1.*autoplay=1/,
        );
        await expect(proseFrame).toHaveAttribute('sandbox', /allow-scripts/);
        await expect(proseFrame).toHaveAttribute(
          'referrerpolicy',
          'strict-origin-when-cross-origin',
        );
        await expect(proseFrame).toBeFocused();
        await assertNoHorizontalOverflow(
          page,
          '/reader/<prose-embed> (active inline embed, light)',
        );
        await assertAccessible(page, '/reader/<prose-embed> (active inline embed, light)');

        const proseCloseBtn = page.locator('button.video-embed-close-btn');
        await expect(proseCloseBtn).toHaveAttribute('aria-label', 'Close player: Inline Talk');
        await proseCloseBtn.click();
        await expect(proseFrame).toHaveCount(0);
        await expect(prosePosterLink).toBeVisible();
        await expect(prosePosterLink).toBeFocused();
      } finally {
        await releaseYtMock();
      }
    });

    test('Podcast single-feed List · Grid · Gallery, overflow menus, Up Next/Finish/Undo, and 375px column bounds pass WCAG AA', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl } = ctx.server;

      // Single Podcast feed defaults to List and switches cleanly to Grid (1:1) with Play & Want queue
      await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(podcastFeedId)}`, '/');
      await expect(page.locator('[aria-label="Stream view mode"]')).toHaveAttribute(
        'data-view-mode',
        'list',
      );

      // Podcast list row keeps only Play inline; Mark finished, Play Next, and Up Next live in ⋯
      const podcastRow = page.locator('.home-stream-list .inbox-row').first();
      await expect(podcastRow.locator('.inbox-controls > button', { hasText: 'Play' })).toHaveCount(
        1,
      );
      await expect(
        podcastRow.locator('.inbox-controls > button', { hasText: 'Play Next' }),
      ).toHaveCount(0);
      await expect(
        podcastRow.locator('.inbox-controls > button', { hasText: 'Up Next' }),
      ).toHaveCount(0);
      await podcastRow.locator('button[data-item-action="more"]').click();
      const podcastRowMenu = page.locator('[role="menu"][data-state="open"]');
      await expect(podcastRowMenu).toBeVisible();
      await expect(podcastRowMenu.locator('button[data-item-action="done"]')).toContainText(
        'Mark finished',
      );
      await expect(
        podcastRowMenu.locator('button[data-item-action="audio-play-next"]'),
      ).toContainText('Play Next');
      await expect(
        podcastRowMenu.locator('button[data-item-action="audio-up-next"]'),
      ).toContainText('Add to Up Next');
      const podcastRowMenuBox = await podcastRowMenu.boundingBox();
      const podcastViewportWidth = await page.evaluate(() => document.documentElement.clientWidth);
      expect(podcastRowMenuBox).toBeTruthy();
      expect(podcastRowMenuBox!.x).toBeGreaterThanOrEqual(0);
      expect(podcastRowMenuBox!.x + podcastRowMenuBox!.width).toBeLessThanOrEqual(
        podcastViewportWidth + 1,
      );
      await assertNoHorizontalOverflow(page, '/?feed=<podcast> (list ⋯ menu open, light)');
      await assertAccessible(page, '/?feed=<podcast> (list ⋯ menu open, light)');
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/audio-queue/items'),
        ),
        podcastRowMenu.locator('button[data-item-action="audio-up-next"]').click(),
      ]);
      await withDarkTheme(page, async () => {
        await podcastRow.locator('button[data-item-action="more"]').click();
        await expect(podcastRowMenu).toBeVisible();
        await expect(
          podcastRowMenu.locator('button[data-item-action="audio-up-next"]'),
        ).toContainText('Remove from Up Next');
        await assertAccessible(page, '/?feed=<podcast> (list ⋯ menu open, dark)');
        await page.keyboard.press('Escape');
        await expect(podcastRowMenu).toBeHidden();
      });
      await podcastRow.locator('button[data-item-action="more"]').click();
      await expect(
        podcastRowMenu.locator('button[data-item-action="audio-up-next"]'),
      ).toContainText('Remove from Up Next');
      await Promise.all([
        page.waitForResponse(
          (r) =>
            r.request().method() === 'DELETE' && r.url().includes('/api/v1/audio-queue/items/'),
        ),
        podcastRowMenu.locator('button[data-item-action="audio-up-next"]').click(),
      ]);
      await podcastRow.locator('button[data-item-action="more"]').click();
      await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/finish')),
        podcastRowMenu.locator('button[data-item-action="done"]').click(),
      ]);
      await expect(page.locator('.home-stream-list .inbox-row')).toHaveCount(0);
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/unfinish'),
        ),
        page.locator('#roche-toast-region .roche-toast-undo').last().click(),
      ]);
      await expect(page.locator('.home-stream-list .inbox-row')).toHaveCount(1);

      await page.locator('[aria-label="Stream view mode"] [data-view-option="grid"]').click();
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await expect(
        page.locator('button[aria-label="Play Episode 12: Archival Grids"]'),
      ).toBeVisible();
      await expect(
        page.locator('button[aria-label="Add Episode 12: Archival Grids to Queue"]'),
      ).toBeVisible();
      const podcastTile = page.locator('.stream-tile').first();
      await podcastTile.locator('button[data-item-action="more"]').click();
      const podcastTileMenu = page.locator('[role="menu"][data-state="open"]');
      await expect(podcastTileMenu).toBeVisible();
      await expect(podcastTileMenu.locator('button[data-item-action="done"]')).toContainText(
        'Mark finished',
      );
      await expect(
        podcastTileMenu.locator('button[data-item-action="audio-play-next"]'),
      ).toContainText('Play Next');
      await assertNoHorizontalOverflow(page, '/?feed=<podcast> (grid ⋯ menu open, light)');
      await assertAccessible(page, '/?feed=<podcast> (grid ⋯ menu open, light)');
      await page.keyboard.press('Escape');
      await expect(podcastTileMenu).toBeHidden();
      await assertNoHorizontalOverflow(page, '/?feed=<podcast> (grid, light)');
      await assertAccessible(page, '/?feed=<podcast> (grid, light)');

      // Podcast Gallery (labels OFF): Queue toggle moves into ⋯ so overlay stays <= 4 buttons and passes axe AA
      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-stream-view="grid"][data-grid-labels="off"]')).toBeVisible();
      const podcastWallTile = page.locator('.stream-tile').first();
      const podcastWallMore = podcastWallTile.locator('button[data-item-action="more"]');
      await podcastWallMore.focus();
      await page.keyboard.press('Enter');
      const podcastWallMenu = page.locator('[role="menu"][data-state="open"]');
      await expect(podcastWallMenu).toBeVisible();
      await expect(podcastWallMenu.locator('button[data-item-action="queue"]')).toContainText(
        'Add to Queue',
      );
      await expect(
        podcastWallMenu.locator('button[data-item-action="audio-play-next"]'),
      ).toContainText('Play Next');
      await assertNoHorizontalOverflow(page, '/?feed=<podcast> (gallery ⋯ menu open, light)');
      await assertAccessible(page, '/?feed=<podcast> (gallery ⋯ menu open, light)');
      await page.keyboard.press('Escape');
      await expect(podcastWallMenu).toBeHidden();
      await page.locator('[data-grid-labels-toggle]').click();

      // Explicit 375px narrow-phone check (default AND stepped to max columns in both Labels ON & OFF)
      const origViewport = page.viewportSize();
      if (origViewport && origViewport.width >= 1000) {
        try {
          await page.setViewportSize({ width: 375, height: 667 });
          await assertNoHorizontalOverflow(page, '/?feed=<podcast> (grid, 375px)');
          await assertAccessible(page, '/?feed=<podcast> (grid, 375px)');

          // Open ⋯ menu at 375px and verify compact bounding box stays inside viewport
          const narrowTile = page.locator('.stream-tile').first();
          await narrowTile.locator('button[data-item-action="more"]').click();
          const narrowMenu = page.locator('[role="menu"][data-state="open"]');
          await expect(narrowMenu).toBeVisible();
          const narrowBox = await narrowMenu.boundingBox();
          expect(narrowBox).toBeTruthy();
          expect(narrowBox!.x).toBeGreaterThanOrEqual(0);
          expect(narrowBox!.x + narrowBox!.width).toBeLessThanOrEqual(376);
          await assertNoHorizontalOverflow(page, '/?feed=<podcast> (grid ⋯ menu open, 375px)');
          await page.keyboard.press('Escape');
          await expect(narrowMenu).toBeHidden();

          const streamInc = page.locator('[data-grid-cols-inc]');
          while (await streamInc.isEnabled()) {
            await streamInc.click();
          }
          await assertNoHorizontalOverflow(page, '/?feed=<podcast> (max labeled cols, 375px)');
          await assertAccessible(page, '/?feed=<podcast> (max labeled cols, 375px)');

          await page.locator('[data-grid-labels-toggle]').click();
          while (await streamInc.isEnabled()) {
            await streamInc.click();
          }
          await assertNoHorizontalOverflow(page, '/?feed=<podcast> (max wall cols, 375px)');
          await assertAccessible(page, '/?feed=<podcast> (max wall cols, 375px)');

          await page.locator('[data-grid-labels-toggle]').click();
          await clearViewModeStorage(page);
        } finally {
          await page.setViewportSize(origViewport);
        }
      }
    });
  },
);
