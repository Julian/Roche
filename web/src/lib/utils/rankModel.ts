// Pure tie-bucket k-way ranking state model.
// Separated cleanly from Svelte components so every ranking invariant is unit-tested in Vitest.

import {
  FOCUSED_REFINE_EXTENSION_ROUNDS,
  FOCUSED_REFINE_MIN_EXTRA_ROUNDS,
  MAX_FOCUSED_CUSTOM_ROUNDS,
  MAX_K_DEFAULT,
  MIN_K,
  type EntryKind,
  type TierLetter,
} from '../api/types';

export {
  FOCUSED_REFINE_EXTENSION_ROUNDS,
  FOCUSED_REFINE_MIN_EXTRA_ROUNDS,
  MAX_FOCUSED_CUSTOM_ROUNDS,
  MAX_K_DEFAULT,
  MIN_K,
};

export function focusedSafetyRoundCap(maxK: number): number {
  if (maxK <= 2) return 14;
  if (maxK === 3) return 12;
  return 10;
}

export function formatRankRoundBadge(opts: {
  focusId: string | null;
  want: boolean;
  round: number;
  settled: boolean;
}): string {
  if (opts.settled) {
    return opts.round > 0 ? `${opts.round} ${opts.round === 1 ? 'round' : 'rounds'}` : 'Settled';
  }
  if (opts.focusId) {
    return `Round ${opts.round + 1}`;
  }
  if (opts.want) {
    return `Queue Priority · Round ${opts.round + 1}`;
  }
  return `Round ${opts.round + 1}`;
}

export interface ProvisionalFocusRankInput {
  focusIsCompared: boolean;
  rank: number;
  totalRows: number;
  comparedRows: number;
  comparedRank: number | null;
  tier: TierLetter | null;
  comparedTier: TierLetter | null;
}

export interface FormattedProvisionalFocusRank {
  label: string;
  tier: TierLetter | null;
}

export function formatProvisionalFocusRank(
  opts: ProvisionalFocusRankInput,
): FormattedProvisionalFocusRank | null {
  if (!opts.focusIsCompared) return null;
  if (opts.comparedRows < opts.totalRows && opts.comparedRank !== null) {
    return {
      label: `Provisional ~#${opts.comparedRank} of ${opts.comparedRows} ranked`,
      tier: opts.comparedTier,
    };
  }
  return {
    label: `Provisional ~#${opts.rank} of ${opts.totalRows}`,
    tier: opts.tier,
  };
}

export function buildKeepRefiningOverrides(
  round: number,
  focusId: string,
): {
  round: number;
  focus: string;
  min_rounds: number;
  max_rounds: number;
  done: undefined;
  covered: undefined;
  skip: undefined;
  random: undefined;
} {
  return {
    round,
    focus: focusId,
    min_rounds: Math.min(MAX_FOCUSED_CUSTOM_ROUNDS, round + FOCUSED_REFINE_MIN_EXTRA_ROUNDS),
    max_rounds: Math.min(MAX_FOCUSED_CUSTOM_ROUNDS, round + FOCUSED_REFINE_EXTENSION_ROUNDS),
    done: undefined,
    covered: undefined,
    skip: undefined,
    random: undefined,
  };
}

export function buildKeepComparingOverrides(): {
  round: undefined;
  focus: undefined;
  max_rounds: undefined;
  min_rounds: undefined;
  done: undefined;
  covered: undefined;
  excluded: undefined;
  skip: undefined;
  random: 1;
} {
  return {
    round: undefined,
    focus: undefined,
    max_rounds: undefined,
    min_rounds: undefined,
    done: undefined,
    covered: undefined,
    excluded: undefined,
    skip: undefined,
    random: 1,
  };
}

export type ExclusionReason = 'manual' | 'size';

export interface RankBucketState {
  /** Ordered array of tie-buckets; each bucket holds 1+ entry IDs. */
  buckets: string[][];
  /** Priority-ordered entry IDs loaded for the current round (highest priority first). */
  priorityIds: string[];
  /** Currently excluded entry IDs and why they were excluded. */
  excluded: Map<string, ExclusionReason>;
  /** Currently focused item (cannot be excluded). */
  focusId: string | null;
  /** Currently keyboard-selected entry ID. */
  selectedId: string | null;
}

