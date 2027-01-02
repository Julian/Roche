import {
  READER_AUTO_READ_THRESHOLD,
  type EpubPackage,
  type EpubReadingPosition,
  type EpubRenderedChapter,
  type EpubSpineItem,
  type EpubTocEntry,
} from '../api/types';

export const MAX_UPLOAD_PDF_BYTES = 50 * 1024 * 1024;
export const MAX_UPLOAD_EPUB_BYTES = 100 * 1024 * 1024;
export const EPUB_SPINE_HREF_PREFIX = '#epub-spine-';
export const MAX_EPUB_LINK_LENGTH = 2048;

/**
 * Maximum `read_progress` sent by ordinary EPUB scroll/bookmark persistence so non-auto-finish
 * saves can never cross `READER_AUTO_READ_THRESHOLD` (`0.98`) and silently auto-finish a book
 * on the server. Explicit auto-finish sends `1.0`.
 */
export const MAX_NON_FINISH_PROGRESS = Number((READER_AUTO_READ_THRESHOLD - 0.0001).toFixed(4));

/** Average visible characters read per minute (~230 wpm × 5 chars/word). */
export const EPUB_CHARS_PER_MINUTE = 1150;

const SAFE_FRAGMENT_ID_RE = /^[A-Za-z][A-Za-z0-9_.:-]{0,255}$/;
const UINT32_MAX = 0xffff_ffff;

export type EpubParsedLink =
  | { kind: 'same_chapter'; fragment: string }
  | { kind: 'spine'; spineIndex: number; fragment: string | null };

export interface EpubLinearPosition {
  current: number;
  total: number;
}

export interface SearchSnippetSegment {
  text: string;
  match: boolean;
}

export interface TextNodeMatchSlice {
  nodeIndex: number;
  start: number;
  end: number;
}

export type UploadDocFormat = 'epub' | 'pdf';

export type UploadFileValidation =
  | {
      ok: true;
      format: UploadDocFormat;
      maxBytes: number;
      sizeLabel: string;
    }
  | {
      ok: false;
      error: string;
    };

function clampUnit(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.max(0, Math.min(1, value));
}

function isValidSpineIndex(spineLength: number, index: unknown): index is number {
  return typeof index === 'number' && Number.isInteger(index) && index >= 0 && index < spineLength;
}

/**
 * Returns spine indices marked `linear !== false` (falling back to all spine indices if an EPUB
 * marks every spine item as non-linear).
 */
export function getLinearSpineIndices(spine: readonly EpubSpineItem[]): number[] {
  if (spine.length === 0) return [];
  const linear: number[] = [];
  for (let i = 0; i < spine.length; i += 1) {
    if (spine[i]?.linear !== false) {
      linear.push(i);
    }
  }
  if (linear.length > 0) return linear;
  return spine.map((_, i) => i);
}

/**
 * Picks the initial spine index when opening an EPUB:
 * 1. Saved `epub_position.spine_index` (when valid)
 * 2. Package `landmarks.bodymatter_spine_index` (when valid)
 * 3. First linear spine index (or `0`)
 */
export function resolveInitialSpineIndex(
  pkg: EpubPackage,
  savedPosition?: EpubReadingPosition | null,
): number {
  const count = pkg.spine.length;
  if (count === 0) return 0;
  if (savedPosition && isValidSpineIndex(count, savedPosition.spine_index)) {
    return savedPosition.spine_index;
  }
  if (isValidSpineIndex(count, pkg.landmarks.bodymatter_spine_index)) {
    return pkg.landmarks.bodymatter_spine_index;
  }
  const linear = getLinearSpineIndices(pkg.spine);
  return linear[0] ?? 0;
}

/** Finds the previous linear spine index before `currentIndex`, or `null` if at the start. */
export function findPrevLinearSpineIndex(
  spine: readonly EpubSpineItem[],
  currentIndex: number,
): number | null {
  const linear = getLinearSpineIndices(spine);
  let prev: number | null = null;
  for (const idx of linear) {
    if (idx < currentIndex) {
      prev = idx;
    } else {
      break;
    }
  }
  return prev;
}

