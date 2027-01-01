export function extractDisplayHost(rawUrl: string | null | undefined): string | null {
  if (!rawUrl) return null;
  try {
    const u = new URL(rawUrl);
    return u.hostname.replace(/^www\./i, '') || null;
  } catch {
    return null;
  }
}

// Mirrors `core/src/media_urls.rs::is_valid_youtube_handle` (leading alphanumeric required).
const YOUTUBE_HANDLE_RE = /^@[\p{L}\p{N}][\p{L}\p{N}._-]{0,63}$/u;
const YOUTUBE_CHANNEL_ID_RE = /^UC[A-Za-z0-9_-]{22}$/;

export function isYouTubeHandle(raw: string | null | undefined): boolean {
  if (!raw) return false;
  return YOUTUBE_HANDLE_RE.test(raw.trim());
}

export function isYouTubeChannelId(raw: string | null | undefined): boolean {
  if (!raw) return false;
  return YOUTUBE_CHANNEL_ID_RE.test(raw.trim());
}

const SCHEME_WITH_AUTHORITY_RE = /^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//;
// Preserves scheme-without-`//` URLs (e.g. `feed:https://...`, `pcast:http://...`,
// `feed:javascript:...`, `mailto:...`, `about:blank`, `blob:https://...`) while still
// letting `host:port` inputs like `localhost:3000` or `example.com:8080/feed.xml` get `https://`.
const NON_PORT_SCHEME_RE = /^[a-zA-Z][a-zA-Z0-9+-]*:(?![0-9]+(?:[/?#]|$))/;
// Dangerous non-HTTP schemes without `//` that must be preserved verbatim even when followed
// by digits (e.g. `javascript:8080/x`) so downstream validators reject them explicitly.
const DANGEROUS_NON_HTTP_SCHEME_RE = /^(?:javascript|data|vbscript|file):/i;

export function normalizeUrlInput(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) return '';
  if (
    SCHEME_WITH_AUTHORITY_RE.test(trimmed) ||
    NON_PORT_SCHEME_RE.test(trimmed) ||
    DANGEROUS_NON_HTTP_SCHEME_RE.test(trimmed)
  ) {
    return trimmed;
  }
  // Preserve bare YouTube @handles and UC... channel IDs for server-side channel discovery.
  if (isYouTubeHandle(trimmed) || isYouTubeChannelId(trimmed)) {
    return trimmed;
  }
  return `https://${trimmed}`;
}

// oxlint-disable-next-line no-control-regex -- intentionally rejects ASCII control characters
const ASCII_CONTROL_RE = /[\x00-\x1f\x7f]/;

/**
 * Defense-in-depth HTTP(S) href validator for browser links/media: blocks non-HTTP(S) schemes
 * (`javascript:`, `data:`, `vbscript:`, etc.), ASCII control chars, embedded credentials, and
 * synthetic `roche.local` placeholders. Full SSRF CIDR/host validation is enforced server-side.
 */
export function safeHttpHref(raw: string | null | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed || ASCII_CONTROL_RE.test(trimmed)) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    if (u.username || u.password) return null;
    const host = u.hostname.toLowerCase().replace(/\.+$/, '');
    if (!host || host === 'roche.local' || host.endsWith('.roche.local')) return null;
    return u.href;
  } catch {
    return null;
  }
}

const LOCAL_MEDIA_PATH_RE = /^\/api\/v1\/media\/([A-Za-z0-9._~%-]+)$/;

/**
 * Validates same-origin Roche media asset paths emitted by `endpoints.media.url(...)`
 * (`/api/v1/media/<encoded-id>`), rejecting traversal segments, control chars, or extra slashes.
 */
export function safeLocalMediaPath(raw: string | null | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed || ASCII_CONTROL_RE.test(trimmed)) return null;
  const match = LOCAL_MEDIA_PATH_RE.exec(trimmed);
  if (!match) return null;
  const encodedId = match[1]!;
  let decoded: string;
  try {
    decoded = decodeURIComponent(encodedId);
  } catch {
    return null;
  }
  if (
    !decoded ||
    decoded === '.' ||
    decoded === '..' ||
    ASCII_CONTROL_RE.test(decoded) ||
    decoded.includes('/') ||
    decoded.includes('\\')
  ) {
    return null;
  }
  return trimmed;
}

