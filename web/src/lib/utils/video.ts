import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  IN_PROGRESS_MIN_PROGRESS,
  READER_AUTO_READ_THRESHOLD,
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  WANT_TO_WATCH_VIDEOS_SLUG,
  type ContentType,
  type EntryKind,
  type FeedBackfillRequest,
  type FeedBackfillResponse,
} from '../api/types';
import { isYouTubeChannelId, isYouTubeHandle, safeHttpHref } from './format';

export { isYouTubeChannelId, isYouTubeHandle };

const YOUTUBE_HOSTS = new Set([
  'youtube.com',
  'www.youtube.com',
  'm.youtube.com',
  'music.youtube.com',
  'youtu.be',
  'www.youtu.be',
  'youtube-nocookie.com',
  'www.youtube-nocookie.com',
]);

const YOUTUBE_SHORT_HOSTS = new Set(['youtu.be', 'www.youtu.be']);
const YOUTUBE_VIDEO_PATH_PREFIXES = new Set(['shorts', 'embed', 'v', 'live']);
// Intentionally stricter than Rust's 1..=64 check so cast/embed video IDs remain canonical 11-char IDs.
const YOUTUBE_VIDEO_ID_RE = /^[A-Za-z0-9_-]{11}$/;

export interface VideoLikeItem {
  content_type?: ContentType | null;
  entry_kind?: EntryKind | null;
  kind?: EntryKind | null;
  url?: string | null;
  video_url?: string | null;
}

export interface DirectVideoSourceInput {
  video_url?: string | null;
  metadata?: Record<string, unknown> | null;
  detail?: {
    video_url?: string | null;
    metadata?: Record<string, unknown> | null;
  } | null;
}

function parseYouTubeUrl(rawUrl: string | null | undefined): URL | null {
  if (!rawUrl) return null;
  const trimmed = rawUrl.trim();
  if (!trimmed) return null;

  let candidate = trimmed;
  if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(trimmed)) {
    candidate = `https://${trimmed}`;
  }

  try {
    const parsed = new URL(candidate);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      return null;
    }
    const host = parsed.hostname.toLowerCase().replace(/\.$/, '');
    return YOUTUBE_HOSTS.has(host) ? parsed : null;
  } catch {
    return null;
  }
}

export function isYouTubeUrl(rawUrl: string | null | undefined): boolean {
  return parseYouTubeUrl(rawUrl) !== null;
}

export function isYouTubeVideoUrl(rawUrl: string | null | undefined): boolean {
  const parsed = parseYouTubeUrl(rawUrl);
  if (!parsed) return false;
  const host = parsed.hostname.toLowerCase().replace(/\.$/, '');
  const segments = parsed.pathname.slice(1).split('/');
  if (YOUTUBE_SHORT_HOSTS.has(host)) {
    return Boolean(segments[0]);
  }
  const lowerPath = parsed.pathname.toLowerCase();
  if (lowerPath === '/watch') return true;
  const prefix = segments[0]?.toLowerCase() ?? '';
  return YOUTUBE_VIDEO_PATH_PREFIXES.has(prefix) && Boolean(segments[1]);
}

export function extractYouTubeVideoId(rawUrl: string | null | undefined): string | null {
  const parsed = parseYouTubeUrl(rawUrl);
  if (!parsed) return null;
  const host = parsed.hostname.toLowerCase().replace(/\.$/, '');
  const segments = parsed.pathname.slice(1).split('/');
  if (YOUTUBE_SHORT_HOSTS.has(host)) {
    const first = segments[0] ?? '';
    return YOUTUBE_VIDEO_ID_RE.test(first) ? first : null;
  }
  const lowerPath = parsed.pathname.toLowerCase();
  if (lowerPath === '/watch') {
    for (const candidate of parsed.searchParams.getAll('v')) {
      if (YOUTUBE_VIDEO_ID_RE.test(candidate)) {
        return candidate;
      }
    }
    return null;
  }
  const prefix = segments[0]?.toLowerCase() ?? '';
  if (YOUTUBE_VIDEO_PATH_PREFIXES.has(prefix)) {
    const candidate = segments[1] ?? '';
    return YOUTUBE_VIDEO_ID_RE.test(candidate) ? candidate : null;
  }
  return null;
}

