// Linear-time inline HTML/JATS tag stripper, HTML entity decoder, and currency-safe
// LaTeX `$...$` / `$$...$$` delimiter stripper.
//
// Mirrors `core/src/math.rs` (`strip_inline_math_delimiters`) and `core/src/xml_util.rs`
// (`decode_html_entities`) so client-side plain-text surfaces (document titles, toasts,
// aria-labels, excerpts, favicons, MediaSession, chapters) stay 100% consistent with
// server-rendered `title_html` without ever injecting untrusted HTML.

const MAX_INLINE_MATH_LEN = 240;
const MAX_DISPLAY_MATH_LEN = 2048;
const MAX_INLINE_TAG_BYTES = 1024;
const MAX_ENTITY_SCAN_LEN = 16;

const HTML_ENTITIES: Readonly<Record<string, string>> = {
  // Built-in XML & uppercase aliases
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
  AMP: '&',
  LT: '<',
  GT: '>',
  QUOT: '"',
  // Spacing & directional marks
  nbsp: '\u00A0',
  ensp: '\u2002',
  emsp: '\u2003',
  thinsp: '\u2009',
  hairsp: '\u200A',
  shy: '\u00AD',
  zwnj: '\u200C',
  zwj: '\u200D',
  lrm: '\u200E',
  rlm: '\u200F',
  // Punctuation, dashes, quotes & typographic marks
  mdash: '\u2014',
  ndash: '\u2013',
  hellip: '\u2026',
  lsquo: '\u2018',
  rsquo: '\u2019',
  ldquo: '\u201C',
  rdquo: '\u201D',
  sbquo: '\u201A',
  bdquo: '\u201E',
  laquo: '\u00AB',
  raquo: '\u00BB',
  lsaquo: '\u2039',
  rsaquo: '\u203A',
  bull: '\u2022',
  middot: '\u00B7',
  dagger: '\u2020',
  Dagger: '\u2021',
  permil: '\u2030',
  frasl: '\u2044',
  copy: '\u00A9',
  COPY: '\u00A9',
  reg: '\u00AE',
  REG: '\u00AE',
  trade: '\u2122',
  sect: '\u00A7',
  para: '\u00B6',
  iexcl: '\u00A1',
  iquest: '\u00BF',
  brvbar: '\u00A6',
  ordf: '\u00AA',
  ordm: '\u00BA',
  macr: '\u00AF',
  acute: '\u00B4',
  cedil: '\u00B8',
  uml: '\u00A8',
  oline: '\u203E',
  circ: '\u02C6',
  tilde: '\u02DC',
  // Currency
  euro: '\u20AC',
  pound: '\u00A3',
  yen: '\u00A5',
  cent: '\u00A2',
  curren: '\u00A4',
  // Arrows
  larr: '\u2190',
  uarr: '\u2191',
  rarr: '\u2192',
  darr: '\u2193',
  harr: '\u2194',
  crarr: '\u21B5',
  lArr: '\u21D0',
  uArr: '\u21D1',
  rArr: '\u21D2',
  dArr: '\u21D3',
  hArr: '\u21D4',
  // Scientific, fractions, superscripts & mathematical operators
  deg: '\u00B0',
  plusmn: '\u00B1',
  sup1: '\u00B9',
  sup2: '\u00B2',
  sup3: '\u00B3',
  micro: '\u00B5',
  times: '\u00D7',
  divide: '\u00F7',
  frac12: '\u00BD',
  frac14: '\u00BC',
  frac34: '\u00BE',
  prime: '\u2032',
  Prime: '\u2033',
  minus: '\u2212',
  le: '\u2264',
  ge: '\u2265',
  ne: '\u2260',
  approx: '\u2248',
  asymp: '\u2248',
  equiv: '\u2261',
  infin: '\u221E',
  sum: '\u2211',
  prod: '\u220F',
  radic: '\u221A',
  int: '\u222B',
  part: '\u2202',
  nabla: '\u2207',
  forall: '\u2200',
  exist: '\u2203',
  empty: '\u2205',
  isin: '\u2208',
  notin: '\u2209',
  ni: '\u220B',
  cap: '\u2229',
  cup: '\u222A',
  sub: '\u2282',
  sup: '\u2283',
  nsub: '\u2284',
  sube: '\u2286',
  supe: '\u2287',
  oplus: '\u2295',
  otimes: '\u2297',
  perp: '\u22A5',
  sdot: '\u22C5',
  lowast: '\u2217',
  and: '\u2227',
  or: '\u2228',
  not: '\u00AC',
  sim: '\u223C',
  cong: '\u2245',
  prop: '\u221D',
  ang: '\u2220',
  there4: '\u2234',
  alefsym: '\u2135',
  weierp: '\u2118',
  image: '\u2111',
  real: '\u211C',
  lceil: '\u2308',
  rceil: '\u2309',
  lfloor: '\u230A',
  rfloor: '\u230B',
  lang: '\u27E8',
  rang: '\u27E9',
  loz: '\u25CA',
  spades: '\u2660',
  clubs: '\u2663',
  hearts: '\u2665',
  diams: '\u2666',
  // Greek uppercase
  Alpha: '\u0391',
  Beta: '\u0392',
  Gamma: '\u0393',
  Delta: '\u0394',
  Epsilon: '\u0395',
  Zeta: '\u0396',
  Eta: '\u0397',
  Theta: '\u0398',
  Iota: '\u0399',
  Kappa: '\u039A',
  Lambda: '\u039B',
  Mu: '\u039C',
  Nu: '\u039D',
  Xi: '\u039E',
  Omicron: '\u039F',
  Pi: '\u03A0',
  Rho: '\u03A1',
  Sigma: '\u03A3',
  Tau: '\u03A4',
  Upsilon: '\u03A5',
  Phi: '\u03A6',
  Chi: '\u03A7',
  Psi: '\u03A8',
  Omega: '\u03A9',
  // Greek lowercase & variants
  alpha: '\u03B1',
  beta: '\u03B2',
  gamma: '\u03B3',
  delta: '\u03B4',
  epsilon: '\u03B5',
  zeta: '\u03B6',
  eta: '\u03B7',
  theta: '\u03B8',
  iota: '\u03B9',
  kappa: '\u03BA',
  lambda: '\u03BB',
  mu: '\u03BC',
  nu: '\u03BD',
  xi: '\u03BE',
  omicron: '\u03BF',
  pi: '\u03C0',
  rho: '\u03C1',
  sigmaf: '\u03C2',
  sigma: '\u03C3',
  tau: '\u03C4',
  upsilon: '\u03C5',
  phi: '\u03C6',
  chi: '\u03C7',
  psi: '\u03C8',
  omega: '\u03C9',
  thetasym: '\u03D1',
  upsih: '\u03D2',
  piv: '\u03D6',
  // Latin-1 & Latin-Extended uppercase
  Agrave: '\u00C0',
  Aacute: '\u00C1',
  Acirc: '\u00C2',
  Atilde: '\u00C3',
  Auml: '\u00C4',
  Aring: '\u00C5',
  AElig: '\u00C6',
  Ccedil: '\u00C7',
  Egrave: '\u00C8',
  Eacute: '\u00C9',
  Ecirc: '\u00CA',
  Euml: '\u00CB',
  Igrave: '\u00CC',
  Iacute: '\u00CD',
  Icirc: '\u00CE',
  Iuml: '\u00CF',
  ETH: '\u00D0',
  Ntilde: '\u00D1',
  Ograve: '\u00D2',
  Oacute: '\u00D3',
  Ocirc: '\u00D4',
  Otilde: '\u00D5',
  Ouml: '\u00D6',
  Oslash: '\u00D8',
  Ugrave: '\u00D9',
  Uacute: '\u00DA',
  Ucirc: '\u00DB',
  Uuml: '\u00DC',
  Yacute: '\u00DD',
  THORN: '\u00DE',
  OElig: '\u0152',
  Scaron: '\u0160',
  Yuml: '\u0178',
  // Latin-1 & Latin-Extended lowercase
  szlig: '\u00DF',
  agrave: '\u00E0',
  aacute: '\u00E1',
  acirc: '\u00E2',
  atilde: '\u00E3',
  auml: '\u00E4',
  aring: '\u00E5',
  aelig: '\u00E6',
  ccedil: '\u00E7',
  egrave: '\u00E8',
  eacute: '\u00E9',
  ecirc: '\u00EA',
  euml: '\u00EB',
  igrave: '\u00EC',
  iacute: '\u00ED',
  icirc: '\u00EE',
  iuml: '\u00EF',
  eth: '\u00F0',
  ntilde: '\u00F1',
  ograve: '\u00F2',
  oacute: '\u00F3',
  ocirc: '\u00F4',
  otilde: '\u00F5',
  ouml: '\u00F6',
  oslash: '\u00F8',
  ugrave: '\u00F9',
  uacute: '\u00FA',
  ucirc: '\u00FB',
  uuml: '\u00FC',
  yacute: '\u00FD',
  thorn: '\u00FE',
  yuml: '\u00FF',
  oelig: '\u0153',
  scaron: '\u0161',
  fnof: '\u0192',
};

