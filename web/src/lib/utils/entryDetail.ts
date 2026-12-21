import type {
  CatalogEntry,
  DiscographyAlbum,
  EntryDetailRichPayload,
  EntryKind,
  TierLetter,
  WebExternalLink,
} from '../api/types';
import { releaseTypeLabel, releaseTypeSortRank } from './format';
import { compareTitlesIgnoringArticles } from './sort';

export interface UnifiedDiscogItem {
  key: string;
  source: 'library' | 'external';
  title: string;
  displayTitle: string;
  release_year: number | null;
  release_type: string;
  thumbnail_url: string | null;
  child?: CatalogEntry;
  tier?: TierLetter;
  external?: DiscographyAlbum;
}

export function externalAlbumKey(album: DiscographyAlbum, idx: number): string {
  if (album.apple_music_id) return `ext:am:${album.apple_music_id}:${idx}`;
  return `ext:${album.release_type || 'album'}:${album.title.toLowerCase()}:${album.release_year ?? ''}:${idx}`;
}

export function formatReleaseMeta(
  releaseType: string,
  releaseYear: number | null,
  fallbackKind?: EntryKind,
): string {
  const label = releaseTypeLabel(releaseType, fallbackKind);
  return releaseYear ? `${label} · ${releaseYear}` : label;
}

export function buildUnifiedDiscography(
  data: EntryDetailRichPayload,
  artistMusicChildren: readonly CatalogEntry[],
): UnifiedDiscogItem[] {
  const items: UnifiedDiscogItem[] = [];
  for (const child of artistMusicChildren) {
    const rt = data.child_release_types?.[child.id] ?? 'album';
    items.push({
      key: `lib:${child.id}`,
      source: 'library',
      title: child.title,
      displayTitle: data.child_title_plain?.[child.id] ?? child.title,
      release_year: child.release_year,
      release_type: rt,
      thumbnail_url: child.thumbnail_url,
      child,
      tier: data.child_tiers[child.id],
    });
  }
  for (let idx = 0; idx < data.external_discography.length; idx++) {
    const ext = data.external_discography[idx]!;
    items.push({
      key: externalAlbumKey(ext, idx),
      source: 'external',
      title: ext.title,
      displayTitle: data.external_discography_title_plain?.[idx] ?? ext.title,
      release_year: ext.release_year,
      release_type: ext.release_type || 'album',
      thumbnail_url: ext.thumbnail_url,
      external: ext,
    });
  }
  items.sort((a, b) => {
    const ya = a.release_year ?? -1;
    const yb = b.release_year ?? -1;
    if (ya !== yb) return yb - ya;
    const ra = releaseTypeSortRank(a.release_type);
    const rb = releaseTypeSortRank(b.release_type);
    if (ra !== rb) return ra - rb;
    return compareTitlesIgnoringArticles(a.displayTitle, b.displayTitle);
  });
  return items;
}

export function computeDiscogTypeCounts(
  items: readonly UnifiedDiscogItem[],
): Array<[string, number]> {
  const counts = new Map<string, number>();
  for (const item of items) {
    const rt = item.release_type || 'album';
    counts.set(rt, (counts.get(rt) ?? 0) + 1);
  }
  return [...counts.entries()].sort(
    (a, b) => releaseTypeSortRank(a[0]) - releaseTypeSortRank(b[0]),
  );
}

export function formatDiscogSummaryCount(
  ownedCount: number,
  totalCount: number,
  hasExternal: boolean,
): string {
  if (totalCount === 0) return '';
  if (hasExternal) {
    return `${ownedCount} of ${totalCount} in library`;
  }
  return `${ownedCount} ${ownedCount === 1 ? 'release' : 'releases'} in library`;
}

export function trackSpotifyUrl(uri: string | null): string | null {
  if (!uri) return null;
  const tid = uri.replace(/^spotify:track:/, '');
  return /^[A-Za-z0-9]{10,40}$/.test(tid) ? `https://open.spotify.com/track/${tid}` : null;
}

export function buildEntryReturnHref(entryId: string, returnPathname: string): string {
  const base = `/entries/${encodeURIComponent(entryId)}`;
  return returnPathname ? `${base}?return_to=${encodeURIComponent(returnPathname)}` : base;
}

export function podcastEpisodesHref(entryId: string): string {
  return `/?status=all&feed=${encodeURIComponent(entryId)}`;
}

export function isSubscribedPodcast(
  entry: Pick<CatalogEntry, 'id' | 'kind'>,
  subscribedFeedIds?: ReadonlySet<string>,
): boolean {
  return entry.kind === 'podcast' && Boolean(subscribedFeedIds?.has(entry.id));
}

export function resolveCatalogEntryHref(
  entry: Pick<CatalogEntry, 'id' | 'kind'>,
  opts?: {
    subscribedFeedIds?: ReadonlySet<string>;
    readerItemIds?: ReadonlySet<string>;
    returnTo?: string;
  },
): string {
  if (isSubscribedPodcast(entry, opts?.subscribedFeedIds)) {
    return podcastEpisodesHref(entry.id);
  }
  const encodedId = encodeURIComponent(entry.id);
  const base = opts?.readerItemIds?.has(entry.id)
    ? `/reader/${encodedId}`
    : `/entries/${encodedId}`;
  return opts?.returnTo ? `${base}?return_to=${encodeURIComponent(opts.returnTo)}` : base;
}

export function resolveEntryChildHref(
  child: Pick<CatalogEntry, 'id' | 'kind'>,
  opts?: {
    childReaderItemIds?: ReadonlySet<string>;
    returnPathname?: string;
  },
): string {
  if (opts?.childReaderItemIds?.has(child.id)) {
    const base = `/reader/${encodeURIComponent(child.id)}`;
    return opts.returnPathname
      ? `${base}?return_to=${encodeURIComponent(opts.returnPathname)}`
      : base;
  }
  return buildEntryReturnHref(child.id, opts?.returnPathname ?? '');
}

export function buildEntryActionExternalLinks(
  links: readonly WebExternalLink[],
  opts: { isSubscribedFeed: boolean; entryHref: string | null },
): WebExternalLink[] {
  const base = links.filter((l) => !['Web', 'DOI', 'arXiv'].includes(l.label));
  if (opts.isSubscribedFeed && opts.entryHref && !base.some((l) => l.href === opts.entryHref)) {
    return [{ label: 'Website', href: opts.entryHref, icon: 'external' }, ...base];
  }
  return base;
}
