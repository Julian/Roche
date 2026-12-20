import { test, expect, type Page } from '@playwright/test';
import { seedFixtures } from './seed';
import {
  installOfflineBrowserGuard,
  startSeededRocheServer,
  type RunningRocheServer,
} from './serverHarness';

export interface RocheSuiteHandle {
  readonly server: RunningRocheServer;
  authenticatePage: (page: Page) => Promise<void>;
}

/**
 * Registers an isolated Playwright `test.describe` suite backed by a freshly seeded offline
 * `roche-server` instance, installing per-test offline browser guards, CSP violation capture,
 * uncaught `pageerror` checks, and server outbound-network log assertions.
 */
export function describeRocheA11y(
  suiteName: string,
  defineTests: (ctx: RocheSuiteHandle) => void
): void {
  test.describe(suiteName, () => {
    let running: RunningRocheServer | undefined;
    let pageErrors: string[] = [];
    let unexpectedExternalRequests: string[] = [];

    test.beforeAll(async ({ browser }) => {
      running = await startSeededRocheServer(browser, seedFixtures);
    });

    test.beforeEach(async ({ context, page }) => {
      pageErrors = [];
      unexpectedExternalRequests = [];
      await installOfflineBrowserGuard(context, running!.baseUrl, unexpectedExternalRequests);
      page.on('pageerror', (err) => {
        pageErrors.push(`pageerror: ${err.message}`);
      });
      await page.addInitScript(() => {
        (window as unknown as { __rocheCspViolations?: string[] }).__rocheCspViolations = [];
        document.addEventListener('securitypolicyviolation', (ev) => {
          (window as unknown as { __rocheCspViolations?: string[] }).__rocheCspViolations?.push(
            `${ev.violatedDirective}: ${ev.blockedURI || '(inline)'}`
          );
        });
      });
    });

    test.afterEach(async ({ context, page }, testInfo) => {
      const cspViolations = await page
        .evaluate(
          () =>
            (window as unknown as { __rocheCspViolations?: string[] }).__rocheCspViolations ?? []
        )
        .catch(() => [] as string[]);

      if (testInfo.status !== testInfo.expectedStatus && running) {
        const diag = running.formatDiagnostics();
        await testInfo.attach('roche-server-diagnostics', {
          body: diag,
          contentType: 'text/plain',
        });
        if (running.hasExited()) {
          console.error(diag);
        }
      }

      await context.unrouteAll({ behavior: 'ignoreErrors' });
      const serverOutboundViolations = running ? running.logTracker.drainNewOutboundViolations() : [];
      expect.soft(pageErrors, `Uncaught JS runtime errors in ${testInfo.title}`).toEqual([]);
      expect.soft(cspViolations, `CSP violations detected in ${testInfo.title}`).toEqual([]);
      expect
        .soft(
          unexpectedExternalRequests,
          `Unexpected outbound browser requests in ${testInfo.title}`
        )
        .toEqual([]);
      expect
        .soft(
          serverOutboundViolations,
          `Server attempted outbound network access during ${testInfo.title}:\n${serverOutboundViolations.join('\n')}`
        )
        .toEqual([]);
    });

    test.afterAll(async () => {
      await running?.stop();
      running = undefined;
    });

    const handle: RocheSuiteHandle = {
      get server() {
        if (!running) {
          throw new Error('Roche test server has not been started yet.');
        }
        return running;
      },
      authenticatePage: async (page: Page) => {
        await page.context().addCookies(handle.server.sessionCookies);
      },
    };

    defineTests(handle);
  });
}
