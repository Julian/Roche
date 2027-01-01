import { describe, expect, it } from 'vitest';
import type { EntryKind, FeedType, TierLetter } from '../api/types';
import {
  MAX_GRID_COLUMNS,
  MIN_GRID_COLUMNS,
  VIEW_MODE_STORAGE_PREFIX,
  aspectForEntryKind,
  aspectForInboxStream,
  boardsViewScopeKey,
  clampGridColumns,
  computeArtworkCoverage,
  computeAutoWebColumns,
  countRowKinds,
  decodeViewOverride,
  defaultFeedsViewConfig,
  defaultInboxViewConfig,
  defaultListViewConfig,
  defaultQueueViewConfig,
  diaryViewScopeKey,
  encodeViewOverride,
  estimateDefaultWebColumns,
  feedsViewScopeKey,
  formatUnreadBadgeCount,
  groupRowsByTier,
  hasFeedCoverArt,
  inboxViewScopeKey,
  inferKindForCollectionMeta,
  isPortraitFocalKind,
  listViewScopeKey,
  nextViewMode,
  parseEntryKind,
  parseGridColumns,
  parseShowLabelsParam,
  parseSingleKindFromRuleJson,
  parseUrlViewOverride,
  pruneViewOverride,
  queueViewScopeKey,
  readSavedViewOverride,
  registerViewModeShortcut,
  resolveCollectionAspect,
  resolveDominantListKind,
  resolveEntryTileFraming,
  resolveEmittedViewParam,
  resolveMaxWebColumns,
  resolveViewConfig,
  resolveWebTileDensity,
  updateOverrideColumns,
  updateOverrideMode,
  updateOverrideShowLabels,
  writeSavedViewOverride,
  type ViewMode,
  type ViewModeConfig,
} from './viewMode';

function createMemoryStorage(): Storage {
  const map = new Map<string, string>();
  return {
    get length() {
      return map.size;
    },
    clear() {
      map.clear();
    },
    getItem(key: string) {
      return map.has(key) ? (map.get(key) ?? null) : null;
    },
    key(index: number) {
      return [...map.keys()][index] ?? null;
    },
    removeItem(key: string) {
      map.delete(key);
    },
    setItem(key: string, value: string) {
      map.set(key, value);
    },
  };
}

