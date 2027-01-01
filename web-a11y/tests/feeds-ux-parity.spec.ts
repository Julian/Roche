import { test, expect } from '@playwright/test';
import {
  assertAccessible,
  assertNoHorizontalOverflow,
  gotoAndAssertOk,
  withDarkTheme,
} from './fixtures/axe';
import { describeRocheA11y } from './fixtures/rocheTest';
import { makeFeedSyncEntry, pairSyncToken, PNG_1X1, pushPeerSync } from './fixtures/seed';

describeRocheA11y(
  'Roche Web Accessibility — Feeds UX Parity, OPML & Podcasting 2.0 Reader',
  (ctx) => {
    test('Feeds sort persistence, podcast subscribe auto-detect, post-subscribe visibility, untitled edit, and raw-bytes OPML import pass WCAG AA', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl } = ctx.server;

      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      await expect(page.locator('.feed-card', { hasText: 'Editorial Essays' })).toBeVisible();

      // 1. Feed sort order persists in localStorage across navigation and respects explicit ?sort= override
      const sortSelect = page.locator('#roche-feeds-sort');
      await expect(sortSelect).toHaveValue('consumed');
      await sortSelect.selectOption('subscribed');
      await expect(page).toHaveURL(/sort=subscribed/);

      await page.locator('header.masthead h1 a[href="/"]').click();
      await expect(page).toHaveURL(/\/$/);
      await page.locator('#roche-nav a[href="/feeds"]').click();
      await expect(page).toHaveURL(/\/feeds$/);
      await expect(page.locator('#roche-feeds-sort')).toHaveValue('subscribed');

      // Explicit ?sort=alphabetical takes precedence on load without clobbering saved preference
      await gotoAndAssertOk(page, baseUrl, '/feeds?sort=alphabetical', '/feeds');
      await expect(page.locator('#roche-feeds-sort')).toHaveValue('alphabetical');
      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      await expect(page.locator('#roche-feeds-sort')).toHaveValue('subscribed');

      // Reset sort back to default 'consumed'
      await page.locator('#roche-feeds-sort').selectOption('consumed');
      expect(new URL(page.url()).searchParams.get('sort')).toBeNull();

      // 2. Subscribe form auto-detects podcast URLs -> reveals Podcast Settings and reverts on regular URL
      const subUrl = page.locator('#sub-url');
      const subType = page.locator('#sub-type');
      await subUrl.fill('https://feeds.simplecast.com/54nAGcIl');
      await expect(subType).toHaveValue('podcast');
      await expect(
        page.locator('details summary', { hasText: 'Podcast Settings (optional)' }),
      ).toBeVisible();
      await subUrl.fill('https://blog.example/rss.xml');
      await expect(subType).toHaveValue('auto');
      await subUrl.fill('');

      // 3. OPML raw-bytes ISO-8859-1 upload, duplicate-only clarity, file input reset, and 400 error surface
      const opmlDetails = page.locator('details', { hasText: 'Import OPML' });
      await opmlDetails.locator('summary').click();

      // Strip `?background=true` on the OPML upload so the real offline server decodes raw ISO-8859-1
      // bytes into SQLite without attempting outbound HTTP feed polls.
      const capturedOpmlContentTypes: string[] = [];
      await page.route('**/api/v1/import/opml**', async (route) => {
        const req = route.request();
        capturedOpmlContentTypes.push(req.headers()['content-type'] ?? '');
        const u = new URL(req.url());
        u.searchParams.delete('background');
        await route.continue({ url: u.toString() });
      });

      const iso88591Xml =
        '<?xml version="1.0" encoding="ISO-8859-1"?>\n' +
        '<opml version="2.0"><body>\n' +
        '  <outline text="Caf\xe9 Journal" title="Caf\xe9 Journal" type="rss" xmlUrl="https://cafe.example/rss.xml" />\n' +
        '  <outline text="https://untitled.example/feed.xml" xmlUrl="https://untitled.example/feed.xml" />\n' +
        '</body></opml>\n';
      const iso88591Bytes = Buffer.from(iso88591Xml, 'latin1');

      const opmlFileInput = page.locator('#opml-file');
      const opmlSubmitBtn = opmlDetails.locator('button[type="submit"]');
      await opmlFileInput.setInputFiles({
        name: 'latin1-feeds.opml',
        mimeType: 'application/xml',
        buffer: iso88591Bytes,
      });
      await expect(opmlSubmitBtn).toBeEnabled();
      const [firstOpmlResp] = await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/import/opml'),
        ),
        opmlSubmitBtn.click(),
      ]);
      expect(firstOpmlResp.status()).toBe(200);
      expect(capturedOpmlContentTypes[0]).toContain('application/xml');
      await expect(page.locator('.feed-card', { hasText: 'Café Journal' })).toBeVisible();
      await expect(opmlDetails.locator('.opml-notice')).toContainText('Imported 2 new feeds');

      // Re-importing the exact same file works (file input reset in finally) & reports already subscribed
      await opmlFileInput.setInputFiles({
        name: 'latin1-feeds.opml',
        mimeType: 'application/xml',
        buffer: iso88591Bytes,
      });
      const [dupOpmlResp] = await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/import/opml'),
        ),
        opmlSubmitBtn.click(),
      ]);
      expect(dupOpmlResp.status()).toBe(200);
      await expect(opmlDetails.locator('.opml-notice')).toContainText(
        'All feeds in this OPML file are already subscribed.',
      );

      // Malformed OPML returns 400 and displays server error cleanly
      await opmlFileInput.setInputFiles({
        name: 'broken.opml',
        mimeType: 'application/xml',
        buffer: Buffer.from('not valid opml at all', 'utf8'),
      });
      const [badOpmlResp] = await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/import/opml'),
        ),
        opmlSubmitBtn.click(),
      ]);
      expect(badOpmlResp.status()).toBe(400);
      await expect(page.locator('#opml-import-error')).toBeVisible();
      await assertNoHorizontalOverflow(page, '/feeds (OPML 400 error light)');
      await assertAccessible(page, '/feeds (OPML 400 error light)');
      await withDarkTheme(page, async () => {
        await assertAccessible(page, '/feeds (OPML 400 error dark)');
      });
      await page.unroute('**/api/v1/import/opml**');

      // 4. Titled feed requires Title; untitled feed can be edited without inventing a title, and poll_interval max=1440
      const editorialCard = page.locator('.feed-card', { hasText: 'Editorial Essays' });
      await editorialCard.locator('.feed-edit-details summary').click();
      const titledInput = editorialCard.locator('input[id$="-title"]');
      expect(await titledInput.getAttribute('required')).not.toBeNull();
      expect(await titledInput.getAttribute('placeholder')).toBeNull();
      await editorialCard.locator('.feed-edit-details summary').click();

      const untitledCard = page.locator('.feed-card', { hasText: 'untitled.example' });
      await expect(untitledCard).toBeVisible();
      await untitledCard.locator('.feed-edit-details summary').click();
      const titleInput = untitledCard.locator('input[id$="-title"]');
      const pollInput = untitledCard.locator('input[id$="-poll"]');
      await expect(titleInput).toHaveValue('');
      expect(await titleInput.getAttribute('required')).toBeNull();
      await expect(titleInput).toHaveAttribute('placeholder', 'Auto-detected from feed');
      await expect(pollInput).toHaveAttribute('max', '1440');
      expect(await pollInput.getAttribute('required')).not.toBeNull();

      // Toggle Show in Inbox and save with blank title -> server keeps title === null
      await untitledCard.locator('input[id$="-show-in-inbox"]').uncheck();
      const [saveUntitledResp] = await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'PATCH' && r.url().includes('/api/v1/feeds/'),
        ),
        untitledCard.locator('button[type="submit"]', { hasText: 'Save Changes' }).click(),
      ]);
      expect(saveUntitledResp.status()).toBe(200);
      const savedUntitled = (await saveUntitledResp.json()) as { title: string | null };
      expect(savedUntitled.title).toBeNull();
      await expect(titleInput).toHaveValue('');
      await expect(untitledCard).toContainText('Hidden from inbox');

      // 4b. Legacy feed with poll_interval > 1440 clamps to 1440 without falsely marking dirty and saves cleanly
      let legacyPatchedPayload: Record<string, unknown> | null = null;
      const legacyFeed = {
        id: 'a11y-legacy-poll-feed',
        feed_type: 'rss',
        url: 'https://legacy-poll.example/rss.xml',
        site_url: 'https://legacy-poll.example',
        title: 'Legacy Interval Digest',
        description: null,
        thumbnail_url: null,
        language: null,
        poll_interval: 10080,
        last_polled: null,
        last_polled_by: null,
        last_error: null,
        last_error_by: null,
        consecutive_failures: 0,
        is_active: true,
        include_shorts: false,
        fetch_full_content: false,
        show_in_inbox: true,
        created_at: new Date().toISOString(),
        unread_count: 0,
        consumed_count: 0,
        entry_count: 0,
        latest_entry_at: null,
        auto_download_episodes: false,
        custom_playback_speed: null,
        skip_intro_secs: 0,
        skip_ending_secs: 0,
        skip_silence: null,
        volume_boost: null,
        new_episodes_action: 'inbox',
        include_filter: '',
        exclude_filter: '',
        min_duration_secs: null,
      };
      await page.route('**/api/v1/feeds/a11y-legacy-poll-feed**', async (route) => {
        if (route.request().method() === 'PATCH') {
          legacyPatchedPayload = route.request().postDataJSON() as Record<string, unknown>;
          legacyFeed.poll_interval = Number(legacyPatchedPayload.poll_interval ?? 1440);
          if (typeof legacyPatchedPayload.show_in_inbox === 'boolean') {
            legacyFeed.show_in_inbox = legacyPatchedPayload.show_in_inbox;
          }
          await route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(legacyFeed),
          });
          return;
        }
        await route.continue();
      });

      // 5. Post-subscribe clears hiding filters, shows top Open Feed banner, and highlights card in List & Grid
      const mockedNewFeed = {
        id: 'a11y-post-sub-feed',
        feed_type: 'podcast',
        url: 'https://feeds.simplecast.com/new-show',
        site_url: 'https://newshow.example',
        title: 'Fresh Subscribed Podcast',
        description: null,
        thumbnail_url: null,
        language: null,
        poll_interval: 30,
        last_polled: null,
        last_polled_by: null,
        last_error: null,
        last_error_by: null,
        consecutive_failures: 0,
        is_active: true,
        include_shorts: false,
        fetch_full_content: false,
        show_in_inbox: true,
        created_at: new Date().toISOString(),
        unread_count: 0,
        consumed_count: 0,
        entry_count: 0,
        latest_entry_at: null,
        auto_download_episodes: false,
        custom_playback_speed: null,
        skip_intro_secs: 0,
        skip_ending_secs: 0,
        skip_silence: null,
        volume_boost: null,
        new_episodes_action: 'inbox',
        include_filter: '',
        exclude_filter: '',
        min_duration_secs: null,
      };
      let includeMockedFeed = false;
      await page.route('**/api/v1/feeds?background=true', async (route) => {
        if (route.request().method() === 'POST') {
          includeMockedFeed = true;
          await route.fulfill({
            status: 201,
            contentType: 'application/json',
            body: JSON.stringify(mockedNewFeed),
          });
          return;
        }
        await route.continue();
      });
      await page.route('**/api/v1/feeds', async (route) => {
        if (route.request().method() !== 'GET') {
          await route.continue();
          return;
        }
        const resp = await route.fetch();
        const json = (await resp.json()) as {
          feeds: unknown[];
          title_plain: Record<string, string>;
          favicon_candidates: Record<string, string[]>;
        };
        json.feeds.push(legacyFeed);
        json.title_plain[legacyFeed.id] = legacyFeed.title;
        json.favicon_candidates[legacyFeed.id] = [];
        if (includeMockedFeed) {
          json.feeds.push(mockedNewFeed);
          json.title_plain[mockedNewFeed.id] = mockedNewFeed.title;
          json.favicon_candidates[mockedNewFeed.id] = [];
        }
        await route.fulfill({ response: resp, json });
      });

      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      const legacyCard = page.locator('.feed-card', { hasText: 'Legacy Interval Digest' });
      await expect(legacyCard).toBeVisible();
      await legacyCard.locator('.feed-edit-details summary').click();
      await expect(legacyCard.locator('.feed-draft-unsaved')).toHaveCount(0);
      await expect(legacyCard.locator('input[id$="-poll"]')).toHaveValue('1440');
      await legacyCard.locator('input[id$="-show-in-inbox"]').uncheck();
      await legacyCard.locator('button[type="submit"]', { hasText: 'Save Changes' }).click();
      await expect.poll(() => legacyPatchedPayload).not.toBeNull();
      expect(legacyPatchedPayload!.poll_interval).toBe(1440);
      expect(legacyPatchedPayload!.show_in_inbox).toBe(false);

      await page
        .locator('[aria-label="Feed status filter"] button', { hasText: /^Paused/ })
        .click();
      await expect(page.locator('.empty-filter')).toBeVisible();

      await subUrl.fill('https://feeds.simplecast.com/new-show');
      await page
        .locator('aside.feeds-rail button[type="submit"]', { hasText: 'Subscribe' })
        .click();

      const subscribedBanner = page.locator('.feed-subscribed-banner');
      await expect(subscribedBanner).toBeVisible();
      await expect(subscribedBanner).toContainText('Fresh Subscribed Podcast');
      await expect(subscribedBanner.locator('a', { hasText: 'Open Feed' })).toHaveAttribute(
        'href',
        /feed=a11y-post-sub-feed/,
      );
      const highlightedCard = page.locator('.feed-card.is-just-subscribed', {
        hasText: 'Fresh Subscribed Podcast',
      });
      await expect(highlightedCard).toBeVisible();
      await assertNoHorizontalOverflow(page, '/feeds (post-subscribe banner light)');
      await assertAccessible(page, '/feeds (post-subscribe banner light)');
      await withDarkTheme(page, async () => {
        await assertAccessible(page, '/feeds (post-subscribe banner dark)');
      });

      // Switching to Visual Grid preserves the newly subscribed tile highlight cleanly
      await page.locator('[aria-label="Feeds view mode"] [data-view-option="grid"]').click();
      await expect(
        page.locator('li.feed-tile.is-just-subscribed[data-feed-id="a11y-post-sub-feed"]'),
      ).toBeVisible();
      await assertNoHorizontalOverflow(page, '/feeds (post-subscribe highlight grid light)');
      await assertAccessible(page, '/feeds (post-subscribe highlight grid light)');
      await page.locator('[aria-label="Feeds view mode"] [data-view-option="list"]').click();
    });

    test('Single-feed view supports Paused banner + Resume, Poll Error banner + Retry, Refresh Feed, and in-place Feed Settings modal with inline errors & refresh', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl, serverBin, dataDir } = ctx.server;
      const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-single-feed-parity');

      const feedsRes = await fetch(`${baseUrl}/api/v1/feeds`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      expect(feedsRes.status).toBe(200);
      const { feeds } = (await feedsRes.json()) as {
        feeds: Array<{ id: string; title: string | null; url: string }>;
      };
      const editorial = feeds.find((f) => f.title === 'Editorial Essays');
      expect(editorial).toBeTruthy();

      // Pause Editorial Essays via real API and open single-feed view directly
      const archiveRes = await fetch(
        `${baseUrl}/api/v1/feeds/${encodeURIComponent(editorial!.id)}/archive`,
        {
          method: 'POST',
          headers: { Authorization: `Bearer ${token}` },
        },
      );
      expect(archiveRes.status).toBe(200);

      // Opening /feeds?edit=<pausedFeedId> directly still opens the modal on /feeds
      await gotoAndAssertOk(
        page,
        baseUrl,
        `/feeds?edit=${encodeURIComponent(editorial!.id)}`,
        '/feeds',
      );
      const pausedEditDialog = page.locator('#roche-feed-edit-dialog');
      await expect(pausedEditDialog).toBeVisible();
      await expect(pausedEditDialog).toContainText('Editorial Essays');
      await expect(pausedEditDialog.locator('button', { hasText: 'Resume' })).toBeVisible();
      await pausedEditDialog.locator('.js-modal-close').click();
      await expect(pausedEditDialog).not.toBeVisible();

      await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(editorial!.id)}`, '/');
      const pausedBanner = page.locator('.feed-paused-banner');
      await expect(pausedBanner).toBeVisible();
      await expect(pausedBanner).toContainText('Feed updates are paused');
      await expect(page.locator('.home-stream-title-group')).toContainText('Editorial Essays');
      await expect(
        page.locator('.home-stream-title-group .badge', { hasText: 'Paused' }),
      ).toBeVisible();
      await expect(
        page.locator('.inbox-toolbar-actions button', { hasText: 'Refresh Feed' }),
      ).toBeDisabled();
      const feedSettingsBtn = page.locator('.inbox-toolbar-actions button', {
        hasText: 'Feed Settings',
      });
      await expect(feedSettingsBtn).toBeVisible();
      await expect(feedSettingsBtn).toHaveAttribute('aria-haspopup', 'dialog');

      const vpWidth = page.viewportSize()?.width ?? 1280;
      if (vpWidth <= 880) {
        await expect(page.locator('#mobile-feed-select')).toHaveValue(editorial!.id);
      }

      await assertNoHorizontalOverflow(page, '/?feed=<paused> (light)');
      await assertAccessible(page, '/?feed=<paused> (light)');
      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/?feed=<paused> (dark)');
        await assertAccessible(page, '/?feed=<paused> (dark)');
      });

      // Click Resume Feed -> real unarchive clears the paused banner, restores heading focus,
      // and preserves mobile feed <select> selection
      const [unarchiveResp] = await Promise.all([
        page.waitForResponse(
          (r) =>
            r.request().method() === 'POST' &&
            r.url().includes(`/api/v1/feeds/${editorial!.id}/unarchive`),
        ),
        pausedBanner.locator('button', { hasText: 'Resume Feed' }).click(),
      ]);
      expect(unarchiveResp.status()).toBe(200);
      await expect(pausedBanner).toHaveCount(0);
      await expect(page.locator('.home-stream-title-group h2')).toBeFocused();
      if (vpWidth <= 880) {
        await expect(page.locator('#mobile-feed-select')).toHaveValue(editorial!.id);
      }
      await expect(
        page.locator('.inbox-toolbar-actions button', { hasText: 'Refresh Feed' }),
      ).toBeEnabled();

      // Switching to All on a 0-item single feed displays the dedicated empty-feed copy
      await gotoAndAssertOk(
        page,
        baseUrl,
        `/?status=all&feed=${encodeURIComponent(editorial!.id)}`,
        '/',
      );
      await expect(page.locator('p.empty')).toContainText('No items in Editorial Essays yet.');

      // Verify Poll Error banner + Retry button & in-place Feed Settings modal (intercepted so offline server does not poll)
      let refreshCalls = 0;
      let lastRefreshWasBackground: boolean | null = null;
      let mockedError: string | null =
        'HTTP 503 Service Unavailable while fetching https://editorial.example/rss.xml';
      let mockedUrl = editorial!.url;
      let mockedUnread = 0;
      let mockedEntries = 0;
      let failNextPatchWithConflict = true;

      await page.route('**/api/v1/feeds', async (route) => {
        if (route.request().method() !== 'GET') {
          await route.continue();
          return;
        }
        const resp = await route.fetch();
        const json = (await resp.json()) as {
          feeds: Array<{
            id: string;
            url: string;
            last_error: string | null;
            unread_count: number;
            entry_count: number;
          }>;
        };
        for (const f of json.feeds) {
          if (f.id === editorial!.id) {
            f.url = mockedUrl;
            f.last_error = mockedError;
            f.unread_count = mockedUnread;
            f.entry_count = mockedEntries;
          }
        }
        await route.fulfill({ response: resp, json });
      });
      let failNextForegroundRefresh = true;
      await page.route(`**/api/v1/feeds/${editorial!.id}/refresh**`, async (route) => {
        refreshCalls += 1;
        const u = new URL(route.request().url());
        lastRefreshWasBackground = u.searchParams.get('background') === 'true';
        if (!lastRefreshWasBackground && failNextForegroundRefresh) {
          failNextForegroundRefresh = false;
          mockedError = 'Upstream server returned HTTP 502 Bad Gateway';
          await route.fulfill({
            status: 502,
            contentType: 'application/problem+json',
            body: JSON.stringify({
              type: 'urn:roche:problem:bad-gateway',
              title: 'Bad Gateway',
              status: 502,
              detail: 'Failed to refresh feed: Upstream server returned HTTP 502 Bad Gateway',
            }),
          });
          return;
        }
        if (!lastRefreshWasBackground) {
          mockedError = null;
          mockedUnread = 1;
          mockedEntries = 1;
        }
        const feedsSnapshot = await fetch(`${baseUrl}/api/v1/feeds`, {
          headers: { Authorization: `Bearer ${token}` },
        });
        const listJson = (await feedsSnapshot.json()) as {
          feeds: Array<Record<string, unknown>>;
        };
        const baseFeed = listJson.feeds.find((f) => f.id === editorial!.id) ?? {
          id: editorial!.id,
        };
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            ...baseFeed,
            url: mockedUrl,
            last_error: mockedError,
            unread_count: mockedUnread,
            entry_count: mockedEntries,
          }),
        });
      });
      await page.route(
        (u) => u.pathname === `/api/v1/feeds/${editorial!.id}`,
        async (route) => {
          const reqUrl = new URL(route.request().url());
          if (
            route.request().method() !== 'PATCH' ||
            reqUrl.searchParams.get('background') !== 'true'
          ) {
            await route.fallback();
            return;
          }
          const body = route.request().postDataJSON() as { url?: string };
          if (failNextPatchWithConflict) {
            failNextPatchWithConflict = false;
            await route.fulfill({
              status: 409,
              contentType: 'application/problem+json',
              body: JSON.stringify({
                type: 'urn:roche:problem:conflict',
                title: 'Conflict',
                status: 409,
                detail: `Another feed ('Duplicate Essays', paused) already uses '${body.url ?? ''}'`,
              }),
            });
            return;
          }
          mockedUrl = body.url ?? mockedUrl;
          mockedError = null;
          const feedsSnapshot = await fetch(`${baseUrl}/api/v1/feeds`, {
            headers: { Authorization: `Bearer ${token}` },
          });
          const listJson = (await feedsSnapshot.json()) as {
            feeds: Array<Record<string, unknown>>;
          };
          const baseFeed = listJson.feeds.find((f) => f.id === editorial!.id) ?? {
            id: editorial!.id,
          };
          await route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({
              ...baseFeed,
              url: mockedUrl,
              last_error: null,
              consecutive_failures: 0,
              unread_count: mockedUnread,
              entry_count: mockedEntries,
            }),
          });
        },
      );

      await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(editorial!.id)}`, '/');
      const errorBanner = page.locator('.feed-error-banner');
      await expect(errorBanner).toBeVisible();
      await expect(errorBanner).toContainText('HTTP 503 Service Unavailable');
      await assertNoHorizontalOverflow(page, '/?feed=<error> (light)');
      await assertAccessible(page, '/?feed=<error> (light)');
      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/?feed=<error> (dark)');
        await assertAccessible(page, '/?feed=<error> (dark)');
      });

      await errorBanner.locator('button', { hasText: 'Retry' }).click();
      await expect.poll(() => refreshCalls).toBe(1);
      expect(lastRefreshWasBackground).toBe(true);

      // Clicking Feed Settings opens the modal IN PLACE without navigating away from /?feed=<id>
      await feedSettingsBtn.click();
      const editDialog = page.locator('#roche-feed-edit-dialog');
      await expect(editDialog).toBeVisible();
      await expect(editDialog).toContainText('Editorial Essays');
      expect(new URL(page.url()).pathname).toBe('/');
      expect(new URL(page.url()).searchParams.get('feed')).toBe(editorial!.id);
      await expect(editDialog.locator('a', { hasText: 'Open Stream' })).toHaveCount(0);

      // Editing Feed URL and clicking Refresh before saving warns inline instead of silently polling the old URL
      const urlInput = editDialog.locator('input[id$="-url"]');
      await urlInput.fill('https://editorial.example/updated-feed.xml');
      await editDialog.locator('.feed-modal-actions button', { hasText: 'Refresh' }).click();
      await expect(editDialog.locator('.feed-modal-feedback[role="alert"]')).toContainText(
        'Save changes first to refresh the updated URL.',
      );
      expect(refreshCalls).toBe(1);

      // Failing Save Changes surfaces the server error inline inside the modal while preserving the draft
      await editDialog.locator('button[type="submit"]', { hasText: 'Save Changes' }).click();
      const inlineSaveErr = editDialog.locator('.feed-form-error[role="alert"]');
      await expect(inlineSaveErr).toBeVisible();
      await expect(inlineSaveErr).toContainText("Another feed ('Duplicate Essays', paused)");
      await expect(urlInput).toHaveValue('https://editorial.example/updated-feed.xml');
      await assertNoHorizontalOverflow(page, '/?feed=<id> modal inline error (light)');
      await assertAccessible(page, '/?feed=<id> modal inline error (light)');

      // Succeeding Save Changes updates the feed in place, closes modal, stays on /?feed=<id>, and clears error banner
      await editDialog.locator('button[type="submit"]', { hasText: 'Save Changes' }).click();
      await expect(editDialog).not.toBeVisible();
      expect(new URL(page.url()).pathname).toBe('/');
      expect(new URL(page.url()).searchParams.get('feed')).toBe(editorial!.id);
      await expect(errorBanner).toHaveCount(0);

      // Reopening Feed Settings and clicking Refresh surfaces foreground HTTP 502 error inline,
      // then succeeds on retry with live inline status & count update
      await feedSettingsBtn.click();
      await expect(editDialog).toBeVisible();
      await expect(urlInput).toHaveValue('https://editorial.example/updated-feed.xml');
      await editDialog.locator('.feed-modal-actions button', { hasText: 'Refresh' }).click();
      await expect.poll(() => refreshCalls).toBe(2);
      expect(lastRefreshWasBackground).toBe(false);
      await expect(editDialog.locator('.feed-modal-feedback[role="alert"]')).toContainText(
        'HTTP 502 Bad Gateway',
      );
      await expect(editDialog.locator('.feed-modal-error')).toContainText('HTTP 502 Bad Gateway');

      await editDialog.locator('.feed-modal-actions button', { hasText: 'Refresh' }).click();
      await expect.poll(() => refreshCalls).toBe(3);
      expect(lastRefreshWasBackground).toBe(false);
      await expect(editDialog.locator('.feed-modal-feedback[role="status"]')).toContainText(
        'Refreshed — 1 new item',
      );
      await expect(editDialog.locator('.feed-modal-summary')).toContainText('1 new');

      // Collapsed <details> validation reveal: switching to Podcast shows collapsed Episode Filters;
      // setting an out-of-range Minimum Duration while collapsed and submitting auto-opens it
      await editDialog.locator('select[id$="-type"]').selectOption('podcast');
      const filtersDetails = editDialog.locator('details.podcast-filters-details');
      await expect(filtersDetails).toBeVisible();
      await expect(filtersDetails).not.toHaveAttribute('open', '');
      await filtersDetails.locator('input[id$="-min-duration"]').evaluate((el) => {
        const input = el as HTMLInputElement;
        input.value = '999999';
        input.dispatchEvent(new Event('input', { bubbles: true }));
      });
      await editDialog.locator('button[type="submit"]', { hasText: 'Save Changes' }).click();
      await expect(filtersDetails).toHaveAttribute('open', '');

      // Closing dirty podcast modal prompts Discard and restores focus cleanly
      await editDialog.locator('.js-modal-close').click();
      const dirtyConfirm = page.locator('#roche-confirm-dialog');
      await expect(dirtyConfirm).toBeVisible();
      await dirtyConfirm.locator('button', { hasText: 'Discard' }).click();
      await expect(editDialog).not.toBeVisible();
      await expect(feedSettingsBtn).toBeFocused();

      // Verify inline modal error & status states pass WCAG AA in dark theme too
      await withDarkTheme(page, async () => {
        await feedSettingsBtn.click();
        await expect(editDialog).toBeVisible();
        await urlInput.fill('https://editorial.example/another-url.xml');
        await editDialog.locator('.feed-modal-actions button', { hasText: 'Refresh' }).click();
        await expect(editDialog.locator('.feed-modal-feedback[role="alert"]')).toContainText(
          'Save changes first to refresh the updated URL.',
        );
        await assertNoHorizontalOverflow(page, '/?feed=<id> modal inline error (dark)');
        await assertAccessible(page, '/?feed=<id> modal inline error (dark)');
        await editDialog.locator('.js-modal-close').click();
        const confirmDialog = page.locator('#roche-confirm-dialog');
        await expect(confirmDialog).toBeVisible();
        await confirmDialog.locator('button', { hasText: 'Discard' }).click();
        await expect(editDialog).not.toBeVisible();
      });
    });

    test('Podcasting 2.0 Transcript link and JSON Chapters render accessibly in Web Reader (light & dark)', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl, serverBin, dataDir } = ctx.server;
      const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-podcast2-seeder');

      const nowIso = new Date().toISOString();
      const hlcMs = String(Date.now()).padStart(15, '0');
      const podFeedId = 'a11y-pod2-feed';
      const podEpId = 'a11y-pod2-ep-1';
      const epTitle = 'Podcasting 2.0 Transcripts and Chapters';

      await pushPeerSync(baseUrl, token, {
        peer_id: 'a11y-podcast2-seeder',
        entries: [
          makeFeedSyncEntry({
            id: podFeedId,
            kind: 'podcast',
            sourceType: 'podcast',
            title: 'Open Podcast Lab',
            url: 'https://podlab.example/feed.xml',
            createdAt: nowIso,
            hlc: `${hlcMs}-0001-pod2`,
          }),
          {
            id: podEpId,
            kind: 'podcast_episode',
            title: epTitle,
            url: 'https://podlab.example/episodes/42',
            summary: 'Exploring open podcasting standards.',
            published_at: nowIso,
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${hlcMs}-0002-pod2`,
            metadata: {
              podcastindex_transcript_url: 'https://transcripts.podlab.example/ep42.vtt',
              chapters: [
                { title: 'Introduction', start_ms: 0 },
                {
                  title: 'JSON Chapters Spec',
                  start_ms: 185_000,
                  link: 'https://podcastindex.org/namespace/1.0#chapters',
                  image_url: 'https://cdn.podlab.example/chapter-art.png',
                },
              ],
            },
            content: {
              content_type: 'audio',
              audio_url: 'https://cdn.podlab.example/ep42.mp3',
              duration: 1420,
            },
            state: {
              inbox_state: 'unread',
              progress: 0.0,
              interaction_updated_at: nowIso,
              hlc: `${hlcMs}-0002-pod2`,
            },
          },
        ],
        collection_entries: [
          {
            collection_id: podFeedId,
            entry_id: podEpId,
            added_at: nowIso,
            hlc: `${hlcMs}-0003-pod2`,
          },
        ],
      });

      const lookupRes = await fetch(
        `${baseUrl}/api/v1/items/inbox?status=all&search=${encodeURIComponent(epTitle)}`,
        { headers: { Authorization: `Bearer ${token}` } },
      );
      expect(lookupRes.status).toBe(200);
      const lookupJson = (await lookupRes.json()) as {
        items: Array<{ id: string; title: string }>;
      };
      const resolvedEpId = lookupJson.items.find((i) => i.title === epTitle)?.id ?? '';
      expect(resolvedEpId).toBeTruthy();

      const releaseChapterArtMock = await ctx.mockExternalRoute(
        page,
        (req) => req.url() === 'https://cdn.podlab.example/chapter-art.png',
        async (route) => {
          await route.fulfill({
            status: 200,
            contentType: 'image/png',
            body: PNG_1X1,
          });
        },
      );
      try {
        await gotoAndAssertOk(
          page,
          baseUrl,
          `/reader/${encodeURIComponent(resolvedEpId)}`,
          `/reader/${encodeURIComponent(resolvedEpId)}`,
        );

        const transcriptLink = page.locator('a.reader-transcript-link');
        await expect(transcriptLink).toBeVisible();
        await expect(transcriptLink).toContainText('Transcript');
        await expect(transcriptLink).toHaveAttribute(
          'href',
          'https://transcripts.podlab.example/ep42.vtt',
        );
        await expect(transcriptLink).toHaveAttribute('target', '_blank');
        await expect(transcriptLink).toHaveAttribute('rel', 'noopener noreferrer');

        const chaptersSection = page.locator('section.episode-chapters');
        await expect(chaptersSection).toBeVisible();
        await expect(chaptersSection).toContainText('Introduction');
        await expect(chaptersSection).toContainText('3:05');
        await expect(chaptersSection).toContainText('JSON Chapters Spec');
        await expect(chaptersSection.locator('a.chapter-ext-link')).toHaveAttribute(
          'href',
          'https://podcastindex.org/namespace/1.0#chapters',
        );
        await expect(
          chaptersSection.locator(
            'li.chapter-row.has-thumb img[src="https://cdn.podlab.example/chapter-art.png"]',
          ),
        ).toBeVisible();

        await assertNoHorizontalOverflow(page, '/reader/<podcast2> (light)');
        await assertAccessible(page, '/reader/<podcast2> (light)');
        await withDarkTheme(page, async () => {
          await assertNoHorizontalOverflow(page, '/reader/<podcast2> (dark)');
          await assertAccessible(page, '/reader/<podcast2> (dark)');
        });
      } finally {
        await releaseChapterArtMock();
      }
    });

    test('Finished podcasts are hidden by default, accessible via Finished filter & health card, and reappear on new episode (light & dark)', async ({
      page,
    }) => {
      await ctx.authenticatePage(page);
      const { baseUrl, serverBin, dataDir } = ctx.server;
      const token = await pairSyncToken(serverBin, dataDir, baseUrl, 'a11y-finished-pod-seeder');

      const nowIso = new Date().toISOString();
      const hlcMs = String(Date.now()).padStart(15, '0');
      const podFeedId = 'a11y-finished-pod-feed';
      const ep1Id = 'a11y-finished-pod-ep-1';

      await pushPeerSync(baseUrl, token, {
        peer_id: 'a11y-finished-pod-seeder',
        entries: [
          makeFeedSyncEntry({
            id: podFeedId,
            kind: 'podcast',
            sourceType: 'podcast',
            title: 'Finished History Series',
            url: 'https://finished-series.example/feed.xml',
            createdAt: nowIso,
            hlc: `${hlcMs}-0001-finpod`,
          }),
          {
            id: ep1Id,
            kind: 'podcast_episode',
            title: 'Finale Episode',
            url: 'https://finished-series.example/ep/1',
            summary: 'The final chapter.',
            published_at: nowIso,
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${hlcMs}-0002-finpod`,
            content: {
              content_type: 'audio',
              audio_url: 'https://cdn.finished-series.example/ep1.mp3',
              duration: 1800,
            },
            state: {
              inbox_state: 'dismissed',
              progress: 1.0,
              read_at: nowIso,
              interaction_updated_at: nowIso,
              hlc: `${hlcMs}-0002-finpod`,
            },
          },
        ],
        collection_entries: [
          {
            collection_id: podFeedId,
            entry_id: ep1Id,
            added_at: nowIso,
            hlc: `${hlcMs}-0003-finpod`,
          },
        ],
        consumption_log: [
          {
            id: 'a11y-finished-pod-log-1',
            entry_id: ep1Id,
            ts: nowIso,
            status: 'consumed',
            created_at: nowIso,
            hlc: `${hlcMs}-0004-finpod`,
          },
        ],
      });

      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      await expect(page.locator('.feed-card', { hasText: 'Editorial Essays' })).toBeVisible();
      await expect(page.locator('.feed-card', { hasText: 'Finished History Series' })).toHaveCount(
        0,
      );

      const finishedPill = page.locator('[aria-label="Feed status filter"] button', {
        hasText: /^Finished \(1\)$/,
      });
      await expect(finishedPill).toBeVisible();
      await expect(page.locator('.health-stats.has-finished')).toBeVisible();
      await expect(
        page.locator('.health-stats.has-finished .health-stat', { hasText: 'Finished' }),
      ).toContainText('1');

      // Switching to Finished while an incompatible non-podcast kind (RSS) is active resets kind to All
      const kindSelect = page.locator('#roche-feeds-kind');
      await kindSelect.selectOption('rss');
      await expect(kindSelect).toHaveValue('rss');
      await finishedPill.click();
      await expect(page).toHaveURL(/status=finished/);
      expect(new URL(page.url()).searchParams.get('kind')).toBeNull();
      await expect(kindSelect).toHaveValue('all');
      await expect(
        page.locator('.feed-card', { hasText: 'Finished History Series' }),
      ).toBeVisible();

      // Return to default All view to verify search hint & empty-state CTA
      await page
        .locator('[aria-label="Feed status filter"] button', { hasText: /^All \(/ })
        .click();

      // Non-empty search hint appears when query matches both ongoing and hidden finished podcast
      const searchInput = page.locator('#roche-feeds-search');
      await searchInput.fill('e');
      await expect(page.locator('.feeds-hidden-finished-hint')).toBeVisible();
      await expect(page.locator('.feeds-hidden-finished-hint')).toContainText(
        '1 finished podcast also matches',
      );

      // Search matching only the hidden finished podcast shows tailored empty state + View finished CTA
      await searchInput.fill('History');
      await expect(page.locator('.empty-filter')).toContainText('No visible feeds matched');
      await expect(page.locator('.empty-filter')).toContainText('1 finished podcast matches');
      await page.locator('.empty-filter button', { hasText: 'View finished (1)' }).click();
      await expect(page).toHaveURL(/status=finished/);
      const finishedCard = page.locator('.feed-card', { hasText: 'Finished History Series' });
      await expect(finishedCard).toBeVisible();
      await expect(finishedCard.locator('.badge-finished')).toHaveText('Finished');

      await searchInput.fill('');
      await assertNoHorizontalOverflow(page, '/feeds?status=finished (list light)');
      await assertAccessible(page, '/feeds?status=finished (list light)');
      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/feeds?status=finished (list dark)');
        await assertAccessible(page, '/feeds?status=finished (list dark)');
      });

      // Visual Grid, Gallery wall (labels=off) & Edit Modal show Finished indicators cleanly
      await page.locator('[aria-label="Feeds view mode"] [data-view-option="grid"]').click();
      await expect(page.locator('li.feed-tile .badge-finished')).toHaveText('Finished');
      await assertNoHorizontalOverflow(page, '/feeds?status=finished (grid light)');
      await assertAccessible(page, '/feeds?status=finished (grid light)');

      await page.locator('[data-grid-labels-toggle="on"]').click();
      await expect(page.locator('li.feed-tile .feed-gallery-finished')).toHaveText('Finished');
      await assertNoHorizontalOverflow(page, '/feeds?status=finished (gallery light)');
      await assertAccessible(page, '/feeds?status=finished (gallery light)');
      await withDarkTheme(page, async () => {
        await assertNoHorizontalOverflow(page, '/feeds?status=finished (gallery dark)');
        await assertAccessible(page, '/feeds?status=finished (gallery dark)');
      });
      await page.locator('[data-grid-labels-toggle="off"]').click();

      await page.locator('li.feed-tile .feed-tile-settings-btn').click();
      const editDialog = page.locator('#roche-feed-edit-dialog');
      await expect(editDialog).toBeVisible();
      await expect(editDialog.locator('.feed-modal-summary .badge-finished')).toHaveText(
        'Finished',
      );
      await editDialog.locator('.js-modal-close').click();
      await page.locator('[aria-label="Feeds view mode"] [data-view-option="list"]').click();

      // Look up the server's canonical deterministic feed ID assigned during peer sync
      const feedsLookupRes = await fetch(`${baseUrl}/api/v1/feeds`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      expect(feedsLookupRes.status).toBe(200);
      const { feeds: syncedFeeds } = (await feedsLookupRes.json()) as {
        feeds: Array<{ id: string; title: string | null }>;
      };
      const resolvedPodFeedId =
        syncedFeeds.find((f) => f.title === 'Finished History Series')?.id ?? '';
      expect(resolvedPodFeedId).toBeTruthy();

      // New episode arrives -> podcast immediately reappears in default All view and is no longer finished
      const ep2Id = 'a11y-finished-pod-ep-2';
      const nextHlcMs = String(Date.now() + 1000).padStart(15, '0');
      await pushPeerSync(baseUrl, token, {
        peer_id: 'a11y-finished-pod-seeder',
        entries: [
          {
            id: ep2Id,
            kind: 'podcast_episode',
            title: 'Bonus Return Episode',
            url: 'https://finished-series.example/ep/2',
            summary: 'A surprise new release.',
            published_at: nowIso,
            created_at: nowIso,
            updated_at: nowIso,
            hlc: `${nextHlcMs}-0001-finpod`,
            content: {
              content_type: 'audio',
              audio_url: 'https://cdn.finished-series.example/ep2.mp3',
              duration: 1200,
            },
            state: {
              inbox_state: 'unread',
              progress: 0.0,
              interaction_updated_at: nowIso,
              hlc: `${nextHlcMs}-0001-finpod`,
            },
          },
        ],
        collection_entries: [
          {
            collection_id: resolvedPodFeedId,
            entry_id: ep2Id,
            added_at: nowIso,
            hlc: `${nextHlcMs}-0002-finpod`,
          },
        ],
      });

      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      const reappearedCard = page.locator('.feed-card', { hasText: 'Finished History Series' });
      await expect(reappearedCard).toBeVisible();
      await expect(reappearedCard.locator('.badge-finished')).toHaveCount(0);
      await expect(reappearedCard.locator('.list-count-badge')).toContainText('1 new');
      await expect(finishedPill).toHaveCount(0);
    });
  },
);
