export function extractDisplayHost(rawUrl: string | null | undefined): string | null {
  if (!rawUrl) return null;
  try {
    const u = new URL(rawUrl);
    return u.hostname.replace(/^www\./i, '') || null;
  } catch {
    return null;
  }
}

const YOUTUBE_HANDLE_RE = /^@[\p{L}\p{N}._-]{1,64}$/u;
const YOUTUBE_CHANNEL_ID_RE = /^UC[A-Za-z0-9_-]{22}$/;

export function isYouTubeHandle(raw: string | null | undefined): boolean {
  if (!raw) return false;
  return YOUTUBE_HANDLE_RE.test(raw.trim());
}

export function isYouTubeChannelId(raw: string | null | undefined): boolean {
  if (!raw) return false;
  return YOUTUBE_CHANNEL_ID_RE.test(raw.trim());
}

export function normalizeUrlInput(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) return '';
  if (/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(trimmed)) {
    return trimmed;
  }
  // Preserve bare YouTube @handles and UC... channel IDs for server-side channel discovery.
  if (isYouTubeHandle(trimmed) || isYouTubeChannelId(trimmed)) {
    return trimmed;
  }
  return `https://${trimmed}`;
}

/** Allows only http(s) URLs and rejects synthetic `roche.local` placeholders. */
export function safeHttpHref(raw: string | null | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    const host = u.hostname.toLowerCase().replace(/\.$/, '');
    if (!host || host === 'roche.local' || host.endsWith('.roche.local')) return null;
    return u.href;
  } catch {
    return null;
  }
}

const ALLOWED_PUBLIC_PORTS = new Set([80, 443, 8080, 8443]);

const INTERNAL_HOST_TLDS = new Set(['localhost', 'local', 'internal', 'home', 'lan']);

function hasAsciiControlChar(s: string): boolean {
  for (let i = 0; i < s.length; i++) {
    const code = s.charCodeAt(i);
    if (code <= 0x1f || code === 0x7f) return true;
  }
  return false;
}

/**
 * Mirrors Rust `extract_strict_http_raw_host`: validates strict raw HTTP(S) authority syntax
 * before WHATWG `new URL()` canonicalization so control characters, authority confusion (`\@`),
 * embedded credentials (`@`), and malformed IPv6 brackets are rejected consistently.
 */
function extractStrictHttpRawHost(trimmed: string): string | null {
  if (hasAsciiControlChar(trimmed)) return null;
  const lower = trimmed.slice(0, 8).toLowerCase();
  let afterScheme: string;
  if (lower.startsWith('https://')) {
    afterScheme = trimmed.slice(8);
  } else if (lower.startsWith('http://')) {
    afterScheme = trimmed.slice(7);
  } else {
    return null;
  }
  if (!afterScheme || afterScheme.startsWith('/') || afterScheme.startsWith('\\')) {
    return null;
  }
  let authorityEnd = afterScheme.length;
  for (let i = 0; i < afterScheme.length; i++) {
    const ch = afterScheme[i];
    if (ch === '/' || ch === '?' || ch === '#') {
      authorityEnd = i;
      break;
    }
  }
  const authority = afterScheme.slice(0, authorityEnd);
  if (!authority || authority.includes('@') || authority.includes('\\')) {
    return null;
  }
  let rawHost: string;
  if (authority.startsWith('[')) {
    const closeIdx = authority.indexOf(']');
    if (closeIdx === -1) return null;
    rawHost = authority.slice(0, closeIdx + 1);
  } else {
    const colonIdx = authority.indexOf(':');
    rawHost = colonIdx === -1 ? authority : authority.slice(0, colonIdx);
  }
  if (!rawHost || rawHost.includes('%')) {
    return null;
  }
  return rawHost;
}