/**
 * Validates image `src` values: permits either same-origin `/api/v1/media/<id>` assets or
 * defense-in-depth validated external `http(s)://` URLs.
 */
export function safeImageSrc(raw: string | null | undefined): string | null {
  return safeLocalMediaPath(raw) ?? safeHttpHref(raw);
}

/**
 * Returns `true` when `rawUrl`'s path ends with `.svg` or `.svgz` (ASCII case-insensitive),
 * ignoring any query string or fragment.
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

const FAVICON_FILENAME_RE =
  /(?:^|\/)(?:(?:favicon|apple-touch-icon|safari-pinned-tab)(?:[._-][^/]*)?|mstile-[^/]+)\.(?:png|jpe?g|webp|gif|bmp|avif|ico|svgz?)$/i;

// Mirrors `core/src/media_urls.rs::EMOJI_IMAGE_URL_MARKERS` and `TRACKING_IMAGE_URL_MARKERS`.
const EMOJI_IMAGE_URL_MARKERS: ReadonlyArray<string> = [
  '/images/core/emoji/',
  '/wp-includes/images/smilies/',
  '/wpcom-smileys/',
  'twemoji.maxcdn.com/',
  '/twemoji/',
];

const TRACKING_IMAGE_URL_MARKERS: ReadonlyArray<string> = [
  'feeds.feedburner.com/~',
  '/spacer.gif',
  '/blank.gif',
  '/1x1.gif',
  '/pixel.gif',
  '/1x1.',
  '/pixel.',
];

const ARTWORK_REJECTED_PATH_MARKERS: ReadonlyArray<string> = [
  'favicon',
  'apple-touch-icon',
  'safari-pinned-tab',
  'mstile-',
];

function isPrivateOrLocalIpV4(host: string): boolean {
  const parts = host.split('.');
  if (parts.length !== 4) return false;
  const nums: number[] = [];
  for (const part of parts) {
    if (!/^\d{1,3}$/.test(part)) return false;
    const n = Number.parseInt(part, 10);
    if (n < 0 || n > 255) return false;
    nums.push(n);
  }
  const [a, b] = nums as [number, number, number, number];
  if (a === 0 || a === 10 || a === 127) return true;
  if (a === 169 && b === 254) return true;
  if (a === 172 && b >= 16 && b <= 31) return true;
  if (a === 192 && b === 168) return true;
  if (a === 100 && b >= 64 && b <= 127) return true;
  return false;
}

/**
 * Returns `true` when `rawHost` is empty, synthetic (`roche.local`), loopback, link-local,
 * RFC1918/CGNAT private IP, IPv6 non-public literal, or single-label hostname.
 */
export function isNonPublicHost(rawHost: string): boolean {
  const host = rawHost.trim().toLowerCase().replace(/\.+$/, '');
  if (!host) return true;
  if (
    host === 'roche.local' ||
    host.endsWith('.roche.local') ||
    host === 'localhost' ||
    host.endsWith('.localhost') ||
    host.endsWith('.local') ||
    host.endsWith('.internal')
  ) {
    return true;
  }
  // Bracketed IPv6 literal from `URL.hostname` (e.g. `[::1]`, `[fe80::1]`, `[fd00::1]`)
  if (host.startsWith('[') && host.endsWith(']')) {
    const inner = host.slice(1, -1);
    if (
      inner === '::1' ||
      inner === '::' ||
      inner.startsWith('fe8') ||
      inner.startsWith('fe9') ||
      inner.startsWith('fea') ||
      inner.startsWith('feb') ||
      inner.startsWith('fc') ||
      inner.startsWith('fd') ||
      inner.startsWith('::ffff:')
    ) {
      return true;
    }
    return false;
  }
  if (isPrivateOrLocalIpV4(host)) return true;
  return !host.includes('.');
}

function isFaviconProxyHost(lowerHost: string, lowerPath: string): boolean {
  if (lowerHost === 'icons.duckduckgo.com') return true;
  if (
    (lowerHost === 'google.com' || lowerHost === 'www.google.com') &&
    lowerPath.startsWith('/s2/favicons')
  ) {
    return true;
  }
  return lowerHost.endsWith('.gstatic.com') && lowerPath.startsWith('/faviconv2');
}

