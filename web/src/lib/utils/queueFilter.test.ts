import { describe, expect, it } from 'vitest';
import type { CatalogEntry, InProgressRow, Item, RankedEntryRow } from '../api/types';
import {
  filterInProgressRows,
  filterQueueRows,
  formatQueuedRelativeTime,
  sortQueueRows,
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
    feed_site_url: null,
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
    created_at: '2026-04-01T00:00:00Z',
    ...overrides,
  };
}

describe('sortQueueRows', () => {
  const rows = [
    makeRow('a', {
      rank: 2,
      added_at: '2026-05-01T10:00:00Z',
      entry: {
        title: 'Zebra Systems',
        published_at: '2025-11-10T00:00:00Z',
        created_at: '2026-04-01T00:00:00Z',
      },
    }),
    makeRow('b', {
      rank: 1,
      added_at: null,
      entry: {
        title: 'alpha architecture',
        release_year: 2024,
        created_at: '2026-05-03T12:00:00Z',
      },
    }),
    makeRow('c', {
      rank: 3,
      added_at: '2026-05-02T09:00:00Z',
      entry: {
        title: 'Middle Ground',
        published_at: null,
        release_year: null,
        created_at: '2026-03-01T00:00:00Z',
      },
    }),
  ];

  it('sorts added_desc with non-null added_at strictly ahead of null, then created_at and id desc', () => {
    const tied = [
      ...rows,
      makeRow('d', {
        rank: 4,
        added_at: '2026-05-02T09:00:00Z',
        entry: { title: 'Tied Newer ID', created_at: '2026-01-01T00:00:00Z' },
      }),
      makeRow('e', {
        rank: 5,
        added_at: null,
        entry: { title: 'Null Added Older Created', created_at: '2026-05-02T12:00:00Z' },
      }),
      makeRow('f', {
        rank: 6,
        added_at: null,
        entry: { title: 'Null Added Tied Created', created_at: '2026-05-03T12:00:00Z' },
      }),
    ];
    const sorted = sortQueueRows(tied, 'added_desc');
    // Non-null added_at first: c & d tie on 2026-05-02 -> c (created 2026-03) ahead of d (created 2026-01), then a (2026-05-01).
    // Null added_at strictly after: f & b tie on created 2026-05-03 (f > b by id), then e (created 2026-05-02).
    expect(sorted.map((r) => r.entry.id)).toEqual(['c', 'd', 'a', 'f', 'b', 'e']);
    // Does not mutate original array
    expect(tied.map((r) => r.entry.id)).toEqual(['a', 'b', 'c', 'd', 'e', 'f']);
  });

  it('sorts by priority score mean descending with ASCII title + id tie-break, ignoring stale display rank', () => {
    // Deliberately assign inverted display ranks (as happens after loading with added_desc)
    const priorityRows = [
      makeRow('low', { rank: 1, mean: -0.5, entry: { title: 'Aardvark' } }),
      makeRow('tie_b', { rank: 2, mean: 0.0, entry: { title: 'Beta' } }),
      makeRow('tie_a', { rank: 3, mean: 1e-6, entry: { title: 'alpha' } }),
      makeRow('high', { rank: 4, mean: 1.25, entry: { title: 'Zebra' } }),
    ];
    const sorted = sortQueueRows(priorityRows, 'priority');
    expect(sorted.map((r) => r.entry.id)).toEqual(['high', 'tie_a', 'tie_b', 'low']);
  });

  it('sorts by published_desc matching server release_year, published_at, added_at, and id parity', () => {
    const pubRows = [
      // Undated, null added_at
      makeRow('u1', {
        added_at: null,
        entry: { published_at: null, release_year: null },
      }),
      // Undated, with added_at (beats u1)
      makeRow('u2', {
        added_at: '2026-05-01T00:00:00Z',
        entry: { published_at: null, release_year: null },
      }),
      // Year 2025 from release_year only (no published_at)
      makeRow('y25_only_a', {
        added_at: '2026-04-01T00:00:00Z',
        entry: { release_year: 2025, published_at: null },
      }),
      // Year 2025 from release_year only, newer added_at
      makeRow('y25_only_b', {
        added_at: '2026-05-01T00:00:00Z',
        entry: { release_year: 2025, published_at: null },
      }),
      // Year 2025 derived from published_at (Jan 2025 beats null published_at in same year)
      makeRow('y25_jan', {
        added_at: '2026-01-01T00:00:00Z',
        entry: { release_year: null, published_at: '2025-01-15T00:00:00Z' },
      }),
      // Year 2025 derived from published_at (Nov 2025 beats Jan 2025)
      makeRow('y25_nov', {
        added_at: '2026-01-01T00:00:00Z',
        entry: { release_year: null, published_at: '2025-11-10T00:00:00Z' },
      }),
      // Explicit release_year 2026 takes precedence over published_at year (matching Rust .or_else)
      makeRow('y26_override', {
        added_at: '2026-01-01T00:00:00Z',
        entry: { release_year: 2026, published_at: '2024-06-01T00:00:00Z' },
      }),
    ];
    const sorted = sortQueueRows(pubRows, 'published_desc');
    expect(sorted.map((r) => r.entry.id)).toEqual([
      'y26_override',
      'y25_nov',
      'y25_jan',
      'y25_only_b',
      'y25_only_a',
      'u2',
      'u1',
    ]);
  });

  it('sorts by title A-Z with Rust ASCII-lowercase + id tie-break parity (ignoring stale rank)', () => {
    const sorted = sortQueueRows(rows, 'title_asc');
    expect(sorted.map((r) => r.entry.id)).toEqual(['b', 'c', 'a']);

    // Lexicographical ASCII-lowercase order (not locale numeric) + id asc tie-break (not stale rank)
    const parity = [
      makeRow('id-2', { rank: 1, entry: { title: 'Chapter 2' } }),
      makeRow('id-10', { rank: 2, entry: { title: 'Chapter 10' } }),
      makeRow('dup-b', { rank: 1, entry: { title: 'Same Title' } }),
      makeRow('dup-a', { rank: 9, entry: { title: 'same title' } }),
      makeRow('accent', { rank: 3, entry: { title: 'Éclair' } }),
      makeRow('ascii-z', { rank: 4, entry: { title: 'zebra' } }),
    ];
    expect(sortQueueRows(parity, 'title_asc').map((r) => r.entry.id)).toEqual([
      'id-10',
      'id-2',
      'dup-a',
      'dup-b',
      'ascii-z',
      'accent',
    ]);

    const articles = [
      makeRow('the-blood', { entry: { title: 'There Will Be Blood' } }),
      makeRow('the-beatles', { entry: { title: 'The Beatles' } }),
      makeRow('beatles', { entry: { title: 'Beatles' } }),
      makeRow('clockwork', { entry: { title: 'A Clockwork Orange' } }),
      makeRow('american', { entry: { title: 'An American Tail' } }),
      makeRow('the-bare', { entry: { title: 'The' } }),
      makeRow('strokes', { entry: { title: '  The   Strokes ' } }),
    ];
    expect(sortQueueRows(articles, 'title_asc').map((r) => r.entry.id)).toEqual([
      'american',
      'beatles',
      'the-beatles',
      'clockwork',
      'strokes',
      'the-bare',
      'the-blood',
    ]);
    expect(sortQueueRows(articles, 'priority').map((r) => r.entry.id)).toEqual([
      'american',
      'beatles',
      'the-beatles',
      'clockwork',
      'strokes',
      'the-bare',
      'the-blood',
    ]);

    // ASCII-only parity with SQLite LOWER()/TRIM() & Rust cmp_title_id_ascii:
    // non-ASCII 'É' stays uppercase (U+00C9 < U+00E9) and leading '\t' is not trimmed.
    const asciiParity = [
      makeRow('a', { entry: { title: 'The éclair' } }),
      makeRow('z', { entry: { title: 'The Éclair' } }),
      makeRow('tab', { entry: { title: '\tThe Beatles' } }),
      makeRow('plain', { entry: { title: 'The Beatles' } }),
    ];
    expect(sortQueueRows(asciiParity, 'title_asc').map((r) => r.entry.id)).toEqual([
      'tab',
      'plain',
      'z',
      'a',
    ]);
  });
});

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
    expect(filterQueueRows(rows, 'practicaltypography.com', 'all').map((r) => r.entry.id)).toEqual(['2']);
    expect(filterQueueRows(rows, '1706.03762', 'all').map((r) => r.entry.id)).toEqual(['3']);
    expect(filterQueueRows(rows, 'butterick typography', 'all').map((r) => r.entry.id)).toEqual(['2']);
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
    expect(filterQueueRows(taggedRows, 'h2o nature', 'all', titlePlain).map((r) => r.entry.id)).toEqual([
      't1',
    ]);
    expect(filterQueueRows(taggedRows, 'café press', 'all', titlePlain).map((r) => r.entry.id)).toEqual([
      't1',
    ]);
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
      rowIds(filterInProgressRows(taggedInProgress, 'principia josé silva', 'all', titlePlain)),
    ).toEqual(['cat-tagged']);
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