function parseStrictIpv4Octets(host: string): [number, number, number, number] | null {
  const withoutTrailingDot = host.endsWith('.') ? host.slice(0, -1) : host;
  const parts = withoutTrailingDot.split('.');
  if (parts.length !== 4) return null;
  const nums: number[] = [];
  for (const part of parts) {
    if (!/^(?:0|[1-9]\d{0,2})$/.test(part)) return null;
    const n = Number(part);
    if (!Number.isInteger(n) || n < 0 || n > 255) return null;
    nums.push(n);
  }
  return nums as [number, number, number, number];
}

function isNonPublicIpv4Octets([a, b, c]: [number, number, number, number]): boolean {
  if (a === 0 || a === 10 || a === 127) return true; // Unspecified / RFC1918 / Loopback
  if (a === 100 && b >= 64 && b <= 127) return true; // CGNAT / Tailscale 100.64.0.0/10
  if (a === 169 && b === 254) return true; // Link-local 169.254.0.0/16
  if (a === 172 && b >= 16 && b <= 31) return true; // RFC1918 172.16.0.0/12
  if (a === 192 && b === 0 && c === 0) return true; // RFC 6890 IETF Protocol Assignments 192.0.0.0/24
  if (a === 192 && b === 0 && c === 2) return true; // RFC 5737 TEST-NET-1 192.0.2.0/24
  if (a === 192 && b === 88 && c === 99) return true; // RFC 7526 6to4 Relay 192.88.99.0/24
  if (a === 192 && b === 168) return true; // RFC1918 192.168.0.0/16
  if (a === 198 && (b === 18 || b === 19)) return true; // RFC 2544 Benchmarking 198.18.0.0/15
  if (a === 198 && b === 51 && c === 100) return true; // RFC 5737 TEST-NET-2 198.51.100.0/24
  if (a === 203 && b === 0 && c === 113) return true; // RFC 5737 TEST-NET-3 203.0.113.0/24
  if (a >= 224) return true; // Multicast (224.0.0.0/4) & Reserved/Broadcast (240.0.0.0/4)
  return false;
}

function parseIpv6Hextets(raw: string): number[] | null {
  if (!raw || raw.includes('%')) return null; // Reject zone IDs
  const halves = raw.split('::');
  if (halves.length > 2) return null;

  const parsePart = (part: string, allowEmbeddedIpv4: boolean): number[] | null => {
    if (!part) return [];
    const tokens = part.split(':');
    const out: number[] = [];
    for (let i = 0; i < tokens.length; i++) {
      const tok = tokens[i]!;
      if (tok.includes('.')) {
        if (!allowEmbeddedIpv4 || i !== tokens.length - 1 || tok.endsWith('.')) return null;
        const octets = parseStrictIpv4Octets(tok);
        if (!octets) return null;
        out.push((octets[0] << 8) | octets[1], (octets[2] << 8) | octets[3]);
      } else {
        if (!/^[0-9a-f]{1,4}$/i.test(tok)) return null;
        out.push(Number.parseInt(tok, 16));
      }
    }
    return out;
  };

  if (halves.length === 1) {
    const groups = parsePart(halves[0] ?? '', true);
    return groups && groups.length === 8 ? groups : null;
  }

  const left = parsePart(halves[0] ?? '', false);
  if (!left) return null;
  const right = parsePart(halves[1] ?? '', true);
  if (!right) return null;
  const fill = 8 - (left.length + right.length);
  if (fill < 1) return null;
  return [...left, ...new Array<number>(fill).fill(0), ...right];
}

