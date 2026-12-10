import type {
  CollectionSummary,
  ConsumptionStatus,
  ContentType,
  EntryKind,
  FeedType,
} from '../api/types';

/** Returns the display label for a feed (trimmed title, falling back to URL). */
export function feedLabel(feed: { title?: string | null; url: string }): string {
  return feed.title?.trim() || feed.url;
}

export function formatDuration(totalSeconds: number | null | undefined): string | null {
  if (totalSeconds === null || totalSeconds === undefined || !Number.isFinite(totalSeconds) || totalSeconds <= 0) {
    return null;
  }
  const s = Math.floor(totalSeconds);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (h > 0) {
    return `${h}h ${m}m`;
  }
  return `${Math.max(1, m)}m`;
}

export function formatClockDuration(totalSeconds: number | null | undefined): string | null {
  if (totalSeconds === null || totalSeconds === undefined || !Number.isFinite(totalSeconds) || totalSeconds <= 0) {
    return null;
  }
  const s = Math.floor(totalSeconds);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  if (h > 0) {
    return `${h}:${String(m).padStart(2, '0')}:${String(sec).padStart(2, '0')}`;
  }
  return `${m}:${String(sec).padStart(2, '0')}`;
}

export function formatTrackDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms <= 0) return '';
  const totalSecs = Math.round(ms / 1000);
  const m = Math.floor(totalSecs / 60);
  const s = totalSecs % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

export function formatAlbumTotalDuration(totalMs: number): string | null {
  if (!Number.isFinite(totalMs) || totalMs <= 0) return null;
  const totalMin = Math.round(totalMs / 60_000);
  if (totalMin >= 60) {
    const h = Math.floor(totalMin / 60);
    const m = totalMin % 60;
    return `${h}h ${m}m`;
  }
  return `${Math.max(1, totalMin)} min`;
}

const DATE_ONLY_RE = /^(\d{4})-(\d{2})-(\d{2})$/;

/**
 * Parses an ISO date or timestamp for local-timezone display.
 * Date-only strings (`YYYY-MM-DD`) are interpreted as local midnight so calendar dates
 * never shift backward by a day in negative UTC offsets.
 */
export function parseDisplayDate(iso: string | null | undefined): Date | null {
  if (!iso) return null;
  const trimmed = iso.trim();
  if (!trimmed) return null;
  const dateOnly = trimmed.match(DATE_ONLY_RE);
  if (dateOnly) {
    const year = Number(dateOnly[1]);
    const month = Number(dateOnly[2]);
    const day = Number(dateOnly[3]);
    const local = new Date(year, month - 1, day);
    if (
      local.getFullYear() !== year ||
      local.getMonth() !== month - 1 ||
      local.getDate() !== day
    ) {
      return null;
    }
    return local;
  }
  const d = new Date(trimmed);
  return Number.isNaN(d.getTime()) ? null : d;
}

export function formatShortDate(iso: string | null | undefined): string {
  const d = parseDisplayDate(iso);
  if (!d) return '';
  return d.toLocaleDateString('en-US', {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
  });
}

export function formatMonthDay(iso: string | null | undefined): string {
  const d = parseDisplayDate(iso);
  if (!d) return '';
  return d.toLocaleDateString('en-US', {
    month: 'short',
    day: 'numeric',
  });
}

export function formatMonthYear(iso: string): string {
  const d = parseDisplayDate(iso);
  if (!d) return 'Undated';
  return d.toLocaleDateString('en-US', {
    month: 'long',
    year: 'numeric',
  });
}

export function formatIsoDateInput(iso: string | null | undefined): string {
  const d = parseDisplayDate(iso);
  if (!d) return '';
  const y = String(d.getFullYear()).padStart(4, '0');
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
}

export function formatDayGroupHeading(iso: string | null | undefined, now = new Date()): string {
  const d = parseDisplayDate(iso);
  if (!d) return 'Earlier';
  const todayLocal = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate());
  const itemLocal = Date.UTC(d.getFullYear(), d.getMonth(), d.getDate());
  const diffDays = Math.round((todayLocal - itemLocal) / 86_400_000);
  const full = d.toLocaleDateString('en-US', {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
  });
  if (diffDays === 0) {
    const short = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
    return `Today · ${short}`;
  }
  if (diffDays === 1) {
    const short = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
    return `Yesterday · ${short}`;
  }
  if (diffDays > 1 && diffDays < 7) {
    const wd = d.toLocaleDateString('en-US', { weekday: 'long' });
    const short = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
    return `${wd} · ${short}`;
  }
  return full;
}

