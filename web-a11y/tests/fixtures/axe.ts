import { expect, type Page } from '@playwright/test';
import { AxeBuilder } from '@axe-core/playwright';

const WCAG_TAGS = [
  'wcag2a',
  'wcag2aa',
  'wcag21a',
  'wcag21aa',
  'wcag22aa',
  'best-practice',
];

export async function flushCssTransitions(page: Page): Promise<void> {
  await page.evaluate(
    () =>
      new Promise<void>((resolve) => {
        let finishedAny = false;
        for (const anim of document.getAnimations()) {
          if (anim instanceof CSSTransition) {
            finishedAny = true;
            try {
              anim.finish();
            } catch {
              // Ignore transitions whose timeline/effect cannot be synchronously finished.
            }
          }
        }
        if (!finishedAny) {
          resolve();
          return;
        }
        void document.documentElement.offsetHeight;
        let settled = false;
        const done = () => {
          if (!settled) {
            settled = true;
            resolve();
          }
        };
        requestAnimationFrame(done);
        setTimeout(done, 100);
      })
  );
}

export async function withDarkTheme<T>(page: Page, fn: () => Promise<T>): Promise<T> {
  const html = page.locator('html');
  const toggle = page.locator('#roche-theme-toggle');
  await toggle.click();
  await expect(html).toHaveAttribute('data-theme', 'dark');
  await flushCssTransitions(page);
  const result = await fn();
  await toggle.click();
  await expect(html).toHaveAttribute('data-theme', 'light');
  await flushCssTransitions(page);
  return result;
}

function formatViolations(
  route: string,
  violations: Awaited<ReturnType<AxeBuilder['analyze']>>['violations']
): string {
  return violations
    .map((v) => {
      const nodes = v.nodes
        .map(
          (n) =>
            `    - target: ${n.target.join(' ')}\n      html: ${n.html}\n      summary: ${n.failureSummary ?? ''}`
        )
        .join('\n');
      return `[${v.impact ?? 'unknown'}] ${v.id} on ${route}: ${v.help} (${v.helpUrl})\n${nodes}`;
    })
    .join('\n\n');
}

export async function assertAccessible(page: Page, routeLabel: string): Promise<void> {
  await flushCssTransitions(page);
  const results = await new AxeBuilder({ page }).withTags(WCAG_TAGS).analyze();
  expect(
    results.violations,
    `Accessibility violations found on ${routeLabel}:\n\n${formatViolations(routeLabel, results.violations)}`
  ).toEqual([]);
}

export async function assertNoHorizontalOverflow(page: Page, label: string): Promise<void> {
  const { scrollWidth, clientWidth } = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth,
  }));
  expect(
    scrollWidth,
    `${label}: horizontal overflow (${scrollWidth} > ${clientWidth})`
  ).toBeLessThanOrEqual(clientWidth);
}

export async function clearViewModeStorage(page: Page): Promise<void> {
  await page.evaluate(() => {
    for (const k of Object.keys(localStorage)) {
      if (k.startsWith('roche_view_mode_v1:')) localStorage.removeItem(k);
    }
  });
}

export async function gotoAndAssertOk(
  page: Page,
  baseUrl: string,
  route: string,
  expectedPath?: string
): Promise<void> {
  const response = await page.goto(`${baseUrl}${route}`, { waitUntil: 'load' });
  expect(response, `No HTTP response for ${route}`).not.toBeNull();
  expect(response!.status(), `Expected HTTP 200 on ${route}`).toBe(200);
  const actualPath = new URL(page.url()).pathname;
  expect(actualPath, `Unexpected redirect to /login on ${route}`).not.toBe('/login');
  if (expectedPath) {
    expect(actualPath, `Unexpected pathname for ${route}`).toBe(expectedPath);
  }
}