/** Finds the next linear spine index after `currentIndex`, or `null` if at the end. */
export function findNextLinearSpineIndex(
  spine: readonly EpubSpineItem[],
  currentIndex: number,
): number | null {
  const linear = getLinearSpineIndices(spine);
  for (const idx of linear) {
    if (idx > currentIndex) {
      return idx;
    }
  }
  return null;
}

/** Returns true when `currentIndex` is the final linear spine item of the book. */
export function isLastLinearSpineIndex(
  spine: readonly EpubSpineItem[],
  currentIndex: number,
): boolean {
  const linear = getLinearSpineIndices(spine);
  if (linear.length === 0) return false;
  return linear[linear.length - 1] === currentIndex;
}

/** Returns 1-based `{ current, total }` linear section counts, or `null` if on a non-linear appendix. */
export function getLinearPositionInfo(
  spine: readonly EpubSpineItem[],
  currentIndex: number,
): EpubLinearPosition | null {
  const linear = getLinearSpineIndices(spine);
  if (linear.length === 0) return null;
  const pos = linear.indexOf(currentIndex);
  if (pos < 0) return null;
  return { current: pos + 1, total: linear.length };
}

/**
 * Computes weighted whole-book reading progress in `[0, 1]` from `(spineIndex, chapterProgress, spineWeights)`.
 * When `spine` is supplied, weights are computed over linear spine items only so non-linear
 * appendices/backmatter do not prevent reaching `1.0` on the final linear chapter.
 */
export function computeWeightedBookProgress(
  spineIndex: number,
  chapterProgress: number,
  spineWeights: readonly number[],
  fallbackSpineCount = spineWeights.length,
  spine?: readonly EpubSpineItem[],
): number {
  const count = Math.max(spineWeights.length, fallbackSpineCount, spine?.length ?? 0);
  if (count <= 0) return 0;
  const clampedIdx = Math.max(0, Math.min(count - 1, Math.trunc(spineIndex)));
  const clampedChap = clampUnit(chapterProgress);

  const activeIndices =
    spine && spine.length > 0
      ? getLinearSpineIndices(spine)
      : Array.from({ length: count }, (_, i) => i);
  if (activeIndices.length === 0) return 0;

  let totalWeight = 0;
  const useExplicitWeights = spineWeights.length >= count;
  if (useExplicitWeights) {
    for (const idx of activeIndices) {
      const w = spineWeights[idx] ?? 0;
      if (Number.isFinite(w) && w > 0) {
        totalWeight += w;
      }
    }
  }

  if (totalWeight <= 0) {
    let completed = 0;
    let inLinear = false;
    for (const idx of activeIndices) {
      if (idx < clampedIdx) {
        completed += 1;
      } else if (idx === clampedIdx) {
        inLinear = true;
        break;
      }
    }
    return clampUnit((completed + (inLinear ? clampedChap : 0)) / activeIndices.length);
  }

  let beforeWeight = 0;
  let currentWeight = 0;
  for (const idx of activeIndices) {
    const rawW = spineWeights[idx] ?? 0;
    const w = Number.isFinite(rawW) && rawW > 0 ? rawW : 0;
    if (idx < clampedIdx) {
      beforeWeight += w;
    } else if (idx === clampedIdx) {
      currentWeight = w;
      break;
    }
  }
  return clampUnit((beforeWeight + currentWeight * clampedChap) / totalWeight);
}

/**
 * Estimates remaining reading minutes across linear spine items from remaining character weights.
 * Returns `null` when weights are unavailable or total text is trivially small.
 */
