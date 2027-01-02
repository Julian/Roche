import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Board, CatalogEntry, Feed } from '../api/types';
import { confirmDialog } from '../stores/confirm.svelte';
import {
  confirmDiscardBeforeNavigate,
  createDiscardGuard,
  createEntryEditDraft,
  createFeedEditDraft,
  hasAnyUnsavedChanges,
  isBackdropPointerHit,
  isBoardSettingsDraftDirty,
  isCastPairingDraftDirty,
  isEntryEditDraftDirty,
  isFeedEditDraftDirty,
  isQuickLogDraftDirty,
  isQuickSaveUrlDraftDirty,
  isUploadDocumentDraftDirty,
  registerUnsavedSurface,
  shouldIgnoreEscapeKey,
} from './unsavedChanges';

afterEach(() => {
  confirmDialog.reset();
});

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-1',
    url: 'https://example.com/feed.xml',
    title: 'Example Feed',
    site_url: 'https://example.com',
    description: null,
    thumbnail_url: null,
    language: null,
    feed_type: 'rss',
    is_active: true,
    poll_interval: 60,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    created_at: '2026-01-01T00:00:00Z',
    unread_count: 0,
    consumed_count: 0,
    entry_count: 10,
    latest_entry_at: null,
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
    ...overrides,
  };
}

function makeEntry(overrides: Partial<CatalogEntry> = {}): CatalogEntry {
  return {
    id: 'entry-1',
    kind: 'book',
    title: 'The Elements of Typographic Style',
    creators: ['Robert Bringhurst'],
    published_at: '2004-05-01',
    release_year: 2004,
    summary: 'Classic typography handbook.',
    url: 'https://example.com/book',
    thumbnail_url: null,
    metadata: {},
    merged_into_id: null,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
    identifiers: [
      { scheme: 'isbn', value: '9780881792065' },
      { scheme: 'doi', value: '10.1234/typo' },
    ],
    ...overrides,
  };
}

