import { describe, expect, it } from 'vitest';
import crossStackVectors from '../../../../testdata/cross_stack_vectors.json';
import {
  FOCUSED_REFINE_EXTENSION_ROUNDS,
  FOCUSED_REFINE_MIN_EXTRA_ROUNDS,
  MAX_FOCUSED_CUSTOM_ROUNDS,
  MAX_K_DEFAULT,
  MIN_K,
  buildKeepComparingOverrides,
  buildKeepRefiningOverrides,
  canMoveDown,
  canMoveUp,
  createRankState,
  dropCardOnTarget,
  excludeCard,
  flattenBuckets,
  focusedSafetyRoundCap,
  formatProvisionalFocusRank,
  formatRankRoundBadge,
  isCardTied,
  isTiedWithAbove,
  jumpCardToSlot,
  moveCardDown,
  moveCardToRankSlot,
  moveCardUp,
  rankNumbersForBuckets,
  resizeClusterInMemory,
  restoreAllCards,
  restoreCard,
  toggleTieAll,
  toggleTieWithAbove,
} from './rankModel';

interface RankBoardOpVector {
  op: 'move_up' | 'move_down' | 'toggle_tie_with_above' | 'move_to_rank_slot' | 'toggle_tie_all';
  entry_id?: string;
  target_slot?: number;
}

interface RankBoardScenarioVector {
  name: string;
  initial_items: string[];
  ops: RankBoardOpVector[];
  expected_ordering: string[][];
  expected_display_ranks: number[];
  expected_tied_with_above: boolean[];
}