export function formatRelativeAge(iso: string | null | undefined, now = Date.now()): string {
  const d = parseDisplayDate(iso);
  if (!d) return '';
  const ts = d.getTime();
  const diffSec = Math.max(0, Math.floor((now - ts) / 1000));
  if (diffSec < 60) return 'just now';
  const mins = Math.floor(diffSec / 60);
  if (mins < 60) return `${mins}m ago`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return `${hrs}h ago`;
  const days = Math.floor(hrs / 24);
  if (days < 30) return `${days}d ago`;
  return formatShortDate(iso);
}

export function formatCommentsLabel(count: number | null | undefined): string {
  if (count === null || count === undefined || count < 0) return 'discuss';
  if (count === 1) return '1 comment';
  return `${count} comments`;
}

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

export function isDynamicCollection(
  col: Pick<CollectionSummary, 'id' | 'rule_json'>,
  dynamicIds?: ReadonlySet<string> | readonly string[],
): boolean {
  if (dynamicIds) {
    return Array.isArray(dynamicIds) ? dynamicIds.includes(col.id) : (dynamicIds as ReadonlySet<string>).has(col.id);
  }
  return Boolean(col.rule_json?.trim());
}

export function isPublicFaviconHost(rawUrl: string | null | undefined): string | null {
  if (!rawUrl) return null;
  try {
    const u = new URL(rawUrl);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    const host = u.hostname.toLowerCase().replace(/\.$/, '');
    if (!host || !host.includes('.')) return null;
    if (/^\d{1,3}(\.\d{1,3}){3}$/.test(host) || host.includes(':')) return null;
    if (
      host === 'localhost' ||
      host.endsWith('.local') ||
      host.endsWith('.localhost') ||
      host.endsWith('.internal') ||
      host.endsWith('.ts.net') ||
      host.endsWith('.lan') ||
      host.endsWith('.home') ||
      host.endsWith('.arpa')
    ) {
      return null;
    }
    return host;
  } catch {
    return null;
  }
}

export function faviconToneIndex(seed: string): number {
  let hash = 0;
  for (let i = 0; i < seed.length; i++) {
    hash = (hash * 31 + seed.charCodeAt(i)) >>> 0;
  }
  return hash % 5;
}

export function faviconInitial(title: string): string {
  const cleaned = title.trim().replace(/^the\s+/i, '');
  const first = Array.from(cleaned).find((ch) => /[\p{L}\p{N}]/u.test(ch));
  return first ? first.toLocaleUpperCase() : 'R';
}

export function entryKindLabel(kind: EntryKind): string {
  switch (kind) {
    case 'article':
      return 'Article';
    case 'podcast_episode':
      return 'Podcast Episode';
    case 'video':
      return 'Video';
    case 'paper':
      return 'Paper';
    case 'book':
      return 'Book';
    case 'movie':
      return 'Movie';
    case 'tv':
      return 'TV';
    case 'album':
      return 'Album';
    case 'song':
      return 'Song';
    case 'artist':
      return 'Artist';
    case 'podcast':
      return 'Podcast Show';
    case 'publication':
      return 'Publication';
    case 'channel':
      return 'Channel';
    case 'game':
      return 'Game';
    case 'collection':
      return 'List';
  }
}

export function releaseTypeLabel(
  releaseType: string | null | undefined,
  fallbackKind?: EntryKind,
): string {
  switch (releaseType?.trim().toLowerCase()) {
    case 'album':
      return 'Album';
    case 'ep':
      return 'EP';
    case 'single':
      return 'Single';
    case 'live':
      return 'Live';
    case 'compilation':
      return 'Compilation';
    default:
      return fallbackKind ? entryKindLabel(fallbackKind) : 'Album';
  }
}

export function releaseTypePluralLabel(releaseType: string): string {
  switch (releaseType.trim().toLowerCase()) {
    case 'album':
      return 'Albums';
    case 'ep':
      return 'EPs';
    case 'single':
      return 'Singles';
    case 'live':
      return 'Live';
    case 'compilation':
      return 'Compilations';
    default:
      return 'Other';
  }
}

export function releaseTypeSortRank(releaseType: string | null | undefined): number {
  switch (releaseType?.trim().toLowerCase()) {
    case 'album':
      return 0;
    case 'ep':
      return 1;
    case 'live':
      return 2;
    case 'compilation':
      return 3;
    case 'single':
      return 4;
    default:
      return 5;
  }
}

