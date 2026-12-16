import { test, expect, type BrowserContext, type Page, type Request } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import { spawn, spawnSync, type ChildProcess } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';

const WCAG_TAGS = [
  'wcag2a',
  'wcag2aa',
  'wcag21a',
  'wcag21aa',
  'wcag22aa',
  'best-practice',
];

const MAX_LOG_BYTES = 16 * 1024;
const FORBIDDEN_SERVER_LOG_PATTERNS = [
  'Blocked outbound HTTP request in offline mode',
  'Blocked outbound yt-dlp download in offline mode',
  'Feed poll failed',
  'Board poll failed',
] as const;

async function flushCssTransitions(page: Page): Promise<void> {
  await page.evaluate(
    () =>
      new Promise<void>((resolve) => {
        for (const anim of document.getAnimations()) {
          if (anim instanceof CSSTransition) {
            try {
              anim.finish();
            } catch {
              // Ignore transitions whose timeline/effect cannot be synchronously finished.
            }
          }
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

function resolveServerBinary(): string {
  if (process.env.ROCHE_SERVER_BIN) {
    return process.env.ROCHE_SERVER_BIN;
  }
  const repoRoot = path.resolve(__dirname, '..', '..');
  const candidates = [
    path.join(repoRoot, 'target', 'debug', 'roche-server'),
    path.join(repoRoot, 'target', 'release', 'roche-server'),
  ];
  const existing = candidates
    .filter((c) => fs.existsSync(c))
    .sort((a, b) => fs.statSync(b).mtimeMs - fs.statSync(a).mtimeMs);
  if (existing.length > 0) {
    return existing[0];
  }
  throw new Error(
    `Could not find roche-server binary. Build it first with \`cargo build -p roche-server\` or set ROCHE_SERVER_BIN. Checked: ${candidates.join(', ')}`
  );
}

async function getFreePort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.unref();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      if (addr && typeof addr === 'object') {
        const { port } = addr;
        server.close(() => resolve(port));
      } else {
        server.close(() => reject(new Error('Failed to allocate ephemeral port')));
      }
    });
  });
}

function appendBounded(current: string, chunk: Buffer): string {
  const combined = current + chunk.toString('utf8');
  return combined.length > MAX_LOG_BYTES
    ? combined.slice(combined.length - MAX_LOG_BYTES)
    : combined;
}

async function waitForServer(
  baseUrl: string,
  child: ChildProcess,
  getLogs: () => string,
  timeoutMs = 20_000
): Promise<void> {
  let exitReason: string | null = null;
  const onExit = (code: number | null, signal: NodeJS.Signals | null) => {
    exitReason = `exited prematurely (code=${code}, signal=${signal})`;
  };
  const onError = (err: Error) => {
    exitReason = `failed to spawn: ${err.message}`;
  };
  child.once('exit', onExit);
  child.once('error', onError);

  try {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      if (exitReason) {
        throw new Error(`roche-server ${exitReason}\n--- server output ---\n${getLogs()}`);
      }
      try {
        const res = await fetch(`${baseUrl}/login`);
        if (res.ok) return;
      } catch {
        // Server not listening yet
      }
      await new Promise((r) => setTimeout(r, 150));
    }
    throw new Error(
      `Timed out waiting for Roche server at ${baseUrl}\n--- server output ---\n${getLogs()}`
    );
  } finally {
    child.off('exit', onExit);
    child.off('error', onError);
  }
}

class ServerLogTracker {
  private logs = '';
  private readonly pending: Record<'stdout' | 'stderr', string> = { stdout: '', stderr: '' };
  private readonly outboundViolations: string[] = [];
  private reportedViolationCount = 0;

  append(stream: 'stdout' | 'stderr', chunk: Buffer): void {
    const text = chunk.toString('utf8');
    this.logs = appendBounded(this.logs, chunk);
    const lines = (this.pending[stream] + text).split(/\r?\n/);
    this.pending[stream] = lines.pop() ?? '';
    for (const line of lines) {
      this.recordLine(line);
    }
  }

  flush(): void {
    for (const stream of ['stdout', 'stderr'] as const) {
      if (this.pending[stream].length > 0) {
        this.recordLine(this.pending[stream]);
        this.pending[stream] = '';
      }
    }
  }

  getRecentLogs(): string {
    return this.logs;
  }

  drainNewOutboundViolations(): string[] {
    const newViolations = this.outboundViolations.slice(this.reportedViolationCount);
    this.reportedViolationCount = this.outboundViolations.length;
    const pendingViolations = [this.pending.stdout, this.pending.stderr].filter((line) =>
      matchesForbiddenServerLog(line)
    );
    return [...newViolations, ...pendingViolations];
  }

  assertNoNewOutboundViolations(contextLabel: string): void {
    const allViolations = this.drainNewOutboundViolations();
    expect(
      allViolations,
      `Server attempted outbound network access during ${contextLabel}:\n${allViolations.join('\n')}`
    ).toEqual([]);
  }

  private recordLine(line: string): void {
    if (matchesForbiddenServerLog(line)) {
      this.outboundViolations.push(line);
    }
  }
}

function matchesForbiddenServerLog(line: string): boolean {
  return FORBIDDEN_SERVER_LOG_PATTERNS.some((needle) => line.includes(needle));
}

async function stopServerGracefully(
  child: ChildProcess | undefined,
  closedPromise: Promise<void> | undefined
): Promise<void> {
  if (!child) {
    return;
  }
  const waitForClose =
    closedPromise ??
    new Promise<void>((resolve) => {
      child.once('close', () => resolve());
      child.once('error', () => resolve());
    });
  if (child.exitCode === null && child.signalCode === null) {
    const killTimer = setTimeout(() => {
      if (child.exitCode === null && child.signalCode === null) {
        child.kill('SIGKILL');
      }
    }, 5_000);
    killTimer.unref();
    child.kill('SIGTERM');
    try {
      await waitForClose;
    } finally {
      clearTimeout(killTimer);
    }
    return;
  }
  await waitForClose;
}

function rocheTestEnv(dataDir: string, extra: NodeJS.ProcessEnv = {}): NodeJS.ProcessEnv {
  const cleanEnv: NodeJS.ProcessEnv = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (!key.startsWith('ROCHE_')) {
      cleanEnv[key] = value;
    }
  }
  const configPath = path.join(dataDir, 'roche-test-config.toml');
  if (!fs.existsSync(configPath)) {
    fs.writeFileSync(configPath, '', 'utf8');
  }
  return {
    ...cleanEnv,
    ROCHE_CONFIG: configPath,
    ROCHE_NETWORK_MODE: 'offline',
    ROCHE_TAILSCALE_ENABLED: 'false',
    ROCHE_BACKUP_ENABLED: 'false',
    ...extra,
  };
}

function runServerCli(
  serverBin: string,
  args: string[],
  dataDir: string,
  options: { input?: string } = {}
): string {
  const res = spawnSync(serverBin, args, {
    input: options.input,
    encoding: 'utf8',
    env: rocheTestEnv(dataDir, { RUST_LOG: 'warn' }),
  });
  if (res.error) {
    throw res.error;
  }
  const stdout = res.stdout ?? '';
  const stderr = res.stderr ?? '';
  if (res.status !== 0) {
    throw new Error(
      `roche-server ${args.join(' ')} failed (status=${res.status}, signal=${res.signal})\n--- stdout ---\n${stdout}\n--- stderr ---\n${stderr}`
    );
  }
  const violations = `${stdout}\n${stderr}`
    .split(/\r?\n/)
    .filter((line) => matchesForbiddenServerLog(line));
  expect(
    violations,
    `CLI command \`roche-server ${args.join(' ')}\` attempted outbound network access:\n${violations.join('\n')}`
  ).toEqual([]);
  return stdout;
}

type BrowserUrlPolicy = 'allow' | 'abort-expected-favicon' | 'block-unexpected';

function isExpectedOfflineFaviconHost(hostname: string): boolean {
  const host = hostname.replace(/\.+$/, '').toLowerCase();
  if (!host || !host.includes('.') || host.includes(':')) {
    return false;
  }
  if (/^\d+(?:\.\d+)*$/.test(host)) {
    return false;
  }
  return !(
    host === 'localhost' ||
    host.endsWith('.localhost') ||
    host.endsWith('.local') ||
    host.endsWith('.internal') ||
    host.endsWith('.arpa') ||
    host.endsWith('.ts.net')
  );
}

function classifyBrowserRequest(
  rawUrl: string,
  resourceType: string,
  allowedOrigin: string
): BrowserUrlPolicy {
  if (rawUrl.startsWith('data:') || rawUrl.startsWith('blob:') || rawUrl.startsWith('about:')) {
    return 'allow';
  }
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return 'block-unexpected';
  }
  if (parsed.origin === allowedOrigin) {
    return 'allow';
  }
  // FeedFavicon.svelte attempts bare origin favicon candidates (`/favicon.ico`, `/apple-touch-icon.png`)
  // on public domains and DuckDuckGo `/ip3/<host>.ico` icons with an onerror monogram fallback.
  // Abort offline so tests never touch external hosts while keeping strict SSRF/leak checks intact.
  const isHttp = parsed.protocol === 'https:' || parsed.protocol === 'http:';
  const hasNoCredsOrQuery =
    parsed.username === '' && parsed.password === '' && parsed.search === '';
  const isOriginFavicon =
    isHttp &&
    hasNoCredsOrQuery &&
    isExpectedOfflineFaviconHost(parsed.hostname) &&
    (parsed.pathname === '/favicon.ico' || parsed.pathname === '/apple-touch-icon.png');
  const isDdgFavicon =
    parsed.origin === 'https://icons.duckduckgo.com' &&
    hasNoCredsOrQuery &&
    parsed.pathname.startsWith('/ip3/') &&
    parsed.pathname.endsWith('.ico');
  if (resourceType === 'image' && (isDdgFavicon || isOriginFavicon)) {
    return 'abort-expected-favicon';
  }
  return 'block-unexpected';
}

