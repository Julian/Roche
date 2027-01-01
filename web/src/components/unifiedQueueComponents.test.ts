import { render } from 'svelte/server';
import { afterEach, describe, expect, it } from 'vitest';
import {
  WANT_TO_READ_COLLECTION_ID,
  WANT_TO_READ_SLUG,
  type CatalogEntry,
  type EntryDetailRichPayload,
  type HomePayload,
  type RankSessionPayload,
} from '../lib/api/types';
import { smartTube } from '../lib/cast/smarttube.svelte';
import EntrySideRail from './entry/EntrySideRail.svelte';
import HomeQueueRow from './HomeQueueRow.svelte';
import HomeRail from './HomeRail.svelte';
import QuickLogForm from './QuickLogForm.svelte';
import RankSettledView from './rank/RankSettledView.svelte';

function makeEntry(overrides: Partial<CatalogEntry> = {}): CatalogEntry {
  return {
    id: 'entry-1',
    kind: 'article',
    title: 'On Readable Systems',
    creators: ['Ada Lovelace'],
    url: 'https://systems.example/readable',
    published_at: '2026-12-20T00:00:00Z',
    release_year: null,
    summary: null,
    thumbnail_url: null,
    metadata: {},
    identifiers: [],
    merged_into_id: null,
    created_at: '2026-12-28T00:00:00Z',
    updated_at: '2026-12-28T00:00:00Z',
    ...overrides,
  };
}

function makeHomePayload(overrides: Partial<HomePayload> = {}): HomePayload {
  return {
    in_progress: [],
    unread_total: 0,
    queue_items: [],
    queue_total: 0,
    active_generators: [],
    generator_external_links: {},
    generator_tags: {},
    recent_diary: [],
    artist_links: {},
    diary_tiers: {},
    reader_item_ids: [],
    subscribed_feed_ids: [],
    title_html: {},
    title_plain: {},
    favicon_candidates: {},
    entry_feed_titles: {},
    entry_durations: {},
    found_in_by_entry_id: {},
    is_refreshing: false,
    ...overrides,
  };
}