type KnownTagKind =
  | 'format'
  | 'drop_content'
  | 'void_space'
  | 'void_silent'
  | 'void_require_attr_or_slash'
  | 'block_strip'
  | 'inline_strip';

type OpenTagAttrs = 'none' | 'bare_only' | 'has_valued';

interface ParsedOpenTag {
  localLower: string;
  kind: KnownTagKind;
  attrs: OpenTagAttrs;
  selfClosing: boolean;
  hasNsPrefix: boolean;
  isAllLowercase: boolean;
  endIdx: number;
}

interface ParsedCloseTag {
  localLower: string;
  kind: KnownTagKind;
  endIdx: number;
}

const KNOWN_TAG_KINDS: ReadonlyMap<string, KnownTagKind> = new Map<string, KnownTagKind>([
  // Format
  ['i', 'format'],
  ['em', 'format'],
  ['cite', 'format'],
  ['italic', 'format'],
  ['b', 'format'],
  ['strong', 'format'],
  ['bold', 'format'],
  ['sub', 'format'],
  ['sup', 'format'],
  // DropContent
  ['script', 'drop_content'],
  ['style', 'drop_content'],
  ['noscript', 'drop_content'],
  ['template', 'drop_content'],
  ['svg', 'drop_content'],
  ['iframe', 'drop_content'],
  ['object', 'drop_content'],
  ['embed', 'drop_content'],
  ['noembed', 'drop_content'],
  ['noframes', 'drop_content'],
  ['xmp', 'drop_content'],
  ['textarea', 'drop_content'],
  ['annotation', 'drop_content'],
  ['annotation-xml', 'drop_content'],
  // VoidSpace
  ['br', 'void_space'],
  ['hr', 'void_space'],
  // VoidSilent
  ['wbr', 'void_silent'],
  // VoidRequireAttrOrSlash
  ['img', 'void_require_attr_or_slash'],
  ['meta', 'void_require_attr_or_slash'],
  ['link', 'void_require_attr_or_slash'],
  ['input', 'void_require_attr_or_slash'],
  ['source', 'void_require_attr_or_slash'],
  ['col', 'void_require_attr_or_slash'],
  ['area', 'void_require_attr_or_slash'],
  ['base', 'void_require_attr_or_slash'],
  ['param', 'void_require_attr_or_slash'],
  ['track', 'void_require_attr_or_slash'],
  // BlockStrip
  ['p', 'block_strip'],
  ['div', 'block_strip'],
  ['h1', 'block_strip'],
  ['h2', 'block_strip'],
  ['h3', 'block_strip'],
  ['h4', 'block_strip'],
  ['h5', 'block_strip'],
  ['h6', 'block_strip'],
  ['li', 'block_strip'],
  ['ul', 'block_strip'],
  ['ol', 'block_strip'],
  ['blockquote', 'block_strip'],
  ['pre', 'block_strip'],
  ['table', 'block_strip'],
  ['thead', 'block_strip'],
  ['tbody', 'block_strip'],
  ['tfoot', 'block_strip'],
  ['tr', 'block_strip'],
  ['td', 'block_strip'],
  ['th', 'block_strip'],
  ['dl', 'block_strip'],
  ['dt', 'block_strip'],
  ['dd', 'block_strip'],
  ['section', 'block_strip'],
  ['article', 'block_strip'],
  ['header', 'block_strip'],
  ['footer', 'block_strip'],
  ['aside', 'block_strip'],
  ['main', 'block_strip'],
  ['nav', 'block_strip'],
  ['figure', 'block_strip'],
  ['figcaption', 'block_strip'],
  ['address', 'block_strip'],
  ['details', 'block_strip'],
  ['summary', 'block_strip'],
  ['caption', 'block_strip'],
  ['center', 'block_strip'],
  ['form', 'block_strip'],
  ['hgroup', 'block_strip'],
  ['title', 'block_strip'],
  ['sec', 'block_strip'],
  ['abstract', 'block_strip'],
  // InlineStrip
  ['span', 'inline_strip'],
  ['a', 'inline_strip'],
  ['font', 'inline_strip'],
  ['small', 'inline_strip'],
  ['big', 'inline_strip'],
  ['mark', 'inline_strip'],
  ['code', 'inline_strip'],
  ['kbd', 'inline_strip'],
  ['samp', 'inline_strip'],
  ['var', 'inline_strip'],
  ['abbr', 'inline_strip'],
  ['acronym', 'inline_strip'],
  ['time', 'inline_strip'],
  ['u', 'inline_strip'],
  ['s', 'inline_strip'],
  ['strike', 'inline_strip'],
  ['del', 'inline_strip'],
  ['ins', 'inline_strip'],
  ['q', 'inline_strip'],
  ['bdi', 'inline_strip'],
  ['bdo', 'inline_strip'],
  ['data', 'inline_strip'],
  ['dfn', 'inline_strip'],
  ['label', 'inline_strip'],
  ['ruby', 'inline_strip'],
  ['rb', 'inline_strip'],
  ['rt', 'inline_strip'],
  ['rp', 'inline_strip'],
  ['rtc', 'inline_strip'],
  ['tt', 'inline_strip'],
  ['button', 'inline_strip'],
  ['select', 'inline_strip'],
  ['option', 'inline_strip'],
  ['audio', 'inline_strip'],
  ['video', 'inline_strip'],
  ['picture', 'inline_strip'],
  ['map', 'inline_strip'],
  ['meter', 'inline_strip'],
  ['progress', 'inline_strip'],
  ['output', 'inline_strip'],
  ['slot', 'inline_strip'],
  ['sc', 'inline_strip'],
  ['scp', 'inline_strip'],
  ['monospace', 'inline_strip'],
  ['underline', 'inline_strip'],
  ['overline', 'inline_strip'],
  ['roman', 'inline_strip'],
  ['sans-serif', 'inline_strip'],
  ['styled-content', 'inline_strip'],
  ['named-content', 'inline_strip'],
  ['ext-link', 'inline_strip'],
  ['xref', 'inline_strip'],
  ['uri', 'inline_strip'],
  ['inline-formula', 'inline_strip'],
  ['tex-math', 'inline_strip'],
  ['alternatives', 'inline_strip'],
  ['fn', 'inline_strip'],
  ['email', 'inline_strip'],
  ['abbrev', 'inline_strip'],
  ['math', 'inline_strip'],
  ['mrow', 'inline_strip'],
  ['mi', 'inline_strip'],
  ['mn', 'inline_strip'],
  ['mo', 'inline_strip'],
  ['mtext', 'inline_strip'],
  ['mspace', 'inline_strip'],
  ['msup', 'inline_strip'],
  ['msub', 'inline_strip'],
  ['msubsup', 'inline_strip'],
  ['mfrac', 'inline_strip'],
  ['msqrt', 'inline_strip'],
  ['mroot', 'inline_strip'],
  ['mover', 'inline_strip'],
  ['munder', 'inline_strip'],
  ['munderover', 'inline_strip'],
  ['mstyle', 'inline_strip'],
  ['mpadded', 'inline_strip'],
  ['semantics', 'inline_strip'],
  ['mtable', 'inline_strip'],
  ['mtr', 'inline_strip'],
  ['mtd', 'inline_strip'],
]);

