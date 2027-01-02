import { endpoints } from '../api/endpoints';
import type {
  EntryKind,
  ItemDetail,
  ItemReaderPayload,
  PdfMode,
  PodcastChapter,
  ReaderLinkedSource,
} from '../api/types';
import type { CastableVideoTarget } from '../cast/smarttube.svelte';
import type { FeedPlaybackPref } from '../stores/feedPrefs.svelte';
import { isPlayableAudioItem } from './audio';
import { findActiveChapterIndex } from './chapters';
import {
  feedLabel,
  formatClockDuration,
  formatDuration,
  isIconAssetUrl,
  safeHttpHref,
  safeImageSrc,
} from './format';
import {
  resolveLocalThumbnailUrl,
  resolvePreferredItemThumbnail,
  resolvePreferredUsableArtwork,
  resolveSecondaryItemThumbnailFallback,
  resolveYoutubeThumbnailFallback,
} from './thumbnails';
import { safeUsableArtworkUrl } from './urlSecurity';
import { clampPlaybackSpeed } from './playbackTrim';
import { resolveReaderFetchErrorNotice, type ReaderFetchErrorNotice } from './readerFetchError';
import { READER_SHORT_PAGE_MAX_SCROLL } from './readerProgress';
import { canLinkMoreRebroadcastEditions } from './rebroadcast';
import { canLinkMoreSources as canLinkMoreSimulcastSources } from './simulcast';
import { extractYouTubeVideoId, isVideoItem, isYouTubeUrl, resolveDirectVideoUrl } from './video';
import { isValidYouTubeVideoId } from './youtubeEmbed';

export interface ReaderItemMeta {
  isFinished: boolean;
  isDismissed: boolean;
  isEpub: boolean;
  isPaper: boolean;
  isVideo: boolean;
  isYouTubeVideo: boolean;
  isPrimaryTitleYouTube: boolean;
  youtubeVideoId: string | null;
  durationDisplay: string | null;
  feedLabelText: string | null;
  authorText: string;
  detailFeedTitle: string;
  videoChannelName: string | null;
  showAuthor: boolean;
  videoHeroChannelName: string | null;
  directVideoUrl: string | null;
  videoSrc: string | null;
  videoPoster: string | null;
  videoHref: string | null;
  videoThumbnailUrl: string | null;
  videoThumbnailFallbackUrl: string | null;
  audioArtworkUrl: string | null;
  audioArtworkFallbackUrl: string | null;
  articleLeadThumbnailUrl: string | null;
  articleLeadFallbackThumbnailUrl: string | null;
  hasVideoHero: boolean;
  isStaticVideo: boolean;
  isVideoPodcast: boolean;
  videoEntryId: string | null;
  videoFeedId: string | null;
  audioEntryId: string | null;
  audioFeedId: string | null;
  isPlayableAudio: boolean;
  hasAudio: boolean;
  itemHref: string | null;
  podcastTranscriptHref: string | null;
  chapters: PodcastChapter[];
  canFetchFullArticle: boolean;
  canToggleFeedFullContent: boolean;
  compareHref: string | null;
  fetchErrorNotice: ReaderFetchErrorNotice | null;
  canResumeScroll: boolean;
  effectiveProgress: number;
  linkedSources: ReaderLinkedSource[];
  hasLinkedSources: boolean;
  canLinkMoreSources: boolean;
  canLinkRebroadcast: boolean;
}

export interface VideoPodcastPlaybackPrefs {
  playbackRate: number;
  skipIntroSecs: number;
  skipEndingSecs: number;
}

export interface ReaderAudioPlayPayload {
  itemId: string;
  feedId: string | null;
  entryKind: EntryKind;
  title: string;
  titleHtml: string | null;
  feed: string | null;
  audioUrl: string | null;
  artworkUrl: string | null;
  artworkFallbackUrl: string | null;
  progress: number;
  durationSeconds: number | null;
  isFinished: boolean;
  isArchived: boolean;
  startTimeSeconds?: number;
  triggerEl: HTMLElement;
}

