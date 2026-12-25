import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  WANT_TO_WATCH_VIDEOS_SLUG,
} from '../api/types';
import {
  addItemToQueue,
  attachProseVideoEmbedHandlers,
  backfillYouTubeFeed,
  computeInitialBackfillMaxPages,
  computeVideoResumeSeconds,
  DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES,
  defaultQueueCollectionIdForItem,
  describeFeedExternalLink,
  externalOnlyVideoHref,
  extractYouTubeVideoId,
  formatBackfillToast,
  isUnmodifiedPrimaryClick,
  isVideoItem,
  isYouTubeChannelInput,
  isYouTubeUrl,
  isYouTubeVideoUrl,
  removeItemFromQueue,
  resolveDirectVideoUrl,
  resolveFeedExternalHref,
  resolveFeedExternalLabel,
  shouldAutoBackfillYouTube,
  videoExternalHref,
} from './video';

describe('video and YouTube utilities', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('recognizes YouTube channel inputs and video URLs', () => {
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
    const ytItem = {
      content_type: 'video' as const,
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    };
    const malformedYtItem = {
      content_type: 'video' as const,
      url: 'https://www.youtube.com/watch?v=abc',
    };
    const vimeoItem = { content_type: 'video' as const, url: 'https://vimeo.com/123456' };
    const articleItem = { content_type: 'article' as const, url: 'https://example.com/post' };
    const unsafeVideo = { content_type: 'video' as const, url: 'javascript:alert(1)' };

    expect(videoExternalHref(ytItem)).toBe('https://www.youtube.com/watch?v=dQw4w9WgXcQ');
    expect(videoExternalHref(vimeoItem)).toBe('https://vimeo.com/123456');
    expect(videoExternalHref(articleItem)).toBeNull();
    expect(videoExternalHref(unsafeVideo)).toBeNull();

    // Embeddable YouTube videos route in-app; non-YouTube / unembeddable / videoseries stay external.
    const seriesItem = {
      content_type: 'video' as const,
      url: 'https://www.youtube.com/embed/videoseries?list=PL12345',
    };
    expect(externalOnlyVideoHref(ytItem)).toBeNull();
    expect(externalOnlyVideoHref(malformedYtItem)).toBe('https://www.youtube.com/watch?v=abc');
    expect(externalOnlyVideoHref(seriesItem)).toBe(
      'https://www.youtube.com/embed/videoseries?list=PL12345',
    );
    expect(externalOnlyVideoHref(vimeoItem)).toBe('https://vimeo.com/123456');
    expect(externalOnlyVideoHref(articleItem)).toBeNull();
    expect(externalOnlyVideoHref(unsafeVideo)).toBeNull();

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
          pages_fetched: 1,
          videos_seen: 30,
          existing: 30,
          has_more: true,
        }),
      ),
    ).toBe('No new older videos on that page — click again to keep loading');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 3,
          videos_seen: 90,
          existing: 90,
          has_more: true,
        }),
      ),
    ).toBe('Checked 3 pages with no new older videos — click again to keep loading');

    expect(
      formatBackfillToast(
        backfillRes({
          pages_fetched: 1,
          videos_seen: 12,
          inserted: 0,
          linked: 4,
          existing: 8,
          has_more: true,
        }),
        { visibleAdded: 0, status: 'new' },
      ),
    ).toBe('Linked 4 already-seen videos — switch to All to view');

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
      oldest_published_at: '2025-05-01T12:00:00Z',
      has_more: true,
    });

    const first = await backfillYouTubeFeed('yt-1');
    expect(postSpy).toHaveBeenCalledWith('/api/v1/feeds/yt-1/backfill', {
      continuation: null,
      api_key: null,
      client_version: null,
      oldest_published_at: null,
      max_pages: DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES,
      skip_known_pages: true,
    });
    expect(first.nextCursor).toEqual({
      continuation: 'tok-2',
      apiKey: 'key-1',
      clientVersion: '2.20260101',
      oldestPublishedAt: '2025-05-01T12:00:00Z',
      hasMore: true,
      loadedOnce: true,
      failed: false,
      consecutiveZeroInserts: 0,
      feedUrl: null,
      includeShorts: null,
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
      oldest_published_at: '2025-05-01T11:59:45Z',
      has_more: true,
    });

    const second = await backfillYouTubeFeed('yt-1', first.nextCursor);
    expect(postSpy).toHaveBeenLastCalledWith('/api/v1/feeds/yt-1/backfill', {
      continuation: 'tok-2',
      api_key: 'key-1',
      client_version: '2.20260101',
      oldest_published_at: '2025-05-01T12:00:00Z',
      max_pages: DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES,
      skip_known_pages: true,
    });
    expect(second.nextCursor.oldestPublishedAt).toBe('2025-05-01T11:59:45Z');
    expect(second.nextCursor.hasMore).toBe(true);
    expect(second.nextCursor.loadedOnce).toBe(true);
    expect(second.nextCursor.consecutiveZeroInserts).toBe(1);

    // Existing videos newly linked into a playlist reset consecutiveZeroInserts; !has_more clears oldestPublishedAt
    postSpy.mockResolvedValueOnce({
      feed_id: 'yt-1',
      pages_fetched: 1,
      videos_seen: 20,
      inserted: 0,
      linked: 12,
      existing: 8,
      skipped_shorts: 0,
      continuation: null,
      api_key: 'key-1',
      client_version: '2.20260101',
      oldest_published_at: '2025-04-01T00:00:00Z',
      has_more: false,
    });

    const third = await backfillYouTubeFeed('yt-1', second.nextCursor, { maxPages: 18 });
    expect(postSpy).toHaveBeenLastCalledWith(
      '/api/v1/feeds/yt-1/backfill',
      expect.objectContaining({ max_pages: 18 }),
    );
    expect(third.nextCursor.consecutiveZeroInserts).toBe(0);
    expect(third.nextCursor.failed).toBe(false);
    expect(third.nextCursor.continuation).toBeNull();
    expect(third.nextCursor.oldestPublishedAt).toBeNull();
  });

  it('resolves safe external links and labels for YouTube channels, playlists, Unicode handles, and site_url feeds', () => {
    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw',
        site_url: null,
      }),
    ).toBe('https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw');

    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?playlist_id=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
        site_url: null,
      }),
    ).toBe('https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab');

    // Trailing slash on /playlist/ and empty playlist_id fallback to list
    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/playlist/?playlist_id=&list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
        site_url: null,
      }),
    ).toBe('https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab');

    // XML site_url is normalized instead of opening raw Atom XML
    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw',
        site_url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw',
      }),
    ).toBe('https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw');

    // Percent-encoded Unicode handle, legacy /c/, /user/, and ?user= feeds
    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/@caf%C3%A9/videos',
        site_url: null,
      }),
    ).toBe('https://www.youtube.com/@caf%C3%A9');
    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/c/3Blue1Brown',
        site_url: null,
      }),
    ).toBe('https://www.youtube.com/c/3Blue1Brown');
    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?user=Computerphile',
        site_url: null,
      }),
    ).toBe('https://www.youtube.com/user/Computerphile');

    expect(
      resolveFeedExternalHref({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw',
        site_url: 'https://m.youtube.com/@3Blue1Brown',
      }),
    ).toBe('https://www.youtube.com/@3Blue1Brown');

    expect(
      resolveFeedExternalHref({
        feed_type: 'rss',
        url: 'https://blog.example.com/feed.xml',
        site_url: 'https://blog.example.com/',
      }),
    ).toBe('https://blog.example.com/');

    expect(
      resolveFeedExternalHref({
        feed_type: 'rss',
        url: 'https://blog.example.com/feed.xml',
        site_url: null,
      }),
    ).toBeNull();

    expect(
      resolveFeedExternalHref({
        feed_type: 'rss',
        url: 'https://blog.example.com/feed.xml',
        site_url: 'javascript:alert(1)',
      }),
    ).toBeNull();

    // describeFeedExternalLink derives labels from resolved href (handles playlists and YouTube feeds with external site_url)
    expect(
      describeFeedExternalLink({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?playlist_id=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
        site_url: null,
      }),
    ).toEqual({
      href: 'https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab',
      buttonLabel: 'Open Playlist on YouTube',
      shortLabel: 'YouTube',
      srAction: 'open playlist on YouTube',
    });
    expect(
      describeFeedExternalLink({
        feed_type: 'youtube',
        url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw',
        site_url: 'https://www.3blue1brown.com/',
      }),
    ).toEqual({
      href: 'https://www.3blue1brown.com/',
      buttonLabel: 'Open Site',
      shortLabel: '3blue1brown.com',
      srAction: 'open site',
    });
    expect(
      resolveFeedExternalLabel({ feed_type: 'youtube', url: '', site_url: null }),
    ).toBe('Open on YouTube');
    expect(
      resolveFeedExternalLabel({ feed_type: 'rss', url: '', site_url: 'https://example.com' }),
    ).toBe('Open Site');
  });

  it('guards auto-scroll YouTube backfill against DB pagination, errors, and zero-insert spin', () => {
    const base = {
      isYouTubeFeed: true,
      hasMoreDbPages: false,
      loading: false,
      isBackfilling: false,
      hasError: false,
      itemCount: 15,
      hasNarrowingFilters: false,
      status: 'new',
      cursor: null,
    };

    expect(computeInitialBackfillMaxPages(0)).toBe(DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES);
    expect(computeInitialBackfillMaxPages(100)).toBe(DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES);
    expect(computeInitialBackfillMaxPages(400)).toBe(18);
    expect(computeInitialBackfillMaxPages(5000)).toBe(50);

    expect(shouldAutoBackfillYouTube(base)).toBe(true);
    expect(shouldAutoBackfillYouTube({ ...base, status: 'all' })).toBe(true);
    expect(shouldAutoBackfillYouTube({ ...base, hasError: true })).toBe(false);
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
    expect(
      extractYouTubeVideoId('https://www.youtube.com/embed/videoseries?list=PL12345'),
    ).toBeNull();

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
    expect(computeVideoResumeSeconds(Number.NaN, 600)).toBeUndefined();
    expect(computeVideoResumeSeconds(0.5, Number.POSITIVE_INFINITY)).toBeUndefined();
    expect(computeVideoResumeSeconds(0.05, 10)).toBeUndefined();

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

  it('upgrades prose YouTube poster figures to click-to-play sandboxed iframes, manages focus/close/pause, and keeps captions external', () => {
    class FakeElement {
      tag: string;
      attrs: Record<string, string> = {};
      parentElement: FakeElement | null = null;
      children: FakeElement[] = [];
      className = '';
      textContent = '';
      replacedWith: FakeElement | null = null;
      focused = false;
      listeners = new Map<string, Array<() => void>>();
      constructor(tag: string) {
        this.tag = tag;
      }
      setAttribute(name: string, value: string): void {
        this.attrs[name] = value;
      }
      getAttribute(name: string): string | null {
        return this.attrs[name] ?? null;
      }
      removeAttribute(name: string): void {
        delete this.attrs[name];
      }
      focus(): void {
        this.focused = true;
      }
      addEventListener(type: string, cb: () => void): void {
        const list = this.listeners.get(type) ?? [];
        list.push(cb);
        this.listeners.set(type, list);
      }
      removeEventListener(type: string, cb: () => void): void {
        const list = this.listeners.get(type);
        if (!list) return;
        this.listeners.set(
          type,
          list.filter((fn) => fn !== cb),
        );
      }
      appendChild(child: FakeElement): FakeElement {
        child.parentElement = this;
        this.children.push(child);
        return child;
      }
      replaceWith(next: FakeElement): void {
        this.replacedWith = next;
        if (this.parentElement) {
          const idx = this.parentElement.children.indexOf(this);
          if (idx >= 0) {
            next.parentElement = this.parentElement;
            this.parentElement.children[idx] = next;
          }
        }
      }
      closest(selector: string): FakeElement | null {
        let cur: FakeElement | null = this;
        if (selector === 'figure.video-embed a[href]') {
          while (cur) {
            if (cur instanceof FakeAnchor && cur.closest('figure.video-embed')) return cur;
            cur = cur.parentElement;
          }
          return null;
        }
        if (selector === 'figure.video-embed') {
          while (cur) {
            if (cur.tag === 'figure' && cur.className === 'video-embed') return cur;
            cur = cur.parentElement;
          }
          return null;
        }
        return null;
      }
      querySelector(selector: string): FakeElement | null {
        if (selector === 'img') {
          return this.children.flatMap((c) => [c, ...c.children]).find((c) => c.tag === 'img') ?? null;
        }
        if (selector === 'figcaption') {
          return this.children.find((c) => c.tag === 'figcaption') ?? null;
        }
        return null;
      }
    }

    class FakeAnchor extends FakeElement {
      href: string;
      constructor(href: string) {
        super('a');
        this.href = href;
      }
    }

    class FakeButton extends FakeElement {
      type = '';
      constructor() {
        super('button');
      }
    }

    const iframePosted: Array<Record<string, unknown>> = [];
    class FakeIframe extends FakeElement {
      src = '';
      title = '';
      allow = '';
      allowFullscreen = false;
      referrerPolicy = '';
      loading = '';
      contentWindow = {
        postMessage: vi.fn((raw: string) => {
          iframePosted.push(JSON.parse(raw) as Record<string, unknown>);
        }),
      } as unknown as Window;
      constructor() {
        super('iframe');
      }
    }

    const windowMessageListeners = new Set<(ev: MessageEvent) => void>();
    vi.stubGlobal('Element', FakeElement);
    vi.stubGlobal('HTMLAnchorElement', FakeAnchor);
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      addEventListener: (type: string, cb: (ev: MessageEvent) => void) => {
        if (type === 'message') windowMessageListeners.add(cb);
      },
      removeEventListener: (type: string, cb: (ev: MessageEvent) => void) => {
        if (type === 'message') windowMessageListeners.delete(cb);
      },
    });
    vi.stubGlobal('document', {
      createElement: (tag: string) => {
        if (tag === 'iframe') return new FakeIframe();
        if (tag === 'button') return new FakeButton();
        return new FakeElement(tag);
      },
    });

    const ytFigure = new FakeElement('figure');
    ytFigure.className = 'video-embed';
    const posterLink = new FakeAnchor('https://www.youtube.com/watch?v=dQw4w9WgXcQ');
    posterLink.setAttribute('target', '_blank');
    const posterImg = new FakeElement('img');
    posterImg.setAttribute('alt', 'Watch on YouTube');
    posterLink.appendChild(posterImg);
    const caption = new FakeElement('figcaption');
    const captionLink = new FakeAnchor('https://www.youtube.com/watch?v=dQw4w9WgXcQ');
    captionLink.textContent = 'Lecture Demo · Watch on YouTube';
    caption.appendChild(captionLink);
    caption.textContent = captionLink.textContent;
    ytFigure.appendChild(posterLink);
    ytFigure.appendChild(caption);

    const vimeoFigure = new FakeElement('figure');
    vimeoFigure.className = 'video-embed';
    const vimeoLink = new FakeAnchor('https://vimeo.com/123456');
    vimeoFigure.appendChild(vimeoLink);

    let clickHandler: ((e: MouseEvent) => void) | null = null;
    const container = {
      querySelectorAll: (selector: string) => {
        expect(selector).toBe('figure.video-embed a[href]');
        return [posterLink, captionLink, vimeoLink];
      },
      addEventListener: (type: string, cb: (e: MouseEvent) => void) => {
        if (type === 'click') clickHandler = cb;
      },
      removeEventListener: (type: string, cb: (e: MouseEvent) => void) => {
        if (type === 'click' && clickHandler === cb) clickHandler = null;
      },
    } as unknown as HTMLElement;

    const makeClickEvent = (target: FakeElement, overrides: Partial<MouseEvent> = {}) => {
      let defaultPrevented = false;
      return {
        target,
        button: 0,
        metaKey: false,
        ctrlKey: false,
        shiftKey: false,
        altKey: false,
        get defaultPrevented() {
          return defaultPrevented;
        },
        preventDefault() {
          defaultPrevented = true;
        },
        ...overrides,
      } as unknown as MouseEvent;
    };

    const onEmbedPlay = vi.fn();
    const handle = attachProseVideoEmbedHandlers(
      container,
      () => 'Fallback Article',
      undefined,
      onEmbedPlay,
    );

    // YouTube poster omits target="_blank" and gets a clear Play aria-label from figcaption fallback;
    // figcaption and Vimeo links stay external.
    expect(posterLink.getAttribute('target')).toBeNull();
    expect(posterLink.getAttribute('aria-label')).toBe('Play video: Lecture Demo');
    expect(captionLink.getAttribute('target')).toBe('_blank');
    expect(captionLink.getAttribute('rel')).toBe('noopener noreferrer');
    expect(vimeoLink.getAttribute('target')).toBe('_blank');

    // Captions and modified clicks stay external
    const captionEvt = makeClickEvent(captionLink);
    clickHandler!(captionEvt);
    expect(captionEvt.defaultPrevented).toBe(false);
    expect(posterLink.replacedWith).toBeNull();

    const modEvt = makeClickEvent(posterImg, { metaKey: true });
    clickHandler!(modEvt);
    expect(modEvt.defaultPrevented).toBe(false);
    expect(posterLink.replacedWith).toBeNull();

    // Unmodified click on the <img> inside the YouTube poster swaps in-place for a sandboxed iframe
    const playEvt = makeClickEvent(posterImg);
    clickHandler!(playEvt);
    expect(playEvt.defaultPrevented).toBe(true);
    const playerWrap = posterLink.replacedWith;
    expect(playerWrap).not.toBeNull();
    expect(playerWrap!.className).toBe('video-embed-player');
    const frameWrap = playerWrap!.children[0]!;
    expect(frameWrap.className).toBe('video-embed-frame-wrap');
    const iframe = frameWrap.children[0] as FakeIframe;
    expect(iframe).toBeInstanceOf(FakeIframe);
    expect(iframe.src).toContain('https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ');
    expect(iframe.src).toContain('autoplay=1');
    expect(iframe.src).toContain('enablejsapi=1');
    expect(iframe.getAttribute('referrerpolicy')).toBe('strict-origin-when-cross-origin');
    expect(iframe.getAttribute('sandbox')).toContain('allow-scripts');
    expect(iframe.title).toBe('Lecture Demo');
    expect(iframe.focused).toBe(true);
    expect(ytFigure.children).toContain(caption);
    expect(onEmbedPlay).toHaveBeenCalledWith(iframe);

    // pauseAll() queues pauseVideo and flushes on ready
    handle.pauseAll();
    for (const cb of windowMessageListeners) {
      cb({
        origin: 'https://www.youtube-nocookie.com',
        source: iframe.contentWindow,
        data: JSON.stringify({ event: 'onReady' }),
      } as MessageEvent);
    }
    expect(iframePosted.some((m) => m.func === 'pauseVideo')).toBe(true);

    // Clicking "Close player" destroys bridge, restores posterLink, and returns focus
    const controlsWrap = playerWrap!.children[1]!;
    const closeBtn = controlsWrap.children[0] as FakeButton;
    expect(closeBtn.textContent).toBe('Close player');
    expect(closeBtn.getAttribute('aria-label')).toBe('Close player: Lecture Demo');
    for (const cb of closeBtn.listeners.get('click') ?? []) cb();
    expect(ytFigure.children[0]).toBe(posterLink);
    expect(posterLink.focused).toBe(true);
    expect(windowMessageListeners.size).toBe(0);

    // Non-YouTube figure stays external
    const vimeoEvt = makeClickEvent(vimeoLink);
    clickHandler!(vimeoEvt);
    expect(vimeoEvt.defaultPrevented).toBe(false);
    expect(vimeoLink.replacedWith).toBeNull();

    // SmartTube taking over prevents iframe mount
    const castFigure = new FakeElement('figure');
    castFigure.className = 'video-embed';
    const castLink = new FakeAnchor('https://www.youtube.com/watch?v=dQw4w9WgXcQ');
    castFigure.appendChild(castLink);
    const onEmbedPlay2 = vi.fn();
    let castClickHandler: ((e: MouseEvent) => void) | null = null;
    const castContainer = {
      querySelectorAll: () => [castLink],
      addEventListener: (_t: string, cb: (e: MouseEvent) => void) => {
        castClickHandler = cb;
      },
      removeEventListener: () => {
        castClickHandler = null;
      },
    } as unknown as HTMLElement;
    const handle2 = attachProseVideoEmbedHandlers(
      castContainer,
      () => 'Fallback',
      (e) => e.preventDefault(),
      onEmbedPlay2,
    );
    const castEvt = makeClickEvent(castLink);
    castClickHandler!(castEvt);
    expect(castEvt.defaultPrevented).toBe(true);
    expect(castLink.replacedWith).toBeNull();
    expect(onEmbedPlay2).not.toHaveBeenCalled();

    handle.cleanup();
    handle2.cleanup();
    expect(clickHandler).toBeNull();
  });
});