async function installOfflineBrowserGuard(
  context: BrowserContext,
  baseUrl: string,
  unexpectedExternalRequests: string[]
): Promise<void> {
  const allowedOrigin = new URL(baseUrl).origin;
  const recordedRequests = new WeakSet<Request>();
  const recordUnexpected = (req: Request) => {
    if (recordedRequests.has(req)) {
      return;
    }
    recordedRequests.add(req);
    unexpectedExternalRequests.push(`${req.method()} ${req.resourceType()} ${req.url()}`);
  };

  // Also observe requests at the context event level so cross-origin HTTP 3xx redirects and
  // popup navigations cannot bypass route interception silently.
  context.on('request', (req) => {
    if (classifyBrowserRequest(req.url(), req.resourceType(), allowedOrigin) === 'block-unexpected') {
      recordUnexpected(req);
    }
  });

  await context.route('**/*', async (route) => {
    const req = route.request();
    const policy = classifyBrowserRequest(req.url(), req.resourceType(), allowedOrigin);
    try {
      if (policy === 'allow') {
        await route.continue();
        return;
      }
      if (policy === 'block-unexpected') {
        recordUnexpected(req);
      }
      await route.abort('blockedbyclient');
    } catch {
      // Ignore benign route races when a page or browser context closes while requests are in flight.
    }
  });
}

function formatServerDiagnostics(
  child: ChildProcess | undefined,
  exitInfo: string | null,
  logs: string
): string {
  const state = child
    ? `pid=${child.pid ?? 'none'}, exitCode=${child.exitCode}, signalCode=${child.signalCode}, event=${exitInfo ?? 'running'}`
    : 'not started';
  return `--- roche-server state (${state}) ---\n${logs.trim() || '(no output captured)'}`;
}

function isAddrInUseError(err: unknown, logs: string): boolean {
  const haystack = `${err instanceof Error ? err.message : String(err)}\n${logs}`;
  return /address already in use|addrinuse|eaddrinuse/i.test(haystack);
}

