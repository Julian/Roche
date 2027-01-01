export function safeDecodeSegment(raw: string): string {
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}

const KNOWN_LIST_SLUG_LABELS: Readonly<Record<string, string>> = {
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
  | { kind: 'board_reader'; boardId: string; externalId: string }
  | { kind: 'queue' }
  | { kind: 'diary' }
  | { kind: 'search' }
  | { kind: 'starred' }
  | { kind: 'lists' }
  | { kind: 'list_detail'; slug: string }
  | { kind: 'entry_detail'; entryId: string }
  | { kind: 'reader'; entryId: string }
  | { kind: 'other' };

export function classifyReturnTo(rawReturnTo: string | null | undefined): ReturnToMatch {
  const pathOnly = (rawReturnTo ?? '').split(/[?#]/, 1)[0] ?? '';
  if (!pathOnly) return { kind: 'other' };
  const clean = pathOnly.length > 1 ? pathOnly.replace(/\/+$/, '') : pathOnly;
  if (clean === '/' || clean === '/inbox') return { kind: 'home' };
  if (clean === '/boards' || clean.startsWith('/boards/')) {
    const parts = clean.split('/').filter(Boolean);
    if (parts.length === 4 && parts[1] && parts[2] === 'read' && parts[3]) {
      return {
        kind: 'board_reader',
        boardId: safeDecodeSegment(parts[1]),
        externalId: safeDecodeSegment(parts[3]),
      };
    }
    return { kind: 'boards' };
  }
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
  if (clean.startsWith('/reader/')) {
    const entryId = safeDecodeSegment(clean.slice('/reader/'.length).split('/', 1)[0] ?? '');
    return entryId ? { kind: 'reader', entryId } : { kind: 'other' };
  }
  return { kind: 'other' };
}

export function returnToReaderBackLabel(returnTo: string): string {
  switch (classifyReturnTo(returnTo).kind) {
    case 'boards':
      return 'Back to Boards';
    case 'board_reader':
    case 'reader':
      return 'Back to Previous';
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
    case 'board_reader':
      return 'Boards';
    case 'entry_detail':
      return resolveEntryTitle?.(match.entryId) ?? 'Back';
    case 'reader':
      return resolveEntryTitle?.(match.entryId) ?? 'Article';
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
    // oxlint-disable-next-line no-control-regex -- intentionally rejects ASCII control characters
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
