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
