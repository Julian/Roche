import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, configureApiAuthBridge } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { AntennaPodImportReport } from '../api/types';
import {
  formatAntennaPodImportSummary,
  formatBackupFileSize,
  hasAntennaPodImportChanges,
  MAX_ANTENNAPOD_DB_BYTES,
  MIN_SQLITE_DB_BYTES,
  SQLITE_HEADER_LENGTH,
  validateAntennaPodFileHeader,
} from './antennapodImport';

function sqliteHeaderBytes(extra = 0): Uint8Array<ArrayBuffer> {
  const bytes = new Uint8Array(new ArrayBuffer(SQLITE_HEADER_LENGTH + extra));
  const magic = 'SQLite format 3\0';
  for (let i = 0; i < magic.length; i += 1) {
    bytes[i] = magic.charCodeAt(i);
  }
  return bytes;
}

function emptyReport(overrides: Partial<AntennaPodImportReport> = {}): AntennaPodImportReport {
  return {
    dry_run: false,
    feeds_created: 0,
    feeds_matched: 0,
    feeds_updated: 0,
    feeds_skipped: 0,
    episodes_created: 0,
    episodes_updated: 0,
    episodes_skipped: 0,
    finished_logged: 0,
    favorites_added: 0,
    chapters_imported: 0,
    queue_items_restored: 0,
    warning_count: 0,
    warnings: [],
    ...overrides,
  };
}

describe('validateAntennaPodFileHeader', () => {
  it('accepts a valid SQLite 3 header within [MIN_SQLITE_DB_BYTES, 512 MiB]', () => {
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(), MIN_SQLITE_DB_BYTES)).toBeNull();
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(), 4096)).toBeNull();
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(8), MAX_ANTENNAPOD_DB_BYTES)).toBeNull();
  });

  it('rejects empty or invalid sizes', () => {
    expect(validateAntennaPodFileHeader(new Uint8Array(0), 0)).toMatch(/empty/i);
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(), -1)).toMatch(/empty/i);
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(), Number.NaN)).toMatch(/empty/i);
  });

  it('rejects files larger than 512 MiB', () => {
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(), MAX_ANTENNAPOD_DB_BYTES + 1)).toMatch(
      /512 MiB/i,
    );
  });

  it('rejects files shorter than 16 bytes or truncated below MIN_SQLITE_DB_BYTES (100 bytes)', () => {
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes().subarray(0, 15), 15)).toMatch(
      /too small/i,
    );
    expect(validateAntennaPodFileHeader(sqliteHeaderBytes(), MIN_SQLITE_DB_BYTES - 1)).toMatch(
      /too small|truncated/i,
    );
  });

  it('rejects ZIP archives (including empty ZIP magic PK\\x05\\x06) with an actionable export hint', () => {
    const zip = new Uint8Array(32);
    zip[0] = 0x50;
    zip[1] = 0x4b;
    zip[2] = 0x03;
    zip[3] = 0x04;
    const msg = validateAntennaPodFileHeader(zip, 1024);
    expect(msg).toMatch(/ZIP archive/i);
    expect(msg).toContain('Settings → Import/Export → Database Export');

    const emptyZip = new Uint8Array(22);
    emptyZip[0] = 0x50;
    emptyZip[1] = 0x4b;
    emptyZip[2] = 0x05;
    emptyZip[3] = 0x06;
    const emptyZipMsg = validateAntennaPodFileHeader(emptyZip, emptyZip.length);
    expect(emptyZipMsg).toMatch(/ZIP archive/i);
    expect(emptyZipMsg).toContain('Settings → Import/Export → Database Export');
  });

  it('rejects OPML and XML files (including UTF-8 BOM and leading whitespace) with OPML Import guidance', () => {
    const enc = new TextEncoder();

    const opml = enc.encode('<opml version="2.0"><body/></opml>');
    const opmlErr = validateAntennaPodFileHeader(opml, opml.length);
    expect(opmlErr).toBe(
      'This looks like an OPML/XML file. Use OPML Import above for feed lists, or export a full backup via AntennaPod Settings → Import/Export → Database Export.',
    );

    const xmlWithBomAndSpace = new Uint8Array([
      0xef,
      0xbb,
      0xbf,
      ...enc.encode('  \n\t<?XML version="1.0" encoding="utf-8"?><opml/>'),
    ]);
    expect(validateAntennaPodFileHeader(xmlWithBomAndSpace, xmlWithBomAndSpace.length)).toBe(
      opmlErr,
    );

    const shortOpml = enc.encode('<opml/>');
    expect(validateAntennaPodFileHeader(shortOpml, shortOpml.length)).toBe(opmlErr);
  });

  it('rejects non-SQLite headers including missing NUL terminator with Database Export guidance', () => {
    const badNull = sqliteHeaderBytes();
    badNull[15] = 0x20;
    const msg = validateAntennaPodFileHeader(badNull, 1024);
    expect(msg).toMatch(/SQLite 3/i);
    expect(msg).toContain('Settings → Import/Export → Database Export');

    const randomBin = new Uint8Array(32).fill(0x42);
    const binMsg = validateAntennaPodFileHeader(randomBin, randomBin.length);
    expect(binMsg).toMatch(/SQLite 3/i);
    expect(binMsg).toContain('Settings → Import/Export → Database Export');
  });
});

describe('formatBackupFileSize', () => {
  it('formats bytes, KiB, and MiB cleanly', () => {
    expect(formatBackupFileSize(0)).toBe('0 B');
    expect(formatBackupFileSize(512)).toBe('512 B');
    expect(formatBackupFileSize(1536)).toBe('1.5 KiB');
    expect(formatBackupFileSize(420 * 1024)).toBe('420 KiB');
    expect(formatBackupFileSize(2.5 * 1024 * 1024)).toBe('2.5 MiB');
    expect(formatBackupFileSize(24 * 1024 * 1024)).toBe('24 MiB');
  });
});