const KNOWN_NS_PREFIXES = new Set(['jats', 'xhtml', 'html', 'mml']);
const CURRENCY_CONNECTORS = [
  ' and ',
  ' or ',
  ' to ',
  ' per ',
  ' for ',
  ' million',
  ' billion',
  ' thousand',
];

function isAsciiAlpha(code: number): boolean {
  return (code >= 65 && code <= 90) || (code >= 97 && code <= 122);
}

function isAsciiDigit(code: number): boolean {
  return code >= 48 && code <= 57;
}

function isAsciiAlnum(code: number): boolean {
  return isAsciiAlpha(code) || isAsciiDigit(code);
}

function isAsciiWhitespace(code: number): boolean {
  return code === 32 || code === 9 || code === 10 || code === 12 || code === 13;
}

function indexOfEntitySemicolon(text: string, start: number, end: number): number {
  for (let i = start; i < end; i += 1) {
    const c = text.charCodeAt(i);
    if (c === 59 /* ';' */) {
      return i;
    }
    if (c === 38 /* '&' */) {
      return -1;
    }
  }
  return -1;
}

function parseNumericEntityCode(body: string): number | null {
  let code: number;
  if (body.startsWith('x') || body.startsWith('X')) {
    const hex = body.slice(1);
    if (hex.length === 0 || !/^[0-9a-fA-F]+$/.test(hex)) {
      return null;
    }
    const trimmed = hex.replace(/^0+/, '');
    if (trimmed.length === 0 || trimmed.length > 6) {
      return null;
    }
    code = Number.parseInt(trimmed, 16);
  } else {
    if (body.length === 0 || !/^[0-9]+$/.test(body)) {
      return null;
    }
    const trimmed = body.replace(/^0+/, '');
    if (trimmed.length === 0 || trimmed.length > 7) {
      return null;
    }
    code = Number.parseInt(trimmed, 10);
  }
  if (code <= 0 || code > 0x10ffff || (code >= 0xd800 && code <= 0xdfff)) {
    return null;
  }
  return code;
}

