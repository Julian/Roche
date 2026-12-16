import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  classifyReturnTo,
  extractDisplayHost,
  isFeedProxyHost,
  isIconAssetUrl,
  isPublicFaviconHost,
  isSvgFaviconUrl,
  isYouTubeChannelId,
  isYouTubeHandle,
  normalizeUrlInput,
  resolveFaviconCandidates,
  returnToEntryBackLabel,
  returnToReaderBackLabel,
  safeDecodeSegment,
  safeHttpHref,
  safeLocalReturnTo,
  safePublicHttpHref,
} from './urlSecurity';

describe('urlSecurity utilities (direct module exports)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('extracts display hosts and validates YouTube handles and channel IDs', () => {
    expect(extractDisplayHost('https://www.example.org/post')).toBe('example.org');
    expect(extractDisplayHost('https://blog.example.org/post')).toBe('blog.example.org');
    expect(extractDisplayHost('not-a-url')).toBeNull();
    expect(extractDisplayHost(null)).toBeNull();

    expect(isYouTubeHandle('@3Blue1Brown')).toBe(true);
    expect(isYouTubeHandle('3Blue1Brown')).toBe(false);
    expect(isYouTubeChannelId('UCYO_jab_esuFRV4b17AJtAw')).toBe(true);
    expect(isYouTubeChannelId('UCshort')).toBe(false);
  });

  it('exports SSRF, URL normalization, and return_to helpers directly', () => {
    expect(normalizeUrlInput('example.org/feed')).toBe('https://example.org/feed');
    expect(safeHttpHref('https://example.org/a')).toBe('https://example.org/a');
    expect(safePublicHttpHref('https://example.org/a')).toBe('https://example.org/a');
    expect(safePublicHttpHref('http://127.0.0.1/admin')).toBeNull();
    expect(isPublicFaviconHost('https://example.org/a')).toBe('example.org');
    expect(safeDecodeSegment('hello%20world')).toBe('hello world');
    expect(classifyReturnTo('/lists/books')).toEqual({ kind: 'list_detail', slug: 'books' });
    expect(returnToReaderBackLabel('/boards/hn')).toBe('Back to Boards');
    expect(returnToEntryBackLabel('/lists/albums')).toBe('Albums');
    expect(safeLocalReturnTo('/queue')).toBe('/queue');
    expect(safeLocalReturnTo('/login')).toBe('/');
  });

  it('normalizes www. and trailing dot in isPublicFaviconHost and blocks private/IP/tailnet hosts', () => {
    expect(isPublicFaviconHost('https://www.example.org/post')).toBe('example.org');
    expect(isPublicFaviconHost('https://WWW.Rust-Lang.org./learn')).toBe('rust-lang.org');
    expect(isPublicFaviconHost('https://www.com/post')).toBe('www.com');
    expect(isPublicFaviconHost('https://www.www.example.org/post')).toBe('www.example.org');
    expect(isPublicFaviconHost('https://blog.example.org./rss')).toBe('blog.example.org');

    // Rejects private, loopback, tailnet, .arpa, raw IPv4/IPv6, invalid, and non-HTTP URLs
    for (const bad of [
      null,
      undefined,
      '',
      '   ',
      'https://example.com../post',
      'https://localhost:8080/x',
      'https://www.localhost/x',
      'http://127.0.0.1/x',
      'http://192.168.1.5/x',
      'https://93.184.216.34/x',
      'https://0x5db8d822/x',
      'http://[::1]/x',
      'https://[2606:4700:4700::1111]/x',
      'https://my-node.tail1234.ts.net/x',
      'http://www.printer.local/x',
      'https://roche.local/x',
      'https://www.home.arpa/x',
      'https://user:pass@www.example.com/x',
      'localpdf://doc-1',
      'javascript:alert(1)',
    ]) {
      expect(isPublicFaviconHost(bad), `expected null for ${String(bad)}`).toBeNull();
    }
  });

  it('identifies third-party feed proxy hosts consistently with Rust url_guard', () => {
    for (const proxy of [
      'feeds.feedburner.com',
      'FEEDS2.FEEDBURNER.COM.',
      'sub.feedburner.com',
      'feedburner.com',
      'feedproxy.google.com',
      'feedburner.google.com',
      'feeds.megaphone.fm',
      'feeds.simplecast.com',
      'feeds.transistor.fm',
      'anchor.fm',
      'feeds.acast.com',
      'rss.acast.com',
      'feeds.buzzsprout.com',
      'rss.buzzsprout.com',
      'feeds.captivate.fm',
      'feeds.libsyn.com',
      'feeds.fireside.fm',
      'feeds.redcircle.com',
      'feeds.soundcloud.com',
      'feeds.podbean.com',
      'feed.podbean.com',
      'feeds.spreaker.com',
      'rss.art19.com',
      'omnycontent.com',
      'www.omnycontent.com',
    ]) {
      expect(isFeedProxyHost(proxy), `expected proxy host: ${proxy}`).toBe(true);
    }

    for (const nonProxy of [
      null,
      undefined,
      '',
      '   ',
      'blog.example.com',
      'rss.arxiv.org',
      'feeds.npr.org',
      'stratechery.com',
    ]) {
      expect(isFeedProxyHost(nonProxy), `expected non-proxy host: ${String(nonProxy)}`).toBe(false);
    }
  });

  it('detects SVG favicon URLs and icon-only asset URLs (.ico, .svg, .svgz) accurately', () => {
    expect(isSvgFaviconUrl('https://example.com/favicon.svg')).toBe(true);
    expect(isSvgFaviconUrl('https://example.com/favicon.SVG?v=2#mark')).toBe(true);
    expect(isSvgFaviconUrl('https://example.com/assets/logo.svgz')).toBe(true);
    expect(isSvgFaviconUrl('/assets/icon.svg?v=1')).toBe(true);
    expect(isSvgFaviconUrl('https://example.svg')).toBe(false);
    expect(isSvgFaviconUrl('https://example.com/favicon.ico')).toBe(false);
    expect(isSvgFaviconUrl('https://example.com/favicon.png')).toBe(false);
    expect(isSvgFaviconUrl('   ')).toBe(false);
    expect(isSvgFaviconUrl(null)).toBe(false);

    expect(isIconAssetUrl('https://example.com/favicon.ico')).toBe(true);
    expect(isIconAssetUrl('https://example.com/favicon.ICO?v=2')).toBe(true);
    expect(isIconAssetUrl('https://example.com/assets/logo.svg#mark')).toBe(true);
    expect(isIconAssetUrl('https://example.com/assets/logo.svgz')).toBe(true);
    expect(isIconAssetUrl('https://example.svg')).toBe(false);
    expect(isIconAssetUrl('https://example.ico')).toBe(false);
    expect(isIconAssetUrl('https://cdn.example.com/podcast-cover.jpg')).toBe(false);
    expect(isIconAssetUrl('https://yt3.googleusercontent.com/ytc/avatar=s900')).toBe(false);
    expect(isIconAssetUrl(null)).toBe(false);
  });

  it('resolves ordered, deduplicated, proxy-aware, SSRF-safe favicon candidates', () => {
    // 1. Stored icon first, siteUrl preferred over proxy feed URL, proxy DDG omitted
    expect(
      resolveFaviconCandidates({
        imageUrl: 'https://stratechery.com/wp-content/icon.png',
        siteUrl: 'https://stratechery.com/',
        url: 'https://feeds.feedburner.com/stratechery',
        itemUrl: 'https://stratechery.com/2026/post',
        preferHttps: true,
      }),
    ).toEqual([
      'https://stratechery.com/wp-content/icon.png',
      'https://stratechery.com/favicon.ico',
      'https://stratechery.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/stratechery.com.ico',
    ]);

    // 2. Proxy feed with no siteUrl uses itemUrl instead of proxy host
    expect(
      resolveFaviconCandidates({
        url: 'https://feeds.megaphone.fm/myshow',
        itemUrl: 'https://myshow.fm/episodes/42',
        preferHttps: true,
      }),
    ).toEqual([
      'https://myshow.fm/favicon.ico',
      'https://myshow.fm/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/myshow.fm.ico',
    ]);

    // 3. Proxy-only feed with no siteUrl or itemUrl falls back to proxy origin + DDG
    expect(
      resolveFaviconCandidates({
        url: 'https://feeds.simplecast.com/show123',
        preferHttps: true,
      }),
    ).toEqual([
      'https://feeds.simplecast.com/favicon.ico',
      'https://feeds.simplecast.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/feeds.simplecast.com.ico',
    ]);

    // 4. Distinct non-proxy hosts (e.g. arxiv.org item + rss.arxiv.org feed) append both DDG fallbacks
    expect(
      resolveFaviconCandidates({
        url: 'https://rss.arxiv.org/rss/cs.AI',
        itemUrl: 'https://arxiv.org/abs/2501.00001',
        preferHttps: true,
      }),
    ).toEqual([
      'https://arxiv.org/favicon.ico',
      'https://arxiv.org/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/arxiv.org.ico',
      'https://icons.duckduckgo.com/ip3/rss.arxiv.org.ico',
    ]);

    // 5. Deduplicates when stored icon matches /favicon.ico or /apple-touch-icon.png (including casing/trailing dot)
    expect(
      resolveFaviconCandidates({
        imageUrl: 'HTTPS://Example.COM./favicon.ico',
        siteUrl: 'https://example.com/',
        preferHttps: true,
      }),
    ).toEqual([
      'https://example.com/favicon.ico',
      'https://example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/example.com.ico',
    ]);

    // 6. Preserves www. for direct origin probes while stripping www. for DDG fallback
    expect(
      resolveFaviconCandidates({
        siteUrl: 'https://www.rust-lang.org/',
        preferHttps: true,
      }),
    ).toEqual([
      'https://www.rust-lang.org/favicon.ico',
      'https://www.rust-lang.org/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/rust-lang.org.ico',
    ]);

    // 7. preferHttps upgrades default-port http:// icons & origins; non-HTTPS keeps http://
    expect(
      resolveFaviconCandidates({
        imageUrl: 'http://legacy.example.com/icon.png',
        siteUrl: 'http://legacy.example.com/blog',
        preferHttps: true,
      }),
    ).toEqual([
      'https://legacy.example.com/icon.png',
      'https://legacy.example.com/favicon.ico',
      'https://legacy.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/legacy.example.com.ico',
    ]);

    expect(
      resolveFaviconCandidates({
        imageUrl: 'http://legacy.example.com/icon.png',
        siteUrl: 'http://legacy.example.com/blog',
        preferHttps: false,
      }),
    ).toEqual([
      'http://legacy.example.com/icon.png',
      'http://legacy.example.com/favicon.ico',
      'http://legacy.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/legacy.example.com.ico',
    ]);

    // Non-default HTTP port on HTTPS page avoids mixed content while retaining HTTPS DDG fallback
    expect(
      resolveFaviconCandidates({
        imageUrl: 'http://legacy.example.com:8080/icon.png',
        siteUrl: 'http://legacy.example.com:8080/blog',
        preferHttps: true,
      }),
    ).toEqual(['https://icons.duckduckgo.com/ip3/legacy.example.com.ico']);

    // When first non-proxy source cannot build an HTTPS origin (e.g. :8080), falls back to subsequent non-proxy source
    expect(
      resolveFaviconCandidates({
        siteUrl: 'http://legacy.example.com:8080/blog',
        itemUrl: 'https://blog.example.com/post',
        url: 'https://feeds.feedburner.com/example',
        preferHttps: true,
      }),
    ).toEqual([
      'https://blog.example.com/favicon.ico',
      'https://blog.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/legacy.example.com.ico',
      'https://icons.duckduckgo.com/ip3/blog.example.com.ico',
    ]);

    // Explicit https://host:80/ preserves :80 (only http:// -> https:// upgrade strips port 80)
    expect(
      resolveFaviconCandidates({
        siteUrl: 'https://custom-port.example.com:80/blog',
        preferHttps: true,
      }),
    ).toEqual([
      'https://custom-port.example.com:80/favicon.ico',
      'https://custom-port.example.com:80/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/custom-port.example.com.ico',
    ]);

    // Filters empty and whitespace-only strings before selecting primary source
    expect(
      resolveFaviconCandidates({
        imageUrl: '   ',
        siteUrl: '  \t ',
        itemUrl: '',
        url: '  https://clean.example.com/rss.xml  ',
        preferHttps: true,
      }),
    ).toEqual([
      'https://clean.example.com/favicon.ico',
      'https://clean.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/clean.example.com.ico',
    ]);

    // Auto-detects HTTPS from window.location.protocol when preferHttps is omitted
    vi.stubGlobal('window', { location: { protocol: 'https:' } });
    expect(
      resolveFaviconCandidates({
        siteUrl: 'http://auto-https.example.com/',
      }),
    ).toEqual([
      'https://auto-https.example.com/favicon.ico',
      'https://auto-https.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/auto-https.example.com.ico',
    ]);
  });

  it('rejects private, loopback, tailnet, raw IP, disallowed-port, and noise favicon URLs', () => {
    expect(
      resolveFaviconCandidates({
        imageUrl: 'http://127.0.0.1/icon.ico',
        siteUrl: 'http://192.168.1.1/',
        url: 'https://node.tail1234.ts.net/rss.xml',
        itemUrl: 'localpdf://doc-1',
        preferHttps: false,
      }),
    ).toEqual([]);

    expect(
      resolveFaviconCandidates({
        imageUrl: 'https://93.184.216.34/icon.png',
        siteUrl: 'https://93.184.216.34/',
        url: 'https://[2606:4700:4700::1111]/rss.xml',
      }),
    ).toEqual([]);

    expect(
      resolveFaviconCandidates({
        imageUrl: 'https://example.com:6379/icon.png',
        siteUrl: 'https://example.com:6379/',
      }),
    ).toEqual([]);

    expect(
      resolveFaviconCandidates({
        imageUrl: 'javascript:alert(1)',
        siteUrl: 'data:text/html,<script>alert(1)</script>',
        url: 'https://roche.local/feed',
      }),
    ).toEqual([]);

    // Emoji & tracking pixel imageUrls are skipped while still returning valid site fallbacks
    expect(
      resolveFaviconCandidates({
        imageUrl: 'https://s.w.org/images/core/emoji/15/72x72/1f600.png',
        siteUrl: 'https://blog.example.com/',
        preferHttps: true,
      }),
    ).toEqual([
      'https://blog.example.com/favicon.ico',
      'https://blog.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/blog.example.com.ico',
    ]);

    expect(
      resolveFaviconCandidates({
        imageUrl: 'https://feeds.feedburner.com/~r/blog/~4/pixel',
        siteUrl: 'https://blog.example.com/',
        preferHttps: true,
      }),
    ).toEqual([
      'https://blog.example.com/favicon.ico',
      'https://blog.example.com/apple-touch-icon.png',
      'https://icons.duckduckgo.com/ip3/blog.example.com.ico',
    ]);
  });
});
