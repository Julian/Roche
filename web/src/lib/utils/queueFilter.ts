import type { InProgressRow, RankedEntryRow } from '../api/types';
import { entryKindLabel, extractDisplayHost, formatRelativeAge } from './format';

export type QueueSortOption = 'added_desc' | 'priority' | 'published_desc' | 'title_asc';

export const QUEUE_SORT_OPTIONS: ReadonlyArray<{ value: QueueSortOption; label: string }> = [
  { value: 'added_desc', label: 'Recently added' },
  { value: 'priority', label: 'Priority' },
  { value: 'published_desc', label: 'Newest published' },
  { value: 'title_asc', label: 'Title (A–Z)' },
];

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
  resolveDisplayTitle?: (url: string | null | undefined, originalTitle: string) => string,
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
    const basePlain = titlePlain?.[row.entry.id] ?? row.entry.title;
    const displayTitle = resolveDisplayTitle?.(row.entry.url, basePlain);
    const host = extractDisplayHost(row.entry.url);
    return matchesTokens(
      [
        row.entry.title,
        titlePlain?.[row.entry.id],
        displayTitle,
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
  resolveDisplayTitle?: (url: string | null | undefined, originalTitle: string) => string,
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
      const basePlain = titlePlain?.[row.item.id] ?? row.item.title;
      const displayTitle = resolveDisplayTitle?.(row.item.url, basePlain);
      return matchesTokens(
        [
          row.item.title,
          titlePlain?.[row.item.id],
          displayTitle,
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
    const basePlain = titlePlain?.[row.entry.id] ?? row.entry.title;
    const displayTitle = resolveDisplayTitle?.(row.entry.url, basePlain);
    return matchesTokens(
      [
        row.entry.title,
        titlePlain?.[row.entry.id],
        displayTitle,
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