describe('viewMode URL parsing, structured codec & localStorage persistence', () => {
  it('parses column counts and showLabels flags within bounds', () => {
    expect(clampGridColumns(0)).toBe(MIN_GRID_COLUMNS);
    expect(clampGridColumns(5.6)).toBe(6);
    expect(clampGridColumns(99)).toBe(MAX_GRID_COLUMNS);

    expect(parseGridColumns('1')).toBe(1);
    expect(parseGridColumns(' 8 ')).toBe(8);
    expect(parseGridColumns('12')).toBe(12);
    expect(parseGridColumns('0')).toBeNull();
    expect(parseGridColumns('13')).toBeNull();
    expect(parseGridColumns('-2')).toBeNull();
    expect(parseGridColumns('abc')).toBeNull();

    expect(parseShowLabelsParam('1')).toBe(true);
    expect(parseShowLabelsParam('true')).toBe(true);
    expect(parseShowLabelsParam('ON')).toBe(true);
    expect(parseShowLabelsParam('0')).toBe(false);
    expect(parseShowLabelsParam('false')).toBe(false);
    expect(parseShowLabelsParam('off')).toBe(false);
    expect(parseShowLabelsParam('maybe')).toBeNull();
  });

  it('encodes and decodes structured overrides and legacy list/grid/gallery strings', () => {
    expect(decodeViewOverride('list')).toEqual({ mode: 'list' });
    expect(decodeViewOverride('grid')).toEqual({ mode: 'grid', showLabels: true });
    expect(decodeViewOverride('GALLERY')).toEqual({ mode: 'grid', showLabels: false });
    expect(decodeViewOverride('bogus')).toBeNull();
    expect(decodeViewOverride('')).toBeNull();

    const encoded = encodeViewOverride({ mode: 'grid', showLabels: false, columns: 6 });
    expect(encoded).toBe('m:grid,l:0,c:6');
    expect(decodeViewOverride(encoded)).toEqual({ mode: 'grid', showLabels: false, columns: 6 });

    expect(decodeViewOverride('l:1,c:4')).toEqual({ showLabels: true, columns: 4 });
    expect(decodeViewOverride('m:gallery,c:5')).toEqual({
      mode: 'grid',
      showLabels: false,
      columns: 5,
    });
    // Token-order independence for legacy m:gallery combined with explicit l:1 or later mode token
    expect(decodeViewOverride('l:1,m:gallery')).toEqual({ mode: 'grid', showLabels: true });
    expect(decodeViewOverride('m:gallery,l:1')).toEqual({ mode: 'grid', showLabels: true });
    expect(decodeViewOverride('m:gallery,m:list')).toEqual({ mode: 'list' });
    expect(encodeViewOverride({})).toBe('');
  });

  it('parses URL overrides including backward-compatible ?view=gallery and optional labels/cols', () => {
    expect(parseUrlViewOverride(new URLSearchParams(''))).toBeNull();
    expect(parseUrlViewOverride(new URLSearchParams('view=list'))).toEqual({ mode: 'list' });
    expect(parseUrlViewOverride(new URLSearchParams('view=grid'))).toEqual({ mode: 'grid' });
    expect(parseUrlViewOverride(new URLSearchParams('view=gallery'))).toEqual({
      mode: 'grid',
      showLabels: false,
    });
    expect(parseUrlViewOverride(new URLSearchParams('view=grid&labels=0&cols=5'))).toEqual({
      mode: 'grid',
      showLabels: false,
      columns: 5,
    });
    expect(parseUrlViewOverride(new URLSearchParams('view=gallery&labels=1'))).toEqual({
      mode: 'grid',
      showLabels: true,
    });
  });

  it('builds consistent scope keys for lists, feeds, and inbox streams', () => {
    expect(listViewScopeKey('col-123')).toBe('list:col-123');
    expect(listViewScopeKey('col-123', null)).toBe('list:col-123');
    expect(listViewScopeKey('col-123', 'album')).toBe('list:col-123:album');
    expect(feedsViewScopeKey('all')).toBe('feeds:all');
    expect(feedsViewScopeKey('podcast')).toBe('feeds:podcast');
    expect(feedsViewScopeKey('youtube')).toBe('feeds:youtube');
    expect(inboxViewScopeKey({ feedId: 'feed-42', kindParam: '' })).toBe('inbox:feed:feed-42');
    expect(inboxViewScopeKey({ feedId: 'feed-42', kindParam: 'video' })).toBe('inbox:feed:feed-42');
    expect(inboxViewScopeKey({ feedId: null, tagId: 'tag-9', kindParam: 'article' })).toBe(
      'inbox:tag:tag-9',
    );
    expect(inboxViewScopeKey({ feedId: null, kindParam: 'video' })).toBe('inbox:kind:video');
    expect(inboxViewScopeKey({ feedId: '', kindParam: 'article' })).toBe('inbox:kind:article');
    expect(inboxViewScopeKey({})).toBe('inbox:all');
    expect(boardsViewScopeKey('board-7')).toBe('boards:board-7');
    expect(boardsViewScopeKey(null)).toBe('boards');
  });

  it('persists, reads, migrates legacy values, and clears overrides in storage', () => {
    const storage = createMemoryStorage();
    const key = listViewScopeKey('albums-id');

    expect(readSavedViewOverride(key, storage)).toBeNull();

    writeSavedViewOverride(key, { showLabels: true, columns: 5 }, storage);
    expect(storage.getItem(`${VIEW_MODE_STORAGE_PREFIX}${key}`)).toBe('l:1,c:5');
    expect(readSavedViewOverride(key, storage)).toEqual({ showLabels: true, columns: 5 });

    // Legacy stored values continue to decode cleanly
    storage.setItem(`${VIEW_MODE_STORAGE_PREFIX}${key}`, 'gallery');
    expect(readSavedViewOverride(key, storage)).toEqual({ mode: 'grid', showLabels: false });

    // Corrupted values fall back safely to null
    storage.setItem(`${VIEW_MODE_STORAGE_PREFIX}${key}`, 'bogus');
    expect(readSavedViewOverride(key, storage)).toBeNull();

    // Writing null/empty removes the key
    writeSavedViewOverride(key, { columns: 4 }, storage);
    writeSavedViewOverride(key, null, storage);
    expect(storage.getItem(`${VIEW_MODE_STORAGE_PREFIX}${key}`)).toBeNull();
    expect(readSavedViewOverride(key, storage)).toBeNull();
  });

  it('handles throwing storage gracefully', () => {
    const broken: Storage = {
      length: 0,
      clear() {
        throw new Error('blocked');
      },
      getItem() {
        throw new Error('blocked');
      },
      key() {
        return null;
      },
      removeItem() {
        throw new Error('blocked');
      },
      setItem() {
        throw new Error('blocked');
      },
    };
    expect(readSavedViewOverride('list:1', broken)).toBeNull();
    expect(() => writeSavedViewOverride('list:1', { mode: 'grid' }, broken)).not.toThrow();
    expect(() => writeSavedViewOverride('list:1', null, broken)).not.toThrow();
  });

  it('resolves priority per field: URL override > localStorage override > computed default', () => {
    const defaultCfg: ViewModeConfig = { mode: 'grid', showLabels: false, columns: null };
    expect(
      resolveViewConfig({
        urlOverride: { mode: 'list' },
        savedOverride: { showLabels: true, columns: 6 },
        defaultConfig: defaultCfg,
      }),
    ).toEqual({ mode: 'list', showLabels: true, columns: 6 });

    expect(
      resolveViewConfig({
        urlOverride: null,
        savedOverride: { showLabels: true, columns: 4 },
        defaultConfig: defaultCfg,
      }),
    ).toEqual({ mode: 'grid', showLabels: true, columns: 4 });

    expect(
      resolveViewConfig({
        urlOverride: null,
        savedOverride: null,
        defaultConfig: defaultCfg,
      }),
    ).toEqual(defaultCfg);
  });

  it('updates override fields and prunes legacy and default values cleanly to null', () => {
    const albumDefault: ViewModeConfig = { mode: 'grid', showLabels: false, columns: null };
    const diaryDefault: ViewModeConfig = { mode: 'list', showLabels: true, columns: null };
    const withLabels = updateOverrideShowLabels(null, true, albumDefault);
    expect(withLabels).toEqual({ showLabels: true });

    const withCols = updateOverrideColumns(withLabels, 5, albumDefault, 4);
    expect(withCols).toEqual({ showLabels: true, columns: 5 });

    // Returning columns to auto default clears only columns
    const backToAutoCols = updateOverrideColumns(withCols, 4, albumDefault, 4);
    expect(backToAutoCols).toEqual({ showLabels: true });

    // Returning labels to default clears the entire override
    expect(updateOverrideShowLabels(backToAutoCols, false, albumDefault)).toBeNull();

    // Switching mode preserves grid prefs while setting/clearing mode
    const switchedToList = updateOverrideMode(withCols, 'list', albumDefault);
    expect(switchedToList).toEqual({ mode: 'list', showLabels: true, columns: 5 });
    expect(updateOverrideMode(switchedToList, 'grid', albumDefault)).toEqual({
      showLabels: true,
      columns: 5,
    });

    // Legacy 'grid'/'gallery' decoded overrides prune redundant fields cleanly back to null
    const legacyGrid = decodeViewOverride('grid');
    expect(legacyGrid).toEqual({ mode: 'grid', showLabels: true });
    expect(updateOverrideMode(legacyGrid, 'list', diaryDefault)).toBeNull();
    expect(updateOverrideShowLabels(legacyGrid, false, albumDefault)).toBeNull();
    const legacyGallery = decodeViewOverride('gallery');
    expect(updateOverrideColumns(legacyGallery, 4, albumDefault, 4)).toBeNull();
    expect(
      pruneViewOverride({ mode: 'grid', showLabels: false, columns: 4 }, albumDefault, 4),
    ).toBeNull();
  });

  it('emits ?view= when non-default OR when overriding a conflicting localStorage preference', () => {
    expect(
      resolveEmittedViewParam({ mode: 'grid', defaultMode: 'grid', savedMode: null }),
    ).toBeUndefined();
    expect(
      resolveEmittedViewParam({ mode: 'grid', defaultMode: 'grid', savedMode: 'grid' }),
    ).toBeUndefined();
    expect(resolveEmittedViewParam({ mode: 'list', defaultMode: 'grid', savedMode: 'list' })).toBe(
      'list',
    );
    // Shared link ?view=grid while localStorage holds 'list' must stay pinned!
    expect(resolveEmittedViewParam({ mode: 'grid', defaultMode: 'grid', savedMode: 'list' })).toBe(
      'grid',
    );
  });

  it('computes responsive auto columns, max-column caps, and tile density cleanly', () => {
    expect(estimateDefaultWebColumns(350, 'landscape', true)).toBe(1);
    expect(estimateDefaultWebColumns(390, 'square', true)).toBe(2);
    expect(estimateDefaultWebColumns(390, 'square', false)).toBe(3);
    expect(estimateDefaultWebColumns(590, 'square', false)).toBe(3);
    expect(estimateDefaultWebColumns(1280, 'square', true)).toBeGreaterThanOrEqual(6);
    expect(estimateDefaultWebColumns(1280, 'landscape', false)).toBeGreaterThanOrEqual(4);

    // Container-width-derived auto columns match CSS auto-fill rules across variants & root font size
    expect(
      computeAutoWebColumns({
        containerWidthPx: 860,
        viewportWidthPx: 1280,
        rootFontSizePx: 17,
        aspect: 'square',
        showLabels: false,
      }),
    ).toBe(4);
    expect(
      computeAutoWebColumns({
        containerWidthPx: 860,
        viewportWidthPx: 1280,
        rootFontSizePx: 20,
        aspect: 'square',
        showLabels: false,
      }),
    ).toBe(4);
    expect(
      computeAutoWebColumns({
        containerWidthPx: 920,
        viewportWidthPx: 1280,
        rootFontSizePx: 17,
        aspect: 'square',
        showLabels: false,
      }),
    ).toBe(5);
    expect(
      computeAutoWebColumns({
        containerWidthPx: 370,
        viewportWidthPx: 375,
        aspect: 'square',
        showLabels: true,
        variant: 'stream',
      }),
    ).toBe(1);

    // Max column cap prevents sub-54px overflow on mobile while allowing 8 on 590px and 12 on desktop
    expect(resolveMaxWebColumns(350, true)).toBe(5);
    expect(resolveMaxWebColumns(350, false)).toBe(6);
    expect(resolveMaxWebColumns(580, true)).toBe(8);
    expect(resolveMaxWebColumns(960, true)).toBe(MAX_GRID_COLUMNS);

    // Tile density classification
    expect(resolveWebTileDensity(860, 4, true)).toBe('regular');
    expect(resolveWebTileDensity(860, 7, true)).toBe('compact');
    expect(resolveWebTileDensity(350, 5, true)).toBe('micro');
  });

  it('caps compact unread badge counts at 99+', () => {
    expect(formatUnreadBadgeCount(0)).toBe('');
    expect(formatUnreadBadgeCount(-3)).toBe('');
    expect(formatUnreadBadgeCount(Number.NaN)).toBe('');
    expect(formatUnreadBadgeCount(1)).toBe('1');
    expect(formatUnreadBadgeCount(99)).toBe('99');
    expect(formatUnreadBadgeCount(100)).toBe('99+');
    expect(formatUnreadBadgeCount(420)).toBe('99+');
  });
});

