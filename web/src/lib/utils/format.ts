import type {
  CollectionSummary,
  ConsumptionStatus,
  ContentType,
  EntryKind,
  FeedType,
} from '../api/types';
import { KNOWN_LIST_SLUG_LABELS, isIconAssetUrl, safeHttpHref } from './urlSecurity';

export * from './dates';
export { decodeHtmlEntities, stripMathDelimiters } from './inlineText';
export * from './urlSecurity';

import { stripMathDelimiters } from './inlineText';

/** Returns the display label for a feed (cleaned trimmed title, falling back to URL). */
export function feedLabel(feed: { title?: string | null; url: string }): string {
  const cleaned = feed.title ? stripMathDelimiters(feed.title).trim() : '';
  return cleaned || feed.url;
}

export function formatCommentsLabel(count: number | null | undefined): string {
  if (count === null || count === undefined || count < 0) return 'discuss';
  if (count === 1) return '1 comment';
  return `${count} comments`;
}

export function isDynamicCollection(
  col: Pick<CollectionSummary, 'id' | 'rule_json'>,
  dynamicIds?: ReadonlySet<string> | readonly string[],
): boolean {
  if (dynamicIds) {
    return Array.isArray(dynamicIds)
      ? dynamicIds.includes(col.id)
      : (dynamicIds as ReadonlySet<string>).has(col.id);
  }
  return Boolean(col.rule_json?.trim());
}

export function faviconToneIndex(seed: string): number {
  let hash = 0;
  for (let i = 0; i < seed.length; i++) {
    hash = (hash * 31 + seed.charCodeAt(i)) >>> 0;
  }
  return hash % 5;
}

export function faviconInitial(title: string): string {
  const cleaned = stripMathDelimiters(title).trim().replace(/^the\s+/i, '');
  const first = Array.from(cleaned).find((ch) => /[\p{L}\p{N}]/u.test(ch));
  return first ? first.toLocaleUpperCase() : 'R';
}

/**
 * Returns a safe feed-level artwork URL suitable for large media surfaces (video poster, audio
 * player cover art). Only podcast and YouTube feeds carry large show/channel artwork in
 * `feed.thumbnail_url`, and icon-only assets (`.ico`, `.svg`, `.svgz`) are rejected even on those
 * feeds (e.g. podcasts without `<itunes:image>` whose discovered favicon was stored).
 */
export function resolveFeedMediaArtworkUrl(
  feedThumbnailUrl: string | null | undefined,
  feedType: FeedType | null | undefined,
): string | null {
  if (feedType !== 'podcast' && feedType !== 'youtube') return null;
  const safe = safeHttpHref(feedThumbnailUrl);
  if (!safe || isIconAssetUrl(safe)) return null;
  return safe;
}

/**
 * Resolves cover artwork / video poster URL for an item, preferring the item's own `thumbnail_url`
 * (when non-icon) and falling back to feed-level artwork only for podcast/YouTube feeds (or, when
 * `feedType` is unavailable on list items, `entryKind === 'podcast_episode'`) with non-icon URLs.
 */
export function resolveItemAudioArtworkUrl(
  itemThumbnailUrl: string | null | undefined,
  feedThumbnailUrl: string | null | undefined,
  entryKind?: EntryKind | null,
  feedType?: FeedType | null,
): string | null {
  const itemThumb = safeHttpHref(itemThumbnailUrl);
  if (itemThumb && !isIconAssetUrl(itemThumb)) return itemThumb;

  if (feedType !== undefined && feedType !== null) {
    return resolveFeedMediaArtworkUrl(feedThumbnailUrl, feedType);
  }
  if (entryKind === 'podcast_episode') {
    const feedThumb = safeHttpHref(feedThumbnailUrl);
    return feedThumb && !isIconAssetUrl(feedThumb) ? feedThumb : null;
  }
  return null;
}

export function entryKindLabel(kind: EntryKind): string {
  switch (kind) {
    case 'article':
      return 'Article';
    case 'podcast_episode':
      return 'Podcast Episode';
    case 'video':
      return 'Video';
    case 'paper':
      return 'Paper';
    case 'book':
      return 'Book';
    case 'movie':
      return 'Movie';
    case 'tv':
      return 'TV';
    case 'album':
      return 'Album';
    case 'song':
      return 'Song';
    case 'artist':
      return 'Artist';
    case 'podcast':
      return 'Podcast Show';
    case 'publication':
      return 'Publication';
    case 'channel':
      return 'Channel';
    case 'game':
      return 'Game';
    case 'collection':
      return 'List';
  }
}

export function releaseTypeLabel(
  releaseType: string | null | undefined,
  fallbackKind?: EntryKind,
): string {
  switch (releaseType?.trim().toLowerCase()) {
    case 'album':
      return 'Album';
    case 'ep':
      return 'EP';
    case 'single':
      return 'Single';
    case 'live':
      return 'Live';
    case 'compilation':
      return 'Compilation';
    default:
      return fallbackKind ? entryKindLabel(fallbackKind) : 'Album';
  }
}

