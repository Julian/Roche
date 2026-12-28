import { buildQuery } from '../api/client';
import type { CatalogEntry } from '../api/types';
import { smartTube, type ResolvedCastableLink } from '../cast/smarttube.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import { feedAllItemsHref, isSubscribedPodcast } from './entryDetail';
import { distinctFeedTitle } from './textSearch';

export type CatalogEntryPresentationInput = Pick<
  CatalogEntry,
  'id' | 'kind' | 'title' | 'creators' | 'url' | 'thumbnail_url'
>;

export interface CatalogEntryPresentationOptions {
  subscribedFeedIds?: ReadonlySet<string>;
  readerItemIds?: ReadonlySet<string>;
  returnTo?: string;
  titlePlain?: Readonly<Record<string, string>>;
  titleHtml?: Readonly<Record<string, string>>;
  entryFeedTitles?: Readonly<Record<string, string>>;
  /**
   * Whether `href` routes reader-openable entries directly to `/reader/{id}` (default: `true`).
   * Set `false` on surfaces that keep primary clicks on `/entries/{id}` (or subscribed podcast
   * episodes) and render a separate `Read →` badge (e.g. `CatalogVisualGrid`, `RankedTable`).
   */
  openReaderOnPrimary?: boolean;
  /**
   * When `true` (e.g. Diary history), appends `edition=exact` to Reader links so opening a
   * previously consumed episode shows the exact edition played rather than redirecting to latest.
   */
  exactEdition?: boolean;
}

export interface CatalogEntryPresentation {
  /** Primary navigation href (`/?status=all&feed=...` for subscribed podcasts, `/reader/...`, or `/entries/...`). */
  href: string;
  /** Catalog detail page href (`/entries/{id}`, with `return_to` when provided). */
  entryHref: string;
  /** Reader href (`/reader/{id}`, with `return_to` when provided). */
  readerHref: string;
  isPodcastFeed: boolean;
  /** True when the entry has a reader item and is not a subscribed podcast container. */
  hasReader: boolean;
  /** Distinct trimmed feed title when it does not duplicate one of `entry.creators`. */
  feedTitle: string | null;
  title: string;
  titleHtml: string | undefined;
  thumbnailUrl: string | null;
  fallbackThumbnailUrl: string | null;
  tvLink: ResolvedCastableLink;
}

/**
 * Resolves shared link targets, DeArrow title/thumbnail overrides, deduplicated feed attribution,
 * and SmartTube TV casting state for a catalog entry row or visual tile.
 */
export function resolveCatalogEntryPresentation(
  entry: CatalogEntryPresentationInput,
  opts: CatalogEntryPresentationOptions = {},
): CatalogEntryPresentation {
  const isPodcastFeed = isSubscribedPodcast(entry, opts.subscribedFeedIds);
  const hasReader = !isPodcastFeed && Boolean(opts.readerItemIds?.has(entry.id));
  const encodedId = encodeURIComponent(entry.id);
  const returnSuffix = opts.returnTo ? `?return_to=${encodeURIComponent(opts.returnTo)}` : '';
  const readerQuery = buildQuery({
    edition: opts.exactEdition ? 'exact' : undefined,
    return_to: opts.returnTo || undefined,
  });

  const entryHref = `/entries/${encodedId}${returnSuffix}`;
  const readerHref = `/reader/${encodedId}${readerQuery}`;
  const href = isPodcastFeed
    ? feedAllItemsHref(entry.id)
    : (opts.openReaderOnPrimary ?? true) && hasReader
      ? readerHref
      : entryHref;

  const dearrowState = dearrow.resolveEntry(entry, opts.titlePlain, opts.titleHtml);
  const feedTitle = distinctFeedTitle(opts.entryFeedTitles?.[entry.id], entry.creators);
  const tvLink = smartTube.resolveLink({
    url: entry.url,
    kind: entry.kind,
    itemId: hasReader ? entry.id : null,
    title: opts.titlePlain?.[entry.id] ?? entry.title,
    channel: entry.creators[0] ?? feedTitle ?? null,
    preferServerResume: hasReader,
  });

  return {
    href,
    entryHref,
    readerHref,
    isPodcastFeed,
    hasReader,
    feedTitle,
    title: dearrowState.title,
    titleHtml: dearrowState.titleHtml,
    thumbnailUrl: dearrowState.thumbnailUrl,
    fallbackThumbnailUrl: dearrowState.fallbackThumbnailUrl,
    tvLink,
  };
}
