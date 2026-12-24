import type {
  DeArrowBranding,
  DeArrowPresentation,
  DeArrowThumbnailSource,
  DeArrowTitleSource,
} from '../api/types';

export const DEARROW_THUMBNAIL_API_BASE = 'https://dearrow-thumb.ajay.app/api/v1/getThumbnail';
const DEARROW_VIDEO_ID_RE = /^[A-Za-z0-9_-]{11}$/;
const MAX_VIDEO_DURATION_SECS = 7 * 86_400;

const TITLE_CASE_MINOR_WORDS = new Set([
  'a',
  'an',
  'and',
  'as',
  'at',
  'but',
  'by',
  'for',
  'from',
  'in',
  'into',
  'nor',
  'of',
  'on',
  'onto',
  'or',
  'over',
  'per',
  'so',
  'the',
  'to',
  'up',
  'v',
  'via',
  'vs',
  'with',
  'yet',
]);

const ROMAN_NUMERALS = new Set([
  'II',
  'III',
  'IV',
  'IX',
  'VI',
  'VII',
  'VIII',
  'XI',
  'XII',
]);

const PRESERVED_UPPERCASE_WORDS = new Set([
  'AC',
  'AI',
  'AMD',
  'API',
  'AR',
  'ARM',
  'AV1',
  'AWS',
  'BIOS',
  'BMW',
  'BSD',
  'CAD',
  'CD',
  'CEO',
  'CI',
  'CIA',
  'CLI',
  'CNC',
  'CPU',
  'CRT',
  'CSS',
  'CTO',
  'CSV',
  'DIY',
  'DNS',
  'DRAM',
  'DSP',
  'DVD',
  'EU',
  'EV',
  'FAQ',
  'FBI',
  'FM',
  'FPGA',
  'FPS',
  'GCC',
  'GDP',
  'GIF',
  'GNU',
  'GPS',
  'GPT',
  'GPU',
  'GUI',
  'HD',
  'HDD',
  'HDMI',
  'HDR',
  'HTML',
  'HTTP',
  'HTTPS',
  'IBM',
  'IC',
  'IDE',
  'IEEE',
  'II',
  'III',
  'IP',
  'IRC',
  'ISO',
  'ISP',
  'IV',
  'IX',
  'JPEG',
  'JPG',
  'JSON',
  'LAN',
  'LCD',
  'LED',
  'LLM',
  'LLVM',
  'LTE',
  'MIDI',
  'MIT',
  'ML',
  'MP3',
  'MP4',
  'NAS',
  'NASA',
  'NES',
  'NFC',
  'NFL',
  'NBA',
  'NVME',
  'OLED',
  'OS',
  'PC',
  'PCB',
  'PDF',
  'PHP',
  'PNG',
  'PR',
  'PS1',
  'PS2',
  'PS3',
  'PS4',
  'PS5',
  'PWM',
  'QR',
  'RAM',
  'RF',
  'RGB',
  'RPG',
  'RSS',
  'RTX',
  'SDK',
  'SEO',
  'SIMD',
  'SNES',
  'SQL',
  'SSD',
  'SSH',
  'SVG',
  'TCP',
  'TLS',
  'TOML',
  'TUI',
  'TV',
  'UDP',
  'UEFI',
  'UI',
  'UK',
  'UN',
  'URL',
  'USA',
  'USB',
  'UX',
  'VHS',
  'VI',
  'VII',
  'VIII',
  'VM',
  'VPN',
  'VR',
  'VRAM',
  'WASM',
  'WAV',
  'WIFI',
  'WSL',
  'XI',
  'XII',
  'XML',
  'XR',
  'YAML',
  'YTDLP',
]);

const DIGIT_UNIT_SUFFIXES = new Set([
  'ST',
  'ND',
  'RD',
  'TH',
  'S',
  'HR',
  'HRS',
  'HOUR',
  'HOURS',
  'MIN',
  'MINS',
  'SEC',
  'SECS',
  'DAY',
  'DAYS',
  'WK',
  'WKS',
  'MO',
  'MOS',
  'YR',
  'YRS',
  'AM',
  'PM',
]);