function resolveEntityName(name: string): string | null {
  if (Object.prototype.hasOwnProperty.call(HTML_ENTITIES, name)) {
    return HTML_ENTITIES[name] ?? null;
  }
  if (name.startsWith('#')) {
    const code = parseNumericEntityCode(name.slice(1));
    return code === null ? null : String.fromCodePoint(code);
  }
  return null;
}

/**
 * Decodes XML built-in entities, common HTML named entities, and strict decimal/hex numeric
 * character references in a single linear-time pass. Unrecognized entities, NUL (`&#0;`),
 * surrogates, and malformed numeric references are left untouched.
 */
export function decodeHtmlEntities(input: string): string {
  if (!input.includes('&')) {
    return input;
  }
  let out = '';
  let cursor = 0;
  while (cursor < input.length) {
    const amp = input.indexOf('&', cursor);
    if (amp === -1) {
      out += input.slice(cursor);
      break;
    }
    out += input.slice(cursor, amp);
    const afterAmp = amp + 1;
    const searchEnd = Math.min(afterAmp + MAX_ENTITY_SCAN_LEN, input.length);
    const semi = indexOfEntitySemicolon(input, afterAmp, searchEnd);
    if (semi > afterAmp) {
      const entityName = input.slice(afterAmp, semi);
      const decoded = resolveEntityName(entityName);
      if (decoded !== null) {
        out += decoded;
        cursor = semi + 1;
        continue;
      }
    }
    out += '&';
    cursor = afterAmp;
  }
  return out;
}

