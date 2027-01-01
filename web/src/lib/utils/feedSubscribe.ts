import type { CreateFeedRequest, Feed, FeedType } from '../api/types';
import { isActiveFinishedPodcast, matchesFeedStatusFilter } from './feedSort';
import { buildPodcastCreatePayload, type PodcastSettingsDraft } from './podcastSettings';
import { matchesFeedFilter } from './textSearch';
import { isYouTubeChannelInput } from './video';

export type SubscribeFeedTypeOption = 'auto' | FeedType;
export type FeedStatusFilter = 'all' | 'active' | 'errors' | 'paused' | 'finished';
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
  'epub',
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
const MAX_UNWRAP_DEPTH = 2;
const MAX_GOOGLE_PODCASTS_BASE64_LEN = 4096;
const MAX_SYNC_URL_LEN = 2048;
const UTF8_FATAL_DECODER = new TextDecoder('utf-8', { fatal: true });

type FeedSubscriptionSchemeKind = 'podcast' | 'generic';

interface UnwrappedFeedSubscription {
  url: URL;
  kind: FeedSubscriptionSchemeKind;
}

function stripPrefixIgnoreAsciiCase(raw: string, prefix: string): string | null {
  if (raw.length < prefix.length) return null;
  if (raw.slice(0, prefix.length).toLowerCase() !== prefix.toLowerCase()) return null;
  return raw.slice(prefix.length);
}

function stripHttpSchemeCi(raw: string): string | null {
  return stripPrefixIgnoreAsciiCase(raw, 'https://') ?? stripPrefixIgnoreAsciiCase(raw, 'http://');
}

function hasControlOrBackslashOrSpace(raw: string): boolean {
  // oxlint-disable-next-line no-control-regex -- intentionally rejects ASCII control characters
  return /[\x00-\x1f\x7f\\\s]/.test(raw);
}

function normalizedSingleDotHost(rawHost: string): string {
  const trimmed = rawHost.trim().toLowerCase();
  return trimmed.endsWith('.') ? trimmed.slice(0, -1) : trimmed;
}

function extractRawHostFromAuthority(authority: string): string | null {
  const atIdx = authority.lastIndexOf('@');
  const hostPort = atIdx === -1 ? authority : authority.slice(atIdx + 1);
  if (!hostPort) return null;
  if (hostPort.startsWith('[')) {
    const closeIdx = hostPort.indexOf(']');
    return closeIdx === -1 ? null : hostPort.slice(0, closeIdx + 1);
  }
  const colonIdx = hostPort.indexOf(':');
  const rawHost = colonIdx === -1 ? hostPort : hostPort.slice(0, colonIdx);
  return rawHost || null;
}

function isStrictDecimalIpv4(rawHost: string): boolean {
  const stripped = normalizedSingleDotHost(rawHost);
  const octets = stripped.split('.');
  if (octets.length !== 4) return false;
  return octets.every((octet) => /^(?:0|[1-9]\d{0,2})$/.test(octet) && Number(octet) <= 255);
}

