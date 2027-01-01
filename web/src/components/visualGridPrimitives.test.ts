import { createRawSnippet } from 'svelte';
import { render } from 'svelte/server';
import { describe, expect, it } from 'vitest';
import type {
  BoardItemView,
  CatalogEntry,
  ConsumptionLogView,
  Feed,
  Item,
  RankedEntryRow,
} from '../lib/api/types';
import { createFeedEditDraft } from '../lib/utils/unsavedChanges';
import BoardsVisualGrid from './boards/BoardsVisualGrid.svelte';
import BoardStoryRow from './boards/BoardStoryRow.svelte';
import CatalogVisualGrid from './CatalogVisualGrid.svelte';
import DiaryVisualGrid from './DiaryVisualGrid.svelte';
import FeedEditForm from './FeedEditForm.svelte';
import FeedsVisualGrid from './FeedsVisualGrid.svelte';
import HomeQueueRow from './HomeQueueRow.svelte';
import ItemRow from './ItemRow.svelte';
import RowActionMenu from './RowActionMenu.svelte';
import StreamCard from './StreamCard.svelte';
import StreamVisualGrid from './StreamVisualGrid.svelte';
import VisualGridList from './VisualGridList.svelte';
import VisualGridTile from './VisualGridTile.svelte';
import WantQueueVisualGrid from './WantQueueVisualGrid.svelte';

function makeEntry(overrides: Partial<CatalogEntry> = {}): CatalogEntry {
  return {
    id: 'entry-1',
    kind: 'album',
    title: 'Kind of Blue',
    creators: ['Miles Davis'],
    url: 'https://example.org/kind-of-blue',
    published_at: null,
    release_year: 1959,
    summary: null,
    thumbnail_url: null,
    metadata: {},
    identifiers: [],
    merged_into_id: null,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
    ...overrides,
  };
}

function makeRow(
  overrides: Partial<RankedEntryRow> = {},
  entryOverrides: Partial<CatalogEntry> = {},
): RankedEntryRow {
  return {
    rank: 1,
    entry: makeEntry(entryOverrides),
    score: { mean: 1600, variance: 50 },
    tier: 'S',
    bar_pct: 95,
    added_at: '2026-01-02T00:00:00Z',
    is_unranked: false,
    ...overrides,
  };
}

function makeBoardItem(overrides: Partial<BoardItemView> = {}): BoardItemView {
  return {
    board_id: 'board-1',
    external_id: '40005',
    rank: 5,
    title: 'Ranked Engineering Story #5',
    title_html: '',
    url: 'https://stories.example.org/post-5',
    discussion_url: 'https://news.ycombinator.com/item?id=40005',
    author: 'builder',
    domain: 'stories.example.org',
    published_at: '2026-01-02T00:00:00Z',
    score: 180,
    comment_count: 12,
    summary: null,
    self_text_html: null,
    thumbnail_url: null,
    fetched_at: '2026-01-02T00:00:00Z',
    is_seen: false,
    seen_at: null,
    is_dismissed: false,
    dismissed_at: null,
    linked_entry_id: 'entry-5',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    linked_feed_id: 'feed-1',
    linked_feed_title: 'Systems Digest',
    linked_inbox_state: 'unread',
    linked_read_progress: 0.42,
    dismissed_in_feed: false,
    ...overrides,
  };
}

function makeStreamItem(overrides: Partial<Item> = {}): Item {
  return {
    id: 'item-1',
    entry_kind: 'video',
    feed_id: 'feed-1',
    feed_url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UC123',
    feed_title: 'Must-Read Quarterly',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    title: 'Typography & Grid Proportions Explained',
    url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    author: 'Must-Read Quarterly',
    published_at: '2026-01-02T00:00:00Z',
    created_at: '2026-01-02T00:00:00Z',
    summary: 'Walkthrough of cover framing.',
    content_html: null,
    thumbnail_url: null,
    audio_url: null,
    video_url: null,
    content_type: 'video',
    status: 'unread',
    inbox_state: 'unread',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0.45,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: 942,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
    ...overrides,
  };
}

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-pod-1',
    feed_type: 'podcast',
    url: 'https://designradio.example/feed.xml',
    site_url: 'https://designradio.example',
    title: 'Design Radio',
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    last_polled: null,
    last_polled_by: null,
    last_error: 'Timeout',
    last_error_by: null,
    consecutive_failures: 1,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    created_at: '2026-01-01T00:00:00Z',
    unread_count: 3,
    consumed_count: 10,
    entry_count: 13,
    latest_entry_at: '2026-01-02T00:00:00Z',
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
    ...overrides,
  };
}