describe('rule_json, collection metadata inference, and dominant kind resolution', () => {
  it('parses EntryKind values', () => {
    expect(parseEntryKind('album')).toBe('album');
    expect(parseEntryKind('PODCAST_EPISODE')).toBe('podcast_episode');
    expect(parseEntryKind('unknown')).toBeNull();
    expect(parseEntryKind('')).toBeNull();
  });

  it('extracts single kind from dynamic rule_json and rejects multi-kind rules', () => {
    expect(parseSingleKindFromRuleJson('{"kind":"album"}')).toBe('album');
    expect(parseSingleKindFromRuleJson('{"kind":"movie","consumed":true}')).toBe('movie');
    expect(parseSingleKindFromRuleJson('{"kind":"podcast","kinds":[]}')).toBe('podcast');
    expect(parseSingleKindFromRuleJson('{"kind":"album","kinds":["song"]}')).toBeNull();
    expect(parseSingleKindFromRuleJson('{"kinds":["movie","tv"]}')).toBeNull();
    expect(parseSingleKindFromRuleJson('{"consumed":true}')).toBeNull();
    expect(parseSingleKindFromRuleJson('not json')).toBeNull();
    expect(parseSingleKindFromRuleJson('[]')).toBeNull();
    expect(parseSingleKindFromRuleJson(null)).toBeNull();
  });

  it('infers EntryKind from collection slug and title mirroring Android inferForCollectionMeta', () => {
    expect(inferKindForCollectionMeta('albums', 'Albums')).toBe('album');
    expect(inferKindForCollectionMeta('want:watch', 'Want to Watch')).toBe('movie');
    expect(inferKindForCollectionMeta('want:listen', 'Want to Listen')).toBe('album');
    expect(inferKindForCollectionMeta('want:play', 'Backlog')).toBe('game');
    expect(inferKindForCollectionMeta('want:read', 'Reading List')).toBe('article');
    expect(inferKindForCollectionMeta('want:book', 'Books to Read')).toBe('book');
    expect(inferKindForCollectionMeta('want:videos', 'Videos')).toBe('video');
    expect(inferKindForCollectionMeta('custom-slug', 'Films')).toBe('movie');
    expect(inferKindForCollectionMeta(null, 'Podcast Shows')).toBe('podcast');
    expect(inferKindForCollectionMeta(null, 'Artists')).toBe('artist');
    expect(inferKindForCollectionMeta('design-classics', 'Design Classics')).toBeNull();
    expect(inferKindForCollectionMeta('starred', 'Starred')).toBeNull();
  });

  it('resolves dominant list kind in exact priority order and enforces 80% threshold', () => {
    expect(
      resolveDominantListKind({
        ruleJson: '{"kind":"album"}',
        kindCounts: [],
        slug: 'anything',
      }),
    ).toBe('album');

    expect(
      resolveDominantListKind({
        kindCounts: [
          ['movie', 4],
          ['tv', 1],
        ],
        slug: 'my-watchlist',
      }),
    ).toBe('movie');

    expect(
      resolveDominantListKind({
        kindCounts: [
          ['movie', 79],
          ['tv', 21],
        ],
        slug: 'movies',
        title: 'Movies',
      }),
    ).toBeNull();

    expect(
      resolveDominantListKind({
        kindCounts: [
          ['book', 80],
          ['article', 20],
        ],
      }),
    ).toBe('book');

    expect(
      resolveDominantListKind({
        kindCounts: [],
        slug: 'podcasts',
        title: 'My Podcasts',
      }),
    ).toBe('podcast');

    expect(
      resolveDominantListKind({
        kindCounts: [],
        slug: 'favorites-2026',
        title: 'Favorites 2026',
      }),
    ).toBeNull();
  });
});

