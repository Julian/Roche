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
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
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
    linked_sources: [],
    audio_source: null,
    video_source: null,
    group_progress: 0,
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
    expect(meta.podcastTranscriptHref).toBeNull();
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
    expect(meta.fetchErrorNotice?.kicker).toBe('Blocked by Cloudflare anti-bot challenge');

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
    expect(deriveReaderItemMeta(makePayload({ pdf_media_id: 'pdf-1' })).canFetchFullArticle).toBe(
      false,
    );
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

  it('derives validated Podcasting 2.0 transcript links and rejects unsafe schemes or hosts', () => {
    expect(
      deriveReaderItemMeta(
        makePayload({ podcast_transcript_url: 'https://transcripts.example.org/ep1.vtt' }),
      ).podcastTranscriptHref,
    ).toBe('https://transcripts.example.org/ep1.vtt');

    expect(
      deriveReaderItemMeta(
        makePayload({ podcast_transcript_url: 'http://transcripts.example.org/ep1.txt' }),
      ).podcastTranscriptHref,
    ).toBe('http://transcripts.example.org/ep1.txt');

    for (const unsafe of [
      null,
      undefined,
      '',
      'javascript:alert(1)',
      'data:text/plain,hello',
      'file:///etc/passwd',
      '/ep1.vtt',
      '//evil.example/ep1.vtt',
      'https://user:pass@transcripts.example.org/ep1.vtt',
      'https://roche.local/ep1.vtt',
    ]) {
      expect(
        deriveReaderItemMeta(makePayload({ podcast_transcript_url: unsafe })).podcastTranscriptHref,
      ).toBeNull();
    }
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
    expect(finished.group_progress).toBe(1);
    expect(finished.detail.read_progress).toBe(1);
    expect(finished.detail.in_want_to_read).toBe(false);

    const sparseUpdated = makeDetail({
      is_finished: false,
      read_progress: 0.2,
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
    expect(unfinished.group_progress).toBe(0.2);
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

    // Abstract-only research papers must NOT auto-track or auto-finish on summary_html alone.
    const abstractOnlyPaper = makePayload({
      detail: makeDetail({
        entry_kind: 'paper',
        content_type: 'paper',
        url: 'https://arxiv.org/abs/2612.32252',
      }),
      content_html: null,
      summary_html: '<p>Short abstract only.</p>',
    });
    expect(deriveReaderItemMeta(abstractOnlyPaper).isPaper).toBe(true);
    expect(
      canAutoTrackReaderScroll({
        data: abstractOnlyPaper,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);

    // Full extracted paper HTML tracks scroll normally in prose/extracted mode, not in PDF iframe mode.
    const fullHtmlPaper = makePayload({
      detail: makeDetail({
        entry_kind: 'paper',
        content_type: 'paper',
        url: 'https://arxiv.org/abs/2612.32252',
      }),
      content_html: '<h3>1 Introduction</h3><p>Full paper prose.</p>',
      summary_html: '<p>Short abstract only.</p>',
    });
    expect(
      canAutoTrackReaderScroll({
        data: fullHtmlPaper,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: 'extracted',
        isAudioPlaying: false,
      }),
    ).toBe(true);
    expect(
      canAutoTrackReaderScroll({
        data: fullHtmlPaper,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: 'pdf',
        isAudioPlaying: false,
      }),
    ).toBe(false);

    // arXiv URL typed as article must still be treated as a paper (no auto-read on abstract only).
    const articleTypedArxiv = makePayload({
      detail: makeDetail({
        entry_kind: 'article',
        content_type: 'article',
        url: 'https://arxiv.org/html/2612.32252v1',
      }),
      content_html: '   ',
      summary_html: '<p>Abstract only.</p>',
    });
    const articleTypedMeta = deriveReaderItemMeta(articleTypedArxiv);
    expect(articleTypedMeta.isPaper).toBe(true);
    expect(articleTypedMeta.canFetchFullArticle).toBe(true);
    expect(
      canAutoTrackReaderScroll({
        data: articleTypedArxiv,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);

    // arXiv paper with cached PDF but no HTML5 yet can still trigger Fetch Full Paper, whereas
    // non-arXiv PDFs keep canFetchFullArticle false.
    const pdfCachedArxiv = makePayload({
      detail: makeDetail({
        entry_kind: 'paper',
        content_type: 'pdf',
        url: 'https://arxiv.org/abs/2612.32252',
      }),
      pdf_media_id: 'pdf-1',
      content_html: null,
    });
    expect(deriveReaderItemMeta(pdfCachedArxiv).canFetchFullArticle).toBe(true);
    expect(
      canAutoTrackReaderScroll({
        data: { ...pdfCachedArxiv, content_html: '<h3>1 Introduction</h3><p>Full paper.</p>' },
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: 'extracted',
        isAudioPlaying: false,
      }),
    ).toBe(true);
    const nonArxivPdf = makePayload({
      detail: makeDetail({
        entry_kind: 'paper',
        content_type: 'pdf',
        url: 'https://example.org/paper.pdf',
      }),
      pdf_media_id: null,
      content_html: null,
    });
    expect(deriveReaderItemMeta(nonArxivPdf).canFetchFullArticle).toBe(false);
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
        isAudioPlaying: true,
        audioCurrentTime: 75,
        hasVideoSrc: true,
        isVideoPlaying: false,
        videoCurrentTime: 10,
      }),
    ).toBe(1);
    expect(
      resolveActiveChapterIndex({
        hasData: true,
        chapters,
        isAudioLoaded: true,
        isAudioPlaying: false,
        audioCurrentTime: 75,
        hasVideoSrc: true,
        isVideoPlaying: true,
        videoCurrentTime: 10,
      }),
    ).toBe(0);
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
    expect(audioPayload.entryKind).toBe('article');
    expect(audioPayload.feed).toBe('Editorial Essays');
    expect(audioPayload.startTimeSeconds).toBe(90);
    expect(audioPayload.triggerEl).toBe(triggerEl);

    // Linked song audio_source resolves entryKind from matching linked_sources entry
    const linkedSongPayload = makePayload({
      detail: makeDetail({ id: 'vid-song', entry_kind: 'video', content_type: 'video' }),
      linked_sources: [
        {
          entry_id: 'song-linked',
          feed_id: null,
          feed_title: 'Label',
          feed_type: null,
          url: 'https://music.example/song-1',
          title: 'Track 1',
          entry_kind: 'song',
          content_type: 'audio',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 210,
          is_current: false,
          link_origin: 'manual',
        },
      ],
      audio_source: {
        entry_id: 'song-linked',
        feed_id: null,
        feed_title: 'Label',
        audio_url: 'https://cdn.example/song-1.mp3',
        audio_media_id: null,
        artwork_url: null,
        duration: 210,
        read_progress: 0,
        in_audio_queue: false,
      },
    });
    const linkedSongAudio = buildAudioPlayPayload({
      data: linkedSongPayload,
      meta: deriveReaderItemMeta(linkedSongPayload),
      triggerEl,
    });
    expect(linkedSongAudio.itemId).toBe('song-linked');
    expect(linkedSongAudio.entryKind).toBe('song');
  });
});

describe('simulcast unified reader metadata and payloads', () => {
  it('resolves podcast entry with linked YouTube video_source, static flag, and SmartTube resume from group_progress', () => {
    const podcastWithYouTube = makePayload({
      detail: makeDetail({
        id: 'pod-1',
        entry_kind: 'podcast_episode',
        content_type: 'audio',
        feed_id: 'pod-feed',
        feed_title: 'Mindscape Podcast',
        url: 'https://mindscape.example/ep300',
        audio_url: 'https://cdn.mindscape.example/ep300.mp3',
        duration: 3900,
        read_progress: 0.45,
      }),
      feed: makeFeed({ id: 'pod-feed', feed_type: 'podcast', title: 'Mindscape Podcast' }),
      feed_title_plain: 'Mindscape Podcast',
      linked_sources: [
        {
          entry_id: 'pod-1',
          feed_id: 'pod-feed',
          feed_title: 'Mindscape Podcast',
          feed_type: 'podcast',
          url: 'https://mindscape.example/ep300',
          title: 'Ep 300: Quantum Gravity',
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 3900,
          is_current: true,
          link_origin: null,
        },
        {
          entry_id: 'yt-1',
          feed_id: 'yt-feed',
          feed_title: 'Mindscape YouTube',
          feed_type: 'youtube',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
          title: 'Ep 300: Quantum Gravity (Video)',
          entry_kind: 'video',
          content_type: 'video',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 4200,
          is_current: false,
          link_origin: 'manual',
        },
      ],
      audio_source: {
        entry_id: 'pod-1',
        feed_id: 'pod-feed',
        feed_title: 'Mindscape Podcast',
        audio_url: 'https://cdn.mindscape.example/ep300.mp3',
        audio_media_id: null,
        artwork_url: 'https://cdn.mindscape.example/cover.jpg',
        duration: 3900,
        read_progress: 0.45,
        in_audio_queue: true,
      },
      video_source: {
        entry_id: 'yt-1',
        feed_id: 'yt-feed',
        feed_title: 'Mindscape YouTube',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        youtube_video_id: 'dQw4w9WgXcQ',
        direct_video_url: null,
        video_media_id: null,
        thumbnail_url: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
        duration: 4200,
        is_static_video: false,
      },
      group_progress: 0.45,
    });

    const meta = deriveReaderItemMeta(podcastWithYouTube);
    expect(meta.hasAudio).toBe(true);
    expect(meta.isPlayableAudio).toBe(true);
    expect(meta.audioEntryId).toBe('pod-1');
    expect(meta.audioFeedId).toBe('pod-feed');
    expect(meta.isVideo).toBe(false);
    expect(meta.isPrimaryTitleYouTube).toBe(false);
    expect(meta.hasVideoHero).toBe(true);
    expect(meta.isStaticVideo).toBe(false);
    expect(meta.isYouTubeVideo).toBe(true);
    expect(meta.youtubeVideoId).toBe('dQw4w9WgXcQ');
    expect(meta.videoEntryId).toBe('yt-1');
    expect(meta.videoFeedId).toBe('yt-feed');
    expect(meta.videoHref).toBe('https://www.youtube.com/watch?v=dQw4w9WgXcQ');
    expect(meta.videoThumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(meta.videoHeroChannelName).toBe('Mindscape YouTube');
    expect(meta.durationDisplay).toBe('1h 5m');
    expect(meta.hasLinkedSources).toBe(true);
    expect(meta.canLinkMoreSources).toBe(true);
    expect(meta.effectiveProgress).toBe(0.45);

    expect(buildSmartTubeVideoTarget(podcastWithYouTube, meta.videoChannelName)).toEqual({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      itemId: 'yt-1',
      title: 'On Clean Architecture',
      channel: 'Mindscape YouTube',
      readProgress: 0.45,
      duration: 4200,
    });

    // Pure audio+video episode never auto-tracks scroll progress on show notes
    expect(
      canAutoTrackReaderScroll({
        data: podcastWithYouTube,
        fetchingFull: false,
        directVideoUrl: meta.directVideoUrl,
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);

    // Static-image YouTube upload exposes isStaticVideo cleanly
    const staticVideoPayload = makePayload({
      ...podcastWithYouTube,
      video_source: {
        ...podcastWithYouTube.video_source!,
        is_static_video: true,
      },
    });
    const staticMeta = deriveReaderItemMeta(staticVideoPayload);
    expect(staticMeta.isStaticVideo).toBe(true);
    expect(staticMeta.hasVideoHero).toBe(true);
    expect(staticMeta.youtubeVideoId).toBe('dQw4w9WgXcQ');
  });

  it('targets linked podcast audio_source entry_id and feed_id when opened from a YouTube entry', () => {
    const ytWithPodcast = makePayload({
      detail: makeDetail({
        id: 'yt-1',
        entry_kind: 'video',
        content_type: 'video',
        feed_id: 'yt-feed',
        feed_title: 'Mindscape YouTube',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        audio_url: null,
        duration: 4200,
        read_progress: 0.1,
      }),
      feed: makeFeed({ id: 'yt-feed', feed_type: 'youtube', title: 'Mindscape YouTube' }),
      feed_title_plain: 'Mindscape YouTube',
      title_plain: 'Ep 300: Quantum Gravity',
      title_html: 'Ep 300: Quantum Gravity',
      linked_sources: [
        {
          entry_id: 'pod-1',
          feed_id: 'pod-feed',
          feed_title: 'Mindscape Podcast',
          feed_type: 'podcast',
          url: 'https://mindscape.example/ep300',
          title: 'Ep 300: Quantum Gravity',
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 3900,
          is_current: false,
          link_origin: 'auto_match',
        },
        {
          entry_id: 'yt-1',
          feed_id: 'yt-feed',
          feed_title: 'Mindscape YouTube',
          feed_type: 'youtube',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
          title: 'Ep 300: Quantum Gravity (Video)',
          entry_kind: 'video',
          content_type: 'video',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 4200,
          is_current: true,
          link_origin: null,
        },
      ],
      audio_source: {
        entry_id: 'pod-1',
        feed_id: 'pod-feed',
        feed_title: 'Mindscape Podcast',
        audio_url: 'https://cdn.mindscape.example/ep300.mp3',
        audio_media_id: null,
        artwork_url: 'https://cdn.mindscape.example/cover.jpg',
        duration: 3900,
        read_progress: 0.45,
        in_audio_queue: true,
      },
      video_source: {
        entry_id: 'yt-1',
        feed_id: 'yt-feed',
        feed_title: 'Mindscape YouTube',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        youtube_video_id: 'dQw4w9WgXcQ',
        direct_video_url: null,
        video_media_id: null,
        thumbnail_url: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
        duration: 4200,
        is_static_video: false,
      },
      group_progress: 0.45,
    });

    const meta = deriveReaderItemMeta(ytWithPodcast);
    expect(meta.isVideo).toBe(true);
    expect(meta.isPrimaryTitleYouTube).toBe(true);
    expect(meta.hasVideoHero).toBe(true);
    expect(meta.hasAudio).toBe(true);
    expect(meta.isPlayableAudio).toBe(true);
    expect(meta.audioEntryId).toBe('pod-1');
    expect(meta.audioFeedId).toBe('pod-feed');
    expect(meta.effectiveProgress).toBe(0.45);

    const triggerEl = {} as HTMLElement;
    const playPayload = buildAudioPlayPayload({
      data: ytWithPodcast,
      meta,
      triggerEl,
    });
    expect(playPayload.itemId).toBe('pod-1');
    expect(playPayload.feedId).toBe('pod-feed');
    expect(playPayload.feed).toBe('Mindscape Podcast');
    expect(playPayload.audioUrl).toBe('https://cdn.mindscape.example/ep300.mp3');
    expect(playPayload.artworkUrl).toBe('https://cdn.mindscape.example/cover.jpg');
    expect(playPayload.durationSeconds).toBe(3900);
    expect(playPayload.progress).toBe(0.45);
  });

  it('supports linked direct video podcast source and guards article scroll tracking cleanly', () => {
    const articleWithLinkedMedia = makePayload({
      detail: makeDetail({
        id: 'web-1',
        entry_kind: 'article',
        content_type: 'article',
        url: 'https://blog.example/ep300',
        audio_url: null,
      }),
      linked_sources: [
        {
          entry_id: 'web-1',
          feed_id: 'feed-1',
          feed_title: 'Editorial Essays',
          feed_type: 'rss',
          url: 'https://blog.example/ep300',
          title: 'Full Transcript',
          entry_kind: 'article',
          content_type: 'article',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: null,
          is_current: true,
          link_origin: null,
        },
        {
          entry_id: 'pod-vid-1',
          feed_id: 'pod-feed',
          feed_title: 'Video Podcast',
          feed_type: 'podcast',
          url: 'https://pod.example/ep300',
          title: 'Ep 300',
          entry_kind: 'podcast_episode',
          content_type: 'video',
          thumbnail_url: null,
          feed_thumbnail_url: null,
          favicon_candidates: [],
          duration: 1800,
          is_current: false,
          link_origin: 'manual',
        },
      ],
      audio_source: {
        entry_id: 'pod-vid-1',
        feed_id: 'pod-feed',
        feed_title: 'Video Podcast',
        audio_url: 'https://cdn.example/ep300.mp3',
        audio_media_id: null,
        artwork_url: null,
        duration: 1800,
        read_progress: 0.2,
        in_audio_queue: false,
      },
      video_source: {
        entry_id: 'pod-vid-1',
        feed_id: 'pod-feed',
        feed_title: 'Video Podcast',
        url: 'https://pod.example/ep300',
        youtube_video_id: null,
        direct_video_url: 'https://cdn.example/ep300.mp4',
        video_media_id: 'vid-media-9',
        thumbnail_url: 'https://cdn.example/poster.jpg',
        duration: 1800,
        is_static_video: false,
      },
      group_progress: 0.2,
    });

    const meta = deriveReaderItemMeta(articleWithLinkedMedia);
    expect(meta.videoSrc).toBe('/api/v1/media/vid-media-9');
    expect(meta.directVideoUrl).toBe('https://cdn.example/ep300.mp4');
    expect(meta.hasVideoHero).toBe(false);
    expect(meta.videoEntryId).toBe('pod-vid-1');
    expect(meta.videoFeedId).toBe('pod-feed');
    expect(meta.isVideoPodcast).toBe(true);
    expect(meta.hasAudio).toBe(true);
    // RSS article linked to a direct-MP4 video podcast keeps "Fetch Full Article"
    expect(meta.canFetchFullArticle).toBe(true);

    // Article linked to a video-only podcast (no audio_url/audio_media_id) suppresses redundant Listen button
    const articleWithVideoOnlyPodcast = makePayload({
      ...articleWithLinkedMedia,
      audio_source: {
        ...articleWithLinkedMedia.audio_source!,
        audio_url: null,
        audio_media_id: null,
      },
    });
    const videoOnlyLinkedMeta = deriveReaderItemMeta(articleWithVideoOnlyPodcast);
    expect(videoOnlyLinkedMeta.isPlayableAudio).toBe(true);
    expect(videoOnlyLinkedMeta.hasAudio).toBe(false);
    expect(videoOnlyLinkedMeta.videoSrc).toBe('/api/v1/media/vid-media-9');

    // compareHref prefers rank_entry_id over detail.id when a sibling holds the consumed log
    const siblingRankedMeta = deriveReaderItemMeta(
      makePayload({
        rank_slug: 'podcast_episodes',
        rank_entry_id: 'pod-vid-1',
      }),
    );
    expect(siblingRankedMeta.compareHref).toBe('/rank/podcast_episodes?focus=pod-vid-1');

    // isPrimaryTitleYouTube requires an extractable video ID (not merely a youtube.com host)
    const ytChannelUrlMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          content_type: 'video',
          entry_kind: 'video',
          url: 'https://www.youtube.com/@3Blue1Brown',
        }),
        video_source: {
          entry_id: 'item-1',
          feed_id: 'feed-1',
          feed_title: 'Channel',
          url: 'https://www.youtube.com/@3Blue1Brown',
          youtube_video_id: 'videoseries',
          direct_video_url: null,
          video_media_id: null,
          thumbnail_url: null,
          duration: null,
          is_static_video: false,
        },
      }),
    );
    expect(ytChannelUrlMeta.isPrimaryTitleYouTube).toBe(false);
    expect(ytChannelUrlMeta.youtubeVideoId).toBeNull();

    // Direct video source blocks automatic scroll finish
    expect(
      canAutoTrackReaderScroll({
        data: articleWithLinkedMedia,
        fetchingFull: false,
        directVideoUrl: meta.directVideoUrl,
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);

    // Article linked only with YouTube (no direct video) tracks scroll when idle, pauses when audio/video plays
    const articleWithYouTube = makePayload({
      ...articleWithLinkedMedia,
      video_source: {
        entry_id: 'yt-1',
        feed_id: 'yt-feed',
        feed_title: 'YouTube Channel',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        youtube_video_id: 'dQw4w9WgXcQ',
        direct_video_url: null,
        video_media_id: null,
        thumbnail_url: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
        duration: 1800,
        is_static_video: false,
      },
    });
    const ytArticleMeta = deriveReaderItemMeta(articleWithYouTube);
    expect(ytArticleMeta.canFetchFullArticle).toBe(true);
    expect(ytArticleMeta.hasVideoHero).toBe(true);
    expect(
      canAutoTrackReaderScroll({
        data: articleWithYouTube,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: false,
        isVideoPlaying: false,
      }),
    ).toBe(true);
    expect(
      canAutoTrackReaderScroll({
        data: articleWithYouTube,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: true,
        isVideoPlaying: false,
      }),
    ).toBe(false);
  });

  it('resolves local thumbnail_media_id, podcast feed art, YouTube fallback, and secondary fallback chains', () => {
    const podcastMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          audio_url: 'https://cdn.example/ep.mp3',
          thumbnail_media_id: 'ep-local-1',
          thumbnail_url: 'https://cdn.example/ep-remote.jpg',
        }),
        feed: makeFeed({
          feed_type: 'podcast',
          thumbnail_url: 'https://cdn.example/show-cover.jpg',
        }),
      }),
    );
    expect(podcastMeta.audioArtworkUrl).toBe('/api/v1/media/ep-local-1');
    expect(podcastMeta.audioArtworkFallbackUrl).toBe('https://cdn.example/ep-remote.jpg');

    const podcastShowFallbackMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          entry_kind: 'podcast_episode',
          content_type: 'audio',
          audio_url: 'https://cdn.example/ep.mp3',
          thumbnail_url: 'https://cdn.example/ep-remote.jpg',
        }),
        feed: makeFeed({
          feed_type: 'podcast',
          thumbnail_url: 'https://cdn.example/show-cover.jpg',
        }),
      }),
    );
    expect(podcastShowFallbackMeta.audioArtworkUrl).toBe('https://cdn.example/ep-remote.jpg');
    expect(podcastShowFallbackMeta.audioArtworkFallbackUrl).toBe(
      'https://cdn.example/show-cover.jpg',
    );

    // Non-podcast feeds never leak feed thumbnail into audio artwork hero
    const rssAudioMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          entry_kind: 'article',
          content_type: 'audio',
          audio_url: 'https://cdn.example/essay.mp3',
          thumbnail_url: null,
        }),
        feed: makeFeed({
          feed_type: 'youtube',
          thumbnail_url: 'https://yt3.googleusercontent.com/avatar=s900',
        }),
      }),
    );
    expect(rssAudioMeta.audioArtworkUrl).toBeNull();
    expect(rssAudioMeta.audioArtworkFallbackUrl).toBeNull();

    const localArticleMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          thumbnail_media_id: 'media-thumb-7',
          thumbnail_url: 'http://insecure.example/a.jpg',
        }),
      }),
    );
    expect(localArticleMeta.articleLeadThumbnailUrl).toBe('/api/v1/media/media-thumb-7');
    expect(localArticleMeta.articleLeadFallbackThumbnailUrl).toBeNull();

    const localHttpsArticleMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          thumbnail_media_id: 'media-thumb-8',
          thumbnail_url: 'https://cdn.example/lead.jpg',
        }),
      }),
    );
    expect(localHttpsArticleMeta.articleLeadThumbnailUrl).toBe('/api/v1/media/media-thumb-8');
    expect(localHttpsArticleMeta.articleLeadFallbackThumbnailUrl).toBe(
      'https://cdn.example/lead.jpg',
    );

    const nonYtVideoLocalThumbMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          entry_kind: 'video',
          content_type: 'video',
          url: 'https://vimeo.com/123456',
          thumbnail_media_id: 'vid-thumb-9',
          thumbnail_url: 'https://cdn.example/vimeo-poster.jpg',
        }),
      }),
    );
    expect(nonYtVideoLocalThumbMeta.videoThumbnailUrl).toBe('/api/v1/media/vid-thumb-9');
    expect(nonYtVideoLocalThumbMeta.videoThumbnailFallbackUrl).toBe(
      'https://cdn.example/vimeo-poster.jpg',
    );

    const ytNoThumbMeta = deriveReaderItemMeta(
      makePayload({
        detail: makeDetail({
          entry_kind: 'video',
          content_type: 'video',
          url: 'https://youtu.be/9bZkp7q19f0',
          thumbnail_url: null,
        }),
      }),
    );
    expect(ytNoThumbMeta.videoThumbnailUrl).toBe(
      'https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg',
    );
  });

  it('flags EPUB items accurately and disables article full-fetch, resume-scroll, and article scroll tracking', () => {
    const epubPayload = makePayload({
      epub_media_id: 'media-epub-99',
      detail: makeDetail({
        entry_kind: 'book',
        content_type: 'epub',
        url: 'https://example.org/book.epub',
        read_progress: 0.4,
      }),
    });

    const epubMeta = deriveReaderItemMeta(epubPayload);
    expect(epubMeta.isEpub).toBe(true);
    expect(epubMeta.canFetchFullArticle).toBe(false);
    expect(epubMeta.canResumeScroll).toBe(false);
    expect(
      canAutoTrackReaderScroll({
        data: epubPayload,
        fetchingFull: false,
        directVideoUrl: null,
        pdfMode: null,
        isAudioPlaying: false,
      }),
    ).toBe(false);
  });
});
