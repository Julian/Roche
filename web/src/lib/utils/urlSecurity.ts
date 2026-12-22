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

/**
 * Defense-in-depth HTTP(S) href validator for browser links/media: blocks non-HTTP(S) schemes
 * (`javascript:`, `data:`, `vbscript:`, etc.), ASCII control chars, embedded credentials, and
 * synthetic `roche.local` placeholders. Full SSRF CIDR/host validation is enforced server-side.
 */
export function safeHttpHref(raw: string | null | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed || /[\x00-\x1f\x7f]/.test(trimmed)) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    if (u.username || u.password) return null;
    const host = u.hostname.toLowerCase().replace(/\.$/, '');
    if (!host || host === 'roche.local' || host.endsWith('.roche.local')) return null;
    return u.href;
  } catch {
    return null;
  }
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
  /(?:^|\/)favicon(?:[._-][^/]*)?\.(?:png|jpe?g|webp|gif|bmp|avif|ico|svgz?)$/i;

/**
 * Returns true when a URL points to a small favicon/vector icon asset (`.ico`, `.svg`, `.svgz`,
 * favicon proxy services such as DuckDuckGo/Google favicons, or `/favicon*.png` icon files).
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
    host = parsed.hostname.toLowerCase().replace(/\.$/, '');
    pathPart = parsed.pathname;
  } catch {
    pathPart = trimmed.split('#', 1)[0]?.split('?', 1)[0] ?? '';
  }
  const lowerPath = pathPart.toLowerCase();
  if (lowerPath.endsWith('.ico')) return true;
  if (host === 'icons.duckduckgo.com') return true;
  if (
    (host === 'google.com' || host === 'www.google.com') &&
    lowerPath.startsWith('/s2/favicons')
  ) {
    return true;
  }
  if (host.endsWith('.gstatic.com') && lowerPath.startsWith('/faviconv2')) {
    return true;
  }
  return FAVICON_FILENAME_RE.test(pathPart);
}
