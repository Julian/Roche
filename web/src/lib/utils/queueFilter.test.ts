import { describe, expect, it } from 'vitest';
import {
  WANT_TO_READ_COLLECTION_ID,
  type CatalogEntry,
  type InProgressRow,
  type Item,
  type RankedEntryRow,
} from '../api/types';
import {
  filterInProgressRows,
  filterQueueRows,
  formatQueuedRelativeTime,
  legacyQueueSlugToKind,
  parseQueueKindParam,
  resolveQueueKindFromQuery,
} from './queueFilter';

function makeRow(
  id: string,
  overrides: {
    rank?: number;
    mean?: number;
    added_at?: string | null;
    entry?: Partial<CatalogEntry>;
  } = {},
): RankedEntryRow {
  const entry: CatalogEntry = {
    id,
    kind: 'article',
    title: `Entry ${id}`,
    creators: [],
    url: null,
    published_at: null,
    release_year: null,
    summary: null,
    thumbnail_url: null,
    metadata: {},
    identifiers: [],
    merged_into_id: null,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
    ...overrides.entry,
  };
  return {
    rank: overrides.rank ?? 1,
    entry,
    score: { mean: overrides.mean ?? 0, variance: 1 },
    tier: null,
    bar_pct: 50,
    added_at: overrides.added_at ?? null,
    is_unranked: false,
  };
}

function makeItem(id: string, overrides: Partial<Item> = {}): Item {
  return {
    id,
    entry_kind: 'article',
    feed_id: 'feed-1',
    feed_url: 'https://example.org/rss.xml',
    feed_title: 'Example Journal',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    url: `https://example.org/posts/${id}`,
    title: `Item ${id}`,
    author: null,
    summary: null,
    content_html: null,
    content_type: 'article',
    published_at: '2026-04-01T00:00:00Z',
    thumbnail_url: null,
    audio_url: null,
    duration: null,
    status: 'unread',
    inbox_state: 'unread',
    is_favorite: false,
    is_finished: false,
    in_want_to_read: false,
    read_progress: 0.4,
    read_at: null,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
    created_at: '2026-04-01T00:00:00Z',
    ...overrides,
  };
}

describe('filterQueueRows', () => {
  const rows = [
    makeRow('1', {
      entry: {
        kind: 'book',
        title: 'The Elements of Typographic Style',
        creators: ['Robert Bringhurst'],
        url: 'https://www.hartleyandmarks.com/elements',
      },
    }),
    makeRow('2', {
      entry: {
        kind: 'article',
        title: 'Practical Typography',
        creators: ['Matthew Butterick'],
        url: 'https://practicaltypography.com/line-length.html',
      },
    }),
    makeRow('3', {
      entry: {
        kind: 'paper',
        title: 'Attention Is All You Need',
        creators: ['Ashish Vaswani', 'Noam Shazeer'],
        url: 'https://arxiv.org/abs/1706.03762',
      },
    }),
  ];

  it('returns all rows when query is empty and kind is all', () => {
    expect(filterQueueRows(rows, '', 'all')).toHaveLength(3);
    expect(filterQueueRows(rows, '   ', '')).toHaveLength(3);
  });

  it('filters by title, creators, display host, and full URL', () => {
    expect(filterQueueRows(rows, 'bringhurst', 'all').map((r) => r.entry.id)).toEqual(['1']);
    expect(filterQueueRows(rows, 'practicaltypography.com', 'all').map((r) => r.entry.id)).toEqual([
      '2',
    ]);
    expect(filterQueueRows(rows, '1706.03762', 'all').map((r) => r.entry.id)).toEqual(['3']);
    expect(filterQueueRows(rows, 'butterick typography', 'all').map((r) => r.entry.id)).toEqual([
      '2',
    ]);
  });

  it('filters by kind and combines with search query', () => {
    expect(filterQueueRows(rows, '', 'book').map((r) => r.entry.id)).toEqual(['1']);
    expect(filterQueueRows(rows, 'typography', 'article').map((r) => r.entry.id)).toEqual(['2']);
    expect(filterQueueRows(rows, 'typography', 'paper')).toHaveLength(0);

    const taggedRows = [
      makeRow('t1', {
        entry: {
          title: 'Review of <i>H<sub>2</sub>O</i> in <em>Nature</em>',
          creators: ['Café Press'],
        },
      }),
    ];
    const titlePlain = { t1: 'Review of H2O in Nature' };
    expect(
      filterQueueRows(taggedRows, 'h2o nature', 'all', titlePlain).map((r) => r.entry.id),
    ).toEqual(['t1']);
    expect(
      filterQueueRows(taggedRows, 'café press', 'all', titlePlain).map((r) => r.entry.id),
    ).toEqual(['t1']);
    // Accent-insensitive diacritic folding and URL scheme exclusion
    expect(
      filterQueueRows(taggedRows, 'cafe press', 'all', titlePlain).map((r) => r.entry.id),
    ).toEqual(['t1']);
    expect(filterQueueRows(rows, 'https', 'all')).toHaveLength(0);
    expect(filterQueueRows(rows, '###', 'all')).toHaveLength(0);
  });

  it('filters queue rows by entryFeedTitles alone and combined with title tokens', () => {
    const entryFeedTitles = {
      '2': 'Typography Weekly',
      '3': 'arXiv Machine Learning',
    };

    expect(
      filterQueueRows(rows, 'typography weekly', 'all', undefined, undefined, entryFeedTitles).map(
        (r) => r.entry.id,
      ),
    ).toEqual(['2']);
    expect(
      filterQueueRows(rows, 'weekly practical', 'all', undefined, undefined, entryFeedTitles).map(
        (r) => r.entry.id,
      ),
    ).toEqual(['2']);
    expect(
      filterQueueRows(rows, 'machine attention', 'all', undefined, undefined, entryFeedTitles).map(
        (r) => r.entry.id,
      ),
    ).toEqual(['3']);
    expect(
      filterQueueRows(rows, 'nonexistent feed', 'all', undefined, undefined, entryFeedTitles),
    ).toHaveLength(0);
    // Without entryFeedTitles, feed-title-only query does not match
    expect(filterQueueRows(rows, 'typography weekly', 'all')).toHaveLength(0);
  });
});

