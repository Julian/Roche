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
