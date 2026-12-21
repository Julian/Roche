import { describe, expect, it } from 'vitest';
import type { Feed, ItemDetail, ItemReaderPayload, PodcastChapter } from '../api/types';
import {
  buildAudioPlayPayload,
  buildSmartTubeVideoTarget,
  canAutoTrackReaderScroll,
  deriveReaderItemMeta,
  markReaderPayloadFinished,
  markReaderPayloadUnfinished,
  mergeReaderDetail,
  resolveActiveChapterIndex,
  resolveVideoPodcastPlayback,
  shouldReenableAutoFinishAfterFetch,
} from './readerItem';

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-1',
    feed_type: 'rss',
    title: 'Editorial Essays',
    url: 'https://editorial.example/rss.xml',
    site_url: 'https://editorial.example',
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    unread_count: 0,
    consumed_count: 0,
    entry_count: 0,
    latest_entry_at: null,
    created_at: '2026-01-01T00:00:00Z',
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
    volume_boost: null,
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: null,
    ...overrides,
  };
}

function makeDetail(overrides: Partial<ItemDetail> = {}): ItemDetail {
  return {
    id: 'item-1',
    entry_kind: 'article',
    feed_id: 'feed-1',
    feed_url: 'https://editorial.example/rss.xml',
    feed_site_url: 'https://editorial.example',
    feed_title: 'Editorial Essays',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    title: 'On Clean Architecture',
    url: 'https://editorial.example/clean-arch',
    author: 'Ada Lovelace',
    published_at: '2026-10-01T00:00:00Z',
    created_at: '2026-10-01T00:00:00Z',
    summary: 'Summary',
    content_html: '<p>Hello</p>',
    thumbnail_url: null,
    audio_url: null,
    video_url: null,
    content_type: 'article',
    status: 'unread',
    inbox_state: 'unread',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    tag_names: [],
    discussions: [],
    tags: [],
    media: [],
    metadata: null,
    ...overrides,
  };
}

function makePayload(overrides: Partial<ItemReaderPayload> = {}): ItemReaderPayload {
  return {
    detail: makeDetail(),
    feed: makeFeed(),
    feed_title_plain: 'Editorial Essays',
    title_html: 'On Clean Architecture',
    title_plain: 'On Clean Architecture',
    favicon_candidates: [],
    summary_html: null,
    content_html: '<p>Hello world</p>',
    reading_minutes: 5,
    triage_state: 'new',
    is_consumed: false,
    can_rank: true,
    rank_slug: 'articles',
    entry_release_year: null,
    entry_arxiv_id: null,
    pdf_media_id: null,
    video_media_id: null,
    audio_media_id: null,
    video_url: null,
    metadata: null,
    fetch_error: null,
    chapters: [],
    pdf_mode: null,
    pdf_unextracted: false,
    discussions: [],
    ...overrides,
  };
}