function isNonPublicIpv6(rawBracketedOrBare: string): boolean {
  const bare =
    rawBracketedOrBare.startsWith('[') && rawBracketedOrBare.endsWith(']')
      ? rawBracketedOrBare.slice(1, -1)
      : rawBracketedOrBare;
  const groups = parseIpv6Hextets(bare);
  if (!groups) return true; // Unparseable IPv6 literal -> treat as unsafe

  const s0 = groups[0]!;
  const s1 = groups[1]!;
  const s2 = groups[2]!;
  const s3 = groups[3]!;
  const s4 = groups[4]!;
  const s5 = groups[5]!;
  const s6 = groups[6]!;
  const s7 = groups[7]!;

  // Multicast ff00::/8
  if ((s0 & 0xff00) === 0xff00) return true;

  // IPv4-mapped IPv6 ::ffff:0:0/96 -> delegate to IPv4 global check
  if (s0 === 0 && s1 === 0 && s2 === 0 && s3 === 0 && s4 === 0 && s5 === 0xffff) {
    return isNonPublicIpv4Octets([(s6 >> 8) & 0xff, s6 & 0xff, (s7 >> 8) & 0xff, s7 & 0xff]);
  }

  // Deprecated IPv4-compatible ::/96 (also covers :: unspecified and ::1 loopback)
  if (s0 === 0 && s1 === 0 && s2 === 0 && s3 === 0 && s4 === 0 && s5 === 0) return true;
  // NAT64 Well-Known Prefix (64:ff9b::/96) & Local-Use NAT64 (64:ff9b:1::/48)
  if (s0 === 0x0064 && s1 === 0xff9b) return true;
  // SIIT IPv4-translated ::ffff:0:0:0/96
  if (s0 === 0 && s1 === 0 && s2 === 0 && s3 === 0 && s4 === 0xffff && s5 === 0) return true;
  // Discard-Only 100::/64
  if (s0 === 0x0100 && s1 === 0 && s2 === 0 && s3 === 0) return true;
  // IETF Protocol Assignments 2001::/23 (Teredo 2001:0::/32, Benchmarking 2001:2::/48,
  // ORCHIDv1 2001:10::/28, ORCHIDv2 2001:20::/28) & Documentation 2001:db8::/32
  if (s0 === 0x2001 && (s1 < 0x0200 || s1 === 0x0db8)) return true;
  // 6to4 2002::/16 (can embed private/loopback IPv4)
  if (s0 === 0x2002) return true;
  // Documentation RFC 9637 3fff::/20
  if (s0 === 0x3fff && (s1 & 0xf000) === 0x0000) return true;
  // SRv6 SIDs RFC 9602 5f00::/16
  if (s0 === 0x5f00) return true;
  // ULA fc00::/7
  if ((s0 & 0xfe00) === 0xfc00) return true;
  // Link-local fe80::/10
  if ((s0 & 0xffc0) === 0xfe80) return true;
  // Deprecated site-local fec0::/10
  if ((s0 & 0xffc0) === 0xfec0) return true;

  return false;
}

function isLocalOrTailnetDomain(normalizedDomain: string): boolean {
  if (
    normalizedDomain === 'home.arpa' ||
    normalizedDomain.endsWith('.home.arpa') ||
    normalizedDomain.endsWith('.ts.net')
  ) {
    return true;
  }
  const lastDot = normalizedDomain.lastIndexOf('.');
  if (lastDot === -1) return true;
  const tld = normalizedDomain.slice(lastDot + 1);
  return INTERNAL_HOST_TLDS.has(tld);
}

/**
 * Normalizes and validates a public multi-label DNS domain name (rejecting single-label hosts,
 * empty labels, non-alphabetic TLDs, and local/tailnet namespaces).
 */
function normalizePublicDomainHost(rawHost: string): string | null {
  const lowered = rawHost.toLowerCase();
  const normalized = lowered.endsWith('.') ? lowered.slice(0, -1) : lowered;
  if (!normalized || !normalized.includes('.')) return null;
  const labels = normalized.split('.');
  if (labels.some((label) => !label)) return null;
  const tld = labels[labels.length - 1]!;
  if (!/^[a-z]/.test(tld)) return null;
  if (isLocalOrTailnetDomain(normalized)) return null;
  return normalized;
}

export interface SafePublicHttpOptions {
  /** Restrict ports to `{80, 443, 8080, 8443}` (mirrors Rust `parse_public_url`). */
  restrictPorts?: boolean;
}

/**
 * SSRF-safe public HTTP(S) URL validator mirroring Rust `core::url_guard::sanitize_public_http_href`
 * (and `parse_public_url` when `options.restrictPorts` is `true`): rejects non-HTTP(S) schemes,
 * credentialed/malformed authorities, non-canonical IPv4 literals, non-global IPv4/IPv6 ranges,
 * single-label hosts, and local/tailnet domains.
 */
