import {
  IN_PROGRESS_MIN_PROGRESS,
  READER_AUTO_READ_THRESHOLD,
  type FeedType,
  type Item,
} from '../api/types';
import { getCastableYouTubeVideoId, smartTube } from '../cast/smarttube.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import { player } from '../stores/player.svelte';
import { isPlayableAudioItem } from './audio';
import {
  computeRemainingSeconds,
  formatClockDuration,
  formatDuration,
  formatRemainingListeningTime,
} from './format';
import {
  resolvePreferredItemThumbnail,
  resolveSecondaryItemThumbnailFallback,
} from './thumbnails';
import {
  dismissItem,
  finishItem,
  restoreItem,
  toggleItemQueue,
  toggleItemStar,
} from './itemActions';
import type { FinishedRowTarget } from './queueState';
import { linkedFormatBadgeLabel } from './simulcast';
import { externalOnlyVideoHref, isVideoItem } from './video';

export interface StreamItemControllerProps {
  item: Item;
  titleHtml?: string;
  titlePlain?: string;
  feedThumbnailUrl?: string | null;
  feedType?: FeedType | null;
  returnTo?: string;
  compact?: boolean;
  queueMode?: boolean;
  onFinished?: (id: string) => void;
  onRankTarget?: (id: string, target: FinishedRowTarget | null) => void;
  onStarChanged?: (id: string, isFavorite: boolean) => void;
  onQueueChanged?: (id: string, inQueue: boolean) => void;
  onTriageRemoved?: (id: string, action?: 'dismiss' | 'restore' | 'finish') => void;
  onTriageRestored?: () => void;
}