/** Returns integer resume seconds when watch progress is in `[IN_PROGRESS_MIN_PROGRESS, READER_AUTO_READ_THRESHOLD)` of a known duration. */
export function computeVideoResumeSeconds(
  readProgress: number | null | undefined,
  durationSeconds: number | null | undefined,
): number | undefined {
  if (
    typeof readProgress !== 'number' ||
    typeof durationSeconds !== 'number' ||
    !Number.isFinite(readProgress) ||
    !Number.isFinite(durationSeconds) ||
    durationSeconds <= 0 ||
    readProgress < IN_PROGRESS_MIN_PROGRESS ||
    readProgress >= READER_AUTO_READ_THRESHOLD
  ) {
    return undefined;
  }
  const sec = Math.floor(readProgress * durationSeconds);
  return sec > 0 ? sec : undefined;
}

/** Returns true for an unmodified primary (left) mouse click. */
export function isUnmodifiedPrimaryClick(
  e: Pick<MouseEvent, 'metaKey' | 'ctrlKey' | 'shiftKey' | 'altKey' | 'button'>,
): boolean {
  return !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey && e.button === 0;
}

export function isYouTubeChannelInput(raw: string | null | undefined): boolean {
  if (!raw) return false;
  const trimmed = raw.trim();
  return isYouTubeHandle(trimmed) || isYouTubeChannelId(trimmed) || isYouTubeUrl(trimmed);
}

export function isVideoItem(item: VideoLikeItem | null | undefined): boolean {
  if (!item) return false;
  if (item.kind === 'channel' || item.entry_kind === 'channel') return false;
  if (item.content_type === 'video') return true;
  if (item.entry_kind === 'video' || item.kind === 'video') return true;
  return isYouTubeVideoUrl(item.url);
}

/** Returns a safe external http(s) URL when the item is a video, or null otherwise. */
export function videoExternalHref(item: VideoLikeItem | null | undefined): string | null {
  if (!isVideoItem(item)) return null;
  return safeHttpHref(item?.url);
}

/**
 * Resolves a validated direct public video enclosure URL (e.g. MP4/WebM video podcast stream)
 * from a reader payload or item detail/metadata, rejecting YouTube watch pages and unsafe schemes.
 */
export function resolveDirectVideoUrl(
  input: DirectVideoSourceInput | null | undefined,
): string | null {
  if (!input) return null;
  const candidates: Array<unknown> = [
    input.video_url,
    input.detail?.video_url,
    input.metadata?.video_url,
    input.detail?.metadata?.video_url,
  ];
  for (const raw of candidates) {
    if (typeof raw !== 'string') continue;
    const href = safeHttpHref(raw);
    if (href && !isYouTubeUrl(href)) {
      return href;
    }
  }
  return null;
}

export function defaultQueueCollectionIdForItem(item: VideoLikeItem | null | undefined): string {
  return isVideoItem(item) ? WANT_TO_WATCH_VIDEOS_SLUG : WANT_TO_READ_COLLECTION_ID;
}

export async function addItemToQueue(
  itemId: string,
  item: VideoLikeItem | null | undefined,
): Promise<string> {
  const collectionId = defaultQueueCollectionIdForItem(item);
  await endpoints.catalog.addListEntry(collectionId, { entry_id: itemId });
  return collectionId;
}

export interface FeedBackfillCursor {
  continuation: string | null;
  apiKey: string | null;
  clientVersion: string | null;
  hasMore: boolean;
  loadedOnce: boolean;
  failed?: boolean;
  consecutiveZeroInserts?: number;
}

export interface AutoBackfillGuardInput {
  isYouTubeFeed: boolean;
  hasMoreDbPages: boolean;
  loading: boolean;
  isBackfilling: boolean;
  itemCount: number;
  hasNarrowingFilters: boolean;
  status: string;
  cursor: FeedBackfillCursor | null | undefined;
}

export function shouldAutoBackfillYouTube(input: AutoBackfillGuardInput): boolean {
  if (!input.isYouTubeFeed) return false;
  if (input.hasMoreDbPages || input.loading || input.isBackfilling) return false;
  if (input.itemCount === 0 || input.hasNarrowingFilters) return false;
  if (input.status !== 'new' && input.status !== 'all') return false;
  if (input.cursor?.hasMore === false) return false;
  if (input.cursor?.failed) return false;
  if ((input.cursor?.consecutiveZeroInserts ?? 0) >= 1) return false;
  return true;
}

