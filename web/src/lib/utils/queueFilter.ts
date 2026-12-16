import type { InProgressRow, RankedEntryRow } from '../api/types';
import {
  entryKindLabel,
  extractDisplayHost,
  formatRelativeAge,
  stripMathDelimiters,
} from './format';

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

function compareIdsDesc(aId: string, bId: string): number {
  if (aId === bId) return 0;
  return bId > aId ? 1 : -1;
}

function compareIdsAsc(aId: string, bId: string): number {
  if (aId === bId) return 0;
  return aId > bId ? 1 : -1;
}

export function sortQueueRows(
  rows: readonly RankedEntryRow[],
  sort: QueueSortOption,
): RankedEntryRow[] {
  const copy = rows.slice();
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
      case 'priority': {
        if (a.rank !== b.rank) return a.rank - b.rank;
        const scoreDiff = b.score.mean - a.score.mean;
        if (scoreDiff !== 0) return scoreDiff;
        return compareIdsAsc(a.entry.id, b.entry.id);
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
      case 'title_asc': {
        const cmp = stripMathDelimiters(a.entry.title)
          .trim()
          .localeCompare(stripMathDelimiters(b.entry.title).trim(), undefined, {
            sensitivity: 'base',
            numeric: true,
          });
        if (cmp !== 0) return cmp;
        if (a.rank !== b.rank) return a.rank - b.rank;
        return compareIdsAsc(a.entry.id, b.entry.id);
      }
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
        stripMathDelimiters(row.entry.title),
        row.entry.creators.map((c) => stripMathDelimiters(c)).join(' '),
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
          stripMathDelimiters(row.item.title),
          row.item.author,
          row.item.author ? stripMathDelimiters(row.item.author) : null,
          row.item.feed_title,
          row.item.feed_title ? stripMathDelimiters(row.item.feed_title) : null,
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
        stripMathDelimiters(row.entry.title),
        row.entry.creators.map((c) => stripMathDelimiters(c)).join(' '),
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
