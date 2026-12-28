import { render } from 'svelte/server';
import { describe, expect, it } from 'vitest';
import type {
  CatalogEntry,
  Item,
  ItemLookupResponse,
  ItemReaderPayload,
  RankedEntryRow,
  ReaderFoundInLink,
} from '../lib/api/types';
import { modals } from '../lib/stores/modals.svelte';
import { ReaderController } from '../lib/utils/readerController.svelte';
import { ReaderDwellController } from '../lib/utils/readerDwell.svelte';
import { ReaderLinksController } from '../lib/utils/readerLinks.svelte';
import InProgressCatalogRow from './InProgressCatalogRow.svelte';
import ItemRow from './ItemRow.svelte';
import ReaderItemHeader from './reader/ReaderItemHeader.svelte';
import ReaderLinkPopover from './reader/ReaderLinkPopover.svelte';
import ReaderLinkSheet from './reader/ReaderLinkSheet.svelte';
import WantQueueRow from './WantQueueRow.svelte';

function makeReaderPayload(foundIn: ReaderFoundInLink[]): ItemReaderPayload {
  return {
    detail: {
      id: 'item-target',
      entry_kind: 'article',
      feed_id: null,
      feed_url: null,
      feed_title: null,
      feed_thumbnail_url: null,
      feed_show_in_inbox: false,
      title: 'Target Essay',
      url: 'https://example.org/target-essay',
      author: 'Ada Lovelace',
      published_at: '2026-12-20T00:00:00Z',
      created_at: '2026-12-28T00:00:00Z',
      summary: null,
      content_html: '<p>Hello world</p>',
      thumbnail_url: null,
      audio_url: null,
      video_url: null,
      content_type: 'article',
      status: 'unread',
      inbox_state: 'none',
      in_want_to_read: true,
      is_favorite: false,
      is_finished: false,
      read_at: null,
      read_progress: 0,
      interaction_updated_at: null,
      thumbnail_media_id: null,
      duration: null,
      tag_names: [],
      discussions: [],
      linked_count: 0,
      has_linked_audio: false,
      has_linked_video: false,
      is_rebroadcast: false,
      is_updated_rebroadcast: false,
      rebroadcast_edition_count: 0,
      tags: [],
      media: [],
      metadata: null,
    },
    feed: null,
    feed_title_plain: null,
    title_html: 'Target Essay',
    title_plain: 'Target Essay',
    favicon_candidates: [],
    summary_html: null,
    content_html: '<p>Hello world</p>',
    reading_minutes: 6,
    triage_state: 'new',
    is_consumed: false,
    can_rank: false,
    rank_slug: null,
    rank_entry_id: null,
    entry_release_year: null,
    pdf_media_id: null,
    video_media_id: null,
    audio_media_id: null,
    video_url: null,
    metadata: null,
    fetch_error: null,
    chapters: [],
    pdf_mode: null,
    pdf_unextracted: false,
    discussions: [],
    found_in: foundIn,
    linked_sources: [],
    audio_source: null,
    video_source: null,
    group_progress: 0,
    rebroadcast: null,
    standalone_rebroadcast: null,
  };
}

function makeQueueRow(): RankedEntryRow {
  const entry: CatalogEntry = {
    id: 'entry-q1',
    kind: 'article',
    title: 'Queued Systems Essay',
    creators: ['Dan Luu'],
    url: 'https://example.org/queued-essay',
    published_at: '2026-12-20T00:00:00Z',
    release_year: 2026,
    summary: null,
    thumbnail_url: null,
    metadata: {},
    identifiers: [],
    merged_into_id: null,
    created_at: '2026-12-28T00:00:00Z',
    updated_at: '2026-12-28T00:00:00Z',
  };
  return {
    rank: 1,
    entry,
    score: { mean: 1500, variance: 50 },
    tier: null,
    bar_pct: 50,
    added_at: '2026-12-28T00:00:00Z',
    is_unranked: true,
  };
}