describe('deriveReaderItemMeta', () => {
  it('returns safe defaults for null payloads', () => {
    const meta = deriveReaderItemMeta(null);
    expect(meta.isFinished).toBe(false);
    expect(meta.isDismissed).toBe(false);
    expect(meta.isVideo).toBe(false);
    expect(meta.hasAudio).toBe(false);
    expect(meta.canFetchFullArticle).toBe(false);
    expect(meta.canToggleFeedFullContent).toBe(false);
    expect(meta.canResumeScroll).toBe(false);
    expect(meta.compareHref).toBeNull();
    expect(meta.chapters).toEqual([]);
  });

  it('derives RSS article capabilities, author deduplication, resume bounds, and fetch error notice', () => {
    const payload = makePayload({
      detail: makeDetail({ author: 'editorial essays', read_progress: 0.42 }),
      fetch_error: {
        kind: 'bot_challenge',
        message: 'Blocked by Cloudflare',
        provider: 'Cloudflare',
      },
    });
    const meta = deriveReaderItemMeta(payload);
    expect(meta.showAuthor).toBe(false);
    expect(meta.canFetchFullArticle).toBe(true);
    expect(meta.canToggleFeedFullContent).toBe(true);
    expect(meta.canResumeScroll).toBe(true);
    expect(meta.compareHref).toBe('/rank/articles?focus=item-1');
    expect(meta.fetchErrorNotice?.isBotChallenge).toBe(true);

    // Resume threshold boundaries
    expect(
      deriveReaderItemMeta(makePayload({ detail: makeDetail({ read_progress: 0.04 }) }))
        .canResumeScroll,
    ).toBe(false);
    expect(
      deriveReaderItemMeta(makePayload({ detail: makeDetail({ read_progress: 0.95 }) }))
        .canResumeScroll,
    ).toBe(false);

    // PDF disables full-article fetch; non-RSS feed disables feed full-content toggle
    expect(
      deriveReaderItemMeta(makePayload({ pdf_media_id: 'pdf-1' })).canFetchFullArticle,
    ).toBe(false);
    expect(
      deriveReaderItemMeta(makePayload({ feed: makeFeed({ feed_type: 'podcast' }) }))
        .canToggleFeedFullContent,
    ).toBe(false);
  });

  it('derives YouTube video metadata and deduplicates hero channel name against feed and author', () => {
    const ytPayload = makePayload({
      detail: makeDetail({
        content_type: 'video',
        entry_kind: 'video',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        duration: 215,
        author: '3Blue1Brown',
        feed_title: '3Blue1Brown',
      }),
      feed: makeFeed({ feed_type: 'youtube', title: '3Blue1Brown' }),
      feed_title_plain: '3Blue1Brown',
    });
    const meta = deriveReaderItemMeta(ytPayload);
    expect(meta.isVideo).toBe(true);
    expect(meta.isYouTubeVideo).toBe(true);
    expect(meta.youtubeVideoId).toBe('dQw4w9WgXcQ');
    expect(meta.durationDisplay).toBe('3:35');
    expect(meta.videoChannelName).toBe('3Blue1Brown');
    expect(meta.videoHeroChannelName).toBeNull();
    expect(meta.canFetchFullArticle).toBe(false);

    // Standalone YouTube video without feed shows hero channel only if distinct from shown author
    const standaloneYt = makePayload({
      detail: makeDetail({
        content_type: 'video',
        entry_kind: 'video',
        url: 'https://youtu.be/dQw4w9WgXcQ',
        author: 'Host',
        feed_title: 'Channel Name',
      }),
      feed: null,
      feed_title_plain: null,
    });
    const standaloneMeta = deriveReaderItemMeta(standaloneYt);
    expect(standaloneMeta.videoHeroChannelName).toBe('Channel Name');
  });

  it('distinguishes video-only podcasts from dual audio+video podcasts', () => {
    const videoOnlyPodcast = makePayload({
      detail: makeDetail({
        content_type: 'video',
        entry_kind: 'podcast_episode',
        video_url: 'https://cdn.example/ep1.mp4',
        audio_url: null,
      }),
      feed: makeFeed({ feed_type: 'podcast' }),
    });
    const videoOnlyMeta = deriveReaderItemMeta(videoOnlyPodcast);
    expect(videoOnlyMeta.videoSrc).toBe('https://cdn.example/ep1.mp4');
    expect(videoOnlyMeta.isVideoPodcast).toBe(true);
    expect(videoOnlyMeta.isPlayableAudio).toBe(true);
    expect(videoOnlyMeta.hasAudio).toBe(false);

    const dualPodcast = makePayload({
      detail: makeDetail({
        content_type: 'video',
        entry_kind: 'podcast_episode',
        video_url: 'https://cdn.example/ep1.mp4',
        audio_url: 'https://cdn.example/ep1.mp3',
      }),
      video_media_id: 'vid-media-1',
      feed: makeFeed({ feed_type: 'podcast' }),
    });
    const dualMeta = deriveReaderItemMeta(dualPodcast);
    expect(dualMeta.videoSrc).toBe('/api/v1/media/vid-media-1');
    expect(dualMeta.hasAudio).toBe(true);
  });
});

