import type { InProgressRow, RankedEntryRow } from '../api/types';
import { entryKindLabel, extractDisplayHost, formatRelativeAge } from './format';

export type QueueSortOption = 'added_desc' | 'priority' | 'published_desc' | 'title_asc';

export const QUEUE_SORT_OPTIONS: ReadonlyArray<{ value: QueueSortOption; label: string }> = [
  { value: 'added_desc', label: 'Recently added' },
  { value: 'priority', label: 'Priority' },
  { value: 'published_desc', label: 'Newest published' },
  { value: 'title_asc', label: 'Title (A–Z)' },
];

function parseIsoTimestamp(iso: string | null | undefined): number | null {
  if (!iso) return null;
  const ts = Date.parse(iso);
  return Number.isFinite(ts) ? ts : null;
}

function compareNullableNumbersDesc(a: number | null, b: number | null): number {
  if (a !== null && b !== null) return b - a;
  if (a !== null) return -1;
  if (b !== null) return 1;
  return 0;
}

function effectiveReleaseYear(row: RankedEntryRow): number | null {
  const year = row.entry.release_year;
  if (year !== null && year !== undefined && Number.isFinite(year)) {
    return year;
  }
  const pubTs = parseIsoTimestamp(row.entry.published_at);
  if (pubTs !== null) {
    return new Date(pubTs).getUTCFullYear();
  }
  return null;
}

/** Must match `core/src/ranking/mod.rs::MEAN_TIE_EPSILON`. */
const MEAN_TIE_EPSILON = 1e-5;

function compareCodePoints(a: string, b: string): number {
  let i = 0;
  let j = 0;
  while (i < a.length && j < b.length) {
    const ca = a.codePointAt(i)!;
    const cb = b.codePointAt(j)!;
    if (ca !== cb) return ca < cb ? -1 : 1;
    i += ca > 0xffff ? 2 : 1;
    j += cb > 0xffff ? 2 : 1;
  }
  return a.length - b.length;
}

function toAsciiLower(raw: string): string {
  return raw.replace(/[A-Z]/g, (ch) => String.fromCharCode(ch.charCodeAt(0) + 32));
}

/** Matches Rust `core/src/ranking/bands.rs::cmp_title_id_ascii`. */
function compareTitleIdAscii(a: RankedEntryRow, b: RankedEntryRow): number {
  const titleCmp = compareCodePoints(toAsciiLower(a.entry.title), toAsciiLower(b.entry.title));
  if (titleCmp !== 0) return titleCmp;
  return compareCodePoints(a.entry.id, b.entry.id);
}

function compareIdsDesc(aId: string, bId: string): number {
  return compareCodePoints(bId, aId);
}

function finiteMean(row: RankedEntryRow): number {
  return Number.isFinite(row.score.mean) ? row.score.mean : 0;
}

/**
 * Sorts rows by descending `score.mean` with `MEAN_TIE_EPSILON` tie-banding
 * and ASCII-lowercase title + ID tie-breaking, ignoring display `row.rank`
 * (which the server overwrites with 1..N indices under non-priority sorts).
 */
function sortByPriority(rows: RankedEntryRow[]): RankedEntryRow[] {
  rows.sort((a, b) => finiteMean(b) - finiteMean(a) || compareTitleIdAscii(a, b));
  let idx = 0;
  while (idx < rows.length) {
    const baseMean = finiteMean(rows[idx]!);
    let tieEnd = idx + 1;
    while (tieEnd < rows.length && Math.abs(finiteMean(rows[tieEnd]!) - baseMean) <= MEAN_TIE_EPSILON) {
      tieEnd += 1;
    }
    if (tieEnd - idx > 1) {
      const band = rows.slice(idx, tieEnd).sort(compareTitleIdAscii);
      rows.splice(idx, tieEnd - idx, ...band);
    }
    idx = tieEnd;
  }
  return rows;
}