describe('artwork coverage & Catalog List default view configs', () => {
  it('computes artwork coverage accurately', () => {
    expect(computeArtworkCoverage([])).toBe(0);
    expect(
      computeArtworkCoverage([
        { entry: { thumbnail_url: 'https://img.example/1.jpg' } },
        { entry: { thumbnail_url: null } },
      ]),
    ).toBe(0.5);
    expect(
      computeArtworkCoverage([
        { entry: { thumbnail_url: 'https://img.example/1.jpg' } },
        { entry: { thumbnail_url: 'https://img.example/icon.ico' } },
        { entry: { thumbnail_url: '' } },
      ]),
    ).toBeCloseTo(1 / 3);
  });

  it('maps every EntryKind to the exact Web default view config', () => {
    // Cover wall (grid, labels off)
    expect(defaultListViewConfig('album', 0)).toEqual({
      mode: 'grid',
      showLabels: false,
      columns: null,
    });
    expect(defaultListViewConfig('podcast', 0)).toEqual({
      mode: 'grid',
      showLabels: false,
      columns: null,
    });

    // Labeled grid
    expect(defaultListViewConfig('artist', 0)).toEqual({
      mode: 'grid',
      showLabels: true,
      columns: null,
    });
    expect(defaultListViewConfig('channel', 0)).toEqual({
      mode: 'grid',
      showLabels: true,
      columns: null,
    });
    expect(defaultListViewConfig('video', 0)).toEqual({
      mode: 'grid',
      showLabels: true,
      columns: null,
    });

    // Artwork-coverage >= 50% guard for movie/tv/book/game
    for (const kind of ['movie', 'tv', 'book', 'game'] as const) {
      expect(defaultListViewConfig(kind, Number.NaN).mode).toBe('list');
      expect(defaultListViewConfig(kind, -0.5).mode).toBe('list');
      expect(defaultListViewConfig(kind, 0).mode).toBe('list');
      expect(defaultListViewConfig(kind, 0.49).mode).toBe('list');
      expect(defaultListViewConfig(kind, 0.5)).toEqual({
        mode: 'grid',
        showLabels: true,
        columns: null,
      });
      expect(defaultListViewConfig(kind, 1)).toEqual({
        mode: 'grid',
        showLabels: true,
        columns: null,
      });
    }

    // Always list
    for (const kind of [
      'song',
      'podcast_episode',
      'article',
      'paper',
      'publication',
      'collection',
      null,
    ] as ReadonlyArray<EntryKind | null>) {
      expect(defaultListViewConfig(kind, 1)).toEqual({
        mode: 'list',
        showLabels: true,
        columns: null,
      });
    }
  });
});

