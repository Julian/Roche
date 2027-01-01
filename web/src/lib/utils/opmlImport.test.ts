import { describe, expect, it } from 'vitest';
import { formatOpmlImportMessage, opmlHasOutlineFeedUrls } from './opmlImport';

function encodeUtf16Le(text: string, withBom = true): Uint8Array<ArrayBuffer> {
  const offset = withBom ? 2 : 0;
  const buf = new Uint8Array(new ArrayBuffer(offset + text.length * 2));
  if (withBom) {
    buf[0] = 0xff;
    buf[1] = 0xfe;
  }
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    buf[offset + i * 2] = code & 0xff;
    buf[offset + i * 2 + 1] = (code >> 8) & 0xff;
  }
  return buf;
}

function encodeUtf16Be(text: string, withBom = true): Uint8Array<ArrayBuffer> {
  const offset = withBom ? 2 : 0;
  const buf = new Uint8Array(new ArrayBuffer(offset + text.length * 2));
  if (withBom) {
    buf[0] = 0xfe;
    buf[1] = 0xff;
  }
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    buf[offset + i * 2] = (code >> 8) & 0xff;
    buf[offset + i * 2 + 1] = code & 0xff;
  }
  return buf;
}

function encodeSingleByte(bytes: number[]): Uint8Array<ArrayBuffer> {
  const buf = new Uint8Array(new ArrayBuffer(bytes.length));
  buf.set(bytes);
  return buf;
}

function encodeLatin1(text: string): Uint8Array<ArrayBuffer> {
  const buf = new Uint8Array(new ArrayBuffer(text.length));
  for (let i = 0; i < text.length; i += 1) {
    buf[i] = text.charCodeAt(i) & 0xff;
  }
  return buf;
}

describe('opmlImport helpers', () => {
  it('detects xmlUrl outlines across UTF-8, ISO-8859-1, Windows-1252, UTF-16LE, and UTF-16BE (with & without BOM/whitespace)', () => {
    const sample = `<?xml version="1.0" encoding="ISO-8859-1"?>
      <opml version="2.0">
        <body>
          <outline text="Café > News" xmlUrl="https://example.org/cafe.xml" />
        </body>
      </opml>`;
    const leadingWsSample = `  \n  ${sample}`;

    expect(opmlHasOutlineFeedUrls(sample)).toBe(true);
    expect(opmlHasOutlineFeedUrls(encodeLatin1(sample).buffer)).toBe(true);
    expect(opmlHasOutlineFeedUrls(encodeUtf16Le(sample, true).buffer)).toBe(true);
    expect(opmlHasOutlineFeedUrls(encodeUtf16Le(leadingWsSample, false).buffer)).toBe(true);
    expect(opmlHasOutlineFeedUrls(encodeUtf16Be(sample, true).buffer)).toBe(true);
    expect(opmlHasOutlineFeedUrls(encodeUtf16Be(leadingWsSample, false).buffer)).toBe(true);

    // Windows-1252 em-dash byte (0x97) inside title does not break outline scan
    const win1252Prefix = Array.from(encodeLatin1('<opml><body><outline title="Design '));
    const win1252Suffix = Array.from(
      encodeLatin1(' Weekly" xmlUrl="https://example.org/win1252.xml" /></body></opml>'),
    );
    expect(
      opmlHasOutlineFeedUrls(encodeSingleByte([...win1252Prefix, 0x97, ...win1252Suffix])),
    ).toBe(true);
  });

  it('handles case-insensitivity, quotes, namespace prefixes, CDATA, data-xmlUrl, and linear-time unclosed quotes', () => {
    expect(
      opmlHasOutlineFeedUrls(
        `<opml><body><outline xmlurl="https://example.org/lower.xml" /></body></opml>`,
      ),
    ).toBe(true);
    expect(
      opmlHasOutlineFeedUrls(
        `<opml><body><outline title="Single" xmlUrl='https://example.org/single.xml' /></body></opml>`,
      ),
    ).toBe(true);
    expect(
      opmlHasOutlineFeedUrls(
        `<opml:opml><body><opml:outline xmlUrl="https://example.org/ns.xml" /></body></opml:opml>`,
      ),
    ).toBe(true);

    // Rejects comments, CDATA-wrapped outlines, data-xmlUrl attributes, empty xmlUrl, and non-outline tags
    const ignored = `<?xml version="1.0" encoding="UTF-8"?>
      <opml version="2.0">
        <head xmlUrl="https://example.org/not-an-outline.xml" />
        <body>
          <!-- <outline text="Commented" xmlUrl="https://example.org/old.xml" /> -->
          <![CDATA[<outline text="In CDATA" xmlUrl="https://example.org/cdata.xml" />]]>
          <outline text="Data attr" data-xmlUrl="https://example.org/data-attr.xml" />
          <outline text="Empty Folder" />
          <outline text="Blank URL" xmlUrl="" />
          <outline text="Whitespace URL" xmlUrl="   " />
        </body>
      </opml>`;
    expect(opmlHasOutlineFeedUrls(ignored)).toBe(false);
    expect(opmlHasOutlineFeedUrls(new Uint8Array(0))).toBe(false);

    // Linear-time safety check on large pathological unclosed-quote payload (would hang backtracking regex)
    const pathological = `<opml><body><outline title="${'a'.repeat(100_000)} xmlUrl="https://example.org/x.xml`;
    const start = performance.now();
    expect(opmlHasOutlineFeedUrls(pathological)).toBe(false);
    expect(performance.now() - start).toBeLessThan(200);
  });

  it('distinguishes newly imported feeds, duplicate-only OPML, and empty OPML clearly', () => {
    expect(
      formatOpmlImportMessage({
        importedCount: 1,
        hasFeedOutlines: true,
        hadExistingFeeds: false,
      }),
    ).toBe('Imported 1 new feed (refreshing in background)');

    expect(
      formatOpmlImportMessage({
        importedCount: 4,
        hasFeedOutlines: true,
        hadExistingFeeds: true,
      }),
    ).toBe('Imported 4 new feeds (refreshing in background)');

    expect(
      formatOpmlImportMessage({
        importedCount: 0,
        hasFeedOutlines: true,
        hadExistingFeeds: true,
      }),
    ).toBe('All feeds in this OPML file are already subscribed.');

    expect(
      formatOpmlImportMessage({
        importedCount: 0,
        hasFeedOutlines: true,
        hadExistingFeeds: false,
      }),
    ).toBe('Imported 0 new feeds (no valid public feed URLs found).');

    expect(
      formatOpmlImportMessage({
        importedCount: 0,
        hasFeedOutlines: false,
        hadExistingFeeds: true,
      }),
    ).toBe('Imported 0 new feeds (no feed entries found in OPML).');
  });
});