export function createRankState(
  clusterIds: string[],
  priorityIds: string[],
  focusId: string | null,
): RankBucketState {
  const orderedPriority = priorityIds.length > 0 ? [...priorityIds] : [...clusterIds];
  return {
    buckets: clusterIds.map((id) => [id]),
    priorityIds: orderedPriority,
    excluded: new Map(),
    focusId,
    selectedId: clusterIds[0] ?? null,
  };
}

export function flattenBuckets(buckets: string[][]): string[] {
  return buckets.flat();
}

export function activeCardCount(state: RankBucketState): number {
  return state.buckets.reduce((sum, b) => sum + b.length, 0);
}

function findCardPosition(
  buckets: string[][],
  id: string,
): { bucketIdx: number; itemIdx: number } | null {
  for (let b = 0; b < buckets.length; b++) {
    const idx = buckets[b]!.indexOf(id);
    if (idx !== -1) return { bucketIdx: b, itemIdx: idx };
  }
  return null;
}

export function rankNumbersForBuckets(buckets: string[][]): Map<string, number> {
  const map = new Map<string, number>();
  let pos = 1;
  for (const bucket of buckets) {
    for (const id of bucket) {
      map.set(id, pos);
    }
    pos += bucket.length;
  }
  return map;
}

function cloneBuckets(buckets: string[][]): string[][] {
  return buckets.map((b) => [...b]);
}

function removeCard(buckets: string[][], id: string): string[][] {
  return buckets.map((b) => b.filter((x) => x !== id)).filter((b) => b.length > 0);
}

export function moveCardUp(buckets: string[][], id: string): string[][] {
  const pos = findCardPosition(buckets, id);
  if (!pos) return buckets;
  const next = cloneBuckets(buckets);
  const bucket = next[pos.bucketIdx]!;
  if (bucket.length > 1) {
    // Break out of tie into a new solo bucket immediately above.
    bucket.splice(pos.itemIdx, 1);
    next.splice(pos.bucketIdx, 0, [id]);
    return next;
  }
  if (pos.bucketIdx === 0) return buckets;
  // Swap solo bucket with the bucket immediately above.
  const above = next[pos.bucketIdx - 1]!;
  next[pos.bucketIdx - 1] = bucket;
  next[pos.bucketIdx] = above;
  return next;
}

export function moveCardDown(buckets: string[][], id: string): string[][] {
  const pos = findCardPosition(buckets, id);
  if (!pos) return buckets;
  const next = cloneBuckets(buckets);
  const bucket = next[pos.bucketIdx]!;
  if (bucket.length > 1) {
    // Break out of tie into a new solo bucket immediately below.
    bucket.splice(pos.itemIdx, 1);
    next.splice(pos.bucketIdx + 1, 0, [id]);
    return next;
  }
  if (pos.bucketIdx >= next.length - 1) return buckets;
  const below = next[pos.bucketIdx + 1]!;
  next[pos.bucketIdx + 1] = bucket;
  next[pos.bucketIdx] = below;
  return next;
}

export function canMoveUp(buckets: string[][], id: string): boolean {
  const pos = findCardPosition(buckets, id);
  if (!pos) return false;
  return pos.bucketIdx > 0 || buckets[pos.bucketIdx]!.length > 1;
}

export function canMoveDown(buckets: string[][], id: string): boolean {
  const pos = findCardPosition(buckets, id);
  if (!pos) return false;
  return pos.bucketIdx < buckets.length - 1 || buckets[pos.bucketIdx]!.length > 1;
}

