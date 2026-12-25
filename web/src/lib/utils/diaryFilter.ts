import type { ConsumptionLogView } from '../api/types';
import { matchesSearchTokens, tokenizeSearchQuery } from './textSearch';

/**
 * Filters a page of diary consumption logs by a local search query across entry title,
 * plain/DeArrow display title, primary feed title, creators, and notes.
 */
export function filterDiaryLogs(
  entries: readonly ConsumptionLogView[],
  query: string,
  titlePlain?: Readonly<Record<string, string>>,
  resolveDisplayTitle?: (url: string | null | undefined, originalTitle: string) => string,
  entryFeedTitles?: Readonly<Record<string, string>>,
): ConsumptionLogView[] {
  const trimmed = query.trim();
  if (!trimmed) {
    return entries.slice();
  }
  const tokens = tokenizeSearchQuery(trimmed);
  if (tokens.length === 0) {
    return [];
  }

  return entries.filter((log) => {
    const basePlain = titlePlain?.[log.entry.id] ?? log.entry.title;
    const displayTitle = resolveDisplayTitle?.(log.entry.url, basePlain);
    return matchesSearchTokens(
      [
        log.entry.title,
        basePlain,
        displayTitle,
        entryFeedTitles?.[log.entry.id],
        log.entry.creators.join(' '),
        log.notes,
      ],
      tokens,
    );
  });
}
