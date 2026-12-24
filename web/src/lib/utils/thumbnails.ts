import { endpoints } from '../api/endpoints';
import type { EntryKind, FeedType } from '../api/types';
import { isValidDeArrowVideoId } from './dearrowTitle';
import { resolveFeedMediaArtworkUrl } from './format';
import {
  isIconAssetUrl,
  safeImageSrc,
  safeLocalMediaPath,
  safeUsableArtworkUrl,
} from './urlSecurity';
import { extractYouTubeVideoId } from './video';

export interface PreferredThumbnailInput {
  thumbnail_media_id?: string | null;
  thumbnail_url?: string | null;
  feed_thumbnail_url?: string | null;
  url?: string | null;
  entry_kind?: EntryKind | null;
}

export interface PreferredThumbnailOptions {
  feedThumbnailUrl?: string | null;
  feedType?: FeedType | null;
  /** Allow falling back to podcast show cover art (never YouTube channel avatars into 16:9). */
  includePodcastFeedFallback?: boolean;
  /** Allow falling back to YouTube/podcast feed cover art (for square audio player art). */
  includeAnyMediaFeedFallback?: boolean;
  videoId?: string | null;
}

/**
 * Returns the same-origin `/api/v1/media/<id>` URL for a downloaded local thumbnail media asset.
 */
export function resolveLocalThumbnailUrl(
  thumbnailMediaId: string | null | undefined,
): string | null {
  const clean = thumbnailMediaId?.trim();
  if (!clean) return null;
  return safeLocalMediaPath(endpoints.media.url(clean));
}

/**
 * Deterministic YouTube thumbnail fallback (`hqdefault.jpg`) for any YouTube video URL or
 * explicit 11-character YouTube video ID — works regardless of whether DeArrow is enabled.
 */
export function resolveYoutubeThumbnailFallback(
  url: string | null | undefined,
  explicitVideoId?: string | null,
): string | null {
  const cleanExplicit = explicitVideoId?.trim();
  const videoId =
    cleanExplicit && isValidDeArrowVideoId(cleanExplicit)
      ? cleanExplicit
      : extractYouTubeVideoId(url);
  return videoId ? `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg` : null;
}

/**
 * Resolves the preferred thumbnail URL for an item/entry:
 * 1. Local downloaded thumbnail asset (`/api/v1/media/<thumbnail_media_id>`)
 * 2. Non-icon item `thumbnail_url`
 * 3. Optional podcast (or media) `feed_thumbnail_url` fallback
 * 4. Deterministic YouTube `hqdefault.jpg` fallback when `url` / `videoId` is a YouTube video
 */
export function resolvePreferredItemThumbnail(
  item: PreferredThumbnailInput | null | undefined,
  opts: PreferredThumbnailOptions = {},
): string | null {
  if (!item) {
    return resolveYoutubeThumbnailFallback(null, opts.videoId);
  }

  const localUrl = resolveLocalThumbnailUrl(item.thumbnail_media_id);
  if (localUrl) return localUrl;

  const itemThumb = safeImageSrc(item.thumbnail_url);
  if (itemThumb && !isIconAssetUrl(itemThumb)) {
    return itemThumb;
  }

  const effectiveFeedThumb = item.feed_thumbnail_url || opts.feedThumbnailUrl || null;
  if (effectiveFeedThumb) {
    if (opts.includeAnyMediaFeedFallback) {
      if (opts.feedType !== undefined && opts.feedType !== null) {
        const feedArt = resolveFeedMediaArtworkUrl(effectiveFeedThumb, opts.feedType);
        if (feedArt) return feedArt;
      } else if (item.entry_kind === 'podcast_episode') {
        const feedArt = resolveFeedMediaArtworkUrl(effectiveFeedThumb, 'podcast');
        if (feedArt) return feedArt;
      }
    } else if (opts.includePodcastFeedFallback) {
      const isPodcastContext =
        opts.feedType === 'podcast' ||
        (opts.feedType !== 'youtube' && item.entry_kind === 'podcast_episode');
      if (isPodcastContext) {
        const feedArt = resolveFeedMediaArtworkUrl(effectiveFeedThumb, 'podcast');
        if (feedArt) return feedArt;
      }
    }
  }

  return resolveYoutubeThumbnailFallback(item.url, opts.videoId);
}

/**
 * Secondary fallback URL when a local `/api/v1/media/...` thumbnail fails to load (or when a
 * remote thumbnail is unavailable for a YouTube video).
 */
export function resolveSecondaryItemThumbnailFallback(
  item: PreferredThumbnailInput | null | undefined,
  primaryUrl: string | null | undefined,
  opts: PreferredThumbnailOptions = {},
): string | null {
  if (!item) return null;
  const candidates: Array<string | null> = [];
  const remoteThumb = safeImageSrc(item.thumbnail_url);
  if (remoteThumb && !isIconAssetUrl(remoteThumb)) {
    candidates.push(remoteThumb);
  }
  const effectiveFeedThumb = item.feed_thumbnail_url || opts.feedThumbnailUrl || null;
  if (effectiveFeedThumb) {
    if (opts.includeAnyMediaFeedFallback) {
      if (opts.feedType !== undefined && opts.feedType !== null) {
        candidates.push(resolveFeedMediaArtworkUrl(effectiveFeedThumb, opts.feedType));
      } else if (item.entry_kind === 'podcast_episode') {
        candidates.push(resolveFeedMediaArtworkUrl(effectiveFeedThumb, 'podcast'));
      }
    } else if (opts.includePodcastFeedFallback) {
      const isPodcastContext =
        opts.feedType === 'podcast' ||
        (opts.feedType !== 'youtube' && item.entry_kind === 'podcast_episode');
      if (isPodcastContext) {
        candidates.push(resolveFeedMediaArtworkUrl(effectiveFeedThumb, 'podcast'));
      }
    }
  }
  candidates.push(resolveYoutubeThumbnailFallback(item.url, opts.videoId));

  for (const candidate of candidates) {
    if (candidate && candidate !== primaryUrl) {
      return candidate;
    }
  }
  return null;
}

/**
 * Resolves a usable article/preview image URL (preferring local media asset, else public HTTPS
 * non-icon artwork URL).
 */
export function resolvePreferredUsableArtwork(
  item: { thumbnail_media_id?: string | null; thumbnail_url?: string | null } | null | undefined,
): string | null {
  if (!item) return null;
  const localUrl = resolveLocalThumbnailUrl(item.thumbnail_media_id);
  if (localUrl) return localUrl;
  return safeUsableArtworkUrl(item.thumbnail_url);
}