export function safePublicHttpHref(
  raw?: string | null,
  options?: SafePublicHttpOptions,
): string | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const rawHost = extractStrictHttpRawHost(trimmed);
  if (!rawHost) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    if (u.username || u.password) return null;
    if (options?.restrictPorts && u.port) {
      const portNum = Number(u.port);
      if (!Number.isInteger(portNum) || !ALLOWED_PUBLIC_PORTS.has(portNum)) return null;
    }
    const host = u.hostname.toLowerCase();
    if (!host) return null;

    if (host.startsWith('[') || host.includes(':')) {
      return isNonPublicIpv6(host) ? null : u.href;
    }

    const ipv4 = parseStrictIpv4Octets(host);
    if (ipv4) {
      if (!parseStrictIpv4Octets(rawHost)) return null;
      return isNonPublicIpv4Octets(ipv4) ? null : u.href;
    }

    return normalizePublicDomainHost(host) ? u.href : null;
  } catch {
    return null;
  }
}

export function isPublicFaviconHost(rawUrl: string | null | undefined): string | null {
  if (!rawUrl) return null;
  const trimmed = rawUrl.trim();
  if (!trimmed) return null;
  const rawHost = extractStrictHttpRawHost(trimmed);
  if (!rawHost) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    if (u.username || u.password) return null;
    const host = u.hostname.toLowerCase();
    if (!host || host.startsWith('[') || host.includes(':') || parseStrictIpv4Octets(host)) {
      return null;
    }
    const domain = normalizePublicDomainHost(host);
    if (!domain || domain.endsWith('.arpa')) return null;
    if (domain.startsWith('www.')) {
      const stripped = domain.slice(4);
      if (stripped.includes('.')) return stripped;
    }
    return domain;
  } catch {
    return null;
  }
}

const FEED_PROXY_HOSTS = new Set([
  'feeds.feedburner.com',
  'feeds2.feedburner.com',
  'feedproxy.google.com',
  'feedburner.google.com',
  'feeds.megaphone.fm',
  'feeds.simplecast.com',
  'feeds.transistor.fm',
  'anchor.fm',
  'feeds.acast.com',
  'rss.acast.com',
  'feeds.buzzsprout.com',
  'rss.buzzsprout.com',
  'feeds.captivate.fm',
  'feeds.libsyn.com',
  'feeds.fireside.fm',
  'feeds.redcircle.com',
  'feeds.soundcloud.com',
  'feeds.podbean.com',
  'feed.podbean.com',
  'feeds.spreaker.com',
  'rss.art19.com',
  'omnycontent.com',
]);

/**
 * Mirrors Rust `core::url_guard::is_feed_proxy_host`: identifies third-party feed-hosting or
 * feed-proxy domains whose origin favicon represents the hosting platform rather than the publisher.
 */
export function isFeedProxyHost(host: string | null | undefined): boolean {
  if (!host) return false;
  const normalized = host.trim().replace(/\.+$/, '').toLowerCase();
  if (!normalized) return false;
  return (
    normalized === 'feedburner.com' ||
    normalized.endsWith('.feedburner.com') ||
    normalized.endsWith('.omnycontent.com') ||
    FEED_PROXY_HOSTS.has(normalized)
  );
}

const FAVICON_NOISE_FULL_MARKERS = [
  '/images/core/emoji/',
  '/wp-includes/images/smilies/',
  '/wpcom-smileys/',
  'twemoji.maxcdn.com/',
  '/twemoji/',
  'twemoji',
  'feeds.feedburner.com/~',
  '/spacer.gif',
  '/blank.gif',
  '/1x1.gif',
  '/pixel.gif',
];

const FAVICON_NOISE_PATH_MARKERS = [
  '/1x1.',
  '/1x1/',
  '/spacer.',
  '/blank.gif',
  '/blank.png',
  '/pixel.gif',
  '/pixel.png',
];

