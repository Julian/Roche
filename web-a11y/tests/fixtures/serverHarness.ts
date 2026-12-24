import { expect, type Browser, type BrowserContext, type Request } from '@playwright/test';
import { spawn, spawnSync, type ChildProcess } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';

const MAX_LOG_BYTES = 16 * 1024;
const FORBIDDEN_SERVER_LOG_PATTERNS = [
  'Blocked outbound HTTP request in offline mode',
  'Blocked outbound yt-dlp download in offline mode',
  'Feed poll failed',
  'Board poll failed',
] as const;

function resolveServerBinary(): string {
  if (process.env.ROCHE_SERVER_BIN) {
    return process.env.ROCHE_SERVER_BIN;
  }
  const repoRoot = path.resolve(__dirname, '..', '..', '..');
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

function matchesForbiddenServerLog(line: string): boolean {
  return FORBIDDEN_SERVER_LOG_PATTERNS.some((needle) => line.includes(needle));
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

export function runServerCli(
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
  const isYoutubeDeterministicThumb =
    parsed.origin === 'https://i.ytimg.com' &&
    hasNoCredsOrQuery &&
    /^\/vi\/[A-Za-z0-9_-]{11}\/hqdefault\.jpg$/.test(parsed.pathname);
  if (resourceType === 'image' && (isDdgFavicon || isOriginFavicon || isYoutubeDeterministicThumb)) {
    return 'abort-expected-favicon';
  }
  return 'block-unexpected';
}

export async function installOfflineBrowserGuard(
  context: BrowserContext,
  baseUrl: string,
  unexpectedExternalRequests: string[],
  isAllowedMockedRequest?: (req: Request) => boolean
): Promise<void> {
  const allowedOrigin = new URL(baseUrl).origin;
  const recordedRequests = new WeakSet<Request>();
  const recordUnexpected = (req: Request) => {
    if (recordedRequests.has(req) || isAllowedMockedRequest?.(req)) {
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

export interface RunningRocheServer {
  baseUrl: string;
  dataDir: string;
  serverBin: string;
  sessionCookies: Awaited<ReturnType<BrowserContext['cookies']>>;
  logTracker: ServerLogTracker;
  formatDiagnostics: () => string;
  hasExited: () => boolean;
  stop: () => Promise<void>;
}

export async function startSeededRocheServer(
  browser: Browser,
  seed: (serverBin: string, dataDir: string) => void
): Promise<RunningRocheServer> {
  const serverBin = resolveServerBinary();
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'roche-web-a11y-'));

  let serverProcess: ChildProcess | undefined;
  let serverClosedPromise: Promise<void> | undefined;
  let baseUrl = '';
  let logTracker = new ServerLogTracker();
  let serverExitInfo: string | null = null;
  let sessionCookies: Awaited<ReturnType<BrowserContext['cookies']>> = [];

  try {
    seed(serverBin, dataDir);

    // Mint the initial pairing code before spawning `serve` to avoid concurrent startup SQLite writes.
    const pairingCode = runServerCli(serverBin, ['--data-dir', dataDir, 'pair'], dataDir).trim();
    expect(pairingCode.length).toBeGreaterThan(0);

    const maxStartAttempts = 3;
    for (let attempt = 1; attempt <= maxStartAttempts; attempt++) {
      const port = await getFreePort();
      baseUrl = `http://127.0.0.1:${port}`;
      logTracker = new ServerLogTracker();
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
        logTracker.append('stdout', chunk);
      });
      child.stderr?.on('data', (chunk: Buffer) => {
        logTracker.append('stderr', chunk);
      });
      child.once('exit', (code: number | null, signal: NodeJS.Signals | null) => {
        serverExitInfo = `exit(code=${code}, signal=${signal})`;
      });
      child.once('error', (err: Error) => {
        serverExitInfo = `error(${err.message})`;
      });

      try {
        await waitForServer(baseUrl, child, () => logTracker.getRecentLogs());
        break;
      } catch (err) {
        await stopServerGracefully(child, serverClosedPromise);
        serverProcess = undefined;
        serverClosedPromise = undefined;
        logTracker.flush();
        if (attempt < maxStartAttempts && isAddrInUseError(err, logTracker.getRecentLogs())) {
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
      logTracker.assertNoNewOutboundViolations('beforeAll');
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      throw new Error(
        `beforeAll login failed against ${baseUrl}: ${msg}\n${formatServerDiagnostics(serverProcess, serverExitInfo, logTracker.getRecentLogs())}`,
        { cause: err }
      );
    } finally {
      await authContext.unrouteAll({ behavior: 'ignoreErrors' });
      await authContext.close();
    }
  } catch (err) {
    try {
      await stopServerGracefully(serverProcess, serverClosedPromise);
    } finally {
      if (fs.existsSync(dataDir)) {
        fs.rmSync(dataDir, { recursive: true, force: true });
      }
    }
    throw err;
  }

  return {
    baseUrl,
    dataDir,
    serverBin,
    sessionCookies,
    logTracker,
    formatDiagnostics: () =>
      formatServerDiagnostics(serverProcess, serverExitInfo, logTracker.getRecentLogs()),
    hasExited: () => serverExitInfo !== null,
    stop: async () => {
      try {
        await stopServerGracefully(serverProcess, serverClosedPromise);
        logTracker.flush();
        logTracker.assertNoNewOutboundViolations('afterAll');
      } finally {
        if (fs.existsSync(dataDir)) {
          fs.rmSync(dataDir, { recursive: true, force: true });
        }
      }
    },
  };
}
