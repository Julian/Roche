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
import { makeFeedSyncEntry, pairSyncToken, PNG_1X1, pushPeerSync } from './fixtures/seed';

describeRocheA11y(
  'Roche Web Accessibility — Visual Surfaces, Shortcuts & Linked TV Casting',
  (ctx) => {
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
        const tvInboxMenu = page.locator('[role="menu"][data-state="open"]');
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

        // Clicking "Cast to Living Room TV" while embed is mounted unmounts local iframe and
        // seeks + resumes the already-paused same video on TV without creating a duplicate session.
        await page
          .locator('.video-embed-bar button', { hasText: 'Cast to Living Room TV' })
          .click();
        await expect.poll(() => castControlActions.includes('seek')).toBe(true);
        await expect.poll(() => castControlActions.includes('play')).toBe(true);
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
        // Same video is already active on TV: pre-flight guard keeps it playing without restarting
        // and stays on /search.
        await expect(page.locator('#roche-tv-bar')).toBeVisible();
        expect(castPlayPayloads.length).toBe(1);
        expect(new URL(page.url()).pathname).toBe('/search');

        // Clicking Details navigates into the Reader page instead of casting
        await searchDetailsLink.click();
        await page.waitForURL((u) => u.pathname === `/reader/${ytEntryId}`);

        await page.locator('#roche-tv-bar button[aria-label="Stop TV playback"]').click();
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
      await expect(page.locator('[data-diary-view="grid"]')).not.toHaveAttribute(
        'data-grid-columns',
      );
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
          page.waitForResponse(
            (r) => r.request().method() === 'POST' && r.url().includes('/starred/'),
          ),
          starBtnArtist.click(),
        ]);
      }

      await kindOfBlueLink.click();
      await expect(page).toHaveURL(/\/entries\//);
      const starBtnAlbum = page.locator('.entry-actions button', { hasText: /\bStar(red)?\b/ });
      await expect(starBtnAlbum).toBeVisible();
      if ((await starBtnAlbum.getAttribute('aria-pressed')) !== 'true') {
        await Promise.all([
          page.waitForResponse(
            (r) => r.request().method() === 'POST' && r.url().includes('/starred/'),
          ),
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

      await gotoAndAssertOk(
        page,
        baseUrl,
        '/lists/design-classics?view=list',
        '/lists/design-classics',
      );
      await page
        .locator('table.ranked a', { hasText: 'The Design of Everyday Things' })
        .first()
        .click();
      await expect(page).toHaveURL(/\/entries\//);
      const starBtnBook = page.locator('.entry-actions button', { hasText: /\bStar(red)?\b/ });
      await expect(starBtnBook).toBeVisible();
      if ((await starBtnBook.getAttribute('aria-pressed')) !== 'true') {
        await Promise.all([
          page.waitForResponse(
            (r) => r.request().method() === 'POST' && r.url().includes('/starred/'),
          ),
          starBtnBook.click(),
        ]);
      }

      await gotoAndAssertOk(page, baseUrl, '/lists/starred', '/lists/starred');
      // Starred never shows cross-type global ranking controls even with 4+ mixed-kind starred items
      await expect(page.locator('a[href^="/rank/"]')).toHaveCount(0);
      await expect(page.locator('aside.lists-rail h3', { hasText: 'Ranking' })).toHaveCount(0);
      await expect(
        page.locator('aside.lists-rail h3', { hasText: 'Tier Distribution' }),
      ).toHaveCount(0);
      const starredSwitch = page.locator('[aria-label="List view mode"]');
      await expect(starredSwitch).toHaveAttribute('data-view-mode', 'list');
      await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Album/ }).click();
      await expect(page).toHaveURL(/kind=album/);
      await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'false',
      );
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
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'true',
      );

      // /lists/starred?kind=podcast -> image-only wall default (zero .catalog-caption underneath)
      await page
        .locator('[aria-label="Filter by media type"] a', { hasText: /^Podcast Show/ })
        .click();
      await expect(page).toHaveURL(/kind=podcast/);
      await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-catalog-view="grid"][data-grid-labels="off"]')).toHaveCount(
        1,
      );
      await expect(page.locator('.catalog-caption')).toHaveCount(0);
      await flushCssTransitions(page);
      await assertAccessible(page, '/lists/starred?kind=podcast (image-only wall)');

      // /lists/starred?kind=artist -> labeled Grid default with circular artist portrait frame
      await page.locator('[aria-label="Filter by media type"] a', { hasText: /^Artist/ }).click();
      await expect(page).toHaveURL(/kind=artist/);
      await expect(starredSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-grid-labels-toggle]')).toHaveAttribute(
        'aria-pressed',
        'true',
      );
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

    test('Unified QueuePage supports List · Grid + Labels + Columns with Finish/Remove, touch-safe cover-wall actions, & zero overflow', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl } = ctx.server;
      const stamp = Date.now();
      const tempBookTitle = `Visual Queue Temp Book ${stamp}`;
      const tempWallBookTitle = `Visual Wall Temp Book ${stamp}`;

      await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');

      await expect(page.locator('.queue-pill-strip')).toHaveCount(0);
      await expect(page.locator('[data-want-queue-id]')).toHaveCount(0);
      const queueSwitch = page.locator('[aria-label="Queue view mode"]');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'list');
      await expect(page.locator('.queue-item-row').first()).toBeVisible();

      // v shortcut toggles the unified Queue (list -> grid -> list) and ignores search input
      await page.keyboard.press('v');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'grid');
      await page.keyboard.press('v');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'list');

      const queueSearch = page.locator('#queue-filter-input');
      await queueSearch.focus();
      await page.keyboard.type('v');
      await expect(queueSearch).toHaveValue('v');
      await queueSearch.fill('');
      await queueSearch.blur();
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'list');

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

      await queueSwitch.locator('[data-view-option="grid"]').click();
      await expect(page.locator('[data-queue-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await assertNoHorizontalOverflow(page, '/queue (labeled grid, light)');
      await assertAccessible(page, '/queue (labeled grid, light)');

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
        await assertNoHorizontalOverflow(page, '/queue (labeled grid, dark)');
        await assertAccessible(page, '/queue (labeled grid, dark)');

        // Toggle Labels OFF -> verify touch-safe pointer-events: none until focused
        await page.locator('[data-grid-labels-toggle]').click();
        await expect(
          page.locator('[data-queue-view="grid"][data-grid-labels="off"]'),
        ).toBeVisible();
        const wallActions = page.locator('.want-gallery-actions').first();
        await expect(wallActions).toHaveCSS('pointer-events', 'none');
        await assertNoHorizontalOverflow(page, '/queue (wall, dark)');
        await assertAccessible(page, '/queue (wall, dark)');

        await page.locator('.want-gallery-cover-link').first().focus();
        await flushCssTransitions(page);
        await expect(wallActions).toHaveCSS('pointer-events', 'auto');
        await assertAccessible(page, '/queue (wall focused, dark)');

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
        await assertAccessible(page, '/queue (wall finished state, dark)');
        await tempWallTile.locator('button[data-queue-action="dismiss"]').click();
        await expect(tempWallTile).toHaveCount(0);
      });

      // Light mode wall check
      await assertNoHorizontalOverflow(page, '/queue (wall, light)');
      await assertAccessible(page, '/queue (wall, light)');

      // Restore Labels ON & return Queue to default List
      await page.locator('[data-grid-labels-toggle]').click();
      await queueSwitch.locator('[data-view-option="list"]').click();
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

    test('Kind-scoped Queue view defaults apply per selected Type & Movie/Book hero uses true 2:3 poster aspect', async ({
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
      const queueSwitch = page.locator('[aria-label="Queue view mode"]');
      const kindSelect = page.locator('#queue-kind');
      await expect(kindSelect).toBeVisible();

      // Mixed All Queue defaults to List with all kinds visible in one unified list
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'list');
      await expect(page.locator('.queue-item-row', { hasText: 'Architecture FM' })).toBeVisible();
      await expect(page.locator('.queue-item-row', { hasText: 'In a Silent Way' })).toBeVisible();
      await expect(page.locator('.queue-item-row', { hasText: 'Bill Evans' })).toBeVisible();
      await assertNoHorizontalOverflow(page, '/queue (mixed unified list, light)');
      await assertAccessible(page, '/queue (mixed unified list, light)');

      // Filtering to Podcast Show defaults to Grid (labels OFF) and v shortcut preserves labels OFF
      await kindSelect.selectOption('podcast');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-queue-view="grid"][data-grid-labels="off"]')).toBeVisible();
      await expect(page.locator('.want-caption')).toHaveCount(0);
      await page.locator('.want-gallery-cover-link').first().focus();
      await page.keyboard.press('v');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'list');
      await page.keyboard.press('v');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-queue-view="grid"][data-grid-labels="off"]')).toBeVisible();

      // Filtering to Album defaults to Grid (labels OFF)
      await kindSelect.selectOption('album');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-queue-view="grid"][data-grid-labels="off"]')).toBeVisible();
      await expect(page.locator('.want-caption')).toHaveCount(0);

      // Filtering to Artist defaults to Grid (labels ON) with circular artist portrait frame
      await kindSelect.selectOption('artist');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'grid');
      await expect(page.locator('[data-queue-view="grid"][data-grid-labels="on"]')).toBeVisible();
      await expect(
        page.locator('.want-tile.is-circular-artist .art-frame.is-circular').first(),
      ).toBeVisible();
      await assertNoHorizontalOverflow(page, '/queue?kind=artist (circular grid, light)');
      await assertAccessible(page, '/queue?kind=artist (circular grid, light)');

      // Returning to All types restores List default
      await kindSelect.selectOption('all');
      await expect(queueSwitch).toHaveAttribute('data-view-mode', 'list');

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
  },
);
