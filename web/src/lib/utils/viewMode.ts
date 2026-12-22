import {
  WANT_TO_READ_SLUG,
  type CollectionSummary,
  type EntryKind,
  type Feed,
  type FeedType,
  type TierLetter,
} from '../api/types';
import { shouldIgnoreGlobalShortcut } from './keyboard';
import { isUsableArtworkUrl, safeUsableArtworkUrl } from './urlSecurity';

export type ViewMode = 'list' | 'grid' | 'gallery';
export type ArtworkAspect = 'square' | 'portrait' | 'landscape';
export type GalleryDensity = 'compact' | 'standard' | 'large';

export const VIEW_MODE_STORAGE_PREFIX = 'roche_view_mode_v1:';
export const GALLERY_DENSITY_STORAGE_KEY = 'roche_gallery_density_v1';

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

const TIER_ORDER: ReadonlyArray<TierLetter> = ['S', 'A', 'B', 'C', 'D'];

export function parseViewMode(raw: string | null | undefined): ViewMode | null {
  if (!raw) return null;
  const norm = raw.trim().toLowerCase();
  if (norm === 'list' || norm === 'grid' || norm === 'gallery') return norm;
  return null;
}

export function nextViewMode(current: ViewMode): ViewMode {
  switch (current) {
    case 'list':
      return 'grid';
    case 'grid':
      return 'gallery';
    case 'gallery':
      return 'list';
  }
}

export function parseGalleryDensity(raw: string | null | undefined): GalleryDensity | null {
  if (!raw) return null;
  const norm = raw.trim().toLowerCase();
  if (norm === 'compact' || norm === 'standard' || norm === 'large') return norm;
  return null;
}

export function listViewScopeKey(collectionId: string, kind?: EntryKind | null): string {
  return kind ? `list:${collectionId}:${kind}` : `list:${collectionId}`;
}

export function feedsViewScopeKey(kindFilter: 'all' | FeedType): string {
  return `feeds:${kindFilter}`;
}

export function inboxViewScopeKey(opts: {
  feedId?: string | null;
  kindParam?: string | null;
}): string | null {
  const cleanFeedId = opts.feedId?.trim();
  if (cleanFeedId) return `inbox:feed:${cleanFeedId}`;
  if (opts.kindParam?.trim().toLowerCase() === 'video') return 'inbox:kind:video';
  return null;
}

export function wantQueueViewScopeKey(collectionId: string): string {
  return `queue:${collectionId}`;
}

export function diaryViewScopeKey(kindParam?: string | null): string {
  const clean = kindParam?.trim().toLowerCase();
  if (clean === 'all') return 'diary:all';
  return `diary:${parseEntryKind(clean) ?? 'default'}`;
}

function defaultStorage(): Storage | null {
  try {
    return typeof localStorage !== 'undefined' ? localStorage : null;
  } catch {
    return null;
  }
}

export function readSavedViewMode(
  scopeKey: string,
  storage: Pick<Storage, 'getItem'> | null = defaultStorage(),
): ViewMode | null {
  if (!scopeKey || !storage) return null;
  try {
    return parseViewMode(storage.getItem(`${VIEW_MODE_STORAGE_PREFIX}${scopeKey}`));
  } catch {
    return null;
  }
}

export function writeSavedViewMode(
  scopeKey: string,
  mode: ViewMode,
  storage: Pick<Storage, 'setItem'> | null = defaultStorage(),
): void {
  if (!scopeKey || !storage) return;
  try {
    storage.setItem(`${VIEW_MODE_STORAGE_PREFIX}${scopeKey}`, mode);
  } catch {
    // Ignore storage quota/privacy mode failures
  }
}

export function clearSavedViewMode(
  scopeKey: string,
  storage: Pick<Storage, 'removeItem'> | null = defaultStorage(),
): void {
  if (!scopeKey || !storage) return;
  try {
    storage.removeItem(`${VIEW_MODE_STORAGE_PREFIX}${scopeKey}`);
  } catch {
    // Ignore storage failures
  }
}

export function readGalleryDensity(
  storage: Pick<Storage, 'getItem'> | null = defaultStorage(),
): GalleryDensity {
  if (!storage) return 'standard';
  try {
    return parseGalleryDensity(storage.getItem(GALLERY_DENSITY_STORAGE_KEY)) ?? 'standard';
  } catch {
    return 'standard';
  }
}

export function writeGalleryDensity(
  density: GalleryDensity,
  storage: Pick<Storage, 'setItem'> | null = defaultStorage(),
): void {
  if (!storage) return;
  try {
    storage.setItem(GALLERY_DENSITY_STORAGE_KEY, density);
  } catch {
    // Ignore storage quota/privacy mode failures
  }
}

export interface KeydownTarget {
  addEventListener(type: 'keydown', listener: (event: Event) => void): void;
  removeEventListener(type: 'keydown', listener: (event: Event) => void): void;
}

export interface ViewModeShortcutOptions {
  getCurrentMode: () => ViewMode;
  onCycle: (next: ViewMode) => void;
  isEnabled?: () => boolean;
  isModalOpen?: () => boolean;
  target?: KeydownTarget | null;
}