export function releaseTypePluralLabel(releaseType: string): string {
  switch (releaseType.trim().toLowerCase()) {
    case 'album':
      return 'Albums';
    case 'ep':
      return 'EPs';
    case 'single':
      return 'Singles';
    case 'live':
      return 'Live';
    case 'compilation':
      return 'Compilations';
    default:
      return 'Other';
  }
}

export function releaseTypeSortRank(releaseType: string | null | undefined): number {
  switch (releaseType?.trim().toLowerCase()) {
    case 'album':
      return 0;
    case 'ep':
      return 1;
    case 'live':
      return 2;
    case 'compilation':
      return 3;
    case 'single':
      return 4;
    default:
      return 5;
  }
}

export function listSlugLabel(slug: string): string {
  const clean = slug.trim().toLowerCase();
  return KNOWN_LIST_SLUG_LABELS[clean] ?? 'List';
}

export function entryKindListTitle(kind: EntryKind): string {
  switch (kind) {
    case 'movie':
      return 'Movies';
    case 'tv':
      return 'TV';
    case 'album':
      return 'Albums';
    case 'artist':
      return 'Artists';
    case 'song':
      return 'Songs';
    case 'book':
      return 'Books';
    case 'podcast':
      return 'Podcast Shows';
    case 'podcast_episode':
      return 'Podcast Episodes';
    case 'game':
      return 'Games';
    case 'article':
      return 'Articles';
    case 'paper':
      return 'Papers';
    case 'video':
      return 'Videos';
    case 'channel':
      return 'Channels';
    case 'publication':
      return 'Publications';
    case 'collection':
      return 'Lists';
  }
}

export function entryKindDefaultListSlug(kind: EntryKind): string | null {
  switch (kind) {
    case 'book':
      return 'books';
    case 'movie':
      return 'movies';
    case 'tv':
      return 'tv';
    case 'album':
      return 'albums';
    case 'song':
      return 'songs';
    case 'artist':
      return 'artists';
    case 'podcast':
      return 'podcasts';
    case 'publication':
      return 'publications';
    case 'channel':
      return 'channels';
    case 'game':
      return 'games';
    case 'article':
      return 'articles';
    case 'podcast_episode':
      return 'podcast_episodes';
    case 'video':
      return 'videos';
    case 'paper':
      return 'papers';
    case 'collection':
      return null;
  }
}

export function contentTypeBadge(
  contentType: ContentType,
  hasAudio: boolean,
  entryKind?: EntryKind | null,
): string | null {
  if (entryKind === 'podcast_episode') return 'Podcast Episode';
  if (contentType === 'video' || entryKind === 'video') return null;
  if (contentType === 'paper') return 'Paper';
  if (contentType === 'pdf') return 'PDF';
  if (contentType === 'audio' || hasAudio) return 'Audio';
  return null;
}

export function consumptionStatusLabel(status: ConsumptionStatus): string {
  switch (status) {
    case 'consumed':
      return 'Finished';
    case 'started':
      return 'Started';
    case 'abandoned':
      return 'Skipped';
  }
}

export function statusBadgeClass(status: ConsumptionStatus | string): string {
  switch (status) {
    case 'consumed':
    case 'finished':
      return 'badge-finished';
    case 'started':
      return 'badge-started';
    case 'abandoned':
    case 'skipped':
      return 'badge-dismissed';
    default:
      return '';
  }
}

export function feedTypeLabel(ft: FeedType): string {
  switch (ft) {
    case 'rss':
      return 'RSS';
    case 'podcast':
      return 'Podcast';
    case 'youtube':
      return 'YouTube';
    case 'arxiv':
      return 'arXiv';
  }
}

export function clampExcerpt(text: string | null | undefined, maxChars = 220): string {
  if (!text) return '';
  const flat = stripMathDelimiters(text).replace(/\s+/g, ' ').trim();
  if (flat.length <= maxChars) return flat;
  return `${flat.slice(0, maxChars).trimEnd()}…`;
}

export function parseCsvList(raw: string): string[] {
  return raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
}

export const LOGGABLE_KINDS: Array<{ value: EntryKind; label: string }> = [
  { value: 'album', label: entryKindLabel('album') },
  { value: 'book', label: entryKindLabel('book') },
  { value: 'movie', label: entryKindLabel('movie') },
  { value: 'tv', label: entryKindLabel('tv') },
  { value: 'game', label: entryKindLabel('game') },
  { value: 'song', label: entryKindLabel('song') },
  { value: 'article', label: entryKindLabel('article') },
  { value: 'paper', label: entryKindLabel('paper') },
  { value: 'podcast_episode', label: entryKindLabel('podcast_episode') },
  { value: 'video', label: entryKindLabel('video') },
];

export const ALL_SEARCHABLE_KINDS: Array<{ value: EntryKind; label: string }> = [
  ...LOGGABLE_KINDS,
  { value: 'artist', label: entryKindLabel('artist') },
  { value: 'podcast', label: entryKindLabel('podcast') },
  { value: 'publication', label: entryKindLabel('publication') },
  { value: 'channel', label: entryKindLabel('channel') },
];
