import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { endpoints } from '../api/endpoints';
import { MAX_REBROADCAST_CHAIN_SIZE as GENERATED_MAX_REBROADCAST_CHAIN_SIZE } from '../api/types';
import {
  buildEditionReaderHref,
  canLinkMoreRebroadcastEditions,
  formatRebroadcastEditionMeta,
  formatRebroadcastScanToast,
  MAX_REBROADCAST_CHAIN_SIZE,
  rebroadcastBadgeLabel,
  rebroadcastBadgeTitle,
} from './rebroadcast';

describe('rebroadcast formatting helpers', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('distinguishes updated rebroadcasts, plain rebroadcasts, and normal items', () => {
    expect(
      rebroadcastBadgeLabel({ is_rebroadcast: false, is_updated_rebroadcast: false }),
    ).toBeNull();
    expect(
      rebroadcastBadgeLabel({ is_rebroadcast: true, is_updated_rebroadcast: false }),
    ).toBe('Rebroadcast');
    expect(
      rebroadcastBadgeLabel({ is_rebroadcast: false, is_updated_rebroadcast: true }),
    ).toBe('Updated rebroadcast');
    expect(
      rebroadcastBadgeLabel({ is_rebroadcast: true, is_updated_rebroadcast: true }),
    ).toBe('Updated rebroadcast');
    expect(
      rebroadcastBadgeTitle({
        is_rebroadcast: false,
        is_updated_rebroadcast: false,
        rebroadcast_edition_count: 0,
      }),
    ).toBeUndefined();
    expect(
      rebroadcastBadgeTitle({
        is_rebroadcast: true,
        is_updated_rebroadcast: false,
        rebroadcast_edition_count: 1,
      }),
    ).toBe('Self-declared rebroadcast');
    expect(
      rebroadcastBadgeTitle({
        is_rebroadcast: true,
        is_updated_rebroadcast: false,
        rebroadcast_edition_count: 2,
      }),
    ).toBe('Rebroadcast (2 editions in feed)');
    expect(
      rebroadcastBadgeTitle({
        is_rebroadcast: true,
        is_updated_rebroadcast: true,
        rebroadcast_edition_count: 1,
      }),
    ).toBe('Updated rebroadcast');
    expect(
      rebroadcastBadgeTitle({
        is_rebroadcast: true,
        is_updated_rebroadcast: true,
        rebroadcast_edition_count: 3,
      }),
    ).toBe('Updated rebroadcast (3 editions in feed)');
    expect(MAX_REBROADCAST_CHAIN_SIZE).toBe(GENERATED_MAX_REBROADCAST_CHAIN_SIZE);
    expect(canLinkMoreRebroadcastEditions(MAX_REBROADCAST_CHAIN_SIZE - 1)).toBe(true);
    expect(canLinkMoreRebroadcastEditions(MAX_REBROADCAST_CHAIN_SIZE)).toBe(false);
  });

  it('adds edition=exact only for non-latest editions, encodes IDs, and skips empty returnTo', () => {
    expect(buildEditionReaderHref('v1', { isLatest: false, returnTo: '/diary' })).toBe(
      '/reader/v1?edition=exact&return_to=%2Fdiary',
    );
    expect(buildEditionReaderHref('v2', { isLatest: true, returnTo: '/diary' })).toBe(
      '/reader/v2?return_to=%2Fdiary',
    );
    expect(buildEditionReaderHref('a/b c', { isLatest: false, returnTo: '' })).toBe(
      '/reader/a%2Fb%20c?edition=exact',
    );
    expect(buildEditionReaderHref('v3', { isLatest: true, returnTo: null })).toBe('/reader/v3');
  });

  it('formats edition metadata cleanly and omits invalid dates without leading dots', () => {
    const base = {
      entry_id: 'e1',
      title: 'Ep',
      published_at: '2026-08-21T12:00:00Z',
      duration: 2400,
      is_current: true,
      is_latest: true,
      is_consumed: false,
      has_updates: false,
      update_reasons: [],
      link_origin: null,
    };
    expect(formatRebroadcastEditionMeta(base)).toBe('Aug 21, 2026 · 40m');
    expect(formatRebroadcastEditionMeta({ ...base, published_at: 'not-a-date' })).toBe('40m');
    expect(formatRebroadcastEditionMeta({ ...base, published_at: null, duration: null })).toBe('');
  });

  it('formats scan summary toast messages cleanly across all counters', () => {
    const empty = {
      dry_run: false,
      feeds_scanned: 10,
      entries_scanned: 500,
      feeds_with_findings: 0,
      matches_found: 0,
      chains_found: 0,
      standalone_found: 0,
      links_created: 0,
      links_updated: 0,
      cues_created: 0,
      queue_swapped: 0,
      queue_pruned: 0,
    };
    expect(formatRebroadcastScanToast(empty)).toBe('No new rebroadcasts found');
    expect(
      formatRebroadcastScanToast({
        ...empty,
        links_created: 1,
        links_updated: 1,
        cues_created: 1,
        queue_swapped: 2,
        queue_pruned: 3,
      }),
    ).toBe(
      'Linked 1 rebroadcast · Updated 1 rebroadcast link · Flagged 1 self-declared rebroadcast · 2 Up Next updated · 3 Up Next pruned',
    );
    expect(
      formatRebroadcastScanToast({
        ...empty,
        links_created: 4,
        links_updated: 2,
        cues_created: 2,
      }),
    ).toBe(
      'Linked 4 rebroadcasts · Updated 2 rebroadcast links · Flagged 2 self-declared rebroadcasts',
    );
  });

  it('builds properly encoded rebroadcast endpoint paths and payloads', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});
    const getSpy = vi.spyOn(api, 'get').mockResolvedValue({});
    const delSpy = vi.spyOn(api, 'delete').mockResolvedValue({});

    await endpoints.rebroadcast.scan({ dry_run: true, feed_id: 'f-1', all_feeds: false });
    expect(postSpy).toHaveBeenCalledWith('/api/v1/rebroadcast/scan', {
      dry_run: true,
      feed_id: 'f-1',
      all_feeds: false,
    });

    await endpoints.rebroadcast.linkEntries('ep/1', 'ep/2', true);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/entries/ep%2F1/rebroadcasts', {
      target_entry_id: 'ep/2',
      has_updates: true,
    });

    await endpoints.rebroadcast.unlinkPair('ep/1', 'ep/2');
    expect(delSpy).toHaveBeenCalledWith('/api/v1/entries/ep%2F1/rebroadcasts/ep%2F2');

    await endpoints.rebroadcast.unlinkEntry('ep/1');
    expect(postSpy).toHaveBeenCalledWith('/api/v1/entries/ep%2F1/rebroadcasts/unlink');

    await endpoints.rebroadcast.dismissCue('ep/1');
    expect(delSpy).toHaveBeenCalledWith('/api/v1/entries/ep%2F1/rebroadcast-cue');

    await endpoints.rebroadcast.searchCandidates('ep/1', 'pilot', 15);
    expect(getSpy).toHaveBeenCalledWith(
      '/api/v1/entries/ep%2F1/rebroadcast-candidates?q=pilot&limit=15',
    );
  });
});