export function formatBackfillToast(res: FeedBackfillResponse): string {
  const addedToFeed = res.inserted + (res.linked ?? 0);
  if (addedToFeed > 0) {
    const base = `Loaded ${addedToFeed} older video${addedToFeed === 1 ? '' : 's'}`;
    return res.has_more ? base : `${base} · reached end of history`;
  }
  if (!res.has_more) {
    return 'All available videos loaded';
  }
  return 'No new older videos on that page — click again to keep loading';
}

export async function backfillYouTubeFeed(
  feedId: string,
  cursor?: FeedBackfillCursor | null,
): Promise<{ response: FeedBackfillResponse; nextCursor: FeedBackfillCursor }> {
  const payload: FeedBackfillRequest = {
    continuation: cursor?.continuation ?? null,
    api_key: cursor?.apiKey ?? null,
    client_version: cursor?.clientVersion ?? null,
    max_pages: 3,
    skip_known_pages: true,
  };
  const response = await endpoints.feeds.backfill(feedId, payload);
  const addedToFeed = response.inserted + (response.linked ?? 0);
  return {
    response,
    nextCursor: {
      continuation: response.continuation ?? null,
      apiKey: response.api_key ?? null,
      clientVersion: response.client_version ?? null,
      hasMore: response.has_more,
      loadedOnce: true,
      failed: false,
      consecutiveZeroInserts:
        addedToFeed > 0 ? 0 : (cursor?.consecutiveZeroInserts ?? 0) + 1,
    },
  };
}

export async function removeItemFromQueue(
  itemId: string,
  item: VideoLikeItem | null | undefined,
): Promise<string> {
  const primaryId = defaultQueueCollectionIdForItem(item);
  try {
    await endpoints.catalog.removeListEntry(primaryId, itemId);
    return primaryId;
  } catch (err) {
    if (err instanceof ApiError && err.status === 404 && primaryId === WANT_TO_WATCH_VIDEOS_SLUG) {
      await endpoints.catalog.removeListEntry(WANT_TO_READ_SLUG, itemId);
      return WANT_TO_READ_SLUG;
    }
    throw err;
  }
}

const VIDEO_EMBED_GENERIC_LABEL_RE = /^(?:watch on youtube|watch on vimeo|youtube video|vimeo video)$/i;
const VIDEO_EMBED_SUFFIX_RE = /\s*·\s*Watch on (?:YouTube|Vimeo)$/i;

function resolveVideoEmbedTitle(
  figure: Element | null,
  fallbackTitle: string | null | undefined,
): string {
  const alt = figure?.querySelector('img')?.getAttribute('alt')?.trim() ?? '';
  if (alt && !VIDEO_EMBED_GENERIC_LABEL_RE.test(alt)) return alt;
  const rawCaption = figure?.querySelector('figcaption')?.textContent?.trim() ?? '';
  const strippedCaption = rawCaption.replace(VIDEO_EMBED_SUFFIX_RE, '').trim();
  if (strippedCaption && !VIDEO_EMBED_GENERIC_LABEL_RE.test(strippedCaption)) {
    return strippedCaption;
  }
  return fallbackTitle?.trim() || 'Video';
}

export function attachProseVideoEmbedHandlers(
  container: HTMLElement,
  getFallbackTitle: () => string | null | undefined,
  onYouTubeClick?: (e: MouseEvent, target: { url: string; title: string }) => void,
): () => void {
  for (const anchor of container.querySelectorAll<HTMLAnchorElement>('figure.video-embed a[href]')) {
    if (!anchor.getAttribute('target')) {
      anchor.setAttribute('target', '_blank');
    }
    anchor.setAttribute('rel', 'noopener noreferrer');
  }
  if (!onYouTubeClick) return () => {};
  const onProseClick = (e: MouseEvent): void => {
    const target = e.target instanceof Element ? e.target.closest('figure.video-embed a[href]') : null;
    if (!(target instanceof HTMLAnchorElement)) return;
    if (!extractYouTubeVideoId(target.href)) return;
    const title = resolveVideoEmbedTitle(target.closest('figure.video-embed'), getFallbackTitle());
    onYouTubeClick(e, { url: target.href, title });
  };
  container.addEventListener('click', onProseClick);
  return () => container.removeEventListener('click', onProseClick);
}
