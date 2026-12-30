import type { InProgressRow, QueuesPayload } from '../api/types';

export interface FinishedRowTarget {
  rankSlug: string;
  focusId: string;
}

export type QueuePruneScope = 'all' | 'in_progress_only' | 'queue_only';

function inProgressRowEntryId(row: InProgressRow): string {
  return row.source === 'item' ? row.item.id : row.entry.id;
}

function countQueueOccurrences(data: QueuesPayload, entryId: string): number {
  let count = 0;
  for (const row of data.queue.rows) {
    if (row.entry.id === entryId) {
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
 * the server's `total_items` formula (`queue.rows.length + in_progress_only_count`).
 */
export function pruneQueuePayload(
  data: QueuesPayload,
  entryId: string,
  scope: QueuePruneScope,
): QueuesPayload {
  const inProgressBefore = hasInProgressEntry(data, entryId);
  const queueOccurrencesBefore = countQueueOccurrences(data, entryId);
  const inQueueBefore = queueOccurrencesBefore > 0;

  if (scope === 'all') {
    const nextInProgress = data.in_progress.filter((r) => inProgressRowEntryId(r) !== entryId);
    const filteredRows = data.queue.rows.filter((r) => r.entry.id !== entryId);
    const removedFromQueue = data.queue.rows.length - filteredRows.length;
    const nextQueue =
      removedFromQueue > 0
        ? {
            ...data.queue,
            collection: {
              ...data.queue.collection,
              member_count: Math.max(0, data.queue.collection.member_count - removedFromQueue),
            },
            rows: filteredRows,
          }
        : data.queue;
    const delta = queueOccurrencesBefore + (inProgressBefore && !inQueueBefore ? 1 : 0);
    return {
      ...data,
      in_progress: nextInProgress,
      queue: nextQueue,
      total_items: Math.max(0, data.total_items - delta),
    };
  }

  if (scope === 'in_progress_only') {
    if (!inProgressBefore) return data;
    const nextInProgress = data.in_progress.filter((r) => inProgressRowEntryId(r) !== entryId);
    const delta = inQueueBefore ? 0 : 1;
    return {
      ...data,
      in_progress: nextInProgress,
      total_items: Math.max(0, data.total_items - delta),
    };
  }

  // Remove from Queue only (`DELETE /api/v1/catalog/want/{queue}/{entryId}`)
  const filteredRows = data.queue.rows.filter((r) => r.entry.id !== entryId);
  const removedFromQueue = data.queue.rows.length - filteredRows.length;
  if (removedFromQueue === 0) return data;
  const nextQueue = {
    ...data.queue,
    collection: {
      ...data.queue.collection,
      member_count: Math.max(0, data.queue.collection.member_count - removedFromQueue),
    },
    rows: filteredRows,
  };
  // If the entry is still in `in_progress`, `in_progress_only_count` rises by 1,
  // offsetting 1 row removed from Queue.
  const delta = inProgressBefore ? Math.max(0, removedFromQueue - 1) : removedFromQueue;
  return {
    ...data,
    queue: nextQueue,
    total_items: Math.max(0, data.total_items - delta),
  };
}

/**
 * When a Queue row finishes and stays in place with a `Rank` button,
 * removes any duplicate copy of `entryId` from `in_progress`.
 */
export function deduplicateFinishedWantRow(
  data: QueuesPayload,
  entryId: string,
): QueuesPayload {
  const nextInProgress = data.in_progress.filter((r) => inProgressRowEntryId(r) !== entryId);
  if (nextInProgress.length === data.in_progress.length) {
    return data;
  }
  return {
    ...data,
    in_progress: nextInProgress,
  };
}

/**
 * When an `In Progress` row finishes and stays in place with a `Rank` button,
 * removes any duplicate copy of `entryId` from `queue` (since finishing
 * removes the entry from Queue on the server).
 */
export function deduplicateFinishedInProgressRow(
  data: QueuesPayload,
  entryId: string,
): QueuesPayload {
  const queueOccurrencesBefore = countQueueOccurrences(data, entryId);
  if (queueOccurrencesBefore === 0) return data;

  const filteredRows = data.queue.rows.filter((r) => r.entry.id !== entryId);
  const removed = data.queue.rows.length - filteredRows.length;
  const nextQueue = {
    ...data.queue,
    collection: {
      ...data.queue.collection,
      member_count: Math.max(0, data.queue.collection.member_count - removed),
    },
    rows: filteredRows,
  };

  // Entry remains visible in `in_progress` (now counted in `in_progress_only_count`: +1),
  // while `queueOccurrencesBefore` Queue rows were removed (-queueOccurrencesBefore).
  const delta = Math.max(0, queueOccurrencesBefore - 1);
  return {
    ...data,
    queue: nextQueue,
    total_items: Math.max(0, data.total_items - delta),
  };
}
