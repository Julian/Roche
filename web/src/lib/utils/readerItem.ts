import { endpoints } from '../api/endpoints';
import type {
  ItemDetail,
  ItemReaderPayload,
  PdfMode,
  PodcastChapter,
} from '../api/types';
import type { CastableVideoTarget } from '../cast/smarttube.svelte';
import type { FeedPlaybackPref } from '../stores/feedPrefs.svelte';
import { isPlayableAudioItem } from './audio';
import { findActiveChapterIndex } from './chapters';
import {
  feedLabel,
  formatClockDuration,
  formatDuration,
  resolveItemAudioArtworkUrl,
  safeHttpHref,
} from './format';
import { clampPlaybackSpeed } from './playbackTrim';
import { resolveReaderFetchErrorNotice, type ReaderFetchErrorNotice } from './readerFetchError';
import { READER_SHORT_PAGE_MAX_SCROLL } from './readerProgress';
import {
  extractYouTubeVideoId,
  isVideoItem,
  isYouTubeUrl,
  resolveDirectVideoUrl,
} from './video';

export interface ReaderItemMeta {
  isFinished: boolean;
  isDismissed: boolean;
  isVideo: boolean;
  isYouTubeVideo: boolean;
  youtubeVideoId: string | null;
  durationDisplay: string | null;
  feedLabelText: string | null;
  feedPlainTitle: string;
  authorText: string;
  detailFeedTitle: string;
  videoChannelName: string | null;
  showAuthor: boolean;
  videoHeroChannelName: string | null;
  directVideoUrl: string | null;
  videoSrc: string | null;
  videoPoster: string | null;
  isVideoPodcast: boolean;
  videoFeedId: string | null;
  isPlayableAudio: boolean;
  hasAudio: boolean;
  itemHref: string | null;
  chapters: PodcastChapter[];
  canFetchFullArticle: boolean;
  canToggleFeedFullContent: boolean;
  compareHref: string | null;
  fetchErrorNotice: ReaderFetchErrorNotice | null;
  canResumeScroll: boolean;
}

export interface VideoPodcastPlaybackPrefs {
  playbackRate: number;
  skipIntroSecs: number;
  skipEndingSecs: number;
}

export interface ReaderAudioPlayPayload {
  itemId: string;
  feedId: string | null;
  title: string;
  titleHtml: string;
  feed: string | null;
  audioUrl: string | null;
  artworkUrl: string | null;
  progress: number;
  durationSeconds: number | null;
  isFinished: boolean;
  isArchived: boolean;
  startTimeSeconds?: number;
  triggerEl: HTMLElement;
}

/**
 * Derives static per-payload presentation, media, and capability flags from an `ItemReaderPayload`.
 * Kept separate from ticking audio/video clocks so playback timeupdates do not recompute item metadata.
 */
