import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  type EntryKind,
  type InProgressRow,
  type RankedEntryRow,
} from '../api/types';
import { entryKindLabel, extractDisplayHost, formatRelativeAge } from './format';
import { matchesSearchTokens, stripUrlScheme, tokenizeSearchQuery } from './textSearch';
import { inferKindForCollectionMeta, parseEntryKind } from './viewMode/inference';

export type QueueSortOption = 'added_desc' | 'priority' | 'published_desc' | 'title_asc';

export function parseQueueKindParam(raw: string | null | undefined): string {
  return parseEntryKind(raw) ?? 'all';
}

/**
 * Maps legacy per-kind `?queue=` query params (e.g. `want:videos`, `want:watch`, `want:book`)
 * onto a unified Queue `EntryKind` filter, returning `null` for canonical all-queue tokens.
 */
export function legacyQueueSlugToKind(raw: string | null | undefined): EntryKind | null {
  const norm = raw?.trim().toLowerCase() ?? '';
  if (
    !norm ||
    norm === 'all' ||
    norm === 'queue' ||
    norm === 'read' ||
    norm === WANT_TO_READ_SLUG ||
    norm === WANT_TO_READ_COLLECTION_ID
  ) {
    return null;
  }
  return inferKindForCollectionMeta(norm, null);
}

/**
 * Resolves the active Queue `kind` filter from URL query params, normalizing case
 * (`?kind=MOVIE` -> `movie`) and transparently mapping legacy `?queue=` slugs when `?kind=` is absent.
 */
export function resolveQueueKindFromQuery(query: URLSearchParams): {
  kind: string;
  needsCanonicalSync: boolean;
} {
  const rawKind = query.get('kind');
  const rawQueue = query.get('queue');
  const parsedKind = parseQueueKindParam(rawKind);
  if (parsedKind !== 'all') {
    const needsCanonicalSync = rawKind !== parsedKind || query.has('queue');
    return { kind: parsedKind, needsCanonicalSync };
  }
  const legacyKind = legacyQueueSlugToKind(rawQueue);
  if (legacyKind) {
    return { kind: legacyKind, needsCanonicalSync: true };
  }
  return {
    kind: 'all',
    needsCanonicalSync: Boolean(rawKind || query.has('queue')),
  };
}

export const QUEUE_SORT_OPTIONS: ReadonlyArray<{ value: QueueSortOption; label: string }> = [
  { value: 'added_desc', label: 'Recently added' },
  { value: 'priority', label: 'Priority' },
  { value: 'published_desc', label: 'Newest published' },
  { value: 'title_asc', label: 'Title (A–Z)' },
];

export function filterQueueRows(
  rows: readonly RankedEntryRow[],
  query: string,
  kindFilter: string,
  titlePlain?: Readonly<Record<string, string>>,
  resolveDisplayTitle?: (url: string | null | undefined, originalTitle: string) => string,
  entryFeedTitles?: Readonly<Record<string, string>>,
): RankedEntryRow[] {
  const normalizedKind = kindFilter.trim();
  const hasKindFilter = normalizedKind !== '' && normalizedKind !== 'all';
  const trimmedQuery = query.trim();
  const tokens = trimmedQuery ? tokenizeSearchQuery(trimmedQuery) : [];

  if (trimmedQuery && tokens.length === 0) {
    return [];
  }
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
    return matchesSearchTokens(
      [
        row.entry.title,
        titlePlain?.[row.entry.id],
        displayTitle,
        entryFeedTitles?.[row.entry.id],
        row.entry.creators.join(' '),
        host,
        stripUrlScheme(row.entry.url),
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
  entryFeedTitles?: Readonly<Record<string, string>>,
): InProgressRow[] {
  const normalizedKind = kindFilter.trim();
  const hasKindFilter = normalizedKind !== '' && normalizedKind !== 'all';
  const trimmedQuery = query.trim();
  const tokens = trimmedQuery ? tokenizeSearchQuery(trimmedQuery) : [];

  if (trimmedQuery && tokens.length === 0) {
    return [];
  }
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
      return matchesSearchTokens(
        [
          row.item.title,
          titlePlain?.[row.item.id],
          displayTitle,
          row.item.author,
          row.item.feed_title,
          entryFeedTitles?.[row.item.id],
          extractDisplayHost(row.item.url),
          stripUrlScheme(row.item.url),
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
    return matchesSearchTokens(
      [
        row.entry.title,
        titlePlain?.[row.entry.id],
        displayTitle,
        entryFeedTitles?.[row.entry.id],
        row.entry.creators.join(' '),
        row.notes,
        extractDisplayHost(row.entry.url),
        stripUrlScheme(row.entry.url),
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
