import { afterEach, describe, expect, it, vi } from 'vitest';
import { configureApiAuthBridge, sendEpubProgressBeacon } from './client';
import { endpoints } from './endpoints';

describe('endpoints.feeds.importOpml', () => {
  afterEach(() => {
    configureApiAuthBridge({
      getCsrfToken: () => null,
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('uploads raw ArrayBuffer, Uint8Array, and Blob OPML bytes with Content-Type: application/xml and X-Roche-Csrf', async () => {
    configureApiAuthBridge({
      getCsrfToken: () => 'csrf-secret-token',
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });

    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => {
      return new Response(JSON.stringify({ imported_count: 1, feeds: [] }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const rawBytes = new Uint8Array([0x3c, 0x6f, 0x70, 0x6d, 0x6c, 0x2f, 0x3e]);
    const resBuf = await endpoints.feeds.importOpml(rawBytes.buffer, { background: true });
    expect(resBuf.imported_count).toBe(1);

    const resView = await endpoints.feeds.importOpml(rawBytes, { background: true });
    expect(resView.imported_count).toBe(1);

    const blob = new Blob([rawBytes], { type: 'text/xml' });
    const resBlob = await endpoints.feeds.importOpml(blob);
    expect(resBlob.imported_count).toBe(1);

    expect(fetchMock).toHaveBeenCalledTimes(3);

    const [url0, init0] = fetchMock.mock.calls[0]!;
    expect(url0).toBe('/api/v1/import/opml?background=true');
    expect(init0?.method).toBe('POST');
    expect(init0?.body).toBe(rawBytes.buffer);
    expect(new Headers(init0?.headers).get('Content-Type')).toBe('application/xml');
    expect(new Headers(init0?.headers).get('X-Roche-Csrf')).toBe('csrf-secret-token');

    const [url1, init1] = fetchMock.mock.calls[1]!;
    expect(url1).toBe('/api/v1/import/opml?background=true');
    expect(init1?.body).toBe(rawBytes);
    expect(new Headers(init1?.headers).get('Content-Type')).toBe('application/xml');
    expect(new Headers(init1?.headers).get('X-Roche-Csrf')).toBe('csrf-secret-token');

    const [url2, init2] = fetchMock.mock.calls[2]!;
    expect(url2).toBe('/api/v1/import/opml');
    expect(init2?.body).toBe(blob);
    expect(new Headers(init2?.headers).get('Content-Type')).toBe('application/xml');
    expect(new Headers(init2?.headers).get('X-Roche-Csrf')).toBe('csrf-secret-token');
  });

  it('sends pasted string OPML as JSON { opml } with X-Roche-Csrf', async () => {
    configureApiAuthBridge({
      getCsrfToken: () => 'csrf-json-token',
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });

    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => {
      return new Response(JSON.stringify({ imported_count: 0, feeds: [] }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const xml = '<opml version="2.0"><body/></opml>';
    await endpoints.feeds.importOpml(xml);

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('/api/v1/import/opml');
    expect(init?.method).toBe('POST');
    expect(init?.body).toBe(JSON.stringify({ opml: xml }));
    expect(new Headers(init?.headers).get('Content-Type')).toBe('application/json');
    expect(new Headers(init?.headers).get('X-Roche-Csrf')).toBe('csrf-json-token');
  });
});

describe('EPUB & unified document endpoints', () => {
  afterEach(() => {
    configureApiAuthBridge({
      getCsrfToken: () => null,
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('uploads EPUB/PDF binary payloads with query params and CSRF header', async () => {
    configureApiAuthBridge({
      getCsrfToken: () => 'csrf-upload-token',
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });

    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => {
      return new Response(
        JSON.stringify({
          id: 'doc-1',
          title: 'Frankenstein',
          title_plain: 'Frankenstein',
          was_newly_inserted: true,
        }),
        { status: 201, headers: { 'Content-Type': 'application/json' } },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    const blob = new Blob([new Uint8Array([0x50, 0x4b, 0x03, 0x04])], {
      type: 'application/epub+zip',
    });
    const res = await endpoints.documents.upload(blob, {
      filename: 'frankenstein.epub',
      title: 'Frankenstein',
      kind: 'book',
      tags: 'classics,scifi',
      want_to_read: true,
    });
    expect(res.id).toBe('doc-1');

    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe(
      '/api/v1/documents/upload?filename=frankenstein.epub&title=Frankenstein&kind=book&tags=classics%2Cscifi&want_to_read=true',
    );
    expect(init?.method).toBe('POST');
    expect(init?.body).toBe(blob);
    expect(new Headers(init?.headers).get('Content-Type')).toBe('application/octet-stream');
    expect(new Headers(init?.headers).get('X-Roche-Csrf')).toBe('csrf-upload-token');
  });

  it('calls EPUB package, chapter, search, and atomic progress beacon endpoints', async () => {
    configureApiAuthBridge({
      getCsrfToken: () => 'csrf-epub',
      refreshCsrfToken: async () => null,
      onUnauthorized: () => {},
    });

    const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => {
      return new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    await endpoints.items.epubPackage('item/1');
    await endpoints.items.epubChapter('item/1', 3);
    await endpoints.items.epubSearch('item/1', 'white whale', 25);
    await sendEpubProgressBeacon(
      'item/1',
      0.42567,
      { spine_index: 3, chapter_progress: 0.75123, fragment: 'prose-sec1' },
      true,
    );

    expect(fetchMock.mock.calls[0]![0]).toBe('/api/v1/items/item%2F1/epub/package');
    expect(fetchMock.mock.calls[1]![0]).toBe('/api/v1/items/item%2F1/epub/chapters/3');
    expect(fetchMock.mock.calls[2]![0]).toBe(
      '/api/v1/items/item%2F1/epub/search?q=white+whale&limit=25',
    );

    const [patchUrl, patchInit] = fetchMock.mock.calls[3]!;
    expect(patchUrl).toBe('/api/v1/items/item%2F1');
    expect(patchInit?.method).toBe('PATCH');
    expect(patchInit?.keepalive).toBe(true);
    expect(JSON.parse(String(patchInit?.body))).toEqual({
      read_progress: 0.4257,
      progress_source: 'reader',
      epub_position: {
        spine_index: 3,
        chapter_progress: 0.7512,
        fragment: 'prose-sec1',
      },
    });
  });
});
