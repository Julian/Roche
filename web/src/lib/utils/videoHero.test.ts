import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { endpoints } from '../api/endpoints';
import type { TvDevice } from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import { createVideoHeroController, type VideoHeroSource } from './videoHero.svelte';

const TV_DEVICE: TvDevice = {
  id: 'tv-1',
  name: 'Living Room TV',
  created_at: '2026-01-01T00:00:00Z',
  updated_at: '2026-01-01T00:00:00Z',
};

describe('createVideoHeroController', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    dearrow.resetForTests();
    smartTube.reset();
  });

  afterEach(() => {
    dearrow.resetForTests();
    smartTube.reset();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('resolves YouTube ID, fallback thumbnails, DeArrow overrides, and applyDeArrowTitle=false', async () => {
    vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
      entries: {
        dQw4w9WgXcQ: {
          video_id: 'dQw4w9WgXcQ',
          title: 'Clean Title',
          title_is_original: false,
          thumbnail_timestamp: 15,
          thumbnail_is_original: false,
          thumbnail_is_crowdsourced: true,
          thumbnail_url:
            'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=15',
        },
      },
      failed_ids: [],
    });
    dearrow.setEnabled(true);

    let source: VideoHeroSource | null = {
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      originalTitle: 'CLICKBAIT TITLE',
      titleHtml: '<em>CLICKBAIT</em>',
      originalThumbnailUrl: null,
      durationSeconds: 300,
    };

    const hero = createVideoHeroController({
      getSource: () => source,
    });

    expect(hero.youtubeVideoId).toBe('dQw4w9WgXcQ');
    expect(hero.isYouTubeVideo).toBe(true);
    expect(hero.durationDisplay).toBe('5:00');
    expect(hero.thumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(hero.fallbackThumbnailUrl).toBeNull();

    await vi.runAllTimersAsync();

    expect(hero.displayTitlePlain).toBe('Clean Title');
    expect(hero.thumbnailUrl).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=15',
    );
    expect(hero.fallbackThumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(hero.dearrowToggle.canToggle).toBe(true);
    expect(hero.dearrowToggle.scope).toBe('both');

    // Mounting the embed hides thumbnail toggle scope while preserving title toggle scope
    hero.embedActive = true;
    expect(hero.dearrowToggle.scope).toBe('title');

    // Toggle Show original
    hero.toggleDeArrowOriginal();
    expect(hero.displayTitlePlain).toBe('CLICKBAIT TITLE');
    expect(hero.dearrowState?.isShowingOriginal).toBe(true);

    // Toggle back, then disable applyDeArrowTitle (e.g., podcast episode with linked YouTube video)
    hero.toggleDeArrowOriginal();
    hero.embedActive = false;
    source = { ...source, applyDeArrowTitle: false };
    expect(hero.displayTitlePlain).toBe('CLICKBAIT TITLE');
    expect(hero.displayTitleHtml).toBe('<em>CLICKBAIT</em>');
    expect(hero.dearrowToggle.scope).toBe('thumbnail');

    // Failing the primary thumbnail disables thumbnail-only toggle until resetForNavigation
    hero.setFailedPrimaryThumb(hero.thumbnailUrl);
    expect(hero.dearrowToggle.canToggle).toBe(false);
    const prevKey = hero.resetKey;
    hero.resetForNavigation();
    expect(hero.failedPrimaryThumbSrc).toBeNull();
    expect(hero.resetKey).toBe(prevKey + 1);
  });

  it('respects entry kind castability filtering when kind is supplied', () => {
    const channelHero = createVideoHeroController({
      getSource: () => ({
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        kind: 'channel',
        originalTitle: 'Some Channel',
        originalThumbnailUrl: null,
      }),
    });
    expect(channelHero.youtubeVideoId).toBeNull();
    expect(channelHero.isYouTubeVideo).toBe(false);

    const videoHero = createVideoHeroController({
      getSource: () => ({
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        kind: 'video',
        originalTitle: 'Some Video',
        originalThumbnailUrl: null,
      }),
    });
    expect(videoHero.youtubeVideoId).toBe('dQw4w9WgXcQ');
    expect(videoHero.isYouTubeVideo).toBe(true);
  });

  it('coordinates castVideo, queueVideoOnTv, handleVideoLinkClick, and bound player actions', () => {
    smartTube.devices = [TV_DEVICE];
    smartTube.selectDevice(TV_DEVICE.id);

    const playSpy = vi.spyOn(smartTube, 'playVideo').mockResolvedValue(true);
    const queueSpy = vi.spyOn(smartTube, 'queueVideo').mockResolvedValue(true);
    const pauseOther = vi.fn();
    const pause = vi.fn();
    const seekAndPlay = vi.fn();
    const teardownForCast = vi.fn<() => number | undefined>(() => 95);

    let itemId: string | null = null;
    const hero = createVideoHeroController({
      getSource: () => ({
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        originalTitle: 'Orig Title',
        originalThumbnailUrl: null,
        heroChannelName: 'Hero Chan',
        castChannelName: 'Cast Chan',
        itemId,
        readProgress: 0.5,
        durationSeconds: 400,
      }),
      onPauseOtherMedia: pauseOther,
    });

    const unbind = hero.bindActions({ pause, teardownForCast, seekAndPlay });

    hero.pause();
    hero.seekAndPlay(42);
    expect(pause).toHaveBeenCalledTimes(1);
    expect(seekAndPlay).toHaveBeenCalledWith(42);

    // Primary click casts using handoff seconds from teardownForCast
    let prevented = false;
    const fakeEvent = {
      button: 0,
      metaKey: false,
      ctrlKey: false,
      shiftKey: false,
      altKey: false,
      get defaultPrevented() {
        return prevented;
      },
      preventDefault() {
        prevented = true;
      },
    } as unknown as MouseEvent;

    hero.handleVideoLinkClick(fakeEvent);
    expect(prevented).toBe(true);
    expect(teardownForCast).toHaveBeenCalledTimes(1);
    expect(pauseOther).toHaveBeenCalledTimes(1);
    expect(playSpy).toHaveBeenCalledWith({
      videoId: 'dQw4w9WgXcQ',
      itemId: null,
      title: 'Orig Title',
      channel: 'Cast Chan',
      startSeconds: 95,
      explicitStart: true,
      duration: 400,
    });

    // Without embedded handoff seconds: teardownForCast is still invoked only once, and unlinked item uses local progress resume
    teardownForCast.mockClear();
    teardownForCast.mockReturnValue(undefined);
    hero.castVideo();
    expect(teardownForCast).toHaveBeenCalledTimes(1);
    expect(playSpy).toHaveBeenLastCalledWith({
      videoId: 'dQw4w9WgXcQ',
      itemId: null,
      title: 'Orig Title',
      channel: 'Cast Chan',
      startSeconds: 200,
      explicitStart: false,
      duration: 400,
    });

    itemId = 'entry-9';
    hero.castVideo();
    expect(playSpy).toHaveBeenLastCalledWith({
      videoId: 'dQw4w9WgXcQ',
      itemId: 'entry-9',
      title: 'Orig Title',
      channel: 'Cast Chan',
      startSeconds: undefined,
      explicitStart: false,
      duration: 400,
    });

    hero.queueVideoOnTv();
    expect(queueSpy).toHaveBeenCalledWith({
      videoId: 'dQw4w9WgXcQ',
      itemId: 'entry-9',
      title: 'Orig Title',
      channel: 'Cast Chan',
    });

    // Unbinding clears live embed/playback state
    hero.embedActive = true;
    hero.playing = true;
    unbind();
    expect(hero.embedActive).toBe(false);
    expect(hero.playing).toBe(false);
  });
});