describe('VisualGridList primitive', () => {
  const emptyChildren = createRawSnippet(() => ({ render: () => '<li>Tile</li>' }));

  it('emits shared container classes, custom column style, data attributes, and rest attributes', () => {
    const { body } = render(VisualGridList, {
      props: {
        id: 'custom-grid',
        class: 'extra-grid',
        showLabels: true,
        aspect: 'landscape',
        columns: 4,
        tileDensity: 'compact',
        'aria-label': 'Sample grid',
        'data-custom-view': 'grid',
        children: emptyChildren,
      },
    });

    expect(body).toContain('id="custom-grid"');
    expect(body).toContain('aria-label="Sample grid"');
    expect(body).toContain('data-custom-view="grid"');
    expect(body).toContain(
      'class="visual-grid-list extra-grid is-grid is-aspect-landscape has-custom-columns"',
    );
    expect(body).toContain('style="--grid-columns: 4"');
    expect(body).toContain('data-grid-labels="on"');
    expect(body).toContain('data-grid-columns="4"');
    expect(body).toContain('data-tile-density="compact"');
  });

  it('omits data-grid-labels and data-grid-columns when emitGridDataAttrs is false', () => {
    const { body } = render(VisualGridList, {
      props: {
        showLabels: false,
        aspect: 'square',
        columns: 5,
        tileDensity: 'micro',
        emitGridDataAttrs: false,
        children: emptyChildren,
      },
    });

    expect(body).toContain('is-gallery');
    expect(body).toContain('is-aspect-square');
    expect(body).toContain('has-custom-columns');
    expect(body).toContain('style="--grid-columns: 5"');
    expect(body).toContain('data-tile-density="micro"');
    expect(body).not.toContain('data-grid-labels=');
    expect(body).not.toContain('data-grid-columns=');
  });

  it('merges extra inline style with --grid-columns and filters falsy class values', () => {
    const { body } = render(VisualGridList, {
      props: {
        showLabels: true,
        aspect: 'portrait',
        columns: 3,
        style: 'margin-top: 1rem',
        class: [false, undefined, 'custom-list'],
        children: emptyChildren,
      },
    });

    expect(body).toContain('style="--grid-columns: 3; margin-top: 1rem"');
    expect(body).toContain(
      'class="visual-grid-list custom-list is-grid is-aspect-portrait has-custom-columns"',
    );
    expect(body).not.toContain('undefined');
    expect(body).not.toContain('false');
  });
});

