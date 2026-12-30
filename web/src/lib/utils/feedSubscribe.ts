import type { CreateFeedRequest, Feed, FeedType } from '../api/types';
import { buildPodcastCreatePayload, type PodcastSettingsDraft } from './podcastSettings';
import { matchesFeedFilter } from './textSearch';
import { isYouTubeChannelInput } from './video';

export type SubscribeFeedTypeOption = 'auto' | FeedType;
export type FeedStatusFilter = 'all' | 'active' | 'errors' | 'paused';
export type FeedKindFilter = 'all' | FeedType;

// Aligned with server `FeedsConfig::default()` (`[5, 1440]`) and peer-sync clamping.
export const MIN_FEED_POLL_INTERVAL = 5;
export const MAX_FEED_POLL_INTERVAL = 1440;

export function clampFeedPollInterval(raw: string | number | null | undefined): number | undefined {
  if (raw == null) return undefined;
  const trimmed = String(raw).trim();
  if (!trimmed) return undefined;
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed)) return undefined;
  return Math.max(MIN_FEED_POLL_INTERVAL, Math.min(MAX_FEED_POLL_INTERVAL, Math.trunc(parsed)));
}

const PODCAST_URI_SCHEMES: ReadonlyArray<string> = ['pcast:', 'itpc:', 'podcast:', 'podcasts:'];
const GENERIC_FEED_URI_SCHEMES: ReadonlyArray<string> = ['feed:', 'rss:'];

const PODCAST_PATH_SUFFIXES: ReadonlyArray<string> = [
  '/feed/podcast',
  '/feed/mp3',
  '/podcast/rss',
  '/podcast/feed',
  '/podcasts/rss',
  '/podcasts/feed',
  '/podcast.xml',
  '/podcast.rss',
];

// Mirrors `core/src/classify.rs::KNOWN_PODCAST_FEED_HOSTS` (excludes `feeds.npr.org`, which
// also serves non-podcast NPR News RSS; NPR podcasts still match via `/podcast.xml`).
const KNOWN_PODCAST_FEED_HOSTS = new Set<string>([
  'feeds.megaphone.fm',
  'feeds.simplecast.com',
  'feeds.transistor.fm',
  'feeds.buzzsprout.com',
  'rss.buzzsprout.com',
  'feeds.libsyn.com',
  'feeds.acast.com',
  'rss.acast.com',
  'feeds.captivate.fm',
  'rss.art19.com',
  'feeds.blubrry.com',
  'feeds.fireside.fm',
  'feeds.redcircle.com',
  'feeds.podbean.com',
  'feed.podbean.com',
  'feeds.spreaker.com',
  'feeds.soundcloud.com',
  'feeds.castos.com',
  'feeds.podigee.io',
  'feeds.pacific-content.com',
  'feeds.podtrac.com',
  'feeds.audioboom.com',
  'feeds.alitu.com',
  'feeds.zencast.fm',
  'feeds.pinecast.com',
  'rss.whooshkaa.com',
  'rss.castbox.fm',
]);

// Mirrors `core/src/classify.rs::NON_FEED_WEB_EXTENSIONS` + direct audio/video extensions.
const NON_FEED_WEB_AND_MEDIA_EXTENSIONS = new Set<string>([
  'html',
  'htm',
  'xhtml',
  'php',
  'asp',
  'aspx',
  'jsp',
  'css',
  'js',
  'json',
  'png',
  'jpg',
  'jpeg',
  'gif',
  'webp',
  'avif',
  'svg',
  'ico',
  'pdf',
  'txt',
  'zip',
  'mp3',
  'm4a',
  'aac',
  'ogg',
  'oga',
  'opus',
  'wav',
  'flac',
  'wma',
  'm4b',
  'weba',
  'mp4',
  'm4v',
  'webm',
  'ogv',
  'mov',
  'mkv',
  'avi',
  'wmv',
  'flv',
  'mpeg',
  'mpg',
  'ts',
  'm3u8',
]);

const NON_HOST_EXTRA_EXTENSIONS = new Set<string>(['xml', 'rss', 'atom', 'shtml', 'cgi']);
const JSON_FEED_FILENAMES = new Set<string>([
  'feed.json',
  'rss.json',
  'atom.json',
  'podcast.json',
  'jsonfeed.json',
]);
const NON_FEED_JSON_FILENAMES = new Set<string>([
  'api.json',
  'package.json',
  'manifest.json',
  'asset-manifest.json',
  'data.json',
  'config.json',
  'settings.json',
  'swagger.json',
  'openapi.json',
  'search.json',
  'search-index.json',
  'oembed.json',
  'schema.json',
]);