const KNOWN_LIST_SLUG_LABELS: Record<string, string> = {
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

export function listSlugLabel(slug: string): string {
  const clean = slug.trim().toLowerCase();
  return KNOWN_LIST_SLUG_LABELS[clean] ?? 'List';
}

export function entryKindListTitle(kind: EntryKind): string {
  switch (kind) {
    case 'movie':
      return 'Movies';
    case 'tv':
      return 'TV';
    case 'album':
      return 'Albums';
    case 'artist':
      return 'Artists';
    case 'song':
      return 'Songs';
    case 'book':
      return 'Books';
    case 'podcast':
      return 'Podcast Shows';
    case 'podcast_episode':
      return 'Podcast Episodes';
    case 'game':
      return 'Games';
    case 'article':
      return 'Articles';
    case 'paper':
      return 'Papers';
    case 'video':
      return 'Videos';
    case 'channel':
      return 'Channels';
    case 'publication':
      return 'Publications';
    case 'collection':
      return 'Lists';
  }
}

export function entryKindDefaultListSlug(kind: EntryKind): string | null {
  switch (kind) {
    case 'book':
      return 'books';
    case 'movie':
      return 'movies';
    case 'tv':
      return 'tv';
    case 'album':
      return 'albums';
    case 'song':
      return 'songs';
    case 'artist':
      return 'artists';
    case 'podcast':
      return 'podcasts';
    case 'publication':
      return 'publications';
    case 'channel':
      return 'channels';
    case 'game':
      return 'games';
    case 'article':
      return 'articles';
    case 'podcast_episode':
      return 'podcast_episodes';
    case 'video':
      return 'videos';
    case 'paper':
      return 'papers';
    case 'collection':
      return null;
  }
}

export function contentTypeBadge(
  contentType: ContentType,
  hasAudio: boolean,
  entryKind?: EntryKind | null,
): string | null {
  if (entryKind === 'podcast_episode') return 'Podcast Episode';
  if (contentType === 'video' || entryKind === 'video') return null;
  if (contentType === 'paper') return 'Paper';
  if (contentType === 'pdf') return 'PDF';
  if (contentType === 'audio' || hasAudio) return 'Audio';
  return null;
}

export function consumptionStatusLabel(status: ConsumptionStatus): string {
  switch (status) {
    case 'consumed':
      return 'Finished';
    case 'started':
      return 'Started';
    case 'abandoned':
      return 'Skipped';
  }
}

export function statusBadgeClass(status: ConsumptionStatus | string): string {
  switch (status) {
    case 'consumed':
    case 'finished':
      return 'badge-finished';
    case 'started':
      return 'badge-started';
    case 'abandoned':
    case 'skipped':
      return 'badge-dismissed';
    default:
      return '';
  }
}

export function feedTypeLabel(ft: FeedType): string {
  switch (ft) {
    case 'rss':
      return 'RSS';
    case 'podcast':
      return 'Podcast';
    case 'youtube':
      return 'YouTube';
    case 'arxiv':
      return 'arXiv';
  }
}

export function stripMathDelimiters(text: string): string {
  return text
    .replace(/\$\$([^$]+)\$\$/g, '$1')
    .replace(/\$([^$]+)\$/g, '$1')
    .replace(/<(sub|sup)>([^<]{1,64})<\/\1>/gi, '$2');
}

export function clampExcerpt(text: string | null | undefined, maxChars = 220): string {
  if (!text) return '';
  const flat = text.replace(/\s+/g, ' ').trim();
  if (flat.length <= maxChars) return flat;
  return `${flat.slice(0, maxChars).trimEnd()}…`;
}

export function parseCsvList(raw: string): string[] {
  return raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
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

export const LOGGABLE_KINDS: Array<{ value: EntryKind; label: string }> = [
  { value: 'album', label: entryKindLabel('album') },
  { value: 'book', label: entryKindLabel('book') },
  { value: 'movie', label: entryKindLabel('movie') },
  { value: 'tv', label: entryKindLabel('tv') },
  { value: 'game', label: entryKindLabel('game') },
  { value: 'song', label: entryKindLabel('song') },
  { value: 'article', label: entryKindLabel('article') },
  { value: 'paper', label: entryKindLabel('paper') },
  { value: 'podcast_episode', label: entryKindLabel('podcast_episode') },
  { value: 'video', label: entryKindLabel('video') },
];

export const ALL_SEARCHABLE_KINDS: Array<{ value: EntryKind; label: string }> = [
  ...LOGGABLE_KINDS,
  { value: 'artist', label: entryKindLabel('artist') },
  { value: 'podcast', label: entryKindLabel('podcast') },
  { value: 'publication', label: entryKindLabel('publication') },
  { value: 'channel', label: entryKindLabel('channel') },
];
