import { describe, expect, it } from 'vitest';
import type { EntryKind, FeedType, TierLetter } from '../api/types';
import {
  GALLERY_DENSITY_STORAGE_KEY,
  VIEW_MODE_STORAGE_PREFIX,
  aspectForEntryKind,
  aspectForInboxStream,
  canSwitchInboxView,
  clearSavedViewMode,
  computeArtworkCoverage,
  countRowKinds,
  defaultFeedsViewMode,
  defaultInboxViewMode,
  defaultListViewMode,
  defaultWantQueueViewMode,
  diaryViewScopeKey,
  feedsViewScopeKey,
  formatUnreadBadgeCount,
  groupRowsByTier,
  hasFeedCoverArt,
  hasUsableArtworkUrl,
  inboxViewScopeKey,
  inferKindForCollectionMeta,
  isPortraitFocalKind,
  listViewScopeKey,
  nextViewMode,
  parseEntryKind,
  parseGalleryDensity,
  parseSingleKindFromRuleJson,
  parseViewMode,
  readGalleryDensity,
  readSavedViewMode,
  registerViewModeShortcut,
  resolveCollectionAspect,
  resolveDominantListKind,
  resolveEmittedViewParam,
  resolveViewMode,
  safeArtworkUrl,
  wantQueueViewScopeKey,
  writeGalleryDensity,
  writeSavedViewMode,
  type ViewMode,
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

describe('viewMode URL parsing & localStorage persistence', () => {
  it('parses valid view mode tokens case-insensitively and rejects invalid ones', () => {
    expect(parseViewMode('list')).toBe('list');
    expect(parseViewMode('GRID')).toBe('grid');
    expect(parseViewMode('  Gallery  ')).toBe('gallery');
    expect(parseViewMode('')).toBeNull();
    expect(parseViewMode('previews')).toBeNull();
    expect(parseViewMode('compact')).toBeNull();
    expect(parseViewMode(null)).toBeNull();
    expect(parseViewMode(undefined)).toBeNull();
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
    expect(inboxViewScopeKey({ feedId: null, kindParam: 'video' })).toBe('inbox:kind:video');
    expect(inboxViewScopeKey({ feedId: '', kindParam: 'article' })).toBeNull();
    expect(inboxViewScopeKey({})).toBeNull();
  });

  it('persists, reads, and clears view mode overrides in storage', () => {
    const storage = createMemoryStorage();
    const key = listViewScopeKey('albums-id');

    expect(readSavedViewMode(key, storage)).toBeNull();

    writeSavedViewMode(key, 'grid', storage);
    expect(storage.getItem(`${VIEW_MODE_STORAGE_PREFIX}${key}`)).toBe('grid');
    expect(readSavedViewMode(key, storage)).toBe('grid');

    // Corrupted values fall back safely to null
    storage.setItem(`${VIEW_MODE_STORAGE_PREFIX}${key}`, 'bogus');
    expect(readSavedViewMode(key, storage)).toBeNull();

    writeSavedViewMode(key, 'list', storage);
    clearSavedViewMode(key, storage);
    expect(readSavedViewMode(key, storage)).toBeNull();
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
    expect(readSavedViewMode('list:1', broken)).toBeNull();
    expect(() => writeSavedViewMode('list:1', 'gallery', broken)).not.toThrow();
    expect(() => clearSavedViewMode('list:1', broken)).not.toThrow();
  });

  it('resolves priority: URL param > localStorage override > computed default', () => {
    expect(resolveViewMode({ urlParam: 'list', savedMode: 'grid', defaultMode: 'gallery' })).toBe('list');
    expect(resolveViewMode({ urlParam: 'invalid', savedMode: 'grid', defaultMode: 'gallery' })).toBe('grid');
    expect(resolveViewMode({ urlParam: null, savedMode: 'grid', defaultMode: 'gallery' })).toBe('grid');
    expect(resolveViewMode({ urlParam: null, savedMode: null, defaultMode: 'gallery' })).toBe('gallery');
  });

  it('emits ?view= when non-default OR when overriding a conflicting localStorage preference', () => {
    expect(
      resolveEmittedViewParam({ mode: 'gallery', defaultMode: 'gallery', savedMode: null }),
    ).toBeUndefined();
    expect(
      resolveEmittedViewParam({ mode: 'gallery', defaultMode: 'gallery', savedMode: 'gallery' }),
    ).toBeUndefined();
    expect(
      resolveEmittedViewParam({ mode: 'list', defaultMode: 'gallery', savedMode: 'list' }),
    ).toBe('list');
    expect(
      resolveEmittedViewParam({ mode: 'grid', defaultMode: 'gallery', savedMode: null }),
    ).toBe('grid');
    // Shared link ?view=gallery while localStorage holds 'list' must stay pinned!
    expect(
      resolveEmittedViewParam({ mode: 'gallery', defaultMode: 'gallery', savedMode: 'list' }),
    ).toBe('gallery');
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
    // 1. Single-kind rule_json wins even when empty or mismatched
    expect(
      resolveDominantListKind({
        ruleJson: '{"kind":"album"}',
        kindCounts: [],
        slug: 'anything',
      }),
    ).toBe('album');

    // 2. >= 80% threshold on kindCounts (4/5 = 80%)
    expect(
      resolveDominantListKind({
        kindCounts: [
          ['movie', 4],
          ['tv', 1],
        ],
        slug: 'my-watchlist',
      }),
    ).toBe('movie');

    // Below 80% (79/100 = 79%) -> Mixed (null), does NOT fall back to slug/title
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

    // Exact 80/100 -> dominant
    expect(
      resolveDominantListKind({
        kindCounts: [
          ['book', 80],
          ['article', 20],
        ],
      }),
    ).toBe('book');

    // 3. Empty list falls back to slug/title
    expect(
      resolveDominantListKind({
        kindCounts: [],
        slug: 'podcasts',
        title: 'My Podcasts',
      }),
    ).toBe('podcast');

    // 4. Empty list with generic title -> Mixed (null)
    expect(
      resolveDominantListKind({
        kindCounts: [],
        slug: 'favorites-2026',
        title: 'Favorites 2026',
      }),
    ).toBeNull();
  });
});

describe('artwork coverage & Catalog List default view modes', () => {
  it('validates usable artwork URLs against cross-stack HTTPS, public-host, icon, emoji, and tracker rules', () => {
    expect(safeArtworkUrl('https://covers.example/album.jpg')).toBe('https://covers.example/album.jpg');
    expect(hasUsableArtworkUrl('https://covers.example/album.jpg')).toBe(true);
    expect(hasUsableArtworkUrl('https://covers.example/pixel-art-album.jpg')).toBe(true);

    // Rejects non-HTTPS, credentialed, synthetic, loopback, and private hosts
    expect(hasUsableArtworkUrl('http://img.example/poster.jpg')).toBe(false);
    expect(hasUsableArtworkUrl('https://user:pass@covers.example/album.jpg')).toBe(false);
    expect(hasUsableArtworkUrl('https://roche.local/placeholder.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://127.0.0.1/cover.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://localhost/cover.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://[::1]/cover.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://10.0.0.5/cover.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://192.168.1.2/cover.png')).toBe(false);

    // Rejects favicons, touch/pinned/ms-tile icons, favicon proxies, and percent-encoded icon paths
    expect(hasUsableArtworkUrl('https://blog.example/favicon.ico')).toBe(false);
    expect(hasUsableArtworkUrl('https://blog.example/favicon.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://blog.example/%66avicon.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://blog.example/apple-touch-icon.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://blog.example/apple-touch-icon-180x180.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://blog.example/safari-pinned-tab.svg')).toBe(false);
    expect(hasUsableArtworkUrl('https://blog.example/mstile-150x150.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://icons.duckduckgo.com/ip3/blog.example.ico')).toBe(false);
    expect(hasUsableArtworkUrl('https://www.google.com/s2/favicons?domain=blog.example')).toBe(false);
    expect(
      hasUsableArtworkUrl('https://t2.gstatic.com/faviconV2?client=SOCIAL&url=https://blog.example'),
    ).toBe(false);

    // Rejects SVG/ICO, emojis, tracking pixels, unsafe schemes, and empty values
    expect(hasUsableArtworkUrl('https://blog.example/logo.svg')).toBe(false);
    expect(hasUsableArtworkUrl('https://s.w.org/images/core/emoji/14.0.0/72x72/1f600.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://twemoji.maxcdn.com/v/latest/72x72/1f600.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://cdn.example/spacer.gif')).toBe(false);
    expect(hasUsableArtworkUrl('https://cdn.example/1x1.gif')).toBe(false);
    expect(hasUsableArtworkUrl('https://cdn.example/pixel.png')).toBe(false);
    expect(hasUsableArtworkUrl('https://pixel.example/beacon.png')).toBe(false);
    expect(hasUsableArtworkUrl('javascript:alert(1)')).toBe(false);
    expect(hasUsableArtworkUrl('')).toBe(false);
    expect(hasUsableArtworkUrl(null)).toBe(false);
    expect(safeArtworkUrl(null)).toBeNull();
  });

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

  it('maps every EntryKind to the exact Web default view mode', () => {
    // Always gallery
    expect(defaultListViewMode('album', 0)).toBe('gallery');
    expect(defaultListViewMode('podcast', 0)).toBe('gallery');

    // Always grid
    expect(defaultListViewMode('artist', 0)).toBe('grid');
    expect(defaultListViewMode('channel', 0)).toBe('grid');
    expect(defaultListViewMode('video', 0)).toBe('grid');

    // Artwork-coverage >= 50% guard for movie/tv/book/game (including NaN & negative coverage)
    for (const kind of ['movie', 'tv', 'book', 'game'] as const) {
      expect(defaultListViewMode(kind, Number.NaN)).toBe('list');
      expect(defaultListViewMode(kind, -0.5)).toBe('list');
      expect(defaultListViewMode(kind, 0)).toBe('list');
      expect(defaultListViewMode(kind, 0.49)).toBe('list');
      expect(defaultListViewMode(kind, 0.5)).toBe('grid');
      expect(defaultListViewMode(kind, 1)).toBe('grid');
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
      expect(defaultListViewMode(kind, 1)).toBe('list');
    }
  });
});

describe('Feeds Directory & Inbox Stream default view modes', () => {
  it('resolves exact Feeds directory defaults by kindFilter', () => {
    const cases: Array<['all' | FeedType, 'list' | 'grid' | 'gallery']> = [
      ['all', 'list'],
      ['rss', 'list'],
      ['arxiv', 'list'],
      ['podcast', 'gallery'],
      ['youtube', 'grid'],
    ];
    for (const [filter, expected] of cases) {
      expect(defaultFeedsViewMode(filter)).toBe(expected);
    }
  });

  it('checks feed cover art asset-awareness (never upscaling RSS/arXiv or icons)', () => {
    expect(hasFeedCoverArt({ feed_type: 'rss', thumbnail_url: 'https://blog.example/cover.png' })).toBe(false);
    expect(hasFeedCoverArt({ feed_type: 'arxiv', thumbnail_url: 'https://arxiv.org/logo.png' })).toBe(false);
    expect(hasFeedCoverArt({ feed_type: 'podcast', thumbnail_url: 'https://cdn.example/show.jpg' })).toBe(true);
    expect(hasFeedCoverArt({ feed_type: 'podcast', thumbnail_url: 'https://cdn.example/favicon.ico' })).toBe(false);
    expect(hasFeedCoverArt({ feed_type: 'podcast', thumbnail_url: null })).toBe(false);
    expect(hasFeedCoverArt({ feed_type: 'youtube', thumbnail_url: 'https://yt.example/avatar.jpg' })).toBe(true);
    expect(hasFeedCoverArt({ feed_type: 'youtube', thumbnail_url: 'https://yt.example/icon.svg' })).toBe(false);
  });

  it('enables Inbox switcher only for single feed or video filter and sets exact defaults', () => {
    expect(canSwitchInboxView({ activeFeed: null, kindParam: '' })).toBe(false);
    expect(canSwitchInboxView({ activeFeed: null, kindParam: 'article' })).toBe(false);
    expect(canSwitchInboxView({ activeFeed: null, kindParam: 'video' })).toBe(true);
    expect(canSwitchInboxView({ activeFeed: { id: 'f1', feed_type: 'rss' }, kindParam: '' })).toBe(true);

    expect(defaultInboxViewMode({ activeFeed: null, kindParam: '' })).toBe('list');
    expect(defaultInboxViewMode({ activeFeed: null, kindParam: 'video' })).toBe('grid');
    expect(defaultInboxViewMode({ activeFeed: { feed_type: 'youtube' }, kindParam: '' })).toBe('grid');
    expect(defaultInboxViewMode({ activeFeed: { feed_type: 'rss' }, kindParam: '' })).toBe('list');
    expect(defaultInboxViewMode({ activeFeed: { feed_type: 'podcast' }, kindParam: '' })).toBe('list');
    expect(defaultInboxViewMode({ activeFeed: { feed_type: 'arxiv' }, kindParam: '' })).toBe('list');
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

    // Mixed: 17 portrait (movie+book) out of 20 = 85% -> portrait
    expect(
      resolveCollectionAspect(null, [
        ['movie', 10],
        ['book', 7],
        ['album', 3],
      ]),
    ).toBe('portrait');

    // Mixed: 16 portrait out of 20 = 80% < 85% -> square
    expect(
      resolveCollectionAspect(null, [
        ['movie', 10],
        ['book', 6],
        ['album', 4],
      ]),
    ).toBe('square');

    // Mixed: 85% landscape (video+article) -> landscape
    expect(
      resolveCollectionAspect(null, [
        ['video', 12],
        ['article', 5],
        ['podcast', 3],
      ]),
    ).toBe('landscape');

    // Empty mixed -> square
    expect(resolveCollectionAspect(null, [])).toBe('square');
  });

  it('maps inbox stream aspect ratio and portrait focal framing', () => {
    expect(aspectForInboxStream({ kindParam: 'video' })).toBe('landscape');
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
      { id: '6', tier: 'A', is_unranked: true }, // is_unranked forces into Unranked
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

describe('nextViewMode cycling and v keyboard shortcut helper', () => {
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

  function makeKeyEvent(overrides: {
    key?: string;
    shiftKey?: boolean;
    repeat?: boolean;
    metaKey?: boolean;
    ctrlKey?: boolean;
    altKey?: boolean;
    matchedSelectors?: readonly string[];
  } = {}) {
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

  it('cycles List -> Grid -> Gallery -> List cleanly', () => {
    expect(nextViewMode('list')).toBe('grid');
    expect(nextViewMode('grid')).toBe('gallery');
    expect(nextViewMode('gallery')).toBe('list');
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

    // Basic cycle: list -> grid -> gallery -> list
    const e1 = makeKeyEvent();
    bus.dispatch('keydown', e1);
    expect(e1.defaultPrevented).toBe(true);
    expect(current).toBe('grid');

    bus.dispatch('keydown', makeKeyEvent());
    expect(current).toBe('gallery');

    bus.dispatch('keydown', makeKeyEvent());
    expect(current).toBe('list');

    // Ignored cases: wrong key, CapsLock 'V', shift, repeat, modifiers, editable target, dialog, modalOpen, disabled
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
    expect(calls).toEqual(['grid', 'gallery', 'list']);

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
    expect(calls).toEqual(['grid', 'gallery', 'list']);
  });
});

describe('GalleryDensity persistence and defaults', () => {
  it('parses valid density tokens and falls back to standard on missing or invalid storage', () => {
    expect(parseGalleryDensity('compact')).toBe('compact');
    expect(parseGalleryDensity('  STANDARD  ')).toBe('standard');
    expect(parseGalleryDensity('LARGE')).toBe('large');
    expect(parseGalleryDensity('tiny')).toBeNull();
    expect(parseGalleryDensity('')).toBeNull();
    expect(parseGalleryDensity(null)).toBeNull();

    const storage = createMemoryStorage();
    expect(readGalleryDensity(storage)).toBe('standard');
    expect(readGalleryDensity(null)).toBe('standard');

    writeGalleryDensity('compact', storage);
    expect(storage.getItem(GALLERY_DENSITY_STORAGE_KEY)).toBe('compact');
    expect(readGalleryDensity(storage)).toBe('compact');

    writeGalleryDensity('large', storage);
    expect(readGalleryDensity(storage)).toBe('large');

    storage.setItem(GALLERY_DENSITY_STORAGE_KEY, 'corrupted');
    expect(readGalleryDensity(storage)).toBe('standard');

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
    expect(readGalleryDensity(broken)).toBe('standard');
    expect(() => writeGalleryDensity('compact', broken)).not.toThrow();
  });
});

describe('Want Queue & Diary view mode scope keys and defaults', () => {
  it('builds consistent Want Queue and Diary scope keys without colliding default vs all', () => {
    expect(wantQueueViewScopeKey('queue-abc')).toBe('queue:queue-abc');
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

  it('computes exact default Want Queue view modes across slugs, dominant kinds, and coverage', () => {
    // want:read always stays list even if rows contain visual items
    expect(
      defaultWantQueueViewMode(
        { slug: 'want:read', title: 'Want to Read', rule_json: null },
        [{ entry: { kind: 'album' } }],
        1,
      ),
    ).toBe('list');

    // Albums & podcasts default to gallery regardless of coverage
    expect(
      defaultWantQueueViewMode(
        { slug: 'want:listen', title: 'Want to Listen', rule_json: null },
        [{ entry: { kind: 'album' } }],
        0,
      ),
    ).toBe('gallery');
    expect(
      defaultWantQueueViewMode(
        { slug: 'want:podcast', title: 'Podcasts', rule_json: null },
        [{ entry: { kind: 'podcast' } }],
        0,
      ),
    ).toBe('gallery');

    // Videos, artists, channels default to grid
    expect(
      defaultWantQueueViewMode(
        { slug: 'want:videos', title: 'Watch Later', rule_json: null },
        [{ entry: { kind: 'video' } }],
        0,
      ),
    ).toBe('grid');
    expect(
      defaultWantQueueViewMode(
        { slug: null, title: 'Artists to Explore', rule_json: null },
        [{ entry: { kind: 'artist' } }],
        0,
      ),
    ).toBe('grid');

    // Books, movies, tv, games require >= 50% baseline coverage for grid, else list
    for (const [slug, title, kind] of [
      ['want:book', 'Want to Read (Books)', 'book'],
      ['want:watch', 'Want to Watch', 'movie'],
      ['want:tv', 'TV Shows', 'tv'],
      ['want:play', 'Games Backlog', 'game'],
    ] as const) {
      expect(
        defaultWantQueueViewMode({ slug, title, rule_json: null }, [{ entry: { kind } }], 0),
      ).toBe('list');
      expect(
        defaultWantQueueViewMode({ slug, title, rule_json: null }, [{ entry: { kind } }], 0.49),
      ).toBe('list');
      expect(
        defaultWantQueueViewMode({ slug, title, rule_json: null }, [{ entry: { kind } }], 0.5),
      ).toBe('grid');
      expect(
        defaultWantQueueViewMode({ slug, title, rule_json: null }, [{ entry: { kind } }], 1),
      ).toBe('grid');
    }

    // Mixed queue (< 80% single kind) defaults to list
    expect(
      defaultWantQueueViewMode(
        { slug: 'want:mixed', title: 'Backlog', rule_json: null },
        [
          { entry: { kind: 'book' } },
          { entry: { kind: 'movie' } },
          { entry: { kind: 'album' } },
        ],
        1,
      ),
    ).toBe('list');

    // Articles/papers default to list
    expect(
      defaultWantQueueViewMode(
        { slug: 'want:papers', title: 'Papers', rule_json: null },
        [{ entry: { kind: 'paper' } }],
        1,
      ),
    ).toBe('list');

    // Empty queues infer kind from slug/title
    expect(
      defaultWantQueueViewMode({ slug: 'want:listen', title: 'Listen', rule_json: null }, [], 0),
    ).toBe('gallery');
    expect(
      defaultWantQueueViewMode({ slug: 'want:videos', title: 'Videos', rule_json: null }, [], 0),
    ).toBe('grid');
    expect(
      defaultWantQueueViewMode({ slug: 'want:book', title: 'Books', rule_json: null }, [], 0),
    ).toBe('list');
  });
});