describe('hasAntennaPodImportChanges', () => {
  it('detects whether any imported field has changes', () => {
    expect(hasAntennaPodImportChanges(emptyReport())).toBe(false);
    expect(hasAntennaPodImportChanges(emptyReport({ feeds_matched: 5, feeds_skipped: 1 }))).toBe(
      false,
    );
    expect(hasAntennaPodImportChanges(emptyReport({ feeds_created: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ feeds_updated: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ episodes_created: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ episodes_updated: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ finished_logged: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ favorites_added: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ chapters_imported: 1 }))).toBe(true);
    expect(hasAntennaPodImportChanges(emptyReport({ queue_items_restored: 1 }))).toBe(true);
  });
});

describe('formatAntennaPodImportSummary', () => {
  it('formats rich import and preview summaries with proper singular/plural forms', () => {
    const imported = formatAntennaPodImportSummary(
      emptyReport({
        dry_run: false,
        feeds_created: 1,
        episodes_created: 1,
        finished_logged: 2,
        favorites_added: 1,
        chapters_imported: 1,
        queue_items_restored: 3,
      }),
    );
    expect(imported).toBe(
      'Imported 1 new podcast, 1 episode, 2 finished, 1 starred, 1 chapter, 3 Up Next',
    );

    const preview = formatAntennaPodImportSummary(
      emptyReport({
        dry_run: true,
        feeds_created: 4,
        feeds_updated: 2,
        episodes_created: 120,
        episodes_updated: 5,
        warning_count: 1,
      }),
    );
    expect(preview).toBe(
      'Preview: 4 new podcasts, 2 podcasts updated, 120 new episodes, 5 episodes updated (1 warning)',
    );
  });

  it('handles already-up-to-date and empty backups cleanly', () => {
    expect(formatAntennaPodImportSummary(emptyReport({ feeds_matched: 3 }))).toBe(
      'All 3 podcasts already up to date',
    );
    expect(
      formatAntennaPodImportSummary(
        emptyReport({ dry_run: true, feeds_matched: 1, warning_count: 2 }),
      ),
    ).toBe('Preview: All 1 podcast already up to date (2 warnings)');
    expect(formatAntennaPodImportSummary(emptyReport({ dry_run: true }))).toBe(
      'Preview: No podcasts or episodes found to import',
    );
  });
});

describe('endpoints.feeds.importAntennaPod', () => {
  const originalFetch = globalThis.fetch;

  afterEach(() => {
    globalThis.fetch = originalFetch;
    configureApiAuthBridge({
      getCsrfToken: () => null,
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });
  });

  it('POSTs raw binary bytes with application/octet-stream, query flags, CSRF header, and AbortSignal', async () => {
    configureApiAuthBridge({
      getCsrfToken: () => 'csrf-tok-1',
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });

    const report = emptyReport({ dry_run: true, feeds_created: 2, episodes_created: 10 });
    const fetchMock = vi.fn<typeof fetch>(
      async () =>
        new Response(JSON.stringify(report), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    globalThis.fetch = fetchMock;

    const blob = new Blob([sqliteHeaderBytes(16)], { type: 'application/x-sqlite3' });
    const ac = new AbortController();
    const res = await endpoints.feeds.importAntennaPod(blob, {
      dryRun: true,
      background: false,
      signal: ac.signal,
    });

    expect(res).toEqual(report);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('/api/v1/import/antennapod?dry_run=true&background=false');
    expect(init?.method).toBe('POST');
    expect(init?.body).toBe(blob);
    expect(init?.signal).toBe(ac.signal);
    const hdrs = init?.headers as Headers;
    expect(hdrs.get('Content-Type')).toBe('application/octet-stream');
    expect(hdrs.get('Accept')).toBe('application/json');
    expect(hdrs.get('X-Roche-Csrf')).toBe('csrf-tok-1');
  });

  it('retries binary upload once on 403 CSRF error and surfaces 400 Problem Details as ApiError', async () => {
    let csrf = 'stale-csrf';
    configureApiAuthBridge({
      getCsrfToken: () => csrf,
      refreshCsrfToken: async () => {
        csrf = 'fresh-csrf';
        return csrf;
      },
      onUnauthorized: () => {},
    });

    const buf = sqliteHeaderBytes(4).buffer;
    const okReport = emptyReport({ dry_run: false, feeds_created: 1 });
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ title: 'Forbidden', detail: 'Invalid CSRF token' }), {
          status: 403,
          headers: { 'Content-Type': 'application/problem+json' },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(okReport), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
    globalThis.fetch = fetchMock;

    const res = await endpoints.feeds.importAntennaPod(buf, { dryRun: false, background: true });
    expect(res).toEqual(okReport);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(fetchMock.mock.calls[1]![0]).toBe(
      '/api/v1/import/antennapod?dry_run=false&background=true',
    );
    expect(fetchMock.mock.calls[1]![1]?.body).toBe(buf);
    expect((fetchMock.mock.calls[1]![1]?.headers as Headers | undefined)?.get('X-Roche-Csrf')).toBe(
      'fresh-csrf',
    );

    // Now test 400 Problem Details
    globalThis.fetch = vi.fn<typeof fetch>(
      async () =>
        new Response(
          JSON.stringify({
            title: 'Bad Request',
            detail: 'Missing required AntennaPod Feeds table.',
          }),
          {
            status: 400,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
    );
    await expect(endpoints.feeds.importAntennaPod(buf, { dryRun: true })).rejects.toMatchObject({
      name: 'ApiError',
      status: 400,
      message: 'Missing required AntennaPod Feeds table.',
    } satisfies Partial<ApiError>);
  });
});