function isFaviconNoiseUrl(u: URL): boolean {
  const fullLower = u.href.toLowerCase();
  if (FAVICON_NOISE_FULL_MARKERS.some((marker) => fullLower.includes(marker))) {
    return true;
  }
  const pathLower = u.pathname.toLowerCase();
  return FAVICON_NOISE_PATH_MARKERS.some((marker) => pathLower.includes(marker));
}

/**
 * Returns `true` when `rawUrl`'s path ends with `.svg` or `.svgz` (ASCII case-insensitive),
 * ignoring any query string or fragment (mirrors Rust `core::url_guard::is_svg_favicon_url`).
 */
export function isSvgFaviconUrl(rawUrl: string | null | undefined): boolean {
  if (!rawUrl) return false;
  const trimmed = rawUrl.trim();
  if (!trimmed) return false;
  let pathPart: string;
  try {
    pathPart = new URL(trimmed).pathname;
  } catch {
    pathPart = trimmed.split('#', 1)[0]?.split('?', 1)[0] ?? '';
  }
  const lower = pathPart.toLowerCase();
  return lower.endsWith('.svg') || lower.endsWith('.svgz');
}

/** Returns true when a URL's path ends with a small favicon/vector icon extension (`.ico`, `.svg`, `.svgz`). */
export function isIconAssetUrl(rawUrl: string | null | undefined): boolean {
  if (!rawUrl) return false;
  if (isSvgFaviconUrl(rawUrl)) return true;
  const trimmed = rawUrl.trim();
  if (!trimmed) return false;
  let pathPart: string;
  try {
    pathPart = new URL(trimmed).pathname;
  } catch {
    pathPart = trimmed.split('#', 1)[0]?.split('?', 1)[0] ?? '';
  }
  return pathPart.toLowerCase().endsWith('.ico');
}

export interface FaviconCandidateInput {
  imageUrl?: string | null;
  siteUrl?: string | null;
  url?: string | null;
  itemUrl?: string | null;
  /** Prefer HTTPS when upgrading default-port HTTP origins/icons (defaults to `window.location.protocol === 'https:'`). */
  preferHttps?: boolean;
}

function isHttpsOriginEnvironment(): boolean {
  return typeof window !== 'undefined' && window.location?.protocol === 'https:';
}

function buildFaviconOrigin(u: URL, preferHttps: boolean): string | null {
  const host = u.hostname.toLowerCase().replace(/\.$/, '');
  if (!host) return null;
  const port = u.port;
  if (u.protocol === 'https:') {
    // Only omit default HTTPS port 443; preserve explicit non-default ports like https://host:80/.
    return port && port !== '443' ? `https://${host}:${port}` : `https://${host}`;
  }
  if (u.protocol === 'http:') {
    if (preferHttps) {
      // Strip default HTTP port 80 when upgrading http:// -> https://.
      if (!port || port === '80') {
        return `https://${host}`;
      }
      return null;
    }
    return port && port !== '80' ? `http://${host}:${port}` : `http://${host}`;
  }
  return null;
}

/**
 * Builds a deduplicated, ordered list of safe public HTTP(S) favicon candidate URLs:
 * 1. Validated stored `imageUrl` (public non-IP HTTP(S), allowed port, non-noise; default-port HTTP
 *    upgraded to HTTPS when running on an HTTPS origin).
 * 2. Primary origin candidates (`{origin}/favicon.ico`, `{origin}/apple-touch-icon.png`) using the
 *    first non-proxy public domain from `siteUrl`, `itemUrl`, then `url` that yields a valid origin
 *    (falling back to a proxy origin only when no non-proxy source exists).
 * 3. DuckDuckGo fallback `https://icons.duckduckgo.com/ip3/{cleanHost}.ico` for distinct non-proxy
 *    public hosts (or the proxy host only if no non-proxy host exists).
 *
 * Enforces `isPublicFaviconHost` and `safePublicHttpHref` so private, loopback, tailnet, and raw
 * IP origins never generate external favicon requests.
 */
