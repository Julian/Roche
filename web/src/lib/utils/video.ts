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
  type Feed,
  type FeedBackfillRequest,
  type FeedBackfillResponse,
} from '../api/types';
import { extractDisplayHost } from './format';
import { isYouTubeChannelId, isYouTubeHandle, safeHttpHref } from './urlSecurity';
import {
  createYouTubeEmbedIframe,
  isValidYouTubeVideoId,
  YOUTUBE_PLAYER_STATE,
  YouTubeEmbedBridge,
} from './youtubeEmbed';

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
const YOUTUBE_PLAYLIST_ID_RE = /^[A-Za-z0-9_-]{2,128}$/;
const YOUTUBE_LEGACY_USER_RE = /^[A-Za-z0-9._-]{1,100}$/;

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
    return isValidYouTubeVideoId(first) ? first : null;
  }
  const lowerPath = parsed.pathname.toLowerCase();
  if (lowerPath === '/watch') {
    for (const candidate of parsed.searchParams.getAll('v')) {
      if (isValidYouTubeVideoId(candidate)) {
        return candidate;
      }
    }
    return null;
  }
  const prefix = segments[0]?.toLowerCase() ?? '';
  if (YOUTUBE_VIDEO_PATH_PREFIXES.has(prefix)) {
    const candidate = segments[1] ?? '';
    return isValidYouTubeVideoId(candidate) ? candidate : null;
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

function isYouTubeFeedXmlUrl(parsed: URL): boolean {
  return parsed.pathname.replace(/\/+$/, '').toLowerCase() === '/feeds/videos.xml';
}

function resolveYouTubeExternalUrl(rawUrl: string | null | undefined): string | null {
  const parsed = parseYouTubeUrl(rawUrl);
  if (!parsed) return null;

  const channelParam = parsed.searchParams.get('channel_id')?.trim();
  if (channelParam && isYouTubeChannelId(channelParam)) {
    return `https://www.youtube.com/channel/${channelParam}`;
  }

  const normalizedPath = parsed.pathname.replace(/\/+$/, '').toLowerCase();
  const playlistParam =
    parsed.searchParams.get('playlist_id')?.trim() ||
    (normalizedPath === '/playlist' ? parsed.searchParams.get('list')?.trim() : undefined);
  if (playlistParam && YOUTUBE_PLAYLIST_ID_RE.test(playlistParam)) {
    return `https://www.youtube.com/playlist?list=${playlistParam}`;
  }

  const userParam = parsed.searchParams.get('user')?.trim();
  if (isYouTubeFeedXmlUrl(parsed) && userParam && YOUTUBE_LEGACY_USER_RE.test(userParam)) {
    return `https://www.youtube.com/user/${encodeURIComponent(userParam)}`;
  }

  const segments = parsed.pathname.slice(1).split('/').filter(Boolean);
  const firstLower = segments[0]?.toLowerCase() ?? '';
  if (firstLower === 'channel' && segments[1] && isYouTubeChannelId(segments[1])) {
    return `https://www.youtube.com/channel/${segments[1]}`;
  }
  if ((firstLower === 'c' || firstLower === 'user') && segments[1]) {
    return `https://www.youtube.com/${firstLower}/${segments[1]}`;
  }
  if (segments[0]) {
    let decoded = segments[0];
    try {
      decoded = decodeURIComponent(segments[0]);
    } catch {
      // Keep raw segment if percent-encoding is malformed.
    }
    if (isYouTubeHandle(decoded)) {
      return `https://www.youtube.com/${segments[0]}`;
    }
  }
  return null;
}

/**
 * Resolves a validated external web URL for a subscribed feed (YouTube channel/playlist page,
 * or the feed's website `site_url`), returning `null` when only a raw RSS/Atom URL is known.
 */
export function resolveFeedExternalHref(
  feed: Pick<Feed, 'feed_type' | 'url' | 'site_url'> | null | undefined,
): string | null {
  if (!feed) return null;
  const explicitSite = safeHttpHref(feed.site_url);
  if (explicitSite) {
    const parsedSite = parseYouTubeUrl(explicitSite);
    if (parsedSite && isYouTubeFeedXmlUrl(parsedSite)) {
      return resolveYouTubeExternalUrl(explicitSite) ?? resolveYouTubeExternalUrl(feed.url);
    }
    if (parsedSite && parsedSite.hostname.toLowerCase().replace(/\.$/, '') === 'm.youtube.com') {
      parsedSite.hostname = 'www.youtube.com';
      return parsedSite.toString();
    }
    return explicitSite;
  }

  if (feed.feed_type === 'youtube' || isYouTubeUrl(feed.url)) {
    return resolveYouTubeExternalUrl(feed.url);
  }
  return null;
}

export interface FeedExternalLinkInfo {
  href: string;
  buttonLabel: string;
  shortLabel: string;
  srAction: string;
}

/**
 * Resolves a feed's external URL together with accurate button, compact metadata, and
 * screen-reader action labels derived from the resolved destination URL.
 */
export function describeFeedExternalLink(
  feed: Pick<Feed, 'feed_type' | 'url' | 'site_url'> | null | undefined,
): FeedExternalLinkInfo | null {
  const href = resolveFeedExternalHref(feed);
  if (!href) return null;
  const parsedYouTube = parseYouTubeUrl(href);
  if (parsedYouTube) {
    const isPlaylist =
      parsedYouTube.pathname.replace(/\/+$/, '').toLowerCase() === '/playlist' &&
      Boolean(parsedYouTube.searchParams.get('list')?.trim());
    if (isPlaylist) {
      return {
        href,
        buttonLabel: 'Open Playlist on YouTube',
        shortLabel: 'YouTube',
        srAction: 'open playlist on YouTube',
      };
    }
    return {
      href,
      buttonLabel: 'Open on YouTube',
      shortLabel: 'YouTube',
      srAction: 'open channel on YouTube',
    };
  }
  return {
    href,
    buttonLabel: 'Open Site',
    shortLabel: extractDisplayHost(href) ?? 'Site',
    srAction: 'open site',
  };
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
 * Returns a safe external http(s) URL for video items that cannot play in Roche's embedded
 * YouTube player (e.g., Vimeo or generic external video links). Embeddable YouTube videos
 * return `null` so list/grid clicks route in-app to the reader player instead of a new tab.
 */
export function externalOnlyVideoHref(item: VideoLikeItem | null | undefined): string | null {
  const href = videoExternalHref(item);
  if (!href) return null;
  return extractYouTubeVideoId(href) ? null : href;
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
  oldestPublishedAt?: string | null;
  hasMore: boolean;
  loadedOnce: boolean;
  failed?: boolean;
  consecutiveZeroInserts?: number;
  feedUrl?: string | null;
  includeShorts?: boolean | null;
}

export interface AutoBackfillGuardInput {
  isYouTubeFeed: boolean;
  hasMoreDbPages: boolean;
  loading: boolean;
  isBackfilling: boolean;
  hasError?: boolean;
  itemCount: number;
  hasNarrowingFilters: boolean;
  status: string;
  cursor: FeedBackfillCursor | null | undefined;
}

export function shouldAutoBackfillYouTube(input: AutoBackfillGuardInput): boolean {
  if (!input.isYouTubeFeed) return false;
  if (input.hasMoreDbPages || input.loading || input.isBackfilling || input.hasError) return false;
  if (input.itemCount === 0 || input.hasNarrowingFilters) return false;
  if (input.status !== 'new' && input.status !== 'all') return false;
  if (input.cursor?.hasMore === false) return false;
  if (input.cursor?.failed) return false;
  if ((input.cursor?.consecutiveZeroInserts ?? 0) >= 1) return false;
  return true;
}

export function formatBackfillToast(
  res: FeedBackfillResponse,
  opts?: { visibleAdded?: number; status?: string },
): string {
  const linked = res.linked ?? 0;
  const addedToFeed = res.inserted + linked;
  if (res.inserted === 0 && linked > 0 && opts?.visibleAdded === 0 && opts?.status === 'new') {
    return `Linked ${linked} already-seen video${linked === 1 ? '' : 's'} — switch to All to view`;
  }
  if (addedToFeed > 0) {
    const base = `Loaded ${addedToFeed} older video${addedToFeed === 1 ? '' : 's'}`;
    return res.has_more ? base : `${base} · reached end of history`;
  }
  if (!res.has_more) {
    return 'All available videos loaded';
  }
  if (res.pages_fetched > 1) {
    return `Checked ${res.pages_fetched} pages with no new older videos — click again to keep loading`;
  }
  return 'No new older videos on that page — click again to keep loading';
}

export const DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES = 10;

export function computeInitialBackfillMaxPages(knownCount: number): number {
  const safeCount = Number.isFinite(knownCount) && knownCount > 0 ? knownCount : 0;
  return Math.min(50, Math.max(DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES, Math.ceil(safeCount / 25) + 2));
}

export async function backfillYouTubeFeed(
  feedId: string,
  cursor?: FeedBackfillCursor | null,
  opts?: {
    maxPages?: number;
    feedUrl?: string | null;
    includeShorts?: boolean | null;
  },
): Promise<{ response: FeedBackfillResponse; nextCursor: FeedBackfillCursor }> {
  const maxPages = Math.max(
    1,
    Math.min(50, Math.floor(opts?.maxPages ?? DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES)),
  );
  const payload: FeedBackfillRequest = {
    continuation: cursor?.continuation ?? null,
    api_key: cursor?.apiKey ?? null,
    client_version: cursor?.clientVersion ?? null,
    oldest_published_at: cursor?.continuation ? (cursor.oldestPublishedAt ?? null) : null,
    max_pages: maxPages,
    skip_known_pages: true,
  };
  const response = await endpoints.feeds.backfill(feedId, payload);
  const addedToFeed = response.inserted + (response.linked ?? 0);
  const nextContinuation = response.has_more ? (response.continuation ?? null) : null;
  const nextOldest =
    response.has_more && nextContinuation
      ? (response.oldest_published_at ?? cursor?.oldestPublishedAt ?? null)
      : null;
  return {
    response,
    nextCursor: {
      continuation: nextContinuation,
      apiKey: response.api_key ?? null,
      clientVersion: response.client_version ?? null,
      oldestPublishedAt: nextOldest,
      hasMore: response.has_more,
      loadedOnce: true,
      failed: false,
      consecutiveZeroInserts:
        addedToFeed > 0 ? 0 : (cursor?.consecutiveZeroInserts ?? 0) + 1,
      feedUrl: opts?.feedUrl ?? cursor?.feedUrl ?? null,
      includeShorts: opts?.includeShorts ?? cursor?.includeShorts ?? null,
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

export interface ProseVideoEmbedHandle {
  cleanup: () => void;
  pauseAll: () => void;
  updatePosterLabels: (tvDeviceName: string | null) => void;
}

export function attachProseVideoEmbedHandlers(
  container: HTMLElement,
  getFallbackTitle: () => string | null | undefined,
  onYouTubeClick?: (e: MouseEvent, target: { url: string; title: string }) => void,
  onEmbedPlay?: (iframe: HTMLIFrameElement) => void,
  initialTvDeviceName: string | null = null,
): ProseVideoEmbedHandle {
  const activeBridges = new Set<YouTubeEmbedBridge>();
  const posterAnchors: Array<{ anchor: HTMLAnchorElement; title: string }> = [];

  const pauseAll = (except?: YouTubeEmbedBridge): void => {
    for (const bridge of activeBridges) {
      if (bridge !== except) {
        bridge.pause();
      }
    }
  };

  const applyPosterLabels = (tvDeviceName: string | null): void => {
    const tvLabel = tvDeviceName?.trim() || null;
    for (const { anchor, title } of posterAnchors) {
      anchor.setAttribute(
        'aria-label',
        tvLabel ? `Cast to ${tvLabel}: ${title}` : `Play video: ${title}`,
      );
    }
  };

  for (const anchor of container.querySelectorAll<HTMLAnchorElement>('figure.video-embed a[href]')) {
    const figure = anchor.closest('figure.video-embed');
    const isEmbeddablePoster = Boolean(
      figure && anchor.parentElement === figure && extractYouTubeVideoId(anchor.href),
    );
    if (isEmbeddablePoster) {
      anchor.removeAttribute?.('target');
      const title = resolveVideoEmbedTitle(figure, getFallbackTitle());
      posterAnchors.push({ anchor, title });
    } else if (!anchor.getAttribute('target')) {
      anchor.setAttribute('target', '_blank');
    }
    anchor.setAttribute('rel', 'noopener noreferrer');
  }
  applyPosterLabels(initialTvDeviceName);

  const onProseClick = (e: MouseEvent): void => {
    const target = e.target instanceof Element ? e.target.closest('figure.video-embed a[href]') : null;
    if (!(target instanceof HTMLAnchorElement)) return;
    const figure = target.closest('figure.video-embed');
    // Only intercept/upgrade the poster link (`figure.video-embed > a`) on unmodified left-clicks;
    // figcaption links stay explicit external fallbacks (`Watch on YouTube ↗`).
    if (!figure || target.parentElement !== figure || !isUnmodifiedPrimaryClick(e)) return;
    const videoId = extractYouTubeVideoId(target.href);
    if (!videoId) return;
    const title = resolveVideoEmbedTitle(figure, getFallbackTitle());
    onYouTubeClick?.(e, { url: target.href, title });
    if (e.defaultPrevented) return;
    const iframe = createYouTubeEmbedIframe({
      videoId,
      title,
      autoplay: true,
      enableJsApi: true,
      className: 'video-embed-iframe',
    });
    if (!iframe) return;
    e.preventDefault();

    pauseAll();

    const playerWrap = document.createElement('div');
    playerWrap.className = 'video-embed-player';

    const frameWrap = document.createElement('div');
    frameWrap.className = 'video-embed-frame-wrap';
    frameWrap.appendChild(iframe);
    playerWrap.appendChild(frameWrap);

    const bridge = new YouTubeEmbedBridge(iframe, {
      onStateChange: (state) => {
        if (state === YOUTUBE_PLAYER_STATE.PLAYING) {
          pauseAll(bridge);
          onEmbedPlay?.(iframe);
        }
      },
    });
    activeBridges.add(bridge);

    const controls = document.createElement('div');
    controls.className = 'video-embed-controls';
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'btn btn-small btn-ghost video-embed-close-btn';
    closeBtn.textContent = 'Close player';
    closeBtn.setAttribute('aria-label', `Close player: ${title}`);
    closeBtn.addEventListener('click', () => {
      bridge.destroy();
      activeBridges.delete(bridge);
      playerWrap.replaceWith(target);
      target.focus?.();
    });
    controls.appendChild(closeBtn);
    playerWrap.appendChild(controls);

    target.replaceWith(playerWrap);
    bridge.start();
    iframe.focus?.();
    onEmbedPlay?.(iframe);
  };

  container.addEventListener('click', onProseClick);
  return {
    pauseAll: () => pauseAll(),
    updatePosterLabels: applyPosterLabels,
    cleanup: () => {
      container.removeEventListener('click', onProseClick);
      for (const bridge of activeBridges) {
        bridge.destroy();
      }
      activeBridges.clear();
    },
  };
}