function stripKnownNsPrefix(rawName: string): { local: string; hasNsPrefix: boolean } {
  const colonIdx = rawName.indexOf(':');
  if (colonIdx > 0 && colonIdx < rawName.length - 1) {
    const prefix = rawName.slice(0, colonIdx).toLowerCase();
    if (KNOWN_NS_PREFIXES.has(prefix)) {
      return { local: rawName.slice(colonIdx + 1), hasNsPrefix: true };
    }
  }
  return { local: rawName, hasNsPrefix: false };
}

function parseTagNameEnd(text: string, start: number): number | null {
  if (start >= text.length || !isAsciiAlpha(text.charCodeAt(start))) {
    return null;
  }
  let i = start + 1;
  let sawColon = false;
  while (i < text.length) {
    const c = text.charCodeAt(i);
    if (isAsciiAlnum(c) || c === 45 /* '-' */) {
      i += 1;
    } else if (c === 58 /* ':' */ && !sawColon) {
      sawColon = true;
      i += 1;
      if (i >= text.length || !isAsciiAlpha(text.charCodeAt(i))) {
        return null;
      }
      i += 1;
    } else {
      break;
    }
  }
  return i;
}

function parseCloseTag(text: string, start: number): ParsedCloseTag | null {
  if (
    start + 2 >= text.length ||
    text.charCodeAt(start) !== 60 /* '<' */ ||
    text.charCodeAt(start + 1) !== 47 /* '/' */
  ) {
    return null;
  }
  const nameEnd = parseTagNameEnd(text, start + 2);
  if (nameEnd === null) return null;
  const rawName = text.slice(start + 2, nameEnd);
  const { local } = stripKnownNsPrefix(rawName);
  const localLower = local.toLowerCase();
  const kind = KNOWN_TAG_KINDS.get(localLower);
  if (!kind) return null;

  let i = nameEnd;
  const limit = Math.min(start + MAX_INLINE_TAG_BYTES, text.length);
  while (i < limit && isAsciiWhitespace(text.charCodeAt(i))) {
    i += 1;
  }
  if (i < text.length && text.charCodeAt(i) === 62 /* '>' */) {
    return { localLower, kind, endIdx: i + 1 };
  }
  return null;
}

function scanAttrValue(
  text: string,
  start: number,
  maxEnd: number,
): { valueEnd: number | null; scannedEnd: number } {
  const first = text.charCodeAt(start);
  if (first === 34 /* '"' */ || first === 39 /* "'" */) {
    for (let i = start + 1; i < maxEnd; i += 1) {
      if (text.charCodeAt(i) === first) {
        return { valueEnd: i + 1, scannedEnd: i + 1 };
      }
    }
    return { valueEnd: null, scannedEnd: maxEnd };
  }
  let i = start;
  while (i < maxEnd) {
    const c = text.charCodeAt(i);
    if (isAsciiWhitespace(c) || c === 62 /* '>' */) {
      break;
    }
    if (c === 47 /* '/' */ && i + 1 < text.length && text.charCodeAt(i + 1) === 62 /* '>' */) {
      break;
    }
    if (c === 60 || c === 34 || c === 39 || c === 96 || c === 61) {
      return { valueEnd: null, scannedEnd: i + 1 };
    }
    i += 1;
  }
  return { valueEnd: i === start ? null : i, scannedEnd: i };
}

