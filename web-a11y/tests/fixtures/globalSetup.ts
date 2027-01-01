import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { seedFixtures } from './seed';
import {
  resolveServerBinary,
  runServerCli,
  SEED_TEMPLATE_BIN_ENV,
  SEED_TEMPLATE_DIR_ENV,
  serverBinaryFingerprint,
} from './serverHarness';

/**
 * Seeds the default fixture database once per Playwright run into a scratch `seedDir`, then
 * snapshots it via `roche-server backup --no-compress -o <templateDir>/roche.db`.
 *
 * `backup --no-compress -o` executes SQLite's online `VACUUM INTO`, switches the snapshot to
 * `journal_mode = DELETE`, verifies snapshot integrity (`PRAGMA quick_check`), and closes the
 * SQLite pool cleanly, producing an immutable single-file `roche.db` with zero
 * `-wal`/`-shm`/`-journal` sidecars. Every CLI command runs through `runServerCli`, preserving
 * strict offline outbound-network checks.
 */
export default async function globalSetup(): Promise<() => Promise<void>> {
  const serverBin = resolveServerBinary();
  const binFingerprint = serverBinaryFingerprint(serverBin);
  const templateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'roche-web-a11y-seed-template-'));

  try {
    const seedDir = fs.mkdtempSync(path.join(os.tmpdir(), 'roche-web-a11y-seed-src-'));
    try {
      seedFixtures(serverBin, seedDir);
      runServerCli(
        serverBin,
        [
          '--data-dir',
          seedDir,
          'backup',
          '--no-compress',
          '-o',
          path.join(templateDir, 'roche.db'),
        ],
        seedDir,
      );
    } finally {
      fs.rmSync(seedDir, { recursive: true, force: true });
    }

    const templateEntries = fs.readdirSync(templateDir).toSorted();
    if (templateEntries.length !== 1 || templateEntries[0] !== 'roche.db') {
      throw new Error(
        `Expected seed template dir to contain only roche.db, found: [${templateEntries.join(', ')}]`,
      );
    }

    process.env[SEED_TEMPLATE_DIR_ENV] = templateDir;
    process.env[SEED_TEMPLATE_BIN_ENV] = binFingerprint;
  } catch (err) {
    fs.rmSync(templateDir, { recursive: true, force: true });
    throw err;
  }

  return async () => {
    delete process.env[SEED_TEMPLATE_DIR_ENV];
    delete process.env[SEED_TEMPLATE_BIN_ENV];
    fs.rmSync(templateDir, { recursive: true, force: true });
  };
}
