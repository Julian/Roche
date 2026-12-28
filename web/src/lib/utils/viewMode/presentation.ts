import {
  WANT_TO_READ_SLUG,
  type CollectionSummary,
  type EntryKind,
  type Feed,
  type FeedType,
  type TierLetter,
} from '../../api/types';
import type { ArtworkAspect, ViewModeConfig } from './codec';
import { countRowKinds, resolveDominantListKind } from './inference';

const TIER_ORDER: ReadonlyArray<TierLetter> = ['S', 'A', 'B', 'C', 'D'];

/** Formats an unread count badge for compact overlay pills, capping at `99+`. */
export function formatUnreadBadgeCount(count: number): string {
  if (!Number.isFinite(count) || count <= 0) return '';
  return count > 99 ? '99+' : String(Math.floor(count));
}

/** Default Web view config for a Catalog List by dominant kind and baseline artwork coverage. */
export function defaultListViewConfig(
  dominantKind: EntryKind | null,
  artworkCoverage: number,
): ViewModeConfig {
  if (!dominantKind) return { mode: 'list', showLabels: true, columns: null };
  switch (dominantKind) {
    case 'album':
    case 'podcast':
      return { mode: 'grid', showLabels: false, columns: null };
    case 'artist':
    case 'channel':
    case 'video':
      return { mode: 'grid', showLabels: true, columns: null };
    case 'movie':
    case 'tv':
    case 'book':
    case 'game':
      return {
        mode: Number.isFinite(artworkCoverage) && artworkCoverage >= 0.5 ? 'grid' : 'list',
        showLabels: true,
        columns: null,
      };
    case 'song':
    case 'podcast_episode':
    case 'article':
    case 'paper':
    case 'publication':
    case 'collection':
      return { mode: 'list', showLabels: true, columns: null };
  }
}

/** Default Web view config for a Want Queue section using baseline unfiltered rows & coverage. */
export function defaultWantQueueViewConfig(
  collection: Pick<CollectionSummary, 'slug' | 'title' | 'rule_json'>,
  rows: ReadonlyArray<{ entry: { kind: EntryKind } }>,
  baselineCoverage: number,
): ViewModeConfig {
  if (collection.slug?.trim().toLowerCase() === WANT_TO_READ_SLUG) {
    return { mode: 'list', showLabels: true, columns: null };
  }
  const dominantKind = resolveDominantListKind({
    ruleJson: collection.rule_json,
    kindCounts: countRowKinds(rows),
    slug: collection.slug,
    title: collection.title,
  });
  if (dominantKind === 'article' || dominantKind === 'paper') {
    return { mode: 'list', showLabels: true, columns: null };
  }
  return defaultListViewConfig(dominantKind, baselineCoverage);
}

/** Default Web view config for the Feeds Directory by active `kindFilter`. */
export function defaultFeedsViewConfig(kindFilter: 'all' | FeedType): ViewModeConfig {
  switch (kindFilter) {
    case 'podcast':
      return { mode: 'grid', showLabels: false, columns: null };
    case 'youtube':
      return { mode: 'grid', showLabels: true, columns: null };
    case 'all':
    case 'rss':
    case 'arxiv':
      return { mode: 'list', showLabels: true, columns: null };
  }
}

/** Default Web view config for the Inbox / Feed Stream. */
export function defaultInboxViewConfig(opts: {
  activeFeed?: Pick<Feed, 'feed_type'> | null;
  kindParam?: string | null;
}): ViewModeConfig {
  if (opts.kindParam?.trim().toLowerCase() === 'video') {
    return { mode: 'grid', showLabels: true, columns: null };
  }
  if (opts.activeFeed?.feed_type === 'youtube') {
    return { mode: 'grid', showLabels: true, columns: null };
  }
  return { mode: 'list', showLabels: true, columns: null };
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
  const cleanKind = opts.kindParam?.trim().toLowerCase();
  if (cleanKind === 'video' || cleanKind === 'article') return 'landscape';
  if (
    cleanKind === 'podcast' ||
    cleanKind === 'audio' ||
    cleanKind === 'paper' ||
    cleanKind === 'pdf'
  ) {
    return 'square';
  }
  switch (opts.activeFeed?.feed_type) {
    case 'youtube':
    case 'rss':
      return 'landscape';
    case 'podcast':
    case 'arxiv':
      return 'square';
    default:
      return 'landscape';
  }
}

/** Portrait-focal framing (`object-position: center 20%`) for people/avatars. */
export function isPortraitFocalKind(kind: EntryKind): boolean {
  return kind === 'artist' || kind === 'channel';
}

export interface EntryTileFraming {
  aspect: ArtworkAspect;
  fit: 'cover' | 'contain';
  focalTop: boolean;
  circular: boolean;
}

/**
 * Resolves `ArtworkTileFrame` framing props for a catalog/diary/queue entry tile:
 * circular square avatars for labeled artist grids, `contain` letterboxing when a labeled
 * tile's natural kind aspect differs from the grid aspect, and top-focal framing for portraits.
 */
export function resolveEntryTileFraming(opts: {
  entryKind: EntryKind;
  gridAspect: ArtworkAspect;
  showLabels: boolean;
  circularArtist?: boolean;
}): EntryTileFraming {
  const circular = Boolean(opts.circularArtist && opts.showLabels && opts.entryKind === 'artist');
  const itemAspect = aspectForEntryKind(opts.entryKind);
  const fit = opts.showLabels && !circular && itemAspect !== opts.gridAspect ? 'contain' : 'cover';
  return {
    aspect: circular ? 'square' : opts.gridAspect,
    fit,
    focalTop: isPortraitFocalKind(opts.entryKind),
    circular,
  };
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