function seedFixtures(serverBin: string, dataDir: string): void {
  const batchPayload = {
    entries: [
      {
        ref_key: 'e1',
        kind: 'book',
        title: 'The Design of Everyday Things',
        creators: ['Don Norman'],
        release_year: 1988,
      },
      {
        ref_key: 'e2',
        kind: 'book',
        title: 'Inclusive Components',
        creators: ['Heydon Pickering'],
        release_year: 2019,
      },
      {
        ref_key: 'e3',
        kind: 'book',
        title: 'The Elements of Typographic Style',
        creators: ['Robert Bringhurst'],
        release_year: 1992,
      },
      {
        ref_key: 'e4',
        kind: 'book',
        title: 'Grid Systems in Graphic Design',
        creators: ['Josef Müller-Brockmann'],
        release_year: 1981,
      },
      {
        ref_key: 'e5',
        kind: 'album',
        title: 'Kind of Blue',
        creators: ['Miles Davis'],
        release_year: 1959,
      },
      {
        ref_key: 'e6',
        kind: 'movie',
        title: 'Stalker',
        creators: ['Andrei Tarkovsky'],
        release_year: 1979,
      },
      {
        ref_key: 'e7',
        kind: 'book',
        title: 'Thinking with Type',
        creators: ['Ellen Lupton'],
        release_year: 2004,
      },
      {
        ref_key: 'e8',
        kind: 'book',
        title: 'Envisioning Information',
        creators: ['Edward Tufte'],
        release_year: 1990,
      },
    ],
    collections: [
      {
        ref_key: 'classics',
        title: 'Design Classics',
        slug: 'design-classics',
        role: 'list',
        summary: 'Foundational texts on usability, typography, and systems.',
        members: [
          { entry_ref: 'e1' },
          { entry_ref: 'e2' },
          { entry_ref: 'e3' },
          { entry_ref: 'e4' },
          { entry_ref: 'e7' },
          { entry_ref: 'e8' },
        ],
      },
      {
        ref_key: 'want-books',
        title: 'Want to Read (Books)',
        slug: 'want:book',
        role: 'want',
        members: [{ entry_ref: 'e3' }, { entry_ref: 'e4' }],
      },
    ],
    logs: [
      {
        entry_ref: 'e1',
        status: 'consumed',
        notes: 'Essential mental models for affordances and signifiers.',
        ts: '2026-09-14T18:00:00Z',
      },
      {
        entry_ref: 'e2',
        status: 'consumed',
        notes: 'Practical ARIA patterns and semantic HTML.',
        ts: '2026-10-02T19:30:00Z',
      },
      {
        entry_ref: 'e7',
        status: 'consumed',
        notes: 'Clear visual guide to letterforms, grids, and hierarchy.',
        ts: '2026-10-05T14:00:00Z',
      },
      {
        entry_ref: 'e8',
        status: 'consumed',
        notes: 'Dense analytical design principles for information displays.',
        ts: '2026-10-09T16:15:00Z',
      },
      {
        entry_ref: 'e5',
        status: 'started',
        notes: 'Evening listening session.',
        ts: '2026-10-18T21:00:00Z',
      },
      {
        entry_ref: 'e6',
        status: 'abandoned',
        notes: 'Saving for a quieter weekend.',
        ts: '2026-08-22T20:00:00Z',
      },
    ],
    comparisons: [
      {
        scope_collection_id: 'classics',
        ordering: [['e1'], ['e2'], ['e3'], ['e4']],
        ts: '2026-10-03T12:00:00Z',
      },
    ],
    generators: [
      {
        collection_ref: 'classics',
        enabled: true,
        current_entry_ref: 'e3',
        drawn_at: '2026-10-20T09:00:00Z',
      },
    ],
  };

  runServerCli(serverBin, ['--data-dir', dataDir, 'catalog', 'apply', '-'], dataDir, {
    input: JSON.stringify(batchPayload),
  });

  const opmlPath = path.join(dataDir, 'seed.opml');
  fs.writeFileSync(
    opmlPath,
    `<?xml version="1.0" encoding="UTF-8"?>
<opml version="2.0">
  <head><title>Roche Seed Feeds</title></head>
  <body>
    <outline text="Editorial Essays" title="Editorial Essays" type="rss" xmlUrl="https://editorial.example/rss.xml" htmlUrl="https://editorial.example"/>
    <outline text="Design Talks" title="Design Talks" type="rss" xmlUrl="https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890" htmlUrl="https://www.youtube.com/channel/UC1234567890"/>
  </body>
</opml>`,
    'utf8'
  );

  runServerCli(serverBin, ['--data-dir', dataDir, 'import', opmlPath], dataDir);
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

async function assertAccessible(page: Page, routeLabel: string): Promise<void> {
  const results = await new AxeBuilder({ page }).withTags(WCAG_TAGS).analyze();
  expect(
    results.violations,
    `Accessibility violations found on ${routeLabel}:\n\n${formatViolations(routeLabel, results.violations)}`
  ).toEqual([]);
}

async function gotoAndAssertOk(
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

test.describe('Roche Web Accessibility (WCAG 2.1/2.2 AA + Best Practices + Contrast)', () => {
  let serverProcess: ChildProcess | undefined;
  let serverClosedPromise: Promise<void> | undefined;
  let dataDir: string | undefined;
  let baseUrl = '';
  let serverBin = '';
  let serverLogTracker = new ServerLogTracker();
  let serverExitInfo: string | null = null;
  let sessionCookies: Awaited<ReturnType<Page['context']['cookies']>> = [];
  let pageErrors: string[] = [];
  let unexpectedExternalRequests: string[] = [];

  test.beforeEach(async ({ context, page }) => {
    pageErrors = [];
    unexpectedExternalRequests = [];
    await installOfflineBrowserGuard(context, baseUrl, unexpectedExternalRequests);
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

  test.beforeAll(async ({ browser }) => {
    serverBin = resolveServerBinary();
    dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'roche-web-a11y-'));
    seedFixtures(serverBin, dataDir);

    // Mint the initial pairing code before spawning `serve` to avoid concurrent startup SQLite writes.
    const pairingCode = runServerCli(serverBin, ['--data-dir', dataDir, 'pair'], dataDir).trim();
    expect(pairingCode.length).toBeGreaterThan(0);

    // Retry ephemeral port allocation on rare Linux TOCTOU `EADDRINUSE` races.
    const maxStartAttempts = 3;
    for (let attempt = 1; attempt <= maxStartAttempts; attempt++) {
      const port = await getFreePort();
      baseUrl = `http://127.0.0.1:${port}`;
      serverLogTracker = new ServerLogTracker();
      serverExitInfo = null;

      const child = spawn(
        serverBin,
        ['--data-dir', dataDir, '--host', '127.0.0.1', '--port', String(port), 'serve'],
        {
          stdio: ['ignore', 'pipe', 'pipe'],
          env: rocheTestEnv(dataDir, { RUST_LOG: 'warn' }),
        }
      );
      serverProcess = child;
      serverClosedPromise = new Promise<void>((resolve) => {
        child.once('close', () => resolve());
        child.once('error', () => resolve());
      });
      child.stdout?.on('data', (chunk: Buffer) => {
        serverLogTracker.append('stdout', chunk);
      });
      child.stderr?.on('data', (chunk: Buffer) => {
        serverLogTracker.append('stderr', chunk);
      });
      child.once('exit', (code, signal) => {
        serverExitInfo = `exit(code=${code}, signal=${signal})`;
      });
      child.once('error', (err) => {
        serverExitInfo = `error(${err.message})`;
      });

      try {
        await waitForServer(baseUrl, child, () => serverLogTracker.getRecentLogs());
        break;
      } catch (err) {
        await stopServerGracefully(child, serverClosedPromise);
        serverLogTracker.flush();
        if (attempt < maxStartAttempts && isAddrInUseError(err, serverLogTracker.getRecentLogs())) {
          continue;
        }
        throw err;
      }
    }

    const authContext = await browser.newContext({ serviceWorkers: 'block' });
    const authExternalRequests: string[] = [];
    try {
      await installOfflineBrowserGuard(authContext, baseUrl, authExternalRequests);
      const authPage = await authContext.newPage();
      await authPage.goto(`${baseUrl}/login`, { waitUntil: 'load' });
      await authPage.fill('#pairing_code', pairingCode);
      await Promise.all([
        authPage.waitForURL((url) => url.pathname === '/'),
        authPage.click('button[type="submit"]'),
      ]);
      sessionCookies = await authContext.cookies();
      expect(
        authExternalRequests,
        `Unexpected outbound browser requests during login: ${authExternalRequests.join(', ')}`
      ).toEqual([]);
      serverLogTracker.assertNoNewOutboundViolations('beforeAll');
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      throw new Error(
        `beforeAll login failed against ${baseUrl}: ${msg}\n${formatServerDiagnostics(serverProcess, serverExitInfo, serverLogTracker.getRecentLogs())}`,
        { cause: err }
      );
    } finally {
      await authContext.unrouteAll({ behavior: 'ignoreErrors' });
      await authContext.close();
    }
  });

  test.afterEach(async ({ context, page }, testInfo) => {
    const cspViolations = await page
      .evaluate(
        () =>
          (window as unknown as { __rocheCspViolations?: string[] }).__rocheCspViolations ?? []
      )
      .catch(() => [] as string[]);

    if (testInfo.status !== testInfo.expectedStatus) {
      const diag = formatServerDiagnostics(
        serverProcess,
        serverExitInfo,
        serverLogTracker.getRecentLogs()
      );
      await testInfo.attach('roche-server-diagnostics', {
        body: diag,
        contentType: 'text/plain',
      });
      if (serverExitInfo) {
        console.error(diag);
      }
    }

    await context.unrouteAll({ behavior: 'ignoreErrors' });
    const serverOutboundViolations = serverLogTracker.drainNewOutboundViolations();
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
    try {
      await stopServerGracefully(serverProcess, serverClosedPromise);
      serverLogTracker.flush();
      serverLogTracker.assertNoNewOutboundViolations('afterAll');
    } finally {
      if (dataDir && fs.existsSync(dataDir)) {
        fs.rmSync(dataDir, { recursive: true, force: true });
      }
    }
  });

  test('login page (clean and invalid-code error state) passes axe WCAG AA checks', async ({
    page,
  }) => {
    const resp = await page.goto(`${baseUrl}/login`, { waitUntil: 'load' });
    expect(resp?.status()).toBe(200);
    await expect(page.locator('#pairing_code')).toBeVisible();
    await assertAccessible(page, '/login');

    await page.fill('#pairing_code', 'definitely-invalid-code');
    const [errResp] = await Promise.all([
      page.waitForResponse(
        (r) => new URL(r.url()).pathname === '/api/v1/auth/login' && r.request().method() === 'POST'
      ),
      page.click('button[type="submit"]'),
    ]);
    expect(errResp.status()).toBe(401);
    await expect(page.locator('#login-error')).toBeVisible();
    await expect(page.locator('#pairing_code')).toHaveAttribute('aria-invalid', 'true');
    await assertAccessible(page, '/login (401 error)');
  });

  const populatedRoutes: Array<{ route: string; expectedPath?: string; checkSelector: string }> = [
    { route: '/', expectedPath: '/', checkSelector: '.album-sleeve' },
    { route: '/inbox', expectedPath: '/', checkSelector: ':is(.inbox-row, p.empty)' },
    {
      route: '/inbox?kind=article&q=Accessibility',
      expectedPath: '/',
      checkSelector: '.active-filters',
    },
    { route: '/starred', expectedPath: '/lists/starred', checkSelector: 'h2:has-text("Starred")' },
    { route: '/feeds', expectedPath: '/feeds', checkSelector: 'text=Editorial Essays' },
    { route: '/lists', expectedPath: '/lists', checkSelector: 'text=By Media Type' },
    {
      route: '/lists?q=Design',
      expectedPath: '/lists',
      checkSelector: 'text=The Design of Everyday Things',
    },
    {
      route: '/lists/design-classics',
      expectedPath: '/lists/design-classics',
      checkSelector: 'table.ranked tbody tr',
    },
    { route: '/diary', expectedPath: '/diary', checkSelector: '.diary-entry-row' },
    { route: '/queue', expectedPath: '/queue', checkSelector: '.queue-item-row' },
    { route: '/rank', expectedPath: '/lists', checkSelector: 'text=Design Classics' },
  ];

  for (const { route, expectedPath, checkSelector } of populatedRoutes) {
    test(`populated route ${route} passes axe WCAG AA + best-practice checks`, async ({ page }) => {
      await page.context().addCookies(sessionCookies);
      await gotoAndAssertOk(page, baseUrl, route, expectedPath);
      await expect(page.locator(checkSelector).first()).toBeVisible();
      if (route === '/inbox?kind=article&q=Accessibility') {
        const currentUrl = new URL(page.url());
        expect(currentUrl.searchParams.get('kind')).toBe('article');
        expect(currentUrl.searchParams.get('q')).toBe('Accessibility');
        await expect(page.locator('.active-filters')).toContainText('Format: Articles');
      }
      if (route === '/') {
        await expect(page.locator('#roche-nav a[href="/inbox"]')).toHaveCount(0);
        await expect(page.locator('#roche-inbox-search')).toBeVisible();
        await expect(page.locator('section[aria-label="Reading Queue"]')).toBeVisible();
        await expect(page.locator('section[aria-label="Recent Diary"]')).toBeVisible();
        const vpWidth = page.viewportSize()?.width ?? 1280;
        if (vpWidth > 880) {
          await expect(page.locator('aside.inbox-sidebar')).toBeVisible();
          await expect(page.locator('aside.inbox-sidebar')).toContainText('Editorial Essays');
          // Clicking a 0-unread feed must not render a "Dismiss Feed New (0)" button
          await page
            .locator('aside.inbox-sidebar a', { hasText: 'Editorial Essays' })
            .click();
          await expect(page.locator('.home-stream-title-group h2')).toHaveText('Editorial Essays');
          await expect(page.locator('button', { hasText: /Dismiss Feed New/ })).toHaveCount(0);
          await expect(page.locator('a', { hasText: 'Show all items in Editorial Essays' })).toBeVisible();
          await page.locator('.active-filters a', { hasText: 'Clear filters' }).click();
          await expect(page.locator('.home-stream-title-group h2')).toHaveText('Inbox');
        } else {
          await expect(page.locator('.inbox-mobile-filters')).toBeVisible();
        }
      }
      if (route === '/feeds') {
        await expect(page.locator('#sub-url-hint')).toBeVisible();
        await page.locator('#sub-url').fill('@3Blue1Brown');
        await expect(page.locator('#sub-type')).toHaveValue('youtube');
        await expect(page.locator('#sub-include-shorts')).toBeVisible();
        await assertAccessible(page, '/feeds (YouTube channel subscribe state)');
        await page.locator('#sub-url').fill('');
      }
      if (route === '/lists') {
        await expect(page.locator('text=Design Classics').first()).toBeVisible();
        await expect(page.locator('a.list-row-title', { hasText: 'Books' })).toBeVisible();
      }
      if (route === '/queue') {
        const sortSelect = page.locator('#queue-sort');
        await expect(sortSelect).toHaveValue('added_desc');
        await expect(page.locator('.queue-rank-num')).toHaveCount(0);
        await expect(page.locator('.queue-item-row').first().locator('button[data-queue-action="finish"]')).toBeVisible();
        await expect(page.locator('.queue-item-row').first().locator('button[data-queue-action="dismiss"]')).toBeVisible();
        await expect(page.locator('.queue-item-row button', { hasText: 'Finish & Rank' })).toHaveCount(0);

        // Kind filter pills span both In Progress (Album) and Want (Book) items
        const kindStrip = page.locator('[role="group"][aria-label="Filter by media type"]');
        await expect(kindStrip).toBeVisible();
        await kindStrip.locator('button', { hasText: 'Album' }).click();
        await expect(page.locator('section[aria-label="In Progress"]')).toBeVisible();
        await expect(page.locator('.queue-item-row')).toHaveCount(0);
        await kindStrip.locator('button', { hasText: 'Book' }).click();
        await expect(page.locator('section[aria-label="In Progress"]')).toHaveCount(0);
        await expect(page.locator('.queue-item-row')).toHaveCount(2);
        await kindStrip.locator('button', { hasText: 'All types' }).click();
        await expect(page.locator('section[aria-label="In Progress"]')).toBeVisible();

        const [priorityResp] = await Promise.all([
          page.waitForResponse(
            (r) =>
              new URL(r.url()).pathname === '/api/v1/catalog/queues' &&
              new URL(r.url()).searchParams.get('sort') === 'priority'
          ),
          sortSelect.selectOption('priority'),
        ]);
        expect(priorityResp.status()).toBe(200);
        await expect(page.locator('.queue-rank-num')).toHaveCount(2);
        await assertAccessible(page, '/queue (priority sort)');

        const [publishedResp] = await Promise.all([
          page.waitForResponse(
            (r) =>
              new URL(r.url()).pathname === '/api/v1/catalog/queues' &&
              new URL(r.url()).searchParams.get('sort') === 'published_desc'
          ),
          sortSelect.selectOption('published_desc'),
        ]);
        expect(publishedResp.status()).toBe(200);
        await expect(page.locator('.queue-rank-num')).toHaveCount(0);
        await expect(page.locator('.queue-item-row').nth(0)).toContainText(
          'The Elements of Typographic Style'
        );
        await expect(page.locator('.queue-item-row').nth(0)).toContainText('1992');
        await expect(page.locator('.queue-item-row').nth(1)).toContainText(
          'Grid Systems in Graphic Design'
        );
        await expect(page.locator('.queue-item-row').nth(1)).toContainText('1981');

        const filterInput = page.locator('#queue-filter-input');
        await filterInput.fill('Bringhurst');
        await expect(page.locator('.queue-item-row')).toHaveCount(1);
        await filterInput.fill('definitely-no-match-xyz');
        await expect(page.locator('.queue-empty-filter')).toBeVisible();
        await assertAccessible(page, '/queue (empty filter state)');
        await page.locator('.queue-empty-filter button', { hasText: 'Clear filters' }).click();
        await expect(page.locator('.queue-item-row')).toHaveCount(2);
      }
      const { scrollWidth, clientWidth } = await page.evaluate(() => ({
        scrollWidth: document.documentElement.scrollWidth,
        clientWidth: document.documentElement.clientWidth,
      }));
      expect(
        scrollWidth,
        `${route}: horizontal overflow (${scrollWidth} > ${clientWidth})`
      ).toBeLessThanOrEqual(clientWidth);
      await assertAccessible(page, route);
    });
  }

  test('entry detail, list creation/add form, and interactive rank board pass axe + keyboard focus checks', async ({
    page,
  }) => {
    await page.context().addCookies(sessionCookies);

    // 1. Entry detail page from populated list
    await gotoAndAssertOk(page, baseUrl, '/lists/design-classics', '/lists/design-classics');
    const firstEntryLink = page.locator('table.ranked a[href^="/entries/"]').first();
    await expect(firstEntryLink).toBeVisible();
    const entryHref = await firstEntryLink.getAttribute('href');
    expect(entryHref).toBeTruthy();
    await gotoAndAssertOk(page, baseUrl, entryHref!, entryHref!);
    await expect(page.locator('main#roche-main h2')).toBeVisible();
    await assertAccessible(page, entryHref!);

    // 2. Real form flow: create a manual list and add a work via the actual template controls
    await gotoAndAssertOk(page, baseUrl, '/lists', '/lists');
    const createToggle = page.locator('button.js-new-list-toggle', {
      hasText: 'New List',
    });
    await expect(createToggle).toBeVisible();
    await createToggle.click();
    const listTitleInput = page.locator('#list-title');
    await expect(listTitleInput).toBeVisible();
    await listTitleInput.fill('Accessibility Audit List');
    await Promise.all([
      page.waitForURL((url) => url.pathname.startsWith('/lists/') && url.pathname !== '/lists/'),
      page.locator('form[data-list-form="create"] button[type="submit"]').click(),
    ]);
    const createdListPath = new URL(page.url()).pathname;
    await expect(page.locator('main#roche-main h2')).toContainText('Accessibility Audit List');
    await assertAccessible(page, `${createdListPath} (empty manual list)`);

    const addTitleInput = page.locator('#add-title');
    await expect(addTitleInput).toBeVisible();
    await addTitleInput.fill('A Pattern Language');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().endsWith('/entries/resolve')
      ),
      page.locator('form[data-list-form="add"] button[type="submit"]').click(),
    ]);
    await expect(page.locator('table.ranked')).toContainText('A Pattern Language');
    await assertAccessible(page, `${createdListPath} (populated manual list)`);

    // 3. Interactive rank board: axe audit + keyboard focus preservation + tie toggle Label-in-Name
    await gotoAndAssertOk(page, baseUrl, '/rank/design-classics', '/rank/design-classics');
    await expect(page.locator('.js-rank-card').first()).toBeVisible();
    await expect(page.locator('.js-rank-card').first().locator('.js-card-up')).toBeDisabled();
    await expect(page.locator('.js-rank-card').last().locator('.js-card-down')).toBeDisabled();
    await assertAccessible(page, '/rank/design-classics (initial)');

    // Focus card #2's Move Up button, activate it, and verify focus stays inside the card (transfers cleanly when Move Up disables at top)
    const secondCardUpBtn = page.locator('.js-rank-card').nth(1).locator('.js-card-up');
    await secondCardUpBtn.focus();
    await secondCardUpBtn.click();
    const activeIsStillMoveButton = await page.evaluate(() => {
      const el = document.activeElement;
      return Boolean(el && (el.classList.contains('js-card-up') || el.classList.contains('js-card-down')));
    });
    expect(activeIsStillMoveButton, 'Focus was lost after reordering rank card').toBe(true);

    // Toggle Tie on card #2 and re-run axe to verify Untie state passes Label-in-Name & ARIA checks
    const secondCardTieBtn = page.locator('.js-rank-card').nth(1).locator('.js-card-tie');
    await secondCardTieBtn.click();
    await expect(secondCardTieBtn).toHaveAttribute('aria-pressed', 'true');
    await expect(secondCardTieBtn).toHaveText('Untie');
    await assertAccessible(page, '/rank/design-classics (after move & tie)');

    // Dynamically reduce cluster size from 4 -> 3, verify Skip covered only tracks the 3 active items,
    // then manually exclude 1 more card down to floor 2, then restore all and verify size pill syncs back to 4
    const size3Pill = page.locator('.js-rank-size-opt[data-rank-k="3"]');
    await expect(size3Pill).toBeVisible();
    await size3Pill.click();
    await expect(page.locator('.js-rank-card')).toHaveCount(3);
    await expect(page.locator('.js-rank-excluded-tray')).toBeVisible();
    await expect(page.locator('.js-rank-excluded-label')).toContainText('Set aside at this size (1)');
    await expect(page.locator('.js-rank-restore-chip')).toHaveCount(1);
    const skipCoveredAt3 = await page
      .locator('#rank-skip-form input[name="covered"]')
      .inputValue();
    expect(skipCoveredAt3.split('.').length).toBe(3);
    await assertAccessible(page, '/rank/design-classics (resized to 3)');

    await page.locator('.js-rank-card').last().locator('.js-card-exclude').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(2);
    await expect(page.locator('.js-rank-card').first().locator('.js-card-exclude')).toBeDisabled();
    await expect(page.locator('.js-rank-excluded-label')).toContainText('Left out of this comparison (2)');
    await expect(page.locator('.js-rank-restore-chip')).toHaveCount(2);
    await assertAccessible(page, '/rank/design-classics (excluded down to 2)');

    await page.locator('.js-rank-restore-all').click();
    await expect(page.locator('.js-rank-card')).toHaveCount(4);
    await expect(page.locator('.js-rank-excluded-tray')).toBeHidden();
    await expect(page.locator('.js-rank-size-opt[data-rank-k="4"]')).toHaveAttribute(
      'aria-current',
      'true'
    );
    await page.keyboard.press('+');
    await expect(page.locator('.js-rank-card')).toHaveCount(4);

    // Submit the comparison, verify Undo banner, then verify RankedTable renders numeric ScoreMark values cleanly
    const [submitResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/submit')
      ),
      page.locator('.rank-actions button.btn-primary').click(),
    ]);
    expect(submitResp.status()).toBe(201);
    await expect(page.locator('.undo-banner')).toBeVisible();

    await gotoAndAssertOk(page, baseUrl, '/lists/design-classics', '/lists/design-classics');
    await expect(page.locator('table.ranked tbody tr').first()).toBeVisible();
    const scoreCells = page.locator('table.ranked .score-num');
    await expect(scoreCells).toHaveCount(4);
    const firstScoreText = (await scoreCells.first().textContent())?.trim() ?? '';
    expect(firstScoreText).toMatch(/^\d+\.\d$/);
    const vpWidth = page.viewportSize()?.width ?? 1280;
    if (vpWidth > 600) {
      await expect(scoreCells.first()).toBeVisible();
    }
    await assertAccessible(page, '/lists/design-classics (ranked with ScoreMark)');

    // 4. Global search (/search), masthead + Log modal, unified Diary status labels
    await gotoAndAssertOk(page, baseUrl, '/search?q=Design', '/search');
    await expect(page.locator('#roche-global-search')).toHaveValue('Design');
    await expect(page.locator('#search-catalog')).toBeVisible();
    await assertAccessible(page, '/search?q=Design');

    await page.locator('#roche-quick-log-btn').click();
    const qlDialog = page.locator('#roche-quick-log-dialog');
    await expect(qlDialog).toBeVisible();
    await assertAccessible(page, 'Quick Log modal (Media tab)');
    await page.locator('#roche-ql-tab-url').click();
    await expect(page.locator('#qlm-url')).toBeVisible();
    await assertAccessible(page, 'Quick Log modal (Save URL tab)');
    await qlDialog.locator('.js-modal-close').first().click();
    await expect(qlDialog).not.toBeVisible();

    await gotoAndAssertOk(page, baseUrl, '/diary', '/diary');
    await expect(page.locator('.diary-toolbar-pills')).toContainText('Finished');
    await expect(page.locator('.diary-toolbar-pills')).toContainText('Skipped');
    await assertAccessible(page, '/diary (unified status labels)');
  });

  test('boards empty onboarding, populated ranked stream, backfill/undo, reader, and dark mode pass axe WCAG AA checks', async ({
    page,
  }) => {
    await page.context().addCookies(sessionCookies);

    // 1. Empty Boards onboarding state passes axe WCAG 2.1/2.2 AA
    await gotoAndAssertOk(page, baseUrl, '/boards', '/boards');
    await expect(page.locator('.board-empty-onboarding')).toBeVisible();
    await expect(page.locator('.board-quick-add-btn')).toHaveCount(4);
    await assertAccessible(page, '/boards (empty onboarding)');

    // 2. Seed a deterministic populated Hacker News board via authenticated peer sync API
    //    (zero external network calls; includes Ask HN self-post, PDF fallback item, and 32 stories for backfill)
    const apiPairCode = runServerCli(
      serverBin,
      ['--data-dir', dataDir!, 'pair'],
      dataDir!
    ).trim();
    const pairRes = await fetch(`${baseUrl}/api/v1/auth/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ device_name: 'a11y-seeder', pairing_code: apiPairCode }),
    });
    expect(pairRes.status).toBe(200);
    const { token } = (await pairRes.json()) as { token: string };

    const snapIso = new Date(Date.now() - 5 * 60_000).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');
    const snapshotItems = [
      {
        external_id: '40001',
        rank: 1,
        title: 'Ask HN: Accessible editorial web typography patterns?',
        url: 'https://news.ycombinator.com/item?id=40001',
        discussion_url: 'https://news.ycombinator.com/item?id=40001',
        author: 'alice',
        domain: null,
        published_at: snapIso,
        score: 245,
        comment_count: 38,
        summary: 'Collecting favorite print-inspired type scales, contrast rules, and reading layouts.',
        self_text_html:
          '<h3>Background</h3><p>Collecting favorite print-inspired type scales and contrast rules.</p><h3>Questions</h3><p>What serif stacks age best across macOS, Linux, and mobile?</p>',
        metadata_json: '{}',
        fetched_at: snapIso,
      },
      {
        external_id: '40002',
        rank: 2,
        title: 'A Note on Distributed Systems Typography (PDF)',
        url: 'https://example.org/papers/distributed-typography.pdf',
        discussion_url: 'https://news.ycombinator.com/item?id=40002',
        author: 'bob',
        domain: 'example.org',
        published_at: snapIso,
        score: 192,
        comment_count: 64,
        summary: null,
        self_text_html: null,
        metadata_json: '{}',
        fetched_at: snapIso,
      },
      ...Array.from({ length: 31 }, (_, idx) => {
        const rank = idx + 3;
        const extId = String(40000 + rank);
        return {
          external_id: extId,
          rank,
          title: `Ranked Engineering Story #${rank}`,
          url: `https://stories.example.org/post-${rank}`,
          discussion_url: `https://news.ycombinator.com/item?id=${extId}`,
          author: 'builder',
          domain: 'stories.example.org',
          published_at: snapIso,
          score: 180 - idx * 3,
          comment_count: 10 + idx,
          summary: null,
          self_text_html: null,
          metadata_json: '{}',
          fetched_at: snapIso,
        };
      }),
    ];

    const feedId = 'a11y-feed-systems-digest';
    const feedUnreadEntryId = 'a11y-feed-entry-40005';
    const feedDismissedEntryId = 'a11y-feed-entry-40033';

    const syncRes = await fetch(`${baseUrl}/api/v1/sync/peer`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        peer_id: 'a11y-seeder',
        since_seq: 0,
        entries: [
          {
            id: feedId,
            kind: 'publication',
            title: 'Systems Digest',
            url: 'https://stories.example.org/feed.xml',
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0002-a11y-seeder`,
            collection_spec: { role: 'feed' },
            feed_source: {
              feed_url: 'https://stories.example.org/feed.xml',
              source_type: 'rss',
              feed_title: 'Systems Digest',
              poll_interval: 60,
              is_active: true,
              hlc: `${hlcMs}-0002-a11y-seeder`,
            },
          },
          {
            id: feedUnreadEntryId,
            kind: 'article',
            title: 'Ranked Engineering Story #5',
            url: 'https://www.stories.example.org/post-5/?utm_source=rss',
            summary: 'Subscribed feed version of story #5.',
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0003-a11y-seeder`,
            content: {
              content_type: 'article',
              content_html:
                '<article><p>Subscribed feed essay with live Hacker News comments link.</p></article>',
            },
            state: {
              inbox_state: 'unread',
              progress: 0.42,
              interaction_updated_at: snapIso,
              hlc: `${hlcMs}-0003-a11y-seeder`,
            },
          },
          {
            id: feedDismissedEntryId,
            kind: 'article',
            title: 'Ranked Engineering Story #33',
            url: 'https://stories.example.org/post-33',
            summary: 'Dismissed in feed inbox before opening board.',
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0004-a11y-seeder`,
            content: {
              content_type: 'article',
              content_html: '<article><p>Dismissed in feed inbox.</p></article>',
            },
            state: {
              inbox_state: 'dismissed',
              progress: 0.0,
              interaction_updated_at: snapIso,
              hlc: `${hlcMs}-0004-a11y-seeder`,
            },
          },
        ],
        collection_entries: [
          {
            collection_id: feedId,
            entry_id: feedUnreadEntryId,
            added_at: snapIso,
            hlc: `${hlcMs}-0005-a11y-seeder`,
          },
          {
            collection_id: feedId,
            entry_id: feedDismissedEntryId,
            added_at: snapIso,
            hlc: `${hlcMs}-0006-a11y-seeder`,
          },
        ],
        boards: [
          {
            id: '',
            adapter_type: 'hacker_news',
            source_key: 'top',
            source_url: 'https://news.ycombinator.com/',
            source_config_json: '{"section":"top"}',
            title: 'Hacker News',
            order_mode: 'ranked',
            poll_interval: 30,
            is_active: true,
            last_polled_at: snapIso,
            last_polled_by: 'a11y-seeder',
            snapshot_fetched_at: snapIso,
            snapshot_hlc: `${hlcMs}-0001-a11y-seeder`,
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0000-a11y-seeder`,
            snapshot_items: snapshotItems,
          },
        ],
      }),
    });
    expect(syncRes.status).toBe(200);
    const syncData = (await syncRes.json()) as { boards: Array<{ id: string }> };
    const boardId = syncData.boards[0]?.id;
    expect(boardId).toBeTruthy();

    const assertNoHorizontalOverflow = async (label: string) => {
      const { scrollWidth, clientWidth } = await page.evaluate(() => ({
        scrollWidth: document.documentElement.scrollWidth,
        clientWidth: document.documentElement.clientWidth,
      }));
      expect(
        scrollWidth,
        `${label}: horizontal overflow (${scrollWidth} > ${clientWidth})`
      ).toBeLessThanOrEqual(clientWidth);
    };

    // 3. Populated unified Home `/` (in-progress dedup) and feed-filtered stream with excerpts pass axe WCAG AA
    await gotoAndAssertOk(page, baseUrl, '/', '/');
    const inProgressStory = page.locator('.home-main .inbox-row', {
      hasText: 'Ranked Engineering Story #5',
    });
    await expect(inProgressStory).toBeVisible();
    await expect(page.locator('.home-stream-region')).toContainText(
      'All unread items are currently in progress above.'
    );
    await assertNoHorizontalOverflow('/ (populated with in-progress item)');
    await assertAccessible(page, '/ (populated with in-progress item)');

    const systemsFeedHref = await inProgressStory
      .locator('a.feed-byline-link', { hasText: 'Systems Digest' })
      .getAttribute('href');
    expect(systemsFeedHref).toBeTruthy();
    const canonicalFeedId = new URL(systemsFeedHref!, baseUrl).searchParams.get('feed');
    expect(canonicalFeedId).toBeTruthy();

    await gotoAndAssertOk(page, baseUrl, `/?status=all&feed=${canonicalFeedId}`, '/');
    await expect(page.locator('.home-stream-list .inbox-row')).toHaveCount(2);
    await expect(page.locator('.home-stream-list .inbox-excerpt').first()).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-title-line button[data-item-action="queue"]')
    ).toHaveCount(2);
    await expect(
      page.locator('.home-stream-list .inbox-controls button[data-item-action="queue"]')
    ).toHaveCount(0);
    await assertNoHorizontalOverflow('/?status=all&feed=... (populated stream)');
    await assertAccessible(page, '/?status=all&feed=... (populated stream)');

    // 4. Populated /boards view passes axe WCAG AA (light & dark themes) + zero overflow + Settings popover
    await gotoAndAssertOk(page, baseUrl, `/boards/${boardId}`, `/boards/${boardId}`);
    await expect(page.locator('#roche-board-list .board-row')).toHaveCount(30);
    await expect(page.locator('.board-comments-link').first()).toContainText('38 comments');
    const feedMatchedRow = page.locator('#roche-board-list .board-row[data-external-id="40005"]');
    await expect(feedMatchedRow).toHaveClass(/board-in-feed/);
    await expect(feedMatchedRow.locator('.board-feed-pill')).toContainText('Systems Digest');
    await expect(feedMatchedRow.locator('.board-meta-progress')).toContainText('42% read');
    await assertNoHorizontalOverflow('/boards (populated)');
    await assertAccessible(page, '/boards (populated light)');

    await page.locator('.board-settings-trigger').click();
    await expect(page.locator('.board-settings-panel')).toBeVisible();
    await assertNoHorizontalOverflow('/boards (settings popover open)');
    const settingsBox = await page.locator('.board-settings-panel').boundingBox();
    const viewportWidth = await page.evaluate(() => document.documentElement.clientWidth);
    expect(settingsBox).toBeTruthy();
    expect(settingsBox!.x).toBeGreaterThanOrEqual(0);
    expect(settingsBox!.x + settingsBox!.width).toBeLessThanOrEqual(viewportWidth + 1);
    await assertAccessible(page, '/boards (settings popover open)');
    await page.keyboard.press('Escape');
    await expect(page.locator('.board-settings-panel')).toBeHidden();

    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await expect(page.locator('nav.primary-nav a.is-active')).toHaveCSS(
      'color',
      'rgb(229, 112, 104)'
    );
    await expect(page.locator('.board-comments-link').first()).toHaveCSS(
      'color',
      'rgb(230, 157, 103)'
    );
    await expect(page.locator('.board-comments-link').first()).toHaveCSS(
      'background-color',
      'rgb(33, 29, 24)'
    );
    await flushCssTransitions(page);
    await assertAccessible(page, '/boards (populated dark)');
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await expect(page.locator('nav.primary-nav a.is-active')).toHaveCSS(
      'color',
      'rgb(143, 29, 24)'
    );
    await expect(page.locator('.board-comments-link').first()).toHaveCSS(
      'color',
      'rgb(124, 53, 18)'
    );
    await flushCssTransitions(page);

    // 4. Instant dismiss + backfill of #31 + Undo, then concurrent double-dismiss backfilling #31 & #32
    const thirdRow = page.locator('#roche-board-list .board-row[data-external-id="40003"]');
    const fourthRow = page.locator('#roche-board-list .board-row[data-external-id="40004"]');
    await thirdRow.locator('button[data-board-action="board-dismiss"]').click();
    await expect(thirdRow).toBeHidden();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40031"]')
    ).toBeVisible();
    const undoBtn = page.locator('#roche-toast-region .roche-toast-undo');
    await expect(undoBtn).toBeVisible();
    await undoBtn.click();
    await expect(thirdRow).toBeVisible();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40031"]')
    ).toHaveCount(0);

    // Trigger two simultaneous dismisses in the same tick to exercise pendingBackfills tracking
    await page.evaluate(() => {
      const b3 = document.querySelector(
        '#roche-board-list .board-row[data-external-id="40003"] button[data-board-action="board-dismiss"]'
      ) as HTMLButtonElement | null;
      const b4 = document.querySelector(
        '#roche-board-list .board-row[data-external-id="40004"] button[data-board-action="board-dismiss"]'
      ) as HTMLButtonElement | null;
      b3?.click();
      b4?.click();
    });
    await expect(thirdRow).toBeHidden();
    await expect(fourthRow).toBeHidden();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40031"]')
    ).toBeVisible();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40032"]')
    ).toBeVisible();
    await expect(page.locator('#roche-board-list .board-row:not([hidden])')).toHaveCount(30);
    await expect(undoBtn).toHaveCount(2);
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/undismiss-view')
      ),
      undoBtn.last().click(),
    ]);
    await expect(page.locator('#roche-board-list .board-row:not([hidden])')).toHaveCount(30);

    // 5. Optimistic Star & + Queue toggles persist across reload and pass axe WCAG AA
    const firstRow = page.locator('#roche-board-list .board-row[data-external-id="40001"]');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/promote-view')
      ),
      firstRow.locator('.inbox-star-btn').click(),
    ]);
    await expect(firstRow.locator('.inbox-star-btn')).toHaveAttribute('aria-pressed', 'true');
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/promote-view')
      ),
      firstRow.locator('button[data-board-action="board-queue"]').click(),
    ]);
    await expect(firstRow.locator('.board-title-line button[data-board-action="unqueue"]')).toHaveAttribute(
      'aria-pressed',
      'true'
    );
    await assertAccessible(page, '/boards (after star & queue)');

    // Reload and verify Star + Queue hydrated accurately from server `is_favorite` / `in_want_to_read`
    await page.reload({ waitUntil: 'load' });
    const reloadedFirstRow = page.locator('#roche-board-list .board-row[data-external-id="40001"]');
    await expect(reloadedFirstRow.locator('.inbox-star-btn')).toHaveAttribute('aria-pressed', 'true');
    await expect(reloadedFirstRow.locator('.board-title-line button[data-board-action="unqueue"]')).toHaveAttribute(
      'aria-pressed',
      'true'
    );

    // 6. Dismissed view shows both board-dismissed and feed-dismissed stories, passes axe WCAG AA,
    //    and restoring all dismissed stories reveals empty state cleanly
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${boardId}?view=dismissed`,
      `/boards/${boardId}`
    );
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="40033"]')
    ).toBeVisible();
    const restoreBtns = page.locator('#roche-board-list button[data-board-action="board-restore"]');
    await expect(restoreBtns).toHaveCount(2);
    await assertAccessible(page, '/boards (dismissed view)');
    await restoreBtns.first().click();
    await expect(restoreBtns).toHaveCount(1);
    await restoreBtns.first().click();
    await expect(page.locator('#roche-board-dismissed-empty')).toBeVisible();
    await assertAccessible(page, '/boards (dismissed empty after restore)');

    // 7. Feed-backed board story routes directly to regular Reader with live HN discussion link
    await gotoAndAssertOk(page, baseUrl, `/boards/${boardId}`, `/boards/${boardId}`);
    const linkedStoryTitle = page.locator(
      '#roche-board-list .board-row[data-external-id="40005"] .board-title'
    );
    await expect(linkedStoryTitle).toHaveAttribute('href', /^\/reader\/[^/?]+\?return_to=/);
    await linkedStoryTitle.click();
    await expect(page).toHaveURL(/\/reader\/[^/?]+/);
    await expect(page.locator('.reader-prose')).toContainText('live Hacker News comments link');
    await expect(page.locator('.reader-discussion-link')).toContainText('Hacker News (12 comments)');
    await assertNoHorizontalOverflow('/reader (feed-backed entry)');
    const readerProseBox = await page.locator('.reader-prose').boundingBox();
    expect(readerProseBox).toBeTruthy();
    expect(readerProseBox!.width).toBeLessThanOrEqual(960);
    await assertAccessible(page, '/reader (feed-backed entry with live board discussion)');

    // Wide-viewport (1920x1080) prose measure bound check at max font size (data-reader-size="3")
    const originalViewport = page.viewportSize();
    try {
      await page.setViewportSize({ width: 1920, height: 1080 });
      const incBtn = page.locator('.reader-rail .js-font-inc');
      while ((await page.locator('.reader-article').getAttribute('data-reader-size')) !== '3') {
        await incBtn.click();
      }
      await expect(page.locator('.reader-article')).toHaveAttribute('data-reader-size', '3');
      const wideProseBox = await page.locator('.reader-prose').boundingBox();
      expect(wideProseBox).toBeTruthy();
      expect(wideProseBox!.width).toBeLessThanOrEqual(960);
      const decBtn = page.locator('.reader-rail .js-font-dec');
      while ((await page.locator('.reader-article').getAttribute('data-reader-size')) !== '1') {
        await decBtn.click();
      }
    } finally {
      if (originalViewport) {
        await page.setViewportSize(originalViewport);
      }
    }

    // 8. On-demand Board Reader: Ask HN prose view + tailored PDF fallback card pass axe WCAG AA
    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${boardId}/read/40001`,
      `/boards/${boardId}/read/40001`
    );
    await expect(page.locator('.reader-prose')).toContainText('print-inspired type scales');
    await expect(page.locator('.reader-discussion-link')).toContainText('Hacker News (38 comments)');
    await expect(page.locator('.reader-star-btn')).toHaveAttribute('aria-pressed', 'true');
    await expect(page.locator('.reader-quick-tools')).toContainText('In Queue');
    const boardViewportWidth = page.viewportSize()?.width ?? 1280;
    if (boardViewportWidth <= 1020) {
      await expect(page.locator('.reader-compact-tools')).toBeVisible();
      await page.locator('.reader-compact-toc > summary').click();
      await expect(page.locator('.reader-compact-toc .reader-toc')).toBeVisible();
    }
    await assertNoHorizontalOverflow('/boards/{id}/read/40001 (Ask HN prose)');
    const boardProseBox = await page.locator('.reader-prose').boundingBox();
    expect(boardProseBox).toBeTruthy();
    expect(boardProseBox!.width).toBeLessThanOrEqual(960);
    await assertAccessible(page, '/boards/{id}/read/40001 (Ask HN prose)');

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${boardId}/read/40002`,
      `/boards/${boardId}/read/40002`
    );
    await expect(page.locator('.board-reader-fallback')).toBeVisible();
    await expect(page.locator('.board-reader-fallback')).toContainText('PDF document');
    await expect(page.locator('.board-reader-fallback')).toContainText('Open PDF');
    await expect(page.locator('.board-reader-fallback')).toContainText(
      'Open Hacker News Discussion (64 comments)'
    );
    await expect(page.locator('.js-font-dec')).toHaveCount(0);
    await expect(page.locator('.js-font-inc')).toHaveCount(0);
    await assertAccessible(page, '/boards/{id}/read/40002 (PDF fallback card)');
  });

  test('Cast & TV modal passes axe WCAG AA, overflow, and offline network checks in light & dark modes', async ({
    page,
  }) => {
    await page.context().addCookies(sessionCookies);
    await gotoAndAssertOk(page, baseUrl, '/', '/');

    const castBtn = page.locator('#roche-cast-btn');
    const castDialog = page.locator('#roche-cast-dialog');

    await expect(castBtn).toBeVisible();
    await expect(castBtn).toHaveAttribute('aria-haspopup', 'dialog');

    const assertNoOverflow = async (label: string) => {
      const { scrollWidth, clientWidth } = await page.evaluate(() => ({
        scrollWidth: document.documentElement.scrollWidth,
        clientWidth: document.documentElement.clientWidth,
      }));
      expect(
        scrollWidth,
        `${label}: horizontal overflow (${scrollWidth} > ${clientWidth})`
      ).toBeLessThanOrEqual(clientWidth);
    };

    // Light mode
    await castBtn.click();
    await expect(castDialog).toBeVisible();
    await expect(castDialog.locator('#cast-pairing-code')).toBeVisible();
    await expect(castDialog.locator('#cast-chromecast-heading')).toBeVisible();
    await assertNoOverflow('Cast & TV modal (light)');
    await assertAccessible(page, 'Cast & TV modal (light)');
    await castDialog.locator('.js-modal-close').click();
    await expect(castDialog).not.toBeVisible();

    // Dark mode
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await flushCssTransitions(page);
    await castBtn.click();
    await expect(castDialog).toBeVisible();
    await assertNoOverflow('Cast & TV modal (dark)');
    await assertAccessible(page, 'Cast & TV modal (dark)');
    await castDialog.locator('.js-modal-close').click();
    await expect(castDialog).not.toBeVisible();

    // Restore light mode
    await page.locator('#roche-theme-toggle').click();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
    await flushCssTransitions(page);
  });

  test('Queue Finish button turns into Rank button, preserves focus, and handles sibling dismiss + In Progress', async ({
    page,
  }) => {
    await page.context().addCookies(sessionCookies);
    const stamp = Date.now();
    const titleA = `Two-Step Finish Book A ${stamp}`;
    const titleB = `Two-Step Finish Book B ${stamp}`;
    const startedTitle = `Started In-Progress Book ${stamp}`;

    await gotoAndAssertOk(page, baseUrl, '/queue', '/queue');
    for (const [title, action] of [
      [titleA, 'want'],
      [titleB, 'want'],
      [startedTitle, 'started'],
    ] as const) {
      await page.locator('#queue-add-title').fill(title);
      await page.locator('#queue-add-kind').selectOption('book');
      await page.locator('#queue-add-action').selectOption(action);
      await Promise.all([
        page.waitForResponse(
          (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/quick-log')
        ),
        page.locator('aside.queue-rail details form button[type="submit"]').click(),
      ]);
    }

    const rowA = page.locator('.queue-item-row', { hasText: titleA });
    const rowB = page.locator('.queue-item-row', { hasText: titleB });
    const startedRow = page.locator('.catalog-progress-row', { hasText: startedTitle });
    await expect(rowA).toBeVisible();
    await expect(rowB).toBeVisible();
    await expect(startedRow).toBeVisible();

    // 1. Finish the In Progress book -> turns into Rank and survives temporary search filter unmount
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/catalog/entries/') && r.url().endsWith('/log')
      ),
      startedRow.locator('button[data-queue-action="finish"]').click(),
    ]);
    await expect(startedRow.locator('button[data-queue-action="rank"]')).toBeVisible();

    const filterInput = page.locator('#queue-filter-input');
    await filterInput.fill(titleA);
    await expect(startedRow).toHaveCount(0);
    await filterInput.fill('');
    await expect(startedRow.locator('button[data-queue-action="rank"]')).toBeVisible();

    // Dismissing the finished In Progress row removes it locally without sending an abandoned log
    let unexpectedLogRequest = false;
    const onReq = (req: { method: () => string; url: () => string }) => {
      if (
        (req.method() === 'POST' && req.url().endsWith('/log')) ||
        (req.method() === 'DELETE' && req.url().includes('/api/v1/catalog/want/'))
      ) {
        unexpectedLogRequest = true;
      }
    };
    page.on('request', onReq);
    await startedRow.locator('button[data-queue-action="dismiss"]').click();
    await expect(startedRow).toHaveCount(0);

    // 2. Finish Book B and dismiss it locally while testing sibling survival
    page.off('request', onReq);
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/')
      ),
      rowB.locator('button[data-queue-action="finish"]').click(),
    ]);
    await expect(rowB.locator('button[data-queue-action="rank"]')).toBeVisible();

    // 3. Keyboard-only Finish -> Enter -> Rank focus retention on Book A
    const finishBtnA = rowA.locator('button[data-queue-action="finish"]');
    await finishBtnA.focus();
    await Promise.all([
      page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          r.url().includes('/api/v1/catalog/want/') &&
          r.url().includes('/complete/')
      ),
      page.keyboard.press('Enter'),
    ]);
    const rankBtnA = rowA.locator('button[data-queue-action="rank"]');
    await expect(rankBtnA).toBeVisible();
    await expect(rankBtnA).toHaveText(/Rank/);
    await expect(rankBtnA).toBeFocused();
    await flushCssTransitions(page);
    await assertAccessible(page, '/queue (after Finish -> Rank state)');

    // Dismissing finished Book B does not send DELETE and preserves Book A's Rank button
    page.on('request', onReq);
    await rowB.locator('button[data-queue-action="dismiss"]').click();
    await expect(rowB).toHaveCount(0);
    await expect(rankBtnA).toBeVisible();
    expect(unexpectedLogRequest).toBe(false);
    page.off('request', onReq);

    // Second Enter on focused Rank button navigates straight to ranking
    await rankBtnA.focus();
    await page.keyboard.press('Enter');
    await expect(page).toHaveURL(/\/rank\/books\?focus=/);
  });

  test('Inbox and Boards automatically append older pages on scroll, handle retry without spinning, and pass axe checks', async ({
    page,
  }) => {
    await page.context().addCookies(sessionCookies);

    // Seed a dedicated feed with 45 unread items (40 on page 1, 5 remaining)
    // plus a 60-story board (30 on page 1, 30 buffered on page 2).
    const apiPairCode = runServerCli(
      serverBin,
      ['--data-dir', dataDir!, 'pair'],
      dataDir!
    ).trim();
    const pairRes = await fetch(`${baseUrl}/api/v1/auth/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ device_name: 'a11y-scroll-seeder', pairing_code: apiPairCode }),
    });
    expect(pairRes.status).toBe(200);
    const { token } = (await pairRes.json()) as { token: string };

    const feedId = 'a11y-feed-autoscroll';
    const baseMs = Date.now() - 60_000;
    const snapIso = new Date(baseMs).toISOString();
    const hlcMs = String(Date.now()).padStart(15, '0');
    const itemCount = 45;
    const seededItems = Array.from({ length: itemCount }, (_, idx) => {
      const num = idx + 1;
      const iso = new Date(baseMs - idx * 60_000).toISOString();
      return {
        id: `a11y-scroll-item-${String(num).padStart(2, '0')}`,
        kind: 'article',
        title: `Auto-Scroll Dispatch #${num}`,
        url: `https://scroll.example.org/dispatch-${num}`,
        summary: `Summary for dispatch #${num}.`,
        published_at: iso,
        created_at: iso,
        updated_at: iso,
        hlc: `${hlcMs}-${String(num + 10).padStart(4, '0')}-a11y-scroll`,
        content: {
          content_type: 'article',
          content_html: `<article><p>Body for dispatch #${num}.</p></article>`,
        },
        state: {
          inbox_state: 'unread',
          progress: 0.0,
          interaction_updated_at: iso,
          hlc: `${hlcMs}-${String(num + 10).padStart(4, '0')}-a11y-scroll`,
        },
      };
    });

    const boardStories = Array.from({ length: 60 }, (_, idx) => {
      const rank = idx + 1;
      const extId = String(50000 + rank);
      return {
        external_id: extId,
        rank,
        title: `Auto-Scroll Board Story #${rank}`,
        url: `https://board-scroll.example.org/story-${rank}`,
        discussion_url: `https://news.ycombinator.com/item?id=${extId}`,
        author: 'scroller',
        domain: 'board-scroll.example.org',
        published_at: snapIso,
        score: 300 - idx * 4,
        comment_count: 15 + idx,
        summary: null,
        self_text_html: null,
        metadata_json: '{}',
        fetched_at: snapIso,
      };
    });

    const syncRes = await fetch(`${baseUrl}/api/v1/sync/peer`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({
        peer_id: 'a11y-scroll-seeder',
        since_seq: 0,
        entries: [
          {
            id: feedId,
            kind: 'publication',
            title: 'Scroll Dispatch',
            url: 'https://scroll.example.org/feed.xml',
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0001-a11y-scroll`,
            collection_spec: { role: 'feed' },
            feed_source: {
              feed_url: 'https://scroll.example.org/feed.xml',
              source_type: 'rss',
              feed_title: 'Scroll Dispatch',
              poll_interval: 60,
              is_active: true,
              hlc: `${hlcMs}-0001-a11y-scroll`,
            },
          },
          ...seededItems,
        ],
        collection_entries: seededItems.map((entry, idx) => ({
          collection_id: feedId,
          entry_id: entry.id,
          added_at: entry.created_at,
          hlc: `${hlcMs}-${String(idx + 100).padStart(4, '0')}-a11y-scroll`,
        })),
        boards: [
          {
            id: '',
            adapter_type: 'hacker_news',
            source_key: 'best',
            source_url: 'https://news.ycombinator.com/best',
            source_config_json: '{"section":"best"}',
            title: 'HN Best Auto-Scroll',
            poll_interval: 30,
            order_mode: 'ranked',
            is_active: true,
            last_polled_at: snapIso,
            last_polled_by: 'a11y-scroll-seeder',
            snapshot_fetched_at: snapIso,
            snapshot_hlc: `${hlcMs}-0201-a11y-scroll`,
            created_at: snapIso,
            updated_at: snapIso,
            hlc: `${hlcMs}-0200-a11y-scroll`,
            snapshot_items: boardStories,
          },
        ],
      }),
    });
    expect(syncRes.status).toBe(200);

    const feedsRes = await fetch(`${baseUrl}/api/v1/feeds`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(feedsRes.status).toBe(200);
    const { feeds: syncedFeeds } = (await feedsRes.json()) as {
      feeds: Array<{ id: string; title: string }>;
    };
    const scrollFeed = syncedFeeds.find((f) => f.title === 'Scroll Dispatch');
    expect(scrollFeed).toBeTruthy();

    // 1. Legacy ?page=2 is canonicalized away; page 1 renders 40 items + visible load-more sentinel.
    await gotoAndAssertOk(page, baseUrl, `/?feed=${encodeURIComponent(scrollFeed!.id)}&page=2`, '/');
    await expect(page).not.toHaveURL(/[?&]page=/);
    const streamRows = page.locator('.home-stream-list .inbox-row');
    await expect(streamRows).toHaveCount(40);
    await expect(page.locator('.inbox-load-more-footer')).toBeVisible();
    await expect(page.locator('nav.pager')).toHaveCount(0);
    await assertAccessible(page, '/?feed=... (with visible load-more footer)');

    // 2. Dismiss item #1 before scrolling so offset drift is exercised.
    await Promise.all([
      page.waitForResponse(
        (r) => r.request().method() === 'POST' && r.url().includes('/api/v1/items/') && r.url().endsWith('/dismiss')
      ),
      streamRows.first().locator('button[data-item-action="dismiss"]').click(),
    ]);
    await expect(streamRows).toHaveCount(39);

    // 3. Verify failed auto-load shows Retry without tight-looping, then recovers on manual click.
    let failedAttempts = 0;
    const failInboxRoute = async (route: import('@playwright/test').Route) => {
      failedAttempts += 1;
      await route.fulfill({
        status: 500,
        contentType: 'application/json',
        body: JSON.stringify({ title: 'Temporary error', detail: 'Simulated pagination failure' }),
      });
    };
    await page.route('**/api/v1/items/inbox*', failInboxRoute);
    await page.locator('.inbox-load-more-footer').scrollIntoViewIfNeeded();
    const retryBtn = page.locator('.inbox-load-more-btn');
    await expect(retryBtn).toHaveText('Retry loading more');
    await page.waitForTimeout(300);
    expect(failedAttempts).toBe(1);
    await page.unroute('**/api/v1/items/inbox*', failInboxRoute);

    await retryBtn.click();
    await expect(streamRows).toHaveCount(44);
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Auto-Scroll Dispatch #41' })
    ).toBeVisible();
    await expect(
      page.locator('.home-stream-list .inbox-row', { hasText: 'Auto-Scroll Dispatch #45' })
    ).toBeVisible();
    await expect(page.locator('.inbox-load-more-footer')).toHaveCount(0);

    await flushCssTransitions(page);
    await assertAccessible(page, '/?feed=... (after auto-scroll append)');

    // 4. Verify Boards auto-scroll appends buffered page 2 on scroll without clicking the button.
    const boardsRes = await fetch(`${baseUrl}/api/v1/boards`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    expect(boardsRes.status).toBe(200);
    const { boards: syncedBoards } = (await boardsRes.json()) as {
      boards: Array<{ id: string; title: string }>;
    };
    const scrollBoard = syncedBoards.find((b) => b.title === 'HN Best Auto-Scroll');
    expect(scrollBoard).toBeTruthy();

    await gotoAndAssertOk(
      page,
      baseUrl,
      `/boards/${encodeURIComponent(scrollBoard!.id)}`,
      `/boards/${encodeURIComponent(scrollBoard!.id)}`
    );
    const boardRows = page.locator('#roche-board-list .board-row');
    await expect(boardRows).toHaveCount(30);
    await expect(page.locator('.board-load-more .js-board-load-more')).toBeVisible();
    await assertAccessible(page, '/boards (with visible load-more sentinel)');

    await page.locator('.board-load-more').scrollIntoViewIfNeeded();
    await expect(boardRows).toHaveCount(60);
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="50031"]')
    ).toBeVisible();
    await expect(
      page.locator('#roche-board-list .board-row[data-external-id="50060"]')
    ).toHaveCount(1);
    await flushCssTransitions(page);
    await assertAccessible(page, '/boards (after auto-scroll append)');
  });

  test('FeedFavicon fetches candidate 0 (/favicon.ico) first, short-circuits on load, and falls back in order', async ({
    page,
  }) => {
    await page.context().addCookies(sessionCookies);
    // Playwright's Chromium Fetch interception (`_isFavicon`) silently fails bare `/favicon.ico`
    // requests before firing `page.on('request')`/`page.route()`, whereas Chromium emits CDP
    // `Network.requestWillBeSent` at the real network layer only when Blink actually initiates a fetch.
    const cdp = await page.context().newCDPSession(page);
    let cdpEditorialRequests: string[] = [];
    const onCdpRequest = (ev: { request?: { url?: string } }) => {
      const url = ev.request?.url;
      if (
        url &&
        (url.startsWith('https://editorial.example/') ||
          url === 'https://icons.duckduckgo.com/ip3/editorial.example.ico')
      ) {
        cdpEditorialRequests.push(url);
      }
    };

    try {
      await cdp.send('Network.enable');
      cdp.on('Network.requestWillBeSent', onCdpRequest);

      // 1. Offline fallback chain order: /favicon.ico -> /apple-touch-icon.png -> DDG -> monogram.
      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      const editorialCard = page.locator('.feed-card', { hasText: 'Editorial Essays' }).first();
      await expect(editorialCard).toBeVisible();
      const editorialBadge = editorialCard.locator('.feed-favicon');
      await expect
        .poll(() => cdpEditorialRequests)
        .toEqual([
          'https://editorial.example/favicon.ico',
          'https://editorial.example/apple-touch-icon.png',
          'https://icons.duckduckgo.com/ip3/editorial.example.ico',
        ]);
      await expect(editorialBadge).not.toHaveClass(/is-loaded/);
      await expect(editorialBadge.locator('img')).toHaveCount(0);
      await expect(editorialBadge).toHaveText('E');

      // 2. Short-circuit on load: after `/favicon.ico` fails, fulfilling `/apple-touch-icon.png`
      //    with a valid 1x1 PNG activates `.is-loaded`, hides the monogram letter, and never fetches DDG.
      const png1x1 = Buffer.from(
        'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8b8AAAAASUVORK5CYII=',
        'base64'
      );
      cdpEditorialRequests = [];
      await page.route('https://editorial.example/apple-touch-icon.png', async (route) => {
        await route.fulfill({
          status: 200,
          contentType: 'image/png',
          body: png1x1,
        });
      });

      await gotoAndAssertOk(page, baseUrl, '/feeds', '/feeds');
      const loadedCard = page.locator('.feed-card', { hasText: 'Editorial Essays' }).first();
      const loadedBadge = loadedCard.locator('.feed-favicon');
      await expect(loadedBadge).toHaveClass(/is-loaded/);
      await expect(loadedBadge.locator('img')).toHaveAttribute(
        'src',
        'https://editorial.example/apple-touch-icon.png'
      );
      await expect(loadedBadge).toHaveText('');
      expect(cdpEditorialRequests).toEqual([
        'https://editorial.example/favicon.ico',
        'https://editorial.example/apple-touch-icon.png',
      ]);
      await assertAccessible(page, '/feeds (with loaded favicon)');
      await page.unroute('https://editorial.example/apple-touch-icon.png');
    } finally {
      cdp.off('Network.requestWillBeSent', onCdpRequest);
      await cdp.detach().catch(() => {});
    }
  });
});