function sanitizeDirectVideoHref(raw: string | null | undefined): string | null {
  const href = safeHttpHref(raw);
  return href && !isYouTubeUrl(href) ? href : null;
}

function sanitizeMediaImageHref(raw: string | null | undefined): string | null {
  const href = safeImageSrc(raw);
  return href && !isIconAssetUrl(href) ? href : null;
}

function isArxivPaperUrl(rawUrl: string | null | undefined): boolean {
  if (!rawUrl) return false;
  try {
    const parsed = new URL(rawUrl.trim());
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return false;
    const host = parsed.hostname.replace(/\.+$/, '').toLowerCase();
    if (host !== 'arxiv.org' && host !== 'www.arxiv.org' && host !== 'export.arxiv.org') {
      return false;
    }
    return /^\/(?:abs|pdf|html)\/[^/]+/i.test(parsed.pathname);
  } catch {
    return false;
  }
}

function isPaperReaderPayload(data: ItemReaderPayload | null): boolean {
  if (!data) return false;
  return (
    data.detail.entry_kind === 'paper' ||
    data.detail.content_type === 'paper' ||
    isArxivPaperUrl(data.detail.url)
  );
}

/**
 * Derives static per-payload presentation, media, and capability flags from an `ItemReaderPayload`.
 * Kept separate from ticking audio/video clocks so playback timeupdates do not recompute item metadata.
 */
