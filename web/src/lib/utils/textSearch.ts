import type { Feed } from '../api/types';

export const MAX_SEARCH_QUERY_CHARS = 256;

// Mirrors all 5 Unicode combining diacritical mark blocks stripped in Rust
// `core/src/identity_norm.rs` and Android `SearchQueryUtils.kt`.
const COMBINING_DIACRITICS_RE =
  // oxlint-disable-next-line no-misleading-character-class -- explicit combining mark code-point ranges
  /[\u0300-\u036f\u1ab0-\u1aff\u1dc0-\u1dff\u20d0-\u20ff\ufe20-\ufe2f]/g;
const LATIN_SPECIAL_MAP: Readonly<Record<string, string>> = {
  ß: 'ss',
  æ: 'ae',
  œ: 'oe',
  ø: 'o',
  ł: 'l',
  đ: 'd',
  ð: 'd',
  ı: 'i',
  ħ: 'h',
  ŧ: 't',
  þ: 'th',
};
const LATIN_SPECIAL_RE = /[ßæœøłđðıħŧþ]/g;
const HAS_ALNUM_RE = /[\p{L}\p{N}]/u;

declare const FOLDED_TOKEN_BRAND: unique symbol;

/**
 * A search token already normalized by `foldSearchText` (returned by `tokenizeSearchQuery`).
 * Branded so callers cannot accidentally pass raw un-folded strings to `matchesSearchTokens`.
 */
export type FoldedSearchToken = string & { readonly [FOLDED_TOKEN_BRAND]: true };

/**
 * Normalizes text for accent- and case-insensitive search matching across Web,
 * mirroring Rust `fold_latin_diacritics_lowercase` and Android `normalizeForSearchFolded`.
 */
export function foldSearchText(raw: string): string {
  if (!raw) return '';
  return raw
    .normalize('NFKD')
    .replace(COMBINING_DIACRITICS_RE, '')
    .normalize('NFC')
    .toLowerCase()
    .replace(LATIN_SPECIAL_RE, (ch) => LATIN_SPECIAL_MAP[ch] ?? ch);
}

/**
 * Splits a search query into folded non-empty tokens: trims and caps at 256 Unicode
 * scalar values, strips outer double quotes and leading `#` markers per token, requires
 * at least one Unicode letter or digit, and folds diacritics/ligatures.
 */
export function tokenizeSearchQuery(query: string): FoldedSearchToken[] {
  const trimmed = query.trim();
  if (!trimmed) return [];
  const bounded =
    trimmed.length > MAX_SEARCH_QUERY_CHARS
      ? Array.from(trimmed).slice(0, MAX_SEARCH_QUERY_CHARS).join('')
      : trimmed;

  const tokens: FoldedSearchToken[] = [];
  for (const piece of bounded.split(/\s+/)) {
    const cleaned = piece
      .replace(/^"+|"+$/g, '')
      .replace(/^#+/, '')
      .replace(/^"+|"+$/g, '')
      .trim();
    if (!cleaned || !HAS_ALNUM_RE.test(cleaned)) continue;
    const folded = foldSearchText(cleaned);
    if (folded) {
      tokens.push(folded as FoldedSearchToken);
    }
  }
  return tokens;
}

/** Strips a leading `http://` or `https://` scheme so queries like `"https"` do not match every URL. */
export function stripUrlScheme(url: string | null | undefined): string {
  if (!url) return '';
  return url.trim().replace(/^https?:\/\//i, '');
}

/**
 * Strips basic HTML tags and inline `$` math delimiters for search matching
 * (e.g. `<i>H<sub>2</sub>O</i>` → `H2O`, `$O(n)$` → `O(n)`).
 */
export function stripHtmlAndMathDelimiters(raw: string): string {
  if (!raw) return '';
  return raw.replace(/<[^>]+>/g, '').replace(/\$/g, '');
}

/**
 * Returns `true` when every pre-folded token (from `tokenizeSearchQuery`)
 * matches somewhere in the folded concatenation of `haystackParts`.
 */
export function matchesSearchTokens(
  haystackParts: ReadonlyArray<string | null | undefined>,
  foldedTokens: readonly FoldedSearchToken[],
): boolean {
  if (foldedTokens.length === 0) return true;
  const folded = foldSearchText(haystackParts.filter(Boolean).join(' '));
  return foldedTokens.every((token) => folded.includes(token));
}

/**
 * Matches a subscribed feed against a local filter query across its plain/raw title,
 * scheme-stripped feed/site URLs, and raw/markup-stripped description.
 */
export function matchesFeedFilter(
  feed: Pick<Feed, 'title' | 'url' | 'site_url' | 'description'>,
  query: string,
  plainTitle?: string,
): boolean {
  if (!query.trim()) return true;
  const tokens = tokenizeSearchQuery(query);
  if (tokens.length === 0) return false;
  return matchesSearchTokens(
    [
      plainTitle,
      feed.title,
      feed.title ? stripHtmlAndMathDelimiters(feed.title) : null,
      stripUrlScheme(feed.url),
      stripUrlScheme(feed.site_url),
      feed.description,
      feed.description ? stripHtmlAndMathDelimiters(feed.description) : null,
    ],
    tokens,
  );
}

/**
 * Returns a trimmed feed title when it adds information not already present in `creators`
 * (case- and diacritic-folded comparison).
 */
export function distinctFeedTitle(
  feedTitle: string | null | undefined,
  creators: readonly string[],
): string | null {
  const trimmed = feedTitle?.trim();
  if (!trimmed) return null;
  const folded = foldSearchText(trimmed);
  if (creators.some((creator) => foldSearchText(creator.trim()) === folded)) {
    return null;
  }
  return trimmed;
}