describe('filterInProgressRows', () => {
  const rows: InProgressRow[] = [
    {
      source: 'item',
      activity_at: '2026-05-10T10:00:00Z',
      item: makeItem('item-1', {
        entry_kind: 'article',
        title: 'Grid Systems in Modern CSS',
        author: 'Rachel Andrew',
        feed_title: 'Layout Weekly',
        url: 'https://www.layoutweekly.example/css-grids',
      }),
    },
    {
      source: 'item',
      activity_at: '2026-05-09T10:00:00Z',
      item: makeItem('item-2', {
        entry_kind: 'podcast_episode',
        content_type: 'audio',
        title: 'Episode 42: Print History',
        author: 'Host Jane',
        feed_title: 'Type Talk',
        url: 'https://typetalk.example/ep42',
      }),
    },
    {
      source: 'catalog',
      log_id: 'log-1',
      ts: '2026-05-08T10:00:00Z',
      notes: 'Listening on vinyl',
      activity_at: '2026-05-08T10:00:00Z',
      entry: makeRow('cat-1', {
        entry: {
          kind: 'album',
          title: 'Kind of Blue',
          creators: ['Miles Davis'],
          url: 'https://music.example/kind-of-blue',
        },
      }).entry,
    },
  ];

  const rowIds = (list: InProgressRow[]) =>
    list.map((r) => (r.source === 'item' ? r.item.id : r.entry.id));

  it('returns all rows when query is empty and kind is all', () => {
    expect(rowIds(filterInProgressRows(rows, '', 'all'))).toEqual(['item-1', 'item-2', 'cat-1']);
    expect(rowIds(filterInProgressRows(rows, '   ', ''))).toEqual(['item-1', 'item-2', 'cat-1']);
  });

  it('filters by kind including null entry_kind defaulting to article', () => {
    expect(rowIds(filterInProgressRows(rows, '', 'article'))).toEqual(['item-1']);
    expect(rowIds(filterInProgressRows(rows, '', 'podcast_episode'))).toEqual(['item-2']);
    expect(rowIds(filterInProgressRows(rows, '', 'album'))).toEqual(['cat-1']);
    expect(rowIds(filterInProgressRows(rows, '', 'book'))).toEqual([]);
  });

  it('filters both item and catalog rows by title, author/creator, feed, host, and kind', () => {
    expect(rowIds(filterInProgressRows(rows, 'rachel layout', 'all'))).toEqual(['item-1']);
    expect(rowIds(filterInProgressRows(rows, 'typetalk.example', 'all'))).toEqual(['item-2']);
    expect(rowIds(filterInProgressRows(rows, 'miles blue', 'all'))).toEqual(['cat-1']);
    expect(rowIds(filterInProgressRows(rows, 'print', 'podcast_episode'))).toEqual(['item-2']);
    expect(rowIds(filterInProgressRows(rows, 'print', 'article'))).toEqual([]);

    const taggedInProgress: InProgressRow[] = [
      {
        source: 'item',
        activity_at: '2026-05-10T10:00:00Z',
        item: makeItem('item-tagged', {
          title: '<i>H<sub>2</sub>O</i>',
          author: 'François Dupont',
          feed_title: 'Nature & Science',
        }),
      },
      {
        source: 'catalog',
        log_id: 'log-tagged',
        ts: '2026-05-09T10:00:00Z',
        notes: null,
        activity_at: '2026-05-09T10:00:00Z',
        entry: makeRow('cat-tagged', {
          entry: {
            kind: 'book',
            title: '<i>Principia</i>',
            creators: ['José Silva'],
          },
        }).entry,
      },
    ];
    const titlePlain = { 'item-tagged': 'H2O', 'cat-tagged': 'Principia' };
    expect(
      rowIds(filterInProgressRows(taggedInProgress, 'h2o françois dupont', 'all', titlePlain)),
    ).toEqual(['item-tagged']);
    expect(
      rowIds(filterInProgressRows(taggedInProgress, 'h2o francois dupont', 'all', titlePlain)),
    ).toEqual(['item-tagged']);
    expect(
      rowIds(filterInProgressRows(taggedInProgress, 'principia josé silva', 'all', titlePlain)),
    ).toEqual(['cat-tagged']);
    expect(
      rowIds(filterInProgressRows(taggedInProgress, 'principia jose silva', 'all', titlePlain)),
    ).toEqual(['cat-tagged']);
    // Matches InProgressRow::Catalog notes and excludes bare URL scheme tokens
    expect(rowIds(filterInProgressRows(rows, 'vinyl', 'all'))).toEqual(['cat-1']);
    expect(rowIds(filterInProgressRows(rows, 'miles vinyl', 'all'))).toEqual(['cat-1']);
    expect(rowIds(filterInProgressRows(rows, 'https', 'all'))).toEqual([]);
    expect(rowIds(filterInProgressRows(rows, '###', 'all'))).toEqual([]);
  });

  it('matches DeArrow display titles via resolveDisplayTitle while keeping original title searchable', () => {
    const ytRows = [
      makeRow('yt-1', {
        entry: {
          kind: 'video',
          title: 'SHOCKING CLICKBAIT!!!',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        },
      }),
    ];
    const resolveTitle = (_url: string | null | undefined, orig: string) =>
      orig === 'SHOCKING CLICKBAIT!!!' ? 'Rust Memory Model Benchmarks' : orig;

    expect(
      filterQueueRows(ytRows, 'benchmarks', 'all', undefined, resolveTitle).map((r) => r.entry.id),
    ).toEqual(['yt-1']);
    expect(
      filterQueueRows(ytRows, 'clickbait', 'all', undefined, resolveTitle).map((r) => r.entry.id),
    ).toEqual(['yt-1']);

    const ytInProgress: InProgressRow[] = [
      {
        source: 'item',
        activity_at: '2026-05-10T10:00:00Z',
        item: makeItem('yt-item', {
          entry_kind: 'video',
          content_type: 'video',
          title: 'SHOCKING CLICKBAIT!!!',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        }),
      },
    ];
    expect(
      rowIds(filterInProgressRows(ytInProgress, 'benchmarks', 'all', undefined, resolveTitle)),
    ).toEqual(['yt-item']);
  });

  it('filters in-progress catalog and item rows using entryFeedTitles', () => {
    const entryFeedTitles = {
      'cat-1': 'Jazz Classics Podcast',
      'item-1': 'CSS Layout Dispatch',
    };
    expect(
      rowIds(
        filterInProgressRows(rows, 'jazz podcast', 'all', undefined, undefined, entryFeedTitles),
      ),
    ).toEqual(['cat-1']);
    expect(
      rowIds(filterInProgressRows(rows, 'jazz blue', 'all', undefined, undefined, entryFeedTitles)),
    ).toEqual(['cat-1']);
    expect(
      rowIds(
        filterInProgressRows(rows, 'dispatch grids', 'all', undefined, undefined, entryFeedTitles),
      ),
    ).toEqual(['item-1']);
    expect(
      rowIds(
        filterInProgressRows(rows, 'unknown show', 'all', undefined, undefined, entryFeedTitles),
      ),
    ).toEqual([]);
  });
});

