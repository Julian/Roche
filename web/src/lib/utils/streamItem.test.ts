import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { FeedType, Item } from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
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

  it('restricts tileArtworkUrl feed fallback to podcasts while passing feedType to audio playback artwork', () => {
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

    // Non-podcast feedType does not fall back to square feed art on tiles.
    expect(ctrl.tileArtworkUrl).toBeNull();
    expect(ctrl.hasInProgress).toBe(true);
    expect(ctrl.progressPct).toBe(50);
    expect(ctrl.remainingText).toBe('15m left');

    // Switching feedType to 'podcast' enables row, tile, and audio player artwork fallback.
    feedType = 'podcast';
    expect(ctrl.rowThumbnailUrl).toBe('https://cdn.example/feed-art.jpg');
    expect(ctrl.tileArtworkUrl).toBe('https://cdn.example/feed-art.jpg');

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
      expect(localCtrl.tileArtworkUrl).toBe('/api/v1/media/thumb-media-9');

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
      expect(ytCtrl.tileArtworkUrl).toBe('https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg');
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
      // tileArtworkUrl still resolves hqdefault.jpg cleanly.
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
      void ytCtrl.tileArtworkUrl;
      await vi.advanceTimersByTimeAsync(35);
      expect(ytCtrl.tileArtworkUrl).toBe('https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg');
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
      expect(ctrl.tileArtworkUrl).toBe(
        'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=12.5',
      );
      expect(ctrl.tileArtworkFallbackUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');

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
});