export function resolveFaviconCandidates(input: FaviconCandidateInput): string[] {
  const preferHttps = input.preferHttps ?? isHttpsOriginEnvironment();
  const out: string[] = [];
  const seen = new Set<string>();
  const pushUnique = (candidate: string | null): void => {
    if (!candidate || seen.has(candidate)) return;
    seen.add(candidate);
    out.push(candidate);
  };

  // 1. Validated stored icon URL.
  const trimmedImageUrl = input.imageUrl?.trim() ?? '';
  const safeImageHref =
    trimmedImageUrl && isPublicFaviconHost(trimmedImageUrl)
      ? safePublicHttpHref(trimmedImageUrl, { restrictPorts: true })
      : null;
  if (safeImageHref) {
    try {
      const imgUrl = new URL(safeImageHref);
      if (imgUrl.hostname.endsWith('.')) {
        imgUrl.hostname = imgUrl.hostname.slice(0, -1);
      }
      if (!isFaviconNoiseUrl(imgUrl)) {
        if (preferHttps && imgUrl.protocol === 'http:') {
          if (!imgUrl.port || imgUrl.port === '80') {
            const upgraded = new URL(imgUrl.href);
            upgraded.protocol = 'https:';
            upgraded.port = '';
            pushUnique(upgraded.href);
          }
        } else {
          pushUnique(imgUrl.href);
        }
      }
    } catch {
      // Ignore malformed URL
    }
  }

  // 2. Public non-IP sources in priority order: siteUrl, itemUrl, url (filtering empty/whitespace).
  interface ParsedFaviconSource {
    url: URL;
    rawHost: string;
    cleanHost: string;
    isProxy: boolean;
  }

  const sources: ParsedFaviconSource[] = [];
  for (const raw of [input.siteUrl, input.itemUrl, input.url]) {
    const trimmed = raw?.trim() ?? '';
    if (!trimmed) continue;
    const cleanHost = isPublicFaviconHost(trimmed);
    if (!cleanHost) continue;
    const safeHref = safePublicHttpHref(trimmed, { restrictPorts: true });
    if (!safeHref) continue;
    try {
      const parsed = new URL(safeHref);
      const rawHost = parsed.hostname.toLowerCase().replace(/\.$/, '');
      if (!rawHost) continue;
      sources.push({
        url: parsed,
        rawHost,
        cleanHost,
        isProxy: isFeedProxyHost(rawHost),
      });
    } catch {
      // Ignore malformed URL
    }
  }

  // Try subsequent non-proxy sources if the first cannot build a valid origin (e.g. http://host:8080/ under preferHttps).
  const nonProxy = sources.filter((s) => !s.isProxy);
  const originSearchOrder = nonProxy.length > 0 ? nonProxy : sources;
  for (const candidate of originSearchOrder) {
    const origin = buildFaviconOrigin(candidate.url, preferHttps);
    if (origin) {
      pushUnique(`${origin}/favicon.ico`);
      pushUnique(`${origin}/apple-touch-icon.png`);
      break;
    }
  }

  // 3. DuckDuckGo fallback for distinct non-proxy hosts (or proxy host only if none exist).
  if (nonProxy.length > 0) {
    for (const src of nonProxy) {
      pushUnique(`https://icons.duckduckgo.com/ip3/${encodeURIComponent(src.cleanHost)}.ico`);
    }
  } else if (sources[0]) {
    pushUnique(`https://icons.duckduckgo.com/ip3/${encodeURIComponent(sources[0].cleanHost)}.ico`);
  }

  return out;
}

export function safeDecodeSegment(raw: string): string {
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}

export const KNOWN_LIST_SLUG_LABELS: Readonly<Record<string, string>> = {
  movies: 'Movies',
  tv: 'TV',
  books: 'Books',
  albums: 'Albums',
  artists: 'Artists',
  games: 'Games',
  podcasts: 'Podcasts',
  papers: 'Papers',
  articles: 'Articles',
  videos: 'Videos',
  starred: 'Starred',
};