function scanOpenTagAttrs(
  text: string,
  nameEnd: number,
  maxEnd: number,
  budget: { remaining: number },
): { attrs: OpenTagAttrs; selfClosing: boolean; endIdx: number } | null {
  let i = nameEnd;
  let attrs: OpenTagAttrs = 'none';
  while (i < maxEnd) {
    while (i < maxEnd && isAsciiWhitespace(text.charCodeAt(i))) {
      i += 1;
    }
    if (i >= maxEnd) break;
    const c = text.charCodeAt(i);
    if (c === 62 /* '>' */) {
      budget.remaining = Math.max(0, budget.remaining - (i - nameEnd));
      return { attrs, selfClosing: false, endIdx: i + 1 };
    }
    if (c === 47 /* '/' */ && i + 1 < text.length && text.charCodeAt(i + 1) === 62 /* '>' */) {
      budget.remaining = Math.max(0, budget.remaining - (i + 1 - nameEnd));
      return { attrs, selfClosing: true, endIdx: i + 2 };
    }
    if (!(isAsciiAlpha(c) || c === 95 /* '_' */ || c === 58 /* ':' */)) {
      budget.remaining = Math.max(0, budget.remaining - (i + 1 - nameEnd));
      return null;
    }
    if (attrs === 'none') {
      attrs = 'bare_only';
    }
    i += 1;
    while (i < maxEnd) {
      const ac = text.charCodeAt(i);
      if (isAsciiAlnum(ac) || ac === 45 || ac === 95 || ac === 58 || ac === 46) {
        i += 1;
      } else {
        break;
      }
    }
    const afterAttrName = i;
    while (i < maxEnd && isAsciiWhitespace(text.charCodeAt(i))) {
      i += 1;
    }
    if (i < maxEnd && text.charCodeAt(i) === 61 /* '=' */) {
      attrs = 'has_valued';
      i += 1;
      while (i < maxEnd && isAsciiWhitespace(text.charCodeAt(i))) {
        i += 1;
      }
      if (i >= maxEnd) break;
      const { valueEnd, scannedEnd } = scanAttrValue(text, i, maxEnd);
      if (valueEnd === null) {
        budget.remaining = Math.max(0, budget.remaining - Math.max(0, scannedEnd - nameEnd));
        return null;
      }
      i = valueEnd;
    } else if (
      i === afterAttrName &&
      i < maxEnd &&
      text.charCodeAt(i) !== 62 &&
      text.charCodeAt(i) !== 47
    ) {
      budget.remaining = Math.max(0, budget.remaining - (i + 1 - nameEnd));
      return null;
    }
  }
  budget.remaining = Math.max(0, budget.remaining - Math.max(0, i - nameEnd));
  return null;
}

function parseOpenTag(
  text: string,
  start: number,
  budget: { remaining: number },
): ParsedOpenTag | null {
  if (start >= text.length || text.charCodeAt(start) !== 60 /* '<' */) {
    return null;
  }
  const nameEnd = parseTagNameEnd(text, start + 1);
  if (nameEnd === null || nameEnd >= text.length) return null;

  const rawName = text.slice(start + 1, nameEnd);
  const { local, hasNsPrefix } = stripKnownNsPrefix(rawName);
  const localLower = local.toLowerCase();
  const isAllLowercase = local === localLower;
  const kind = KNOWN_TAG_KINDS.get(localLower);
  if (!kind) return null;

  const next = text.charCodeAt(nameEnd);
  if (next === 62 /* '>' */) {
    return {
      localLower,
      kind,
      attrs: 'none',
      selfClosing: false,
      hasNsPrefix,
      isAllLowercase,
      endIdx: nameEnd + 1,
    };
  }
  if (next === 47 /* '/' */ && nameEnd + 1 < text.length && text.charCodeAt(nameEnd + 1) === 62) {
    return {
      localLower,
      kind,
      attrs: 'none',
      selfClosing: true,
      hasNsPrefix,
      isAllLowercase,
      endIdx: nameEnd + 2,
    };
  }
  if (isAsciiWhitespace(next) && budget.remaining > 0) {
    const maxEnd = Math.min(
      start + MAX_INLINE_TAG_BYTES,
      text.length,
      nameEnd + budget.remaining,
    );
    const scanned = scanOpenTagAttrs(text, nameEnd, maxEnd, budget);
    if (!scanned) return null;
    return {
      localLower,
      kind,
      attrs: scanned.attrs,
      selfClosing: scanned.selfClosing,
      hasNsPrefix,
      isAllLowercase,
      endIdx: scanned.endIdx,
    };
  }
  return null;
}

function collectLastClosePositions(text: string): Map<string, number> {
  const positions = new Map<string, number>();
  let cursor = 0;
  while (cursor < text.length) {
    const pos = text.indexOf('</', cursor);
    if (pos === -1) break;
    const close = parseCloseTag(text, pos);
    if (close) {
      positions.set(close.localLower, pos);
      cursor = close.endIdx;
    } else {
      cursor = pos + 2;
    }
  }
  return positions;
}

