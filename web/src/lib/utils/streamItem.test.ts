import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { FeedType, Item } from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import { player } from '../stores/player.svelte';
import { toast } from '../stores/toast.svelte';
import { createStreamItemController } from './streamItem.svelte';

function makeItem(overrides: Partial<Item> = {}): Item {
  return {
    id: 'item-1',
    feed_id: 'feed-1',
    feed_title: 'Systems Podcast',
    feed_url: 'https://systems.example/feed.xml',
    feed_thumbnail_url: 'https://cdn.example/show.jpg',
    feed_show_in_inbox: true,
    title: 'Consensus Deep Dive',
    url: 'https://systems.example/episodes/1',
    author: 'Alice',
    summary: 'Summary',
    content_html: null,
    content_type: 'article',
    entry_kind: 'article',
    status: 'unread',
    inbox_state: 'unread',
    is_favorite: false,
    is_finished: false,
    in_want_to_read: false,
    read_progress: 0,
    read_at: null,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    audio_url: null,
    video_url: null,
    thumbnail_url: null,
    published_at: '2026-10-01T00:00:00Z',
    created_at: '2026-10-01T00:00:00Z',
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
    ...overrides,
  };
}

describe('createStreamItemController', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('tracks props fine-grainedly so isFavorite/inQueue do not read returnTo or reset on unrelated prop updates', async () => {
    vi.spyOn(api, 'patch').mockResolvedValue({});
    vi.spyOn(api, 'post').mockResolvedValue({});
    vi.spyOn(toast, 'show').mockReturnValue(1);

    const item = makeItem({ is_favorite: false, in_want_to_read: false });
    let returnTo = '/queue';
    let titlePlain: string | undefined;
    let compact = false;

    const reads = {
      item: 0,
      returnTo: 0,
      titlePlain: 0,
      compact: 0,
    };

    const ctrl = createStreamItemController({
      get item() {
        reads.item += 1;
        return item;
      },
      get returnTo() {
        reads.returnTo += 1;
        return returnTo;
      },
      get titlePlain() {
        reads.titlePlain += 1;
        return titlePlain;
      },
      get compact() {
        reads.compact += 1;
        return compact;
      },
    });

    // Reading isFavorite & inQueue must ONLY access props.item — never returnTo, titlePlain, or compact.
    expect(ctrl.isFavorite).toBe(false);
    expect(ctrl.inQueue).toBe(false);
    expect(reads.item).toBeGreaterThan(0);
    expect(reads.returnTo).toBe(0);
    expect(reads.titlePlain).toBe(0);
    expect(reads.compact).toBe(0);

    // Optimistic overrides stay intact without parent mutating item (mirrors /queue and / In Progress rows).
    await ctrl.toggleStar();
    await ctrl.toggleQueue();
    expect(ctrl.isFavorite).toBe(true);
    expect(ctrl.inQueue).toBe(true);
    expect(reads.returnTo).toBe(0);

    // Mutate unrelated props (e.g. typing in #queue-filter-input updates returnTo).
    returnTo = '/queue?q=consensus';
    titlePlain = 'Consensus Deep Dive (Plain)';
    compact = true;

    expect(ctrl.readerHref).toBe('/reader/item-1?return_to=%2Fqueue%3Fq%3Dconsensus');
    expect(ctrl.plainTitle).toBe('Consensus Deep Dive (Plain)');
    expect(ctrl.feedLinkHref).toBe('/?status=all&feed=feed-1');
    expect(ctrl.isFavorite).toBe(true);
    expect(ctrl.inQueue).toBe(true);
    expect(reads.returnTo).toBe(1);
    expect(reads.compact).toBe(1);
  });

  it('reverts optimistic star override on API error and clears busy flag', async () => {
    vi.spyOn(api, 'patch').mockRejectedValueOnce(new ApiError({ status: 500, message: 'Failed' }));
    vi.spyOn(toast, 'show').mockReturnValue(1);

    const item = makeItem({ is_favorite: false });
    const ctrl = createStreamItemController({
      get item() {
        return item;
      },
    });

    await ctrl.toggleStar();
    expect(ctrl.isFavorite).toBe(false);
    expect(ctrl.busyStar).toBe(false);
  });

  it('restricts rowThumbnailUrl feed fallback to podcasts while passing feedType to audio playback artwork', () => {
    const playSpy = vi.spyOn(player, 'playOrToggle').mockImplementation(() => {});

    const item = makeItem({
      entry_kind: 'article',
      content_type: 'audio',
      audio_url: 'https://cdn.example/ep.mp3',
      thumbnail_url: null,
      feed_thumbnail_url: 'https://cdn.example/feed-art.jpg',
      duration: 1800,
      read_progress: 0.5,
    });
    let feedType: FeedType | null = 'youtube';

    const ctrl = createStreamItemController({
      get item() {
        return item;
      },
      get feedType() {
        return feedType;
      },
    });

    // Non-podcast feedType does not fall back to square feed art on rows/tiles.
    expect(ctrl.rowThumbnailUrl).toBeNull();
    expect(ctrl.hasInProgress).toBe(true);
    expect(ctrl.progressPct).toBe(50);
    expect(ctrl.remainingText).toBe('15m left');

    // Switching feedType to 'podcast' enables row, tile, and audio player artwork fallback.
    feedType = 'podcast';
    expect(ctrl.rowThumbnailUrl).toBe('https://cdn.example/feed-art.jpg');

    const triggerEl = {} as HTMLElement;
    ctrl.handlePlay({ currentTarget: triggerEl } as unknown as MouseEvent);
    expect(playSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        itemId: 'item-1',
        artworkUrl: 'https://cdn.example/feed-art.jpg',
        audioUrl: 'https://cdn.example/ep.mp3',
      }),
    );
  });

  it('prefers local thumbnail_media_id and resolves deterministic YouTube thumbnails whether DeArrow is OFF or ON', async () => {
    vi.useFakeTimers();
    try {
      dearrow.resetForTests();

      // Local downloaded thumbnail takes precedence over remote thumbnail_url with remote fallback
      const localItem = makeItem({
        thumbnail_media_id: 'thumb-media-9',
        thumbnail_url: 'https://cdn.example/remote.jpg',
      });
      const localCtrl = createStreamItemController({
        get item() {
          return localItem;
        },
      });
      expect(localCtrl.rowThumbnailUrl).toBe('/api/v1/media/thumb-media-9');
      expect(localCtrl.rowThumbnailFallbackUrl).toBe('https://cdn.example/remote.jpg');

      // YouTube video without stored thumbnail resolves hqdefault.jpg when DeArrow is OFF
      const ytNoThumb = makeItem({
        title: 'Clean Talk',
        url: 'https://www.youtube.com/watch?v=9bZkp7q19f0',
        entry_kind: 'video',
        content_type: 'video',
        thumbnail_url: null,
        feed_thumbnail_url: 'https://yt3.googleusercontent.com/avatar=s900',
      });
      const ytCtrl = createStreamItemController({
        get item() {
          return ytNoThumb;
        },
        get feedType() {
          return 'youtube' as const;
        },
      });
      expect(ytCtrl.rowThumbnailUrl).toBe('https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg');
      expect(ytCtrl.opensExternally).toBe(false);
      expect(ytCtrl.primaryHref).toBe(ytCtrl.readerHref);

      // Non-YouTube external video continues to open externally
      const vimeoItem = makeItem({
        title: 'External Talk',
        url: 'https://vimeo.com/987654',
        entry_kind: 'video',
        content_type: 'video',
      });
      const vimeoCtrl = createStreamItemController({
        get item() {
          return vimeoItem;
        },
      });
      expect(vimeoCtrl.opensExternally).toBe(true);
      expect(vimeoCtrl.primaryHref).toBe('https://vimeo.com/987654');

      // When SmartTube TV is active, YouTube videos set canCastYouTube while staying opensExternally: false
      const prevActive = smartTube.activeDevice;
      smartTube.activeDevice = {
        id: 'tv-1',
        name: 'Living Room TV',
        created_at: '2026-01-01T00:00:00Z',
        updated_at: '2026-01-01T00:00:00Z',
      };
      try {
        expect(ytCtrl.canCastYouTube).toBe(true);
        expect(ytCtrl.opensExternally).toBe(false);
        expect(ytCtrl.primaryHref).toBe(ytCtrl.readerHref);
      } finally {
        smartTube.activeDevice = prevActive;
      }

      // When DeArrow is ON and thumbnail_is_original is true with null item.thumbnail_url,
      // rowThumbnailUrl still resolves hqdefault.jpg cleanly.
      vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
        entries: {
          '9bZkp7q19f0': {
            video_id: '9bZkp7q19f0',
            title: null,
            title_is_original: true,
            thumbnail_timestamp: null,
            thumbnail_is_original: true,
            thumbnail_is_crowdsourced: false,
            thumbnail_url: null,
          },
        },
        failed_ids: [],
      });
      dearrow.setEnabled(true);
      void ytCtrl.rowThumbnailUrl;
      await vi.advanceTimersByTimeAsync(35);
      expect(ytCtrl.rowThumbnailUrl).toBe('https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg');
    } finally {
      dearrow.resetForTests();
      vi.useRealTimers();
    }
  });

  it('applies DeArrow title, thumbnail fallback, and clears raw titleHtml on handlePlay', async () => {
    vi.useFakeTimers();
    try {
      dearrow.resetForTests();
      const playSpy = vi.spyOn(player, 'playOrToggle').mockImplementation(() => {});
      vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
        entries: {
          dQw4w9WgXcQ: {
            video_id: 'dQw4w9WgXcQ',
            title: 'Clean Technical Talk',
            title_is_original: false,
            thumbnail_timestamp: 12.5,
            thumbnail_is_original: false,
            thumbnail_is_crowdsourced: true,
            thumbnail_url:
              'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=12.5',
          },
        },
        failed_ids: [],
      });

      const item = makeItem({
        title: 'SHOCKING TALK!!!',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        entry_kind: 'video',
        content_type: 'video',
        audio_url: 'https://cdn.example/talk.mp3',
        thumbnail_url: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
      });

      dearrow.setEnabled(true);
      const ctrl = createStreamItemController({
        get item() {
          return item;
        },
        get titleHtml() {
          return '<em>SHOCKING TALK!!!</em>';
        },
      });

      // Trigger lookup then settle debounce
      expect(ctrl.plainTitle).toBe('SHOCKING TALK!!!');
      await vi.advanceTimersByTimeAsync(35);

      expect(ctrl.plainTitle).toBe('Clean Technical Talk');
      expect(ctrl.displayTitleHtml).toBeUndefined();
      expect(ctrl.rowThumbnailUrl).toBe(
        'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=12.5',
      );
      expect(ctrl.rowThumbnailFallbackUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');

      const triggerEl = {} as HTMLElement;
      ctrl.handlePlay({ currentTarget: triggerEl } as unknown as MouseEvent);
      expect(playSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          title: 'Clean Technical Talk',
          titleHtml: null,
        }),
      );

      // SmartTube casting/queueing must receive the ORIGINAL title so SmartTubeBar can reactively
      // apply or revert DeArrow on its own.
      const castClickSpy = vi.spyOn(smartTube, 'handleYouTubeLinkClick').mockImplementation(() => {});
      const queueTvSpy = vi.spyOn(smartTube, 'queueVideo').mockResolvedValue(true);
      ctrl.handleVideoPrimaryClick({} as MouseEvent);
      expect(castClickSpy).toHaveBeenCalledWith(
        expect.anything(),
        expect.objectContaining({ title: 'SHOCKING TALK!!!' }),
      );
      ctrl.handleQueueOnTv();
      expect(queueTvSpy).toHaveBeenCalledWith(
        expect.objectContaining({ videoId: 'dQw4w9WgXcQ', title: 'SHOCKING TALK!!!' }),
      );
    } finally {
      dearrow.resetForTests();
      vi.useRealTimers();
    }
  });

  it('builds consistent overflow menu actions across article, audio, video, finished, dismissed, compact, gallery, and queue modes', () => {
    const hasAudioSpy = vi.spyOn(audioQueue, 'has').mockReturnValue(false);

    const articleCtrl = createStreamItemController({
      get item() {
        return makeItem();
      },
    });
    expect(articleCtrl.dismissTitle).toBe('Dismiss from Inbox');
    expect(articleCtrl.restoreTitle).toBe('Put back to Inbox');
    expect(articleCtrl.restoreLabel).toBe('Inbox');
    expect(articleCtrl.buildMenuActions().map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
      'Mark finished',
    ]);
    expect(
      articleCtrl
        .buildMenuActions({ includeQueueToggle: true })
        .map((a) => (a.kind === 'divider' ? '---' : a.label)),
    ).toEqual(['Mark finished', 'Add to Queue']);

    // Non-feed saved item uses Queue wording and compact Remove from Queue instead of Dismiss
    const savedCtrl = createStreamItemController({
      get item() {
        return makeItem({ feed_id: null, in_want_to_read: true });
      },
    });
    expect(savedCtrl.dismissTitle).toBe('Dismiss from Queue');
    expect(savedCtrl.restoreTitle).toBe('Put back to Queue');
    expect(savedCtrl.restoreLabel).toBe('Queue');
    expect(
      savedCtrl
        .buildMenuActions({ includeFinish: false, includeRemoveFromQueue: true })
        .map((a) => (a.kind === 'divider' ? '---' : a.label)),
    ).toEqual(['---', 'Remove from Queue']);

    const audioCtrl = createStreamItemController({
      get item() {
        return makeItem({
          content_type: 'audio',
          entry_kind: 'podcast_episode',
          audio_url: 'https://cdn.example/ep.mp3',
        });
      },
    });
    expect(audioCtrl.buildMenuActions().map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
      'Mark finished',
      '---',
      'Play Next',
      'Add to Up Next',
    ]);

    hasAudioSpy.mockReturnValue(true);
    expect(
      audioCtrl
        .buildMenuActions({ includeFinish: false, includeDetails: false })
        .map((a) => (a.kind === 'divider' ? '---' : a.label)),
    ).toEqual(['---', 'Play Next', 'Remove from Up Next']);
    expect(
      audioCtrl
        .buildMenuActions({ includeFinish: false, includeDetails: false, suppressQueueActions: true }),
    ).toEqual([]);

    // Dismissed audio: hides Play Next; shows Remove from Up Next only if still in Up Next
    const dismissedAudioCtrl = createStreamItemController({
      get item() {
        return makeItem({
          status: 'archived',
          is_finished: false,
          content_type: 'audio',
          entry_kind: 'podcast_episode',
          audio_url: 'https://cdn.example/ep.mp3',
        });
      },
    });
    expect(
      dismissedAudioCtrl.buildMenuActions().map((a) => (a.kind === 'divider' ? '---' : a.label)),
    ).toEqual(['Mark finished', '---', 'Remove from Up Next']);
    hasAudioSpy.mockReturnValue(false);
    expect(
      dismissedAudioCtrl.buildMenuActions().map((a) => (a.kind === 'divider' ? '---' : a.label)),
    ).toEqual(['Mark finished']);

    // Finished audio still in Up Next keeps Undo finished (with restoreFocus: false) + Remove from Up Next
    hasAudioSpy.mockReturnValue(true);
    const finishedCtrl = createStreamItemController({
      get item() {
        return makeItem({
          is_finished: true,
          status: 'archived',
          content_type: 'audio',
          audio_url: 'https://cdn.example/ep.mp3',
        });
      },
    });
    const finishedActions = finishedCtrl.buildMenuActions();
    expect(finishedActions.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
      'Undo finished',
      '---',
      'Remove from Up Next',
    ]);
    expect(finishedActions[0]).toMatchObject({ kind: 'button', restoreFocus: false });

    // External non-YouTube video includes Details without TV cast
    const vimeoCtrl = createStreamItemController({
      get item() {
        return makeItem({
          entry_kind: 'video',
          content_type: 'video',
          url: 'https://vimeo.com/12345',
        });
      },
    });
    expect(vimeoCtrl.buildMenuActions().map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
      'Mark watched',
      '---',
      'Details',
    ]);

    const prevActive = smartTube.activeDevice;
    smartTube.activeDevice = {
      id: 'tv-1',
      name: '   ',
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
    };
    try {
      const ytCtrl = createStreamItemController({
        get item() {
          return makeItem({
            entry_kind: 'video',
            content_type: 'video',
            url: 'https://www.youtube.com/watch?v=9bZkp7q19f0',
          });
        },
      });
      // Blank device name trims to 'TV' fallback
      expect(ytCtrl.buildMenuActions().map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
        'Mark watched',
        '---',
        'Queue on TV',
        '---',
        'Details',
      ]);
      expect(ytCtrl.buildMenuActions({ includeFinish: false, includeDetails: false, suppressQueueActions: true })).toEqual([]);
    } finally {
      smartTube.activeDevice = prevActive;
    }
  });

  it('handles unfinish confirmation race guard and audio queue mutations cleanly', async () => {
    let currentItem = makeItem({
      id: 'pod-1',
      content_type: 'audio',
      entry_kind: 'podcast_episode',
      audio_url: 'https://cdn.example/ep.mp3',
      is_finished: true,
      status: 'archived',
    });
    const onTriageRemoved = vi.fn();
    const triggerEl = {} as HTMLElement;
    const ctrl = createStreamItemController({
      get item() {
        return currentItem;
      },
      onTriageRemoved,
    });

    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});
    vi.spyOn(toast, 'show').mockReturnValue(1);

    // If item becomes unfinished while confirmation dialog is open, API call is skipped
    vi.spyOn(confirmDialog, 'ask').mockImplementationOnce(async () => {
      currentItem = { ...currentItem, is_finished: false };
      return true;
    });
    await ctrl.handleUnfinish(triggerEl);
    expect(postSpy).not.toHaveBeenCalled();
    expect(ctrl.busyTriage).toBe(false);

    // Happy-path unfinish invokes callback and clears busy flag
    currentItem = { ...currentItem, is_finished: true };
    const confirmSpy = vi.spyOn(confirmDialog, 'ask').mockResolvedValueOnce(true);
    await ctrl.handleUnfinish(triggerEl);
    expect(confirmSpy).toHaveBeenCalledWith(expect.objectContaining({ triggerEl }));
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/pod-1/unfinish', { requeue: true });
    expect(onTriageRemoved).toHaveBeenCalledWith('pod-1', 'unfinish');
    expect(ctrl.busyTriage).toBe(false);

    // Audio queue Play Next & Add/Remove Up Next clear busyAudioQueue even on rejection
    const addSpy = vi.spyOn(audioQueue, 'add').mockResolvedValue(true);
    const removeSpy = vi.spyOn(audioQueue, 'remove').mockResolvedValue(true);
    const hasSpy = vi.spyOn(audioQueue, 'has').mockReturnValue(false);

    await ctrl.handlePlayNext();
    expect(addSpy).toHaveBeenCalledWith('pod-1', 'next', null);
    expect(ctrl.busyAudioQueue).toBe(false);

    await ctrl.handleToggleAudioQueue();
    expect(addSpy).toHaveBeenCalledWith('pod-1', 'end', null);

    hasSpy.mockReturnValue(true);
    await ctrl.handleToggleAudioQueue();
    expect(removeSpy).toHaveBeenCalledWith('pod-1');

    addSpy.mockRejectedValueOnce(new Error('queue failed'));
    await expect(ctrl.handlePlayNext()).rejects.toThrow('queue failed');
    expect(ctrl.busyAudioQueue).toBe(false);
  });

  it('derives gated feed affinity state and suppresses author when identical to feed title', () => {
    const warmAffinity = {
      score: 0.65,
      intensity: 0.5,
      tier: 'warm' as const,
      denominator: 10,
      entryCount: 10,
      consumedCount: 8,
      summary: '8 of 10 consumed (80%)',
    };
    let item = makeItem({ feed_title: 'Systems Podcast', author: '  systems podcast  ' });
    let showFeedAffinity = true;

    const ctrl = createStreamItemController({
      get item() {
        return item;
      },
      get feedAffinity() {
        return warmAffinity;
      },
      get showFeedAffinity() {
        return showFeedAffinity;
      },
    });

    expect(ctrl.activeAffinity).toEqual(warmAffinity);
    expect(ctrl.affinityTier).toBe('warm');
    expect(ctrl.feedLinkTitle).toBe('8 of 10 consumed (80%)');
    expect(ctrl.distinctAuthor).toBe('');

    // Distinct author is trimmed and exposed.
    item = makeItem({ feed_title: 'Systems Podcast', author: '  Jane Doe  ' });
    expect(ctrl.distinctAuthor).toBe('Jane Doe');

    // Finished or dismissed items suppress activeAffinity while keeping feedLinkTitle tooltip.
    item = makeItem({ is_finished: true });
    expect(ctrl.activeAffinity).toBeNull();
    expect(ctrl.affinityTier).toBe('none');
    expect(ctrl.feedLinkTitle).toBe('8 of 10 consumed (80%)');

    item = makeItem({ status: 'archived', is_finished: false });
    expect(ctrl.activeAffinity).toBeNull();
    expect(ctrl.affinityTier).toBe('none');

    // Explicit showFeedAffinity = false (single-feed or non-stream variants) suppresses activeAffinity.
    item = makeItem();
    showFeedAffinity = false;
    expect(ctrl.activeAffinity).toBeNull();
    expect(ctrl.affinityTier).toBe('none');
    expect(ctrl.feedLinkTitle).toBe('8 of 10 consumed (80%)');

    // Non-null feedAffinity with intensity === 0 suppresses activeAffinity while keeping tooltip.
    const zeroIntensityAffinity = {
      score: 0.2,
      intensity: 0,
      tier: 'none' as const,
      denominator: 10,
      entryCount: 10,
      consumedCount: 2,
      summary: '2 of 10 consumed (20%)',
    };
    const zeroCtrl = createStreamItemController({
      get item() {
        return makeItem();
      },
      get feedAffinity() {
        return zeroIntensityAffinity;
      },
      get showFeedAffinity() {
        return true;
      },
    });
    expect(zeroCtrl.activeAffinity).toBeNull();
    expect(zeroCtrl.affinityTier).toBe('none');
    expect(zeroCtrl.feedLinkTitle).toBe('2 of 10 consumed (20%)');
  });
});
