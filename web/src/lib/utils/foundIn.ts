import type { FoundInSource, ItemLookupResponse, ReaderFoundInLink } from '../api/types';
import { safeLocalReturnTo } from '../returnTo';
import { isNonPublicHost, safeHttpHref } from './urlSecurity';
import { extractYouTubeVideoId, isYouTubeVideoUrl } from './video';

const MAX_RETURN_TO_LENGTH = 512;

const TRACKING_QUERY_PARAMS = new Set([
  'fbclid',
  'gclid',
  'igshid',
  'mc_cid',
  'mc_eid',
  'ref',
  'si',
]);

const ARXIV_HOSTS = new Set(['arxiv.org', 'www.arxiv.org', 'export.arxiv.org']);
const ARXIV_PATH_RE =
  /^\/(?:abs|pdf|html)\/((?:\d{4}\.\d{4,5}|[a-z-]+(?:\.[A-Z]{2})?\/\d{7}))(?:v\d+)?(?:\.pdf)?\/?$/i;

export type ResolvedFoundInItem =
  | {
      key: string;
      kind: 'internal';
      title: string;
      href: string;
      targetEntryId: string;
      sourceName: string | null;
    }
  | {
      key: string;
      kind: 'external';
      title: string;
      href: string;
      targetEntryId: null;
      sourceName: string | null;
    }
  | {
      key: string;
      kind: 'plain';
      title: string;
      href: null;
      targetEntryId: null;
      sourceName: string | null;
    };

export interface PageLocationLike {
  origin: string;
  pathname: string;
  search: string;
}

export interface AnchorLike {
  getAttribute(name: string): string | null;
  href?: string;
  parentElement?: { matches?: (selector: string) => boolean } | null;
}

/**
 * Builds an internal `/reader/{entryId}` href with a safe, bounded `return_to` query parameter
 * so clicking back returns cleanly to the caller's route.
 */