function findNextCloseTagEnd(text: string, start: number, targetLocalLower: string): number | null {
  let cursor = start;
  while (cursor < text.length) {
    const pos = text.indexOf('</', cursor);
    if (pos === -1) break;
    const close = parseCloseTag(text, pos);
    if (close && close.localLower === targetLocalLower) {
      return close.endIdx;
    }
    cursor = pos + 2;
  }
  return null;
}

function isPrecededByIdentChar(text: string, idx: number): boolean {
  if (idx <= 0) return false;
  const c = text.charCodeAt(idx - 1);
  return isAsciiAlnum(c) || c === 95 /* '_' */ || c === 58 /* ':' */;
}

function isFollowedByAlnum(text: string, idx: number): boolean {
  if (idx >= text.length) return false;
  const cp = text.codePointAt(idx);
  if (cp === undefined) return false;
  return /[\p{L}\p{N}]/u.test(String.fromCodePoint(cp));
}

function shouldAcceptOpenTag(
  text: string,
  start: number,
  tag: ParsedOpenTag,
  lastClose: Map<string, number>,
): boolean {
  const closePos = lastClose.get(tag.localLower);
  const hasClose = closePos !== undefined && closePos > start;
  if (tag.attrs === 'bare_only' && !hasClose && !tag.selfClosing) {
    return false;
  }
  const hasValuedAttr = tag.attrs === 'has_valued';
  switch (tag.kind) {
    case 'void_space':
    case 'void_silent':
      return true;
    case 'void_require_attr_or_slash':
      return hasValuedAttr || tag.selfClosing || tag.hasNsPrefix;
    case 'drop_content':
      return tag.selfClosing || hasClose;
    case 'format':
      return (
        tag.selfClosing ||
        hasClose ||
        hasValuedAttr ||
        tag.hasNsPrefix ||
        tag.localLower === 'italic' ||
        tag.localLower === 'bold' ||
        (tag.isAllLowercase &&
          !isPrecededByIdentChar(text, start) &&
          isFollowedByAlnum(text, tag.endIdx))
      );
    case 'block_strip':
      return (
        tag.selfClosing ||
        hasClose ||
        hasValuedAttr ||
        tag.hasNsPrefix ||
        (tag.isAllLowercase &&
          !isPrecededByIdentChar(text, start) &&
          isFollowedByAlnum(text, tag.endIdx))
      );
    case 'inline_strip':
      return tag.selfClosing || hasClose || hasValuedAttr || tag.hasNsPrefix;
  }
}

function isEscapedDollar(text: string, dollarIdx: number, minIdx: number): boolean {
  let backslashes = 0;
  let pos = dollarIdx;
  while (pos > minIdx && text.charCodeAt(pos - 1) === 92 /* '\\' */) {
    backslashes += 1;
    pos -= 1;
  }
  return backslashes % 2 === 1;
}

function unescapeEscapedDollars(raw: string): string {
  if (!raw.includes('\\$')) {
    return raw;
  }
  let out = '';
  let chunkStart = 0;
  let i = 0;
  while (i < raw.length) {
    if (raw.charCodeAt(i) === 36 /* '$' */ && isEscapedDollar(raw, i, chunkStart)) {
      out += raw.slice(chunkStart, i - 1);
      out += '$';
      i += 1;
      chunkStart = i;
    } else {
      i += 1;
    }
  }
  if (chunkStart < raw.length) {
    out += raw.slice(chunkStart);
  }
  return out;
}

function decodeLeafText(raw: string): string {
  const unescaped = unescapeEscapedDollars(raw);
  if (!unescaped.includes('&')) {
    return unescaped;
  }
  return decodeHtmlEntities(unescaped);
}

function looksLikeCurrencySpan(inner: string): boolean {
  const trimmed = inner.trim();
  if (!trimmed) return true;
  if (!isAsciiDigit(trimmed.charCodeAt(0))) {
    return false;
  }
  const lower = trimmed.toLowerCase();
  return CURRENCY_CONNECTORS.some((word) => lower.includes(word));
}

function findDisplayMathEnd(text: string, start: number): number | null {
  const limit = Math.min(text.length, start + MAX_DISPLAY_MATH_LEN);
  let i = start;
  while (i + 1 < limit) {
    if (
      text.charCodeAt(i) === 36 &&
      text.charCodeAt(i + 1) === 36 &&
      !isEscapedDollar(text, i, start)
    ) {
      return text.slice(start, i).trim().length > 0 ? i : null;
    }
    i += 1;
  }
  return null;
}

