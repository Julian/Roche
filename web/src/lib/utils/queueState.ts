import type { InProgressRow, QueuesPayload } from '../api/types';

export interface FinishedRowTarget {
  rankSlug: string;
  focusId: string;
}

export type QueuePruneScope = 'all' | 'in_progress_only' | { queueId: string };

export function inProgressRowEntryId(row: InProgressRow): string {
  return row.source === 'item' ? row.item.id : row.entry.id;
}

function countWantOccurrences(data: QueuesPayload, entryId: string): number {
  let count = 0;
  for (const q of data.queues) {
    if (q.rows.some((r) => r.entry.id === entryId)) {
      count += 1;
    }
  }
  return count;
}

function hasInProgressEntry(data: QueuesPayload, entryId: string): boolean {
  return data.in_progress.some((r) => inProgressRowEntryId(r) === entryId);
}

/**
 * Removes an entry from a `QueuesPayload` with exact scope semantics matching
 * the server's `total_items` formula (`sum(want_queue.rows) + in_progress_only_count`).
 */
export function pruneQueuePayload(
  data: QueuesPayload,
  entryId: string,
  scope: QueuePruneScope,
): QueuesPayload {
  const inProgressBefore = hasInProgressEntry(data, entryId);
  const wantOccurrencesBefore = countWantOccurrences(data, entryId);
  const inAnyWantBefore = wantOccurrencesBefore > 0;

  if (scope === 'all') {
    const nextInProgress = data.in_progress.filter((r) => inProgressRowEntryId(r) !== entryId);
    const nextQueues = data.queues
      .map((q) => {
        const filtered = q.rows.filter((r) => r.entry.id !== entryId);
        if (filtered.length === q.rows.length) return q;
        const removed = q.rows.length - filtered.length;
        return {
          ...q,
          collection: {
            ...q.collection,
            member_count: Math.max(0, q.collection.member_count - removed),
          },
          rows: filtered,
        };
      })
      .filter((q) => q.rows.length > 0);
    const delta = wantOccurrencesBefore + (inProgressBefore && !inAnyWantBefore ? 1 : 0);
    return {
      ...data,
      in_progress: nextInProgress,
      queues: nextQueues,
      total_items: Math.max(0, data.total_items - delta),
    };
  }

  if (scope === 'in_progress_only') {
    if (!inProgressBefore) return data;
    const nextInProgress = data.in_progress.filter((r) => inProgressRowEntryId(r) !== entryId);
    const delta = inAnyWantBefore ? 0 : 1;
    return {
      ...data,
      in_progress: nextInProgress,
      total_items: Math.max(0, data.total_items - delta),
    };
  }

  // Remove from a single Want queue only (`DELETE /api/v1/catalog/want/{queue}/{entryId}`)
  let removedFromTarget = 0;
  const nextQueues = data.queues
    .map((q) => {
      if (q.collection.id !== scope.queueId) return q;
      const filtered = q.rows.filter((r) => r.entry.id !== entryId);
      removedFromTarget = q.rows.length - filtered.length;
      if (removedFromTarget === 0) return q;
      return {
        ...q,
        collection: {
          ...q.collection,
          member_count: Math.max(0, q.collection.member_count - removedFromTarget),
        },
        rows: filtered,
      };
    })
    .filter((q) => q.rows.length > 0);

  if (removedFromTarget === 0) return data;
  const inAnyWantAfter = nextQueues.some((q) => q.rows.some((r) => r.entry.id === entryId));
  // If the entry is still in `in_progress` and just left its last Want queue,
  // `in_progress_only_count` increases by 1, offsetting the 1 removed from the Want queue.
  const delta = inProgressBefore && !inAnyWantAfter ? 0 : removedFromTarget;
  return {
    ...data,
    queues: nextQueues,
    total_items: Math.max(0, data.total_items - delta),
  };
}

/**
 * When a Want-queue row finishes and stays in place with a `Rank` button,
 * removes duplicate copies of `entryId` from `in_progress` and any other Want queues.
 */
export function deduplicateFinishedWantRow(
  data: QueuesPayload,
  entryId: string,
  keepQueueId: string,
): QueuesPayload {
  const nextInProgress = data.in_progress.filter((r) => inProgressRowEntryId(r) !== entryId);
  let removedOtherWant = 0;
  const nextQueues = data.queues
    .map((q) => {
      if (q.collection.id === keepQueueId) return q;
      const filtered = q.rows.filter((r) => r.entry.id !== entryId);
      const removed = q.rows.length - filtered.length;
      if (removed === 0) return q;
      removedOtherWant += removed;
      return {
        ...q,
        collection: {
          ...q.collection,
          member_count: Math.max(0, q.collection.member_count - removed),
        },
        rows: filtered,
      };
    })
    .filter((q) => q.rows.length > 0);

  if (nextInProgress.length === data.in_progress.length && removedOtherWant === 0) {
    return data;
  }
  return {
    ...data,
    in_progress: nextInProgress,
    queues: nextQueues,
    total_items: Math.max(0, data.total_items - removedOtherWant),
  };
}

/**
 * When an `In Progress` row finishes and stays in place with a `Rank` button,
 * removes any duplicate copies of `entryId` from Want queues (since finishing
 * removes the entry from all Want queues on the server).
 */
export function deduplicateFinishedInProgressRow(
  data: QueuesPayload,
  entryId: string,
): QueuesPayload {
  const wantOccurrencesBefore = countWantOccurrences(data, entryId);
  if (wantOccurrencesBefore === 0) return data;

  const nextQueues = data.queues
    .map((q) => {
      const filtered = q.rows.filter((r) => r.entry.id !== entryId);
      const removed = q.rows.length - filtered.length;
      if (removed === 0) return q;
      return {
        ...q,
        collection: {
          ...q.collection,
          member_count: Math.max(0, q.collection.member_count - removed),
        },
        rows: filtered,
      };
    })
    .filter((q) => q.rows.length > 0);

  // Entry remains visible in `in_progress` (now counted in `in_progress_only_count`: +1),
  // while `wantOccurrencesBefore` Want rows were removed (-wantOccurrencesBefore).
  const delta = Math.max(0, wantOccurrencesBefore - 1);
  return {
    ...data,
    queues: nextQueues,
    total_items: Math.max(0, data.total_items - delta),
  };
}