describe('readerItem payload and media helpers', () => {
  it('preserves enriched reader fields when merging or unfinishing details', () => {
    const current = makePayload({
      detail: makeDetail({
        video_url: 'https://cdn.example/video.mp4',
        metadata: { description: 'Rich meta' },
        author: 'Original Author',
        feed_title: 'Original Feed',
      }),
    });
    const finished = markReaderPayloadFinished(current);
    expect(finished.triage_state).toBe('finished');
    expect(finished.is_consumed).toBe(true);
    expect(finished.detail.read_progress).toBe(1);
    expect(finished.detail.in_want_to_read).toBe(false);

    const sparseUpdated = makeDetail({
      is_finished: false,
      read_progress: 0,
      video_url: null,
      metadata: null,
      author: null,
      feed_title: null,
    });
    const merged = mergeReaderDetail(current, sparseUpdated);
    expect(merged.video_url).toBe('https://cdn.example/video.mp4');
    expect(merged.metadata).toEqual({ description: 'Rich meta' });
    expect(merged.author).toBe('Original Author');
    expect(merged.feed_title).toBe('Original Feed');

    const unfinished = markReaderPayloadUnfinished(finished, sparseUpdated);
    expect(unfinished.triage_state).toBe('new');
    expect(unfinished.is_consumed).toBe(false);
    expect(unfinished.detail.author).toBe('Original Author');
  });

  it('gates scroll auto-tracking by content type, pdf mode, fetch state, and audio playback', () => {
    const article = makePayload();
    expect(
      canAutoTrackReaderScroll({
        data: article,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: 'extracted',
        isAudioPlaying: false,
      }),
    ).toBe(true);

    expect(
      canAutoTrackReaderScroll({
        data: article,
        fetchingFull: true,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);

    expect(
      canAutoTrackReaderScroll({
        data: article,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: 'pdf',
        isAudioPlaying: false,
      }),
    ).toBe(false);

    expect(
      canAutoTrackReaderScroll({
        data: article,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: true,
      }),
    ).toBe(false);

    expect(
      canAutoTrackReaderScroll({
        data: article,
        fetchingFull: false,
        directVideoUrl: 'https://cdn.example/clip.mp4',
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);
  });

  it('resolves video podcast playback preferences and active chapter index', () => {
    expect(
      resolveVideoPodcastPlayback({
        isVideoPodcast: false,
        feedPref: { custom_playback_speed: 1.75, skip_intro_secs: 30, skip_ending_secs: 15 },
        globalRate: 1.5,
      }),
    ).toEqual({ playbackRate: 1, skipIntroSecs: 0, skipEndingSecs: 0 });

    expect(
      resolveVideoPodcastPlayback({
        isVideoPodcast: true,
        feedPref: { custom_playback_speed: null, skip_intro_secs: 20, skip_ending_secs: 10 },
        globalRate: 1.5,
      }),
    ).toEqual({ playbackRate: 1.5, skipIntroSecs: 20, skipEndingSecs: 10 });

    const chapters: PodcastChapter[] = [
      { title: 'Intro', start_ms: 0 },
      { title: 'Main', start_ms: 60_000 },
    ];
    expect(
      resolveActiveChapterIndex({
        hasData: true,
        chapters,
        isAudioLoaded: true,
        audioCurrentTime: 75,
        hasVideoSrc: true,
        videoCurrentTime: 10,
      }),
    ).toBe(1);
    expect(
      resolveActiveChapterIndex({
        hasData: true,
        chapters,
        isAudioLoaded: false,
        audioCurrentTime: null,
        hasVideoSrc: true,
        videoCurrentTime: 10,
      }),
    ).toBe(0);
    expect(
      resolveActiveChapterIndex({
        hasData: true,
        chapters,
        isAudioLoaded: false,
        audioCurrentTime: null,
        hasVideoSrc: false,
        videoCurrentTime: -1,
      }),
    ).toBe(-1);
  });

  it('decides auto-finish re-enable after fetch and builds SmartTube / audio payloads', () => {
    expect(
      shouldReenableAutoFinishAfterFetch({
        maxScroll: 200,
        shouldUndoAutoFinish: false,
        updatedTriageState: 'new',
      }),
    ).toBe(true);
    expect(
      shouldReenableAutoFinishAfterFetch({
        maxScroll: 0,
        shouldUndoAutoFinish: false,
        updatedTriageState: 'new',
      }),
    ).toBe(false);
    expect(
      shouldReenableAutoFinishAfterFetch({
        maxScroll: 0,
        shouldUndoAutoFinish: true,
        updatedTriageState: 'new',
      }),
    ).toBe(true);

    const payload = makePayload({
      detail: makeDetail({
        audio_url: 'https://cdn.example/audio.mp3',
        duration: 1200,
        read_progress: 0.25,
      }),
    });
    const meta = deriveReaderItemMeta(payload);
    expect(buildSmartTubeVideoTarget(payload, 'Editorial Essays')).toEqual({
      url: 'https://editorial.example/clean-arch',
      itemId: 'item-1',
      title: 'On Clean Architecture',
      channel: 'Editorial Essays',
      readProgress: 0.25,
      duration: 1200,
    });

    const triggerEl = {} as HTMLElement;
    const audioPayload = buildAudioPlayPayload({
      data: payload,
      meta,
      triggerEl,
      startTimeSeconds: 90,
    });
    expect(audioPayload.itemId).toBe('item-1');
    expect(audioPayload.feed).toBe('Editorial Essays');
    expect(audioPayload.startTimeSeconds).toBe(90);
    expect(audioPayload.triggerEl).toBe(triggerEl);
  });
});
