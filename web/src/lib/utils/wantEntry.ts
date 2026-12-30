import { apiErrorMessage } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  IN_PROGRESS_MIN_PROGRESS,
  READER_AUTO_READ_THRESHOLD,
  WANT_TO_READ_SLUG,
  type CatalogEntry,
  type EntryKind,
  type QuickLogResponse,
} from '../api/types';
import {
  getCastableYouTubeVideoId,
  type CastableVideoTarget,
} from '../cast/smarttube.svelte';
import { audioQueue } from '../stores/audioQueue.svelte';
import { toast } from '../stores/toast.svelte';
import {
  extractMetadataDurationSeconds,
  feedAllItemsHref,
  isSubscribedPodcast,
} from './entryDetail';
import {
  clampExcerpt,
  extractDisplayHost,
  formatClockDuration,
  formatDuration,
  formatShortDate,
} from './format';
import { formatQueuedRelativeTime } from './queueFilter';
import { distinctFeedTitle } from './textSearch';
import { addItemToQueue, externalOnlyVideoHref, isVideoItem } from './video';

export interface WantEntryMetaInput {
  entry: CatalogEntry;
  titlePlain?: string;
  castTitle?: string;
  feedTitle?: string | null;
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
  isWebEntry: boolean;
  detailsHref: string;
  isVideo: boolean;
  ytVideoId: string | null;
  canCastTv: boolean;
  opensExternally: boolean;
  showDetailsLink: boolean;
  primaryHref: string;
  durationSeconds: number | null;
  videoDuration: string | null;
  durationLabel: string | null;
  distinctFeed: string | null;
  sourceLabel: string | null;
  compactSourceLabel: string | null;
  showSourceFavicon: boolean;
  channel: string | null;
  tvCastTarget: CastableVideoTarget;
  queuedTime: string | null;
  publishedLabel: string;
  hasProgressBar: boolean;
  progressPct: number;
}

export function buildQuickLogRankHref(
  res: Pick<QuickLogResponse, 'rank_slug' | 'rank_want' | 'entry'>,
  wantRankKind: EntryKind | null = null,
): string | null {
  if (!res.rank_slug) return null;
  const params = new URLSearchParams();
  if (res.rank_want) {
    params.set('want', 'true');
    if (wantRankKind && res.entry.kind === wantRankKind) {
      params.set('kind', wantRankKind);
    }
  }
  params.set('focus', res.entry.id);
  return `/rank/${encodeURIComponent(res.rank_slug)}?${params.toString()}`;
}

export function completeWantToastMessage(plainTitle: string, isVideo: boolean): string {
  const shortTitle = clampExcerpt(plainTitle, 48);
  return isVideo
    ? `Watched '${shortTitle}' & logged to Diary`
    : `Finished '${shortTitle}' & logged to Diary`;
}

export async function completeHomeQueueEntry(
  entry: Pick<CatalogEntry, 'id' | 'kind'>,
  opts: {
    plainTitle: string;
    isVideo: boolean;
    isReader: boolean;
    onCompleted?: (id: string) => void | Promise<void>;
    onRestored?: () => void | Promise<void>;
  },
): Promise<boolean> {
  try {
    const res = await endpoints.catalog.completeWant(WANT_TO_READ_SLUG, entry.id, {
      rank_after: false,
    });
    const completedLogId = res.logged.id;
    audioQueue.pruneLocal(entry.id);
    if (audioQueue.count > 0 || entry.kind === 'podcast_episode') {
      void audioQueue.load(true);
    }
    toast.show(completeWantToastMessage(opts.plainTitle, opts.isVideo), {
      onUndo: async () => {
        if (opts.isReader) {
          await endpoints.items.unfinish(entry.id, { requeue: true });
          await addItemToQueue(entry.id);
          void audioQueue.load(true);
        } else {
          await endpoints.catalog.deleteDiaryLog(completedLogId);
          await addItemToQueue(entry.id);
        }
        await opts.onRestored?.();
      },
    });
    await opts.onCompleted?.(entry.id);
    return true;
  } catch (err) {
    toast.show(apiErrorMessage(err, 'Unable to complete item.'), { isError: true });
    return false;
  }
}

export async function removeHomeQueueEntry(
  entryId: string,
  opts: {
    plainTitle: string;
    onRemoved?: (id: string) => void | Promise<void>;
    onRestored?: () => void | Promise<void>;
  },
): Promise<boolean> {
  try {
    const shortTitle = clampExcerpt(opts.plainTitle, 48);
    await endpoints.catalog.removeWant(WANT_TO_READ_SLUG, entryId);
    toast.show(`Removed '${shortTitle}' from Queue`, {
      onUndo: async () => {
        await addItemToQueue(entryId);
        await opts.onRestored?.();
      },
    });
    await opts.onRemoved?.(entryId);
    return true;
  } catch (err) {
    toast.show(apiErrorMessage(err, 'Unable to remove from queue.'), { isError: true });
    return false;
  }
}

export function deriveWantEntryMeta(input: WantEntryMetaInput): WantEntryMeta {
  const { entry } = input;
  const plainTitle = input.titlePlain ?? entry.title;
  const isPodcastFeed =
    input.subscribedFeedIds !== undefined
      ? isSubscribedPodcast(entry, input.subscribedFeedIds)
      : Boolean(input.isSubscribedFeed) && entry.kind === 'podcast';
  const isWebEntry = Boolean(
    input.isReader ||
      entry.kind === 'article' ||
      entry.kind === 'paper' ||
      entry.kind === 'podcast_episode' ||
      entry.kind === 'video',
  );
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
  const showDetailsLink = opensExternally || canCastTv || isPodcastFeed;
  const primaryHref = isPodcastFeed
    ? feedAllItemsHref(entry.id)
    : (extVideoHref ?? detailsHref);
  const durationSeconds =
    input.durationSeconds ?? extractMetadataDurationSeconds(entry.metadata);
  const videoDuration = isVideo ? formatClockDuration(durationSeconds) : null;
  const durationLabel =
    videoDuration ?? (durationSeconds ? formatDuration(durationSeconds) : null);
  const distinctFeed = distinctFeedTitle(input.feedTitle, entry.creators);
  const host = extractDisplayHost(entry.url);
  const sourceLabel = distinctFeed ?? host;
  const compactSourceLabel = distinctFeed ?? (isWebEntry ? host : null);
  const showSourceFavicon = Boolean(sourceLabel && isWebEntry);
  const channel = entry.creators[0] ?? distinctFeed ?? null;
  const inProgressFraction = input.inProgressFraction ?? 0;
  const tvCastTarget: CastableVideoTarget = {
    url: entry.url,
    kind: entry.kind,
    itemId: input.isReader ? entry.id : null,
    title: input.castTitle ?? plainTitle,
    channel,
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
    isWebEntry,
    detailsHref,
    isVideo,
    ytVideoId,
    canCastTv,
    opensExternally,
    showDetailsLink,
    primaryHref,
    durationSeconds,
    videoDuration,
    durationLabel,
    distinctFeed,
    sourceLabel,
    compactSourceLabel,
    showSourceFavicon,
    channel,
    tvCastTarget,
    queuedTime,
    publishedLabel,
    hasProgressBar,
    progressPct,
  };
}