/**
 * Attaches the `v` keyboard shortcut to cycle List -> Grid -> Gallery -> List,
 * guarding against editable inputs, open modals/popovers, and modifier keys.
 */
export function registerViewModeShortcut(opts: ViewModeShortcutOptions): () => void {
  const target: KeydownTarget | null =
    opts.target !== undefined ? opts.target : typeof window !== 'undefined' ? window : null;
  if (!target) return () => {};

  const onKeyDown = (event: Event): void => {
    const e = event as KeyboardEvent;
    if (e.key !== 'v' || e.shiftKey || e.repeat) return;
    if (shouldIgnoreGlobalShortcut(e, opts.isModalOpen?.() ?? false)) return;
    if (opts.isEnabled && !opts.isEnabled()) return;
    e.preventDefault();
    opts.onCycle(nextViewMode(opts.getCurrentMode()));
  };

  target.addEventListener('keydown', onKeyDown);
  return () => {
    target.removeEventListener('keydown', onKeyDown);
  };
}

export function resolveViewMode(opts: {
  urlParam?: string | null;
  savedMode?: ViewMode | null;
  defaultMode: ViewMode;
}): ViewMode {
  return parseViewMode(opts.urlParam) ?? opts.savedMode ?? opts.defaultMode;
}

/**
 * Returns the `?view=` query parameter to emit in URLs:
 * - Emits `mode` when it differs from `defaultMode`.
 * - Also emits `mode` when a `localStorage` override (`savedMode`) differs from `mode`,
 *   so an explicit `?view=<default>` link stays pinned across pagination/filter clicks
 *   instead of snapping back to the saved override.
 */
export function resolveEmittedViewParam(opts: {
  mode: ViewMode;
  defaultMode: ViewMode;
  savedMode?: ViewMode | null;
}): ViewMode | undefined {
  if (opts.mode !== opts.defaultMode) return opts.mode;
  if (opts.savedMode && opts.savedMode !== opts.mode) return opts.mode;
  return undefined;
}

/** Formats an unread count badge for compact overlay pills, capping at `99+`. */
export function formatUnreadBadgeCount(count: number): string {
  if (!Number.isFinite(count) || count <= 0) return '';
  return count > 99 ? '99+' : String(Math.floor(count));
}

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

/** Returns a safe, public `https://` cover artwork URL, or `null` for non-HTTPS/private/icon/emoji/tracker URLs. */
export function safeArtworkUrl(url: string | null | undefined): string | null {
  return safeUsableArtworkUrl(url);
}

/** Returns true when a thumbnail URL satisfies the cross-stack usable cover-artwork contract. */
export function hasUsableArtworkUrl(url: string | null | undefined): boolean {
  return isUsableArtworkUrl(url);
}

export { isUsableArtworkUrl };

