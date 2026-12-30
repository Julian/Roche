function decodeBytesForOutlineScan(bytes: Uint8Array): string {
  let encoding: 'utf-8' | 'utf-16le' | 'utf-16be' = 'utf-8';
  if (bytes.length >= 2 && bytes[0] === 0xff && bytes[1] === 0xfe) {
    encoding = 'utf-16le';
  } else if (bytes.length >= 2 && bytes[0] === 0xfe && bytes[1] === 0xff) {
    encoding = 'utf-16be';
  } else if (
    bytes.length >= 4 &&
    bytes[0] !== 0 &&
    bytes[1] === 0 &&
    bytes[2] !== 0 &&
    bytes[3] === 0
  ) {
    // Mirrors `core/src/http_body.rs::decode_xml_or_text_owned` BOM-less UTF-16LE sniff
    encoding = 'utf-16le';
  } else if (
    bytes.length >= 4 &&
    bytes[0] === 0 &&
    bytes[1] !== 0 &&
    bytes[2] === 0 &&
    bytes[3] !== 0
  ) {
    // Mirrors `core/src/http_body.rs::decode_xml_or_text_owned` BOM-less UTF-16BE sniff
    encoding = 'utf-16be';
  }

  try {
    return new TextDecoder(encoding, { fatal: false }).decode(bytes);
  } catch {
    // Fallback for runtimes lacking utf-16be TextDecoder support: ASCII-level scan
    let out = '';
    for (let i = 0; i < bytes.length; i += 1) {
      const code = bytes[i]!;
      if (code !== 0) out += String.fromCharCode(code);
    }
    return out;
  }
}

function isXmlWhitespace(code: number): boolean {
  return code === 0x20 || code === 0x09 || code === 0x0a || code === 0x0d;
}

function isXmlNameChar(code: number): boolean {
  return (
    (code >= 0x41 && code <= 0x5a) || // A-Z
    (code >= 0x61 && code <= 0x7a) || // a-z
    (code >= 0x30 && code <= 0x39) || // 0-9
    code === 0x5f || // _
    code === 0x2d || // -
    code === 0x2e || // .
    code === 0x3a // :
  );
}

function localNameIsOutline(tagName: string): boolean {
  const colonIdx = tagName.lastIndexOf(':');
  const local = colonIdx === -1 ? tagName : tagName.slice(colonIdx + 1);
  return local.toLowerCase() === 'outline';
}

function scanOpmlForOutlineXmlUrl(text: string): boolean {
  const len = text.length;
  let pos = 0;

  while (pos < len) {
    const lt = text.indexOf('<', pos);
    if (lt === -1) return false;

    if (text.startsWith('<!--', lt)) {
      const end = text.indexOf('-->', lt + 4);
      if (end === -1) return false;
      pos = end + 3;
      continue;
    }

    if (text.startsWith('<![CDATA[', lt)) {
      const end = text.indexOf(']]>', lt + 9);
      if (end === -1) return false;
      pos = end + 3;
      continue;
    }

    const nextCode = text.charCodeAt(lt + 1);
    if (nextCode === 0x3f /* ? */) {
      const end = text.indexOf('?>', lt + 2);
      if (end === -1) return false;
      pos = end + 2;
      continue;
    }
    if (nextCode === 0x2f /* / */ || nextCode === 0x21 /* ! */) {
      const end = text.indexOf('>', lt + 2);
      if (end === -1) return false;
      pos = end + 1;
      continue;
    }

    let i = lt + 1;
    while (i < len && isXmlNameChar(text.charCodeAt(i))) {
      i += 1;
    }
    if (i === lt + 1) {
      pos = lt + 1;
      continue;
    }
    const isOutline = localNameIsOutline(text.slice(lt + 1, i));

    while (i < len) {
      while (i < len && isXmlWhitespace(text.charCodeAt(i))) {
        i += 1;
      }
      if (i >= len) return false;

      const ch = text.charCodeAt(i);
      if (ch === 0x3e /* > */) {
        i += 1;
        break;
      }
      if (ch === 0x2f /* / */) {
        i += 1;
        if (i < len && text.charCodeAt(i) === 0x3e /* > */) {
          i += 1;
          break;
        }
        continue;
      }

      const nameStart = i;
      while (i < len && isXmlNameChar(text.charCodeAt(i))) {
        i += 1;
      }
      if (i === nameStart) {
        if (ch === 0x22 /* " */ || ch === 0x27 /* ' */) {
          const closeQuote = text.indexOf(text[i]!, i + 1);
          if (closeQuote === -1) return false;
          i = closeQuote + 1;
        } else {
          i += 1;
        }
        continue;
      }
      const attrName = text.slice(nameStart, i);

      while (i < len && isXmlWhitespace(text.charCodeAt(i))) {
        i += 1;
      }
      if (i >= len || text.charCodeAt(i) !== 0x3d /* = */) {
        continue;
      }
      i += 1;
      while (i < len && isXmlWhitespace(text.charCodeAt(i))) {
        i += 1;
      }
      if (i >= len) return false;

      const quote = text.charCodeAt(i);
      let attrValue = '';
      if (quote === 0x22 /* " */ || quote === 0x27 /* ' */) {
        const closeQuote = text.indexOf(text[i]!, i + 1);
        if (closeQuote === -1) return false;
        attrValue = text.slice(i + 1, closeQuote);
        i = closeQuote + 1;
      } else {
        const valStart = i;
        while (
          i < len &&
          !isXmlWhitespace(text.charCodeAt(i)) &&
          text.charCodeAt(i) !== 0x3e &&
          text.charCodeAt(i) !== 0x2f
        ) {
          i += 1;
        }
        attrValue = text.slice(valStart, i);
      }

      if (isOutline && attrName.toLowerCase() === 'xmlurl' && attrValue.trim().length > 0) {
        return true;
      }
    }
    pos = i;
  }

  return false;
}

/**
 * Lightweight linear-time (`O(N)`) client-side probe to detect whether an OPML payload
 * contained at least one `<outline ... xmlUrl="...">` entry (ignoring XML comments and
 * CDATA sections), used purely to tailor the 0-imported user feedback message after the
 * server accepts the OPML document.
 */
export function opmlHasOutlineFeedUrls(input: string | ArrayBuffer | Uint8Array): boolean {
  let text: string;
  if (typeof input === 'string') {
    text = input;
  } else {
    const bytes = input instanceof Uint8Array ? input : new Uint8Array(input);
    if (bytes.byteLength === 0) return false;
    text = decodeBytesForOutlineScan(bytes);
  }
  return scanOpmlForOutlineXmlUrl(text);
}

export interface OpmlImportMessageOptions {
  importedCount: number;
  hasFeedOutlines: boolean;
  hadExistingFeeds: boolean;
}

/**
 * Formats a clear post-import summary distinguishing newly imported feeds, duplicate-only
 * OPML imports ("already subscribed"), and empty OPML files.
 */
export function formatOpmlImportMessage(opts: OpmlImportMessageOptions): string {
  if (opts.importedCount > 0) {
    return `Imported ${opts.importedCount} new feed${opts.importedCount === 1 ? '' : 's'} (refreshing in background)`;
  }
  if (opts.hasFeedOutlines && opts.hadExistingFeeds) {
    return 'All feeds in this OPML file are already subscribed.';
  }
  if (opts.hasFeedOutlines) {
    return 'Imported 0 new feeds (no valid public feed URLs found).';
  }
  return 'Imported 0 new feeds (no feed entries found in OPML).';
}