export function deriveReaderItemMeta(data: ItemReaderPayload | null): ReaderItemMeta {
  const isFinished = data?.triage_state === 'finished';
  const isDismissed = data?.triage_state === 'dismissed';
  const isVideo = isVideoItem(data?.detail);
  const isYouTubeVideo = isYouTubeUrl(data?.detail.url);
  const youtubeVideoId = extractYouTubeVideoId(data?.detail.url);
  const durationDisplay = isVideo
    ? formatClockDuration(data?.detail.duration)
    : formatDuration(data?.detail.duration);
  const feedLabelText = data?.feed ? feedLabel(data.feed, data.feed_title_plain) : null;
  const feedPlainTitle = (data?.feed_title_plain ?? data?.feed?.title ?? '').trim();
  const authorText = data?.detail.author?.trim() ?? '';
  const detailFeedTitle = data?.detail.feed_title?.trim() ?? '';
  const videoChannelName = feedPlainTitle || detailFeedTitle || authorText || null;

  const showAuthor =
    Boolean(authorText) &&
    !(feedPlainTitle && authorText.toLowerCase() === feedPlainTitle.toLowerCase());

  let videoHeroChannelName: string | null = null;
  const trimmedChannel = videoChannelName?.trim();
  if (trimmedChannel) {
    const lower = trimmedChannel.toLowerCase();
    const duplicatesFeed = Boolean(feedLabelText && feedLabelText.toLowerCase() === lower);
    const duplicatesAuthor = showAuthor && authorText.toLowerCase() === lower;
    if (!duplicatesFeed && !duplicatesAuthor) {
      videoHeroChannelName = trimmedChannel;
    }
  }

  const directVideoUrl = resolveDirectVideoUrl(data);
  const videoSrc = data?.video_media_id ? endpoints.media.url(data.video_media_id) : directVideoUrl;
  const videoPoster = resolveItemAudioArtworkUrl(
    data?.detail.thumbnail_url,
    data?.feed?.thumbnail_url,
    data?.detail.entry_kind,
    data?.feed?.feed_type,
  );
  const isVideoPodcast = Boolean(data && videoSrc && data.detail.entry_kind === 'podcast_episode');
  const videoFeedId = data?.detail.feed_id ?? data?.feed?.id ?? null;
  const isPlayableAudio = isPlayableAudioItem(data?.detail, data?.audio_media_id);
  const hasAudio = Boolean(
    data &&
      isPlayableAudio &&
      !(
        videoSrc &&
        !data.detail.audio_url &&
        !data.audio_media_id &&
        data.detail.content_type === 'video'
      ),
  );
  const itemHref = safeHttpHref(data?.detail.url);
  const chapters = data?.chapters ?? [];
  const isArticleOrPaper =
    data?.detail.content_type === 'article' || data?.detail.content_type === 'paper';
  const canFetchFullArticle = Boolean(
    data &&
      itemHref &&
      !isVideo &&
      !hasAudio &&
      !directVideoUrl &&
      !data.pdf_media_id &&
      isArticleOrPaper,
  );
  const canToggleFeedFullContent = Boolean(
    canFetchFullArticle && data?.feed && data.feed.feed_type === 'rss',
  );
  const compareHref =
    data && data.rank_slug
      ? `/rank/${encodeURIComponent(data.rank_slug)}?focus=${encodeURIComponent(data.detail.id)}`
      : null;
  const fetchErrorNotice = resolveReaderFetchErrorNotice(data?.fetch_error);
  const canResumeScroll = Boolean(
    data &&
      isArticleOrPaper &&
      data.detail.read_progress >= 0.05 &&
      data.detail.read_progress < 0.95,
  );

  return {
    isFinished,
    isDismissed,
    isVideo,
    isYouTubeVideo,
    youtubeVideoId,
    durationDisplay,
    feedLabelText,
    feedPlainTitle,
    authorText,
    detailFeedTitle,
    videoChannelName,
    showAuthor,
    videoHeroChannelName,
    directVideoUrl,
    videoSrc,
    videoPoster,
    isVideoPodcast,
    videoFeedId,
    isPlayableAudio,
    hasAudio,
    itemHref,
    chapters,
    canFetchFullArticle,
    canToggleFeedFullContent,
    compareHref,
    fetchErrorNotice,
    canResumeScroll,
  };
}

/**
 * Merges a mutated `ItemDetail` returned by triage endpoints into the current reader payload
 * without clobbering enriched reader-only fields (`video_url`, `metadata`, `author`, `feed_title`).
 */
export function mergeReaderDetail(current: ItemReaderPayload, updated: ItemDetail): ItemDetail {
  return {
    ...updated,
    video_url: current.detail.video_url,
    metadata: current.detail.metadata,
    author: current.detail.author,
    feed_title: current.detail.feed_title,
  };
}

export function markReaderPayloadFinished(current: ItemReaderPayload): ItemReaderPayload {
  return {
    ...current,
    triage_state: 'finished',
    is_consumed: true,
    detail: {
      ...current.detail,
      is_finished: true,
      read_progress: 1,
      in_want_to_read: false,
    },
  };
}

export function markReaderPayloadUnfinished(
  current: ItemReaderPayload,
  updated: ItemDetail,
): ItemReaderPayload {
  return {
    ...current,
    detail: mergeReaderDetail(current, updated),
    triage_state: 'new',
    is_consumed: false,
  };
}

