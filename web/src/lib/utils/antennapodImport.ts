import type { AntennaPodImportReport } from '../api/types';

/** Must match the server/core upload cap (`512 * 1024 * 1024`). */
export const MAX_ANTENNAPOD_DB_BYTES = 512 * 1024 * 1024;

/** Minimum valid SQLite 3 database header size (`100` bytes), matching `core/src/feeds/antennapod.rs`. */
export const MIN_SQLITE_DB_BYTES = 100;

/** SQLite 3 database header magic: `"SQLite format 3\0"` (16 bytes). */
export const SQLITE_HEADER_LENGTH = 16;

/** Number of leading bytes read locally to detect SQLite magic or XML/OPML/ZIP files. */
export const ANTENNAPOD_HEADER_PROBE_BYTES = 64;

const SQLITE_MAGIC_BYTES = new Uint8Array([
  0x53, 0x51, 0x4c, 0x69, 0x74, 0x65, 0x20, 0x66,
  0x6f, 0x72, 0x6d, 0x61, 0x74, 0x20, 0x33, 0x00,
]);

function looksLikeXmlOrOpml(bytes: Uint8Array): boolean {
  let offset = 0;
  // Skip UTF-8 BOM (EF BB BF) if present
  if (bytes.length >= 3 && bytes[0] === 0xef && bytes[1] === 0xbb && bytes[2] === 0xbf) {
    offset = 3;
  }
  while (
    offset < bytes.length &&
    (bytes[offset] === 0x20 ||
      bytes[offset] === 0x09 ||
      bytes[offset] === 0x0a ||
      bytes[offset] === 0x0d)
  ) {
    offset += 1;
  }
  const end = Math.min(bytes.length, offset + 12);
  let prefix = '';
  for (let i = offset; i < end; i += 1) {
    prefix += String.fromCharCode(bytes[i]!);
  }
  const lower = prefix.toLowerCase();
  return lower.startsWith('<?xml') || lower.startsWith('<opml');
}

function pluralize(count: number, singular: string, plural = `${singular}s`): string {
  return `${count} ${count === 1 ? singular : plural}`;
}

function looksLikeZipArchive(bytes: Uint8Array): boolean {
  if (bytes.length < 4 || bytes[0] !== 0x50 || bytes[1] !== 0x4b) {
    return false;
  }
  return (
    (bytes[2] === 0x03 && bytes[3] === 0x04) ||
    (bytes[2] === 0x05 && bytes[3] === 0x06)
  );
}

/**
 * Validates size and SQLite 3 magic header locally before uploading an AntennaPod backup.
 * Mirrors `core/src/feeds/antennapod.rs::validate_antennapod_db_header`.
 * Returns a human-readable error message when invalid, or `null` when valid.
 */
export function validateAntennaPodFileHeader(
  bytes: Uint8Array,
  totalSize: number,
): string | null {
  if (!Number.isFinite(totalSize) || totalSize <= 0) {
    return 'The selected file is empty.';
  }
  if (totalSize > MAX_ANTENNAPOD_DB_BYTES) {
    return `Backup file exceeds the ${MAX_ANTENNAPOD_DB_BYTES / (1024 * 1024)} MiB size limit.`;
  }
  if (looksLikeZipArchive(bytes)) {
    return 'This looks like a ZIP archive, not an AntennaPod .db backup. Extract the .db file first, or export via AntennaPod Settings → Import/Export → Database Export.';
  }
  if (looksLikeXmlOrOpml(bytes)) {
    return 'This looks like an OPML/XML file. Use OPML Import above for feed lists, or export a full backup via AntennaPod Settings → Import/Export → Database Export.';
  }
  if (bytes.length < SQLITE_HEADER_LENGTH) {
    return 'File is too small to be a valid AntennaPod SQLite database.';
  }
  for (let i = 0; i < SQLITE_HEADER_LENGTH; i += 1) {
    if (bytes[i] !== SQLITE_MAGIC_BYTES[i]) {
      return 'Not a valid SQLite 3 database. Export a .db backup via AntennaPod Settings → Import/Export → Database Export.';
    }
  }
  if (totalSize < MIN_SQLITE_DB_BYTES) {
    return 'File is too small to be a valid AntennaPod SQLite database (truncated header).';
  }
  return null;
}

/** Formats byte counts into compact human-readable file sizes (e.g. `2.4 MiB`, `412 KiB`). */
export function formatBackupFileSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  const kib = bytes / 1024;
  if (kib < 1024) return `${kib < 10 ? kib.toFixed(1) : Math.round(kib)} KiB`;
  const mib = kib / 1024;
  return `${mib < 10 ? mib.toFixed(1) : Math.round(mib)} MiB`;
}

/** Returns whether an import report reflects at least one new or updated item/setting. */
export function hasAntennaPodImportChanges(report: AntennaPodImportReport): boolean {
  return (
    report.feeds_created > 0 ||
    report.feeds_updated > 0 ||
    report.episodes_created > 0 ||
    report.episodes_updated > 0 ||
    report.finished_logged > 0 ||
    report.favorites_added > 0 ||
    report.chapters_imported > 0 ||
    report.queue_items_restored > 0
  );
}

/** Formats a concise, editorial summary string suitable for toasts and status regions. */
export function formatAntennaPodImportSummary(report: AntennaPodImportReport): string {
  const warningSuffix =
    report.warning_count > 0
      ? ` (${pluralize(report.warning_count, 'warning')})`
      : '';

  const parts: string[] = [];
  if (report.feeds_created > 0) {
    parts.push(pluralize(report.feeds_created, 'new podcast'));
  }
  if (report.feeds_updated > 0) {
    parts.push(`${pluralize(report.feeds_updated, 'podcast')} updated`);
  }
  if (report.episodes_created > 0) {
    parts.push(
      report.episodes_updated > 0
        ? pluralize(report.episodes_created, 'new episode')
        : pluralize(report.episodes_created, 'episode'),
    );
  }
  if (report.episodes_updated > 0) {
    parts.push(`${pluralize(report.episodes_updated, 'episode')} updated`);
  }
  if (report.finished_logged > 0) {
    parts.push(`${report.finished_logged} finished`);
  }
  if (report.favorites_added > 0) {
    parts.push(`${report.favorites_added} starred`);
  }
  if (report.chapters_imported > 0) {
    parts.push(pluralize(report.chapters_imported, 'chapter'));
  }
  if (report.queue_items_restored > 0) {
    parts.push(`${report.queue_items_restored} Up Next`);
  }

  if (parts.length === 0) {
    if (report.feeds_matched > 0) {
      const base = `All ${pluralize(report.feeds_matched, 'podcast')} already up to date`;
      return `${report.dry_run ? 'Preview: ' : ''}${base}${warningSuffix}`;
    }
    const emptyBase = 'No podcasts or episodes found to import';
    return `${report.dry_run ? 'Preview: ' : ''}${emptyBase}${warningSuffix}`;
  }

  const prefix = report.dry_run ? 'Preview: ' : 'Imported ';
  return `${prefix}${parts.join(', ')}${warningSuffix}`;
}