export function estimateRemainingBookMinutes(
  spineWeights: readonly number[],
  spineIndex: number,
  chapterProgress: number,
  spine?: readonly EpubSpineItem[],
): number | null {
  if (spineWeights.length === 0) return null;
  const clampedIdx = Math.max(0, Math.min(spineWeights.length - 1, Math.trunc(spineIndex)));
  const clampedChap = clampUnit(chapterProgress);

  const activeIndices =
    spine && spine.length > 0
      ? getLinearSpineIndices(spine)
      : Array.from({ length: spineWeights.length }, (_, i) => i);

  let totalChars = 0;
  let remainingChars = 0;
  for (const idx of activeIndices) {
    const w = spineWeights[idx] ?? 0;
    if (!Number.isFinite(w) || w <= 0) continue;
    totalChars += w;
    if (idx === clampedIdx) {
      remainingChars += w * (1 - clampedChap);
    } else if (idx > clampedIdx) {
      remainingChars += w;
    }
  }
  if (totalChars < 200) return null;
  if (remainingChars <= 0) return 0;
  return Math.max(1, Math.ceil(remainingChars / EPUB_CHARS_PER_MINUTE));
}

/** Normalizes an EPUB fragment ID (stripping optional `#`) and rejects unsafe/malformed characters. */
export function normalizeEpubFragmentId(raw: string | null | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim().replace(/^#/, '');
  if (!trimmed || !SAFE_FRAGMENT_ID_RE.test(trimmed)) return null;
  return trimmed;
}

function stripProsePrefix(id: string): string {
  return id.startsWith('prose-') ? id.slice('prose-'.length) : id;
}

/** Compares two EPUB fragment IDs forgivingly with or without leading `#` / `prose-`. */
export function epubFragmentsMatch(
  a: string | null | undefined,
  b: string | null | undefined,
): boolean {
  const normA = normalizeEpubFragmentId(a);
  const normB = normalizeEpubFragmentId(b);
  if (!normA || !normB) return false;
  return normA === normB || stripProsePrefix(normA) === stripProsePrefix(normB);
}

/**
 * Parses a sanitized internal EPUB link emitted by `roche-core`:
 * - `#epub-spine-<idx>` or `#epub-spine-<idx>--<fragment>` -> `{ kind: 'spine', ... }`
 * - `#<fragment>` -> `{ kind: 'same_chapter', fragment }`
 * Returns `null` for external HTTP(S) URLs, `mailto:`, `javascript:`, or malformed strings.
 */
export function parseEpubInternalHref(rawHref: string | null | undefined): EpubParsedLink | null {
  if (!rawHref) return null;
  const trimmed = rawHref.trim();
  if (!trimmed || trimmed.length > MAX_EPUB_LINK_LENGTH) return null;

  if (trimmed.startsWith(EPUB_SPINE_HREF_PREFIX)) {
    const rest = trimmed.slice(EPUB_SPINE_HREF_PREFIX.length);
    const sepIdx = rest.indexOf('--');
    const idxPart = sepIdx >= 0 ? rest.slice(0, sepIdx) : rest;
    const fragPart = sepIdx >= 0 ? rest.slice(sepIdx + 2) : null;

    if (!idxPart || !/^\d+$/.test(idxPart) || (idxPart.length > 1 && idxPart.startsWith('0'))) {
      return null;
    }
    const spineIndex = Number(idxPart);
    if (!Number.isSafeInteger(spineIndex) || spineIndex < 0 || spineIndex > UINT32_MAX) {
      return null;
    }
    let fragment: string | null = null;
    if (fragPart !== null) {
      fragment = normalizeEpubFragmentId(fragPart);
      if (!fragment) return null;
    }
    return { kind: 'spine', spineIndex, fragment };
  }

  if (trimmed.startsWith('#')) {
    const fragment = normalizeEpubFragmentId(trimmed);
    if (!fragment) return null;
    return { kind: 'same_chapter', fragment };
  }

  return null;
}

/**
 * Resolves a human-friendly chapter title from TOC entries, rendered HTML `<title>`/`<h1>`, or section number.
 */
export function resolveChapterDisplayTitle(
  pkg: EpubPackage,
  spineIndex: number,
  renderedChapter?: EpubRenderedChapter | null,
): string {
  const exactChapterToc = pkg.toc.find(
    (entry) => entry.spine_index === spineIndex && !entry.fragment && entry.label.trim().length > 0,
  );
  if (exactChapterToc) return exactChapterToc.label.trim();

  const anyChapterToc = pkg.toc.find(
    (entry) => entry.spine_index === spineIndex && entry.label.trim().length > 0,
  );
  if (anyChapterToc) return anyChapterToc.label.trim();

  const renderedTitle = renderedChapter?.title?.trim();
  if (renderedTitle) return renderedTitle;

  const linearInfo = getLinearPositionInfo(pkg.spine, spineIndex);
  if (linearInfo) {
    return `Section ${linearInfo.current}`;
  }
  return `Section ${spineIndex + 1}`;
}

/**
 * Finds the active `EpubTocEntry.index` matching `(spineIndex, activeFragment)`.
 * Prefers exact `(spineIndex, fragment)` match, then chapter-level entry on `spineIndex`,
 * then the nearest preceding TOC entry (`spine_index <= spineIndex`).
 */
export function findActiveEpubTocIndex(
  toc: readonly EpubTocEntry[],
  spineIndex: number,
  activeFragment: string | null,
): number | null {
  if (toc.length === 0) return null;

  if (activeFragment) {
    for (const entry of toc) {
      if (entry.spine_index === spineIndex && epubFragmentsMatch(entry.fragment, activeFragment)) {
        return entry.index;
      }
    }
  }

  let firstOnSpine: EpubTocEntry | null = null;
  let chapterRootOnSpine: EpubTocEntry | null = null;
  let nearestPreceding: EpubTocEntry | null = null;

  for (const entry of toc) {
    if (entry.spine_index === null) continue;
    if (entry.spine_index === spineIndex) {
      if (!firstOnSpine) firstOnSpine = entry;
      if (!entry.fragment && !chapterRootOnSpine) chapterRootOnSpine = entry;
    } else if (entry.spine_index < spineIndex) {
      nearestPreceding = entry;
    }
  }

  return chapterRootOnSpine?.index ?? firstOnSpine?.index ?? nearestPreceding?.index ?? null;
}

/**
 * Case-insensitively maps a string to a lowercased string alongside an array mapping each
 * lowercased code unit back to its source code-unit index in `raw`, so characters like `İ`
 * (`\u0130` -> `i\u0307`) never corrupt slice offsets elsewhere in the string.
 */
function buildCaseFoldedIndex(raw: string): {
  folded: string;
  sourceStarts: number[];
  sourceEnds: number[];
} {
  const parts: string[] = [];
  const sourceStarts: number[] = [];
  const sourceEnds: number[] = [];

  for (let i = 0; i < raw.length;) {
    const cp = raw.codePointAt(i)!;
    const step = cp > 0xffff ? 2 : 1;
    const ch = raw.slice(i, i + step);
    const low = ch.toLowerCase();
    parts.push(low);
    for (let k = 0; k < low.length; k += 1) {
      sourceStarts.push(i);
      sourceEnds.push(i + step);
    }
    i += step;
  }

  return { folded: parts.join(''), sourceStarts, sourceEnds };
}

/**
 * Splits a plain-text search snippet into safe segments for `<mark>` rendering (zero `{@html}`),
 * handling Unicode case-folding length changes (e.g. `İ`) accurately without corrupting slices.
 */
export function splitSearchSnippet(snippet: string, query: string): SearchSnippetSegment[] {
  if (!snippet) return [];
  const needle = query.trim();
  if (!needle) return [{ text: snippet, match: false }];

  const lowerNeedle = needle.toLowerCase();
  if (!lowerNeedle) return [{ text: snippet, match: false }];

  const { folded, sourceStarts, sourceEnds } = buildCaseFoldedIndex(snippet);
  const segments: SearchSnippetSegment[] = [];
  let srcCursor = 0;
  let searchPos = 0;

  while (searchPos < folded.length) {
    const idx = folded.indexOf(lowerNeedle, searchPos);
    if (idx === -1) break;
    const endFold = idx + lowerNeedle.length - 1;
    const matchStart = sourceStarts[idx];
    const matchEnd = sourceEnds[endFold];
    if (matchStart === undefined || matchEnd === undefined || matchStart < srcCursor) {
      searchPos = idx + 1;
      continue;
    }
    if (matchStart > srcCursor) {
      segments.push({ text: snippet.slice(srcCursor, matchStart), match: false });
    }
    segments.push({ text: snippet.slice(matchStart, matchEnd), match: true });
    srcCursor = matchEnd;
    searchPos = idx + lowerNeedle.length;
  }

  if (srcCursor < snippet.length) {
    segments.push({ text: snippet.slice(srcCursor), match: false });
  }
  return segments.length > 0 ? segments : [{ text: snippet, match: false }];
}

/**
 * Builds a whitespace-collapsed, case-folded string alongside parallel arrays mapping every
 * normalized code unit back to its source code-unit span `[sourceStarts[i], sourceEnds[i])` in `raw`.
 * Matches backend plain-text search (`collapse_whitespace`) across pretty-printed XHTML line breaks.
 */
function buildNormalizedSearchIndex(raw: string): {
  normalized: string;
  sourceStarts: number[];
  sourceEnds: number[];
} {
  const parts: string[] = [];
  const sourceStarts: number[] = [];
  const sourceEnds: number[] = [];
  let inWhitespace = false;

  for (let i = 0; i < raw.length;) {
    const cp = raw.codePointAt(i)!;
    const step = cp > 0xffff ? 2 : 1;
    const ch = raw.slice(i, i + step);
    if (/\s/.test(ch)) {
      if (!inWhitespace) {
        parts.push(' ');
        sourceStarts.push(i);
        sourceEnds.push(i + step);
        inWhitespace = true;
      } else if (sourceEnds.length > 0) {
        sourceEnds[sourceEnds.length - 1] = i + step;
      }
      i += step;
      continue;
    }
    inWhitespace = false;
    const low = ch.toLowerCase();
    parts.push(low);
    for (let k = 0; k < low.length; k += 1) {
      sourceStarts.push(i);
      sourceEnds.push(i + step);
    }
    i += step;
  }

  return { normalized: parts.join(''), sourceStarts, sourceEnds };
}

/**
 * Locates the case-insensitive occurrence of `query` across concatenated text nodes that is
 * closest to `targetCharOffset` (matching phrases spanning inline elements like `<em>`/`<a>`,
 * collapsing pretty-printed XHTML whitespace/newlines, and handling Unicode case-folding cleanly).
 * Returns per-node slice coordinates for `<mark>` wrapping, or an empty array when not found.
 */
export function findNearestTextMatch(
  textSegments: readonly string[],
  query: string,
  targetCharOffset: number,
): TextNodeMatchSlice[] {
  const needle = query.trim().replace(/\s+/g, ' ').toLowerCase();
  if (!needle || textSegments.length === 0) return [];

  const fullText = textSegments.join('');
  if (!fullText) return [];

  const { normalized, sourceStarts, sourceEnds } = buildNormalizedSearchIndex(fullText);
  const safeTarget = Number.isFinite(targetCharOffset) ? Math.max(0, targetCharOffset) : 0;

  // Map UTF-16 code-unit offsets to Unicode scalar (char) offsets to compare with Rust `char_offset`.
  let bestStart = -1;
  let bestEnd = -1;
  let bestDist = Number.POSITIVE_INFINITY;

  let codeUnitCursor = 0;
  let charCursor = 0;
  let searchPos = 0;

  while (searchPos < normalized.length) {
    const idx = normalized.indexOf(needle, searchPos);
    if (idx === -1) break;
    const matchStart = sourceStarts[idx];
    const matchEnd = sourceEnds[idx + needle.length - 1];
    if (matchStart !== undefined && matchEnd !== undefined && matchEnd > matchStart) {
      while (codeUnitCursor < matchStart) {
        const cp = fullText.codePointAt(codeUnitCursor)!;
        codeUnitCursor += cp > 0xffff ? 2 : 1;
        charCursor += 1;
      }
      const dist = Math.abs(charCursor - safeTarget);
      if (dist < bestDist) {
        bestDist = dist;
        bestStart = matchStart;
        bestEnd = matchEnd;
      }
    }
    searchPos = idx + Math.max(1, needle.length);
  }

  if (bestStart < 0 || bestEnd <= bestStart) return [];

  const slices: TextNodeMatchSlice[] = [];
  let offset = 0;
  for (let nodeIndex = 0; nodeIndex < textSegments.length; nodeIndex += 1) {
    const segLen = textSegments[nodeIndex]!.length;
    const segEnd = offset + segLen;
    if (segEnd > bestStart && offset < bestEnd) {
      const start = Math.max(0, bestStart - offset);
      const end = Math.min(segLen, bestEnd - offset);
      if (end > start) {
        slices.push({ nodeIndex, start, end });
      }
    }
    offset = segEnd;
    if (offset >= bestEnd) break;
  }

  return slices;
}

/** Detects whether a selected file is an EPUB or PDF from its extension or MIME type. */
export function detectUploadDocFormat(file: {
  name?: string;
  type?: string;
}): UploadDocFormat | null {
  const lowerName = (file.name ?? '').trim().toLowerCase();
  if (lowerName.endsWith('.epub')) return 'epub';
  if (lowerName.endsWith('.pdf')) return 'pdf';
  const lowerType = (file.type ?? '').trim().toLowerCase();
  if (lowerType === 'application/epub+zip') return 'epub';
  if (lowerType === 'application/pdf') return 'pdf';
  return null;
}

/** Formats byte counts into compact human-readable KiB/MiB labels. */
export function formatFileSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  const kib = bytes / 1024;
  if (kib < 1024) return `${kib < 10 ? kib.toFixed(1) : Math.round(kib)} KiB`;
  const mib = kib / 1024;
  return `${mib < 10 ? mib.toFixed(1) : Math.round(mib)} MiB`;
}

