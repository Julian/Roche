import {
  MAX_SIMULCAST_GROUP_SIZE,
  type ContentType,
  type EntryKind,
  type EntryLinkOrigin,
  type FeedType,
  type Item,
  type LinkCandidateItem,
  type ReaderLinkedSource,
} from '../api/types';
import {
  entryKindLabel,
  feedTypeLabel,
  formatClockDuration,
  formatDuration,
  formatShortDate,
} from './format';

export interface LinkedFormatFlags {
  hasAudio: boolean;
  isVideo: boolean;
}

/**
 * Returns a concise dual-format or multi-source indicator badge for Inbox/Feed rows,
 * or `null` when the item is not linked to any counterpart entries.
 */
export function linkedFormatBadgeLabel(
  item: Pick<Item, 'linked_count' | 'has_linked_audio' | 'has_linked_video'>,
  flags: LinkedFormatFlags,
): string | null {
  const hasLinkedAudio = Boolean(item.has_linked_audio);
  const hasLinkedVideo = Boolean(item.has_linked_video);
  const linkedCount = item.linked_count ?? 0;

  if (linkedCount <= 0 && !hasLinkedAudio && !hasLinkedVideo) {
    return null;
  }

  const combinedAudio = flags.hasAudio || hasLinkedAudio;
  const combinedVideo = flags.isVideo || hasLinkedVideo;

  if (combinedAudio && combinedVideo) {
    return 'Audio + Video';
  }
  if (hasLinkedAudio && !flags.hasAudio) {
    return '+ Audio';
  }
  if (hasLinkedVideo && !flags.isVideo) {
    return '+ Video';
  }
  if (linkedCount > 0) {
    return `${linkedCount + 1} sources`;
  }
  return null;
}

/** Returns a concise human-readable format tag for a linked source or link candidate. */
export function linkedSourceFormatTag(source: {
  feed_type: FeedType | null;
  entry_kind: EntryKind;
  content_type: ContentType;
}): string {
  if (source.feed_type === 'youtube') return 'YouTube';
  if (source.feed_type === 'podcast' || source.entry_kind === 'podcast_episode') return 'Podcast';
  if (source.entry_kind === 'video' || source.content_type === 'video') return 'Video';
  if (source.feed_type === 'arxiv' || source.entry_kind === 'paper' || source.content_type === 'paper') {
    return 'Paper';
  }
  if (source.content_type === 'audio') return 'Audio';
  if (source.content_type === 'pdf') return 'PDF';
  if (source.entry_kind === 'article' || source.content_type === 'article') return 'Article';
  return entryKindLabel(source.entry_kind);
}

/** Returns the display label for a linked source (preferring its feed title). */
export function formatLinkedSourceLabel(
  source: Pick<ReaderLinkedSource, 'feed_title' | 'feed_type' | 'entry_kind' | 'content_type'>,
): string {
  const title = source.feed_title?.trim();
  if (title) return title;
  if (source.feed_type) return feedTypeLabel(source.feed_type);
  return linkedSourceFormatTag(source);
}

/**
 * Returns `true` when multiple linked sources share the same normalized display label
 * so inline source pills should append a format disambiguator (e.g. "Podcast" vs "YouTube").
 */
export function hasDuplicateLinkedSourceLabel(
  sources: readonly Pick<
    ReaderLinkedSource,
    'feed_title' | 'feed_type' | 'entry_kind' | 'content_type'
  >[],
  target: Pick<ReaderLinkedSource, 'feed_title' | 'feed_type' | 'entry_kind' | 'content_type'>,
): boolean {
  const targetNorm = formatLinkedSourceLabel(target).toLowerCase();
  let count = 0;
  for (const s of sources) {
    if (formatLinkedSourceLabel(s).toLowerCase() === targetNorm) {
      count += 1;
      if (count > 1) return true;
    }
  }
  return false;
}

/**
 * Returns a disambiguated accessible label for a linked source (e.g. `"Mindscape (YouTube)"`)
 * for button/link `aria-label` and `title` attributes so identically named feeds remain distinct.
 */