export function buildReaderHref(entryId: string, returnTo?: string | null): string {
  const base = `/reader/${encodeURIComponent(entryId)}`;
  if (!returnTo) return base;
  const safe = safeLocalReturnTo(returnTo, '');
  if (!safe) return base;
  const bounded = safe.length > MAX_RETURN_TO_LENGTH ? (safe.split(/[?#]/, 1)[0] ?? '/') : safe;
  return bounded ? `${base}?return_to=${encodeURIComponent(bounded)}` : base;
}

/**
 * Resolves `ReaderFoundInLink` items for display:
 * - internal `/reader/{target_entry_id}?return_to=...` when a live target entry exists,
 * - safe external HTTP(S) `url` fallback when unlinked/deleted,
 * - plain text fallback when neither a live entry nor a safe URL is available.
 */
export function resolveFoundInLinks(
  links: readonly ReaderFoundInLink[] | null | undefined,
  returnTo?: string | null,
): ResolvedFoundInItem[] {
  if (!links?.length) return [];
  const seen = new Set<string>();
  const out: ResolvedFoundInItem[] = [];

  for (const link of links) {
    const title = link.title?.trim() ?? '';
    if (!title) continue;
    const targetEntryId = link.target_entry_id?.trim() || null;
    const sourceName = link.source_name?.trim() || null;

    if (targetEntryId) {
      const key = `entry:${targetEntryId}`;
      if (seen.has(key)) continue;
      seen.add(key);
      out.push({
        key,
        kind: 'internal',
        title,
        href: buildReaderHref(targetEntryId, returnTo),
        targetEntryId,
        sourceName,
      });
      continue;
    }

    const externalHref = safeHttpHref(link.url);
    if (externalHref) {
      const key = `url:${externalHref}`;
      if (seen.has(key)) continue;
      seen.add(key);
      out.push({
        key,
        kind: 'external',
        title,
        href: externalHref,
        targetEntryId: null,
        sourceName,
      });
      continue;
    }

    const key = `plain:${title.toLowerCase()}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push({
      key,
      kind: 'plain',
      title,
      href: null,
      targetEntryId: null,
      sourceName,
    });
  }

  return out;
}

/**
 * Formats a concise tooltip describing one or more provenance sources.
 */
export function formatFoundInTooltip(links: readonly ResolvedFoundInItem[]): string {
  if (links.length === 0) return '';
  if (links.length === 1) {
    const first = links[0]!;
    return first.sourceName
      ? `Found in ${first.title} (${first.sourceName})`
      : `Found in ${first.title}`;
  }
  const labels = links.map((l) => (l.sourceName ? `${l.title} (${l.sourceName})` : l.title));
  return `Found in: ${labels.join(' · ')}`;
}

/**
 * Validates and normalizes a `FoundInSource` origin before sending to the API.
 * Requires a non-empty `title` and at least one of `entry_id` or a public HTTP(S) `url`.
 */
export function sanitizeFoundInOrigin(
  origin: FoundInSource | null | undefined,
): FoundInSource | null {
  if (!origin) return null;
  const title = origin.title?.trim() ?? '';
  if (!title) return null;
  const entryId = origin.entry_id?.trim() || null;
  let safeUrl = safeHttpHref(origin.url);
  if (safeUrl) {
    try {
      const parsed = new URL(safeUrl);
      if (isNonPublicHost(parsed.hostname)) {
        safeUrl = null;
      }
    } catch {
      safeUrl = null;
    }
  }
  if (!entryId && !safeUrl) return null;
  const sourceName = origin.source_name?.trim() || null;
  return {
    entry_id: entryId,
    title,
    url: safeUrl,
    source_name: sourceName,
    saved_at: origin.saved_at?.trim() || null,
  };
}

/**
 * Computes a lightweight canonical comparison key for client-side self-link detection,
 * lookup caching, and `found_in` provenance deduplication.
 */
export function normalizeComparableUrl(rawUrl: string | null | undefined): string | null {
  const safe = safeHttpHref(rawUrl);
  if (!safe) return null;
  const ytId = extractYouTubeVideoId(safe);
  if (ytId) {
    return `yt:${ytId}`;
  }
  try {
    const parsed = new URL(safe);
    const host = parsed.hostname
      .toLowerCase()
      .replace(/^www\./, '')
      .replace(/\.+$/, '');
    if (ARXIV_HOSTS.has(parsed.hostname.toLowerCase().replace(/\.+$/, ''))) {
      const m = ARXIV_PATH_RE.exec(parsed.pathname);
      if (m?.[1]) {
        return `arxiv:${m[1].toLowerCase()}`;
      }
    }
    const isDefaultPort =
      !parsed.port ||
      (parsed.protocol === 'http:' && parsed.port === '80') ||
      (parsed.protocol === 'https:' && parsed.port === '443');
    const port = isDefaultPort ? '' : `:${parsed.port}`;
    const pathname = parsed.pathname.replace(/\/+$/, '') || '/';
    const kept: Array<[string, string]> = [];
    for (const [k, v] of parsed.searchParams.entries()) {
      const lowerKey = k.toLowerCase();
      if (lowerKey.startsWith('utm_') || TRACKING_QUERY_PARAMS.has(lowerKey)) continue;
      kept.push([k, v]);
    }
    kept.sort(([ak, av], [bk, bv]) => ak.localeCompare(bk) || av.localeCompare(bv));
    const search = kept.length > 0 ? `?${new URLSearchParams(kept).toString()}` : '';
    return `${host}${port}${pathname}${search}`;
  } catch {
    return null;
  }
}

export function isSelfReferenceUrl(
  href: string | null | undefined,
  origin: FoundInSource | null | undefined,
  extraSelfUrls?: readonly (string | null | undefined)[],
): boolean {
  const targetKey = normalizeComparableUrl(href);
  if (!targetKey) return false;
  const candidates: Array<string | null | undefined> = [origin?.url, ...(extraSelfUrls ?? [])];
  for (const candidate of candidates) {
    const key = normalizeComparableUrl(candidate);
    if (key && key === targetKey) return true;
  }
  return false;
}

export function isSelfReferenceLookup(
  lookup: ItemLookupResponse | null | undefined,
  href: string | null | undefined,
  origin: FoundInSource | null | undefined,
  extraSelfEntryIds?: readonly string[],
  extraSelfUrls?: readonly (string | null | undefined)[],
): boolean {
  if (isSelfReferenceUrl(href, origin, extraSelfUrls)) return true;
  if (lookup?.canonical_url && isSelfReferenceUrl(lookup.canonical_url, origin, extraSelfUrls)) {
    return true;
  }
  const matchedId = lookup?.entry_id?.trim() || null;
  if (!matchedId) return false;
  if (origin?.entry_id && origin.entry_id.trim() === matchedId) return true;
  if (extraSelfEntryIds?.some((id) => id.trim() === matchedId)) return true;
  return false;
}

export function hasOriginInFoundIn(
  foundIn: readonly FoundInSource[] | null | undefined,
  origin: FoundInSource | null | undefined,
): boolean {
  if (!foundIn?.length || !origin) return false;
  const originId = origin.entry_id?.trim() || null;
  const originUrlKey = normalizeComparableUrl(origin.url);

  for (const src of foundIn) {
    const srcId = src.entry_id?.trim() || null;
    if (originId && srcId) {
      if (srcId === originId) return true;
      continue;
    }
    if (originUrlKey) {
      const srcUrlKey = normalizeComparableUrl(src.url);
      if (srcUrlKey && srcUrlKey === originUrlKey) return true;
    }
  }
  return false;
}

export function isQueueableVideoHref(
  href: string | null | undefined,
  lookup?: ItemLookupResponse | null,
): boolean {
  if (lookup?.entry_kind === 'channel') return false;
  if (lookup?.entry_kind === 'video' || lookup?.content_type === 'video') return true;
  return isYouTubeVideoUrl(href);
}

/**
 * Returns true when an anchor is a video-embed poster (`figure.video-embed > a`) managed by
 * `attachProseVideoEmbedHandlers`.
 */
export function isVideoEmbedPosterAnchor(anchor: AnchorLike | null | undefined): boolean {
  if (!anchor?.parentElement || typeof anchor.parentElement.matches !== 'function') {
    return false;
  }
  return anchor.parentElement.matches('figure.video-embed');
}

/**
 * Extracts a safe external HTTP(S) URL from a reader prose anchor, returning `null` for
 * same-page `#anchor` fragments and non-HTTP(S) schemes (`mailto:`, `javascript:`, `tel:`, etc.).
 */
export function extractProseAnchorHref(
  anchor: AnchorLike | null | undefined,
  pageLocation: PageLocationLike | null = typeof window !== 'undefined' ? window.location : null,
): string | null {
  if (!anchor) return null;
  const rawHref = anchor.getAttribute('href')?.trim() ?? '';
  if (!rawHref || rawHref.startsWith('#')) return null;

  let candidate: string | null;
  if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(rawHref)) {
    candidate = safeHttpHref(rawHref);
  } else if (rawHref.startsWith('//')) {
    candidate = safeHttpHref(`https:${rawHref}`);
  } else {
    candidate = safeHttpHref(anchor.href);
  }
  if (!candidate) return null;

  if (pageLocation) {
    try {
      const parsed = new URL(candidate);
      if (
        parsed.origin === pageLocation.origin &&
        parsed.pathname === pageLocation.pathname &&
        parsed.search === pageLocation.search &&
        parsed.hash
      ) {
        return null;
      }
    } catch {
      return null;
    }
  }

  return candidate;
}