function parseValidatedHttpUrl(candidate: string): URL | null {
  if (hasControlOrBackslashOrSpace(candidate)) return null;
  const afterScheme = stripHttpSchemeCi(candidate);
  if (!afterScheme || afterScheme.startsWith('/') || afterScheme.startsWith('\\')) return null;
  const authorityEnd = afterScheme.search(/[/?#]/);
  const authority = authorityEnd === -1 ? afterScheme : afterScheme.slice(0, authorityEnd);
  if (!authority) return null;
  const rawHost = extractRawHostFromAuthority(authority);
  if (!rawHost) return null;
  try {
    const parsed = new URL(candidate);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
    if (!parsed.hostname) return null;
    // Reject empty-userinfo `@` / `:@` parser differentials (mirrors Rust `subscription_url.rs`).
    if (authority.includes('@') && !parsed.username && !parsed.password) return null;
    // Reject non-canonical IPv4 literals (hex/octal/integer) before WHATWG canonicalizes them.
    if (/^\d{1,3}(?:\.\d{1,3}){3}$/.test(parsed.hostname) && !isStrictDecimalIpv4(rawHost)) {
      return null;
    }
    return parsed;
  } catch {
    return null;
  }
}

function unwrapCustomSchemeOnce(raw: string): UnwrappedFeedSubscription | null {
  let rest: string | null = null;
  let kind: FeedSubscriptionSchemeKind = 'generic';
  for (const prefix of PODCAST_URI_SCHEMES) {
    const stripped = stripPrefixIgnoreAsciiCase(raw, prefix);
    if (stripped !== null) {
      rest = stripped;
      kind = 'podcast';
      break;
    }
  }
  if (rest === null) {
    for (const prefix of GENERIC_FEED_URI_SCHEMES) {
      const stripped = stripPrefixIgnoreAsciiCase(raw, prefix);
      if (stripped !== null) {
        rest = stripped;
        kind = 'generic';
        break;
      }
    }
  }
  if (rest === null) return null;

  let unwrapped: URL | null = null;
  if (rest.startsWith('//')) {
    const afterSlashes = rest.slice(2);
    if (!afterSlashes || afterSlashes.startsWith('/') || afterSlashes.startsWith('\\')) {
      return null;
    }
    if (stripHttpSchemeCi(afterSlashes) !== null) {
      unwrapped = parseValidatedHttpUrl(afterSlashes);
    } else {
      const beforeQuery = afterSlashes.split(/[?#]/, 1)[0] ?? afterSlashes;
      if (beforeQuery.includes('://')) return null;
      unwrapped = parseValidatedHttpUrl(`https://${afterSlashes}`);
    }
  } else if (stripHttpSchemeCi(rest) !== null) {
    unwrapped = parseValidatedHttpUrl(rest);
  }
  return unwrapped ? { url: unwrapped, kind } : null;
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

function isSubscribeOnAndroidHost(host: string): boolean {
  const normalized = normalizedSingleDotHost(host);
  return normalized === 'subscribeonandroid.com' || normalized === 'www.subscribeonandroid.com';
}

function isGooglePodcastsHost(host: string): boolean {
  return normalizedSingleDotHost(host) === 'podcasts.google.com';
}

function isGooglePodcastsFeedWrapper(parsed: URL, host: string): boolean {
  if (!isGooglePodcastsHost(host)) return false;
  const trimmedPath = parsed.pathname.replace(/^\/+/, '').toLowerCase();
  return trimmedPath === 'feed' || trimmedPath.startsWith('feed/');
}

function isFeedSubscriptionWrapper(parsed: URL, host: string): boolean {
  return isSubscribeOnAndroidHost(host) || isGooglePodcastsFeedWrapper(parsed, host);
}

function extractVerifiedWrapperRawTail(
  outerStr: string,
  matchesHost: (host: string) => boolean,
): string | null {
  const afterOuterScheme = stripHttpSchemeCi(outerStr);
  if (!afterOuterScheme || afterOuterScheme.startsWith('/') || afterOuterScheme.startsWith('\\')) {
    return null;
  }
  const authorityEnd = afterOuterScheme.search(/[/?#]/);
  if (authorityEnd === -1 || afterOuterScheme[authorityEnd] !== '/') return null;
  const outerAuthority = afterOuterScheme.slice(0, authorityEnd);
  if (
    outerAuthority.includes('@') ||
    outerAuthority.includes(':') ||
    !matchesHost(outerAuthority)
  ) {
    return null;
  }
  const outer = parseValidatedHttpUrl(outerStr);
  if (!outer || !matchesHost(outer.hostname) || outer.username || outer.password || outer.port) {
    return null;
  }
  return afterOuterScheme.slice(authorityEnd + 1);
}

function isValidSubscribeOnAndroidTargetHost(parsed: URL): boolean {
  const host = normalizedSingleDotHost(parsed.hostname);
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

function unwrapSubscribeOnAndroidOnce(rawInput: string): UnwrappedFeedSubscription | null {
  let outerStr: string | null = null;
  if (stripHttpSchemeCi(rawInput) !== null) {
    outerStr = rawInput;
  } else if (
    stripPrefixIgnoreAsciiCase(rawInput, 'subscribeonandroid.com/') !== null ||
    stripPrefixIgnoreAsciiCase(rawInput, 'www.subscribeonandroid.com/') !== null
  ) {
    outerStr = `https://${rawInput}`;
  } else {
    return null;
  }

  const rawTail = extractVerifiedWrapperRawTail(outerStr, isSubscribeOnAndroidHost);
  if (!rawTail || /^[/\\?#]/.test(rawTail)) return null;
  const rawPathPart = rawTail.split(/[?#]/, 1)[0] ?? rawTail;
  if (rawPathPart.split('/').some(isDotSegment)) return null;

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
      if (!rawPathPart.includes('/') && !hasQuery) return null;
      if (rawPathPart.includes('://')) return null;
      candidate = `https://${rawTail}`;
      isSchemeless = true;
    }
  }

  const unwrapped = parseValidatedHttpUrl(candidate);
  if (!unwrapped) return null;
  if (isSchemeless && !isValidSubscribeOnAndroidTargetHost(unwrapped)) return null;
  return { url: unwrapped, kind: 'podcast' };
}

function base64CharValue(ch: string): number {
  const code = ch.charCodeAt(0);
  if (code >= 65 && code <= 90) return code - 65; // A-Z
  if (code >= 97 && code <= 122) return code - 71; // a-z
  if (code >= 48 && code <= 57) return code + 4; // 0-9
  if (ch === '+' || ch === '-') return 62;
  if (ch === '/' || ch === '_') return 63;
  return -1;
}

function decodeGooglePodcastsBase64(rawEncoded: string): string | null {
  if (!rawEncoded || rawEncoded.length > MAX_GOOGLE_PODCASTS_BASE64_LEN) return null;

  let normalized = '';
  for (let i = 0; i < rawEncoded.length;) {
    const ch = rawEncoded[i]!;
    if (ch === '%') {
      if (i + 2 >= rawEncoded.length) return null;
      const hex = rawEncoded.slice(i + 1, i + 3).toUpperCase();
      if (hex === '3D') {
        normalized += '=';
      } else if (hex === '2B') {
        normalized += '+';
      } else if (hex === '2F') {
        normalized += '/';
      } else {
        return null;
      }
      i += 3;
    } else {
      normalized += ch;
      i += 1;
    }
  }

  let padCount = 0;
  while (padCount < normalized.length && normalized[normalized.length - 1 - padCount] === '=') {
    padCount += 1;
  }
  if (padCount > 2 || (padCount > 0 && normalized.length % 4 !== 0)) return null;

  const data = normalized.slice(0, normalized.length - padCount);
  if (!data || data.length % 4 === 1) return null;

  const remainderBytes = data.length % 4 === 0 ? 0 : data.length % 4 === 2 ? 1 : 2;
  const decodedLen = Math.floor(data.length / 4) * 3 + remainderBytes;
  if (decodedLen === 0 || decodedLen > MAX_SYNC_URL_LEN) return null;

  let sawStd = false;
  let sawUrlSafe = false;
  let stdB64 = '';
  for (let i = 0; i < data.length; i += 1) {
    const ch = data[i]!;
    if (ch === '+' || ch === '/') {
      sawStd = true;
      stdB64 += ch;
    } else if (ch === '-') {
      sawUrlSafe = true;
      stdB64 += '+';
    } else if (ch === '_') {
      sawUrlSafe = true;
      stdB64 += '/';
    } else if (base64CharValue(ch) >= 0) {
      stdB64 += ch;
    } else {
      return null;
    }
  }
  if (sawStd && sawUrlSafe) return null;

  const lastVal = base64CharValue(data[data.length - 1]!);
  if (data.length % 4 === 2 && (lastVal & 0x0f) !== 0) return null;
  if (data.length % 4 === 3 && (lastVal & 0x03) !== 0) return null;

  const paddedStd = stdB64 + '='.repeat((4 - (stdB64.length % 4)) % 4);
  try {
    const binary = atob(paddedStd);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      bytes[i] = binary.charCodeAt(i);
    }
    return UTF8_FATAL_DECODER.decode(bytes);
  } catch {
    return null;
  }
}

function unwrapGooglePodcastsOnce(rawInput: string): UnwrappedFeedSubscription | null {
  let outerStr: string | null = null;
  if (stripHttpSchemeCi(rawInput) !== null) {
    outerStr = rawInput;
  } else if (stripPrefixIgnoreAsciiCase(rawInput, 'podcasts.google.com/') !== null) {
    outerStr = `https://${rawInput}`;
  } else {
    return null;
  }

  const rawTail = extractVerifiedWrapperRawTail(outerStr, isGooglePodcastsHost);
  if (!rawTail) return null;
  const rawPathPart = rawTail.split(/[?#]/, 1)[0] ?? rawTail;
  if (
    !rawPathPart ||
    rawPathPart.startsWith('/') ||
    rawPathPart.startsWith('\\') ||
    rawPathPart.includes('//') ||
    rawPathPart.includes('\\') ||
    rawPathPart.split('/').some(isDotSegment)
  ) {
    return null;
  }

  const afterFeed = stripPrefixIgnoreAsciiCase(rawPathPart, 'feed/');
  if (afterFeed === null) return null;
  const rawEncoded = afterFeed.endsWith('/') ? afterFeed.slice(0, -1) : afterFeed;
  const decoded = decodeGooglePodcastsBase64(rawEncoded);
  if (decoded === null) return null;

  const unwrapped = parseValidatedHttpUrl(decoded);
  if (!unwrapped || unwrapped.href.length > MAX_SYNC_URL_LEN) return null;
  return { url: unwrapped, kind: 'podcast' };
}

function unwrapOnce(raw: string): UnwrappedFeedSubscription | null {
  return (
    unwrapCustomSchemeOnce(raw) ??
    unwrapSubscribeOnAndroidOnce(raw) ??
    unwrapGooglePodcastsOnce(raw)
  );
}

function unwrapFeedSubscriptionUrlWithKind(rawInput: string): UnwrappedFeedSubscription | null {
  const first = unwrapOnce(rawInput);
  if (!first) return null;
  let currentUrl = first.url;
  let kind: FeedSubscriptionSchemeKind = first.kind;
  for (let depth = 1; depth < MAX_UNWRAP_DEPTH; depth += 1) {
    const next = unwrapOnce(currentUrl.href);
    if (!next) break;
    currentUrl = next.url;
    if (next.kind === 'podcast') {
      kind = 'podcast';
    }
  }
  const finalHost = normalizedSingleDotHost(currentUrl.hostname);
  if (isFeedSubscriptionWrapper(currentUrl, finalHost)) return null;
  return { url: currentUrl, kind };
}

function isBlubrryHostedPodcastFeedPath(host: string, cleanPath: string): boolean {
  if (!host.endsWith('.blubrry.net') || host.length <= '.blubrry.net'.length) return false;
  const sub = host.slice(0, -'.blubrry.net'.length);
  if (!sub || sub.startsWith('.') || sub.endsWith('.')) return false;
  if (hasNonFeedWebOrMediaExtension(cleanPath)) return false;
  if (!cleanPath.startsWith('/feed/')) return false;
  const slug = cleanPath.slice('/feed/'.length);
  return (
    slug.length > 0 &&
    !slug.includes('/') &&
    slug !== 'rss' &&
    slug !== 'rss2' &&
    slug !== 'atom' &&
    slug !== 'rdf' &&
    slug !== 'json' &&
    slug !== 'comments'
  );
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

  const unwrapped = unwrapFeedSubscriptionUrlWithKind(trimmed);
  let parsed: URL | null;
  if (unwrapped) {
    const unwrappedHost = normalizedSingleDotHost(unwrapped.url.hostname);
    if (!unwrappedHost || isArxivHost(unwrappedHost) || isYouTubeChannelInput(unwrapped.url.href)) {
      return false;
    }
    if (unwrapped.kind === 'podcast') return true;
    parsed = unwrapped.url;
  } else {
    const candidate = /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(trimmed) ? trimmed : `https://${trimmed}`;
    parsed = parseValidatedHttpUrl(candidate);
  }
  if (!parsed) return false;

  const host = normalizedSingleDotHost(parsed.hostname);
  if (
    !host ||
    isFeedSubscriptionWrapper(parsed, host) ||
    isArxivHost(host) ||
    isYouTubeChannelInput(parsed.href)
  ) {
    return false;
  }

  if (isPodcastDirectoryUrl(parsed, host)) return true;

  const cleanPath = parsed.pathname.replace(/\/+$/, '').toLowerCase();
  const hasCleanFeedPath =
    cleanPath.length > 0 &&
    !cleanPath.startsWith('/~') &&
    (!hasNonFeedWebOrMediaExtension(cleanPath) || isJsonFeedPath(cleanPath));

  if (KNOWN_PODCAST_FEED_HOSTS.has(host) && hasCleanFeedPath) return true;
  if (isBlubrryHostedPodcastFeedPath(host, cleanPath)) return true;
  if (
    (host === 'omnycontent.com' || host.endsWith('.omnycontent.com')) &&
    cleanPath.endsWith('.rss')
  ) {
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
  > &
    Partial<Pick<Feed, 'entry_count' | 'consumed_count' | 'unread_count'>>,
  displayLabel: string,
  current: PostSubscribeFilterState,
): PostSubscribeFilterResetResult {
  const normalizedFeed = {
    ...feed,
    entry_count: feed.entry_count ?? 0,
    consumed_count: feed.consumed_count ?? 0,
    unread_count: feed.unread_count ?? 0,
  };
  let nextStatus = current.statusFilter;
  if (!matchesFeedStatusFilter(normalizedFeed, current.statusFilter)) {
    nextStatus = isActiveFinishedPodcast(normalizedFeed) ? 'finished' : 'all';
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