describe('Feeds Directory & Inbox Stream default view configs', () => {
  it('resolves exact Feeds directory defaults by kindFilter', () => {
    const cases: Array<['all' | FeedType, ViewModeConfig]> = [
      ['all', { mode: 'list', showLabels: true, columns: null }],
      ['rss', { mode: 'list', showLabels: true, columns: null }],
      ['arxiv', { mode: 'list', showLabels: true, columns: null }],
      ['podcast', { mode: 'grid', showLabels: false, columns: null }],
      ['youtube', { mode: 'grid', showLabels: true, columns: null }],
    ];
    for (const [filter, expected] of cases) {
      expect(defaultFeedsViewConfig(filter)).toEqual(expected);
    }
  });

  it('checks feed cover art asset-awareness (never upscaling RSS/arXiv or icons)', () => {
    expect(
      hasFeedCoverArt({ feed_type: 'rss', thumbnail_url: 'https://blog.example/cover.png' }),
    ).toBe(false);
    expect(
      hasFeedCoverArt({ feed_type: 'arxiv', thumbnail_url: 'https://arxiv.org/logo.png' }),
    ).toBe(false);
    expect(
      hasFeedCoverArt({ feed_type: 'podcast', thumbnail_url: 'https://cdn.example/show.jpg' }),
    ).toBe(true);
    expect(
      hasFeedCoverArt({ feed_type: 'podcast', thumbnail_url: 'https://cdn.example/favicon.ico' }),
    ).toBe(false);
    expect(hasFeedCoverArt({ feed_type: 'podcast', thumbnail_url: null })).toBe(false);
    expect(
      hasFeedCoverArt({ feed_type: 'youtube', thumbnail_url: 'https://yt.example/avatar.jpg' }),
    ).toBe(true);
    expect(
      hasFeedCoverArt({ feed_type: 'youtube', thumbnail_url: 'https://yt.example/icon.svg' }),
    ).toBe(false);
  });

  it('sets exact defaults for Inbox', () => {
    expect(defaultInboxViewConfig({ activeFeed: null, kindParam: '' }).mode).toBe('list');
    expect(defaultInboxViewConfig({ activeFeed: null, kindParam: 'video' })).toEqual({
      mode: 'grid',
      showLabels: true,
      columns: null,
    });
    expect(defaultInboxViewConfig({ activeFeed: { feed_type: 'youtube' }, kindParam: '' })).toEqual(
      {
        mode: 'grid',
        showLabels: true,
        columns: null,
      },
    );
    expect(defaultInboxViewConfig({ activeFeed: { feed_type: 'rss' }, kindParam: '' }).mode).toBe(
      'list',
    );
    expect(
      defaultInboxViewConfig({ activeFeed: { feed_type: 'podcast' }, kindParam: '' }).mode,
    ).toBe('list');
    expect(defaultInboxViewConfig({ activeFeed: { feed_type: 'arxiv' }, kindParam: '' }).mode).toBe(
      'list',
    );
  });
});

