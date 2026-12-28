import { describe, expect, it } from 'vitest';
import type {
  CatalogEntry,
  InProgressRow,
  Item,
  QueuesPayload,
  RankedCollectionView,
  RankedEntryRow,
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
  queues: Array<{ id: string; rows: RankedEntryRow[]; memberCount?: number }>,
): QueuesPayload {
  const wantIds = new Set<string>();
  let total = 0;
  const builtQueues: RankedCollectionView[] = queues.map((q) => {
    const mc = q.memberCount ?? q.rows.length;
    total += mc;
    for (const r of q.rows) wantIds.add(r.entry.id);
    return {
      collection: {
        id: q.id,
        slug: `want:${q.id}`,
        title: q.id,
        summary: null,
        kind: 'collection',
        role: 'want',
        rule_json: null,
        color: null,
        member_count: mc,
        comparison_count: 0,
        has_generator: false,
        created_at: '2026-01-01T00:00:00Z',
        updated_at: '2026-01-01T00:00:00Z',
      },
      is_priority_scope: true,
      comparison_count: 0,
      rows: q.rows,
    };
  });
  for (const row of inProgress) {
    const id = row.source === 'item' ? row.item.id : row.entry.id;
    if (!wantIds.has(id)) total += 1;
  }
  return {
    in_progress: inProgress,
    queues: builtQueues,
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
  it('prunes a multi-queue entry from only the specified queue without touching other queues or in_progress', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [
        { id: 'q1', rows: [makeWantRow('e1'), makeWantRow('e2')] },
        { id: 'q2', rows: [makeWantRow('e1')] },
      ],
    );
    expect(payload.total_items).toBe(3);

    const afterQ1 = pruneQueuePayload(payload, 'e1', { queueId: 'q1' });
    expect(afterQ1.in_progress).toHaveLength(1);
    expect(afterQ1.queues).toHaveLength(2);
    expect(afterQ1.queues[0]?.rows.map((r) => r.entry.id)).toEqual(['e2']);
    expect(afterQ1.queues[0]?.collection.member_count).toBe(1);
    expect(afterQ1.queues[1]?.rows.map((r) => r.entry.id)).toEqual(['e1']);
    expect(afterQ1.total_items).toBe(2);

    // Removing e1 from its LAST Want queue keeps it in in_progress, so total_items stays 2 (q1:e2 + ip:e1)
    const afterQ2 = pruneQueuePayload(afterQ1, 'e1', { queueId: 'q2' });
    expect(afterQ2.in_progress).toHaveLength(1);
    expect(afterQ2.queues).toHaveLength(1);
    expect(afterQ2.total_items).toBe(2);
  });

  it('prunes in_progress_only without removing the entry from Want queues or drifting total_items', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1'), makeInProgressItem('e3')],
      [{ id: 'q1', rows: [makeWantRow('e1'), makeWantRow('e2')] }],
    );
    expect(payload.total_items).toBe(3);

    // Skipping e1 (which is also in q1) removes only from in_progress; total_items stays 3
    const afterSkipE1 = pruneQueuePayload(payload, 'e1', 'in_progress_only');
    expect(afterSkipE1.in_progress.map((r) => (r.source === 'item' ? r.item.id : r.entry.id))).toEqual(['e3']);
    expect(afterSkipE1.queues[0]?.rows.map((r) => r.entry.id)).toEqual(['e1', 'e2']);
    expect(afterSkipE1.total_items).toBe(3);

    // Dismissing e3 (in_progress only) decrements total_items to 2
    const afterDismissE3 = pruneQueuePayload(afterSkipE1, 'e3', 'in_progress_only');
    expect(afterDismissE3.in_progress).toHaveLength(0);
    expect(afterDismissE3.total_items).toBe(2);
  });

  it('prunes scope=all across in_progress and multiple Want queues with exact total_items delta', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [
        { id: 'q1', rows: [makeWantRow('e1'), makeWantRow('e2')] },
        { id: 'q2', rows: [makeWantRow('e1')] },
      ],
    );
    expect(payload.total_items).toBe(3);

    const after = pruneQueuePayload(payload, 'e1', 'all');
    expect(after.in_progress).toHaveLength(0);
    expect(after.queues).toHaveLength(1);
    expect(after.queues[0]?.rows.map((r) => r.entry.id)).toEqual(['e2']);
    expect(after.total_items).toBe(1);
  });

  it('deduplicates Want-queue rows when an In Progress entry enters Rank state', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [
        { id: 'q1', rows: [makeWantRow('e1'), makeWantRow('e2')] },
        { id: 'q2', rows: [makeWantRow('e1')] },
      ],
    );
    expect(payload.total_items).toBe(3);

    const after = deduplicateFinishedInProgressRow(payload, 'e1');
    expect(after.in_progress).toHaveLength(1);
    expect(after.queues).toHaveLength(1);
    expect(after.queues[0]?.rows.map((r) => r.entry.id)).toEqual(['e2']);
    // q1(e2: 1) + ip_only(e1: 1) = 2
    expect(after.total_items).toBe(2);
  });

  it('deduplicates in_progress and other Want queues when a Want row enters Rank state', () => {
    const payload = makePayload(
      [makeInProgressCatalog('e1')],
      [
        { id: 'q1', rows: [makeWantRow('e1'), makeWantRow('e2')] },
        { id: 'q2', rows: [makeWantRow('e1')] },
      ],
    );
    expect(payload.total_items).toBe(3);

    const after = deduplicateFinishedWantRow(payload, 'e1', 'q1');
    expect(after.in_progress).toHaveLength(0);
    expect(after.queues).toHaveLength(1);
    expect(after.queues[0]?.rows.map((r) => r.entry.id)).toEqual(['e1', 'e2']);
    expect(after.total_items).toBe(2);
  });
});