describe('VisualGridTile primitive', () => {
  const metaSnippet = createRawSnippet(() => ({ render: () => '<span class="meta">Meta</span>' }));
  const scrimMetaSnippet = createRawSnippet(() => ({ render: () => '<span>Scrim meta</span>' }));

  it('renders grid mode with circular class, external link hints, duration, and progress bar', () => {
    const { body } = render(VisualGridTile, {
      props: {
        showLabels: true,
        classPrefix: 'want',
        circular: true,
        href: 'https://example.org/video',
        opensExternally: true,
        title: 'Sample Video',
        galleryAriaLabel: 'Sample Video — opens in new tab',
        artwork: { aspect: 'landscape' },
        duration: '15:42',
        progressPct: 45,
        'data-entry-id': 'e-42',
        captionMeta: metaSnippet,
      },
    });

    expect(body).toContain('class="want-tile visual-grid-tile is-grid is-circular-artist');
    expect(body).toContain('data-entry-id="e-42"');
    expect(body).not.toMatch(/<li[^>]*\btitle=/);
    expect(body).toContain('target="_blank"');
    expect(body).toContain('rel="noopener noreferrer"');
    expect(body).toContain('visual-grid-title want-title-link');
    expect(body).toContain('(opens in new tab)');
    expect(body).toContain('want-duration-pill');
    expect(body).toContain('15:42');
    expect(body).toContain('art-progress-track');
    expect(body).toContain('width: 45%');
  });

  it('renders gallery mode without visual-grid-tile or empty actions wrapper when galleryActions is omitted', () => {
    const { body } = render(VisualGridTile, {
      props: {
        showLabels: false,
        classPrefix: 'catalog',
        circular: true,
        href: '/entries/e-1',
        title: 'Kind of Blue',
        galleryAriaLabel: 'Kind of Blue — Miles Davis',
        artwork: { aspect: 'square', kicker: 'Album · 1959', subtitle: 'Miles Davis' },
        'data-entry-id': 'e-1',
        scrimMeta: scrimMetaSnippet,
      },
    });

    expect(body).toContain('class="catalog-tile is-gallery');
    expect(body).not.toContain('visual-grid-tile');
    expect(body).not.toContain('is-circular-artist');
    expect(body).not.toContain('visual-gallery-actions');
    expect(body).toContain('visual-gallery-surface catalog-gallery-surface');
    expect(body).toContain('visual-gallery-cover-link catalog-gallery-cover-link');
    expect(body).toContain('aria-label="Kind of Blue — Miles Davis"');
    expect(body).toContain('<span class="sr-only">Kind of Blue</span>');
    expect(body).toContain('visual-gallery-scrim catalog-gallery-scrim');
    expect(body).toContain('visual-scrim-title');
    expect(body).toContain('Scrim meta');
  });

  it('suppresses target="_blank" when both opensExternally and canCastTv are true while keeping rel and TvCastMark', () => {
    const grid = render(VisualGridTile, {
      props: {
        showLabels: true,
        classPrefix: 'stream',
        href: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        opensExternally: true,
        canCastTv: true,
        tvDeviceName: 'Living Room TV',
        title: 'Castable Video',
        artwork: { aspect: 'landscape' },
      },
    });

    expect(grid.body).not.toContain('target="_blank"');
    expect(grid.body).toContain('rel="noopener noreferrer"');
    expect(grid.body).toContain('tv-cast-mark');
    expect(grid.body).toContain('(casts to Living Room TV)');
    expect(grid.body).not.toContain('(opens in new tab)');
    expect(grid.body).not.toContain('undefined');

    const wall = render(VisualGridTile, {
      props: {
        showLabels: false,
        classPrefix: 'stream',
        href: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
        opensExternally: true,
        canCastTv: true,
        title: 'Castable Video',
        galleryAriaLabel: 'Castable Video — casts to Living Room TV',
        artwork: { aspect: 'landscape' },
        scrimMeta: scrimMetaSnippet,
      },
    });

    expect(wall.body).not.toContain('target="_blank"');
    expect(wall.body).toContain('rel="noopener noreferrer"');
    expect(wall.body).toContain('scrim-tv-mark');
  });
});