export function formatLinkedSourceAccessibleLabel(
  source: Pick<ReaderLinkedSource, 'feed_title' | 'feed_type' | 'entry_kind' | 'content_type'>,
  sources?: readonly Pick<
    ReaderLinkedSource,
    'feed_title' | 'feed_type' | 'entry_kind' | 'content_type'
  >[],
): string {
  const label = formatLinkedSourceLabel(source);
  const formatTag = linkedSourceFormatTag(source);
  const duplicates = sources ? hasDuplicateLinkedSourceLabel(sources, source) : false;
  if (duplicates || !label.toLowerCase().includes(formatTag.toLowerCase())) {
    return `${label} (${formatTag})`;
  }
  return label;
}

/** Returns a subtle provenance label for a non-current linked source. */
export function linkedSourceOriginLabel(origin: EntryLinkOrigin | null): string | null {
  switch (origin) {
    case 'manual':
      return 'Manual';
    case 'auto_url':
      return 'URL match';
    case 'auto_match':
      return 'Auto-matched';
    default:
      return null;
  }
}

/** Formats source duration using clock format for video entries and compact duration for audio. */
export function formatLinkedSourceDuration(
  source: Pick<ReaderLinkedSource, 'content_type' | 'entry_kind' | 'duration'>,
): string | null {
  if (!source.duration || source.duration <= 0) return null;
  const isVid = source.content_type === 'video' || source.entry_kind === 'video';
  return isVid ? formatClockDuration(source.duration) : formatDuration(source.duration);
}

/** Returns true when more counterpart entries can still be linked into the simulcast group. */
export function canLinkMoreSources(linkedSourcesCount: number): boolean {
  return linkedSourcesCount < MAX_SIMULCAST_GROUP_SIZE;
}

/** Builds metadata parts (feed title, format tag, duration, publish date) for a link candidate row. */
export function formatLinkCandidateMetaParts(candidate: LinkCandidateItem): string[] {
  const parts: string[] = [];
  const feedTitle = candidate.feed_title?.trim();
  const formatTag = linkedSourceFormatTag(candidate);
  if (feedTitle) {
    parts.push(feedTitle);
    if (!feedTitle.toLowerCase().includes(formatTag.toLowerCase())) {
      parts.push(formatTag);
    }
  } else {
    parts.push(formatTag);
  }
  const duration = formatLinkedSourceDuration(candidate);
  if (duration) {
    parts.push(duration);
  }
  if (candidate.published_at) {
    const formatted = formatShortDate(candidate.published_at);
    if (formatted) {
      parts.push(formatted);
    }
  }
  return parts;
}

export type LinkModalKeyAction =
  | { kind: 'none' }
  | { kind: 'search_now' }
  | { kind: 'suppress' }
  | { kind: 'highlight'; index: number }
  | { kind: 'select'; index: number };

/**
 * Resolves keyboard navigation inside `LinkEntryModal`'s combobox search input while preventing
 * `Enter` / arrow keys from selecting stale candidates during debounce or in-flight fetches.
 */
export function resolveLinkModalKeyAction(params: {
  key: string;
  query: string;
  lastSearchedQuery: string;
  hasPendingDebounce: boolean;
  loading: boolean;
  candidateCount: number;
  activeIndex: number;
}): LinkModalKeyAction {
  const trimmed = params.query.trim();
  const isStale =
    params.hasPendingDebounce || params.loading || trimmed !== params.lastSearchedQuery;

  if (params.key === 'Enter') {
    if (params.hasPendingDebounce || trimmed !== params.lastSearchedQuery) {
      return { kind: 'search_now' };
    }
    if (params.loading) {
      return { kind: 'suppress' };
    }
    if (params.activeIndex >= 0 && params.activeIndex < params.candidateCount) {
      return { kind: 'select', index: params.activeIndex };
    }
    return { kind: 'none' };
  }

  if (params.key === 'ArrowDown' || params.key === 'ArrowUp') {
    if (isStale || params.candidateCount === 0) {
      return { kind: 'suppress' };
    }
    const nextIndex =
      params.key === 'ArrowDown'
        ? params.activeIndex < params.candidateCount - 1
          ? params.activeIndex + 1
          : 0
        : params.activeIndex > 0
          ? params.activeIndex - 1
          : params.candidateCount - 1;
    return { kind: 'highlight', index: nextIndex };
  }

  return { kind: 'none' };
}