describe('formatQueuedRelativeTime', () => {
  const now = Date.parse('2026-06-15T12:00:00Z');

  it('returns null for nullish or invalid timestamps', () => {
    expect(formatQueuedRelativeTime(null, now)).toBeNull();
    expect(formatQueuedRelativeTime(undefined, now)).toBeNull();
    expect(formatQueuedRelativeTime('not-a-date', now)).toBeNull();
  });

  it('formats recent and older queued timestamps cleanly', () => {
    expect(formatQueuedRelativeTime('2026-06-15T11:59:45Z', now)).toBe('Queued just now');
    expect(formatQueuedRelativeTime('2026-06-15T11:40:00Z', now)).toBe('Queued 20m ago');
    expect(formatQueuedRelativeTime('2026-06-15T10:00:00Z', now)).toBe('Queued 2h ago');
    expect(formatQueuedRelativeTime('2026-06-12T12:00:00Z', now)).toBe('Queued 3d ago');
    expect(formatQueuedRelativeTime('2025-12-03T12:00:00Z', now)).toBe('Queued Dec 3, 2025');
  });
});

describe('Queue URL kind normalization & legacy ?queue= mapping', () => {
  it('normalizes case-insensitive ?kind= params and falls back to all for unknown tokens', () => {
    expect(parseQueueKindParam('MOVIE')).toBe('movie');
    expect(parseQueueKindParam('  Podcast_Episode ')).toBe('podcast_episode');
    expect(parseQueueKindParam('bogus')).toBe('all');
    expect(parseQueueKindParam(null)).toBe('all');
  });

  it('maps legacy ?queue= slugs to EntryKind while keeping canonical Queue tokens as all', () => {
    expect(legacyQueueSlugToKind('want:videos')).toBe('video');
    expect(legacyQueueSlugToKind('want:watch')).toBe('movie');
    expect(legacyQueueSlugToKind('want:movies')).toBe('movie');
    expect(legacyQueueSlugToKind('want:book')).toBe('book');
    expect(legacyQueueSlugToKind('want:read_books')).toBe('book');
    expect(legacyQueueSlugToKind('want:listen')).toBe('album');
    expect(legacyQueueSlugToKind('want:play')).toBe('game');
    expect(legacyQueueSlugToKind('want:read')).toBeNull();
    expect(legacyQueueSlugToKind('queue')).toBeNull();
    expect(legacyQueueSlugToKind(WANT_TO_READ_COLLECTION_ID)).toBeNull();
  });

  it('resolves kind from URLSearchParams and flags canonical URL cleanup when needed', () => {
    expect(resolveQueueKindFromQuery(new URLSearchParams(''))).toEqual({
      kind: 'all',
      needsCanonicalSync: false,
    });
    expect(resolveQueueKindFromQuery(new URLSearchParams('kind=movie'))).toEqual({
      kind: 'movie',
      needsCanonicalSync: false,
    });
    expect(resolveQueueKindFromQuery(new URLSearchParams('kind=MOVIE'))).toEqual({
      kind: 'movie',
      needsCanonicalSync: true,
    });
    expect(resolveQueueKindFromQuery(new URLSearchParams('queue=want:videos'))).toEqual({
      kind: 'video',
      needsCanonicalSync: true,
    });
    expect(resolveQueueKindFromQuery(new URLSearchParams('queue=want:read'))).toEqual({
      kind: 'all',
      needsCanonicalSync: true,
    });
    // Explicit ?kind= takes precedence over legacy ?queue=
    expect(resolveQueueKindFromQuery(new URLSearchParams('kind=book&queue=want:videos'))).toEqual({
      kind: 'book',
      needsCanonicalSync: true,
    });
  });
});