function makeCompactItem(): Item {
  return {
    id: 'wtr-1',
    entry_kind: 'article',
    feed_id: null,
    feed_url: null,
    feed_title: null,
    feed_thumbnail_url: null,
    feed_show_in_inbox: false,
    title: 'Queued Home Item',
    url: 'https://example.org/home-queued',
    author: null,
    published_at: '2026-12-25T00:00:00Z',
    created_at: '2026-12-28T00:00:00Z',
    summary: null,
    content_html: null,
    thumbnail_url: null,
    audio_url: null,
    video_url: null,
    content_type: 'article',
    status: 'unread',
    inbox_state: 'none',
    in_want_to_read: true,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
  };
}

describe('Found In provenance rendering', () => {
  it('renders ReaderItemHeader Found in chips for internal, external, plain, and unsafe-URL sources', () => {
    const data = makeReaderPayload([
      {
        entry_id: 'src-live',
        target_entry_id: 'src-live',
        title: 'Origin Internal Essay',
        url: 'https://origin.example/internal',
        source_name: 'Origin Feed',
      },
      {
        entry_id: null,
        target_entry_id: null,
        title: 'Unpromoted Board Post',
        url: 'https://news.example/board-post',
        source_name: 'Hacker News',
      },
      {
        entry_id: 'src-deleted',
        target_entry_id: null,
        title: 'Deleted Local PDF',
        url: null,
      },
      {
        entry_id: 'src-unsafe',
        target_entry_id: null,
        title: 'Unsafe Source',
        url: 'javascript:alert(1)',
      },
    ]);

    const ctrl = new ReaderController();
    ctrl.data = data;
    const reader = new ReaderDwellController({
      showProseTools: () => true,
      canAutoTrackScroll: () => true,
      hasDwellContent: () => true,
      onAutoFinish: () => {},
      onStar: () => {},
      onQueue: () => {},
      onDismiss: () => {},
      onBack: () => {},
    });

    const { body } = render(ReaderItemHeader, {
      props: {
        data,
        ctrl,
        reader,
        showProseTools: true,
        hasVisibleToc: false,
        currentPath: '/reader/item-target?return_to=%2Fqueue',
        audio: { isPlaying: false, inQueue: false, onPlay: () => {} },
        cast: { canCastYouTube: false, activeTvDeviceName: null, onVideoLinkClick: () => {} },
        onOpenLinkModal: () => {},
      },
    });

    // Internal link uses /reader/{target_entry_id}?return_to=...
    expect(body).toContain(
      'href="/reader/src-live?return_to=%2Freader%2Fitem-target%3Freturn_to%3D%252Fqueue"',
    );
    expect(body).toContain('Origin Internal Essay');

    // External fallback uses safe URL with target="_blank" and ↗
    expect(body).toContain('href="https://news.example/board-post"');
    expect(body).toContain('target="_blank"');
    expect(body).toContain('rel="noopener noreferrer"');
    expect(body).toContain('Unpromoted Board Post');

    // Deleted source without URL and unsafe URL fall back to plain <span> without javascript:
    expect(body).toContain('Deleted Local PDF');
    expect(body).toContain('Unsafe Source');
    expect(body).not.toContain('javascript:');
    expect(body).toMatch(/<span class="reader-found-in-chip\b[^"]*"[^>]*>[\s\S]*?Deleted Local PDF/);
    expect(body).toMatch(/<span class="reader-found-in-chip\b[^"]*"[^>]*>[\s\S]*?Unsafe Source/);
  });

  it('renders WantQueueRow and compact ItemRow provenance cues with +N suffix and safe fallbacks', () => {
    const baseRowProps = {
      row: makeQueueRow(),
      index: 0,
      sort: 'added_desc' as const,
      showPriorityRank: false,
      artistLinks: {},
      isReader: true,
      returnTo: '/queue',
      durationSeconds: null,
      inProgressFraction: 0,
      finishedTarget: null,
      busy: false,
      onComplete: () => {},
      onRemove: () => {},
    };

    // Multi-source internal link with +2 suffix
    const multi = render(WantQueueRow, {
      props: {
        ...baseRowProps,
        foundInLinks: [
          {
            entry_id: 's1',
            target_entry_id: 's1',
            title: 'First Referring Essay',
            url: 'https://example.org/s1',
          },
          {
            entry_id: 's2',
            target_entry_id: 's2',
            title: 'Second Referring Essay',
            url: 'https://example.org/s2',
          },
          {
            entry_id: null,
            target_entry_id: null,
            title: 'Third External Story',
            url: 'https://example.org/s3',
          },
        ],
      },
    });
    expect(multi.body).toContain('via');
    expect(multi.body).toContain('href="/reader/s1?return_to=%2Fqueue"');
    expect(multi.body).toContain('First Referring Essay');
    expect(multi.body).toContain('+2');

    // External fallback
    const ext = render(WantQueueRow, {
      props: {
        ...baseRowProps,
        foundInLinks: [
          {
            entry_id: null,
            target_entry_id: null,
            title: 'External Board Link',
            url: 'https://board.example/story',
          },
        ],
      },
    });
    expect(ext.body).toContain('href="https://board.example/story"');
    expect(ext.body).toContain('target="_blank"');
    expect(ext.body).toContain('↗');
    expect(ext.body).not.toContain('+1');

    // Unsafe URL rejected -> plain text only
    const unsafe = render(WantQueueRow, {
      props: {
        ...baseRowProps,
        foundInLinks: [
          {
            entry_id: null,
            target_entry_id: null,
            title: 'Blocked Source',
            url: 'javascript:evil()',
          },
        ],
      },
    });
    expect(unsafe.body).toContain('Blocked Source');
    expect(unsafe.body).not.toContain('javascript:');
    expect(unsafe.body).toContain('found-in-cue-text');

    // Compact Home Rail ItemRow renders subtle via cue
    const compactHomeRow = render(ItemRow, {
      props: {
        item: makeCompactItem(),
        variant: 'compact',
        returnTo: '/',
        foundInLinks: [
          {
            entry_id: 'home-src',
            target_entry_id: 'home-src',
            title: 'Home Source Essay',
            url: 'https://example.org/home-src',
          },
        ],
      },
    });
    expect(compactHomeRow.body).toMatch(/class="found-in-cue\b[^"]*\bis-compact"/);
    expect(compactHomeRow.body).toContain('href="/reader/home-src?return_to=%2F"');
    expect(compactHomeRow.body).toContain('Home Source Essay');

    // InProgressCatalogRow renders provenance cue in byline
    const inProgressCatalog = render(InProgressCatalogRow, {
      props: {
        entry: makeQueueRow().entry,
        ts: '2026-12-27T00:00:00Z',
        returnTo: '/queue',
        foundInLinks: [
          {
            entry_id: 'cat-src',
            target_entry_id: 'cat-src',
            title: 'Catalog Referring Essay',
            url: 'https://example.org/cat-src',
          },
        ],
      },
    });
    expect(inProgressCatalog.body).toContain('href="/reader/cat-src?return_to=%2Fqueue"');
    expect(inProgressCatalog.body).toContain('Catalog Referring Essay');
  });

  it('renders ReaderLinkPopover and ReaderLinkSheet states cleanly and integrates with modals store', () => {
    const makeCtrlWithState = (
      mode: 'popover' | 'sheet',
      href: string,
      lookup: ItemLookupResponse | null,
    ) => {
      const ctrl = new ReaderLinksController({
        getOrigin: () => ({
          source: {
            entry_id: 'cur-1',
            title: 'Current Article',
            url: 'https://source.example/cur',
          },
          selfEntryIds: ['cur-1'],
        }),
        getReturnTo: () => '/reader/cur-1',
      });
      ctrl.activeMode = mode;
      ctrl.activeHref = href;
      ctrl.activeAnchorText = 'Referenced link';
      ctrl.activeRect = { top: 100, bottom: 120, left: 80, right: 200, width: 120, height: 20 };
      ctrl.lookup = lookup;
      return ctrl;
    };

    // 1. Not in library -> Video link shows + Video Queue + Copy
    const videoPop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'https://youtu.be/dQw4w9WgXcQ', {
          found: false,
          queueable: true,
          in_queue: false,
          is_finished: false,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
        }),
      },
    });
    expect(videoPop.body).toContain('role="group"');
    expect(videoPop.body).not.toContain('role="region"');
    expect(videoPop.body).toContain('+ Video Queue');
    expect(videoPop.body).toContain('Copy');

    // 2. Already in Queue without current origin -> ✓ In Queue, Open in Reader, + Note found here
    const inQueuePop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'https://example.org/queued', {
          found: true,
          queueable: true,
          entry_id: 'q-42',
          title: 'Queued Essay',
          in_queue: true,
          is_finished: false,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
          found_in: [],
        }),
      },
    });
    expect(inQueuePop.body).toContain('✓ In Queue');
    expect(inQueuePop.body).toContain('href="/reader/q-42?return_to=%2Freader%2Fcur-1"');
    expect(inQueuePop.body).toContain('+ Note found here');
    expect(inQueuePop.body).toContain('aria-label="Remove from Queue"');

    // 2b. Already in Queue WITH current origin already recorded -> hides + Note found here
    const inQueueWithOriginPop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'https://example.org/queued-already', {
          found: true,
          queueable: true,
          entry_id: 'q-43',
          title: 'Queued Essay 2',
          in_queue: true,
          is_finished: false,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
          found_in: [{ entry_id: 'cur-1', title: 'Current Article' }],
        }),
      },
    });
    expect(inQueueWithOriginPop.body).toContain('✓ In Queue');
    expect(inQueueWithOriginPop.body).toContain('Open in Reader');
    expect(inQueueWithOriginPop.body).not.toContain('+ Note found here');

    // 2c. In Inbox & Dismissed -> status badge + Queue + Open in Reader
    const inboxPop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'https://example.org/inbox', {
          found: true,
          queueable: true,
          entry_id: 'in-1',
          title: 'Inbox Essay',
          in_queue: false,
          is_finished: false,
          is_dismissed: false,
          in_inbox: true,
          is_starred: false,
        }),
      },
    });
    expect(inboxPop.body).toContain('In Inbox');
    expect(inboxPop.body).toContain('+ Queue');
    expect(inboxPop.body).toContain('Open in Reader');

    const dismissedPop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'https://example.org/dismissed', {
          found: true,
          queueable: true,
          entry_id: 'dis-1',
          title: 'Dismissed Essay',
          in_queue: false,
          is_finished: false,
          is_dismissed: true,
          in_inbox: false,
          is_starred: false,
        }),
      },
    });
    expect(dismissedPop.body).toContain('Dismissed');
    expect(dismissedPop.body).toContain('+ Queue');
    expect(dismissedPop.body).toContain('Open in Reader');

    // 3. Finished -> ✓ Finished, Open in Reader, + Re-queue
    const finishedPop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'https://example.org/done', {
          found: true,
          queueable: true,
          entry_id: 'f-9',
          title: 'Finished Essay',
          in_queue: false,
          is_finished: true,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
        }),
      },
    });
    expect(finishedPop.body).toContain('✓ Finished');
    expect(finishedPop.body).toContain('Open in Reader');
    expect(finishedPop.body).toContain('+ Re-queue');

    // 4. Non-queueable -> Copy only
    const nonQueueablePop = render(ReaderLinkPopover, {
      props: {
        links: makeCtrlWithState('popover', 'http://127.0.0.1/private', {
          found: false,
          queueable: false,
          in_queue: false,
          is_finished: false,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
        }),
      },
    });
    expect(nonQueueablePop.body).toContain('Copy');
    expect(nonQueueablePop.body).not.toContain('+ Queue');

    // 4b. Lookup error -> shows error cue + Retry + Copy (never silently shows + Queue)
    const errorPopCtrl = makeCtrlWithState('popover', 'https://example.org/flaky', null);
    errorPopCtrl.lookupError = true;
    const errorPop = render(ReaderLinkPopover, { props: { links: errorPopCtrl } });
    expect(errorPop.body).toContain('Lookup failed');
    expect(errorPop.body).toContain('Retry');
    expect(errorPop.body).toContain('Copy');
    expect(errorPop.body).not.toContain('+ Queue');
    expect(errorPop.body).not.toContain('+ Video Queue');

    // 5. Touch Link Action Sheet renders accessible modal dialog with actions
    const sheet = render(ReaderLinkSheet, {
      props: {
        links: makeCtrlWithState('sheet', 'https://example.org/new-link', {
          found: false,
          queueable: true,
          in_queue: false,
          is_finished: false,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
        }),
      },
    });
    expect(sheet.body).toContain('<dialog');
    expect(sheet.body).toContain('aria-modal="true"');
    expect(sheet.body).toContain('Referenced link');
    expect(sheet.body).toContain('https://example.org/new-link');
    expect(sheet.body).toContain('Add to Queue');
    expect(sheet.body).toContain('Open Link ↗');
    expect(sheet.body).toContain('Copy Link');

    // 5b. Sheet for in-queue link shows Open in Reader and Note "Found in this article"
    const queuedSheet = render(ReaderLinkSheet, {
      props: {
        links: makeCtrlWithState('sheet', 'https://example.org/in-q', {
          found: true,
          queueable: true,
          entry_id: 'q-99',
          title: 'Known Queued Title',
          feed_title: 'Systems Digest',
          in_queue: true,
          is_finished: false,
          is_dismissed: false,
          in_inbox: false,
          is_starred: false,
          found_in: [],
        }),
      },
    });
    expect(queuedSheet.body).toContain('✓ In Queue');
    expect(queuedSheet.body).toContain('Known Queued Title');
    expect(queuedSheet.body).toContain('Systems Digest');
    expect(queuedSheet.body).toContain('Open in Reader');
    expect(queuedSheet.body).toContain('Note “Found in this article”');
    expect(queuedSheet.body).toContain('Remove from Queue');

    // 5b-loading. Sheet while loading renders stable disabled primary placeholder button
    const loadingCtrl = makeCtrlWithState('sheet', 'https://example.org/pending', null);
    loadingCtrl.lookupLoading = true;
    const loadingSheet = render(ReaderLinkSheet, { props: { links: loadingCtrl } });
    expect(loadingSheet.body).toContain('aria-busy="true"');
    expect(loadingSheet.body).toContain('Checking library…');

    // 5b-error. Sheet on lookup error renders error badge + Retry + Open Link + Copy Link (not Add to Queue)
    const errorSheetCtrl = makeCtrlWithState('sheet', 'https://example.org/flaky-sheet', null);
    errorSheetCtrl.lookupError = true;
    const errorSheet = render(ReaderLinkSheet, { props: { links: errorSheetCtrl } });
    expect(errorSheet.body).toContain('Could not check library');
    expect(errorSheet.body).toContain('Retry');
    expect(errorSheet.body).toContain('Open Link ↗');
    expect(errorSheet.body).toContain('Copy Link');
    expect(errorSheet.body).not.toContain('Add to Queue');
    expect(errorSheet.body).not.toContain('Add to Video Queue');

    // 5c. Sheet for self-link never shows Add to Queue
    const selfSheet = render(ReaderLinkSheet, {
      props: {
        links: makeCtrlWithState('sheet', 'https://source.example/cur', null),
      },
    });
    expect(selfSheet.body).toContain('Current article');
    expect(selfSheet.body).not.toContain('Add to Queue');

    // 6. Modals store tracks readerLinkSheetOpen in anyOpen
    expect(modals.anyOpen).toBe(false);
    modals.setReaderLinkSheetOpen(true);
    expect(modals.anyOpen).toBe(true);
    modals.setReaderLinkSheetOpen(false);
    expect(modals.anyOpen).toBe(false);
  });
});