export function sortQueueRows(
  rows: readonly RankedEntryRow[],
  sort: QueueSortOption,
): RankedEntryRow[] {
  const copy = rows.slice();
  if (sort === 'priority') {
    return sortByPriority(copy);
  }
  copy.sort((a, b) => {
    switch (sort) {
      case 'added_desc': {
        const addedDiff = compareNullableNumbersDesc(
          parseIsoTimestamp(a.added_at),
          parseIsoTimestamp(b.added_at),
        );
        if (addedDiff !== 0) return addedDiff;
        const createdDiff = compareNullableNumbersDesc(
          parseIsoTimestamp(a.entry.created_at),
          parseIsoTimestamp(b.entry.created_at),
        );
        if (createdDiff !== 0) return createdDiff;
        return compareIdsDesc(a.entry.id, b.entry.id);
      }
      case 'published_desc': {
        const yearDiff = compareNullableNumbersDesc(
          effectiveReleaseYear(a),
          effectiveReleaseYear(b),
        );
        if (yearDiff !== 0) return yearDiff;
        const pubDiff = compareNullableNumbersDesc(
          parseIsoTimestamp(a.entry.published_at),
          parseIsoTimestamp(b.entry.published_at),
        );
        if (pubDiff !== 0) return pubDiff;
        const addedDiff = compareNullableNumbersDesc(
          parseIsoTimestamp(a.added_at),
          parseIsoTimestamp(b.added_at),
        );
        if (addedDiff !== 0) return addedDiff;
        return compareIdsDesc(a.entry.id, b.entry.id);
      }
      case 'title_asc':
        return compareTitleIdAscii(a, b);
    }
  });
  return copy;
}

function tokenizeQuery(query: string): string[] {
  return query
    .trim()
    .toLowerCase()
    .split(/\s+/)
    .filter(Boolean);
}

function matchesTokens(haystackParts: ReadonlyArray<string | null | undefined>, tokens: string[]): boolean {
  if (tokens.length === 0) return true;
  const haystack = haystackParts.filter(Boolean).join(' ').toLowerCase();
  return tokens.every((token) => haystack.includes(token));
}

export function filterQueueRows(
  rows: readonly RankedEntryRow[],
  query: string,
  kindFilter: string,
  titlePlain?: Readonly<Record<string, string>>,
): RankedEntryRow[] {
  const normalizedKind = kindFilter.trim();
  const hasKindFilter = normalizedKind !== '' && normalizedKind !== 'all';
  const tokens = tokenizeQuery(query);

  if (!hasKindFilter && tokens.length === 0) {
    return rows.slice();
  }

  return rows.filter((row) => {
    if (hasKindFilter && row.entry.kind !== normalizedKind) {
      return false;
    }
    if (tokens.length === 0) {
      return true;
    }
    const host = extractDisplayHost(row.entry.url);
    return matchesTokens(
      [
        row.entry.title,
        titlePlain?.[row.entry.id],
        row.entry.creators.join(' '),
        host,
        row.entry.url,
        entryKindLabel(row.entry.kind),
      ],
      tokens,
    );
  });
}

export function filterInProgressRows(
  rows: readonly InProgressRow[],
  query: string,
  kindFilter: string,
  titlePlain?: Readonly<Record<string, string>>,
): InProgressRow[] {
  const normalizedKind = kindFilter.trim();
  const hasKindFilter = normalizedKind !== '' && normalizedKind !== 'all';
  const tokens = tokenizeQuery(query);

  if (!hasKindFilter && tokens.length === 0) {
    return rows.slice();
  }

  return rows.filter((row) => {
    if (row.source === 'item') {
      const kind = row.item.entry_kind ?? 'article';
      if (hasKindFilter && kind !== normalizedKind) {
        return false;
      }
      if (tokens.length === 0) return true;
      return matchesTokens(
        [
          row.item.title,
          titlePlain?.[row.item.id],
          row.item.author,
          row.item.feed_title,
          extractDisplayHost(row.item.url),
          row.item.url,
          entryKindLabel(kind),
        ],
        tokens,
      );
    }
    if (hasKindFilter && row.entry.kind !== normalizedKind) {
      return false;
    }
    if (tokens.length === 0) return true;
    return matchesTokens(
      [
        row.entry.title,
        titlePlain?.[row.entry.id],
        row.entry.creators.join(' '),
        extractDisplayHost(row.entry.url),
        row.entry.url,
        entryKindLabel(row.entry.kind),
      ],
      tokens,
    );
  });
}

export function formatQueuedRelativeTime(
  iso: string | null | undefined,
  nowMs = Date.now(),
): string | null {
  if (!iso) return null;
  const age = formatRelativeAge(iso, nowMs);
  if (!age) return null;
  return `Queued ${age}`;
}
