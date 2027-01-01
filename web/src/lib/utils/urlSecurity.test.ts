import { describe, expect, it } from 'vitest';
import {
  extractDisplayHost,
  isIconAssetUrl,
  isNonThumbnailUrl,
  isSvgFaviconUrl,
  isUsableArtworkUrl,
  isYouTubeChannelId,
  isYouTubeHandle,
  normalizeUrlInput,
  safeHttpHref,
  safeImageSrc,
  safeLocalMediaPath,
  safeUsableArtworkUrl,
} from './urlSecurity';

describe('urlSecurity utilities', () => {
  it('extracts display hosts and validates YouTube handles and channel IDs', () => {
    expect(extractDisplayHost('https://www.example.org/post')).toBe('example.org');
    expect(extractDisplayHost('https://blog.example.org/post')).toBe('blog.example.org');
    expect(extractDisplayHost('not-a-url')).toBeNull();
    expect(extractDisplayHost(null)).toBeNull();

    expect(isYouTubeHandle('@3Blue1Brown')).toBe(true);
    expect(isYouTubeHandle(' @foo.bar_baz-1 ')).toBe(true);
    expect(isYouTubeHandle('@café')).toBe(true);
    expect(isYouTubeHandle('@日本語_123')).toBe(true);
    expect(isYouTubeHandle(`@${'a'.repeat(64)}`)).toBe(true);
    expect(isYouTubeHandle(`@${'a'.repeat(65)}`)).toBe(false);
    expect(isYouTubeHandle('3Blue1Brown')).toBe(false);
    expect(isYouTubeHandle('@')).toBe(false);
    expect(isYouTubeHandle('@.leadingdot')).toBe(false);
    expect(isYouTubeHandle('@-leadingdash')).toBe(false);
    expect(isYouTubeHandle('@_leadingunder')).toBe(false);
    expect(isYouTubeHandle('@...')).toBe(false);
    expect(isYouTubeHandle('@has space')).toBe(false);
    expect(isYouTubeChannelId('UCYO_jab_esuFRV4b17AJtAw')).toBe(true);
    expect(isYouTubeChannelId('UCshort')).toBe(false);
    expect(isYouTubeChannelId('ABYO_jab_esuFRV4b17AJtAw')).toBe(false);
  });

  it('normalizes bare host inputs, preserves subscription/dangerous schemes, and validates safeHttpHref', () => {
    expect(normalizeUrlInput('example.org/feed')).toBe('https://example.org/feed');
    expect(normalizeUrlInput('example.org:8443/feed.xml')).toBe(
      'https://example.org:8443/feed.xml',
    );
    expect(normalizeUrlInput('localhost:3000')).toBe('https://localhost:3000');
    expect(normalizeUrlInput('localhost:3000/feed.xml')).toBe('https://localhost:3000/feed.xml');
    expect(normalizeUrlInput('https://example.org/feed.xml')).toBe('https://example.org/feed.xml');
    expect(normalizeUrlInput('http://example.org/feed.xml')).toBe('http://example.org/feed.xml');
    expect(normalizeUrlInput('https://subscribeonandroid.com/example.com/feed/podcast/')).toBe(
      'https://subscribeonandroid.com/example.com/feed/podcast/',
    );
    expect(normalizeUrlInput('@3Blue1Brown')).toBe('@3Blue1Brown');
    expect(normalizeUrlInput('UCYO_jab_esuFRV4b17AJtAw')).toBe('UCYO_jab_esuFRV4b17AJtAw');

    // Feed/podcast schemes with `//` and scheme-without-`//` (`feed:https://...`, etc.)
    for (const feedUrl of [
      'feed://example.org/feed.xml',
      'pcast://feeds.example.org/show.xml',
      'itpc://feeds.example.org/show.xml',
      'podcast://feeds.example.org/show.xml',
      'podcasts://feeds.example.org/show.xml',
      'rss://example.org/rss.xml',
      'feed:https://example.org/feed.xml',
      'feed:http://example.org/feed.xml',
      'FEED:HTTPS://example.org/feed.xml',
      'pcast:https://feeds.example.org/show.xml',
      'pcast:http://feeds.example.org/show.xml',
      'PCAST:HTTPS://feeds.example.org/show.xml',
      'itpc:https://feeds.example.org/show.xml',
      'itpc:http://feeds.example.org/show.xml',
      'podcast:https://feeds.example.org/show.xml',
      'podcasts:https://feeds.example.org/show.xml',
      'rss:https://example.org/rss.xml',
      'rss:http://example.org/rss.xml',
    ]) {
      expect(normalizeUrlInput(`  ${feedUrl}  `)).toBe(feedUrl);
    }

    // Dangerous & non-HTTP schemes (including nested wrappers) are preserved verbatim
    // so downstream validators explicitly reject them.
    for (const dangerous of [
      'javascript:alert(1)',
      'JAVASCRIPT:8080/x',
      'data:text/html,<script>alert(1)</script>',
      'vbscript:msgbox(1)',
      'file:///etc/passwd',
      'file:/etc/passwd',
      'feed:javascript:alert(1)',
      'pcast:file:///etc/passwd',
      'mailto:user@example.com',
      'about:blank',
      'blob:https://example.org/1234',
    ]) {
      expect(normalizeUrlInput(dangerous)).toBe(dangerous);
      expect(safeHttpHref(normalizeUrlInput(dangerous))).toBeNull();
    }

    expect(safeHttpHref('https://example.org/a')).toBe('https://example.org/a');
    expect(safeHttpHref('http://example.org/a')).toBe('http://example.org/a');
    expect(safeHttpHref('javascript:alert(1)')).toBeNull();
    expect(safeHttpHref('data:text/html,<script>alert(1)</script>')).toBeNull();
    expect(safeHttpHref('vbscript:msgbox(1)')).toBeNull();
    expect(safeHttpHref('https://user:pass@example.org/a')).toBeNull();
    expect(safeHttpHref('https://example.org/a\r\nX-Injected: 1')).toBeNull();
    expect(safeHttpHref('https://roche.local/items/1')).toBeNull();
    expect(safeHttpHref('https://sub.roche.local/items/1')).toBeNull();
    expect(safeHttpHref('https://roche.local../items/1')).toBeNull();
    expect(safeHttpHref(null)).toBeNull();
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
    expect(isIconAssetUrl('https://example.com/favicon.png')).toBe(true);
    expect(isIconAssetUrl('https://example.com/favicon-32x32.png?v=1')).toBe(true);
    expect(isIconAssetUrl('https://icons.duckduckgo.com/ip3/example.com.ico')).toBe(true);
    expect(isIconAssetUrl('https://icons.duckduckgo.com/ip3/example.com.png')).toBe(true);
    expect(isIconAssetUrl('https://www.google.com/s2/favicons?domain=example.com&sz=64')).toBe(
      true,
    );
    expect(
      isIconAssetUrl('https://t2.gstatic.com/faviconV2?client=SOCIAL&url=https://example.com'),
    ).toBe(true);
    expect(isIconAssetUrl('https://example.com/assets/logo.svg#mark')).toBe(true);
    expect(isIconAssetUrl('https://example.com/assets/logo.svgz')).toBe(true);
    expect(isIconAssetUrl('https://example.com/apple-touch-icon.png')).toBe(true);
    expect(isIconAssetUrl('https://example.com/safari-pinned-tab.svg')).toBe(true);
    expect(isIconAssetUrl('https://example.com/mstile-150x150.png')).toBe(true);
    expect(isIconAssetUrl('https://example.com/posts/why-favicons-matter/hero.jpg')).toBe(false);
    expect(isIconAssetUrl('https://example.svg')).toBe(false);
    expect(isIconAssetUrl('https://example.ico')).toBe(false);
    expect(isIconAssetUrl('https://cdn.example.com/podcast-cover.jpg')).toBe(false);
    expect(isIconAssetUrl('https://yt3.googleusercontent.com/ytc/avatar=s900')).toBe(false);
    expect(isIconAssetUrl(null)).toBe(false);

    expect(isNonThumbnailUrl('https://s.w.org/images/core/emoji/14.0.0/72x72/1f600.png')).toBe(
      true,
    );
    expect(isNonThumbnailUrl('https://twemoji.maxcdn.com/v/latest/72x72/1f600.png')).toBe(true);
    expect(isNonThumbnailUrl('https://cdn.example.com/spacer.gif')).toBe(true);
    expect(isNonThumbnailUrl('https://cdn.example.com/1x1.png')).toBe(true);
    expect(isNonThumbnailUrl('https://pixel.example.com/track.png')).toBe(true);
    expect(isNonThumbnailUrl('https://cdn.example.com/pixel-art-album.jpg')).toBe(false);

    expect(safeUsableArtworkUrl('https://cdn.example.com/cover.jpg')).toBe(
      'https://cdn.example.com/cover.jpg',
    );
    expect(isUsableArtworkUrl('https://cdn.example.com/cover.jpg')).toBe(true);
    expect(isUsableArtworkUrl('https://cdn.example.com/pixel-art-album.jpg')).toBe(true);
    expect(isUsableArtworkUrl('http://cdn.example.com/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://user:pass@cdn.example.com/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://roche.local/placeholder.png')).toBe(false);
    expect(isUsableArtworkUrl('https://roche.local../placeholder.png')).toBe(false);
    expect(isUsableArtworkUrl('https://127.0.0.1/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://localhost/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://localhost../cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://[::1]/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://10.0.0.5/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://192.168.1.5/cover.jpg')).toBe(false);
    expect(isUsableArtworkUrl('https://blog.example/%66avicon.png')).toBe(false);
    expect(isUsableArtworkUrl('https://blog.example/apple-touch-icon-180x180.png')).toBe(false);
    expect(isUsableArtworkUrl('https://icons.duckduckgo.com/ip3/blog.example.ico')).toBe(false);
    expect(isUsableArtworkUrl('https://www.google.com/s2/favicons?domain=blog.example')).toBe(
      false,
    );
    expect(safeUsableArtworkUrl('javascript:alert(1)')).toBeNull();
    expect(safeUsableArtworkUrl(null)).toBeNull();

    // Same-origin /api/v1/media/<id> local thumbnail paths are allowed for images & usable artwork
    expect(safeLocalMediaPath('/api/v1/media/thumb-123')).toBe('/api/v1/media/thumb-123');
    expect(safeLocalMediaPath('/api/v1/media/..%2Fsecret')).toBeNull();
    expect(safeLocalMediaPath('/api/v1/media/thumb%00id')).toBeNull();
    expect(safeLocalMediaPath('/api/v1/media/thumb%0Aid')).toBeNull();
    expect(safeLocalMediaPath('/api/v1/media/thumb%7Fid')).toBeNull();
    expect(safeLocalMediaPath('/api/v1/media/..')).toBeNull();
    expect(safeLocalMediaPath('/api/v1/media/a/b')).toBeNull();
    expect(safeLocalMediaPath('/api/v1/items/1')).toBeNull();

    expect(safeImageSrc('/api/v1/media/thumb-123')).toBe('/api/v1/media/thumb-123');
    expect(safeImageSrc('https://cdn.example.com/cover.jpg')).toBe(
      'https://cdn.example.com/cover.jpg',
    );
    expect(safeImageSrc('javascript:alert(1)')).toBeNull();
    expect(safeUsableArtworkUrl('/api/v1/media/thumb-123')).toBe('/api/v1/media/thumb-123');
    expect(isUsableArtworkUrl('/api/v1/media/thumb-123')).toBe(true);
  });
});