describe('aspect ratio mapping, focal framing, and tier grouping', () => {
  it('maps every EntryKind to the exact aspect ratio', () => {
    for (const k of ['movie', 'tv', 'book', 'game'] as const) {
      expect(aspectForEntryKind(k)).toBe('portrait');
    }
    for (const k of ['video', 'article'] as const) {
      expect(aspectForEntryKind(k)).toBe('landscape');
    }
    for (const k of [
      'album',
      'podcast',
      'artist',
      'channel',
      'song',
      'podcast_episode',
      'paper',
      'publication',
      'collection',
    ] as const) {
      expect(aspectForEntryKind(k)).toBe('square');
    }
  });

  it('resolves mixed collection aspect ratio with 85% threshold and square fallback', () => {
    expect(resolveCollectionAspect('movie', [])).toBe('portrait');
    expect(resolveCollectionAspect('video', [])).toBe('landscape');
    expect(resolveCollectionAspect('album', [])).toBe('square');

    expect(
      resolveCollectionAspect(null, [
        ['movie', 10],
        ['book', 7],
        ['album', 3],
      ]),
    ).toBe('portrait');

    expect(
      resolveCollectionAspect(null, [
        ['movie', 10],
        ['book', 6],
        ['album', 4],
      ]),
    ).toBe('square');

    expect(
      resolveCollectionAspect(null, [
        ['video', 12],
        ['article', 5],
        ['podcast', 3],
      ]),
    ).toBe('landscape');

    expect(resolveCollectionAspect(null, [])).toBe('square');
  });

  it('maps inbox stream aspect ratio and portrait focal framing', () => {
    expect(aspectForInboxStream({ kindParam: 'video' })).toBe('landscape');
    expect(aspectForInboxStream({ kindParam: 'article' })).toBe('landscape');
    expect(aspectForInboxStream({ kindParam: 'podcast' })).toBe('square');
    expect(aspectForInboxStream({ kindParam: 'audio' })).toBe('square');
    expect(aspectForInboxStream({ kindParam: 'paper' })).toBe('square');
    expect(aspectForInboxStream({})).toBe('landscape');
    expect(aspectForInboxStream({ activeFeed: { feed_type: 'youtube' } })).toBe('landscape');
    expect(aspectForInboxStream({ activeFeed: { feed_type: 'rss' } })).toBe('landscape');
    expect(aspectForInboxStream({ activeFeed: { feed_type: 'podcast' } })).toBe('square');
    expect(aspectForInboxStream({ activeFeed: { feed_type: 'arxiv' } })).toBe('square');

    expect(isPortraitFocalKind('artist')).toBe(true);
    expect(isPortraitFocalKind('channel')).toBe(true);
    expect(isPortraitFocalKind('album')).toBe(false);
    expect(isPortraitFocalKind('movie')).toBe(false);
  });

  it('groups ranked rows by S, A, B, C, D, and Unranked omitting empty tiers and handling edge cases', () => {
    type Row = { id: string; tier: TierLetter | null; is_unranked?: boolean };
    expect(groupRowsByTier<Row>([])).toEqual([]);
    expect(
      groupRowsByTier<Row>([{ id: 'u1', tier: null, is_unranked: true }]).map((g) => [
        g.key,
        g.tier,
        g.label,
        g.rows.map((r) => r.id),
      ]),
    ).toEqual([['unranked', null, 'Unranked', ['u1']]]);

    const rows: Row[] = [
      { id: '1', tier: 'S' },
      { id: '2', tier: 'S' },
      { id: '3', tier: 'B' },
      { id: '4', tier: null, is_unranked: true },
      { id: '5', tier: 'D' },
      { id: '6', tier: 'A', is_unranked: true },
    ];
    const groups = groupRowsByTier(rows);
    expect(groups.map((g) => [g.key, g.tier, g.rows.map((r) => r.id)])).toEqual([
      ['S', 'S', ['1', '2']],
      ['B', 'B', ['3']],
      ['D', 'D', ['5']],
      ['unranked', null, ['4', '6']],
    ]);
  });
});