export function createStreamItemController(props: StreamItemControllerProps) {
  class StreamItemController {
    busyStar = $state(false);
    busyQueue = $state(false);
    busyTriage = $state(false);
    isFavorite = $derived(props.item.is_favorite);
    inQueue = $derived(props.item.in_want_to_read);

    readerHref = $derived.by(() => {
      const encodedId = encodeURIComponent(props.item.id);
      const returnTo = props.returnTo ?? '/';
      return returnTo
        ? `/reader/${encodedId}?return_to=${encodeURIComponent(returnTo)}`
        : `/reader/${encodedId}`;
    });

    isVideo = $derived(isVideoItem(props.item));
    externalVideoHref = $derived(externalOnlyVideoHref(props.item));
    youtubeVideoId = $derived(getCastableYouTubeVideoId(props.item.url, props.item.entry_kind));
    canCastYouTube = $derived(Boolean(smartTube.activeDevice && this.youtubeVideoId));
    opensExternally = $derived(Boolean(this.externalVideoHref));
    primaryHref = $derived(this.externalVideoHref ?? this.readerHref);
    hasAudio = $derived(isPlayableAudioItem(props.item));
    linkedBadge = $derived(
      linkedFormatBadgeLabel(props.item, { hasAudio: this.hasAudio, isVideo: this.isVideo }),
    );
    durationText = $derived(
      this.isVideo ? formatClockDuration(props.item.duration) : formatDuration(props.item.duration),
    );
    isPlayingThis = $derived(player.isItemPlaying(props.item.id));
    isDismissed = $derived(props.item.status === 'archived' && !props.item.is_finished);
    isFinished = $derived(props.item.is_finished);
    #basePlainTitle = $derived(props.titlePlain ?? props.item.title);
    feedTitleText = $derived(props.item.feed_title?.trim() ?? '');
    #effectiveFeedThumbnailUrl = $derived(
      props.item.feed_thumbnail_url || props.feedThumbnailUrl || null,
    );
    // Prefer local media asset -> item thumbnail -> podcast show art (never cropping YouTube avatars into 16:9) -> YouTube hqdefault fallback.
    #baseItemThumbnailUrl = $derived(
      resolvePreferredItemThumbnail(props.item, {
        feedThumbnailUrl: this.#effectiveFeedThumbnailUrl,
        feedType: props.feedType,
        includePodcastFeedFallback: true,
      }),
    );
    dearrowState = $derived(
      dearrow.resolve({
        url: props.item.url,
        originalTitle: this.#basePlainTitle,
        originalThumbnailUrl: this.#baseItemThumbnailUrl,
        titleHtml: props.titleHtml,
      }),
    );
    plainTitle = $derived(this.dearrowState.title);
    displayTitleHtml = $derived(this.dearrowState.titleHtml);
    rowThumbnailUrl = $derived(this.dearrowState.thumbnailUrl);
    rowThumbnailFallbackUrl = $derived(
      this.dearrowState.fallbackThumbnailUrl ??
        resolveSecondaryItemThumbnailFallback(props.item, this.dearrowState.thumbnailUrl, {
          feedThumbnailUrl: this.#effectiveFeedThumbnailUrl,
          feedType: props.feedType,
          includePodcastFeedFallback: true,
        }),
    );
    tileArtworkUrl = $derived(this.rowThumbnailUrl);
    tileArtworkFallbackUrl = $derived(this.rowThumbnailFallbackUrl);
    #audioArtworkUrl = $derived(
      resolvePreferredItemThumbnail(props.item, {
        feedThumbnailUrl: this.#effectiveFeedThumbnailUrl,
        feedType: props.feedType ?? null,
        includeAnyMediaFeedFallback: true,
      }),
    );
    #audioArtworkFallbackUrl = $derived(
      resolveSecondaryItemThumbnailFallback(props.item, this.#audioArtworkUrl, {
        feedThumbnailUrl: this.#effectiveFeedThumbnailUrl,
        feedType: props.feedType ?? null,
        includeAnyMediaFeedFallback: true,
      }),
    );

    hasInProgress = $derived(
      !props.item.is_finished &&
        props.item.status !== 'archived' &&
        props.item.read_progress >= IN_PROGRESS_MIN_PROGRESS &&
        props.item.read_progress < READER_AUTO_READ_THRESHOLD,
    );
    progressPct = $derived(
      this.hasInProgress ? Math.round(props.item.read_progress * 100) : 0,
    );
    remainingText = $derived.by(() => {
      if (!this.hasInProgress || !props.item.duration) return null;
      const rem = computeRemainingSeconds(
        props.item.duration,
        props.item.read_progress,
        props.item.is_finished,
      );
      return formatRemainingListeningTime(rem);
    });

    feedLinkHref = $derived.by(() => {
      if (!props.item.feed_id) return null;
      return (props.compact ?? false) || props.item.status !== 'unread'
        ? `/?status=all&feed=${encodeURIComponent(props.item.feed_id)}`
        : `/?feed=${encodeURIComponent(props.item.feed_id)}`;
    });

    queueBtnTitle = $derived(
      this.hasAudio
        ? this.inQueue
          ? 'In Want queue (click to remove)'
          : 'Add to Want queue (reading/media backlog)'
        : this.inQueue
          ? 'In Queue (click to remove)'
          : 'Add to Queue',
    );
    queueBtnAriaLabel = $derived(
      this.hasAudio
        ? this.inQueue
          ? `Remove ${this.plainTitle} from Want queue`
          : `Add ${this.plainTitle} to Want queue`
        : this.inQueue
          ? `Remove ${this.plainTitle} from Queue`
          : `Add ${this.plainTitle} to Queue`,
    );

    toggleStar = async (): Promise<void> => {
      if (this.busyStar) return;
      const item = props.item;
      const onStarChanged = props.onStarChanged;
      this.busyStar = true;
      try {
        await toggleItemStar(
          { id: item.id, is_favorite: this.isFavorite },
          {
            onOptimistic: (next) => {
              this.isFavorite = next;
            },
            onSuccess: (next) => onStarChanged?.(item.id, next),
            onRevert: (prev) => {
              this.isFavorite = prev;
            },
          },
        );
      } finally {
        this.busyStar = false;
      }
    };

    toggleQueue = async (): Promise<void> => {
      if (this.busyQueue) return;
      const item = props.item;
      const onQueueChanged = props.onQueueChanged;
      this.busyQueue = true;
      try {
        await toggleItemQueue(
          { ...item, in_want_to_read: this.inQueue },
          {
            titlePlain: this.plainTitle,
            onOptimistic: (next) => {
              this.inQueue = next;
            },
            onChanged: (next) => onQueueChanged?.(item.id, next),
            onRevert: (prev) => {
              this.inQueue = prev;
            },
          },
        );
      } finally {
        this.busyQueue = false;
      }
    };

    handleDismiss = async (): Promise<void> => {
      if (this.busyTriage) return;
      const item = props.item;
      const onTriageRemoved = props.onTriageRemoved;
      const onTriageRestored = props.onTriageRestored;
      this.busyTriage = true;
      try {
        await dismissItem(item, {
          titlePlain: this.plainTitle,
          onRemoved: () => onTriageRemoved?.(item.id, 'dismiss'),
          onRestored: () => onTriageRestored?.(),
        });
      } finally {
        this.busyTriage = false;
      }
    };

    handleMarkNew = async (): Promise<void> => {
      if (this.busyTriage) return;
      const item = props.item;
      const onTriageRemoved = props.onTriageRemoved;
      this.busyTriage = true;
      try {
        await restoreItem(item, {
          onRestored: () => onTriageRemoved?.(item.id, 'restore'),
        });
      } finally {
        this.busyTriage = false;
      }
    };

    handleFinish = async (): Promise<void> => {
      if (this.busyTriage) return;
      const item = props.item;
      const queueMode = props.queueMode;
      const onFinished = props.onFinished;
      const onRankTarget = props.onRankTarget;
      const onTriageRemoved = props.onTriageRemoved;
      const onTriageRestored = props.onTriageRestored;
      this.busyTriage = true;
      try {
        await finishItem(item, {
          titlePlain: this.plainTitle,
          queueMode,
          onFinished: () => onFinished?.(item.id),
          onFinishedRankTarget: (target) => onRankTarget?.(item.id, target),
          onRemoved: () => onTriageRemoved?.(item.id, 'finish'),
          onRestored: () => onTriageRestored?.(),
        });
      } finally {
        this.busyTriage = false;
      }
    };

    handlePlay = (e: MouseEvent): void => {
      const item = props.item;
      player.playOrToggle({
        itemId: item.id,
        feedId: item.feed_id,
        title: this.plainTitle,
        titleHtml: this.displayTitleHtml ?? null,
        feed: this.feedTitleText || null,
        audioUrl: item.audio_url,
        artworkUrl: this.#audioArtworkUrl,
        artworkFallbackUrl: this.#audioArtworkFallbackUrl,
        progress: item.read_progress,
        durationSeconds: item.duration,
        isFinished: this.isFinished,
        isArchived: item.status === 'archived',
        triggerEl: e.currentTarget as HTMLElement,
      });
    };

    handleVideoPrimaryClick = (e: MouseEvent): void => {
      const item = props.item;
      smartTube.handleYouTubeLinkClick(e, {
        url: item.url,
        kind: item.entry_kind,
        itemId: item.id,
        title: this.#basePlainTitle,
        channel: this.feedTitleText || (item.author?.trim() || null),
        readProgress: item.read_progress,
        duration: item.duration,
        preferServerResume: true,
      });
    };

    handleQueueOnTv = (): void => {
      const videoId = this.youtubeVideoId;
      if (!videoId) return;
      const item = props.item;
      void smartTube.queueVideo({
        videoId,
        itemId: item.id,
        title: this.#basePlainTitle,
        channel: this.feedTitleText || (item.author?.trim() || null),
      });
    };
  }

  return new StreamItemController();
}