export type ReturnToMatch =
  | { kind: 'home' }
  | { kind: 'boards' }
  | { kind: 'queue' }
  | { kind: 'diary' }
  | { kind: 'search' }
  | { kind: 'starred' }
  | { kind: 'lists' }
  | { kind: 'list_detail'; slug: string }
  | { kind: 'entry_detail'; entryId: string }
  | { kind: 'other' };

export function classifyReturnTo(rawReturnTo: string | null | undefined): ReturnToMatch {
  const pathOnly = (rawReturnTo ?? '').split(/[?#]/, 1)[0] ?? '';
  if (!pathOnly) return { kind: 'other' };
  const clean = pathOnly.length > 1 ? pathOnly.replace(/\/+$/, '') : pathOnly;
  if (clean === '/' || clean === '/inbox') return { kind: 'home' };
  if (clean === '/boards' || clean.startsWith('/boards/')) return { kind: 'boards' };
  if (clean === '/queue' || clean.startsWith('/queue/')) return { kind: 'queue' };
  if (clean === '/diary' || clean.startsWith('/diary/')) return { kind: 'diary' };
  if (clean === '/search' || clean.startsWith('/search/')) return { kind: 'search' };
  if (clean === '/lists/starred' || clean === '/starred') return { kind: 'starred' };
  if (clean === '/lists') return { kind: 'lists' };
  if (clean.startsWith('/lists/')) {
    const slug = safeDecodeSegment(clean.slice('/lists/'.length).split('/', 1)[0] ?? '');
    return slug ? { kind: 'list_detail', slug } : { kind: 'lists' };
  }
  if (clean.startsWith('/entries/')) {
    const entryId = safeDecodeSegment(clean.slice('/entries/'.length).split('/', 1)[0] ?? '');
    return entryId ? { kind: 'entry_detail', entryId } : { kind: 'other' };
  }
  return { kind: 'other' };
}

export function returnToReaderBackLabel(returnTo: string): string {
  switch (classifyReturnTo(returnTo).kind) {
    case 'boards':
      return 'Back to Boards';
    case 'queue':
      return 'Back to Queue';
    case 'diary':
      return 'Back to Diary';
    case 'search':
      return 'Back to Search';
    case 'starred':
      return 'Back to Starred';
    case 'lists':
    case 'list_detail':
      return 'Back to List';
    default:
      return 'Back to Home';
  }
}

export function returnToEntryBackLabel(
  returnTo: string,
  resolveEntryTitle?: (entryId: string) => string | undefined,
): string {
  const match = classifyReturnTo(returnTo);
  switch (match.kind) {
    case 'home':
      return 'Home';
    case 'queue':
      return 'Queue';
    case 'diary':
      return 'Diary';
    case 'search':
      return 'Search';
    case 'starred':
      return 'Starred';
    case 'lists':
      return 'All Lists';
    case 'list_detail':
      return KNOWN_LIST_SLUG_LABELS[match.slug.trim().toLowerCase()] ?? 'List';
    case 'boards':
      return 'Boards';
    case 'entry_detail':
      return resolveEntryTitle?.(match.entryId) ?? 'Back';
    default:
      return 'Back';
  }
}

export function safeLocalReturnTo(candidate: string | null | undefined, fallback = '/'): string {
  if (!candidate) return fallback;
  const trimmed = candidate.trim();
  if (
    trimmed.startsWith('/') &&
    !trimmed.startsWith('//') &&
    !trimmed.includes('\\') &&
    !/[\x00-\x1f\x7f]/.test(trimmed)
  ) {
    const path = trimmed.split(/[?#]/, 1)[0] ?? '/';
    if (
      path === '/login' ||
      path === '/login/tailscale' ||
      path === '/logout' ||
      path === '/api' ||
      path.startsWith('/api/') ||
      path === '/web' ||
      path.startsWith('/web/')
    ) {
      return fallback;
    }
    return trimmed;
  }
  return fallback;
}