describe('rankModel', () => {
  it('initializes singleton buckets and computes competition rank numbers', () => {
    const state = createRankState(['a', 'b', 'c', 'd'], ['a', 'b', 'c', 'd'], 'a');
    expect(state.buckets).toEqual([['a'], ['b'], ['c'], ['d']]);
    expect(state.focusId).toBe('a');
    expect(state.selectedId).toBe('a');
    expect(flattenBuckets(state.buckets)).toEqual(['a', 'b', 'c', 'd']);

    const ranks = rankNumbersForBuckets([['a'], ['b', 'c'], ['d']]);
    expect(ranks.get('a')).toBe(1);
    expect(ranks.get('b')).toBe(2);
    expect(ranks.get('c')).toBe(2);
    expect(ranks.get('d')).toBe(4);
  });

  it('moves cards up/down, ties and unties cleanly', () => {
    let buckets = [['a'], ['b'], ['c']];
    expect(canMoveUp(buckets, 'a')).toBe(false);
    expect(canMoveDown(buckets, 'c')).toBe(false);

    buckets = moveCardUp(buckets, 'b');
    expect(buckets).toEqual([['b'], ['a'], ['c']]);

    buckets = toggleTieWithAbove(buckets, 'a');
    expect(buckets).toEqual([['b', 'a'], ['c']]);
    expect(isCardTied(buckets, 'a')).toBe(true);
    expect(isCardTied(buckets, 'c')).toBe(false);

    // Moving a tied card up breaks it out above its tie bucket
    buckets = moveCardUp(buckets, 'a');
    expect(buckets).toEqual([['a'], ['b'], ['c']]);

    // Tie all & untie all
    buckets = toggleTieAll(buckets);
    expect(buckets).toEqual([['a', 'b', 'c']]);
    buckets = toggleTieAll(buckets);
    expect(buckets).toEqual([['a'], ['b'], ['c']]);

    buckets = moveCardDown(buckets, 'a');
    expect(buckets).toEqual([['b'], ['a'], ['c']]);
  });

  it('jumps to slot and handles drag-and-drop zones (before, tie, after)', () => {
    let buckets = [['a'], ['b'], ['c']];
    buckets = jumpCardToSlot(buckets, 'c', 1);
    expect(buckets).toEqual([['c'], ['a'], ['b']]);

    buckets = dropCardOnTarget(buckets, 'b', 'c', 'tie');
    expect(buckets).toEqual([['c', 'b'], ['a']]);

    buckets = dropCardOnTarget(buckets, 'a', 'c', 'before');
    expect(buckets).toEqual([['a'], ['c', 'b']]);

    buckets = dropCardOnTarget(buckets, 'a', 'b', 'after');
    expect(buckets).toEqual([['c', 'b'], ['a']]);
  });

  it('protects focusId and MIN_K floor on exclude, resize, and restore', () => {
    let state = createRankState(['focus', 'b', 'c', 'd'], ['focus', 'b', 'c', 'd'], 'focus');

    // Cannot exclude focus card
    const unchanged = excludeCard(state, 'focus');
    expect(flattenBuckets(unchanged.buckets)).toHaveLength(4);

    // Resize down to 3 moves trailing non-focus card to excluded with reason 'size'
    state = resizeClusterInMemory(state, 3);
    expect(flattenBuckets(state.buckets)).toEqual(['focus', 'b', 'c']);
    expect(state.excluded.get('d')).toBe('size');

    // Exclude one more manually down to MIN_K (2)
    state = excludeCard(state, 'c');
    expect(flattenBuckets(state.buckets)).toEqual(['focus', 'b']);
    expect(state.excluded.size).toBe(2);

    // Cannot exclude below MIN_K
    const atFloor = excludeCard(state, 'b');
    expect(flattenBuckets(atFloor.buckets)).toHaveLength(MIN_K);

    // Growing via resizeClusterInMemory restores 'size'-trimmed cards without forcing
    // 'manual'-excluded unfamiliar cards back onto the board.
    let grew = resizeClusterInMemory(state, 4);
    expect(flattenBuckets(grew.buckets)).toEqual(['focus', 'b', 'd']);
    expect(grew.excluded.get('c')).toBe('manual');
    expect(grew.excluded.has('d')).toBe(false);

    // Restore single card
    state = restoreCard(state, 'c');
    expect(flattenBuckets(state.buckets)).toEqual(['focus', 'b', 'c']);
    expect(state.excluded.size).toBe(1);
    expect(state.excluded.get('d')).toBe('size');

    // Restore all
    state = restoreAllCards(state);
    expect(flattenBuckets(state.buckets)).toEqual(['focus', 'b', 'c', 'd']);
    expect(state.excluded.size).toBe(0);
    expect(MAX_K_DEFAULT).toBeGreaterThanOrEqual(4);
  });

  it('matches cross-stack rank_board_operations golden vectors identically to Rust and Android', () => {
    const scenarios = crossStackVectors.rank_board_operations as RankBoardScenarioVector[];
    expect(scenarios.length).toBeGreaterThanOrEqual(4);

    for (const scenario of scenarios) {
      let buckets = scenario.initial_items.map((id) => [id]);
      for (const step of scenario.ops) {
        switch (step.op) {
          case 'move_up':
            buckets = moveCardUp(buckets, step.entry_id!);
            break;
          case 'move_down':
            buckets = moveCardDown(buckets, step.entry_id!);
            break;
          case 'toggle_tie_with_above':
            buckets = toggleTieWithAbove(buckets, step.entry_id!);
            break;
          case 'move_to_rank_slot':
            buckets = moveCardToRankSlot(buckets, step.entry_id!, step.target_slot!);
            break;
          case 'toggle_tie_all':
            buckets = toggleTieAll(buckets);
            break;
        }
      }
      expect(buckets, `ordering for ${scenario.name}`).toEqual(scenario.expected_ordering);
      const flat = flattenBuckets(buckets);
      const rankMap = rankNumbersForBuckets(buckets);
      expect(
        flat.map((id) => rankMap.get(id)),
        `display_ranks for ${scenario.name}`,
      ).toEqual(scenario.expected_display_ranks);
      expect(
        flat.map((id) => isTiedWithAbove(buckets, id)),
        `tied_with_above for ${scenario.name}`,
      ).toEqual(scenario.expected_tied_with_above);
    }

    // Verify 1-based jumpCardToSlot delegates cleanly to 0-based moveCardToRankSlot across ties
    expect(jumpCardToSlot([['a'], ['b', 'c'], ['d']], 'd', 2)).toEqual([['a'], ['d'], ['b', 'c']]);
    expect(jumpCardToSlot([['a'], ['b', 'c'], ['d']], 'a', 2)).toEqual([['b', 'c'], ['a'], ['d']]);
  });

  it('formats round badges, provisional ranks, safety caps, and Keep Refining overrides cleanly', () => {
    // Active rounds
    expect(
      formatRankRoundBadge({ focusId: 'focus-1', want: false, round: 0, settled: false }),
    ).toBe('Round 1');
    expect(
      formatRankRoundBadge({ focusId: 'focus-1', want: false, round: 3, settled: false }),
    ).toBe('Round 4');
    expect(
      formatRankRoundBadge({ focusId: null, want: true, round: 2, settled: false }),
    ).toBe('Queue Priority · Round 3');
    expect(
      formatRankRoundBadge({ focusId: null, want: false, round: 0, settled: false }),
    ).toBe('Round 1');

    // Settled rounds (never "Round 0" or off-by-one "Round 4" after 3 rounds)
    expect(
      formatRankRoundBadge({ focusId: 'focus-1', want: false, round: 0, settled: true }),
    ).toBe('Settled');
    expect(
      formatRankRoundBadge({ focusId: 'focus-1', want: false, round: 1, settled: true }),
    ).toBe('1 round');
    expect(
      formatRankRoundBadge({ focusId: 'focus-1', want: false, round: 4, settled: true }),
    ).toBe('4 rounds');
    expect(
      formatRankRoundBadge({ focusId: null, want: false, round: 3, settled: true }),
    ).toBe('3 rounds');
    expect(
      formatRankRoundBadge({ focusId: null, want: true, round: 0, settled: true }),
    ).toBe('Settled');

    // Provisional focus rank: uncompared -> null, sparse -> compared rank/tier, full -> overall rank/tier
    expect(
      formatProvisionalFocusRank({
        focusIsCompared: false,
        rank: 4512,
        totalRows: 9031,
        comparedRows: 30,
        comparedRank: null,
        tier: 'B',
        comparedTier: null,
      }),
    ).toBeNull();
    expect(
      formatProvisionalFocusRank({
        focusIsCompared: true,
        rank: 9020,
        totalRows: 9031,
        comparedRows: 31,
        comparedRank: 20,
        tier: 'D',
        comparedTier: 'C',
      }),
    ).toEqual({
      label: 'Provisional ~#20 of 31 ranked',
      tier: 'C',
    });
    expect(
      formatProvisionalFocusRank({
        focusIsCompared: true,
        rank: 7,
        totalRows: 42,
        comparedRows: 42,
        comparedRank: 7,
        tier: 'A',
        comparedTier: 'A',
      }),
    ).toEqual({
      label: 'Provisional ~#7 of 42',
      tier: 'A',
    });

    expect(focusedSafetyRoundCap(2)).toBe(14);
    expect(focusedSafetyRoundCap(3)).toBe(12);
    expect(focusedSafetyRoundCap(4)).toBe(10);
    expect(focusedSafetyRoundCap(5)).toBe(10);

    expect(FOCUSED_REFINE_MIN_EXTRA_ROUNDS).toBe(2);
    expect(FOCUSED_REFINE_EXTENSION_ROUNDS).toBe(5);
    expect(MAX_FOCUSED_CUSTOM_ROUNDS).toBe(50);

    expect(buildKeepRefiningOverrides(4, 'entry-9')).toEqual({
      round: 4,
      focus: 'entry-9',
      min_rounds: 6,
      max_rounds: 9,
      done: undefined,
      covered: undefined,
      skip: undefined,
      random: undefined,
    });
    expect(buildKeepRefiningOverrides(49, 'entry-9')).toEqual({
      round: 49,
      focus: 'entry-9',
      min_rounds: 50,
      max_rounds: 50,
      done: undefined,
      covered: undefined,
      skip: undefined,
      random: undefined,
    });

    expect(buildKeepComparingOverrides()).toEqual({
      round: undefined,
      focus: undefined,
      max_rounds: undefined,
      min_rounds: undefined,
      done: undefined,
      covered: undefined,
      excluded: undefined,
      skip: undefined,
      random: 1,
    });
  });
});