/** Computes fraction `[0, 1]` of rows carrying usable artwork URLs. */
export function computeArtworkCoverage(
  rows: ReadonlyArray<{ entry: { thumbnail_url?: string | null } }>,
): number {
  if (rows.length === 0) return 0;
  let withArt = 0;
  for (const row of rows) {
    if (hasUsableArtworkUrl(row.entry.thumbnail_url)) {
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

/** Default Web view mode for a Catalog List by dominant kind and baseline artwork coverage. */
export function defaultListViewMode(
  dominantKind: EntryKind | null,
  artworkCoverage: number,
): ViewMode {
  if (!dominantKind) return 'list';
  switch (dominantKind) {
    case 'album':
    case 'podcast':
      return 'gallery';
    case 'artist':
    case 'channel':
    case 'video':
      return 'grid';
    case 'movie':
    case 'tv':
    case 'book':
    case 'game':
      return Number.isFinite(artworkCoverage) && artworkCoverage >= 0.5 ? 'grid' : 'list';
    case 'song':
    case 'podcast_episode':
    case 'article':
    case 'paper':
    case 'publication':
    case 'collection':
      return 'list';
  }
}

/** Default Web view mode for a Want Queue section using baseline unfiltered rows & coverage. */
export function defaultWantQueueViewMode(
  collection: Pick<CollectionSummary, 'slug' | 'title' | 'rule_json'>,
  rows: ReadonlyArray<{ entry: { kind: EntryKind } }>,
  baselineCoverage: number,
): ViewMode {
  if (collection.slug?.trim().toLowerCase() === WANT_TO_READ_SLUG) {
    return 'list';
  }
  const dominantKind = resolveDominantListKind({
    ruleJson: collection.rule_json,
    kindCounts: countRowKinds(rows),
    slug: collection.slug,
    title: collection.title,
  });
  if (dominantKind === 'article' || dominantKind === 'paper') {
    return 'list';
  }
  return defaultListViewMode(dominantKind, baselineCoverage);
}

/** Default Web view mode for the Feeds Directory by active `kindFilter`. */
export function defaultFeedsViewMode(kindFilter: 'all' | FeedType): ViewMode {
  switch (kindFilter) {
    case 'podcast':
      return 'gallery';
    case 'youtube':
      return 'grid';
    case 'all':
    case 'rss':
    case 'arxiv':
      return 'list';
  }
}

/** Whether the Inbox / Feed Stream header should display the 3-mode view switcher. */
export function canSwitchInboxView(opts: {
  activeFeed?: Pick<Feed, 'id' | 'feed_type'> | null;
  kindParam?: string | null;
}): boolean {
  return Boolean(opts.activeFeed) || opts.kindParam?.trim().toLowerCase() === 'video';
}

/** Default Web view mode for the Inbox / Feed Stream. */
export function defaultInboxViewMode(opts: {
  activeFeed?: Pick<Feed, 'feed_type'> | null;
  kindParam?: string | null;
}): ViewMode {
  if (opts.kindParam?.trim().toLowerCase() === 'video') return 'grid';
  if (opts.activeFeed?.feed_type === 'youtube') return 'grid';
  return 'list';
}

/** Artwork aspect ratio for a single entry kind. */
export function aspectForEntryKind(kind: EntryKind): ArtworkAspect {
  switch (kind) {
    case 'movie':
    case 'tv':
    case 'book':
    case 'game':
      return 'portrait';
    case 'video':
    case 'article':
      return 'landscape';
    case 'album':
    case 'podcast':
    case 'artist':
    case 'channel':
    case 'song':
    case 'podcast_episode':
    case 'paper':
    case 'publication':
    case 'collection':
      return 'square';
  }
}

/**
 * Resolves the tile aspect ratio for a collection:
 * - Single/dominant kind -> `aspectForEntryKind(dominantKind)`
 * - Mixed collection -> dominant aspect if >= 85% of entries share it, else `'square'`.
 */
export function resolveCollectionAspect(
  dominantKind: EntryKind | null,
  kindCounts?: ReadonlyArray<readonly [EntryKind, number]>,
): ArtworkAspect {
  if (dominantKind) return aspectForEntryKind(dominantKind);
  const counts = kindCounts ?? [];
  const aspectTotals: Record<ArtworkAspect, number> = {
    portrait: 0,
    landscape: 0,
    square: 0,
  };
  let total = 0;
  for (const [kind, rawCount] of counts) {
    if (!Number.isFinite(rawCount) || rawCount <= 0) continue;
    aspectTotals[aspectForEntryKind(kind)] += rawCount;
    total += rawCount;
  }
  if (total === 0) return 'square';

  for (const aspect of ['portrait', 'landscape', 'square'] as const) {
    // Exact >= 85% check (17/20 = 0.85)
    if (aspectTotals[aspect] * 20 >= total * 17) {
      return aspect;
    }
  }
  return 'square';
}

/** Artwork aspect ratio for the Inbox / Feed Stream visual modes. */
export function aspectForInboxStream(opts: {
  activeFeed?: Pick<Feed, 'feed_type'> | null;
  kindParam?: string | null;
}): ArtworkAspect {
  if (opts.kindParam?.trim().toLowerCase() === 'video') return 'landscape';
  switch (opts.activeFeed?.feed_type) {
    case 'youtube':
    case 'rss':
      return 'landscape';
    case 'podcast':
    case 'arxiv':
    default:
      return 'square';
  }
}

/** Portrait-focal framing (`object-position: center 20%`) for people/avatars. */
export function isPortraitFocalKind(kind: EntryKind): boolean {
  return kind === 'artist' || kind === 'channel';
}

/**
 * Returns true when a feed has genuine cover/avatar artwork suitable for a full tile
 * (never upscaling RSS/arXiv favicons or icon assets).
 */
export function hasFeedCoverArt(
  feed: Pick<Feed, 'feed_type' | 'thumbnail_url'>,
): boolean {
  if (feed.feed_type === 'rss' || feed.feed_type === 'arxiv') return false;
  return hasUsableArtworkUrl(feed.thumbnail_url);
}

export interface TierGroup<T> {
  key: string;
  tier: TierLetter | null;
  label: string;
  rows: T[];
}

/** Partitions ranked rows into S, A, B, C, D, and Unranked groups, omitting empty buckets. */
export function groupRowsByTier<T extends { tier: TierLetter | null; is_unranked?: boolean }>(
  rows: readonly T[],
): TierGroup<T>[] {
  const buckets: Record<TierLetter, T[]> = { S: [], A: [], B: [], C: [], D: [] };
  const unranked: T[] = [];

  for (const row of rows) {
    const effectiveTier = row.is_unranked ? null : row.tier;
    if (effectiveTier && effectiveTier in buckets) {
      buckets[effectiveTier].push(row);
    } else {
      unranked.push(row);
    }
  }

  const groups: TierGroup<T>[] = [];
  for (const tier of TIER_ORDER) {
    if (buckets[tier].length > 0) {
      groups.push({ key: tier, tier, label: `Tier ${tier}`, rows: buckets[tier] });
    }
  }
  if (unranked.length > 0) {
    groups.push({ key: 'unranked', tier: null, label: 'Unranked', rows: unranked });
  }
  return groups;
}