function safeDecodePath(rawPath: string): string {
  try {
    return decodeURIComponent(rawPath);
  } catch {
    return rawPath;
  }
}

/**
 * Mirrors `core/src/media_urls.rs::is_non_thumbnail_url`: returns `true` for `.svg`/`.svgz`/`.ico`
 * assets, WordPress/Twemoji inline emojis, and 1x1/spacer/pixel tracking beacons.
 */
export function isNonThumbnailUrl(rawUrl: string | null | undefined): boolean {
  if (!rawUrl) return false;
  const trimmed = rawUrl.trim();
  if (!trimmed) return false;
  let host = '';
  let pathPart: string;
  try {
    const parsed = new URL(trimmed);
    host = parsed.hostname.toLowerCase().replace(/\.+$/, '');
    pathPart = parsed.pathname;
  } catch {
    pathPart = trimmed.split('#', 1)[0]?.split('?', 1)[0] ?? '';
  }
  const lowerPath = safeDecodePath(pathPart).toLowerCase();
  if (lowerPath.endsWith('.svg') || lowerPath.endsWith('.svgz') || lowerPath.endsWith('.ico')) {
    return true;
  }
  const fullLower = trimmed.toLowerCase();
  if (EMOJI_IMAGE_URL_MARKERS.some((m) => fullLower.includes(m))) return true;
  if (TRACKING_IMAGE_URL_MARKERS.some((m) => fullLower.includes(m))) return true;
  if (host.startsWith('pixel.')) return true;
  return false;
}

/**
 * Returns true when a URL points to a small favicon/vector icon asset (`.ico`, `.svg`, `.svgz`,
 * favicon proxy services such as DuckDuckGo/Google favicons, or `/favicon*`, `/apple-touch-icon*`,
 * `/safari-pinned-tab*`, `/mstile-*` icon files).
 */
export function isIconAssetUrl(rawUrl: string | null | undefined): boolean {
  if (!rawUrl) return false;
  if (isSvgFaviconUrl(rawUrl)) return true;
  const trimmed = rawUrl.trim();
  if (!trimmed) return false;
  let host = '';
  let pathPart: string;
  try {
    const parsed = new URL(trimmed);
    host = parsed.hostname.toLowerCase().replace(/\.+$/, '');
    pathPart = parsed.pathname;
  } catch {
    pathPart = trimmed.split('#', 1)[0]?.split('?', 1)[0] ?? '';
  }
  const decodedPath = safeDecodePath(pathPart);
  const lowerPath = decodedPath.toLowerCase();
  if (lowerPath.endsWith('.ico')) return true;
  if (isFaviconProxyHost(host, lowerPath)) return true;
  return FAVICON_FILENAME_RE.test(decodedPath);
}

/**
 * Cross-stack usable cover-artwork URL validator mirroring Rust `is_usable_media_art_url` and
 * Android `ViewMode.kt`: requires `https://`, non-credentialed public host (blocking `roche.local`,
 * loopback, private IPs), and rejects favicons, touch/pinned/ms-tile icons, favicon proxy services,
 * `.svg`/`.ico`, inline emojis, and tracking pixels.
 */
export function safeUsableArtworkUrl(rawUrl: string | null | undefined): string | null {
  const localMedia = safeLocalMediaPath(rawUrl);
  if (localMedia) return localMedia;
  if (!rawUrl) return null;
  const trimmed = rawUrl.trim();
  if (!trimmed || ASCII_CONTROL_RE.test(trimmed)) return null;
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'https:') return null;
  if (parsed.username || parsed.password) return null;
  const lowerHost = parsed.hostname.toLowerCase().replace(/\.+$/, '');
  if (isNonPublicHost(lowerHost)) return null;
  if (isNonThumbnailUrl(parsed.href)) return null;
  const lowerPath = safeDecodePath(parsed.pathname).toLowerCase();
  if (isFaviconProxyHost(lowerHost, lowerPath)) return null;
  if (ARTWORK_REJECTED_PATH_MARKERS.some((marker) => lowerPath.includes(marker))) {
    return null;
  }
  return parsed.href;
}

export function isUsableArtworkUrl(rawUrl: string | null | undefined): boolean {
  return safeUsableArtworkUrl(rawUrl) !== null;
}
