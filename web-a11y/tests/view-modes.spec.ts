import { test, expect, type Page } from '@playwright/test';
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
  PNG_1X1,
  pushPeerSync,
} from './fixtures/seed';

async function clearViewModeStorage(page: Page): Promise<void> {
  await page.evaluate(() => {
    for (const k of Object.keys(localStorage)) {
      if (k.startsWith('roche_view_mode_v1:')) localStorage.removeItem(k);
    }
  });
}

describeRocheA11y('Roche Web Accessibility — Unified List · Grid Views (Columns & Labels)', (ctx) => {
  test('Catalog Lists, Feeds Directory, and Inbox Video/Feed streams support List · Grid + Labels + Columns with WCAG AA contrast & zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;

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
    const podcastFeedId = allFeeds.find((f) => f.title === 'Design Radio')?.id ?? '';
    const youtubeFeedId = allFeeds.find((f) => f.title === 'Systems Channel')?.id ?? '';
    expect(podcastFeedId).toBeTruthy();
    expect(youtubeFeedId).toBeTruthy();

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
    await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="off"]')).toHaveCount(1);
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
    await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="on"]')).toHaveCount(1);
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
    await page.locator('[aria-label="Filter by status"] a', { hasText: 'Started' }).last().click();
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
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'false');
    await page.locator('[data-grid-labels-toggle]').click();
    await expect(page.locator('[aria-label="List view mode"]')).toHaveAttribute(
      'data-view-mode',
      'grid',
    );
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'true');
    expect(new URL(page.url()).searchParams.get('view')).toBe('grid');
    // Restore Labels OFF before clearing List override
    await page.locator('[data-grid-labels-toggle]').click();

    // Explicit ?view=grid&labels=1&cols=4 survives status filter clicks
    await gotoAndAssertOk(page, baseUrl, '/lists/albums?view=grid&labels=1&cols=4', '/lists/albums');
    await page.locator('[aria-label="Filter by status"] a', { hasText: 'Started' }).last().click();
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
    await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="on"]')).toHaveCount(1);
    await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked grid, light)');
    await assertAccessible(page, '/lists/design-classics (ranked grid, light)');

    // Dark mode check for ranked Grid (labels ON & OFF)
    await withDarkTheme(page, async () => {
      await assertNoHorizontalOverflow(page, '/lists/design-classics (ranked grid, dark)');
      await assertAccessible(page, '/lists/design-classics (ranked grid, dark)');

      await page.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('h3.tier-divider-head').first()).toBeVisible();
      await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="off"]')).toHaveCount(1);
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
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'false');
    const catalogActions = page.locator('.catalog-gallery-actions').first();
    await expect(catalogActions).toHaveCSS('pointer-events', 'none');
    await page.locator('.catalog-gallery-cover-link').first().focus();
    await expect(catalogActions).toHaveCSS('pointer-events', 'auto');
    await assertAccessible(page, '/lists/podcasts (default wall, focused)');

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
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'true');
    expect(new URL(page.url()).searchParams.get('kind')).toBe('youtube');
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
    await expect(page.locator('[data-feeds-view="grid"][data-grid-labels="on"]')).toBeVisible();
    await expect(page.locator('.feed-tile-title', { hasText: 'Systems Channel' })).toBeVisible();
    await assertNoHorizontalOverflow(page, '/feeds?kind=youtube (default labeled grid, light)');
    await assertAccessible(page, '/feeds?kind=youtube (default labeled grid, light)');

    // Podcast kindFilter defaults to Grid (labels OFF) with unread pill + shared Edit Modal
    await page.locator('#roche-feeds-kind').selectOption('podcast');
    await expect(feedsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'false');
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
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/archive')),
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
    await page.mouse.click(dialogBox!.x + dialogBox!.width - 2, dialogBox!.y + dialogBox!.height / 2);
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
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/unarchive')),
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
      page.waitForResponse((r) => r.request().method() === 'DELETE' && r.url().includes('/api/v1/feeds/')),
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
    await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();
    await expect(page.locator('.day-heading')).toHaveCount(0);

    // Video cards keep Mark watched inside the ⋯ menu rather than an inconsistent inline Done button
    const firstYtTile = page.locator('.stream-tile').first();
    await expect(firstYtTile.locator('.stream-card-actions > button[data-item-action="done"]')).toHaveCount(0);
    await firstYtTile.locator('button[data-item-action="more"]').click();
    const ytTileMenu = firstYtTile.locator('[role="menu"]:popover-open');
    await expect(ytTileMenu).toBeVisible();
    await expect(ytTileMenu.locator('button[data-item-action="done"]')).toContainText('Mark watched');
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
      }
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
      await assertNoHorizontalOverflow(page, '/entries/<youtube> (click-to-play facade, DeArrow off)');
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
      await assertNoHorizontalOverflow(page, '/reader/<prose-embed> (active inline embed, light)');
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

    // Podcast list row keeps only Play inline; Mark finished, Play Next, and Up Next live in ⋯
    const podcastRow = page.locator('.home-stream-list .inbox-row').first();
    await expect(podcastRow.locator('.inbox-controls > button', { hasText: 'Play' })).toHaveCount(1);
    await expect(podcastRow.locator('.inbox-controls > button', { hasText: 'Play Next' })).toHaveCount(0);
    await expect(podcastRow.locator('.inbox-controls > button', { hasText: 'Up Next' })).toHaveCount(0);
    await podcastRow.locator('button[data-item-action="more"]').click();
    const podcastRowMenu = podcastRow.locator('[role="menu"]:popover-open');
    await expect(podcastRowMenu).toBeVisible();
    await expect(podcastRowMenu.locator('button[data-item-action="done"]')).toContainText('Mark finished');
    await expect(podcastRowMenu.locator('button[data-item-action="audio-play-next"]')).toContainText('Play Next');
    await expect(podcastRowMenu.locator('button[data-item-action="audio-up-next"]')).toContainText('Add to Up Next');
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
      await expect(podcastRowMenu.locator('button[data-item-action="audio-up-next"]')).toContainText(
        'Remove from Up Next',
      );
      await assertAccessible(page, '/?feed=<podcast> (list ⋯ menu open, dark)');
      await page.keyboard.press('Escape');
      await expect(podcastRowMenu).toBeHidden();
    });
    await podcastRow.locator('button[data-item-action="more"]').click();
    await expect(podcastRowMenu.locator('button[data-item-action="audio-up-next"]')).toContainText(
      'Remove from Up Next',
    );
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'DELETE' && r.url().includes('/api/v1/audio-queue/items/'),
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
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/unfinish')),
      page.locator('#roche-toast-region .roche-toast-undo').last().click(),
    ]);
    await expect(page.locator('.home-stream-list .inbox-row')).toHaveCount(1);

    await page.locator('[aria-label="Stream view mode"] [data-view-option="grid"]').click();
    await expect(page.locator('[data-stream-view="grid"][data-grid-labels="on"]')).toBeVisible();
    await expect(
      page.locator('button[aria-label="Play Episode 12: Archival Grids"]'),
    ).toBeVisible();
    await expect(
      page.locator('button[aria-label="Add Episode 12: Archival Grids to Want queue"]'),
    ).toBeVisible();
    const podcastTile = page.locator('.stream-tile').first();
    await podcastTile.locator('button[data-item-action="more"]').click();
    const podcastTileMenu = podcastTile.locator('[role="menu"]:popover-open');
    await expect(podcastTileMenu).toBeVisible();
    await expect(podcastTileMenu.locator('button[data-item-action="done"]')).toContainText('Mark finished');
    await expect(podcastTileMenu.locator('button[data-item-action="audio-play-next"]')).toContainText('Play Next');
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
    const podcastWallMenu = podcastWallTile.locator('[role="menu"]:popover-open');
    await expect(podcastWallMenu).toBeVisible();
    await expect(podcastWallMenu.locator('button[data-item-action="queue"]')).toContainText('Add to Queue');
    await expect(podcastWallMenu.locator('button[data-item-action="audio-play-next"]')).toContainText('Play Next');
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
        const narrowMenu = narrowTile.locator('[role="menu"]:popover-open');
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
        await assertNoHorizontalOverflow(page, '/?feed=<podcast> (max wall cols, 375px)');
        await assertAccessible(page, '/?feed=<podcast> (max wall cols, 375px)');

        await page.locator('[data-grid-labels-toggle]').click();
        await clearViewModeStorage(page);
      } finally {
        await page.setViewportSize(origViewport);
      }
    }
  });

  test('Connected Linked TV casts from Reader facade Play button and Search results with Play here fallback and WCAG AA compliance', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-linked-tv');
    const nowIso = new Date().toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');
    const tvFeedId = 'a11y-tv-cast-channel';
    const tvVideoSyncId = 'a11y-tv-cast-video-1';
    const tvVideoTitle = 'Linked TV Lounge Casting Walkthrough';

    await pushPeerSync(baseUrl, token, {
      peer_id: 'a11y-linked-tv-seeder',
      entries: [
        makeFeedSyncEntry({
          id: tvFeedId,
          kind: 'channel',
          sourceType: 'youtube',
          title: 'Lounge Cast Channel',
          url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCLTVCAST00000000000001',
          createdAt: nowIso,
          hlc: `${hlcMs}-0001-a11y-tv`,
        }),
        {
          id: tvVideoSyncId,
          kind: 'video',
          title: tvVideoTitle,
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
          summary: 'Self-contained YouTube video for Linked TV casting verification.',
          published_at: nowIso,
          created_at: nowIso,
          updated_at: nowIso,
          hlc: `${hlcMs}-0002-a11y-tv`,
          content: {
            content_type: 'video',
            duration: 942,
          },
          state: {
            inbox_state: 'unread',
            progress: 0.45,
            interaction_updated_at: nowIso,
            hlc: `${hlcMs}-0002-a11y-tv`,
          },
        },
      ],
      collection_entries: [
        {
          collection_id: tvFeedId,
          entry_id: tvVideoSyncId,
          added_at: nowIso,
          hlc: `${hlcMs}-0003-a11y-tv`,
        },
      ],
    });

    const lookupRes = await fetch(
      `${baseUrl}/api/v1/items/inbox?status=all&q=${encodeURIComponent(tvVideoTitle)}`,
      { headers: { Authorization: `Bearer ${token}` } },
    );
    expect(lookupRes.status).toBe(200);
    const lookupPayload = (await lookupRes.json()) as {
      items: Array<{ id: string; title: string }>;
    };
    const ytEntryId = lookupPayload.items.find((i) => i.title === tvVideoTitle)?.id ?? '';
    expect(ytEntryId).toBeTruthy();

    const castPlayPayloads: Array<{
      video_id?: string;
      item_id?: string;
      start_seconds?: number;
    }> = [];
    const castControlActions: string[] = [];
    let mockTvPlayback: {
      state: 'playing' | 'paused';
      video_id: string;
      current_time: number;
      duration: number;
    } | null = null;
    const mockTvDevice = {
      id: 'tv-a11y-1',
      name: 'Living Room TV',
      created_at: nowIso,
      updated_at: nowIso,
    };
    const releaseYtMock = await ctx.mockExternalRoute(
      page,
      (req) =>
        req.resourceType() === 'document' &&
        req.url().startsWith('https://www.youtube-nocookie.com/embed/'),
      async (route) => {
        await route.fulfill({
          status: 200,
          contentType: 'text/html',
          body: '<!doctype html><html lang="en"><body>stub player</body></html>',
        });
      },
    );
    await page.route('**/api/v1/tv/devices', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ devices: [mockTvDevice] }),
      });
    });
    await page.route('**/api/v1/tv/devices/tv-a11y-1/play', async (route) => {
      const body = route.request().postDataJSON() as {
        video_id?: string;
        item_id?: string;
        start_seconds?: number;
      };
      castPlayPayloads.push(body);
      mockTvPlayback = {
        state: 'playing',
        video_id: body.video_id ?? 'dQw4w9WgXcQ',
        current_time: body.start_seconds ?? 10,
        duration: 942,
      };
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          ok: true,
          video_id: mockTvPlayback.video_id,
          playback: mockTvPlayback,
        }),
      });
    });
    await page.route('**/api/v1/tv/devices/tv-a11y-1/status', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          online: true,
          playback: mockTvPlayback,
        }),
      });
    });
    await page.route('**/api/v1/tv/devices/tv-a11y-1/control', async (route) => {
      const body = route.request().postDataJSON() as { action?: string };
      if (body.action) castControlActions.push(body.action);
      if (body.action === 'pause' && mockTvPlayback) {
        mockTvPlayback = { ...mockTvPlayback, state: 'paused' };
      } else if (body.action === 'play' && mockTvPlayback) {
        mockTvPlayback = { ...mockTvPlayback, state: 'playing' };
      } else if (body.action === 'stop') {
        mockTvPlayback = null;
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, playback: mockTvPlayback }),
      });
    });

    try {
      await gotoAndAssertOk(page, baseUrl, '/', '/');
      await page.locator('#roche-cast-btn').click();
      const castDialog = page.locator('#roche-cast-dialog');
      await expect(castDialog).toBeVisible();
      await expect(castDialog.locator('#cast-tv-heading')).toContainText('Linked TVs');
      await expect(castDialog.locator('#cast-chromecast-heading')).toContainText('Podcast Audio');
      await assertNoHorizontalOverflow(page, 'CastModal (Linked TVs + Chromecast, light)');
      await assertAccessible(page, 'CastModal (Linked TVs + Chromecast, light)');
      await castDialog.getByRole('button', { name: 'Connect Living Room TV' }).click();
      await castDialog.locator('.js-modal-close').click();
      await expect(castDialog).not.toBeVisible();

      // Connected TV exposes Queue on Living Room TV + Details inside the Inbox row ⋯ menu
      const tvInboxRow = page.locator('.inbox-row', { hasText: tvVideoTitle }).first();
      await expect(tvInboxRow).toBeVisible();
      await tvInboxRow.locator('button[data-item-action="more"]').click();
      const tvInboxMenu = tvInboxRow.locator('[role="menu"]:popover-open');
      await expect(tvInboxMenu).toBeVisible();
      await expect(tvInboxMenu.locator('button[data-item-action="tv-queue"]')).toContainText(
        'Queue on Living Room TV',
      );
      await expect(tvInboxMenu.locator('a[data-item-action="details"]')).toContainText('Details');
      await page.keyboard.press('Escape');
      await expect(tvInboxMenu).toBeHidden();

      await gotoAndAssertOk(
        page,
        baseUrl,
        `/reader/${encodeURIComponent(ytEntryId)}`,
        `/reader/${encodeURIComponent(ytEntryId)}`,
      );
      const castFacadeBtn = page.locator('.video-facade-btn');
      await expect(castFacadeBtn).toBeVisible();
      await expect(page.locator('.video-facade-cast')).toContainText('Cast to Living Room TV');
      await assertNoHorizontalOverflow(page, '/reader/<youtube> (TV connected facade, light)');
      await assertAccessible(page, '/reader/<youtube> (TV connected facade, light)');

      await withDarkTheme(page, async () => {
        await assertAccessible(page, '/reader/<youtube> (TV connected facade, dark)');
      });

      // TV bar is not visible until casting actually starts
      await expect(page.locator('#roche-tv-bar')).toHaveCount(0);

      // Clicking main facade Play casts to TV with resume offset instead of mounting local embed
      await castFacadeBtn.click();
      await expect.poll(() => castPlayPayloads.length).toBe(1);
      expect(castPlayPayloads[0]?.video_id).toBe('dQw4w9WgXcQ');
      expect(castPlayPayloads[0]?.item_id).toBe(ytEntryId);
      expect(castPlayPayloads[0]?.start_seconds).toBe(423);
      await expect(page.locator('iframe.yt-embed-frame')).toHaveCount(0);
      await expect(page.locator('#roche-tv-bar')).toBeVisible();

      // Explicit "Play here" button pauses TV and mounts local embed at TV timestamp without disconnecting TV
      await page.locator('.video-embed-bar button', { hasText: 'Play here' }).click();
      const ytFrame = page.locator('iframe.yt-embed-frame');
      await expect(ytFrame).toBeVisible();
      await expect(ytFrame).toHaveAttribute('src', /start=423/);
      await expect.poll(() => castControlActions.includes('pause')).toBe(true);

      // Clicking "Cast to Living Room TV" while embed is mounted unmounts local iframe and casts
      await page
        .locator('.video-embed-bar button', { hasText: 'Cast to Living Room TV' })
        .click();
      await expect.poll(() => castPlayPayloads.length).toBe(2);
      await expect(page.locator('iframe.yt-embed-frame')).toHaveCount(0);

      // Search YouTube results intercept clicks to cast when TV is connected and keep Details reachable
      await gotoAndAssertOk(
        page,
        baseUrl,
        `/search?q=${encodeURIComponent(tvVideoTitle)}`,
        '/search',
      );
      await assertNoHorizontalOverflow(page, '/search (TV connected, light)');
      await assertAccessible(page, '/search (TV connected, light)');
      const searchYtLink = page.locator('#search-inbox a.result-title').first();
      await expect(searchYtLink).toBeVisible();
      await expect(searchYtLink.locator('.tv-cast-mark')).toBeVisible();
      const searchDetailsLink = page.locator('#search-inbox a.result-details-link').first();
      await expect(searchDetailsLink).toBeVisible();
      await searchYtLink.click();
      await expect.poll(() => castPlayPayloads.length).toBe(3);
      expect(castPlayPayloads[2]?.video_id).toBe('dQw4w9WgXcQ');
      expect(castPlayPayloads[2]?.item_id).toBe(ytEntryId);
      expect(new URL(page.url()).pathname).toBe('/search');

      // Clicking Details navigates into the Reader page instead of casting
      await searchDetailsLink.click();
      await page.waitForURL((u) => u.pathname === `/reader/${ytEntryId}`);

      await page.locator('#roche-tv-bar button[aria-label="Stop and close TV bar"]').click();
      await expect(page.locator('#roche-tv-bar')).toHaveCount(0);
      await page.locator('#roche-cast-btn').click();
      await expect(castDialog).toBeVisible();
      await castDialog.getByRole('button', { name: 'Disconnect Living Room TV' }).click();
      await castDialog.locator('.js-modal-close').click();
      await expect(castDialog).not.toBeVisible();
    } finally {
      await releaseYtMock();
    }
  });

  test('Artist Discography bookplate tiles, v shortcut, ShortcutsModal, and per-view Columns stepper + Labels toggle pass WCAG AA & persist', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;

    // 1. v keyboard shortcut on /lists/albums toggles grid <-> list cleanly, ignored in search
    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    const listSwitch = page.locator('[aria-label="List view mode"]');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');

    await page.keyboard.press('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'list');
    await page.keyboard.press('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');

    const searchInput = page.locator('#roche-list-search');
    await searchInput.focus();
    await page.keyboard.type('v');
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');
    await searchInput.fill('');
    await searchInput.blur();

    // 2. ShortcutsModal documents <kbd>v</kbd>, ignores v while open, and passes axe
    await page.keyboard.press('?');
    const shortcutsDialog = page.locator('#roche-shortcuts-dialog');
    await expect(shortcutsDialog).toBeVisible();
    await expect(shortcutsDialog).toContainText('Toggle List / Grid view (visual views)');
    await page.keyboard.press('v');
    await assertNoHorizontalOverflow(page, 'ShortcutsModal (light)');
    await assertAccessible(page, 'ShortcutsModal (light)');
    await shortcutsDialog.locator('.js-modal-close').click();
    await expect(shortcutsDialog).not.toBeVisible();
    await expect(listSwitch).toHaveAttribute('data-view-mode', 'grid');

    // 3. Per-view Columns stepper (- / +) + Labels toggle: visible on ALL viewports (desktop & mobile),
    //    changes tile width live, persists per-view across reload, and does NOT leak to other views
    const colsStepper = page.locator('[aria-label="List grid columns"]');
    const colsValue = colsStepper.locator('[data-grid-cols-value]');
    const colsInc = colsStepper.locator('[data-grid-cols-inc]');
    const catalogGrid = page.locator('[data-catalog-view="grid"]');
    await expect(colsStepper).toBeVisible();
    await expect(colsValue).not.toHaveAttribute('aria-label');
    await expect(page.locator('[data-grid-labels-toggle]')).toBeVisible();

    const initialCols = Number.parseInt((await colsValue.textContent())?.trim() ?? '0', 10);
    expect(initialCols).toBeGreaterThanOrEqual(1);
    const firstTile = page.locator('.catalog-tile').first();
    const initialWidth = (await firstTile.boundingBox())?.width ?? 0;

    // Increment columns -> tile shrinks & data-grid-columns updates
    await colsInc.click();
    const bumpedCols = initialCols + 1;
    await expect(colsValue).toHaveText(String(bumpedCols));
    await expect(catalogGrid).toHaveAttribute('data-grid-columns', String(bumpedCols));
    const narrowerWidth = (await firstTile.boundingBox())?.width ?? 0;
    expect(narrowerWidth).toBeGreaterThan(0);
    expect(narrowerWidth).toBeLessThan(initialWidth);
    await assertNoHorizontalOverflow(page, '/lists/albums (custom +1 columns)');
    await assertAccessible(page, '/lists/albums (custom +1 columns)');

    // Persists across page reload on /lists/albums
    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    await expect(page.locator('[data-catalog-view="grid"]')).toHaveAttribute(
      'data-grid-columns',
      String(bumpedCols),
    );
    await expect(page.locator('[data-grid-cols-value]')).toHaveText(String(bumpedCols));

    // Per-view scoping: /diary does NOT inherit /lists/albums custom columns
    await page.locator('#roche-nav a[href="/diary"]').click();
    await expect(page).toHaveURL(/\/diary/);
    await page.locator('[aria-label="Diary view mode"] [data-view-option="grid"]').click();
    await expect(page.locator('[data-diary-view="grid"]')).not.toHaveAttribute('data-grid-columns');
    await page.locator('[aria-label="Diary view mode"] [data-view-option="list"]').click();

    // Reset /lists/albums back to initial auto column count AFTER full reload -> clears data-grid-columns!
    await gotoAndAssertOk(page, baseUrl, '/lists/albums', '/lists/albums');
    await page.locator('[data-grid-cols-dec]').click();
    await expect(page.locator('[data-grid-cols-value]')).toHaveText(String(initialCols));
    await expect(page.locator('[data-catalog-view="grid"]')).not.toHaveAttribute(
      'data-grid-columns',
    );

    // Narrow 375px viewport stress test:
    // 1. Stepping 3 -> 4 in Labels OFF, toggling Labels ON (where auto is 2), then stepping -
    //    must step cleanly 4 -> 3 (never skipping 3!) and 3 -> 2 clears data-grid-columns!
    // 2. Stepping up to max allowed columns in both Labels OFF & ON has 0 overflow & WCAG AA.
    const origViewport = page.viewportSize();
    if (origViewport) {
      try {
        await page.setViewportSize({ width: 375, height: 667 });
        const narrowVal = page.locator('[data-grid-cols-value]');
        const narrowInc = page.locator('[data-grid-cols-inc]');
        const narrowDec = page.locator('[data-grid-cols-dec]');
        await expect(narrowVal).toHaveText('3');
        await narrowInc.click();
        await expect(narrowVal).toHaveText('4');

        await page.locator('[data-grid-labels-toggle]').click();
        await expect(narrowVal).toHaveText('4');
        await narrowDec.click();
        await expect(narrowVal).toHaveText('3');
        await expect(page.locator('[data-catalog-view="grid"]')).toHaveAttribute(
          'data-grid-columns',
          '3',
        );
        await narrowDec.click();
        await expect(narrowVal).toHaveText('2');
        await expect(page.locator('[data-catalog-view="grid"]')).not.toHaveAttribute(
          'data-grid-columns',
        );

        while (await narrowInc.isEnabled()) {
          await narrowInc.click();
        }
        await assertNoHorizontalOverflow(page, '/lists/albums (375px max labeled cols)');
        await assertAccessible(page, '/lists/albums (375px max labeled cols)');
        // Guard against OS font-metric differences (e.g. single-line titles on Linux vs 2-line wrap
        // on macOS): micro-density .visual-grid-title links must retain >= 24px WCAG target size.
        const microTitleMetrics = await page
          .locator('[data-catalog-view="grid"][data-tile-density="micro"] .visual-grid-title')
          .evaluateAll((els) =>
            els.map((el) => {
              const rect = el.getBoundingClientRect();
              const style = window.getComputedStyle(el);
              return {
                text: (el.textContent ?? '').trim(),
                width: rect.width,
                height: rect.height,
                minHeightPx: Number.parseFloat(style.minHeight) || 0,
              };
            }),
          );
        expect(microTitleMetrics.length).toBeGreaterThan(0);
        for (const metric of microTitleMetrics) {
          expect(metric.minHeightPx, `${metric.text} min-height`).toBeGreaterThanOrEqual(24);
          expect(metric.height, `${metric.text} height`).toBeGreaterThanOrEqual(24);
          expect(metric.width, `${metric.text} width`).toBeGreaterThanOrEqual(24);
        }

        await page.locator('[data-grid-labels-toggle]').click();
        while (await narrowInc.isEnabled()) {
          await narrowInc.click();
        }
        await assertNoHorizontalOverflow(page, '/lists/albums (375px max wall cols)');
        await assertAccessible(page, '/lists/albums (375px max wall cols)');

        await clearViewModeStorage(page);
      } finally {
        await page.setViewportSize(origViewport);
      }
    }

    // 3b. v shortcut toggles List <-> Grid on mixed Home Inbox (/) and is a no-op on /search
    await gotoAndAssertOk(page, baseUrl, '/', '/');
    const homeSwitch = page.locator('[aria-label="Stream view mode"]');
    await expect(homeSwitch).toHaveCount(1);
    await expect(homeSwitch.locator('button', { hasText: 'List' })).toHaveAttribute(
      'aria-pressed',
      'true',
    );
    await page.keyboard.press('v');
    await expect(homeSwitch.locator('button', { hasText: 'Grid' })).toHaveAttribute(
      'aria-pressed',
      'true',
    );
    await page.keyboard.press('v');
    await expect(homeSwitch.locator('button', { hasText: 'List' })).toHaveAttribute(
      'aria-pressed',
      'true',
    );
    await clearViewModeStorage(page);

    await gotoAndAssertOk(page, baseUrl, '/search?q=Design', '/search');
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveCount(0);
    await page.keyboard.press('v');
    await expect(page.locator('[aria-label="Stream view mode"]')).toHaveCount(0);

    // 4. Unified frameless editorial bookplate discography on Artist entry detail page
    await gotoAndAssertOk(page, baseUrl, '/lists/albums?view=grid&labels=1', '/lists/albums');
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

    await withDarkTheme(page, async () => {
      await assertNoHorizontalOverflow(page, 'Artist Entry discography (dark)');
      await assertAccessible(page, 'Artist Entry discography (dark)');
    });

    // 5. /lists/starred kind-scoped defaults: ?kind=album (Grid labels OFF), ?kind=podcast (Grid labels OFF),
    //    ?kind=artist (circular Grid labels ON), without leaking overrides back to /lists/starred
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
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'false');
    await expect(
      page
        .locator(
          '[data-catalog-view="grid"].visual-grid-list, [data-catalog-view="grid"] .visual-grid-list',
        )
        .first(),
    ).toHaveClass(/is-aspect-square/);
    await flushCssTransitions(page);
    await assertAccessible(page, '/lists/starred?kind=album (default wall)');

    // Override /lists/starred?kind=album labels ON and verify it does NOT leak to /lists/starred
    await page.locator('[data-grid-labels-toggle]').click();
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'true');

    // /lists/starred?kind=podcast -> image-only wall default (zero .catalog-caption underneath)
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Podcast Show/ }).click();
    await expect(page).toHaveURL(/kind=podcast/);
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="off"]')).toHaveCount(1);
    await expect(page.locator('.catalog-caption')).toHaveCount(0);
    await flushCssTransitions(page);
    await assertAccessible(page, '/lists/starred?kind=podcast (image-only wall)');

    // /lists/starred?kind=artist -> labeled Grid default with circular artist portrait frame
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Artist/ }).click();
    await expect(page).toHaveURL(/kind=artist/);
    await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute('aria-pressed', 'true');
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

  test('QueuePage Want queues support List · Grid + Labels + Columns with Finish/Remove, touch-safe cover-wall actions, & zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;
    const stamp = Date.now();
    const tempBookTitle = `Visual Queue Temp Book ${stamp}`;
    const tempWallBookTitle = `Visual Wall Temp Book ${stamp}`;

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');

    const wantSection = page.locator('section.queue-section[data-want-queue-id]', {
      hasText: 'Want to Read (Books)',
    });
    const wantSwitch = wantSection.locator('[aria-label="Want to Read (Books) view mode"]');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(page.locator('.queue-item-row').first()).toBeVisible();

    // v shortcut toggles the visible Want queue (list -> grid -> list) and ignores search input
    await page.keyboard.press('v');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'grid');
    await page.keyboard.press('v');
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'list');

    const queueSearch = page.locator('#queue-filter-input');
    await queueSearch.focus();
    await page.keyboard.type('v');
    await expect(queueSearch).toHaveValue('v');
    await queueSearch.fill('');
    await queueSearch.blur();
    await expect(wantSwitch).toHaveAttribute('data-view-mode', 'list');

    // Add disposable books to test Finish -> Rank & Remove inside labeled and wall Grid modes
    for (const title of [tempBookTitle, tempWallBookTitle]) {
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

    const tempQueueSection = page.locator('section.queue-section[data-want-queue-id]', {
      hasText: 'Want: Book',
    });
    const tempQueueSwitch = tempQueueSection.locator('[aria-label="Want: Book view mode"]');
    await wantSwitch.locator('[data-view-option="grid"]').click();
    await tempQueueSwitch.locator('[data-view-option="grid"]').click();
    await expect(page.locator('[data-queue-view="grid"][data-grid-labels="on"]').first()).toBeVisible();
    await assertNoHorizontalOverflow(page, '/queue (want labeled grid, light)');
    await assertAccessible(page, '/queue (want labeled grid, light)');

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

    // Dark mode labeled Grid + cover-wall checks
    await withDarkTheme(page, async () => {
      await assertNoHorizontalOverflow(page, '/queue (want labeled grid, dark)');
      await assertAccessible(page, '/queue (want labeled grid, dark)');

      // Toggle Labels OFF on both queues -> verify touch-safe pointer-events: none until focused
      await wantSection.locator('[data-grid-labels-toggle]').click();
      await tempQueueSection.locator('[data-grid-labels-toggle]').click();
      await expect(page.locator('[data-queue-view="grid"][data-grid-labels="off"]').first()).toBeVisible();
      const wallActions = page.locator('.want-gallery-actions').first();
      await expect(wallActions).toHaveCSS('pointer-events', 'none');
      await assertNoHorizontalOverflow(page, '/queue (want wall, dark)');
      await assertAccessible(page, '/queue (want wall, dark)');

      await page.locator('.want-gallery-cover-link').first().focus();
      await flushCssTransitions(page);
      await expect(wallActions).toHaveCSS('pointer-events', 'auto');
      await assertAccessible(page, '/queue (want wall focused, dark)');

      // Finish -> Rank focus retention + visible finished scrim when Labels are OFF
      const tempWallTile = page.locator('.want-tile.is-gallery', {
        hasText: tempWallBookTitle,
      });
      const wallFinishBtn = tempWallTile.locator('button[data-queue-action="finish"]');
      await wallFinishBtn.focus();
      await Promise.all([
        page.waitForResponse(
          (r) =>
            r.request().method() === 'POST' &&
            r.url().includes('/api/v1/catalog/want/') &&
            r.url().includes('/complete/'),
        ),
        page.keyboard.press('Enter'),
      ]);
      const wallRankBtn = tempWallTile.locator('button[data-queue-action="rank"]');
      await expect(wallRankBtn).toBeVisible();
      await expect(wallRankBtn).toBeFocused();
      await wallRankBtn.blur();
      await flushCssTransitions(page);
      await expect(tempWallTile.locator('.visual-gallery-scrim')).toHaveCSS('opacity', '1');
      await expect(tempWallTile.locator('.visual-gallery-scrim')).toContainText('Finished');
      await expect(tempWallTile.locator('.want-gallery-actions')).toHaveCSS(
        'pointer-events',
        'auto',
      );
      await assertAccessible(page, '/queue (want wall finished state, dark)');
      await tempWallTile.locator('button[data-queue-action="dismiss"]').click();
      await expect(tempWallTile).toHaveCount(0);
    });

    // Light mode wall check
    await assertNoHorizontalOverflow(page, '/queue (want wall, light)');
    await assertAccessible(page, '/queue (want wall, light)');

    // Restore Labels ON & return Want queue to default List
    await wantSection.locator('[data-grid-labels-toggle]').click();
    await wantSwitch.locator('[data-view-option="list"]').click();
    await expect(page.locator('.queue-item-row').first()).toBeVisible();
  });

  test('DiaryPage supports Month-grouped Grid with Labels ON & OFF and kind-aware aspect ratios & zero overflow', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl } = ctx.server;

    await gotoAndAssertOk(page, baseUrl, '/diary', '/diary');
    const diarySwitch = page.locator('[aria-label="Diary view mode"]');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(page.locator('.diary-entry-row').first()).toBeVisible();

    // v shortcut toggles Diary views and ignores search input
    await page.keyboard.press('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'grid');
    await page.keyboard.press('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');

    const diarySearch = page.locator('#roche-diary-search');
    await diarySearch.focus();
    await page.keyboard.type('v');
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');
    await diarySearch.fill('');
    await diarySearch.blur();

    await page.locator('[aria-label="Filter by status"] a', { hasText: 'All' }).click();
    await expect(page).toHaveURL(/status=all/);
    await flushCssTransitions(page);

    // Grid mode (labels ON): month <h3> headings + bookplate tiles + status/tier badges
    await diarySwitch.locator('[data-view-option="grid"]').click();
    const diaryGrid = page.locator('[data-diary-view="grid"][data-grid-labels="on"]');
    await expect(diaryGrid).toBeVisible();
    await expect(page.locator('h3.diary-month-head').first()).toBeVisible();
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary (labeled grid, light)');
    await assertAccessible(page, '/diary (labeled grid, light)');

    await withDarkTheme(page, async () => {
      await assertNoHorizontalOverflow(page, '/diary (labeled grid, dark)');
      await assertAccessible(page, '/diary (labeled grid, dark)');

      // Toggle Labels OFF: month-grouped borderless cover wall + sleeve fallback + dark scrim contrast
      await page.locator('[data-grid-labels-toggle]').click();
      const diaryWall = page.locator('[data-diary-view="grid"][data-grid-labels="off"]');
      await expect(diaryWall).toBeVisible();
      await expect(page.locator('.diary-month-head').first()).toBeVisible();
      await expect(page.locator('.art-sleeve').first()).toBeVisible();
      await page.locator('.diary-gallery-cover-link').first().focus();
      await flushCssTransitions(page);
      await assertNoHorizontalOverflow(page, '/diary (wall, dark)');
      await assertAccessible(page, '/diary (wall, dark)');
    });

    await assertNoHorizontalOverflow(page, '/diary (wall, light)');
    await assertAccessible(page, '/diary (wall, light)');

    // Filter Diary to Albums -> resets ?view= to diary:album default (list), then Grid + Labels OFF gives 1:1 square wall
    await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Album/ }).click();
    await expect(page).toHaveURL(/kind=album/);
    await expect(diarySwitch).toHaveAttribute('data-view-mode', 'list');
    await diarySwitch.locator('[data-view-option="grid"]').click();
    await page.locator('[data-grid-labels-toggle]').click();
    const albumWall = page.locator('[data-diary-view="grid"][data-grid-labels="off"]');
    await expect(albumWall).toHaveAttribute('data-diary-aspect', 'square');
    await expect(page.locator('.art-sleeve')).toContainText('Kind of Blue');
    await flushCssTransitions(page);
    await assertNoHorizontalOverflow(page, '/diary?status=all&kind=album (1:1 wall, light)');
    await assertAccessible(page, '/diary?status=all&kind=album (1:1 wall, light)');

    // Reset back to list
    await page.locator('[data-grid-labels-toggle]').click();
    await diarySwitch.locator('[data-view-option="list"]').click();
    expect(new URL(page.url()).searchParams.get('view')).toBeNull();
  });

  test('Multi-queue v shortcut preserves focused-queue targeting across presses & Movie/Book hero uses true 2:3 poster aspect', async ({
    page,
  }) => {
    await ctx.authenticatePage(page);
    const { baseUrl, serverBin, dataDir } = ctx.server;
    const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-phase3-regression');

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

    // Cross-stack defaults: want:book -> List; want:podcasts & want:albums -> Grid (labels OFF);
    // want:artists -> Grid (labels ON) with circular artist portrait
    await expect(booksSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(podcastsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(podcastsSection.locator('[data-queue-view="grid"][data-grid-labels="off"]')).toBeVisible();
    await expect(podcastsSection.locator('.want-caption')).toHaveCount(0);
    await expect(albumsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(albumsSection.locator('[data-queue-view="grid"][data-grid-labels="off"]')).toBeVisible();
    await expect(albumsSection.locator('.want-caption')).toHaveCount(0);
    await expect(artistsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(artistsSection.locator('[data-queue-view="grid"][data-grid-labels="on"]')).toBeVisible();
    await expect(
      artistsSection.locator('.want-tile.is-circular-artist .art-frame.is-circular').first(),
    ).toBeVisible();
    await assertNoHorizontalOverflow(page, '/queue (multi-queue defaults, light)');
    await assertAccessible(page, '/queue (multi-queue defaults, light)');

    // Focus an item inside want:podcasts and press v TWICE:
    // ONLY want:podcasts toggles grid -> list -> grid (preserving labels OFF!) while siblings stay untouched
    await podcastsSection.locator('.want-gallery-cover-link').first().focus();
    await page.keyboard.press('v');
    await expect(podcastsSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(booksSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(albumsSwitch).toHaveAttribute('data-view-mode', 'grid');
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
    await expect(podcastsSection.locator('[data-queue-view="grid"][data-grid-labels="off"]')).toBeVisible();
    await expect(booksSwitch).toHaveAttribute('data-view-mode', 'list');
    await expect(albumsSwitch).toHaveAttribute('data-view-mode', 'grid');
    await expect(artistsSwitch).toHaveAttribute('data-view-mode', 'grid');

    const activeQueueIdAfterSecond = await page.evaluate(
      () =>
        document.activeElement?.closest<HTMLElement>('[data-want-queue-id]')?.dataset.wantQueueId ??
        null,
    );
    expect(activeQueueIdAfterSecond).toBe(podcastsQueueId);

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

    await page.route(posterUrl, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'image/png',
        body: PNG_1X1,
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