function findInlineMathEnd(text: string, start: number): number | null {
  if (start >= text.length) return null;
  const first = text.charCodeAt(start);
  if (isAsciiWhitespace(first) || first === 36 /* '$' */) {
    return null;
  }
  const limit = Math.min(text.length, start + MAX_INLINE_MATH_LEN);
  let i = start;
  while (i < limit) {
    const c = text.charCodeAt(i);
    if (c === 10 /* '\n' */ || c === 13 /* '\r' */) {
      return null;
    }
    if (c === 36 /* '$' */ && !isEscapedDollar(text, i, start)) {
      if (i === start || isAsciiWhitespace(text.charCodeAt(i - 1))) {
        return null;
      }
      if (i + 1 < text.length && isAsciiDigit(text.charCodeAt(i + 1))) {
        return null;
      }
      const inner = text.slice(start, i);
      if (looksLikeCurrencySpan(inner)) {
        return null;
      }
      return i;
    }
    i += 1;
  }
  return null;
}

/**
 * Strips known HTML/JATS tags, HTML comments, `<script>`/`<style>` blocks, and inline/display
 * `$...$` / `$$...$$` math delimiters into plain Unicode text while decoding HTML entities and
 * preserving non-HTML angle brackets (`Vec<T>`, `x < y && z > w`) and currency (`$5 and $10`).
 */
export function stripMathDelimiters(text: string): string {
  if (!text || !/[$<&]/.test(text)) {
    return text;
  }

  const hasLt = text.includes('<');
  const hasDollar = text.includes('$');
  if (!hasLt && !hasDollar) {
    return decodeLeafText(text);
  }

  const lastClose =
    hasLt && text.includes('</') ? collectLastClosePositions(text) : new Map<string, number>();
  const lastGt = hasLt ? text.lastIndexOf('>') : -1;
  const budget = { remaining: Math.max(text.length * 2, 2048) };

  let out = '';
  let started = false;
  let pendingSpace = false;
  let lastEndedWs = false;

  const pushSpaceBoundary = (): void => {
    if (started && !lastEndedWs) {
      pendingSpace = true;
    }
  };

  const emitChunk = (chunk: string): void => {
    if (!chunk) return;
    const startsWs = /^\s/.test(chunk);
    const endsWs = /\s$/.test(chunk);
    if (pendingSpace) {
      pendingSpace = false;
      if (started && !lastEndedWs && !startsWs) {
        out += ' ';
      }
    }
    out += chunk;
    started = true;
    lastEndedWs = endsWs;
  };

  const emitPlain = (raw: string): void => {
    if (!raw) return;
    emitChunk(decodeLeafText(raw));
  };

  let i = 0;
  let plainStart = 0;

  while (i < text.length) {
    const c = text.charCodeAt(i);

    if (c === 36 /* '$' */) {
      if (isEscapedDollar(text, i, plainStart)) {
        i += 1;
        continue;
      }
      const isDisplay = i + 1 < text.length && text.charCodeAt(i + 1) === 36;
      const exprStart = isDisplay ? i + 2 : i + 1;
      const exprEnd = isDisplay
        ? findDisplayMathEnd(text, exprStart)
        : findInlineMathEnd(text, exprStart);
      if (exprEnd !== null) {
        emitPlain(text.slice(plainStart, i));
        emitChunk(text.slice(exprStart, exprEnd).trim());
        const nextIdx = isDisplay ? exprEnd + 2 : exprEnd + 1;
        i = nextIdx;
        plainStart = nextIdx;
      } else {
        i += isDisplay ? 2 : 1;
      }
      continue;
    }

    if (c === 60 /* '<' */ && lastGt > i) {
      if (text.startsWith('<!--', i)) {
        emitPlain(text.slice(plainStart, i));
        const closeComment = text.indexOf('-->', i + 4);
        const nextIdx = closeComment === -1 ? text.length : closeComment + 3;
        i = nextIdx;
        plainStart = nextIdx;
        continue;
      }
      if (i + 1 < text.length && text.charCodeAt(i + 1) === 47 /* '/' */) {
        const close = parseCloseTag(text, i);
        if (close) {
          emitPlain(text.slice(plainStart, i));
          if (close.kind === 'block_strip') {
            pushSpaceBoundary();
          }
          i = close.endIdx;
          plainStart = close.endIdx;
          continue;
        }
      }
      const open = parseOpenTag(text, i, budget);
      if (open && shouldAcceptOpenTag(text, i, open, lastClose)) {
        emitPlain(text.slice(plainStart, i));
        let nextIdx = open.endIdx;
        if (open.kind === 'drop_content') {
          if (!open.selfClosing) {
            nextIdx = findNextCloseTagEnd(text, open.endIdx, open.localLower) ?? open.endIdx;
          }
        } else if (open.kind === 'void_space' || open.kind === 'block_strip') {
          pushSpaceBoundary();
        }
        i = nextIdx;
        plainStart = nextIdx;
        continue;
      }
    }

    i += 1;
  }

  emitPlain(text.slice(plainStart));
  return out;
}
