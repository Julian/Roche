import { describe, expect, it } from 'vitest';
import {
  resolveLocalThumbnailUrl,
  resolvePreferredItemThumbnail,
  resolvePreferredUsableArtwork,
  resolveSecondaryItemThumbnailFallback,
  resolveYoutubeThumbnailFallback,
} from './thumbnails';

describe('thumbnail resolution helpers', () => {
  it('resolves local media thumbnail URLs safely and rejects malformed IDs', () => {
    expect(resolveLocalThumbnailUrl('thumb-123')).toBe('/api/v1/media/thumb-123');
    expect(resolveLocalThumbnailUrl('  thumb_abc.1  ')).toBe('/api/v1/media/thumb_abc.1');
    expect(resolveLocalThumbnailUrl('..')).toBeNull();
    expect(resolveLocalThumbnailUrl('thumb/id')).toBeNull();
    expect(resolveLocalThumbnailUrl('bad\\id')).toBeNull();
    expect(resolveLocalThumbnailUrl('bad\x00id')).toBeNull();
    expect(resolveLocalThumbnailUrl('   ')).toBeNull();
    expect(resolveLocalThumbnailUrl(null)).toBeNull();
  });

  it('resolves deterministic YouTube hqdefault fallbacks from URLs or explicit IDs', () => {
    expect(resolveYoutubeThumbnailFallback('https://www.youtube.com/watch?v=dQw4w9WgXcQ')).toBe(
      'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
    );
    expect(resolveYoutubeThumbnailFallback('https://youtu.be/9bZkp7q19f0?t=42')).toBe(
      'https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg',
    );
    expect(resolveYoutubeThumbnailFallback('https://www.youtube.com/shorts/abcdefghijk')).toBe(
      'https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg',
    );
    expect(resolveYoutubeThumbnailFallback(null, 'dQw4w9WgXcQ')).toBe(
      'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
    );
    expect(resolveYoutubeThumbnailFallback('https://example.com/article')).toBeNull();
    expect(resolveYoutubeThumbnailFallback(null, 'bad-id')).toBeNull();
  });

  it('prefers local thumbnail_media_id -> item thumbnail -> podcast feed art -> YouTube fallback', () => {
    // 1. Local downloaded media asset wins over remote thumbnail_url, while malformed IDs fall through
    expect(
      resolvePreferredItemThumbnail({
        thumbnail_media_id: 'local-1',
        thumbnail_url: 'https://cdn.example.com/remote.jpg',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
    ).toBe('/api/v1/media/local-1');
    expect(
      resolvePreferredItemThumbnail({
        thumbnail_media_id: '../escape',
        thumbnail_url: 'https://cdn.example.com/remote.jpg',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
    ).toBe('https://cdn.example.com/remote.jpg');
    expect(
      resolvePreferredItemThumbnail({
        thumbnail_media_id: 'bad/id',
        thumbnail_url: null,
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
    ).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');

    // 2. Non-icon item thumbnail wins over podcast feed thumbnail
    expect(
      resolvePreferredItemThumbnail(
        {
          thumbnail_url: 'https://cdn.example.com/ep.jpg',
          feed_thumbnail_url: 'https://cdn.example.com/show.jpg',
          entry_kind: 'podcast_episode',
        },
        { includePodcastFeedFallback: true, feedType: 'podcast' },
      ),
    ).toBe('https://cdn.example.com/ep.jpg');

    // 3. Podcast feed fallback triggers for podcast feeds & podcast_episode entries, but NEVER YouTube avatars
    expect(
      resolvePreferredItemThumbnail(
        {
          thumbnail_url: null,
          feed_thumbnail_url: 'https://cdn.example.com/show.jpg',
          entry_kind: 'podcast_episode',
        },
        { includePodcastFeedFallback: true },
      ),
    ).toBe('https://cdn.example.com/show.jpg');

    expect(
      resolvePreferredItemThumbnail(
        {
          thumbnail_url: 'https://show.example/favicon.ico',
          feed_thumbnail_url: 'https://cdn.example.com/show.jpg',
          entry_kind: 'article',
        },
        { includePodcastFeedFallback: true, feedType: 'podcast' },
      ),
    ).toBe('https://cdn.example.com/show.jpg');

    expect(
      resolvePreferredItemThumbnail(
        {
          thumbnail_url: null,
          feed_thumbnail_url: 'https://yt3.googleusercontent.com/avatar=s900',
          entry_kind: 'article',
          url: 'https://example.com/not-youtube',
        },
        { includePodcastFeedFallback: true, feedType: 'youtube' },
      ),
    ).toBeNull();

    // 4. Audio player mode (`includeAnyMediaFeedFallback`) allows YouTube channel art too
    expect(
      resolvePreferredItemThumbnail(
        {
          thumbnail_url: null,
          feed_thumbnail_url: 'https://yt3.googleusercontent.com/avatar=s900',
          entry_kind: 'article',
          url: 'https://example.com/audio',
        },
        { includeAnyMediaFeedFallback: true, feedType: 'youtube' },
      ),
    ).toBe('https://yt3.googleusercontent.com/avatar=s900');

    // 5. YouTube fallback works when thumbnail_url is missing
    expect(
      resolvePreferredItemThumbnail({
        thumbnail_url: null,
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
    ).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
  });

  it('computes secondary fallback when local media fails and resolves usable artwork', () => {
    expect(
      resolveSecondaryItemThumbnailFallback(
        {
          thumbnail_media_id: 'local-1',
          thumbnail_url: 'https://cdn.example.com/remote.jpg',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        },
        '/api/v1/media/local-1',
      ),
    ).toBe('https://cdn.example.com/remote.jpg');

    expect(
      resolveSecondaryItemThumbnailFallback(
        {
          thumbnail_media_id: 'local-1',
          thumbnail_url: null,
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        },
        '/api/v1/media/local-1',
      ),
    ).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');

    expect(
      resolveSecondaryItemThumbnailFallback(
        {
          thumbnail_url: 'https://cdn.example.com/broken-ep.jpg',
          feed_thumbnail_url: 'https://cdn.example.com/show.jpg',
          entry_kind: 'podcast_episode',
        },
        'https://cdn.example.com/broken-ep.jpg',
        { includePodcastFeedFallback: true },
      ),
    ).toBe('https://cdn.example.com/show.jpg');

    expect(
      resolvePreferredUsableArtwork({
        thumbnail_media_id: 'local-art',
        thumbnail_url: 'http://insecure.example/a.jpg',
      }),
    ).toBe('/api/v1/media/local-art');
    expect(
      resolvePreferredUsableArtwork({
        thumbnail_media_id: null,
        thumbnail_url: 'https://cdn.example.com/lead.jpg',
      }),
    ).toBe('https://cdn.example.com/lead.jpg');
    expect(
      resolvePreferredUsableArtwork({
        thumbnail_media_id: null,
        thumbnail_url: 'https://cdn.example.com/favicon.ico',
      }),
    ).toBeNull();
  });
});
