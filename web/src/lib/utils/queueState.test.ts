import { describe, expect, it } from 'vitest';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  type CatalogEntry,
  type InProgressRow,
  type Item,
  type QueuesPayload,
  type RankedCollectionView,
  type RankedEntryRow,
} from '../api/types';
import {
  deduplicateFinishedInProgressRow,
  deduplicateFinishedWantRow,
  pruneQueuePayload,
} from './queueState';

function makeEntry(id: string, title = `Entry ${id}`): CatalogEntry {
  return {
    id,
    kind: 'book',
    title,
    creators: ['Author'],
    url: null,
    release_year: 2024,
    published_at: null,
    summary: null,
    thumbnail_url: null,
    metadata: {},
    merged_into_id: null,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
    identifiers: [],
  };
}

function makeWantRow(id: string): RankedEntryRow {
  return {
    rank: 1,
    entry: makeEntry(id),
    score: { mean: 0, variance: 1 },
    tier: null,
    bar_pct: 0,
    added_at: '2026-01-01T00:00:00Z',
    is_unranked: false,
  };
}

function makeInProgressCatalog(id: string): InProgressRow {
  return {
    source: 'catalog',
    log_id: `log-${id}`,
    entry: makeEntry(id),
    ts: '2026-01-02T00:00:00Z',
    notes: null,
    activity_at: '2026-01-02T00:00:00Z',
  };
}

function makeInProgressItem(id: string): InProgressRow {
  const item: Item = {
    id,
    feed_id: 'feed-1',
    feed_title: 'Feed',
    feed_url: 'https://example.org/rss',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    url: `https://example.org/${id}`,
    title: `Item ${id}`,
    author: 'Writer',
    summary: null,
    content_html: null,
    content_type: 'article',
    entry_kind: 'article',
    status: 'unread',
    inbox_state: 'unread',
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0.4,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    audio_url: null,
    thumbnail_url: null,
    published_at: '2026-01-01T00:00:00Z',
    created_at: '2026-01-01T00:00:00Z',
    tag_names: [],
    in_want_to_read: false,
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
  };
  return { source: 'item', item, activity_at: '2026-01-02T00:00:00Z' };
}

function makePayload(
  inProgress: InProgressRow[],
  queueRows: RankedEntryRow[],
  memberCount = queueRows.length,
): QueuesPayload {
  const wantIds = new Set(queueRows.map((r) => r.entry.id));
  let total = memberCount;
  for (const row of inProgress) {
    const id = row.source === 'item' ? row.item.id : row.entry.id;
    if (!wantIds.has(id)) total += 1;
  }
  const queue: RankedCollectionView = {
    collection: {
      id: WANT_TO_READ_COLLECTION_ID,
      slug: WANT_TO_READ_SLUG,
      title: 'Queue',
      summary: null,
      kind: 'collection',
      role: 'want',
      rule_json: null,
      color: null,
      member_count: memberCount,
      comparison_count: 0,
      has_generator: false,
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
    },
    is_priority_scope: true,
    comparison_count: 0,
    rows: queueRows,
  };
  return {
    in_progress: inProgress,
    queue,
    total_items: total,
    artist_links: {},
    reader_item_ids: [],
    subscribed_feed_ids: [],
    title_html: {},
    title_plain: {},
    favicon_candidates: {},
    entry_durations: {},
    entry_feed_titles: {},
  };
}

describe('queueState helpers', () => {
  it('prunes queue_only without touching in_progress and preserves exact total_items', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [makeWantRow('e1'), makeWantRow('e2')],
    );
    expect(payload.total_items).toBe(2);

    // Removing e1 from Queue keeps it in in_progress, so total_items stays 2 (queue:e2 + ip:e1)
    const afterRemoveE1 = pruneQueuePayload(payload, 'e1', 'queue_only');
    expect(afterRemoveE1.in_progress).toHaveLength(1);
    expect(afterRemoveE1.queue.rows.map((r) => r.entry.id)).toEqual(['e2']);
    expect(afterRemoveE1.queue.collection.member_count).toBe(1);
    expect(afterRemoveE1.total_items).toBe(2);

    // Removing e2 (queue-only) decrements total_items to 1 (ip:e1)
    const afterRemoveE2 = pruneQueuePayload(afterRemoveE1, 'e2', 'queue_only');
    expect(afterRemoveE2.in_progress).toHaveLength(1);
    expect(afterRemoveE2.queue.rows).toHaveLength(0);
    expect(afterRemoveE2.queue.collection.member_count).toBe(0);
    expect(afterRemoveE2.total_items).toBe(1);
  });

  it('prunes in_progress_only without removing the entry from Queue or drifting total_items', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1'), makeInProgressItem('e3')],
      [makeWantRow('e1'), makeWantRow('e2')],
    );
    expect(payload.total_items).toBe(3);

    // Skipping e1 (which is also in Queue) removes only from in_progress; total_items stays 3
    const afterSkipE1 = pruneQueuePayload(payload, 'e1', 'in_progress_only');
    expect(
      afterSkipE1.in_progress.map((r) => (r.source === 'item' ? r.item.id : r.entry.id)),
    ).toEqual(['e3']);
    expect(afterSkipE1.queue.rows.map((r) => r.entry.id)).toEqual(['e1', 'e2']);
    expect(afterSkipE1.total_items).toBe(3);

    // Dismissing e3 (in_progress only) decrements total_items to 2
    const afterDismissE3 = pruneQueuePayload(afterSkipE1, 'e3', 'in_progress_only');
    expect(afterDismissE3.in_progress).toHaveLength(0);
    expect(afterDismissE3.total_items).toBe(2);
  });

  it('prunes scope=all across in_progress and Queue with exact total_items delta', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [makeWantRow('e1'), makeWantRow('e2')],
    );
    expect(payload.total_items).toBe(2);

    const after = pruneQueuePayload(payload, 'e1', 'all');
    expect(after.in_progress).toHaveLength(0);
    expect(after.queue.rows.map((r) => r.entry.id)).toEqual(['e2']);
    expect(after.queue.collection.member_count).toBe(1);
    expect(after.total_items).toBe(1);
  });

  it('deduplicates Queue rows when an In Progress entry enters Rank state', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [makeWantRow('e1'), makeWantRow('e2')],
    );
    expect(payload.total_items).toBe(2);

    const after = deduplicateFinishedInProgressRow(payload, 'e1');
    expect(after.in_progress).toHaveLength(1);
    expect(after.queue.rows.map((r) => r.entry.id)).toEqual(['e2']);
    expect(after.queue.collection.member_count).toBe(1);
    // queue(e2: 1) + ip_only(e1: 1) = 2
    expect(after.total_items).toBe(2);
  });

  it('deduplicates in_progress when a Queue row enters Rank state', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [makeWantRow('e1'), makeWantRow('e2')],
    );
    expect(payload.total_items).toBe(2);

    const after = deduplicateFinishedWantRow(payload, 'e1');
    expect(after.in_progress).toHaveLength(0);
    expect(after.queue.rows.map((r) => r.entry.id)).toEqual(['e1', 'e2']);
    expect(after.total_items).toBe(2);
  });
});