describe('nextViewMode toggling and v keyboard shortcut helper', () => {
  function createFakeEventTarget() {
    const listeners = new Map<string, Set<(event: Event) => void>>();
    return {
      addEventListener(type: string, listener: (event: Event) => void) {
        let set = listeners.get(type);
        if (!set) {
          set = new Set();
          listeners.set(type, set);
        }
        set.add(listener);
      },
      removeEventListener(type: string, listener: (event: Event) => void) {
        listeners.get(type)?.delete(listener);
      },
      dispatch(type: string, event: unknown) {
        for (const fn of listeners.get(type) ?? []) {
          fn(event as Event);
        }
      },
    };
  }

  function makeKeyEvent(
    overrides: {
      key?: string;
      shiftKey?: boolean;
      repeat?: boolean;
      metaKey?: boolean;
      ctrlKey?: boolean;
      altKey?: boolean;
      matchedSelectors?: readonly string[];
    } = {},
  ) {
    let prevented = false;
    const matched = overrides.matchedSelectors ?? [];
    return {
      key: overrides.key ?? 'v',
      shiftKey: overrides.shiftKey ?? false,
      repeat: overrides.repeat ?? false,
      metaKey: overrides.metaKey ?? false,
      ctrlKey: overrides.ctrlKey ?? false,
      altKey: overrides.altKey ?? false,
      target: {
        closest(selector: string) {
          const parts = selector.split(',').map((s) => s.trim());
          return parts.some((p) => matched.includes(p)) ? ({} as Element) : null;
        },
      } as unknown as EventTarget,
      preventDefault() {
        prevented = true;
      },
      get defaultPrevented() {
        return prevented;
      },
    };
  }

  it('toggles List <-> Grid cleanly', () => {
    expect(nextViewMode('list')).toBe('grid');
    expect(nextViewMode('grid')).toBe('list');
  });

  it('registers v shortcut, guards inputs/modals/modifiers/disabled, and unsubscribes cleanly', () => {
    const bus = createFakeEventTarget();
    let current: ViewMode = 'list';
    let enabled = true;
    let modalOpen = false;
    const calls: ViewMode[] = [];

    const unsub = registerViewModeShortcut({
      getCurrentMode: () => current,
      onCycle: (next) => {
        current = next;
        calls.push(next);
      },
      isEnabled: () => enabled,
      isModalOpen: () => modalOpen,
      target: bus,
    });

    const e1 = makeKeyEvent();
    bus.dispatch('keydown', e1);
    expect(e1.defaultPrevented).toBe(true);
    expect(current).toBe('grid');

    bus.dispatch('keydown', makeKeyEvent());
    expect(current).toBe('list');

    const ignoredEvents = [
      makeKeyEvent({ key: 'g' }),
      makeKeyEvent({ key: 'V', shiftKey: false }),
      makeKeyEvent({ key: 'V', shiftKey: true }),
      makeKeyEvent({ shiftKey: true }),
      makeKeyEvent({ repeat: true }),
      makeKeyEvent({ metaKey: true }),
      makeKeyEvent({ ctrlKey: true }),
      makeKeyEvent({ altKey: true }),
      makeKeyEvent({ matchedSelectors: ['input'] }),
      makeKeyEvent({ matchedSelectors: ['textarea'] }),
      makeKeyEvent({ matchedSelectors: ['select'] }),
      makeKeyEvent({ matchedSelectors: ['[contenteditable]:not([contenteditable="false"])'] }),
      makeKeyEvent({ matchedSelectors: ['dialog[open]'] }),
    ];
    for (const ev of ignoredEvents) {
      bus.dispatch('keydown', ev);
      expect(ev.defaultPrevented).toBe(false);
    }
    expect(calls).toEqual(['grid', 'list']);

    modalOpen = true;
    const modalEv = makeKeyEvent();
    bus.dispatch('keydown', modalEv);
    expect(modalEv.defaultPrevented).toBe(false);
    modalOpen = false;

    enabled = false;
    const disabledEv = makeKeyEvent();
    bus.dispatch('keydown', disabledEv);
    expect(disabledEv.defaultPrevented).toBe(false);
    enabled = true;

    unsub();
    const afterUnsub = makeKeyEvent();
    bus.dispatch('keydown', afterUnsub);
    expect(afterUnsub.defaultPrevented).toBe(false);
    expect(calls).toEqual(['grid', 'list']);
  });
});