describe('unsavedChanges helpers', () => {
  it('detects dirty and clean RSS/YouTube/Podcast feed edit drafts', () => {
    const rss = makeFeed();
    const rssDraft = createFeedEditDraft(rss);
    expect(isFeedEditDraftDirty(rss, rssDraft)).toBe(false);

    // Trimming-equivalent whitespace and leading zeros on poll_interval do not falsely mark dirty
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, title: '  Example Feed  ' })).toBe(false);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, poll_interval: '060' })).toBe(false);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, poll_interval: 60 })).toBe(false);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, url: 'example.com/feed.xml' })).toBe(false);

    // Core field edits mark dirty
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, title: 'Renamed' })).toBe(true);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, url: 'https://example.com/new.xml' })).toBe(
      true,
    );
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, poll_interval: '120' })).toBe(true);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, poll_interval: '' })).toBe(true);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, poll_interval: '60abc' })).toBe(true);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, feed_type: 'podcast' })).toBe(true);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, fetch_full_content: true })).toBe(true);
    expect(isFeedEditDraftDirty(rss, { ...rssDraft, show_in_inbox: false })).toBe(true);

    // Switching RSS -> Podcast, editing podcast draft, then switching back to RSS stays clean
    expect(
      isFeedEditDraftDirty(rss, {
        ...rssDraft,
        feed_type: 'rss',
        podcast: { ...rssDraft.podcast, skip_intro_secs: '45' },
      }),
    ).toBe(false);

    // YouTube shorts toggle
    const yt = makeFeed({ feed_type: 'youtube', include_shorts: false });
    const ytDraft = createFeedEditDraft(yt);
    expect(isFeedEditDraftDirty(yt, ytDraft)).toBe(false);
    expect(isFeedEditDraftDirty(yt, { ...ytDraft, include_shorts: true })).toBe(true);

    // Podcast-specific settings edits
    const pod = makeFeed({
      feed_type: 'podcast',
      custom_playback_speed: 1.5,
      skip_intro_secs: 30,
      include_filter: 'interview',
    });
    const podDraft = createFeedEditDraft(pod);
    expect(isFeedEditDraftDirty(pod, podDraft)).toBe(false);
    expect(
      isFeedEditDraftDirty(pod, {
        ...podDraft,
        podcast: { ...podDraft.podcast, custom_playback_speed: '1.75' },
      }),
    ).toBe(true);
    expect(
      isFeedEditDraftDirty(pod, {
        ...podDraft,
        podcast: { ...podDraft.podcast, skip_intro_secs: '45' },
      }),
    ).toBe(true);
    expect(
      isFeedEditDraftDirty(pod, {
        ...podDraft,
        podcast: { ...podDraft.podcast, exclude_filter: 'trailer' },
      }),
    ).toBe(true);
    expect(
      isFeedEditDraftDirty(pod, {
        ...podDraft,
        podcast: { ...podDraft.podcast, volume_boost: 'light_boost' },
      }),
    ).toBe(true);

    // Legacy feeds with out-of-range poll_interval (> 1440 or < 5) clamp into draft cleanly without
    // falsely flagging the form as dirty on open
    const legacyHigh = makeFeed({ poll_interval: 10080 });
    const legacyHighDraft = createFeedEditDraft(legacyHigh);
    expect(legacyHighDraft.poll_interval).toBe('1440');
    expect(isFeedEditDraftDirty(legacyHigh, legacyHighDraft)).toBe(false);
    expect(isFeedEditDraftDirty(legacyHigh, { ...legacyHighDraft, poll_interval: '60' })).toBe(
      true,
    );

    const legacyLow = makeFeed({ poll_interval: 2 });
    const legacyLowDraft = createFeedEditDraft(legacyLow);
    expect(legacyLowDraft.poll_interval).toBe('5');
    expect(isFeedEditDraftDirty(legacyLow, legacyLowDraft)).toBe(false);
    expect(isFeedEditDraftDirty(legacyLow, { ...legacyLowDraft, poll_interval: '15' })).toBe(true);
  });

  it('detects board settings edits with numeric poll_interval normalization', () => {
    const board: Pick<Board, 'title' | 'order_mode' | 'poll_interval'> = {
      title: 'Hacker News',
      order_mode: 'ranked',
      poll_interval: 30,
    };
    expect(
      isBoardSettingsDraftDirty(board, {
        title: 'Hacker News',
        orderMode: 'ranked',
        pollInterval: '30',
      }),
    ).toBe(false);
    expect(
      isBoardSettingsDraftDirty(board, {
        title: '  Hacker News  ',
        orderMode: 'ranked',
        pollInterval: '030',
      }),
    ).toBe(false);
    expect(
      isBoardSettingsDraftDirty(board, {
        title: 'HN Front',
        orderMode: 'ranked',
        pollInterval: '30',
      }),
    ).toBe(true);
    expect(
      isBoardSettingsDraftDirty(board, {
        title: 'Hacker News',
        orderMode: 'chronological',
        pollInterval: '30',
      }),
    ).toBe(true);
    expect(
      isBoardSettingsDraftDirty(board, {
        title: 'Hacker News',
        orderMode: 'ranked',
        pollInterval: 60,
      }),
    ).toBe(true);
  });

  it('detects entry edit drawer changes for standard entries, baselines, and artists', () => {
    const book = makeEntry();
    const clean = createEntryEditDraft(book);
    expect(isEntryEditDraftDirty(book, clean)).toBe(false);
    expect(isEntryEditDraftDirty(clean, clean)).toBe(false);
    // Equivalent CSV creator spacing and URL host casing stay clean
    expect(isEntryEditDraftDirty(clean, { ...clean, creators: ' Robert Bringhurst , ' })).toBe(
      false,
    );
    expect(isEntryEditDraftDirty(clean, { ...clean, url: 'example.com/book' })).toBe(false);
    // Numeric releaseYear bound from <input type="number"> stays clean when matching
    expect(isEntryEditDraftDirty(clean, { ...clean, releaseYear: 2004 })).toBe(false);

    expect(isEntryEditDraftDirty(book, { ...clean, title: 'Updated Title' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, kind: 'article' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, creators: 'R. Bringhurst' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, publishedDate: '2004-06-01' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, releaseYear: '2005' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, releaseYear: 2005 })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, summary: 'Edited summary' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, url: '' })).toBe(true);
    expect(
      isEntryEditDraftDirty(book, { ...clean, thumbnailUrl: 'https://cdn.example/cover.jpg' }),
    ).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, doi: '' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, arxiv: '2501.00001' })).toBe(true);
    expect(isEntryEditDraftDirty(book, { ...clean, isbn: '' })).toBe(true);

    // Zero release_year is preserved rather than treated as empty
    const yearZero = makeEntry({ release_year: 0 });
    expect(createEntryEditDraft(yearZero).releaseYear).toBe('0');

    const artist = makeEntry({
      kind: 'artist',
      title: 'Miles Davis',
      creators: [],
      published_at: null,
      release_year: null,
      summary: 'Trumpeter',
      url: null,
      identifiers: [],
    });
    expect(
      isEntryEditDraftDirty(artist, {
        kind: 'artist',
        title: 'Miles Davis',
        creators: 'ignored for artist',
        publishedDate: '',
        releaseYear: '',
        summary: 'Trumpeter',
        url: '',
        thumbnailUrl: '',
        doi: 'ignored',
        arxiv: '',
        isbn: '',
      }),
    ).toBe(false);
    expect(
      isEntryEditDraftDirty(artist, {
        kind: 'artist',
        title: 'Miles Davis',
        creators: '',
        publishedDate: '',
        releaseYear: '',
        summary: 'Jazz trumpeter & composer',
        url: '',
        thumbnailUrl: '',
        doi: '',
        arxiv: '',
        isbn: '',
      }),
    ).toBe(true);
    expect(
      isEntryEditDraftDirty(artist, {
        kind: 'artist',
        title: 'Miles Davis',
        creators: '',
        publishedDate: '',
        releaseYear: '',
        summary: 'Trumpeter',
        url: '',
        thumbnailUrl: 'https://cdn.example/artist.jpg',
        doi: '',
        arxiv: '',
        isbn: '',
      }),
    ).toBe(true);
  });

  it('detects quick log (including numeric year), quick save URL, and cast pairing drafts', () => {
    expect(
      isQuickLogDraftDirty({
        title: '',
        creators: '   ',
        releaseYear: null,
        identifier: '',
        notes: '',
      }),
    ).toBe(false);
    expect(
      isQuickLogDraftDirty({
        title: '',
        creators: '',
        releaseYear: 1959,
        identifier: '',
        notes: '',
      }),
    ).toBe(true);
    expect(
      isQuickLogDraftDirty({
        title: 'Kind of Blue',
        creators: '',
        releaseYear: '',
        identifier: '',
        notes: '',
      }),
    ).toBe(true);
    expect(
      isQuickLogDraftDirty({
        title: '',
        creators: '',
        releaseYear: '',
        identifier: '',
        notes: 'Great album',
      }),
    ).toBe(true);

    expect(isQuickSaveUrlDraftDirty({ url: '', title: '', tags: ' ' })).toBe(false);
    expect(isQuickSaveUrlDraftDirty({ url: 'https://example.org', title: '', tags: '' })).toBe(
      true,
    );
    expect(isQuickSaveUrlDraftDirty({ url: '', title: '', tags: 'systems' })).toBe(true);

    expect(isCastPairingDraftDirty({ pairingCode: '', deviceName: ' ' })).toBe(false);
    expect(isCastPairingDraftDirty({ pairingCode: '123 456', deviceName: '' })).toBe(true);
    expect(isCastPairingDraftDirty({ pairingCode: '', deviceName: 'Living Room' })).toBe(true);

    expect(isUploadDocumentDraftDirty({ hasFile: false, title: '', tags: ' ', kind: '' })).toBe(
      false,
    );
    expect(isUploadDocumentDraftDirty({ hasFile: true, title: '', tags: '', kind: '' })).toBe(true);
    expect(
      isUploadDocumentDraftDirty({ hasFile: false, title: 'Custom Title', tags: '', kind: '' }),
    ).toBe(true);
    expect(
      isUploadDocumentDraftDirty({ hasFile: false, title: '', tags: 'classics', kind: '' }),
    ).toBe(true);
    expect(isUploadDocumentDraftDirty({ hasFile: false, title: '', tags: '', kind: 'book' })).toBe(
      true,
    );
  });

  it('distinguishes dialog backdrop hits from inside/scrollbar clicks and guards Escape keys', () => {
    const dialog = {
      getBoundingClientRect: () => ({
        left: 100,
        right: 500,
        top: 80,
        bottom: 480,
      }),
    } as unknown as HTMLElement;

    // Outside bounding box -> backdrop hit
    expect(isBackdropPointerHit(dialog, { target: dialog, clientX: 50, clientY: 200 })).toBe(true);
    expect(isBackdropPointerHit(dialog, { target: dialog, clientX: 510, clientY: 200 })).toBe(true);
    expect(isBackdropPointerHit(dialog, { target: dialog, clientX: 300, clientY: 20 })).toBe(true);
    expect(isBackdropPointerHit(dialog, { target: dialog, clientX: 300, clientY: 500 })).toBe(true);

    // Inside bounding box (e.g. scrollbar or border on dialog) -> NOT a backdrop hit
    expect(isBackdropPointerHit(dialog, { target: dialog, clientX: 495, clientY: 200 })).toBe(
      false,
    );
    expect(isBackdropPointerHit(dialog, { target: dialog, clientX: 100, clientY: 80 })).toBe(false);

    // Child target -> NOT a backdrop hit even if coordinates were outside
    expect(
      isBackdropPointerHit(dialog, { target: {} as EventTarget, clientX: 10, clientY: 10 }),
    ).toBe(false);
    expect(isBackdropPointerHit(null, { target: dialog, clientX: 10, clientY: 10 })).toBe(false);

    // Escape key guard
    expect(
      shouldIgnoreEscapeKey({ key: 'Escape', defaultPrevented: false, isComposing: false }),
    ).toBe(false);
    expect(
      shouldIgnoreEscapeKey({ key: 'Enter', defaultPrevented: false, isComposing: false }),
    ).toBe(true);
    expect(
      shouldIgnoreEscapeKey({ key: 'Escape', defaultPrevented: true, isComposing: false }),
    ).toBe(true);
    expect(
      shouldIgnoreEscapeKey({ key: 'Escape', defaultPrevented: false, isComposing: true }),
    ).toBe(true);
    expect(
      shouldIgnoreEscapeKey({
        key: 'Escape',
        defaultPrevented: false,
        isComposing: false,
        keyCode: 229,
      }),
    ).toBe(true);
  });

  it('coordinates discard guards across clean, busy, keep-editing, discard, and re-entrant calls', async () => {
    let open = true;
    let dirty = false;
    let busy = false;
    const onConfirmDiscard = vi.fn(() => {
      open = false;
    });
    const onKeepEditing = vi.fn();

    const guard = createDiscardGuard({
      isOpen: () => open,
      isDirty: () => dirty,
      isBusy: () => busy,
      onConfirmDiscard,
      onKeepEditing,
    });

    // Clean closes immediately
    expect(await guard.requestClose()).toBe(true);
    expect(onConfirmDiscard).toHaveBeenCalledTimes(1);
    expect(confirmDialog.open).toBe(false);

    // Closed is a no-op
    expect(await guard.requestClose()).toBe(false);
    expect(onConfirmDiscard).toHaveBeenCalledTimes(1);

    // Busy blocks dismissal even when clean
    open = true;
    busy = true;
    expect(await guard.requestClose()).toBe(false);
    expect(onConfirmDiscard).toHaveBeenCalledTimes(1);

    // Dirty prompts; re-entrant call returns false; Keep Editing keeps open
    busy = false;
    dirty = true;
    const keepPromise = guard.requestClose();
    expect(guard.isConfirming()).toBe(true);
    expect(confirmDialog.open).toBe(true);
    expect(await guard.requestClose()).toBe(false);
    confirmDialog.cancel();
    expect(await keepPromise).toBe(false);
    expect(guard.isConfirming()).toBe(false);
    expect(onKeepEditing).toHaveBeenCalledTimes(1);
    expect(open).toBe(true);

    // Dirty + Discard confirms and closes
    const discardPromise = guard.requestClose();
    expect(confirmDialog.open).toBe(true);
    confirmDialog.accept();
    expect(await discardPromise).toBe(true);
    expect(onConfirmDiscard).toHaveBeenCalledTimes(2);
    expect(open).toBe(false);
  });

  it('tracks global unsaved surfaces and coordinates navigation discard confirmation', async () => {
    expect(hasAnyUnsavedChanges()).toBe(false);
    let dirty = false;
    const onDiscard = vi.fn(() => {
      dirty = false;
    });
    const unregister = registerUnsavedSurface(() => dirty, onDiscard);
    try {
      expect(hasAnyUnsavedChanges()).toBe(false);
      expect(await confirmDiscardBeforeNavigate()).toBe(true);

      dirty = true;
      expect(hasAnyUnsavedChanges()).toBe(true);

      // Cancel navigation keeps dirty state intact
      const cancelNav = confirmDiscardBeforeNavigate();
      expect(confirmDialog.open).toBe(true);
      confirmDialog.cancel();
      expect(await cancelNav).toBe(false);
      expect(onDiscard).not.toHaveBeenCalled();
      expect(dirty).toBe(true);

      // Confirm navigation invokes onDiscard and clears dirty state
      const acceptNav = confirmDiscardBeforeNavigate();
      expect(confirmDialog.open).toBe(true);
      confirmDialog.accept();
      expect(await acceptNav).toBe(true);
      expect(onDiscard).toHaveBeenCalledTimes(1);
      expect(dirty).toBe(false);
    } finally {
      unregister();
    }
    expect(hasAnyUnsavedChanges()).toBe(false);
  });
});