const MAX_APPLE_PODCAST_ID_DIGITS = 20;

function stripPrefixIgnoreAsciiCase(raw: string, prefix: string): string | null {
  if (raw.length < prefix.length) return null;
  if (raw.slice(0, prefix.length).toLowerCase() !== prefix.toLowerCase()) return null;
  return raw.slice(prefix.length);
}

function stripHttpSchemeCi(raw: string): string | null {
  return stripPrefixIgnoreAsciiCase(raw, 'https://') ?? stripPrefixIgnoreAsciiCase(raw, 'http://');
}

function hasControlOrBackslashOrSpace(raw: string): boolean {
  return /[\x00-\x1f\x7f\\\s]/.test(raw);
}

function parseValidatedHttpUrl(candidate: string): URL | null {
  if (hasControlOrBackslashOrSpace(candidate)) return null;
  const afterScheme = stripHttpSchemeCi(candidate);
  if (!afterScheme || afterScheme.startsWith('/') || afterScheme.startsWith('\\')) return null;
  const authorityEnd = afterScheme.search(/[/?#]/);
  const authority = authorityEnd === -1 ? afterScheme : afterScheme.slice(0, authorityEnd);
  if (!authority) return null;
  try {
    const parsed = new URL(candidate);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
    if (!parsed.hostname) return null;
    // Reject empty-userinfo `@` / `:@` parser differentials (mirrors Rust `subscription_url.rs`).
    if (authority.includes('@') && !parsed.username && !parsed.password) return null;
    return parsed;
  } catch {
    return null;
  }
}

function unwrapCustomSchemeCandidate(
  raw: string,
  schemes: ReadonlyArray<string>,
): URL | null {
  let rest: string | null = null;
  for (const prefix of schemes) {
    const stripped = stripPrefixIgnoreAsciiCase(raw, prefix);
    if (stripped !== null) {
      rest = stripped;
      break;
    }
  }
  if (rest === null) return null;

  if (rest.startsWith('//')) {
    const afterSlashes = rest.slice(2);
    if (!afterSlashes || afterSlashes.startsWith('/') || afterSlashes.startsWith('\\')) {
      return null;
    }
    if (stripHttpSchemeCi(afterSlashes) !== null) {
      return parseValidatedHttpUrl(afterSlashes);
    }
    const beforeQuery = afterSlashes.split(/[?#]/, 1)[0] ?? afterSlashes;
    if (beforeQuery.includes('://')) return null;
    return parseValidatedHttpUrl(`https://${afterSlashes}`);
  }

  if (stripHttpSchemeCi(rest) !== null) {
    return parseValidatedHttpUrl(rest);
  }
  return null;
}

function isDotSegment(segment: string): boolean {
  const lower = segment.toLowerCase();
  return (
    lower === '.' ||
    lower === '..' ||
    lower === '%2e' ||
    lower === '.%2e' ||
    lower === '%2e.' ||
    lower === '%2e%2e'
  );
}

function isValidSubscribeOnAndroidTargetHost(parsed: URL): boolean {
  const host = parsed.hostname.toLowerCase().replace(/\.+$/, '');
  if (!host) return false;
  if (host === 'localhost') return true;
  if (host.startsWith('[') && host.endsWith(']')) return true;
  if (/^\d{1,3}(?:\.\d{1,3}){3}$/.test(host)) return true;
  const labels = host.split('.');
  if (labels.length < 2 || labels.some((l) => l.length === 0)) return false;
  const tld = labels[labels.length - 1]!;
  if (tld.length < 2 || !/^[a-z]/.test(tld)) return false;
  return !NON_FEED_WEB_AND_MEDIA_EXTENSIONS.has(tld) && !NON_HOST_EXTRA_EXTENSIONS.has(tld);
}

function isSubscribeOnAndroidPodcastUrl(rawInput: string): boolean {
  let outerStr: string | null = null;
  if (stripHttpSchemeCi(rawInput) !== null) {
    outerStr = rawInput;
  } else if (
    stripPrefixIgnoreAsciiCase(rawInput, 'subscribeonandroid.com/') !== null ||
    stripPrefixIgnoreAsciiCase(rawInput, 'www.subscribeonandroid.com/') !== null
  ) {
    outerStr = `https://${rawInput}`;
  } else {
    return false;
  }

  const afterOuterScheme = stripHttpSchemeCi(outerStr);
  if (!afterOuterScheme || afterOuterScheme.startsWith('/') || afterOuterScheme.startsWith('\\')) {
    return false;
  }
  const authorityEnd = afterOuterScheme.search(/[/?#]/);
  if (authorityEnd === -1 || afterOuterScheme[authorityEnd] !== '/') return false;
  const outerAuthority = afterOuterScheme.slice(0, authorityEnd);
  if (outerAuthority.includes('@') || outerAuthority.includes(':')) return false;
  const outerHost = outerAuthority.toLowerCase().replace(/\.+$/, '');
  if (outerHost !== 'subscribeonandroid.com' && outerHost !== 'www.subscribeonandroid.com') {
    return false;
  }

  const outer = parseValidatedHttpUrl(outerStr);
  if (!outer || outer.username || outer.password || outer.port) return false;

  const rawTail = afterOuterScheme.slice(authorityEnd + 1);
  if (!rawTail || /^[/\\?#]/.test(rawTail)) return false;
  const rawPathPart = rawTail.split(/[?#]/, 1)[0] ?? rawTail;
  if (rawPathPart.split('/').some(isDotSegment)) return false;

  let candidate: string;
  let isSchemeless = false;
  if (stripHttpSchemeCi(rawTail) !== null) {
    candidate = rawTail;
  } else {
    const collapsedHttps = stripPrefixIgnoreAsciiCase(rawTail, 'https:/');
    const collapsedHttp = stripPrefixIgnoreAsciiCase(rawTail, 'http:/');
    if (collapsedHttps && !collapsedHttps.startsWith('/') && !collapsedHttps.startsWith('\\')) {
      candidate = `https://${collapsedHttps}`;
    } else if (collapsedHttp && !collapsedHttp.startsWith('/') && !collapsedHttp.startsWith('\\')) {
      candidate = `http://${collapsedHttp}`;
    } else {
      const hasQuery = rawTail.includes('?');
      if (!rawPathPart.includes('/') && !hasQuery) return false;
      if (rawPathPart.includes('://')) return false;
      candidate = `https://${rawTail}`;
      isSchemeless = true;
    }
  }

  const unwrapped = parseValidatedHttpUrl(candidate);
  if (!unwrapped) return false;
  if (isSchemeless && !isValidSubscribeOnAndroidTargetHost(unwrapped)) return false;
  return true;
}

function isValidNumericPodcastId(digits: string): boolean {
  return (
    digits.length > 0 &&
    digits.length <= MAX_APPLE_PODCAST_ID_DIGITS &&
    /^\d+$/.test(digits) &&
    !/^0+$/.test(digits)
  );
}

function isPodcastDirectoryUrl(parsed: URL, host: string): boolean {
  const segments = parsed.pathname.split('/').filter(Boolean);
  if (host === 'podcasts.apple.com' || host === 'itunes.apple.com') {
    const hasPodcastSegment = segments.some((seg) => /^podcasts?$/i.test(seg));
    const hasMt2 = parsed.searchParams.get('mt') === '2';
    if (!hasPodcastSegment && !hasMt2) return false;
    return segments.some((seg) => {
      const digits = stripPrefixIgnoreAsciiCase(seg, 'id');
      return digits !== null && isValidNumericPodcastId(digits);
    });
  }
  if (host === 'overcast.fm' || host === 'www.overcast.fm') {
    const first = segments[0];
    if (!first) return false;
    if (first.startsWith('+') && first.length > 1) return true;
    const itunesDigits = stripPrefixIgnoreAsciiCase(first, 'itunes');
    return itunesDigits !== null && isValidNumericPodcastId(itunesDigits);
  }
  if (host === 'pca.st' || host === 'www.pca.st') {
    return segments.length > 0;
  }
  if (
    host === 'pocketcasts.com' ||
    host === 'www.pocketcasts.com' ||
    host === 'play.pocketcasts.com'
  ) {
    const podIdx = segments.findIndex((seg) => /^podcasts?$/i.test(seg));
    return podIdx !== -1 && podIdx + 1 < segments.length;
  }
  return false;
}

function hasPathSegment(cleanPath: string, expected: string): boolean {
  return cleanPath.split('/').some((seg) => seg === expected);
}

function isDisallowedJsonApiPath(cleanPath: string): boolean {
  return hasPathSegment(cleanPath, 'wp-json') || hasPathSegment(cleanPath, 'api');
}

function getFileExtension(cleanPath: string): string | null {
  const lastSegment = cleanPath.slice(cleanPath.lastIndexOf('/') + 1);
  const dotIdx = lastSegment.lastIndexOf('.');
  if (dotIdx <= 0 || dotIdx === lastSegment.length - 1) return null;
  return lastSegment.slice(dotIdx + 1).toLowerCase();
}

function hasNonFeedWebOrMediaExtension(cleanPath: string): boolean {
  const ext = getFileExtension(cleanPath);
  return ext !== null && NON_FEED_WEB_AND_MEDIA_EXTENSIONS.has(ext);
}

function isJsonFeedPath(cleanPath: string): boolean {
  if (!cleanPath || isDisallowedJsonApiPath(cleanPath)) return false;
  if (
    cleanPath.endsWith('/feed/json') ||
    cleanPath.endsWith('/feeds/json') ||
    cleanPath.endsWith('/podcast/json') ||
    cleanPath.endsWith('/podcasts/json')
  ) {
    return true;
  }
  const lastSegment = cleanPath.slice(cleanPath.lastIndexOf('/') + 1);
  if (JSON_FEED_FILENAMES.has(lastSegment)) return true;
  return (
    (cleanPath.startsWith('/feeds/') || cleanPath.includes('/feed/podcast/')) &&
    lastSegment.endsWith('.json') &&
    !NON_FEED_JSON_FILENAMES.has(lastSegment)
  );
}

function isPodcastJsonFeedPath(cleanPath: string): boolean {
  if (!cleanPath || isDisallowedJsonApiPath(cleanPath)) return false;
  const lastSegment = cleanPath.slice(cleanPath.lastIndexOf('/') + 1);
  return (
    lastSegment === 'podcast.json' ||
    cleanPath.endsWith('/podcast/json') ||
    cleanPath.endsWith('/podcasts/json') ||
    cleanPath.endsWith('/podcast/feed.json') ||
    cleanPath.endsWith('/podcasts/feed.json') ||
    (cleanPath.includes('/feed/podcast/') && isJsonFeedPath(cleanPath))
  );
}

function hasPodcastFeedQueryParam(parsed: URL): boolean {
  for (const [k, v] of parsed.searchParams.entries()) {
    if (k.toLowerCase() === 'feed' && v.trim().toLowerCase() === 'podcast') {
      return true;
    }
  }
  return false;
}

function isArxivHost(host: string): boolean {
  return host === 'arxiv.org' || host.endsWith('.arxiv.org');
}

/**
 * Returns `true` when `raw` looks like a podcast feed URL, podcast custom URI scheme,
 * Subscribe-on-Android wrapper, known podcast hosting domain, or supported podcast directory link.
 * Used only as a client-side UI hint while keeping `feed_type` unset so the server still performs
 * authoritative detection and SSRF/public-URL validation.
 */
export function isPodcastSubscribeInput(raw: string | null | undefined): boolean {
  if (!raw) return false;
  const trimmed = raw.trim();
  if (!trimmed || hasControlOrBackslashOrSpace(trimmed)) return false;

  if (unwrapCustomSchemeCandidate(trimmed, PODCAST_URI_SCHEMES) !== null) {
    return true;
  }

  const genericUnwrapped = unwrapCustomSchemeCandidate(trimmed, GENERIC_FEED_URI_SCHEMES);
  const effectiveRaw = genericUnwrapped ? genericUnwrapped.href : trimmed;

  if (isSubscribeOnAndroidPodcastUrl(effectiveRaw)) return true;

  let parsed: URL | null = genericUnwrapped;
  if (!parsed) {
    const candidate = /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(effectiveRaw)
      ? effectiveRaw
      : `https://${effectiveRaw}`;
    parsed = parseValidatedHttpUrl(candidate);
  }
  if (!parsed) return false;

  const host = parsed.hostname.toLowerCase().replace(/\.+$/, '');
  if (!host || isArxivHost(host) || isYouTubeChannelInput(parsed.href)) return false;

  if (isPodcastDirectoryUrl(parsed, host)) return true;

  const cleanPath = parsed.pathname.replace(/\/+$/, '').toLowerCase();
  const hasCleanFeedPath =
    cleanPath.length > 0 &&
    !cleanPath.startsWith('/~') &&
    (!hasNonFeedWebOrMediaExtension(cleanPath) || isJsonFeedPath(cleanPath));

  if (KNOWN_PODCAST_FEED_HOSTS.has(host) && hasCleanFeedPath) return true;
  if ((host === 'omnycontent.com' || host.endsWith('.omnycontent.com')) && cleanPath.endsWith('.rss')) {
    return true;
  }
  if (isPodcastJsonFeedPath(cleanPath)) return true;
  if (
    !hasNonFeedWebOrMediaExtension(cleanPath) &&
    (PODCAST_PATH_SUFFIXES.some((suffix) => cleanPath.endsWith(suffix)) ||
      cleanPath.includes('/feed/podcast/'))
  ) {
    return true;
  }
  return hasPodcastFeedQueryParam(parsed);
}

export interface SubscribeFormState {
  url: string;
  selectedType: SubscribeFeedTypeOption;
  typeTouched: boolean;
  title: string;
  includeShorts: boolean;
  fetchFullContent: boolean;
  showInInbox: boolean;
  podcast: PodcastSettingsDraft;
}

/**
 * Resolves the subscribe dropdown value as the user types a URL when they have not
 * explicitly overridden the feed type: YouTube channel/playlist inputs surface the
 * YouTube-specific controls, podcast URLs/schemes/directory links surface Podcast
 * settings, and ordinary inputs stay on (or cleanly revert to) Auto-detect.
 */
export function resolveAutoSubscribeType(
  rawUrl: string,
  currentType: SubscribeFeedTypeOption,
  typeTouched: boolean,
): SubscribeFeedTypeOption {
  if (typeTouched) return currentType;
  if (isYouTubeChannelInput(rawUrl)) return 'youtube';
  if (isPodcastSubscribeInput(rawUrl)) return 'podcast';
  return currentType === 'youtube' || currentType === 'podcast' ? 'auto' : currentType;
}

/**
 * Builds the `CreateFeedRequest` payload from the subscribe form.
 * When `typeTouched` is false (or `'auto'` is selected), omits `feed_type` so the
 * server can auto-detect Podcasts, YouTube, arXiv, and RSS feeds while still forwarding
 * any non-default podcast or YouTube options edited in the auto-revealed settings UI.
 */
export function buildCreateFeedRequest(form: SubscribeFormState): CreateFeedRequest {
  const explicitType: FeedType | undefined =
    form.typeTouched && form.selectedType !== 'auto' ? form.selectedType : undefined;
  const isYouTubeInput =
    explicitType === 'youtube' || (!explicitType && isYouTubeChannelInput(form.url));
  const isPodcastInput =
    explicitType === 'podcast' || (!explicitType && isPodcastSubscribeInput(form.url));

  const payload: CreateFeedRequest = {
    url: form.url,
    title: form.title.trim() || null,
    show_in_inbox: form.showInInbox,
  };
  if (explicitType) {
    payload.feed_type = explicitType;
  }
  if (isYouTubeInput) {
    payload.include_shorts = form.includeShorts;
  } else if (explicitType === 'rss') {
    payload.fetch_full_content = form.fetchFullContent;
  } else if (isPodcastInput) {
    Object.assign(payload, buildPodcastCreatePayload(form.podcast));
  }
  return payload;
}

export interface PostSubscribeFilterState {
  statusFilter: FeedStatusFilter;
  kindFilter: FeedKindFilter;
  searchQuery: string;
}

export interface PostSubscribeFilterResetResult extends PostSubscribeFilterState {
  changed: boolean;
  kindChanged: boolean;
}

/**
 * Computes which active Feeds directory filters would hide a newly subscribed `feed`
 * and returns the minimal reset needed so the feed is immediately visible.
 */
export function computePostSubscribeFilterReset(
  feed: Pick<
    Feed,
    'feed_type' | 'is_active' | 'last_error' | 'title' | 'url' | 'site_url' | 'description'
  >,
  displayLabel: string,
  current: PostSubscribeFilterState,
): PostSubscribeFilterResetResult {
  let nextStatus = current.statusFilter;
  if (
    (current.statusFilter === 'paused' && feed.is_active) ||
    (current.statusFilter === 'active' && !feed.is_active) ||
    (current.statusFilter === 'errors' && (!feed.is_active || !feed.last_error))
  ) {
    nextStatus = 'all';
  }

  let nextKind = current.kindFilter;
  if (current.kindFilter !== 'all' && current.kindFilter !== feed.feed_type) {
    nextKind = 'all';
  }

  let nextSearch = current.searchQuery;
  if (current.searchQuery.trim() && !matchesFeedFilter(feed, current.searchQuery, displayLabel)) {
    nextSearch = '';
  }

  const kindChanged = nextKind !== current.kindFilter;
  const changed =
    kindChanged || nextStatus !== current.statusFilter || nextSearch !== current.searchQuery;

  return {
    statusFilter: nextStatus,
    kindFilter: nextKind,
    searchQuery: nextSearch,
    changed,
    kindChanged,
  };
}