/** Preflight-validates an uploaded EPUB or PDF against format and server size limits. */
export function validateUploadDocumentFile(file: {
  name: string;
  size: number;
  type?: string;
}): UploadFileValidation {
  const format = detectUploadDocFormat(file);
  if (!format) {
    return {
      ok: false,
      error: 'Unsupported file type. Please choose an EPUB (.epub) or PDF (.pdf) document.',
    };
  }
  if (!Number.isFinite(file.size) || file.size <= 0) {
    return {
      ok: false,
      error: 'Selected file is empty.',
    };
  }
  const maxBytes = format === 'epub' ? MAX_UPLOAD_EPUB_BYTES : MAX_UPLOAD_PDF_BYTES;
  if (file.size > maxBytes) {
    const maxMib = Math.round(maxBytes / (1024 * 1024));
    const label = format === 'epub' ? 'EPUB' : 'PDF';
    return {
      ok: false,
      error: `${label} exceeds the ${maxMib} MiB upload limit (${formatFileSize(file.size)}).`,
    };
  }
  return {
    ok: true,
    format,
    maxBytes,
    sizeLabel: formatFileSize(file.size),
  };
}

/** Derives a readable fallback title from a filename for upload form hints. */
export function deriveFallbackTitleFromFilename(filename: string): string {
  return filename
    .trim()
    .replace(/^.*[\\/]/, '')
    .replace(/\.(epub|pdf)$/i, '')
    .replace(/[_-]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}
