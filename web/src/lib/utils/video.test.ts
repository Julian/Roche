import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  WANT_TO_WATCH_VIDEOS_SLUG,
} from '../api/types';
import {
  addItemToQueue,
  defaultQueueCollectionIdForItem,
  isVideoItem,
  isYouTubeChannelId,
  isYouTubeChannelInput,
  isYouTubeHandle,
  isYouTubeUrl,
  isYouTubeVideoUrl,
  removeItemFromQueue,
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
});