describe('Refactored visual-grid components preserve DOM contracts in Grid & Gallery modes', () => {
  it('CatalogVisualGrid preserves grouped/ungrouped attributes, circular artists, and conditional gallery actions', () => {
    const albumRow = makeRow();
    const grid = render(CatalogVisualGrid, {
      props: {
        rows: [albumRow],
        showLabels: true,
        columns: 4,
        tileDensity: 'regular',
        rankedMode: true,
        groupByTier: true,
        aspect: 'square',
        circularPortrait: true,
      },
    });
    expect(grid.body).toContain('data-catalog-view="grid"');
    expect(grid.body).toContain('data-grid-labels="on"');
    expect(grid.body).toContain('data-grid-columns="4"');
    expect(grid.body).toContain('catalog-visual-grid');
    expect(grid.body).toContain('catalog-title-link');
    expect(grid.body).toContain('catalog-caption');
    expect(grid.body).not.toContain('visual-grid-title-row');

    const gridWithRemove = render(CatalogVisualGrid, {
      props: {
        rows: [albumRow],
        showLabels: true,
        rankedMode: false,
        groupByTier: false,
        aspect: 'square',
        showRemove: true,
      },
    });
    expect(gridWithRemove.body).toContain('visual-grid-title-row catalog-title-row');
    expect(gridWithRemove.body).toContain('catalog-remove-btn');

    // Ungrouped wall without reader/podcast/remove omits .catalog-gallery-actions
    const wallNoActions = render(CatalogVisualGrid, {
      props: {
        rows: [albumRow],
        showLabels: false,
        rankedMode: false,
        groupByTier: false,
        aspect: 'square',
      },
    });
    expect(wallNoActions.body).toContain('data-catalog-view="grid"');
    expect(wallNoActions.body).toContain('data-grid-labels="off"');
    expect(wallNoActions.body).toContain('catalog-gallery-cover-link');
    expect(wallNoActions.body).not.toContain('catalog-gallery-actions');

    // With showRemove=true, renders .catalog-gallery-actions
    const wallWithActions = render(CatalogVisualGrid, {
      props: {
        rows: [albumRow],
        showLabels: false,
        rankedMode: false,
        groupByTier: false,
        aspect: 'square',
        showRemove: true,
      },
    });
    expect(wallWithActions.body).toContain('visual-gallery-actions catalog-gallery-actions');
  });

  it('DiaryVisualGrid preserves month wrapper attrs and omits duplicate grid-labels on inner ul', () => {
    const log: ConsumptionLogView = {
      id: 'log-1',
      entry: makeEntry(),
      ts: '2026-01-15T12:00:00Z',
      status: 'consumed',
      notes: null,
      created_at: '2026-01-15T12:00:00Z',
    };
    const wall = render(DiaryVisualGrid, {
      props: {
        monthGroups: [{ label: 'January 2026', entries: [log] }],
        showLabels: false,
        aspect: 'square',
        returnTo: '/diary',
      },
    });
    expect(wall.body).toContain('data-diary-view="grid"');
    expect(wall.body).toContain('data-diary-aspect="square"');
    expect(wall.body).toContain('diary-gallery-cover-link');
    expect(wall.body).toContain('data-log-id="log-1"');
    // Only outer .diary-visual-months carries data-grid-labels, not the inner <ul>
    expect(wall.body.match(/data-grid-labels="/g)?.length).toBe(1);
  });

  it('WantQueueVisualGrid preserves queue view attrs, finished state, duration pills, and gallery overlays', () => {
    const row = makeRow({}, { id: 'vid-1', kind: 'video', title: 'Queue Video' });
    const baseProps = {
      rows: [row],
      showLabels: false,
      aspect: 'landscape' as const,
      sort: 'priority' as const,
      showPriorityRank: true,
      artistLinks: {},
      readerItemIds: new Set(['vid-1']),
      returnTo: '/queue',
      entryDurations: { 'vid-1': 615 },
      inProgressFractionById: { 'vid-1': 0.5 },
      inProgressBadgeById: { 'vid-1': '50%' },
      onComplete: () => {},
      onRemove: () => {},
    };

    const inProgressWall = render(WantQueueVisualGrid, { props: baseProps });
    expect(inProgressWall.body).toContain('data-queue-view="grid"');
    expect(inProgressWall.body).toContain('want-gallery-cover-link');
    expect(inProgressWall.body).toContain('want-gallery-actions');
    expect(inProgressWall.body).toContain('want-gallery-top-left');
    expect(inProgressWall.body).toContain('want-gallery-duration');
    expect(inProgressWall.body).toContain('10:15');
    expect(inProgressWall.body).toContain('art-progress-track');
    expect(inProgressWall.body).not.toContain('want-caption');

    const finishedWall = render(WantQueueVisualGrid, {
      props: {
        ...baseProps,
        finishedRows: { 'vid-1': { rankSlug: 'videos', focusId: 'vid-1' } },
      },
    });
    expect(finishedWall.body).toContain('want-tile is-finished is-gallery');
    expect(finishedWall.body).toContain('✓ Watched');
  });

  it('BoardsVisualGrid preserves #roche-board-list, grid typographic plate vs gallery sleeve fallback, and selection hooks', () => {
    const story = makeBoardItem();
    const commonProps = {
      items: [story],
      boardId: 'board-1',
      storyReaderHref: (s: BoardItemView, bId: string) => `/boards/${bId}/read/${s.external_id}`,
      filterView: 'active' as const,
      liveIds: new Set(['40005']),
      selectedIdx: 0,
      busyStoryIds: new Set<string>(),
      onOpenStory: () => {},
      onStar: () => {},
      onQueue: () => {},
      onDismiss: () => {},
      onRestore: () => {},
    };

    const grid = render(BoardsVisualGrid, { props: { ...commonProps, showLabels: true } });
    expect(grid.body).toContain('id="roche-board-list"');
    expect(grid.body).toContain('data-boards-view="grid"');
    expect(grid.body).toContain(
      'board-tile board-in-feed is-kbd-selected visual-grid-tile is-grid',
    );
    expect(grid.body).toContain('data-external-id="40005"');
    expect(grid.body).toContain('data-live-row="1"');
    expect(grid.body).toContain('data-in-feed="1"');
    expect(grid.body).toContain('board-typographic-plate');
    expect(grid.body).toContain('board-rank-pill');
    expect(grid.body).toContain('art-progress-track');

    const wall = render(BoardsVisualGrid, { props: { ...commonProps, showLabels: false } });
    expect(wall.body).not.toContain('board-typographic-plate');
    expect(wall.body).toContain('art-sleeve');
    expect(wall.body).toContain('board-gallery-actions');
    expect(wall.body).toContain('board-gallery-scrim');
  });

  it('StreamVisualGrid + StreamCard keep <li> direct child of <ul> with affinity style, pip, and duration hooks', () => {
    const item = makeStreamItem();
    const affinityMap = {
      'feed-1': {
        tier: 'high' as const,
        score: 0.8,
        intensity: 0.769,
        denominator: 10,
        consumedCount: 10,
        entryCount: 11,
        summary: '10 of 11 consumed (91%)',
      },
    };

    const grid = render(StreamVisualGrid, {
      props: {
        items: [item],
        showLabels: true,
        aspect: 'landscape',
        selectedId: 'item-1',
        feedAffinityById: affinityMap,
      },
    });
    expect(grid.body).toContain('home-stream-list stream-visual-grid');
    expect(grid.body).toContain('data-stream-view="grid"');
    expect(grid.body).not.toContain('display: contents');
    expect(grid.body).toMatch(/<ul[^>]*>(?:<!--.*?-->|\s)*<li\b/);
    expect(grid.body).toContain('data-item-id="item-1"');
    expect(grid.body).toContain('data-feed-affinity="high"');
    expect(grid.body).toContain('style="--affinity-strength: 0.769"');
    expect(grid.body).toContain('stream-duration-pill');
    expect(grid.body).toContain('15:42');

    const wall = render(StreamVisualGrid, {
      props: {
        items: [item],
        showLabels: false,
        aspect: 'landscape',
        selectedId: 'item-1',
        feedAffinityById: affinityMap,
      },
    });
    expect(wall.body).toMatch(/<ul[^>]*>(?:<!--.*?-->|\s)*<li\b/);
    expect(wall.body).toContain('stream-tile is-selected has-feed-affinity is-gallery');
    expect(wall.body).toContain('stream-affinity-pip');
    expect(wall.body).toContain('stream-gallery-duration');
    expect(wall.body).toContain('stream-gallery-actions');
    expect(wall.body).toContain('stream-gallery-scrim');

    const articleWall = render(StreamVisualGrid, {
      props: {
        items: [
          makeStreamItem({
            id: 'art-1',
            entry_kind: 'article',
            content_type: 'article',
            url: 'https://mustread.example/essay',
            duration: null,
          }),
        ],
        showLabels: false,
        aspect: 'landscape',
        feedAffinityById: affinityMap,
      },
    });
    expect(articleWall.body).toContain('art-sleeve');
    expect(articleWall.body).toContain('has-top-end-dot');
    expect(articleWall.body).toContain('stream-affinity-pip');
  });

  it('FeedsVisualGrid preserves emblem plates, status dots, and galleryExtra without .visual-gallery-actions', () => {
    const feed = makeFeed({ is_active: false });
    const commonProps = {
      feeds: [feed],
      displayLabel: (f: Feed) => f.title ?? f.url,
      onOpenEdit: () => {},
    };

    const grid = render(FeedsVisualGrid, { props: { ...commonProps, showLabels: true } });
    expect(grid.body).toContain('data-feeds-view="grid"');
    expect(grid.body).toContain('feed-tile is-paused visual-grid-tile is-grid');
    expect(grid.body).toContain('data-feed-id="feed-pod-1"');
    expect(grid.body).toContain('feed-emblem-plate is-grid-plate');
    expect(grid.body).toContain('feed-status-dot');
    expect(grid.body).toContain('feed-title-row');
    expect(grid.body).toContain('feed-tile-title');
    expect(grid.body).toContain('feed-tile-settings-btn');

    const wall = render(FeedsVisualGrid, { props: { ...commonProps, showLabels: false } });
    expect(wall.body).toContain('feed-tile is-paused is-gallery');
    expect(wall.body).toContain('feed-emblem-plate is-gallery-plate');
    expect(wall.body).toContain('feed-gallery-top-right');
    expect(wall.body).toContain('feed-gallery-paused');
    expect(wall.body).toContain('feed-gallery-unread');
    expect(wall.body).toContain('feed-gallery-settings-btn');
    expect(wall.body).not.toContain('visual-gallery-actions');
  });

  it('FeedsVisualGrid and FeedEditForm render Finished indicators for active finished podcasts only', () => {
    const finishedPod = makeFeed({
      id: 'pod-fin-1',
      title: 'Revolutions',
      is_active: true,
      last_error: null,
      entry_count: 12,
      consumed_count: 12,
      unread_count: 0,
    });
    const pausedFinishedPod = makeFeed({
      id: 'pod-paused-fin-1',
      title: 'Paused Series',
      is_active: false,
      last_error: null,
      entry_count: 12,
      consumed_count: 12,
      unread_count: 0,
    });
    const commonProps = {
      displayLabel: (f: Feed) => f.title ?? f.url,
      onOpenEdit: () => {},
    };

    const gridFinished = render(FeedsVisualGrid, {
      props: { ...commonProps, feeds: [finishedPod], showLabels: true },
    });
    expect(gridFinished.body).toContain('badge badge-finished');
    expect(gridFinished.body).toContain('Finished');

    const wallFinished = render(FeedsVisualGrid, {
      props: { ...commonProps, feeds: [finishedPod], showLabels: false },
    });
    expect(wallFinished.body).toContain(
      'aria-label="Revolutions — Podcast — Finished — 12 consumed · 12 entries"',
    );
    expect(wallFinished.body).toContain('feed-gallery-finished');
    expect(wallFinished.body).toContain('· Finished');

    const wallPausedFinished = render(FeedsVisualGrid, {
      props: { ...commonProps, feeds: [pausedFinishedPod], showLabels: false },
    });
    expect(wallPausedFinished.body).toContain('feed-gallery-paused');
    expect(wallPausedFinished.body).not.toContain('feed-gallery-finished');
    expect(wallPausedFinished.body).not.toContain('· Finished');

    const modalFinished = render(FeedEditForm, {
      props: {
        feed: finishedPod,
        draft: createFeedEditDraft(finishedPod),
        title: 'Revolutions',
        idPrefix: 'modal-fin',
        busy: false,
        backfilling: false,
        showQuickActions: true,
        onSubmit: () => {},
        onCopyUrl: () => {},
      },
    });
    expect(modalFinished.body).toContain('badge badge-finished');
    expect(modalFinished.body).not.toContain('badge-dismissed');

    const modalPausedFinished = render(FeedEditForm, {
      props: {
        feed: pausedFinishedPod,
        draft: createFeedEditDraft(pausedFinishedPod),
        title: 'Paused Series',
        idPrefix: 'modal-paused-fin',
        busy: false,
        backfilling: false,
        showQuickActions: true,
        onSubmit: () => {},
        onCopyUrl: () => {},
      },
    });
    expect(modalPausedFinished.body).toContain('badge-dismissed');
    expect(modalPausedFinished.body).not.toContain('badge-finished');

    // FeedEditForm supports in-place Feed Detail modal (omitting Open Stream) and inline save/action notices
    const modalFeedback = render(FeedEditForm, {
      props: {
        feed: finishedPod,
        draft: createFeedEditDraft(finishedPod),
        title: 'Revolutions',
        idPrefix: 'modal-in-place',
        busy: false,
        saving: true,
        refreshing: true,
        backfilling: false,
        showQuickActions: true,
        showOpenStream: false,
        actionFeedback: { kind: 'status', message: "Refreshing 'Revolutions'…" },
        saveError:
          "Another feed ('Revolutions', paused) already uses 'https://example.com/feed.xml'",
        onSubmit: () => {},
        onCopyUrl: () => {},
      },
    });
    expect(modalFeedback.body).not.toContain('Open Stream');
    expect(modalFeedback.body).toContain('Refreshing…');
    expect(modalFeedback.body).toContain('Saving…');
    expect(modalFeedback.body).toContain('role="status"');
    expect(modalFeedback.body).toContain('role="alert"');
    expect(modalFeedback.body).toContain('Another feed');
  });

  it('RowActionMenu, ItemRow, StreamCard, BoardStoryRow & BoardsVisualGrid render consistent ⋯ menus across variants', () => {
    // RowActionMenu omits DOM entirely when empty or divider-only, and exposes separator without aria-hidden
    const emptyMenu = render(RowActionMenu, {
      props: { items: [{ kind: 'divider', id: 'd1' }], ariaLabel: 'More actions' },
    });
    expect(emptyMenu.body).not.toContain('role="menu"');
    const dividerMenu = render(RowActionMenu, {
      props: {
        items: [
          { kind: 'button', id: 'a', label: 'First', onSelect: () => {} },
          { kind: 'divider', id: 'd1' },
          { kind: 'button', id: 'b', label: 'Second', onSelect: () => {} },
        ],
        ariaLabel: 'More actions for Sample',
      },
    });
    expect(dividerMenu.body).toContain('role="separator"');
    expect(dividerMenu.body).not.toContain('role="separator" aria-hidden="true"');
    expect(dividerMenu.body).not.toContain('title="More actions"');

    const podcastItem = makeStreamItem({
      id: 'pod-1',
      entry_kind: 'podcast_episode',
      content_type: 'audio',
      audio_url: 'https://cdn.example/ep.mp3',
      url: 'https://podcast.example/ep-1',
    });
    const podcastRow = render(ItemRow, { props: { item: podcastItem } });
    expect(podcastRow.body).toContain('data-item-action="more"');
    expect(podcastRow.body).toContain('data-item-action="dismiss"');
    expect(podcastRow.body).toContain('role="menu"');
    expect(podcastRow.body).toContain('Mark finished');
    expect(podcastRow.body).toContain('Play Next');
    expect(podcastRow.body).toContain('Add to Up Next');
    // Only Play is rendered inline; Play Next & Add to Up Next sit inside role="menu"
    const [beforeMenu] = podcastRow.body.split('role="menu"');
    expect(beforeMenu).toContain('Play');
    expect(beforeMenu).not.toContain('Play Next');
    expect(beforeMenu).not.toContain('Add to Up Next');
    expect(beforeMenu).not.toContain('+ Up Next');

    // HomeQueueRow exposes Finish (✓) inline and Remove from Queue inside ⋯ menu (no Dismiss)
    const homeQueuedRow = render(HomeQueueRow, {
      props: {
        entry: makeEntry({ kind: 'movie', title: 'Stalker', creators: ['Andrei Tarkovsky'] }),
        isReader: false,
      },
    });
    const [homeBeforeMenu, homeMenu] = homeQueuedRow.body.split('role="menu"');
    expect(homeBeforeMenu).toContain('data-queue-action="finish"');
    expect(homeBeforeMenu).toContain('Movie');
    expect(homeMenu).toContain('Remove from Queue');
    expect(homeMenu).not.toContain('data-item-action="dismiss"');

    // Queue mode omits audio queue items once finishedRankTarget is set
    const queueRankedRow = render(ItemRow, {
      props: {
        item: podcastItem,
        variant: 'queue',
        queueFinish: { target: { rankSlug: 'podcasts', focusId: 'pod-1' } },
      },
    });
    expect(queueRankedRow.body).not.toContain('role="menu"');

    // Finished & dismissed stream rows
    const finishedRow = render(ItemRow, {
      props: { item: makeStreamItem({ is_finished: true, status: 'archived' }) },
    });
    expect(finishedRow.body).not.toContain('data-item-action="dismiss"');
    expect(finishedRow.body).toContain('Undo finished');

    const savedDismissedRow = render(ItemRow, {
      props: { item: makeStreamItem({ feed_id: null, is_finished: false, status: 'archived' }) },
    });
    expect(savedDismissedRow.body).toContain('Put back to Queue');
    expect(savedDismissedRow.body).toContain('Mark watched');

    const videoItem = makeStreamItem({
      id: 'vid-1',
      entry_kind: 'video',
      content_type: 'video',
      url: 'https://www.youtube.com/watch?v=9bZkp7q19f0',
    });
    const videoRow = render(ItemRow, { props: { item: videoItem } });
    const [videoBeforeMenu, videoMenu] = videoRow.body.split('role="menu"');
    expect(videoBeforeMenu).toContain('data-item-action="dismiss"');
    expect(videoBeforeMenu).toContain('data-item-action="more"');
    expect(videoBeforeMenu).not.toContain('data-item-action="done"');
    expect(videoMenu).toContain('Mark watched');

    // StreamCard in Grid (inline Queue + ⋯) and Gallery (Queue moved into ⋯ for <= 4 overlay buttons)
    const podcastGridCard = render(StreamCard, {
      props: { item: podcastItem, showLabels: true, aspect: 'square' },
    });
    const [cardGridBefore, cardGridMenu] = podcastGridCard.body.split('role="menu"');
    expect(cardGridBefore).toContain('data-item-action="queue"');
    expect(cardGridBefore).toContain('data-item-action="more"');
    expect(cardGridMenu).toContain('Mark finished');
    expect(cardGridMenu).toContain('Play Next');
    expect(cardGridMenu).toContain('Add to Up Next');

    const podcastGalleryCard = render(StreamCard, {
      props: { item: podcastItem, showLabels: false, aspect: 'square' },
    });
    const [cardWallBefore, cardWallMenu] = podcastGalleryCard.body.split('role="menu"');
    expect(cardWallBefore).not.toContain('data-item-action="queue"');
    expect(cardWallBefore).toContain('data-item-action="more"');
    expect(cardWallMenu).toContain('Add to Queue');
    expect(cardWallMenu).toContain('Play Next');

    const boardStory = makeBoardItem({ is_finished: false });
    const boardRow = render(BoardStoryRow, {
      props: {
        story: boardStory,
        plainTitle: boardStory.title,
        faviconCandidates: [],
        readerHref: '/boards/board-1/read/40005',
        viewMode: 'active',
        isLive: false,
        isSelected: false,
        busy: false,
        onOpenStory: () => {},
        onStar: () => {},
        onQueue: () => {},
        onFinish: () => {},
        onUnfinish: () => {},
        onDismiss: () => {},
        onRestore: () => {},
      },
    });
    expect(boardRow.body).toContain('data-board-action="board-more"');
    expect(boardRow.body).toContain('data-board-action="board-finish"');
    expect(boardRow.body).toContain('Mark finished');
    expect(boardRow.body).toContain('Open original');

    // BoardsVisualGrid in Gallery mode places Open discussion inside ⋯ and uses ✓ Watched for finished videos
    const finishedVideoStory = makeBoardItem({
      url: 'https://www.youtube.com/watch?v=9bZkp7q19f0',
      is_finished: true,
    });
    const boardGridFinished = render(BoardsVisualGrid, {
      props: {
        items: [finishedVideoStory],
        boardId: 'board-1',
        showLabels: true,
        storyReaderHref: (s: BoardItemView, bId: string) => `/boards/${bId}/read/${s.external_id}`,
        filterView: 'active',
        liveIds: new Set<string>(),
        selectedIdx: -1,
        busyStoryIds: new Set<string>(),
        onOpenStory: () => {},
        onStar: () => {},
        onQueue: () => {},
        onFinish: () => {},
        onUnfinish: () => {},
        onDismiss: () => {},
        onRestore: () => {},
      },
    });
    expect(boardGridFinished.body).toContain('✓ Watched');
    expect(boardGridFinished.body).toContain('Undo finished');

    const boardWall = render(BoardsVisualGrid, {
      props: {
        items: [boardStory],
        boardId: 'board-1',
        showLabels: false,
        storyReaderHref: (s: BoardItemView, bId: string) => `/boards/${bId}/read/${s.external_id}`,
        filterView: 'active',
        liveIds: new Set<string>(),
        selectedIdx: -1,
        busyStoryIds: new Set<string>(),
        onOpenStory: () => {},
        onStar: () => {},
        onQueue: () => {},
        onFinish: () => {},
        onUnfinish: () => {},
        onDismiss: () => {},
        onRestore: () => {},
      },
    });
    const [, boardWallMenu] = boardWall.body.split('role="menu"');
    expect(boardWallMenu).toContain('Mark finished');
    expect(boardWallMenu).toContain('Open discussion (12 comments)');
  });
});