export function deriveReaderItemMeta(data: ItemReaderPayload | null): ReaderItemMeta {
  const isFinished = data?.triage_state === 'finished';
  const isDismissed = data?.triage_state === 'dismissed';
  const linkedSources = data?.linked_sources ?? [];
  const hasLinkedSources = linkedSources.length > 1;
  const canLinkMoreSources = canLinkMoreSimulcastSources(linkedSources.length);
  const canLinkRebroadcast = Boolean(
    data?.detail.feed_id &&
    (data.feed?.feed_type === 'podcast' || data.detail.entry_kind === 'podcast_episode') &&
    canLinkMoreRebroadcastEditions(data.rebroadcast?.editions.length ?? 0),
  );

  const audioSource = data?.audio_source ?? null;
  const videoSource = data?.video_source ?? null;
  const isVideo = isVideoItem(data?.detail);
  const itemHref = safeHttpHref(data?.detail.url);
  const isPrimaryTitleYouTube = Boolean(extractYouTubeVideoId(data?.detail.url));

  const validSourceYtId = isValidYouTubeVideoId(videoSource?.youtube_video_id)
    ? videoSource.youtube_video_id
    : null;
  const youtubeVideoId =
    validSourceYtId ??
    extractYouTubeVideoId(videoSource?.url) ??
    extractYouTubeVideoId(data?.detail.url);
  const isYouTubeVideo = Boolean(
    youtubeVideoId || isYouTubeUrl(videoSource?.url) || isYouTubeUrl(data?.detail.url),
  );

  const durationDisplay = isVideo
    ? formatClockDuration(videoSource?.duration ?? data?.detail.duration)
    : formatDuration(audioSource?.duration ?? data?.detail.duration);

  const feedLabelText = data?.feed ? feedLabel(data.feed, data.feed_title_plain) : null;
  const feedPlainTitle = (data?.feed_title_plain ?? data?.feed?.title ?? '').trim();
  const authorText = data?.detail.author?.trim() ?? '';
  const detailFeedTitle = data?.detail.feed_title?.trim() ?? '';
  const videoSourceFeedTitle = videoSource?.feed_title?.trim() ?? '';
  const isVideoFromSibling = Boolean(
    videoSource && data && videoSource.entry_id !== data.detail.id,
  );
  const videoChannelName = isVideoFromSibling
    ? videoSourceFeedTitle || feedPlainTitle || detailFeedTitle || authorText || null
    : feedPlainTitle || videoSourceFeedTitle || detailFeedTitle || authorText || null;

  const showAuthor =
    Boolean(authorText) &&
    !(feedPlainTitle && authorText.toLowerCase() === feedPlainTitle.toLowerCase());

  let videoHeroChannelName: string | null = null;
  if (isVideoFromSibling && videoSourceFeedTitle) {
    videoHeroChannelName = videoSourceFeedTitle;
  } else {
    const trimmedChannel = videoChannelName?.trim();
    if (trimmedChannel) {
      const lower = trimmedChannel.toLowerCase();
      const duplicatesFeed = Boolean(feedLabelText && feedLabelText.toLowerCase() === lower);
      const duplicatesAuthor = showAuthor && authorText.toLowerCase() === lower;
      if (!duplicatesFeed && !duplicatesAuthor) {
        videoHeroChannelName = trimmedChannel;
      }
    }
  }

  const selfDirectVideoUrl = resolveDirectVideoUrl(data);
  const directVideoUrl =
    sanitizeDirectVideoHref(videoSource?.direct_video_url) ?? selfDirectVideoUrl;
  const videoSrc = videoSource?.video_media_id
    ? endpoints.media.url(videoSource.video_media_id)
    : data?.video_media_id
      ? endpoints.media.url(data.video_media_id)
      : directVideoUrl;
  const videoHref = safeHttpHref(videoSource?.url) ?? (isVideo ? itemHref : null);
  const localItemThumb = resolveLocalThumbnailUrl(data?.detail.thumbnail_media_id);
  const remoteDetailThumb = sanitizeMediaImageHref(data?.detail.thumbnail_url);
  const ytFallbackThumb = resolveYoutubeThumbnailFallback(
    videoSource?.url ?? data?.detail.url,
    youtubeVideoId,
  );
  const videoSourceThumb = sanitizeMediaImageHref(videoSource?.thumbnail_url);
  const videoThumbnailUrl =
    videoSourceThumb ?? (isVideo ? (localItemThumb ?? remoteDetailThumb) : null) ?? ytFallbackThumb;
  const videoThumbnailFallbackUrl =
    [isVideo ? remoteDetailThumb : null, ytFallbackThumb].find((candidate): candidate is string =>
      Boolean(candidate && candidate !== videoThumbnailUrl),
    ) ?? null;
  const isStaticVideo = Boolean(videoSource?.is_static_video);
  const hasVideoHero = Boolean(
    !videoSrc &&
    (videoSource ? Boolean(youtubeVideoId || videoHref || videoThumbnailUrl) : isVideo),
  );
  const audioArtworkUrl =
    sanitizeMediaImageHref(audioSource?.artwork_url) ??
    resolvePreferredItemThumbnail(data?.detail, {
      feedThumbnailUrl: data?.feed?.thumbnail_url,
      feedType: data?.feed?.feed_type,
      includePodcastFeedFallback: true,
    });
  const audioArtworkFallbackUrl = resolveSecondaryItemThumbnailFallback(
    data?.detail,
    audioArtworkUrl,
    {
      feedThumbnailUrl: data?.feed?.thumbnail_url,
      feedType: data?.feed?.feed_type,
      includePodcastFeedFallback: true,
    },
  );
  const articleLeadThumbnailUrl = resolvePreferredUsableArtwork(data?.detail);
  const articleLeadFallbackThumbnailUrl =
    [safeUsableArtworkUrl(data?.detail.thumbnail_url), ytFallbackThumb].find(
      (candidate): candidate is string =>
        Boolean(candidate && candidate !== articleLeadThumbnailUrl),
    ) ?? null;
  const videoPoster = videoSourceThumb ?? audioArtworkUrl ?? ytFallbackThumb;
  const videoEntryId =
    videoSource?.entry_id ?? (data && (isVideo || Boolean(videoSrc)) ? data.detail.id : null);
  const videoFeedId = videoSource
    ? (videoSource.feed_id ??
      (data && videoSource.entry_id === data.detail.id
        ? (data.detail.feed_id ?? data.feed?.id ?? null)
        : null))
    : (data?.detail.feed_id ?? data?.feed?.id ?? null);
  const videoSourceLinkedEntry =
    isVideoFromSibling && videoSource
      ? (linkedSources.find((s) => s.entry_id === videoSource.entry_id) ?? null)
      : null;
  const isVideoPodcast = Boolean(
    data &&
    videoSrc &&
    (videoSourceLinkedEntry
      ? videoSourceLinkedEntry.entry_kind === 'podcast_episode'
      : data.detail.entry_kind === 'podcast_episode'),
  );

  const hasSelfPlayableAudio = isPlayableAudioItem(data?.detail, data?.audio_media_id);
  const isPlayableAudio = Boolean(audioSource) || hasSelfPlayableAudio;
  const audioEntryId =
    audioSource?.entry_id ?? (data && hasSelfPlayableAudio ? data.detail.id : null);
  const audioFeedId = audioSource
    ? (audioSource.feed_id ??
      (data && audioSource.entry_id === data.detail.id
        ? (data.detail.feed_id ?? data.feed?.id ?? null)
        : null))
    : (data?.detail.feed_id ?? data?.feed?.id ?? null);

  let hasAudio = false;
  if (data) {
    if (audioSource) {
      const hasAudioStream = Boolean(audioSource.audio_url?.trim() || audioSource.audio_media_id);
      const isSameEntryVideoOnly = Boolean(
        videoSrc &&
        !hasAudioStream &&
        audioSource.entry_id === (videoSource?.entry_id ?? data.detail.id),
      );
      hasAudio = !isSameEntryVideoOnly;
    } else {
      hasAudio = Boolean(
        hasSelfPlayableAudio &&
        !(
          videoSrc &&
          !data.detail.audio_url &&
          !data.audio_media_id &&
          data.detail.content_type === 'video'
        ),
      );
    }
  }

  const chapters = data?.chapters ?? [];
  const podcastTranscriptHref = safeHttpHref(data?.podcast_transcript_url);
  const isEpub = Boolean(data && (data.epub_media_id || data.detail.content_type === 'epub'));
  const isPaper = isPaperReaderPayload(data);
  const isArxivPaper = Boolean(data && isArxivPaperUrl(data.detail.url));
  const isArticleOrPaper =
    data?.detail.content_type === 'article' || data?.detail.content_type === 'paper';
  const canFetchFullArticle = Boolean(
    data &&
    !isEpub &&
    itemHref &&
    !isVideo &&
    !hasSelfPlayableAudio &&
    !selfDirectVideoUrl &&
    ((!data.pdf_media_id && isArticleOrPaper) ||
      (isArxivPaper && (!data.pdf_media_id || !data.content_html?.trim()))),
  );
  const canToggleFeedFullContent = Boolean(
    canFetchFullArticle && data?.feed && data.feed.feed_type === 'rss',
  );
  const rankFocusId = data?.rank_entry_id ?? data?.detail.id ?? null;
  const compareHref =
    data && data.rank_slug && rankFocusId
      ? `/rank/${encodeURIComponent(data.rank_slug)}?focus=${encodeURIComponent(rankFocusId)}`
      : null;
  const fetchErrorNotice = resolveReaderFetchErrorNotice(data?.fetch_error);
  const canResumeScroll = Boolean(
    data &&
    !isEpub &&
    isArticleOrPaper &&
    data.detail.read_progress >= 0.05 &&
    data.detail.read_progress < 0.95,
  );
  const effectiveProgress = data
    ? typeof data.group_progress === 'number' &&
      Number.isFinite(data.group_progress) &&
      data.group_progress > 0
      ? data.group_progress
      : data.detail.read_progress
    : 0;

  return {
    isFinished,
    isDismissed,
    isEpub,
    isPaper,
    isVideo,
    isYouTubeVideo,
    isPrimaryTitleYouTube,
    youtubeVideoId,
    durationDisplay,
    feedLabelText,
    authorText,
    detailFeedTitle,
    videoChannelName,
    showAuthor,
    videoHeroChannelName,
    directVideoUrl,
    videoSrc,
    videoPoster,
    videoHref,
    videoThumbnailUrl,
    videoThumbnailFallbackUrl,
    audioArtworkUrl,
    audioArtworkFallbackUrl,
    articleLeadThumbnailUrl,
    articleLeadFallbackThumbnailUrl,
    hasVideoHero,
    isStaticVideo,
    isVideoPodcast,
    videoEntryId,
    videoFeedId,
    audioEntryId,
    audioFeedId,
    isPlayableAudio,
    hasAudio,
    itemHref,
    podcastTranscriptHref,
    chapters,
    canFetchFullArticle,
    canToggleFeedFullContent,
    compareHref,
    fetchErrorNotice,
    canResumeScroll,
    effectiveProgress,
    linkedSources,
    hasLinkedSources,
    canLinkMoreSources,
    canLinkRebroadcast,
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

function updateRebroadcastEditionConsumption(
  current: ItemReaderPayload,
  targetEntryId: string,
  isConsumed: boolean,
): ItemReaderPayload['rebroadcast'] {
  if (!current.rebroadcast) return current.rebroadcast;
  const editions = current.rebroadcast.editions.map((ed) =>
    ed.entry_id === targetEntryId ? { ...ed, is_consumed: isConsumed } : ed,
  );
  const newerHint = current.rebroadcast.newer_unconsumed_edition;
  const nextNewerHint =
    isConsumed && newerHint && newerHint.entry_id === targetEntryId ? null : newerHint;
  return {
    ...current.rebroadcast,
    editions,
    newer_unconsumed_edition: nextNewerHint,
  };
}

export function markReaderPayloadFinished(
  current: ItemReaderPayload,
  finishedEntryId = current.detail.id,
): ItemReaderPayload {
  return {
    ...current,
    triage_state: 'finished',
    is_consumed: true,
    group_progress: 1,
    rebroadcast: updateRebroadcastEditionConsumption(current, finishedEntryId, true),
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
    group_progress: updated.read_progress,
    rebroadcast: updateRebroadcastEditionConsumption(current, current.detail.id, false),
  };
}

export function markReaderRebroadcastEditionConsumed(
  current: ItemReaderPayload,
  consumedEntryId: string,
): ItemReaderPayload {
  if (!current.rebroadcast) return current;
  return {
    ...current,
    rebroadcast: updateRebroadcastEditionConsumption(current, consumedEntryId, true),
  };
}

export function canAutoTrackReaderScroll(params: {
  data: ItemReaderPayload | null;
  fetchingFull: boolean;
  directVideoUrl: string | null;
  pdfMode: PdfMode | null;
  isAudioPlaying: boolean;
  isVideoPlaying?: boolean;
}): boolean {
  const {
    data,
    fetchingFull,
    directVideoUrl,
    pdfMode,
    isAudioPlaying,
    isVideoPlaying = false,
  } = params;
  const isPaper = isPaperReaderPayload(data);
  const hasReadablePaperBody = !isPaper || Boolean(data?.content_html?.trim());
  return Boolean(
    data &&
    !data.epub_media_id &&
    data.detail.content_type !== 'epub' &&
    !fetchingFull &&
    (data.detail.content_type === 'article' || data.detail.content_type === 'paper' || isPaper) &&
    hasReadablePaperBody &&
    data.detail.entry_kind !== 'podcast_episode' &&
    !isVideoItem(data.detail) &&
    !directVideoUrl &&
    !data.video_media_id &&
    !data.video_source?.video_media_id &&
    !sanitizeDirectVideoHref(data.video_source?.direct_video_url) &&
    pdfMode !== 'pdf' &&
    !isAudioPlaying &&
    !isVideoPlaying,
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
  isAudioPlaying?: boolean;
  audioCurrentTime: number | null;
  hasVideoSrc: boolean;
  isVideoPlaying?: boolean;
  videoCurrentTime: number;
}): number {
  if (!params.hasData || params.chapters.length === 0) return -1;
  const hasVideoPos = params.hasVideoSrc && params.videoCurrentTime >= 0;
  if (params.isVideoPlaying && hasVideoPos) {
    return findActiveChapterIndex(params.chapters, params.videoCurrentTime);
  }
  if (params.isAudioLoaded && params.audioCurrentTime !== null) {
    if (params.isAudioPlaying || !hasVideoPos) {
      return findActiveChapterIndex(params.chapters, params.audioCurrentTime);
    }
    return findActiveChapterIndex(params.chapters, params.videoCurrentTime);
  }
  if (hasVideoPos) {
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
  const didUndoAutoFinish = params.shouldUndoAutoFinish && params.updatedTriageState !== 'finished';
  return params.maxScroll > READER_SHORT_PAGE_MAX_SCROLL || didUndoAutoFinish;
}

export function buildSmartTubeVideoTarget(
  data: ItemReaderPayload,
  videoChannelName: string | null,
): CastableVideoTarget {
  const videoSource = data.video_source;
  const readProgress =
    typeof data.group_progress === 'number' &&
    Number.isFinite(data.group_progress) &&
    data.group_progress > 0
      ? data.group_progress
      : data.detail.read_progress;
  return {
    url: videoSource?.url ?? data.detail.url,
    itemId: videoSource?.entry_id ?? data.detail.id,
    title: data.title_plain,
    channel: videoChannelName,
    readProgress,
    duration: videoSource?.duration ?? data.detail.duration,
  };
}

export function buildAudioPlayPayload(params: {
  data: ItemReaderPayload;
  meta: ReaderItemMeta;
  triggerEl: HTMLElement;
  startTimeSeconds?: number;
  titleOverride?: string;
  titleHtmlOverride?: string | null;
}): ReaderAudioPlayPayload {
  const { data, meta, triggerEl, startTimeSeconds, titleOverride, titleHtmlOverride } = params;
  const audioSource = data.audio_source;
  const targetItemId = audioSource?.entry_id ?? data.detail.id;
  const targetFeed =
    audioSource?.feed_title?.trim() || meta.feedLabelText || meta.detailFeedTitle || null;
  const targetAudioUrl = audioSource ? audioSource.audio_url : data.detail.audio_url;
  const targetArtworkUrl = meta.audioArtworkUrl;
  const targetProgress =
    meta.effectiveProgress > 0
      ? meta.effectiveProgress
      : (audioSource?.read_progress ?? data.detail.read_progress);
  const targetDuration = audioSource?.duration ?? data.detail.duration;
  const targetEntryKind =
    data.linked_sources.find((s) => s.entry_id === targetItemId)?.entry_kind ??
    data.detail.entry_kind;

  return {
    itemId: targetItemId,
    feedId: meta.audioFeedId,
    entryKind: targetEntryKind,
    title: titleOverride?.trim() || data.title_plain,
    titleHtml: titleHtmlOverride !== undefined ? titleHtmlOverride : data.title_html,
    feed: targetFeed,
    audioUrl: targetAudioUrl,
    artworkUrl: targetArtworkUrl,
    artworkFallbackUrl: meta.audioArtworkFallbackUrl,
    progress: targetProgress,
    durationSeconds: targetDuration,
    isFinished: meta.isFinished,
    isArchived: meta.isDismissed || data.detail.status === 'archived',
    ...(startTimeSeconds !== undefined ? { startTimeSeconds } : {}),
    triggerEl,
  };
}
