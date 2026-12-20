import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  WANT_TO_WATCH_VIDEOS_SLUG,
} from '../api/types';
import {
  addItemToQueue,
  backfillYouTubeFeed,
  computeVideoResumeSeconds,
  defaultQueueCollectionIdForItem,
  extractYouTubeVideoId,
  formatBackfillToast,
  isUnmodifiedPrimaryClick,
  isVideoItem,
  isYouTubeChannelId,
  isYouTubeChannelInput,
  isYouTubeHandle,
  isYouTubeUrl,
  isYouTubeVideoUrl,
  removeItemFromQueue,
  resolveDirectVideoUrl,
  shouldAutoBackfillYouTube,
  videoExternalHref,
} from './video';

describe('video and YouTube utilities', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('recognizes YouTube handles (including Unicode), channel IDs, and URLs', () => {
    expect(isYouTubeHandle('@3Blue1Brown')).toBe(true);
    expect(isYouTubeHandle(' @foo.bar_baz-1 ')).toBe(true);
    expect(isYouTubeHandle('@café')).toBe(true);
    expect(isYouTubeHandle('@日本語_123')).toBe(true);
    expect(isYouTubeHandle(`@${'a'.repeat(64)}`)).toBe(true);
    expect(isYouTubeHandle(`@${'a'.repeat(65)}`)).toBe(false);
    expect(isYouTubeHandle('3Blue1Brown')).toBe(false);
    expect(isYouTubeHandle('@')).toBe(false);
    expect(isYouTubeHandle('@.foo')).toBe(false);
    expect(isYouTubeHandle('@-bar')).toBe(false);
    expect(isYouTubeHandle('@_baz')).toBe(false);
    expect(isYouTubeHandle('@has space')).toBe(false);

    expect(isYouTubeChannelId('UCYO_jab_esuFRV4b17AJtAw')).toBe(true);
    expect(isYouTubeChannelId('UCshort')).toBe(false);
    expect(isYouTubeChannelId('ABYO_jab_esuFRV4b17AJtAw')).toBe(false);

    expect(isYouTubeUrl('https://www.youtube.com/watch?v=aircAruvnKk')).toBe(true);
    expect(isYouTubeUrl('https://youtube.com/@3Blue1Brown')).toBe(true);
    expect(isYouTubeUrl('https://m.youtube.com/watch?v=aircAruvnKk')).toBe(true);
    expect(isYouTubeUrl('https://music.youtube.com/watch?v=aircAruvnKk')).toBe(true);
    expect(isYouTubeUrl('https://youtu.be/aircAruvnKk')).toBe(true);
    expect(isYouTubeUrl('https://www.youtube-nocookie.com/embed/aircAruvnKk')).toBe(true);
    expect(isYouTubeUrl('youtube.com/@3Blue1Brown')).toBe(true);
    expect(isYouTubeUrl('youtu.be/aircAruvnKk')).toBe(true);

    expect(isYouTubeUrl('https://notyoutube.com/watch?v=abc')).toBe(false);
    expect(isYouTubeUrl('https://evil.example/youtube.com/watch?v=abc')).toBe(false);
    expect(isYouTubeUrl('https://example.com/feed.xml')).toBe(false);
    expect(isYouTubeUrl('javascript:alert(1)')).toBe(false);
    expect(isYouTubeUrl(null)).toBe(false);

    expect(isYouTubeChannelInput('@3Blue1Brown')).toBe(true);
    expect(isYouTubeChannelInput('@café')).toBe(true);
    expect(isYouTubeChannelInput('UCYO_jab_esuFRV4b17AJtAw')).toBe(true);
    expect(isYouTubeChannelInput('youtube.com/@3Blue1Brown')).toBe(true);
    expect(
      isYouTubeChannelInput(
        'https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
      ),
    ).toBe(true);
    expect(
      isYouTubeChannelInput('youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab'),
    ).toBe(true);
    expect(isYouTubeChannelInput('example.com/rss.xml')).toBe(false);

    expect(isYouTubeVideoUrl('https://www.youtube.com/watch?v=aircAruvnKk')).toBe(true);
    expect(isYouTubeVideoUrl('https://www.youtube.com/shorts/abc123')).toBe(true);
    expect(isYouTubeVideoUrl('https://www.youtube.com/live/abc123')).toBe(true);
    expect(isYouTubeVideoUrl('https://www.youtube-nocookie.com/embed/abc123')).toBe(true);
    expect(isYouTubeVideoUrl('https://www.youtube.com/v/abc123')).toBe(true);
    expect(isYouTubeVideoUrl('https://youtu.be/aircAruvnKk')).toBe(true);
    expect(isYouTubeVideoUrl('https://youtu.be/')).toBe(false);
    expect(isYouTubeVideoUrl('https://www.youtube.com/@3Blue1Brown')).toBe(false);
    expect(isYouTubeVideoUrl('https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw')).toBe(
      false,
    );
    expect(
      isYouTubeVideoUrl(
        'https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
      ),
    ).toBe(false);
  });

  it('detects video items across content_type, kind, entry_kind, and video-shaped YouTube URLs', () => {
    expect(isVideoItem({ content_type: 'video', url: 'https://vimeo.com/12345' })).toBe(true);
    expect(isVideoItem({ kind: 'video', url: 'https://example.com/talk' })).toBe(true);
    expect(isVideoItem({ entry_kind: 'video', url: 'https://example.com/talk' })).toBe(true);
    expect(
      isVideoItem({ content_type: 'article', url: 'https://www.youtube.com/watch?v=abc' }),
    ).toBe(true);
    expect(isVideoItem({ kind: 'article', url: 'https://youtu.be/abc' })).toBe(true);
    expect(isVideoItem({ kind: 'article', url: 'https://www.youtube.com/shorts/abc123' })).toBe(
      true,
    );
    expect(isVideoItem({ kind: 'article', url: 'https://www.youtube.com/live/abc123' })).toBe(true);

    // Channel entries and channel URLs must not be classified as videos
    expect(
      isVideoItem({
        kind: 'channel',
        url: 'https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw',
      }),
    ).toBe(false);
    expect(
      isVideoItem({
        kind: 'channel',
        content_type: 'video',
        url: 'https://www.youtube.com/watch?v=abc',
      }),
    ).toBe(false);
    expect(
      isVideoItem({
        entry_kind: 'channel',
        url: 'https://www.youtube.com/@3Blue1Brown',
      }),
    ).toBe(false);
    expect(
      isVideoItem({
        content_type: 'article',
        url: 'https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw',
      }),
    ).toBe(false);
    expect(isVideoItem({ content_type: 'article', url: 'https://www.youtube.com/@café' })).toBe(
      false,
    );
    expect(
      isVideoItem({
        content_type: 'article',
        url: 'https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
      }),
    ).toBe(false);
    expect(
      isVideoItem({
        url: 'https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
      }),
    ).toBe(false);

    expect(isVideoItem({ content_type: 'article', url: 'https://example.com/essay' })).toBe(false);
    expect(
      isVideoItem({
        content_type: 'audio',
        entry_kind: 'podcast_episode',
        url: 'https://example.com/ep1',
      }),
    ).toBe(false);
    expect(isVideoItem(null)).toBe(false);
  });

  it('computes safe external video hrefs and default queue collection IDs', () => {
    const ytItem = { content_type: 'video' as const, url: 'https://www.youtube.com/watch?v=abc' };
    const articleItem = { content_type: 'article' as const, url: 'https://example.com/post' };
    const unsafeVideo = { content_type: 'video' as const, url: 'javascript:alert(1)' };

    expect(videoExternalHref(ytItem)).toBe('https://www.youtube.com/watch?v=abc');
    expect(videoExternalHref(articleItem)).toBeNull();
    expect(videoExternalHref(unsafeVideo)).toBeNull();

    expect(defaultQueueCollectionIdForItem(ytItem)).toBe(WANT_TO_WATCH_VIDEOS_SLUG);
    expect(defaultQueueCollectionIdForItem({ kind: 'video', url: null })).toBe(
      WANT_TO_WATCH_VIDEOS_SLUG,
    );
    expect(defaultQueueCollectionIdForItem(articleItem)).toBe(WANT_TO_READ_COLLECTION_ID);
  });

  it('routes queue add/remove to want:videos for videos with 404 fallback to want:read', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue(undefined);
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValue(undefined);

    const video = { content_type: 'video' as const, url: 'https://youtu.be/abc' };
    const article = { content_type: 'article' as const, url: 'https://example.com/essay' };

    await expect(addItemToQueue('vid-1', video)).resolves.toBe(WANT_TO_WATCH_VIDEOS_SLUG);
    expect(postSpy).toHaveBeenCalledWith(
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_WATCH_VIDEOS_SLUG)}/entries`,
      { entry_id: 'vid-1' },
    );

    await expect(addItemToQueue('art-1', article)).resolves.toBe(WANT_TO_READ_COLLECTION_ID);
    expect(postSpy).toHaveBeenCalledWith(
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_READ_COLLECTION_ID)}/entries`,
      { entry_id: 'art-1' },
    );

    // Legacy queued video: 404 on want:videos falls back to want:read
    deleteSpy
      .mockRejectedValueOnce(new ApiError({ status: 404, message: 'Not Found' }))
      .mockResolvedValueOnce(undefined);

    await expect(removeItemFromQueue('vid-legacy', video)).resolves.toBe(WANT_TO_READ_SLUG);
    expect(deleteSpy).toHaveBeenNthCalledWith(
      1,
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_WATCH_VIDEOS_SLUG)}/entries/vid-legacy`,
    );
    expect(deleteSpy).toHaveBeenNthCalledWith(
      2,
      `/api/v1/catalog/lists/${encodeURIComponent(WANT_TO_READ_SLUG)}/entries/vid-legacy`,
    );

    // Non-404 errors propagate
    deleteSpy.mockRejectedValueOnce(new ApiError({ status: 500, message: 'Server Error' }));
    await expect(removeItemFromQueue('vid-err', video)).rejects.toThrow('Server Error');
  });

  it('formats YouTube backfill toasts and passes cursor state to the backfill endpoint', async () => {
    const backfillRes = (
      overrides: Partial<import('../api/types').FeedBackfillResponse>,
    ): import('../api/types').FeedBackfillResponse => ({
      feed_id: 'f1',
      pages_fetched: 1,
      videos_seen: 0,
      inserted: 0,
      linked: 0,
      existing: 0,
      skipped_shorts: 0,
      continuation: null,
      api_key: null,
      client_version: null,
      has_more: false,
      ...overrides,
    });

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 1,
          videos_seen: 30,
          inserted: 1,
          existing: 29,
          has_more: true,
        }),
      ),
    ).toBe('Loaded 1 older video');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 2,
          videos_seen: 45,
          inserted: 12,
          existing: 33,
          skipped_shorts: 2,
          has_more: false,
        }),
      ),
    ).toBe('Loaded 12 older videos · reached end of history');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 1,
          videos_seen: 20,
          linked: 12,
          existing: 8,
          has_more: true,
        }),
      ),
    ).toBe('Loaded 12 older videos');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 1,
          videos_seen: 12,
          linked: 1,
          existing: 11,
          has_more: false,
        }),
      ),
    ).toBe('Loaded 1 older video · reached end of history');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 1,
          videos_seen: 10,
          existing: 10,
          has_more: false,
        }),
      ),
    ).toBe('All available videos loaded');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 3,
          videos_seen: 90,
          existing: 90,
          has_more: true,
        }),
      ),
    ).toBe('No new older videos on that page — click again to keep loading');

    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce({
      feed_id: 'yt-1',
      pages_fetched: 2,
      videos_seen: 60,
      inserted: 24,
      existing: 36,
      skipped_shorts: 3,
      continuation: 'tok-2',
      api_key: 'key-1',
      client_version: '2.20260101',
      has_more: true,
    });

    const first = await backfillYouTubeFeed('yt-1');
    expect(postSpy).toHaveBeenCalledWith('/api/v1/feeds/yt-1/backfill', {
      continuation: null,
      api_key: null,
      client_version: null,
      max_pages: 3,
      skip_known_pages: true,
    });
    expect(first.nextCursor).toEqual({
      continuation: 'tok-2',
      apiKey: 'key-1',
      clientVersion: '2.20260101',
      hasMore: true,
      loadedOnce: true,
      failed: false,
      consecutiveZeroInserts: 0,
    });

    postSpy.mockResolvedValueOnce({
      feed_id: 'yt-1',
      pages_fetched: 1,
      videos_seen: 15,
      inserted: 0,
      existing: 15,
      skipped_shorts: 0,
      continuation: 'tok-3',
      api_key: 'key-1',
      client_version: '2.20260101',
      has_more: true,
    });

    const second = await backfillYouTubeFeed('yt-1', first.nextCursor);
    expect(postSpy).toHaveBeenLastCalledWith('/api/v1/feeds/yt-1/backfill', {
      continuation: 'tok-2',
      api_key: 'key-1',
      client_version: '2.20260101',
      max_pages: 3,
      skip_known_pages: true,
    });
    expect(second.nextCursor.hasMore).toBe(true);
    expect(second.nextCursor.loadedOnce).toBe(true);
    expect(second.nextCursor.consecutiveZeroInserts).toBe(1);

    // Existing videos newly linked into a playlist reset consecutiveZeroInserts
    postSpy.mockResolvedValueOnce({
      feed_id: 'yt-1',
      pages_fetched: 1,
      videos_seen: 20,
      inserted: 0,
      linked: 12,
      existing: 8,
      skipped_shorts: 0,
      continuation: 'tok-4',
      api_key: 'key-1',
      client_version: '2.20260101',
      has_more: true,
    });

    const third = await backfillYouTubeFeed('yt-1', second.nextCursor);
    expect(third.nextCursor.consecutiveZeroInserts).toBe(0);
    expect(third.nextCursor.failed).toBe(false);
    expect(third.nextCursor.continuation).toBe('tok-4');
  });

  it('guards auto-scroll YouTube backfill against DB pagination, errors, and zero-insert spin', () => {
    const base = {
      isYouTubeFeed: true,
      hasMoreDbPages: false,
      loading: false,
      isBackfilling: false,
      itemCount: 15,
      hasNarrowingFilters: false,
      status: 'new',
      cursor: null,
    };

    expect(shouldAutoBackfillYouTube(base)).toBe(true);
    expect(shouldAutoBackfillYouTube({ ...base, status: 'all' })).toBe(true);
    expect(shouldAutoBackfillYouTube({ ...base, isYouTubeFeed: false })).toBe(false);
    expect(shouldAutoBackfillYouTube({ ...base, hasMoreDbPages: true })).toBe(false);
    expect(shouldAutoBackfillYouTube({ ...base, loading: true })).toBe(false);
    expect(shouldAutoBackfillYouTube({ ...base, isBackfilling: true })).toBe(false);
    expect(shouldAutoBackfillYouTube({ ...base, itemCount: 0 })).toBe(false);
    expect(shouldAutoBackfillYouTube({ ...base, hasNarrowingFilters: true })).toBe(false);
    expect(shouldAutoBackfillYouTube({ ...base, status: 'dismissed' })).toBe(false);
    expect(
      shouldAutoBackfillYouTube({
        ...base,
        cursor: {
          continuation: null,
          apiKey: null,
          clientVersion: null,
          hasMore: false,
          loadedOnce: true,
        },
      }),
    ).toBe(false);
    expect(
      shouldAutoBackfillYouTube({
        ...base,
        cursor: {
          continuation: 'tok',
          apiKey: null,
          clientVersion: null,
          hasMore: true,
          loadedOnce: true,
          failed: true,
        },
      }),
    ).toBe(false);
    expect(
      shouldAutoBackfillYouTube({
        ...base,
        cursor: {
          continuation: 'tok',
          apiKey: null,
          clientVersion: null,
          hasMore: true,
          loadedOnce: true,
          consecutiveZeroInserts: 1,
        },
      }),
    ).toBe(false);
  });

  it('extracts and validates 11-character YouTube video IDs across supported URL shapes', () => {
    // Standard watch URLs across hosts and query parameters
    expect(extractYouTubeVideoId('https://www.youtube.com/watch?v=aircAruvnKk')).toBe(
      'aircAruvnKk',
    );
    expect(extractYouTubeVideoId('https://www.youtube.com/watch?v=&v=aircAruvnKk')).toBe(
      'aircAruvnKk',
    );
    expect(extractYouTubeVideoId('https://youtube.com/watch?v=dQw4w9WgXcQ&t=42s&list=PL123')).toBe(
      'dQw4w9WgXcQ',
    );
    expect(extractYouTubeVideoId('https://m.youtube.com/watch?feature=share&v=A1b2C3_d4-E')).toBe(
      'A1b2C3_d4-E',
    );
    expect(extractYouTubeVideoId('https://music.youtube.com/watch?v=9bZkp7q19f0')).toBe(
      '9bZkp7q19f0',
    );
    expect(extractYouTubeVideoId('youtube.com/watch?v=aircAruvnKk')).toBe('aircAruvnKk');

    // Short youtu.be URLs
    expect(extractYouTubeVideoId('https://youtu.be/aircAruvnKk')).toBe('aircAruvnKk');
    expect(extractYouTubeVideoId('https://www.youtu.be/A1b2C3_d4-E?t=90')).toBe('A1b2C3_d4-E');
    expect(extractYouTubeVideoId('youtu.be/aircAruvnKk/')).toBe('aircAruvnKk');

    // Path-based video URLs: shorts, live, embed, v (case-insensitive prefix)
    expect(extractYouTubeVideoId('https://www.youtube.com/shorts/aircAruvnKk')).toBe(
      'aircAruvnKk',
    );
    expect(extractYouTubeVideoId('https://www.youtube.com/shorts/aircAruvnKk?feature=share')).toBe(
      'aircAruvnKk',
    );
    expect(extractYouTubeVideoId('https://www.youtube.com/live/A1b2C3_d4-E')).toBe('A1b2C3_d4-E');
    expect(
      extractYouTubeVideoId('https://www.youtube-nocookie.com/embed/aircAruvnKk?rel=0'),
    ).toBe('aircAruvnKk');
    expect(extractYouTubeVideoId('https://www.youtube.com/v/aircAruvnKk')).toBe('aircAruvnKk');
    expect(extractYouTubeVideoId('https://www.youtube.com/EMBED/aircAruvnKk')).toBe('aircAruvnKk');

    // Invalid IDs (wrong length or disallowed characters)
    expect(extractYouTubeVideoId('https://www.youtube.com/watch?v=short')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/watch?v=tooLongVideoId123')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/watch?v=bad!chars!!')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/watch')).toBeNull();
    expect(extractYouTubeVideoId('https://youtu.be/')).toBeNull();
    expect(extractYouTubeVideoId('https://youtu.be//aircAruvnKk')).toBeNull();
    expect(extractYouTubeVideoId('https://youtu.be/short')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/watch?v=%20aircAruvnKk')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/shorts//aircAruvnKk')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/shorts/abc123')).toBeNull();
    expect(extractYouTubeVideoId('https://www.youtube.com/embed/abc$1234567')).toBeNull();

    // Non-video YouTube URLs and non-YouTube URLs
    expect(extractYouTubeVideoId('https://www.youtube.com/@3Blue1Brown')).toBeNull();
    expect(
      extractYouTubeVideoId('https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw'),
    ).toBeNull();
    expect(
      extractYouTubeVideoId(
        'https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
      ),
    ).toBeNull();
    expect(extractYouTubeVideoId('https://vimeo.com/12345678901')).toBeNull();
    expect(extractYouTubeVideoId('https://notyoutube.com/watch?v=aircAruvnKk')).toBeNull();
    expect(extractYouTubeVideoId('javascript:alert(1)')).toBeNull();
    expect(extractYouTubeVideoId('')).toBeNull();
    expect(extractYouTubeVideoId('   ')).toBeNull();
    expect(extractYouTubeVideoId(null)).toBeNull();
    expect(extractYouTubeVideoId(undefined)).toBeNull();
  });

  it('computes video resume seconds and detects unmodified primary clicks', () => {
    expect(computeVideoResumeSeconds(0.5, 600)).toBe(300);
    expect(computeVideoResumeSeconds(0.03, 600)).toBe(18);
    expect(computeVideoResumeSeconds(0.029, 600)).toBeUndefined();
    expect(computeVideoResumeSeconds(0.02, 600)).toBeUndefined();
    expect(computeVideoResumeSeconds(0.98, 600)).toBeUndefined();
    expect(computeVideoResumeSeconds(0.5, 0)).toBeUndefined();
    expect(computeVideoResumeSeconds(null, 600)).toBeUndefined();
    expect(computeVideoResumeSeconds(0.5, null)).toBeUndefined();

    expect(
      isUnmodifiedPrimaryClick({
        metaKey: false,
        ctrlKey: false,
        shiftKey: false,
        altKey: false,
        button: 0,
      }),
    ).toBe(true);
    expect(
      isUnmodifiedPrimaryClick({
        metaKey: true,
        ctrlKey: false,
        shiftKey: false,
        altKey: false,
        button: 0,
      }),
    ).toBe(false);
    expect(
      isUnmodifiedPrimaryClick({
        metaKey: false,
        ctrlKey: false,
        shiftKey: false,
        altKey: false,
        button: 1,
      }),
    ).toBe(false);
  });

  it('resolves validated direct public video enclosure URLs while rejecting YouTube and unsafe schemes', () => {
    expect(
      resolveDirectVideoUrl({
        video_url: 'https://cdn.example.com/episodes/ep1.mp4',
      }),
    ).toBe('https://cdn.example.com/episodes/ep1.mp4');

    expect(
      resolveDirectVideoUrl({
        detail: { video_url: 'https://cdn.example.com/episodes/ep2.webm' },
      }),
    ).toBe('https://cdn.example.com/episodes/ep2.webm');

    expect(
      resolveDirectVideoUrl({
        metadata: { video_url: 'https://cdn.example.com/episodes/ep3.m4v' },
      }),
    ).toBe('https://cdn.example.com/episodes/ep3.m4v');

    expect(
      resolveDirectVideoUrl({
        detail: { metadata: { video_url: 'https://cdn.example.com/episodes/ep4.mp4' } },
      }),
    ).toBe('https://cdn.example.com/episodes/ep4.mp4');

    // Rejects YouTube watch links, synthetic local hosts, and non-HTTP schemes
    expect(
      resolveDirectVideoUrl({
        video_url: 'https://www.youtube.com/watch?v=aircAruvnKk',
        detail: { metadata: { video_url: 'https://cdn.example.com/fallback.mp4' } },
      }),
    ).toBe('https://cdn.example.com/fallback.mp4');

    expect(resolveDirectVideoUrl({ video_url: 'javascript:alert(1)' })).toBeNull();
    expect(resolveDirectVideoUrl({ video_url: 'data:text/html,<script>alert(1)</script>' })).toBeNull();
    expect(resolveDirectVideoUrl({ video_url: 'https://roche.local/video.mp4' })).toBeNull();
    expect(resolveDirectVideoUrl({ video_url: 'https://user:pass@cdn.example.com/ep.mp4' })).toBeNull();
    expect(resolveDirectVideoUrl(null)).toBeNull();
  });
});
