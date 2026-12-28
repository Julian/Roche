import type { EntryKind, Feed } from '../../api/types';
import { isUsableArtworkUrl } from '../urlSecurity';

const ENTRY_KIND_SET: ReadonlySet<EntryKind> = new Set<EntryKind>([
  'article',
  'paper',
  'video',
  'podcast_episode',
  'song',
  'movie',
  'book',
  'game',
  'album',
  'tv',
  'artist',
  'podcast',
  'publication',
  'channel',
  'collection',
]);

const FLEXIBLE_KIND_ALIASES: Readonly<Record<string, EntryKind>> = {
  // Wire values & system list slugs & display labels
  movie: 'movie',
  movies: 'movie',
  film: 'movie',
  films: 'movie',
  tv: 'tv',
  show: 'tv',
  shows: 'tv',
  series: 'tv',
  album: 'album',
  albums: 'album',
  artist: 'artist',
  artists: 'artist',
  song: 'song',
  songs: 'song',
  track: 'song',
  tracks: 'song',
  book: 'book',
  books: 'book',
  podcast: 'podcast',
  podcasts: 'podcast',
  podcast_show: 'podcast',
  podcast_shows: 'podcast',
  podcast_episode: 'podcast_episode',
  podcast_episodes: 'podcast_episode',
  episode: 'podcast_episode',
  episodes: 'podcast_episode',
  game: 'game',
  games: 'game',
  article: 'article',
  articles: 'article',
  paper: 'paper',
  papers: 'paper',
  video: 'video',
  videos: 'video',
  channel: 'channel',
  channels: 'channel',
  publication: 'publication',
  publications: 'publication',
  blog: 'publication',
  blogs: 'publication',
  collection: 'collection',
  collections: 'collection',
  list: 'collection',
  lists: 'collection',
};

export function parseEntryKind(raw: string | null | undefined): EntryKind | null {
  if (!raw) return null;
  const norm = raw.trim().toLowerCase() as EntryKind;
  return ENTRY_KIND_SET.has(norm) ? norm : null;
}

/**
 * Extracts the single `EntryKind` from a dynamic collection `rule_json`
 * (e.g. `{"kind":"album"}` with no non-empty `kinds` array).
 */
export function parseSingleKindFromRuleJson(
  ruleJson: string | null | undefined,
): EntryKind | null {
  const trimmed = ruleJson?.trim();
  if (!trimmed) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return null;
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
  const record = parsed as Record<string, unknown>;
  const rawKinds = record.kinds;
  if (rawKinds !== undefined && rawKinds !== null) {
    if (!Array.isArray(rawKinds) || rawKinds.length > 0) return null;
  }
  return parseEntryKind(typeof record.kind === 'string' ? record.kind : null);
}

function inferKindFromCollectionToken(raw: string): EntryKind | null {
  const normalized = raw.trim().toLowerCase().replace(/-/g, '_').replace(/\s+/g, '_');
  if (!normalized) return null;

  let stripped = normalized;
  if (stripped.startsWith('want:')) {
    stripped = stripped.slice('want:'.length);
  }
  stripped = stripped.replace(/^_+/, '');
  if (stripped.startsWith('want_to_')) {
    stripped = stripped.slice('want_to_'.length);
  } else if (stripped.startsWith('want_')) {
    stripped = stripped.slice('want_'.length);
  }
  stripped = stripped.replace(/^_+|_+$/g, '');

  switch (stripped) {
    case 'watch':
    case 'to_watch':
      return 'movie';
    case 'listen':
    case 'to_listen':
      return 'album';
    case 'play':
    case 'to_play':
      return 'game';
    case 'read_books':
      return 'book';
    case 'read':
    case 'to_read':
      return 'article';
    default:
      return FLEXIBLE_KIND_ALIASES[stripped] ?? FLEXIBLE_KIND_ALIASES[normalized] ?? null;
  }
}

/**
 * Mirrors Android's `EntryKind.inferForCollectionMeta` for empty collections,
 * checking `slug` first and falling back to `title`.
 */
export function inferKindForCollectionMeta(
  slug: string | null | undefined,
  title: string | null | undefined,
): EntryKind | null {
  for (const token of [slug, title]) {
    if (!token) continue;
    const inferred = inferKindFromCollectionToken(token);
    if (inferred) return inferred;
  }
  return null;
}

/**
 * Resolves the dominant `EntryKind` for a Catalog List:
 * 1. Dynamic single-kind `rule_json` -> that `EntryKind`.
 * 2. From `kindCounts`: if top kind is >= 80% of total entries -> that `EntryKind`.
 * 3. If list is empty: infer from collection `slug` / `title`.
 * 4. Otherwise: `null` (Mixed).
 */
export function resolveDominantListKind(opts: {
  ruleJson?: string | null;
  kindCounts?: ReadonlyArray<readonly [EntryKind, number]>;
  slug?: string | null;
  title?: string | null;
}): EntryKind | null {
  const ruleKind = parseSingleKindFromRuleJson(opts.ruleJson);
  if (ruleKind) return ruleKind;

  const counts = opts.kindCounts ?? [];
  let total = 0;
  let topKind: EntryKind | null = null;
  let topCount = 0;
  for (const [kind, rawCount] of counts) {
    if (!Number.isFinite(rawCount) || rawCount <= 0) continue;
    total += rawCount;
    if (rawCount > topCount) {
      topCount = rawCount;
      topKind = kind;
    }
  }

  if (total > 0) {
    // Exact >= 80% check without floating-point rounding ambiguity (4/5 = 0.8)
    return topKind && topCount * 5 >= total * 4 ? topKind : null;
  }

  return inferKindForCollectionMeta(opts.slug, opts.title);
}

/** Computes fraction `[0, 1]` of rows carrying usable artwork URLs. */
export function computeArtworkCoverage(
  rows: ReadonlyArray<{ entry: { thumbnail_url?: string | null } }>,
): number {
  if (rows.length === 0) return 0;
  let withArt = 0;
  for (const row of rows) {
    if (isUsableArtworkUrl(row.entry.thumbnail_url)) {
      withArt += 1;
    }
  }
  return withArt / rows.length;
}

/** Tallies `EntryKind` counts across entry rows for dominant-kind and aspect helpers. */
export function countRowKinds(
  rows: ReadonlyArray<{ entry: { kind: EntryKind } }>,
): Array<[EntryKind, number]> {
  const counts = new Map<EntryKind, number>();
  for (const row of rows) {
    counts.set(row.entry.kind, (counts.get(row.entry.kind) ?? 0) + 1);
  }
  return [...counts.entries()];
}

/**
 * Returns true when a feed has genuine cover/avatar artwork suitable for a full tile
 * (never upscaling RSS/arXiv favicons or icon assets).
 */
export function hasFeedCoverArt(
  feed: Pick<Feed, 'feed_type' | 'thumbnail_url'>,
): boolean {
  if (feed.feed_type === 'rss' || feed.feed_type === 'arxiv') return false;
  return isUsableArtworkUrl(feed.thumbnail_url);
}