describe('Unified Queue & Diary view mode scope keys and defaults', () => {
  it('builds consistent Queue and Diary scope keys without colliding default vs all', () => {
    expect(queueViewScopeKey()).toBe('queue:all');
    expect(queueViewScopeKey('')).toBe('queue:all');
    expect(queueViewScopeKey(null)).toBe('queue:all');
    expect(queueViewScopeKey('all')).toBe('queue:all');
    expect(queueViewScopeKey('album')).toBe('queue:kind:album');
    expect(queueViewScopeKey('  MOVIE ')).toBe('queue:kind:movie');
    expect(queueViewScopeKey('bogus')).toBe('queue:all');

    expect(diaryViewScopeKey()).toBe('diary:default');
    expect(diaryViewScopeKey('')).toBe('diary:default');
    expect(diaryViewScopeKey(null)).toBe('diary:default');
    expect(diaryViewScopeKey('all')).toBe('diary:all');
    expect(diaryViewScopeKey('  ALL ')).toBe('diary:all');
    expect(diaryViewScopeKey('')).not.toBe(diaryViewScopeKey('all'));
    expect(diaryViewScopeKey('album')).toBe('diary:album');
    expect(diaryViewScopeKey('  BOOK ')).toBe('diary:book');
    expect(diaryViewScopeKey('bogus')).toBe('diary:default');
  });

  it('tallies row entry kinds cleanly', () => {
    expect(countRowKinds([])).toEqual([]);
    expect(
      countRowKinds([
        { entry: { kind: 'book' } },
        { entry: { kind: 'book' } },
        { entry: { kind: 'album' } },
      ]),
    ).toEqual([
      ['book', 2],
      ['album', 1],
    ]);
  });

  it('computes exact default unified Queue view configs for All (mixed vs homogeneous) and kind-filtered views', () => {
    // Mixed All queue defaults to List even with 100% cover coverage
    expect(
      defaultQueueViewConfig({
        selectedKind: null,
        rows: [
          { entry: { kind: 'book' } },
          { entry: { kind: 'movie' } },
          { entry: { kind: 'album' } },
        ],
        baselineCoverage: 1,
      }),
    ).toEqual({ mode: 'list', showLabels: true, columns: null });

    // Empty All queue defaults to List
    expect(defaultQueueViewConfig({ selectedKind: null, rows: [], baselineCoverage: 0 })).toEqual({
      mode: 'list',
      showLabels: true,
      columns: null,
    });

    // Homogeneous All queue adopts that single kind's visual default
    expect(
      defaultQueueViewConfig({
        selectedKind: null,
        rows: [{ entry: { kind: 'album' } }, { entry: { kind: 'album' } }],
        baselineCoverage: 0,
      }),
    ).toEqual({ mode: 'grid', showLabels: false, columns: null });
    expect(
      defaultQueueViewConfig({
        selectedKind: null,
        rows: [{ entry: { kind: 'video' } }],
        baselineCoverage: 0,
      }),
    ).toEqual({ mode: 'grid', showLabels: true, columns: null });
    expect(
      defaultQueueViewConfig({
        selectedKind: null,
        rows: [{ entry: { kind: 'article' } }],
        baselineCoverage: 1,
      }),
    ).toEqual({ mode: 'list', showLabels: true, columns: null });

    // Kind-filtered Queue views always use that kind's natural visual default
    expect(
      defaultQueueViewConfig({ selectedKind: 'album', rows: [], baselineCoverage: 0 }),
    ).toEqual({ mode: 'grid', showLabels: false, columns: null });
    expect(
      defaultQueueViewConfig({ selectedKind: 'podcast', rows: [], baselineCoverage: 0 }),
    ).toEqual({ mode: 'grid', showLabels: false, columns: null });
    expect(
      defaultQueueViewConfig({ selectedKind: 'video', rows: [], baselineCoverage: 0 }),
    ).toEqual({ mode: 'grid', showLabels: true, columns: null });
    expect(
      defaultQueueViewConfig({ selectedKind: 'artist', rows: [], baselineCoverage: 0 }),
    ).toEqual({ mode: 'grid', showLabels: true, columns: null });
    expect(
      defaultQueueViewConfig({ selectedKind: 'article', rows: [], baselineCoverage: 1 }),
    ).toEqual({ mode: 'list', showLabels: true, columns: null });
    expect(
      defaultQueueViewConfig({ selectedKind: 'paper', rows: [], baselineCoverage: 1 }),
    ).toEqual({ mode: 'list', showLabels: true, columns: null });

    for (const kind of ['book', 'movie', 'tv', 'game'] as const) {
      expect(
        defaultQueueViewConfig({ selectedKind: kind, rows: [], baselineCoverage: 0 }).mode,
      ).toBe('list');
      expect(
        defaultQueueViewConfig({ selectedKind: kind, rows: [], baselineCoverage: 0.49 }).mode,
      ).toBe('list');
      expect(
        defaultQueueViewConfig({ selectedKind: kind, rows: [], baselineCoverage: 0.5 }),
      ).toEqual({ mode: 'grid', showLabels: true, columns: null });
      expect(defaultQueueViewConfig({ selectedKind: kind, rows: [], baselineCoverage: 1 })).toEqual(
        { mode: 'grid', showLabels: true, columns: null },
      );
    }
  });

  it('resolves entry tile framing across grid/gallery modes, circular artists, and mixed aspects', () => {
    // Matching aspect in labeled grid -> cover, non-circular
    expect(
      resolveEntryTileFraming({
        entryKind: 'book',
        gridAspect: 'portrait',
        showLabels: true,
      }),
    ).toEqual({
      aspect: 'portrait',
      fit: 'cover',
      focalTop: false,
      circular: false,
    });

    // Mismatched aspect in labeled grid -> contain letterboxing
    expect(
      resolveEntryTileFraming({
        entryKind: 'video',
        gridAspect: 'square',
        showLabels: true,
      }),
    ).toEqual({
      aspect: 'square',
      fit: 'contain',
      focalTop: false,
      circular: false,
    });

    // Circular artist tile in labeled grid overrides aspect to square with cover and focalTop
    expect(
      resolveEntryTileFraming({
        entryKind: 'artist',
        gridAspect: 'portrait',
        showLabels: true,
        circularArtist: true,
      }),
    ).toEqual({
      aspect: 'square',
      fit: 'cover',
      focalTop: true,
      circular: true,
    });

    // Non-artist in circularArtist grid is never circular
    expect(
      resolveEntryTileFraming({
        entryKind: 'channel',
        gridAspect: 'portrait',
        showLabels: true,
        circularArtist: true,
      }),
    ).toEqual({
      aspect: 'portrait',
      fit: 'contain',
      focalTop: true,
      circular: false,
    });

    // Gallery mode (showLabels=false) always uses gridAspect + cover and never circular
    expect(
      resolveEntryTileFraming({
        entryKind: 'artist',
        gridAspect: 'portrait',
        showLabels: false,
        circularArtist: true,
      }),
    ).toEqual({
      aspect: 'portrait',
      fit: 'cover',
      focalTop: true,
      circular: false,
    });
  });
});
