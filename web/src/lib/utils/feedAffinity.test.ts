import { describe, expect, it } from 'vitest';
import type { Feed } from '../api/types';
import {
  AFFINITY_HIGH_SCORE,
  AFFINITY_MIN_SCORE,
  AFFINITY_WARM_SCORE,
  buildFeedAffinityMap,
  computeFeedAffinity,
} from './feedAffinity';

function makeFeed(
  id: string,
  consumed_count: number,
  unread_count: number,
  entry_count: number,
): Feed {
  return {
    id,
    feed_type: 'rss',
    url: `https://${id}.example/feed.xml`,
    site_url: `https://${id}.example/`,
    title: id,
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 30,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
    volume_boost: null,
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: null,
    created_at: '2026-01-01T00:00:00Z',
    unread_count,
    consumed_count,
    entry_count,
    latest_entry_at: null,
  };
}

describe('computeFeedAffinity', () => {
  it('returns empty affinity for null, zero entries, or zero consumed', () => {
    expect(computeFeedAffinity(null)).toMatchObject({
      score: 0,
      intensity: 0,
      tier: 'none',
      entryCount: 0,
      summary: null,
    });
    expect(
      computeFeedAffinity({ consumed_count: 0, unread_count: 5, entry_count: 5 }),
    ).toMatchObject({
      score: 0,
      intensity: 0,
      tier: 'none',
      summary: null,
    });
    expect(
      computeFeedAffinity({ consumed_count: 3, unread_count: 0, entry_count: 0 }),
    ).toMatchObject({
      score: 0,
      intensity: 0,
      tier: 'none',
      summary: null,
    });
  });

  it('prevents brand-new 1/1 and 2/2 feeds from lighting up before building a track record', () => {
    const oneOfOne = computeFeedAffinity({
      consumed_count: 1,
      unread_count: 1,
      entry_count: 2,
    });
    expect(oneOfOne.denominator).toBe(1);
    expect(oneOfOne.entryCount).toBe(2);
    expect(oneOfOne.score).toBeCloseTo(0.25, 5);
    expect(oneOfOne.intensity).toBe(0);
    expect(oneOfOne.tier).toBe('none');
    expect(oneOfOne.summary).toBe('1 of 2 consumed (50%)');

    const twoOfTwo = computeFeedAffinity({
      consumed_count: 2,
      unread_count: 1,
      entry_count: 3,
    });
    expect(twoOfTwo.denominator).toBe(2);
    expect(twoOfTwo.score).toBeCloseTo(0.4, 5);
    expect(twoOfTwo.intensity).toBe(0);
    expect(twoOfTwo.tier).toBe('none');
    expect(twoOfTwo.summary).toBe('2 of 3 consumed (67%)');
  });

  it('does not penalize a quiet feed score when a single fresh unread item arrives', () => {
    const threeOfThreeWithOneNew = computeFeedAffinity({
      consumed_count: 3,
      unread_count: 1,
      entry_count: 4,
    });
    expect(threeOfThreeWithOneNew.denominator).toBe(3);
    expect(threeOfThreeWithOneNew.score).toBeCloseTo(0.5, 5);
    expect(threeOfThreeWithOneNew.intensity).toBeGreaterThan(0);
    expect(threeOfThreeWithOneNew.tier).toBe('subtle');
    expect(threeOfThreeWithOneNew.summary).toBe('3 of 4 consumed (75%)');
  });

  it('scales through subtle, warm, and high tiers as read-through grows', () => {
    const halfRead = computeFeedAffinity({
      consumed_count: 10,
      unread_count: 1,
      entry_count: 21,
    });
    expect(halfRead.tier).toBe('none');
    expect(halfRead.intensity).toBe(0);
    expect(halfRead.summary).toBe('10 of 21 consumed (48%)');

    const warmFeed = computeFeedAffinity({
      consumed_count: 8,
      unread_count: 1,
      entry_count: 11,
    });
    expect(warmFeed.tier).toBe('warm');
    expect(warmFeed.score).toBeGreaterThanOrEqual(AFFINITY_WARM_SCORE);
    expect(warmFeed.score).toBeLessThan(AFFINITY_HIGH_SCORE);
    expect(warmFeed.summary).toBe('8 of 11 consumed (73%)');

    const mustReadFeed = computeFeedAffinity({
      consumed_count: 18,
      unread_count: 1,
      entry_count: 20,
    });
    expect(mustReadFeed.tier).toBe('high');
    expect(mustReadFeed.score).toBeGreaterThanOrEqual(AFFINITY_HIGH_SCORE);
    expect(mustReadFeed.intensity).toBeLessThanOrEqual(1);
    expect(mustReadFeed.summary).toBe('18 of 20 consumed (90%)');

    const maxedFeed = computeFeedAffinity({
      consumed_count: 50,
      unread_count: 0,
      entry_count: 50,
    });
    expect(maxedFeed.intensity).toBe(1);
    expect(maxedFeed.tier).toBe('high');
    expect(maxedFeed.summary).toBe('50 of 50 consumed (100%)');
  });

  it('handles exact tier boundaries, zero-unread dismissed feeds, and large comma-formatted counts', () => {
    // score == 9 / (17 + 3) = 0.45 -> exactly at AFFINITY_MIN_SCORE => intensity 0, tier 'none'
    const exactMin = computeFeedAffinity({
      consumed_count: 9,
      unread_count: 0,
      entry_count: 17,
    });
    expect(exactMin.denominator).toBe(17);
    expect(exactMin.score).toBeCloseTo(AFFINITY_MIN_SCORE, 6);
    expect(exactMin.intensity).toBe(0);
    expect(exactMin.tier).toBe('none');

    // unread == 0 with dismissed entries: denominator must NOT subtract 1
    const zeroUnreadWithDismissed = computeFeedAffinity({
      consumed_count: 6,
      unread_count: 0,
      entry_count: 10,
    });
    expect(zeroUnreadWithDismissed.denominator).toBe(10);
    expect(zeroUnreadWithDismissed.score).toBeCloseTo(6 / 13, 6);
    expect(zeroUnreadWithDismissed.tier).toBe('subtle');
    expect(zeroUnreadWithDismissed.summary).toBe('6 of 10 consumed (60%)');

    // Exact warm threshold: 59 / (97 + 3) = 0.59
    const exactWarm = computeFeedAffinity({
      consumed_count: 59,
      unread_count: 0,
      entry_count: 97,
    });
    expect(exactWarm.score).toBeCloseTo(AFFINITY_WARM_SCORE, 6);
    expect(exactWarm.tier).toBe('warm');

    // Exact high threshold: 71 / (97 + 3) = 0.71
    const exactHigh = computeFeedAffinity({
      consumed_count: 71,
      unread_count: 0,
      entry_count: 97,
    });
    expect(exactHigh.score).toBeCloseTo(AFFINITY_HIGH_SCORE, 6);
    expect(exactHigh.tier).toBe('high');

    // >= 1,000 comma formatting
    const largeFeed = computeFeedAffinity({
      consumed_count: 1200,
      unread_count: 1,
      entry_count: 1250,
    });
    expect(largeFeed.tier).toBe('high');
    expect(largeFeed.summary).toBe('1,200 of 1,250 consumed (96%)');
  });

  it('lets a large ignored unread backlog pull down the score and reports truthful totals', () => {
    const ignoredFirehose = computeFeedAffinity({
      consumed_count: 1,
      unread_count: 40,
      entry_count: 41,
    });
    expect(ignoredFirehose.denominator).toBe(40);
    expect(ignoredFirehose.intensity).toBe(0);
    expect(ignoredFirehose.tier).toBe('none');
    expect(ignoredFirehose.summary).toBe('1 of 41 consumed (2%)');
  });

  it('defensively clamps stale, over-counted, negative, or non-finite counts', () => {
    const staleOverCount = computeFeedAffinity({
      consumed_count: 15,
      unread_count: 99,
      entry_count: 10,
    });
    expect(staleOverCount.consumedCount).toBe(10);
    expect(staleOverCount.entryCount).toBe(10);
    expect(staleOverCount.denominator).toBe(10);
    expect(staleOverCount.score).toBeLessThanOrEqual(1);
    expect(staleOverCount.summary).toBe('10 of 10 consumed (100%)');

    const unreadExceedsEntries = computeFeedAffinity({
      consumed_count: 4,
      unread_count: 25,
      entry_count: 5,
    });
    expect(unreadExceedsEntries.denominator).toBe(4);
    expect(unreadExceedsEntries.summary).toBe('4 of 5 consumed (80%)');

    const negative = computeFeedAffinity({
      consumed_count: -4,
      unread_count: -1,
      entry_count: 10,
    });
    expect(negative.tier).toBe('none');
    expect(negative.summary).toBeNull();

    const nanCounts = computeFeedAffinity({
      consumed_count: Number.NaN,
      unread_count: 0,
      entry_count: 10,
    });
    expect(nanCounts.tier).toBe('none');
  });

  it('builds a lookup map omitting feeds with zero consumed entries', () => {
    const map = buildFeedAffinityMap([
      makeFeed('silent', 0, 5, 5),
      makeFeed('quiet', 1, 1, 2),
      makeFeed('favorite', 12, 1, 13),
    ]);

    expect(map.silent).toBeUndefined();
    expect(map.quiet?.tier).toBe('none');
    expect(map.quiet?.summary).toBe('1 of 2 consumed (50%)');
    expect(map.favorite?.tier).toBe('high');
    expect(map.favorite?.summary).toBe('12 of 13 consumed (92%)');
  });
});
