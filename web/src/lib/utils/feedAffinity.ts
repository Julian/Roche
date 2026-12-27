import type { Feed } from '../api/types';

export type FeedAffinityTier = 'none' | 'subtle' | 'warm' | 'high';

export interface FeedAffinity {
  /** Smoothed read-through score in [0, 1] after small-sample shrinkage. */
  readonly score: number;
  /** Visual hint intensity in [0, 1], ramping from MIN_HINT_SCORE to MAX_HINT_SCORE. */
  readonly intensity: number;
  /** Discrete tier for typography/dot accents that do not scale continuously. */
  readonly tier: FeedAffinityTier;
  /** Effective scoring denominator (excludes up to 1 currently unread item so a fresh arrival does not dilute quiet feeds). */
  readonly denominator: number;
  /** Clamped total entry count. */
  readonly entryCount: number;
  /** Clamped consumed item count. */
  readonly consumedCount: number;
  /** Human-readable tooltip/detail summary using actual consumed/total counts, or null when no entries have been consumed. */
  readonly summary: string | null;
}

export type FeedAffinityCounts = Pick<Feed, 'consumed_count' | 'unread_count' | 'entry_count'>;

/** Prior pseudo-count of unconsumed items preventing 1/1 or 2/2 new feeds from lighting up immediately. */
export const AFFINITY_PRIOR_WEIGHT = 3;
/** Minimum smoothed score before any visual hint appears. */
export const AFFINITY_MIN_SCORE = 0.45;
/** Smoothed score where subtle visual intensity reaches its peak (1.0). */
export const AFFINITY_MAX_SCORE = 0.85;
/** Smoothed score threshold for crisper feed label typography (intensity 0.35). */
export const AFFINITY_WARM_SCORE = 0.59;
/** Smoothed score threshold for warm accent feed label and dot tinting (intensity 0.65). */
export const AFFINITY_HIGH_SCORE = 0.71;

const EMPTY_AFFINITY: FeedAffinity = Object.freeze({
  score: 0,
  intensity: 0,
  tier: 'none',
  denominator: 0,
  entryCount: 0,
  consumedCount: 0,
  summary: null,
});

function clampNonNegativeInt(value: number): number {
  if (!Number.isFinite(value) || value <= 0) return 0;
  return Math.floor(value);
}

/**
 * Computes a smoothed feed reading-affinity signal from existing feed counts.
 *
 * Excludes up to 1 currently unread entry from the denominator so a low-volume feed does not drop
 * from 100% to 67% the instant a new article arrives, while still letting a large ignored unread
 * backlog pull the rate down. Applies a Beta(0, k) shrinkage prior (`AFFINITY_PRIOR_WEIGHT`) so
 * brand-new feeds need several consumed items before earning a hint.
 */
export function computeFeedAffinity(
  feed: FeedAffinityCounts | null | undefined,
): FeedAffinity {
  if (!feed) return EMPTY_AFFINITY;

  const entries = clampNonNegativeInt(feed.entry_count);
  const rawConsumed = clampNonNegativeInt(feed.consumed_count);
  const consumed = Math.min(rawConsumed, entries);
  if (entries === 0 || consumed === 0) return EMPTY_AFFINITY;

  const unread = Math.min(clampNonNegativeInt(feed.unread_count), entries);
  const denominator = Math.max(consumed, entries - Math.min(unread, 1));
  const score = consumed / (denominator + AFFINITY_PRIOR_WEIGHT);
  const rawIntensity =
    (score - AFFINITY_MIN_SCORE) / (AFFINITY_MAX_SCORE - AFFINITY_MIN_SCORE);
  const intensity = Math.max(0, Math.min(1, rawIntensity));

  let tier: FeedAffinityTier = 'none';
  if (score >= AFFINITY_HIGH_SCORE) {
    tier = 'high';
  } else if (score >= AFFINITY_WARM_SCORE) {
    tier = 'warm';
  } else if (score > AFFINITY_MIN_SCORE) {
    tier = 'subtle';
  }

  const pct = Math.min(100, Math.max(0, Math.round((consumed / entries) * 100)));
  const summary = `${consumed.toLocaleString('en-US')} of ${entries.toLocaleString('en-US')} consumed (${pct}%)`;

  return {
    score,
    intensity,
    tier,
    denominator,
    entryCount: entries,
    consumedCount: consumed,
    summary,
  };
}

/**
 * Builds a lookup map of feed ID -> FeedAffinity for mixed-inbox views.
 */
export function buildFeedAffinityMap(
  feeds: readonly Feed[],
): Record<string, FeedAffinity> {
  const map: Record<string, FeedAffinity> = {};
  for (const feed of feeds) {
    const affinity = computeFeedAffinity(feed);
    if (affinity.summary !== null) {
      map[feed.id] = affinity;
    }
  }
  return map;
}
