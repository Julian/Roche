import { Parser } from 'htmlparser2';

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

function scanOpmlForOutlineXmlUrl(text: string): boolean {
  let found = false;
  const parser = new Parser(
    {
      onopentag(name, attribs) {
        if (found) return;
        const local = name.slice(name.lastIndexOf(':') + 1);
        if (local === 'outline' && (attribs.xmlurl?.trim().length ?? 0) > 0) {
          found = true;
          parser.pause();
        }
      },
    },
    {
      xmlMode: true,
      decodeEntities: false,
      lowerCaseTags: true,
      lowerCaseAttributeNames: true,
    },
  );
  parser.write(text);
  if (!found) parser.end();
  return found;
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