// Match Rust's Unicode `char::is_alphabetic` / `char::is_uppercase` / `char::is_numeric`.
const UNICODE_ALNUM_RE = /[\p{Alphabetic}\p{N}]/u;
const UNICODE_LETTER_RE = /\p{Alphabetic}/u;
const UNICODE_UPPER_RE = /\p{Uppercase}/u;
const ASCII_MODEL_TAG_RE = /^[A-Z0-9]{2,8}$/;
const OPENING_GROUP_RE = /[([{"'“‘]/;
const CLAUSE_BREAK_END_RE = /[:?!.|—–]$/;

export function isValidDeArrowVideoId(candidate: string | null | undefined): candidate is string {
  return typeof candidate === 'string' && DEARROW_VIDEO_ID_RE.test(candidate);
}

function formatThumbnailTimestamp(timestamp: number): string | null {
  if (!Number.isFinite(timestamp) || timestamp < 0 || timestamp > MAX_VIDEO_DURATION_SECS) {
    return null;
  }
  const rounded = Math.round(timestamp * 1000) / 1000;
  const normalized = rounded === 0 ? 0 : rounded;
  return normalized.toFixed(3).replace(/0+$/, '').replace(/\.$/, '');
}

export function buildDeArrowThumbnailUrl(
  videoId: string,
  timestamp?: number | null,
): string | null {
  const trimmed = videoId.trim();
  if (!isValidDeArrowVideoId(trimmed)) return null;
  const formattedTs =
    typeof timestamp === 'number' ? formatThumbnailTimestamp(timestamp) : null;
  return formattedTs !== null
    ? `${DEARROW_THUMBNAIL_API_BASE}?videoID=${trimmed}&time=${formattedTs}`
    : `${DEARROW_THUMBNAIL_API_BASE}?videoID=${trimmed}`;
}

function isDigitOrdinalDecadeOrUnit(upperCore: string): boolean {
  let digitEnd = 0;
  while (digitEnd < upperCore.length && upperCore.charCodeAt(digitEnd) >= 48 && upperCore.charCodeAt(digitEnd) <= 57) {
    digitEnd += 1;
  }
  if (digitEnd === 0 || digitEnd === upperCore.length) return false;
  return DIGIT_UNIT_SUFFIXES.has(upperCore.slice(digitEnd));
}

function isPreservedAcronym(upperCore: string): boolean {
  if (PRESERVED_UPPERCASE_WORDS.has(upperCore)) return true;
  if (isDigitOrdinalDecadeOrUnit(upperCore)) return false;
  return (
    ASCII_MODEL_TAG_RE.test(upperCore) &&
    /[0-9]/.test(upperCore) &&
    /[A-Z]/.test(upperCore)
  );
}

function isDottedAcronym(upperCore: string): boolean {
  if (upperCore === 'PH.D') return true;
  if (!upperCore.includes('.')) return false;
  const parts = upperCore.split('.');
  if (parts.length < 2) return false;
  for (const part of parts) {
    const chars = Array.from(part);
    if (chars.length !== 1) return false;
    const ch = chars[0]!;
    if (!UNICODE_LETTER_RE.test(ch) || !UNICODE_UPPER_RE.test(ch)) return false;
  }
  return true;
}

function formatPreservedAcronymOrInflected(upperCore: string): string | null {
  if (upperCore === 'PH.D') return 'Ph.D';
  if (isPreservedAcronym(upperCore) || isDottedAcronym(upperCore)) {
    return upperCore;
  }
  for (const [suffix, apos] of [
    ["'S", "'"],
    ['’S', '’'],
  ] as const) {
    if (upperCore.endsWith(suffix)) {
      const base = upperCore.slice(0, -suffix.length);
      const hasTrailingDot = base.endsWith('.');
      const baseNoDot = hasTrailingDot ? base.slice(0, -1) : base;
      const trailingDot = hasTrailingDot ? '.' : '';
      if (baseNoDot === 'PH.D') {
        return `Ph.D${trailingDot}${apos}s`;
      }
      if (isPreservedAcronym(base) || isDottedAcronym(baseNoDot)) {
        return `${base}${apos}s`;
      }
    }
  }
  if (upperCore.endsWith('S')) {
    const base = upperCore.slice(0, -1);
    if (base.length >= 2 && PRESERVED_UPPERCASE_WORDS.has(base) && !ROMAN_NUMERALS.has(base)) {
      return `${base}s`;
    }
  }
  return null;
}

function isPreservedAcronymOrInflected(upperCore: string): boolean {
  return formatPreservedAcronymOrInflected(upperCore) !== null;
}

function countLetters(text: string): number {
  let count = 0;
  for (const ch of text) {
    if (UNICODE_LETTER_RE.test(ch)) count += 1;
  }
  return count;
}

function isAllCapsWord(core: string): boolean {
  let letters = 0;
  for (const ch of core) {
    if (UNICODE_LETTER_RE.test(ch)) {
      if (!UNICODE_UPPER_RE.test(ch)) return false;
      letters += 1;
    }
  }
  return letters >= 2;
}

function isSingleUppercaseLetterWord(core: string): boolean {
  const chars = Array.from(core);
  return (
    chars.length === 1 &&
    UNICODE_LETTER_RE.test(chars[0]!) &&
    UNICODE_UPPER_RE.test(chars[0]!)
  );
}

function splitTokenAffixes(token: string): [string, string, string] {
  const chars = Array.from(token);
  let start = 0;
  while (start < chars.length && !UNICODE_ALNUM_RE.test(chars[start]!)) {
    start += 1;
  }
  if (start === chars.length) {
    return [token, '', ''];
  }
  let end = chars.length - 1;
  while (end > start && !UNICODE_ALNUM_RE.test(chars[end]!)) {
    end -= 1;
  }
  return [
    chars.slice(0, start).join(''),
    chars.slice(start, end + 1).join(''),
    chars.slice(end + 1).join(''),
  ];
}

function isSubsegmentDelimiter(ch: string): boolean {
  return ch === '-' || ch === '/' || ch === '—' || ch === '–';
}

function splitCoreSubsegments(core: string): Array<[string, string | null]> {
  const parts: Array<[string, string | null]> = [];
  let buf = '';
  for (const ch of core) {
    if (isSubsegmentDelimiter(ch)) {
      parts.push([buf, ch]);
      buf = '';
    } else {
      buf += ch;
    }
  }
  parts.push([buf, null]);
  return parts;
}

export function collapseWhitespaceAndBom(input: string): string {
  return input.replace(/\uFEFF/g, ' ').trim().replace(/\s+/g, ' ');
}

function collapseClickbaitPunctuation(input: string): string {
  const chars = Array.from(input);
  let out = '';
  let idx = 0;
  while (idx < chars.length) {
    const ch = chars[idx]!;
    if (ch === '!' || ch === '?') {
      const start = idx;
      let hasQ = false;
      while (idx < chars.length && (chars[idx] === '!' || chars[idx] === '?')) {
        if (chars[idx] === '?') hasQ = true;
        idx += 1;
      }
      const runLen = idx - start;
      const prevChar = start > 0 ? chars[start - 1] : undefined;
      const nextChar = idx < chars.length ? chars[idx] : undefined;
      const inEmptyParens =
        (prevChar === '(' || prevChar === '[') && (nextChar === ')' || nextChar === ']');
      if (inEmptyParens) {
        out += chars.slice(start, idx).join('');
      } else if (hasQ) {
        out += '?';
      } else if (runLen === 1) {
        out += '!';
      } else if (
        prevChar !== undefined &&
        nextChar !== undefined &&
        UNICODE_ALNUM_RE.test(prevChar) &&
        UNICODE_ALNUM_RE.test(nextChar)
      ) {
        out += ' ';
      }
    } else {
      out += ch;
      idx += 1;
    }
  }
  return collapseWhitespaceAndBom(out);
}

function capitalizeWord(word: string): string {
  const chars = Array.from(word);
  if (chars.length === 0) return '';
  return chars[0]!.toUpperCase() + chars.slice(1).join('').toLowerCase();
}

function formatCoreSegment(segment: string, forceCapitalize: boolean): string {
  if (!segment) return '';
  const upper = segment.toUpperCase();
  const preserved = formatPreservedAcronymOrInflected(upper);
  if (preserved !== null) return preserved;
  const lower = segment.toLowerCase();
  if (!forceCapitalize && TITLE_CASE_MINOR_WORDS.has(lower)) return lower;
  return capitalizeWord(lower);
}

function recaseToken(
  token: string,
  isFirst: boolean,
  isLast: boolean,
  afterBreak: boolean,
  recaseAllParts: boolean,
): string {
  const [prefix, core, suffix] = splitTokenAffixes(token);
  if (!core) return token;
  const startsGroup = OPENING_GROUP_RE.test(prefix);
  const forceFirst = isFirst || isLast || afterBreak || startsGroup;
  const parts = splitCoreSubsegments(core);
  let formattedCore = '';
  let prevDelim: string | null = null;
  for (let partIdx = 0; partIdx < parts.length; partIdx += 1) {
    const [part, delim] = parts[partIdx]!;
    const partShouldRecase =
      recaseAllParts ||
      (countLetters(part) >= 2 &&
        isAllCapsWord(part) &&
        !isPreservedAcronymOrInflected(part.toUpperCase()));
    if (partShouldRecase) {
      const afterSubBreak = prevDelim !== null && isSubsegmentDelimiter(prevDelim);
      const partForceCap = forceFirst || partIdx > 0 || afterSubBreak;
      formattedCore += formatCoreSegment(part, partForceCap);
    } else {
      formattedCore += part;
    }
    if (delim !== null) {
      formattedCore += delim;
    }
    prevDelim = delim;
  }
  return `${prefix}${formattedCore}${suffix}`;
}

function tokenEndsClauseBreak(token: string): boolean {
  const trimmed = token.trim();
  if (trimmed === '-' || trimmed === '—' || trimmed === '–' || trimmed === '|' || trimmed === '/') {
    return true;
  }
  return CLAUSE_BREAK_END_RE.test(trimmed);
}

/**
 * Mirrors `roche_core::dearrow::format_dearrow_fallback_title` so Web and Rust/Android
 * format fallback YouTube titles identically.
 */
export function formatDeArrowFallbackTitle(rawTitle: string): string {
  const collapsed = collapseWhitespaceAndBom(rawTitle);
  if (!collapsed) return '';
  const punctCleaned = collapseClickbaitPunctuation(collapsed);
  if (!punctCleaned) return collapsed;

  const tokens = punctCleaned.split(' ');
  let letterWordCount = 0;
  let allCapsWordCount = 0;
  let singleUpperWordCount = 0;
  let nonAcronymAllCapsCount = 0;
  let hasShoutingWord = false;

  for (const tok of tokens) {
    const [, core] = splitTokenAffixes(tok);
    if (!core) continue;
    for (const [part] of splitCoreSubsegments(core)) {
      const letters = countLetters(part);
      if (letters < 2) {
        if (isSingleUppercaseLetterWord(part)) {
          singleUpperWordCount += 1;
        }
        continue;
      }
      letterWordCount += 1;
      if (isAllCapsWord(part)) {
        allCapsWordCount += 1;
        const preserved = isPreservedAcronymOrInflected(part.toUpperCase());
        if (!preserved) {
          nonAcronymAllCapsCount += 1;
          if (letters >= 4) {
            hasShoutingWord = true;
          }
        }
      }
    }
  }

  const isAllCapsTitle =
    (letterWordCount >= 2 && allCapsWordCount === letterWordCount) ||
    (letterWordCount === 1 &&
      allCapsWordCount === 1 &&
      singleUpperWordCount >= 1 &&
      nonAcronymAllCapsCount >= 1);
  if (!isAllCapsTitle && !hasShoutingWord) {
    return punctCleaned;
  }

  const out: string[] = [];
  let afterBreak = false;
  const lastIdx = tokens.length - 1;

  for (let idx = 0; idx < tokens.length; idx += 1) {
    const tok = tokens[idx]!;
    const [, core] = splitTokenAffixes(tok);
    const shouldRecase =
      isAllCapsTitle ||
      (Boolean(core) &&
        splitCoreSubsegments(core).some(
          ([part]) =>
            countLetters(part) >= 2 &&
            isAllCapsWord(part) &&
            !isPreservedAcronymOrInflected(part.toUpperCase()),
        ));
    out.push(
      shouldRecase ? recaseToken(tok, idx === 0, idx === lastIdx, afterBreak, isAllCapsTitle) : tok,
    );
    afterBreak = tokenEndsClauseBreak(tok);
  }

  return out.join(' ');
}

function defaultYoutubeFallbackThumb(
  videoId: string,
  originalThumbnailUrl: string | null | undefined,
): string | null {
  const trimmed = originalThumbnailUrl?.trim();
  if (trimmed) return trimmed;
  return isValidDeArrowVideoId(videoId)
    ? `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`
    : null;
}

export function resolveDeArrowPresentation(opts: {
  videoId: string;
  originalTitle: string;
  originalThumbnailUrl?: string | null;
  brandingLoaded: boolean;
  branding: DeArrowBranding | null;
  showOriginal: boolean;
}): DeArrowPresentation {
  const trimmedId = opts.videoId.trim();
  const fallbackThumb = isValidDeArrowVideoId(trimmedId)
    ? defaultYoutubeFallbackThumb(trimmedId, opts.originalThumbnailUrl)
    : (opts.originalThumbnailUrl?.trim() || null);

  if (!isValidDeArrowVideoId(trimmedId) || !opts.brandingLoaded) {
    return {
      video_id: trimmedId,
      display_title: opts.originalTitle,
      title_source: 'original',
      primary_thumbnail_url: fallbackThumb,
      fallback_thumbnail_url: null,
      thumbnail_source: 'original',
      has_override: false,
    };
  }

  const branding = opts.branding?.video_id === trimmedId ? opts.branding : null;
  let effectiveTitle = opts.originalTitle;
  let effectiveTitleSource: DeArrowTitleSource = 'original';

  const trimmedCrowdsourcedTitle = branding?.title?.trim() ?? '';
  if (trimmedCrowdsourcedTitle.length > 0) {
    effectiveTitle = trimmedCrowdsourcedTitle;
    effectiveTitleSource = 'crowdsourced';
  } else if (branding?.title_is_original) {
    effectiveTitle = opts.originalTitle;
    effectiveTitleSource = 'original';
  } else {
    const collapsedOriginal = collapseWhitespaceAndBom(opts.originalTitle);
    const formatted = formatDeArrowFallbackTitle(opts.originalTitle);
    if (formatted.length > 0 && formatted !== collapsedOriginal) {
      effectiveTitle = formatted;
      effectiveTitleSource = 'formatted';
    }
  }

  const brandingThumbUrl = branding?.thumbnail_url?.trim() || null;
  let effectivePrimaryThumb: string | null = fallbackThumb;
  let effectiveFallbackThumb: string | null = null;
  let effectiveThumbSource: DeArrowThumbnailSource = 'original';

  if (branding?.thumbnail_is_original) {
    effectivePrimaryThumb = fallbackThumb;
    effectiveFallbackThumb = null;
    effectiveThumbSource = 'original';
  } else if (brandingThumbUrl) {
    effectivePrimaryThumb = brandingThumbUrl;
    effectiveFallbackThumb = fallbackThumb;
    effectiveThumbSource = branding?.thumbnail_is_crowdsourced ? 'crowdsourced' : 'fallback_frame';
  } else {
    effectivePrimaryThumb = buildDeArrowThumbnailUrl(trimmedId, null);
    effectiveFallbackThumb = fallbackThumb;
    effectiveThumbSource = 'fallback_frame';
  }

  const titleChanged =
    effectiveTitleSource !== 'original' && effectiveTitle !== opts.originalTitle;
  const thumbChanged =
    effectiveThumbSource !== 'original' && effectivePrimaryThumb !== null;
  const hasOverride = titleChanged || thumbChanged;

  if (opts.showOriginal) {
    return {
      video_id: trimmedId,
      display_title: opts.originalTitle,
      title_source: 'original',
      primary_thumbnail_url: fallbackThumb,
      fallback_thumbnail_url: null,
      thumbnail_source: 'original',
      has_override: hasOverride,
    };
  }

  return {
    video_id: trimmedId,
    display_title: effectiveTitle,
    title_source: effectiveTitleSource,
    primary_thumbnail_url: effectivePrimaryThumb,
    fallback_thumbnail_url: effectiveFallbackThumb,
    thumbnail_source: effectiveThumbSource,
    has_override: hasOverride,
  };
}
