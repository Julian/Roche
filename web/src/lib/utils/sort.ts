export function compareCodePoints(a: string, b: string): number {
  let i = 0;
  let j = 0;
  while (i < a.length && j < b.length) {
    const ca = a.codePointAt(i)!;
    const cb = b.codePointAt(j)!;
    if (ca !== cb) return ca < cb ? -1 : 1;
    i += ca > 0xffff ? 2 : 1;
    j += cb > 0xffff ? 2 : 1;
  }
  return a.length - b.length;
}

function toAsciiLower(raw: string): string {
  return raw.replace(/[A-Z]/g, (ch) => String.fromCharCode(ch.charCodeAt(0) + 32));
}

function trimAsciiSpaces(raw: string): string {
  let start = 0;
  let end = raw.length;
  while (start < end && raw.charCodeAt(start) === 0x20) start += 1;
  while (end > start && raw.charCodeAt(end - 1) === 0x20) end -= 1;
  return raw.slice(start, end);
}

function trimStartAsciiSpaces(raw: string): string {
  let start = 0;
  while (start < raw.length && raw.charCodeAt(start) === 0x20) start += 1;
  return raw.slice(start);
}

/**
 * Strips a single leading English article (`"the "`, `"an "`, or `"a "`, case-insensitive) and
 * any spaces immediately following it from a trimmed title, returning the trimmed original title
 * unchanged when stripping would leave an empty string.
 */
export function stripLeadingSortArticle(title: string): string {
  const trimmed = title.trim();
  let rest: string;
  if (trimmed.length >= 4 && trimmed.slice(0, 4).toLowerCase() === 'the ') {
    rest = trimmed.slice(4).trimStart();
  } else if (trimmed.length >= 3 && trimmed.slice(0, 3).toLowerCase() === 'an ') {
    rest = trimmed.slice(3).trimStart();
  } else if (trimmed.length >= 2 && trimmed.slice(0, 2).toLowerCase() === 'a ') {
    rest = trimmed.slice(2).trimStart();
  } else {
    return trimmed;
  }
  return rest.length > 0 ? rest : trimmed;
}

/**
 * Strips a single leading English article using `SQLite`'s ASCII-space `TRIM`/`LTRIM` semantics,
 * matching Rust `roche_core::sort::strip_leading_sort_article_sqlite`.
 */
function stripLeadingSortArticleSqlite(title: string): string {
  const trimmed = trimAsciiSpaces(title);
  let rest: string;
  if (trimmed.length >= 4 && toAsciiLower(trimmed.slice(0, 4)) === 'the ') {
    rest = trimStartAsciiSpaces(trimmed.slice(4));
  } else if (trimmed.length >= 3 && toAsciiLower(trimmed.slice(0, 3)) === 'an ') {
    rest = trimStartAsciiSpaces(trimmed.slice(3));
  } else if (trimmed.length >= 2 && toAsciiLower(trimmed.slice(0, 2)) === 'a ') {
    rest = trimStartAsciiSpaces(trimmed.slice(2));
  } else {
    return trimmed;
  }
  return rest.length > 0 ? rest : trimmed;
}

/** Computes the lowercased article-ignoring primary sort key for `title`. */
export function sortTitleKey(title: string): string {
  return stripLeadingSortArticle(title).toLowerCase();
}

/**
 * Compares two titles ignoring a single leading English article (`"the "`, `"an "`, `"a "`),
 * tie-breaking lexicographically on the full lowercased title (e.g. `"Beatles"` before
 * `"The Beatles"`, `"The Web"` before `"Web"`).
 */
export function compareTitlesIgnoringArticles(a: string, b: string): number {
  const keyCmp = compareCodePoints(sortTitleKey(a), sortTitleKey(b));
  if (keyCmp !== 0) return keyCmp;
  return compareCodePoints(a.toLowerCase(), b.toLowerCase());
}

/**
 * Compares two `(title, id)` pairs using `compareTitlesIgnoringArticles` and breaking remaining
 * ties by `id`.
 */
export function compareTitleIdIgnoringArticles(
  aTitle: string,
  aId: string,
  bTitle: string,
  bId: string,
): number {
  const titleCmp = compareTitlesIgnoringArticles(aTitle, bTitle);
  if (titleCmp !== 0) return titleCmp;
  return compareCodePoints(aId, bId);
}

/**
 * Compares two `(title, id)` pairs with ASCII-space trimming and ASCII-only `[A-Z] -> [a-z]`
 * case-folding, matching Rust `core/src/ranking/bands.rs::cmp_title_id_ascii` and `SQLite`'s
 * `ORDER BY <sort_key>, LOWER(title), id` identically.
 */
export function compareTitleIdAsciiIgnoringArticles(
  aTitle: string,
  aId: string,
  bTitle: string,
  bId: string,
): number {
  const keyCmp = compareCodePoints(
    toAsciiLower(stripLeadingSortArticleSqlite(aTitle)),
    toAsciiLower(stripLeadingSortArticleSqlite(bTitle)),
  );
  if (keyCmp !== 0) return keyCmp;
  const fullCmp = compareCodePoints(toAsciiLower(aTitle), toAsciiLower(bTitle));
  if (fullCmp !== 0) return fullCmp;
  return compareCodePoints(aId, bId);
}
