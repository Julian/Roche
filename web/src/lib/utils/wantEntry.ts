import {
  IN_PROGRESS_MIN_PROGRESS,
  READER_AUTO_READ_THRESHOLD,
  type CatalogEntry,
} from '../api/types';
import {
  getCastableYouTubeVideoId,
  type CastableVideoTarget,
} from '../cast/smarttube.svelte';
import { isSubscribedPodcast, podcastEpisodesHref } from './entryDetail';
import { formatClockDuration, formatShortDate } from './format';
import { formatQueuedRelativeTime } from './queueFilter';
import { externalOnlyVideoHref, isVideoItem } from './video';

export interface WantEntryMetaInput {
  entry: CatalogEntry;
  titlePlain?: string;
  castTitle?: string;
  isReader?: boolean;
  isSubscribedFeed?: boolean;
  subscribedFeedIds?: ReadonlySet<string>;
  returnTo?: string;
  durationSeconds?: number | null;
  addedAt?: string | null;
  inProgressFraction?: number;
  isFinished?: boolean;
  hasActiveTvDevice?: boolean;
}

export interface WantEntryMeta {
  plainTitle: string;
  isPodcastFeed: boolean;
  detailsHref: string;
  isVideo: boolean;
  extVideoHref: string | null;
  ytVideoId: string | null;
  canCastTv: boolean;
  opensExternally: boolean;
  primaryHref: string;
  durationSeconds: number | null;
  videoDuration: string | null;
  tvCastTarget: CastableVideoTarget;
  queuedTime: string | null;
  publishedLabel: string;
  hasProgressBar: boolean;
  progressPct: number;
}

export function deriveWantEntryMeta(input: WantEntryMetaInput): WantEntryMeta {
  const { entry } = input;
  const plainTitle = input.titlePlain ?? entry.title;
  const isPodcastFeed =
    input.subscribedFeedIds !== undefined
      ? isSubscribedPodcast(entry, input.subscribedFeedIds)
      : Boolean(input.isSubscribedFeed) && entry.kind === 'podcast';
  const encodedId = encodeURIComponent(entry.id);
  const baseDetails =
    input.isReader && !isPodcastFeed ? `/reader/${encodedId}` : `/entries/${encodedId}`;
  const detailsHref = input.returnTo
    ? `${baseDetails}?return_to=${encodeURIComponent(input.returnTo)}`
    : baseDetails;
  const isVideo = isVideoItem(entry);
  const extVideoHref = externalOnlyVideoHref(entry);
  const ytVideoId = getCastableYouTubeVideoId(entry.url, entry.kind);
  const canCastTv = Boolean(input.hasActiveTvDevice && ytVideoId);
  const opensExternally = Boolean(extVideoHref);
  const primaryHref = isPodcastFeed
    ? podcastEpisodesHref(entry.id)
    : (extVideoHref ?? detailsHref);
  const durationSeconds =
    input.durationSeconds ??
    (typeof entry.metadata?.duration === 'number'
      ? entry.metadata.duration
      : typeof entry.metadata?.duration_seconds === 'number'
        ? entry.metadata.duration_seconds
        : null);
  const videoDuration = isVideo ? formatClockDuration(durationSeconds) : null;
  const inProgressFraction = input.inProgressFraction ?? 0;
  const tvCastTarget: CastableVideoTarget = {
    url: entry.url,
    kind: entry.kind,
    itemId: input.isReader ? entry.id : null,
    title: input.castTitle ?? plainTitle,
    channel: entry.creators[0] ?? null,
    readProgress: input.inProgressFraction !== undefined ? inProgressFraction : undefined,
    duration: durationSeconds,
    preferServerResume: Boolean(input.isReader),
  };
  const queuedTime = formatQueuedRelativeTime(input.addedAt ?? entry.created_at);
  const publishedLabel =
    formatShortDate(entry.published_at) ||
    (entry.release_year !== null ? String(entry.release_year) : '');
  const hasProgressBar =
    !input.isFinished &&
    inProgressFraction >= IN_PROGRESS_MIN_PROGRESS &&
    inProgressFraction < READER_AUTO_READ_THRESHOLD;
  const progressPct = hasProgressBar ? Math.round(inProgressFraction * 100) : 0;

  return {
    plainTitle,
    isPodcastFeed,
    detailsHref,
    isVideo,
    extVideoHref,
    ytVideoId,
    canCastTv,
    opensExternally,
    primaryHref,
    durationSeconds,
    videoDuration,
    tvCastTarget,
    queuedTime,
    publishedLabel,
    hasProgressBar,
    progressPct,
  };
}