export function canAutoTrackReaderScroll(params: {
  data: ItemReaderPayload | null;
  fetchingFull: boolean;
  directVideoUrl: string | null;
  pdfMode: PdfMode | null;
  isAudioPlaying: boolean;
}): boolean {
  const { data, fetchingFull, directVideoUrl, pdfMode, isAudioPlaying } = params;
  return Boolean(
    data &&
      !fetchingFull &&
      (data.detail.content_type === 'article' || data.detail.content_type === 'paper') &&
      !isVideoItem(data.detail) &&
      !directVideoUrl &&
      pdfMode !== 'pdf' &&
      !isAudioPlaying,
  );
}

export function resolveVideoPodcastPlayback(params: {
  isVideoPodcast: boolean;
  feedPref: Pick<
    FeedPlaybackPref,
    'custom_playback_speed' | 'skip_intro_secs' | 'skip_ending_secs'
  > | null;
  globalRate: number;
}): VideoPodcastPlaybackPrefs {
  if (!params.isVideoPodcast) {
    return { playbackRate: 1, skipIntroSecs: 0, skipEndingSecs: 0 };
  }
  return {
    playbackRate: clampPlaybackSpeed(params.feedPref?.custom_playback_speed ?? params.globalRate),
    skipIntroSecs: params.feedPref?.skip_intro_secs ?? 0,
    skipEndingSecs: params.feedPref?.skip_ending_secs ?? 0,
  };
}

export function resolveActiveChapterIndex(params: {
  hasData: boolean;
  chapters: readonly PodcastChapter[];
  isAudioLoaded: boolean;
  audioCurrentTime: number | null;
  hasVideoSrc: boolean;
  videoCurrentTime: number;
}): number {
  if (!params.hasData || params.chapters.length === 0) return -1;
  if (params.isAudioLoaded && params.audioCurrentTime !== null) {
    return findActiveChapterIndex(params.chapters, params.audioCurrentTime);
  }
  if (params.hasVideoSrc && params.videoCurrentTime >= 0) {
    return findActiveChapterIndex(params.chapters, params.videoCurrentTime);
  }
  return -1;
}

/**
 * Only re-enable auto-finish after a full-article fetch if the fetched article is scrollable
 * or if the fetch just reversed an automatic teaser finish; if the user explicitly clicked Undo
 * and the fetched page still fits in one viewport, keep `suppressAutoFinish` intact.
 */
export function shouldReenableAutoFinishAfterFetch(params: {
  maxScroll: number;
  shouldUndoAutoFinish: boolean;
  updatedTriageState: ItemReaderPayload['triage_state'];
}): boolean {
  const didUndoAutoFinish =
    params.shouldUndoAutoFinish && params.updatedTriageState !== 'finished';
  return params.maxScroll > READER_SHORT_PAGE_MAX_SCROLL || didUndoAutoFinish;
}

export function buildSmartTubeVideoTarget(
  data: ItemReaderPayload,
  videoChannelName: string | null,
): CastableVideoTarget {
  return {
    url: data.detail.url,
    itemId: data.detail.id,
    title: data.title_plain,
    channel: videoChannelName,
    readProgress: data.detail.read_progress,
    duration: data.detail.duration,
  };
}

export function buildAudioPlayPayload(params: {
  data: ItemReaderPayload;
  meta: ReaderItemMeta;
  triggerEl: HTMLElement;
  startTimeSeconds?: number;
}): ReaderAudioPlayPayload {
  const { data, meta, triggerEl, startTimeSeconds } = params;
  return {
    itemId: data.detail.id,
    feedId: data.detail.feed_id ?? data.feed?.id ?? null,
    title: data.title_plain,
    titleHtml: data.title_html,
    feed: meta.feedLabelText ?? (meta.detailFeedTitle || null),
    audioUrl: data.detail.audio_url,
    artworkUrl: resolveItemAudioArtworkUrl(
      data.detail.thumbnail_url,
      data.feed?.thumbnail_url,
      data.detail.entry_kind,
      data.feed?.feed_type,
    ),
    progress: data.detail.read_progress,
    durationSeconds: data.detail.duration,
    isFinished: meta.isFinished,
    isArchived: meta.isDismissed || data.detail.status === 'archived',
    ...(startTimeSeconds !== undefined ? { startTimeSeconds } : {}),
    triggerEl,
  };
}
