import { test, expect, type Page, type Request, type Route } from '@playwright/test';
import { seedFixtures } from './seed';
import {
  installOfflineBrowserGuard,
  startSeededRocheServer,
  type RunningRocheServer,
} from './serverHarness';

interface OfflineMockRoute {
  readonly request: () => Request;
  readonly fulfill: Route['fulfill'];
  readonly abort: Route['abort'];
}

interface RocheSuiteHandle {
  readonly server: RunningRocheServer;
  authenticatePage: (page: Page) => Promise<void>;
  /**
   * Atomically registers an offline `page.route` stub and exempts the exact same predicate from
   * the per-test unexpected-outbound list. `route.continue()` is intentionally omitted so stubs
   * can never reach the live network. Returns an async cleanup that unroutes before dropping the
   * exemption (and is also auto-cleaned in `afterEach`).
   */
  mockExternalRoute: (
    page: Page,
    predicate: (req: Request) => boolean,
    handler: (route: OfflineMockRoute) => Promise<void> | void,
  ) => Promise<() => Promise<void>>;
}

/**
 * Registers an isolated Playwright `test.describe` suite backed by a freshly seeded offline
 * `roche-server` instance, installing per-test offline browser guards, CSP violation capture,
 * uncaught `pageerror` checks, and server outbound-network log assertions.
 */
export function describeRocheA11y(
  suiteName: string,
  defineTests: (ctx: RocheSuiteHandle) => void,
): void {
  test.describe(suiteName, () => {
    let running: RunningRocheServer | undefined;
    let pageErrors: string[] = [];
    let cspViolations: string[] = [];
    let unexpectedExternalRequests: string[] = [];
    let allowedMockedEntries: Array<{ page: Page; predicate: (req: Request) => boolean }> = [];
    let mockedCleanups: Array<() => Promise<void>> = [];

    test.beforeAll(async ({ browser }) => {
      running = await startSeededRocheServer(browser, {
        useDefaultSeedTemplate: true,
        fallbackSeed: seedFixtures,
      });
    });

    test.beforeEach(async ({ context, page }) => {
      pageErrors = [];
      cspViolations = [];
      unexpectedExternalRequests = [];
      allowedMockedEntries = [];
      mockedCleanups = [];
      await installOfflineBrowserGuard(
        context,
        running!.baseUrl,
        unexpectedExternalRequests,
        (req) => {
          let reqPage: Page | null = null;
          try {
            reqPage = req.frame().page();
          } catch {
            return false;
          }
          return allowedMockedEntries.some(
            (entry) => entry.page === reqPage && entry.predicate(req),
          );
        },
      );
      page.on('pageerror', (err) => {
        pageErrors.push(`pageerror: ${err.message}`);
      });
      await page.exposeFunction('__rocheReportCspViolation', (violation: string) => {
        cspViolations.push(violation);
      });
      await page.addInitScript(() => {
        document.addEventListener('securitypolicyviolation', (ev) => {
          const reporter = (
            window as unknown as { __rocheReportCspViolation?: (msg: string) => void }
          ).__rocheReportCspViolation;
          reporter?.(`${ev.violatedDirective}: ${ev.blockedURI || '(inline)'}`);
        });
      });
    });

    test.afterEach(async ({ context }, testInfo) => {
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

      for (const cleanup of mockedCleanups.splice(0)) {
        await cleanup().catch(() => {});
      }
      await context.unrouteAll({ behavior: 'ignoreErrors' });
      const serverOutboundViolations = running
        ? running.logTracker.drainNewOutboundViolations()
        : [];
      expect.soft(pageErrors, `Uncaught JS runtime errors in ${testInfo.title}`).toEqual([]);
      expect.soft(cspViolations, `CSP violations detected in ${testInfo.title}`).toEqual([]);
      expect
        .soft(
          unexpectedExternalRequests,
          `Unexpected outbound browser requests in ${testInfo.title}`,
        )
        .toEqual([]);
      expect
        .soft(
          serverOutboundViolations,
          `Server attempted outbound network access during ${testInfo.title}:\n${serverOutboundViolations.join('\n')}`,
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
      mockExternalRoute: async (page, predicate, handler) => {
        const entry = { page, predicate };
        allowedMockedEntries.push(entry);
        const routeHandler = async (route: Route) => {
          if (!predicate(route.request())) {
            try {
              await route.fallback();
            } catch {
              // Ignore benign route races when a page or context closes with requests in flight.
            }
            return;
          }
          await handler({
            request: () => route.request(),
            fulfill: route.fulfill.bind(route),
            abort: route.abort.bind(route),
          });
        };
        try {
          await page.route('**/*', routeHandler);
        } catch (err) {
          allowedMockedEntries = allowedMockedEntries.filter((e) => e !== entry);
          throw err;
        }
        let cleaned = false;
        const cleanup = async () => {
          if (cleaned) return;
          cleaned = true;
          await page.unroute('**/*', routeHandler).catch(() => {});
          allowedMockedEntries = allowedMockedEntries.filter((e) => e !== entry);
        };
        mockedCleanups.push(cleanup);
        return cleanup;
      },
    };

    defineTests(handle);
  });
}