export function toggleTieWithAbove(buckets: string[][], id: string): string[][] {
  const pos = findCardPosition(buckets, id);
  if (!pos) return buckets;
  const next = cloneBuckets(buckets);
  if (pos.itemIdx > 0) {
    const tail = next[pos.bucketIdx]!.splice(pos.itemIdx);
    next.splice(pos.bucketIdx + 1, 0, tail);
    return next;
  }
  if (pos.bucketIdx > 0) {
    const cur = next.splice(pos.bucketIdx, 1)[0]!;
    next[pos.bucketIdx - 1]!.push(...cur);
    return next;
  }
  return buckets;
}

export function isCardTied(buckets: string[][], id: string): boolean {
  const pos = findCardPosition(buckets, id);
  return pos !== null && buckets[pos.bucketIdx]!.length > 1;
}

export function isTiedWithAbove(buckets: string[][], id: string): boolean {
  const pos = findCardPosition(buckets, id);
  return pos !== null && pos.itemIdx > 0;
}

export function isAllTied(buckets: string[][]): boolean {
  return buckets.length === 1 && buckets[0]!.length >= 2;
}

export function toggleTieAll(buckets: string[][]): string[][] {
  const flat = flattenBuckets(buckets);
  if (flat.length < 2) return buckets;
  if (isAllTied(buckets)) {
    return flat.map((id) => [id]);
  }
  return [flat];
}

export function moveCardToRankSlot(
  buckets: string[][],
  id: string,
  targetZeroBased: number,
): string[][] {
  const flat = flattenBuckets(buckets);
  const total = flat.length;
  if (total <= 1) return buckets;
  const oldFlat = flat.indexOf(id);
  if (oldFlat === -1) return buckets;
  const target = Math.max(0, Math.min(total - 1, targetZeroBased));
  const cleaned = removeCard(buckets, id);

  let acc = 0;
  let insertBucketIdx = cleaned.length;
  for (let idx = 0; idx < cleaned.length; idx++) {
    const bucket = cleaned[idx]!;
    if (target === acc) {
      insertBucketIdx = idx;
      break;
    }
    const nextAcc = acc + bucket.length;
    if (target < nextAcc) {
      // Target falls inside a multi-item tie bucket: place immediately after when moving downward
      // and immediately before when moving upward so existing ties stay intact.
      insertBucketIdx = oldFlat <= target ? idx + 1 : idx;
      break;
    }
    acc = nextAcc;
  }
  cleaned.splice(insertBucketIdx, 0, [id]);
  return cleaned;
}

export function jumpCardToSlot(buckets: string[][], id: string, oneBasedSlot: number): string[][] {
  return moveCardToRankSlot(buckets, id, oneBasedSlot - 1);
}

export function dropCardOnTarget(
  buckets: string[][],
  draggedId: string,
  targetId: string,
  zone: 'before' | 'tie' | 'after',
): string[][] {
  if (draggedId === targetId) return buckets;
  const cleaned = removeCard(buckets, draggedId);
  const pos = findCardPosition(cleaned, targetId);
  if (!pos) return buckets;

  if (zone === 'tie') {
    cleaned[pos.bucketIdx]!.push(draggedId);
  } else if (zone === 'before') {
    cleaned.splice(pos.bucketIdx, 0, [draggedId]);
  } else {
    cleaned.splice(pos.bucketIdx + 1, 0, [draggedId]);
  }
  return cleaned;
}

export function excludeCard(
  state: RankBucketState,
  id: string,
  reason: ExclusionReason = 'manual',
): RankBucketState {
  if (id === state.focusId) return state;
  if (activeCardCount(state) <= MIN_K) return state;
  const pos = findCardPosition(state.buckets, id);
  if (!pos) return state;

  const nextBuckets = removeCard(state.buckets, id);
  const nextExcluded = new Map(state.excluded);
  nextExcluded.set(id, reason);
  const nextFlat = flattenBuckets(nextBuckets);
  const nextSelected =
    state.selectedId === id ? (nextFlat[0] ?? null) : state.selectedId;
  return {
    ...state,
    buckets: nextBuckets,
    excluded: nextExcluded,
    selectedId: nextSelected,
  };
}