describe('Unified Queue & Starred Guard SSR components', () => {
  afterEach(() => {
    smartTube.devices = [];
    smartTube.activeDeviceId = null;
  });

  it('renders HomeQueueRow cleanly across articles, YouTube (with/without TV cast), Vimeo, books, and podcasts', () => {
    const articleRes = render(HomeQueueRow, {
      props: {
        entry: makeEntry({ id: 'art-1', kind: 'article', title: 'Systems Essay' }),
        isReader: true,
        feedTitle: 'Systems Digest',
        returnTo: '/',
      },
    });
    expect(articleRes.body).toContain('href="/reader/art-1?return_to=%2F"');
    expect(articleRes.body).toContain('Systems Digest');
    expect(articleRes.body).toContain('data-queue-action="finish"');
    expect(articleRes.body).toContain('Remove from Queue');
    // Plain articles omit redundant "Article" kind label on Home compact rows
    expect(articleRes.body).not.toContain('home-queue-kind');

    // External Vimeo video: Details lives in ⋯ menu only (no duplicate inline Details link)
    const vimeoRes = render(HomeQueueRow, {
      props: {
        entry: makeEntry({
          id: 'vid-ext',
          kind: 'video',
          title: 'Design Lecture',
          url: 'https://vimeo.com/987654',
        }),
        isReader: true,
        durationSeconds: 785,
        returnTo: '/',
      },
    });
    const [vimeoBeforeMenu, vimeoMenu] = vimeoRes.body.split('role="menu"');
    expect(vimeoBeforeMenu).toContain('href="https://vimeo.com/987654"');
    expect(vimeoBeforeMenu).toContain('Video');
    expect(vimeoBeforeMenu).toContain('13:05');
    expect(vimeoBeforeMenu).not.toContain('Details');
    expect(vimeoMenu).toContain('Details');
    expect(vimeoBeforeMenu).toContain('Mark Design Lecture watched');

    // Embeddable YouTube video without TV device -> opens in-app Reader with no Details menu item
    const ytNoTv = render(HomeQueueRow, {
      props: {
        entry: makeEntry({
          id: 'yt-1',
          kind: 'video',
          title: 'Architecture Talk',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        }),
        isReader: true,
        durationSeconds: 600,
      },
    });
    expect(ytNoTv.body).toContain('href="/reader/yt-1?return_to=%2F"');
    expect(ytNoTv.body).not.toContain('Queue on');

    // Embeddable YouTube video WITH active TV device -> TvCastMark + Queue on TV + Details in menu
    smartTube.devices = [
      {
        id: 'tv-1',
        name: 'Living Room TV',
        created_at: '2026-01-01T00:00:00Z',
        updated_at: '2026-01-01T00:00:00Z',
      },
    ];
    smartTube.activeDeviceId = 'tv-1';
    const ytWithTv = render(HomeQueueRow, {
      props: {
        entry: makeEntry({
          id: 'yt-1',
          kind: 'video',
          title: 'Architecture Talk',
          url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        }),
        isReader: true,
        durationSeconds: 600,
      },
    });
    const [, ytTvMenu] = ytWithTv.body.split('role="menu"');
    expect(ytTvMenu).toContain('Queue on Living Room TV');
    expect(ytTvMenu).toContain('Details');
    smartTube.devices = [];
    smartTube.activeDeviceId = null;

    // Catalog book shows release year and omits raw external domain fallback
    const bookRes = render(HomeQueueRow, {
      props: {
        entry: makeEntry({
          id: 'book-1',
          kind: 'book',
          title: 'The Elements of Typographic Style',
          creators: ['Robert Bringhurst'],
          release_year: 1992,
          url: 'https://www.goodreads.com/book/show/44735',
        }),
        isReader: false,
      },
    });
    expect(bookRes.body).toContain('href="/entries/book-1?return_to=%2F"');
    expect(bookRes.body).toContain('Book');
    expect(bookRes.body).toContain('Robert Bringhurst');
    expect(bookRes.body).toContain('1992');
    expect(bookRes.body).not.toContain('goodreads.com');
    expect(bookRes.body).toContain('Mark The Elements of Typographic Style finished');

    // Subscribed podcast routes to feed episodes href with Details in menu
    const subscribedPod = render(HomeQueueRow, {
      props: {
        entry: makeEntry({
          id: 'pod-show-1',
          kind: 'podcast',
          title: 'Systems Podcast',
          creators: [],
          url: null,
        }),
        isReader: false,
        isSubscribedFeed: true,
      },
    });
    expect(subscribedPod.body).toContain('href="/?status=all&amp;feed=pod-show-1"');
    expect(subscribedPod.body.split('role="menu"')[1]).toContain('Details');

    const podRes = render(HomeQueueRow, {
      props: {
        entry: makeEntry({
          id: 'pod-1',
          kind: 'podcast_episode',
          title: 'Episode 12: Archival Grids',
          url: 'https://podcast.example/ep12',
        }),
        isReader: true,
        durationSeconds: 2520,
      },
    });
    expect(podRes.body).toContain('Podcast Episode');
    expect(podRes.body).toContain('42m');
  });

  it('renders HomeRail with unified Queue heading, partial-empty branches, mixed kinds, and zero legacy wording', () => {
    const emptyRail = render(HomeRail, {
      props: { data: makeHomePayload() },
    });
    expect(emptyRail.body).toContain('aria-label="Queue"');
    expect(emptyRail.body).toContain('Queue (0)');
    expect(emptyRail.body).toContain('Save URL to queue');
    expect(emptyRail.body).toContain('Your queue is empty.');
    expect(emptyRail.body).not.toContain('Reading Queue');
    expect(emptyRail.body).not.toContain('saved articles');
    expect(emptyRail.body).not.toContain('other queues');

    const allInProgressRail = render(HomeRail, {
      props: {
        data: makeHomePayload({
          queue_total: 2,
          queue_items: [],
          in_progress: [
            {
              source: 'catalog',
              log_id: 'log-1',
              entry: makeEntry({ id: 'b1', kind: 'book', title: 'Started Book' }),
              ts: '2026-12-28T00:00:00Z',
              notes: null,
              activity_at: '2026-12-28T00:00:00Z',
            },
          ],
        }),
      },
    });
    expect(allInProgressRail.body).toContain('All queued items are currently in progress.');

    const moreInQueueRail = render(HomeRail, {
      props: {
        data: makeHomePayload({
          queue_total: 3,
          queue_items: [],
          in_progress: [],
        }),
      },
    });
    expect(moreInQueueRail.body).toContain('More items are in your');
    expect(moreInQueueRail.body).toContain('href="/queue"');

    const populatedRail = render(HomeRail, {
      props: {
        data: makeHomePayload({
          queue_total: 2,
          queue_items: [
            { entry: makeEntry({ id: 'm1', kind: 'movie', title: 'Stalker', url: null }) },
            { entry: makeEntry({ id: 'a1', kind: 'article', title: 'Distributed Systems' }) },
          ],
          reader_item_ids: ['a1'],
        }),
      },
    });
    expect(populatedRail.body).toContain('Queue (2)');
    expect(populatedRail.body).toContain('Stalker');
    expect(populatedRail.body).toContain('Movie');
    expect(populatedRail.body).toContain('Distributed Systems');
    expect(populatedRail.body).not.toContain('other queues');
  });

  it('renders kind-scoped Queue & list states in RankSettledView', () => {
    const baseSession: RankSessionPayload = {
      collection: {
        id: WANT_TO_READ_COLLECTION_ID,
        slug: WANT_TO_READ_SLUG,
        title: 'Queue',
        summary: null,
        kind: 'collection',
        role: 'want',
        rule_json: null,
        color: null,
        member_count: 1,
        comparison_count: 0,
        has_generator: false,
        created_at: '2026-12-28T00:00:00Z',
        updated_at: '2026-12-28T00:00:00Z',
      },
      want: true,
      is_priority_scope: true,
      kind_filter: 'movie',
      comparison_count: 0,
      total_rows: 1,
      compared_rows: 0,
      round: 0,
      skip: 0,
      max_rounds: 10,
      focus_id: null,
      focus_row: null,
      focus_is_compared: false,
      focus_compared_rank: null,
      focus_compared_tier: null,
      focus_neighbors: [],
      cluster: [],
      priority_ids: [],
      artist_links: {},
      open_urls: {},
      title_html: {},
      title_plain: {},
      covered: '',
      skipped: '',
      excluded: '',
      skip_skipped: '',
      skip_notice: null,
      skip_exhausted: false,
      settled: true,
      settled_reason: null,
      focus_missing: false,
      pending_enrich_ids: [],
    };

    const tooFewMovies = render(RankSettledView, {
      props: {
        data: baseSession,
        listSlug: 'want:read',
        focusParam: '',
        kindParam: 'movie',
        buildRankUrl: () => '/rank/queue?want=true&kind=movie',
      },
    });
    expect(tooFewMovies.body).toContain('aria-label="Prioritization settled"');
    expect(tooFewMovies.body).toContain(
      'Need at least 2 movies in your queue before prioritizing.',
    );
    expect(tooFewMovies.body).toContain('href="/queue?kind=movie"');
    expect(tooFewMovies.body).toContain('Back to Queue');

    const pausedQueue = render(RankSettledView, {
      props: {
        data: { ...baseSession, total_rows: 4, settled_reason: 'done' },
        listSlug: 'want:read',
        focusParam: '',
        kindParam: 'movie',
        buildRankUrl: () => '/rank/queue?want=true&kind=movie',
      },
    });
    expect(pausedQueue.body).toContain('Prioritization session paused.');

    const focusedQueue = render(RankSettledView, {
      props: {
        data: {
          ...baseSession,
          total_rows: 4,
          compared_rows: 4,
          round: 2,
          focus_id: 'm1',
          focus_is_compared: true,
          focus_row: {
            rank: 1,
            entry: makeEntry({ id: 'm1', kind: 'movie', title: 'Stalker', release_year: 1979 }),
            score: { mean: 1600, variance: 25 },
            tier: null,
            bar_pct: 100,
            added_at: null,
            is_unranked: false,
          },
          title_plain: { m1: 'Stalker' },
        },
        listSlug: 'want:read',
        focusParam: 'm1',
        kindParam: 'movie',
        buildRankUrl: () => '/rank/queue?want=true&kind=movie&focus=m1',
      },
    });
    expect(focusedQueue.body).toContain('Stalker');
    expect(focusedQueue.body).toContain('href="/queue?kind=movie"');
    expect(focusedQueue.body).toContain('Keep Refining');

    const missingFocus = render(RankSettledView, {
      props: {
        data: { ...baseSession, kind_filter: null, focus_missing: true },
        listSlug: 'want:read',
        focusParam: 'entry-99',
        kindParam: '',
        buildRankUrl: () => '/rank/queue?want=true',
      },
    });
    expect(missingFocus.body).toContain('This work is not in your');
    expect(missingFocus.body).toContain('Queue');
    expect(missingFocus.body).toContain('href="/queue"');

    // Non-want list preserves ?kind= on View Ranked List
    const nonWantSettled = render(RankSettledView, {
      props: {
        data: {
          ...baseSession,
          want: false,
          is_priority_scope: false,
          total_rows: 4,
          kind_filter: 'movie',
          collection: {
            ...baseSession.collection,
            slug: 'mixed-favorites',
            title: 'Mixed Favorites',
            role: 'list',
          },
        },
        listSlug: 'mixed-favorites',
        focusParam: '',
        kindParam: 'movie',
        buildRankUrl: () => '/rank/mixed-favorites?kind=movie',
      },
    });
    expect(nonWantSettled.body).toContain('aria-label="Ranking settled"');
    expect(nonWantSettled.body).toContain('href="/lists/mixed-favorites?kind=movie"');
  });

  it('defensively omits starred from EntrySideRail Rankings and appends kind on manual lists', () => {
    const entry = makeEntry({ id: 'book-42', kind: 'book', title: 'Grid Systems' });
    const payload: EntryDetailRichPayload = {
      detail: {
        entry,
        children: [],
        parents: [],
        log_history: [],
        total_log_count: 0,
      },
      needs_enrich: false,
      can_refresh: false,
      appearances: [
        { slug: 'starred', title: 'Starred', rank: 1, total: 5, tier: 'S' },
        { slug: 'books', title: 'Books', rank: 2, total: 10, tier: 'A' },
        { slug: 'design-classics', title: 'Design Classics', rank: 1, total: 6, tier: 'S' },
      ],
      child_tiers: {},
      child_release_types: {},
      artist_subtitle: null,
      has_reader_item: false,
      is_subscribed_feed: false,
      child_reader_item_ids: [],
      artist_links: {},
      external_links: [],
      tags: [],
      tracks: [],
      external_discography: [],
      external_discography_title_plain: [],
      want_queue_slug: null,
      parent_lists: [],
      available_manual_lists: [],
      title_html: 'Grid Systems',
      title_plain: 'Grid Systems',
      creators_plain: ['Ada Lovelace'],
      summary_html: null,
      child_title_html: {},
      child_title_plain: {},
      favicon_candidates: [],
      merge_preview: null,
      merge_preview_error: null,
    };

    const res = render(EntrySideRail, {
      props: {
        data: payload,
        isArtist: false,
        busy: false,
        mergePreviewParam: '',
        onLogSubmit: async () => false,
        onDeleteLog: async () => false,
        onReloadEntry: async () => {},
        onAddToList: async () => {},
        onRemoveFromList: async () => {},
        onMergePreviewSubmit: () => {},
        onConfirmMerge: async () => false,
      },
    });
    expect(res.body).toContain('Rankings');
    expect(res.body).toContain('href="/rank/books?focus=book-42"');
    expect(res.body).toContain('href="/rank/design-classics?focus=book-42&amp;kind=book"');
    expect(res.body).not.toContain('Rank in Starred');
    expect(res.body).not.toContain('/rank/starred');
  });

  it('labels QuickLogForm checkbox Prioritize immediately for want action and Rank immediately for consumed', () => {
    const wantForm = render(QuickLogForm, {
      props: { idPrefix: 'q-want', defaultAction: 'want' },
    });
    expect(wantForm.body).toContain('Prioritize immediately');
    expect(wantForm.body).not.toContain('Rank immediately');

    const consumedForm = render(QuickLogForm, {
      props: { idPrefix: 'q-done', defaultAction: 'consumed' },
    });
    expect(consumedForm.body).toContain('Rank immediately');
  });
});