export function restoreCard(state: RankBucketState, id: string): RankBucketState {
  if (!state.excluded.has(id)) return state;
  const nextExcluded = new Map(state.excluded);
  nextExcluded.delete(id);
  const nextBuckets = [...cloneBuckets(state.buckets), [id]];
  return {
    ...state,
    buckets: nextBuckets,
    excluded: nextExcluded,
  };
}

export function restoreAllCards(state: RankBucketState): RankBucketState {
  if (state.excluded.size === 0) return state;
  const nextBuckets = cloneBuckets(state.buckets);
  for (const id of state.priorityIds) {
    if (state.excluded.has(id)) {
      nextBuckets.push([id]);
    }
  }
  // Catch any excluded IDs not in priorityIds (defensive).
  for (const id of state.excluded.keys()) {
    if (!findCardPosition(nextBuckets, id)) {
      nextBuckets.push([id]);
    }
  }
  return {
    ...state,
    buckets: nextBuckets,
    excluded: new Map(),
  };
}

/**
 * Resizes the active cluster in-memory to `targetK` (when `targetK <= loadedTotal`):
 * - Shrinking drops lowest-priority non-focus active cards with reason `'size'`.
 * - Growing restores only `'size'`-trimmed cards in priority order without forcing
 *   manually excluded unfamiliar cards back onto the board.
 */
export function resizeClusterInMemory(state: RankBucketState, targetK: number): RankBucketState {
  const clamped = Math.max(MIN_K, Math.min(state.priorityIds.length, targetK));
  let cur = state;

  // Shrink if needed: drop lowest-priority active non-focus cards.
  while (activeCardCount(cur) > clamped) {
    const activeSet = new Set(flattenBuckets(cur.buckets));
    let dropCandidate: string | null = null;
    for (let i = cur.priorityIds.length - 1; i >= 0; i--) {
      const cand = cur.priorityIds[i]!;
      if (activeSet.has(cand) && cand !== cur.focusId) {
        dropCandidate = cand;
        break;
      }
    }
    if (!dropCandidate) break;
    cur = excludeCard(cur, dropCandidate, 'size');
  }

  // Grow if needed: restore only 'size'-trimmed cards in priority order so manually excluded
  // unfamiliar items stay excluded.
  for (const id of cur.priorityIds) {
    if (activeCardCount(cur) >= clamped) break;
    if (cur.excluded.get(id) === 'size') {
      cur = restoreCard(cur, id);
    }
  }

  return cur;
}

export function manualExcludedIds(state: RankBucketState): string[] {
  const out: string[] = [];
  for (const [id, reason] of state.excluded.entries()) {
    if (reason === 'manual') out.push(id);
  }
  return out;
}

function shortClusterToken(id: string): string {
  return Array.from(id).slice(0, 8).join('');
}

export function isClusterInSkippedParam(ids: string[], skippedParam: string): boolean {
  if (ids.length === 0 || !skippedParam.trim()) return false;
  const uniqueTokens = new Set(ids.map(shortClusterToken).filter(Boolean));
  if (uniqueTokens.size === 0) return false;
  for (const part of skippedParam.split('|')) {
    const trimmed = part.trim();
    if (!trimmed) continue;
    const set = new Set(trimmed.split('.').filter(Boolean));
    if (set.size === uniqueTokens.size) {
      let match = true;
      for (const tok of uniqueTokens) {
        if (!set.has(tok)) {
          match = false;
          break;
        }
      }
      if (match) return true;
    }
  }
  return false;
}

const ENTRY_KIND_LABELS: Record<EntryKind, string> = {
  article: 'Article',
  paper: 'Paper',
  book: 'Book',
  movie: 'Movie',
  tv: 'TV Show',
  game: 'Game',
  artist: 'Artist',
  album: 'Album',
  song: 'Song',
  podcast: 'Podcast',
  podcast_episode: 'Episode',
  video: 'Video',
  channel: 'Channel',
  publication: 'Publication',
  collection: 'List',
};

export function formatEntryKindLabel(kind: EntryKind): string {
  return ENTRY_KIND_LABELS[kind] ?? kind;
}
