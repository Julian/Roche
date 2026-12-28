import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
  AttachFoundInResponse,
  FoundInSource,
  ItemDetail,
  ItemLookupResponse,
  SaveItemResponse,
  UndoInlineQueueResponse,
} from '../api/types';
import {
  READER_LINK_HOVER_CLOSE_GRACE_MS,
  READER_LINK_HOVER_OPEN_DELAY_MS,
  ReaderLinksController,
  type ReaderLinksApi,
  type ReaderLinksOrigin,
  type ReaderLinksToastOptions,
  type ReaderLinksWindowLike,
} from './readerLinks.svelte';

interface FakeAnchor {
  href: string;
  textContent: string;
  isConnected: boolean;
  parentElement: { matches: (sel: string) => boolean };
  getAttribute: (name: string) => string | null;
  closest: (sel: string) => FakeAnchor | null;
  contains: (target: unknown) => boolean;
  getBoundingClientRect: () => DOMRect;
  focus: ReturnType<typeof vi.fn>;
}

interface FakeButton {
  disabled: boolean;
  getAttribute: (name: string) => string | null;
  closest: (sel: string) => null;
  focus: ReturnType<typeof vi.fn>;
}

function makeFakeButton(opts: { disabled?: boolean } = {}): FakeButton {
  return {
    disabled: Boolean(opts.disabled),
    getAttribute: () => null,
    closest: () => null,
    focus: vi.fn(),
  };
}

function makeFakeAnchor(
  rawHref: string,
  text: string,
  opts: { parentIsVideoEmbed?: boolean; rect?: Partial<DOMRect> } = {},
): FakeAnchor {
  const anchor: FakeAnchor = {
    href: rawHref,
    textContent: text,
    isConnected: true,
    parentElement: {
      matches: (sel: string) => Boolean(opts.parentIsVideoEmbed && sel === 'figure.video-embed'),
    },
    getAttribute: (name: string) => (name === 'href' ? rawHref : null),
    closest: (sel: string) => (sel === 'a[href]' ? anchor : null),
    contains: (target: unknown) => target === anchor,
    getBoundingClientRect: () =>
      ({
        top: 120,
        bottom: 142,
        left: 200,
        right: 340,
        width: 140,
        height: 22,
        x: 200,
        y: 120,
        toJSON: () => ({}),
        ...opts.rect,
      }) as DOMRect,
    focus: vi.fn(),
  };
  return anchor;
}

function makeFakeEventTarget(children: Array<FakeAnchor | FakeButton> = []) {
  const listeners = new Map<string, Set<EventListener>>();
  const el = {
    listeners,
    addEventListener(type: string, cb: EventListenerOrEventListenerObject) {
      let set = listeners.get(type);
      if (!set) {
        set = new Set();
        listeners.set(type, set);
      }
      set.add(cb as EventListener);
    },
    removeEventListener(type: string, cb: EventListenerOrEventListenerObject) {
      listeners.get(type)?.delete(cb as EventListener);
    },
    contains(target: unknown) {
      return target === el || children.includes(target as FakeAnchor | FakeButton);
    },
    querySelectorAll() {
      return children;
    },
    dispatch(type: string, event: Record<string, unknown>) {
      const ev = {
        defaultPrevented: false,
        preventDefault() {
          this.defaultPrevented = true;
        },
        stopPropagation: vi.fn(),
        stopImmediatePropagation: vi.fn(),
        ...event,
      };
      for (const cb of [...(listeners.get(type) ?? [])]) {
        cb(ev as unknown as Event);
      }
      return ev;
    },
  };
  return el;
}

function makeItemDetail(overrides: Partial<ItemDetail> = {}): ItemDetail {
  return {
    id: 'saved-1',
    entry_kind: 'article',
    feed_id: null,
    feed_url: null,
    feed_title: null,
    feed_thumbnail_url: null,
    feed_show_in_inbox: false,
    title: 'Fetched Real Title',
    url: 'https://example.org/linked-essay',
    author: null,
    published_at: null,
    created_at: '2026-12-28T10:00:00Z',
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
    tags: [],
    media: [],
    metadata: null,
    ...overrides,
  };
}

function makeSaveResponse(overrides: Partial<SaveItemResponse> = {}): SaveItemResponse {
  const detail = makeItemDetail(overrides);
  return {
    ...detail,
    title_plain: overrides.title_plain ?? detail.title,
    was_newly_inserted: overrides.was_newly_inserted ?? true,
  };
}

function makeLookup(overrides: Partial<ItemLookupResponse> = {}): ItemLookupResponse {
  return {
    found: false,
    queueable: true,
    canonical_url: 'https://example.org/linked-essay',
    entry_id: null,
    title: null,
    feed_title: null,
    entry_kind: null,
    content_type: null,
    in_queue: false,
    is_finished: false,
    is_dismissed: false,
    in_inbox: false,
    is_starred: false,
    found_in: [],
    ...overrides,
  };
}

function setupHarness(opts: {
  origin?: ReaderLinksOrigin;
  lookupImpl?: ReaderLinksApi['lookup'];
  saveImpl?: ReaderLinksApi['save'];
  attachImpl?: ReaderLinksApi['attachFoundIn'];
  undoQueueImpl?: NonNullable<ReaderLinksApi['undoQueue']>;
  addToQueueImpl?: NonNullable<ReaderLinksApi['addToQueue']>;
  removeFromQueueImpl?: NonNullable<ReaderLinksApi['removeFromQueue']>;
  copyText?: (text: string) => Promise<void>;
  getActiveElement?: () => Element | null;
  getNextFocusableAfter?: (anchor: HTMLElement, popoverEl: HTMLElement | null) => HTMLElement | null;
  onBeforeCast?: () => void;
} = {}) {
  const defaultOrigin: FoundInSource = {
    entry_id: 'article-cur',
    title: 'Current Article',
    url: 'https://source.example.org/current',
    source_name: 'Systems Blog',
  };
  const lookup = vi.fn<ReaderLinksApi['lookup']>(
    opts.lookupImpl ?? (async (url) => makeLookup({ canonical_url: url })),
  );
  const save = vi.fn<ReaderLinksApi['save']>(
    opts.saveImpl ??
      (async (body, foundIn) =>
        makeSaveResponse({
          url: body.url,
          metadata: foundIn ? { found_in: [foundIn] } : null,
        })),
  );
  const attachFoundIn = vi.fn<ReaderLinksApi['attachFoundIn']>(
    opts.attachImpl ??
      (async (id, body): Promise<AttachFoundInResponse> => ({
        detail: makeItemDetail({
          id,
          in_want_to_read: Boolean(body.add_to_queue) || id === 'queued-1',
        }),
        in_queue: Boolean(body.add_to_queue) || id === 'queued-1',
        found_in: [
          {
            entry_id: body.found_in.entry_id ?? null,
            target_entry_id: body.found_in.entry_id ?? null,
            title: body.found_in.title,
            url: body.found_in.url ?? null,
            source_name: body.found_in.source_name ?? null,
          },
        ],
      })),
  );
  const undoQueue = vi.fn<NonNullable<ReaderLinksApi['undoQueue']>>(
    opts.undoQueueImpl ??
      (async (_id, body): Promise<UndoInlineQueueResponse> => ({
        removed_from_queue: true,
        deleted_entry: Boolean(body.was_newly_inserted),
      })),
  );
  const addToQueue = vi.fn<NonNullable<ReaderLinksApi['addToQueue']>>(
    opts.addToQueueImpl ?? (async () => 'want:read'),
  );
  const removeFromQueue = vi.fn<NonNullable<ReaderLinksApi['removeFromQueue']>>(
    opts.removeFromQueueImpl ?? (async () => 'want:read'),
  );
  const notifyToast = vi.fn<(msg: string, opts?: ReaderLinksToastOptions) => void>();
  const onMutated = vi.fn();
  const onBeforeCast = vi.fn(opts.onBeforeCast ?? (() => {}));
  const copyText = vi.fn(opts.copyText ?? (async () => {}));
  const fakeWindow = makeFakeEventTarget();
  let clock = 10_000;

  const ctrl = new ReaderLinksController({
    getOrigin: () => opts.origin ?? { source: defaultOrigin, selfEntryIds: ['article-cur'] },
    getReturnTo: () => '/reader/article-cur?return_to=%2Fqueue',
    api: { lookup, save, attachFoundIn, undoQueue, addToQueue, removeFromQueue },
    notifyToast,
    onMutated,
    onBeforeCast,
    copyText,
    getPageLocation: () => ({
      origin: 'https://roche.example',
      pathname: '/reader/article-cur',
      search: '',
    }),
    getActiveElement: opts.getActiveElement,
    getNextFocusableAfter: opts.getNextFocusableAfter,
    now: () => clock,
    windowObj: fakeWindow as unknown as ReaderLinksWindowLike,
  });

  return {
    ctrl,
    lookup,
    save,
    attachFoundIn,
    undoQueue,
    addToQueue,
    removeFromQueue,
    notifyToast,
    onMutated,
    onBeforeCast,
    copyText,
    fakeWindow,
    advanceClock(ms: number) {
      clock += ms;
    },
    defaultOrigin,
  };
}

describe('ReaderLinksController', () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('ignores #anchor, mailto:, javascript:, and client-side self-links on hover, focus, and Alt+Click', () => {
    vi.useFakeTimers();
    const h = setupHarness();
    const hashAnchor = makeFakeAnchor('#section-2', 'Section 2');
    const mailtoAnchor = makeFakeAnchor('mailto:test@example.com', 'Email');
    const jsAnchor = makeFakeAnchor('javascript:alert(1)', 'Bad');
    const selfAnchor = makeFakeAnchor(
      'http://www.source.example.org/current/?utm_source=test#top',
      'Self',
    );
    const prose = makeFakeEventTarget([hashAnchor, mailtoAnchor, jsAnchor, selfAnchor]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:html');

    for (const anchor of [hashAnchor, mailtoAnchor, jsAnchor, selfAnchor]) {
      prose.dispatch('pointerover', { target: anchor, pointerType: 'mouse' });
      vi.advanceTimersByTime(READER_LINK_HOVER_OPEN_DELAY_MS + 50);
      expect(h.ctrl.activeMode).toBe('closed');

      prose.dispatch('focusin', { target: anchor });
      expect(h.ctrl.activeMode).toBe('closed');

      const clickEv = prose.dispatch('click', {
        target: anchor,
        altKey: true,
        ctrlKey: false,
        metaKey: false,
        shiftKey: false,
      });
      expect(clickEv.defaultPrevented).toBe(false);
    }

    expect(h.lookup).not.toHaveBeenCalled();
    expect(h.save).not.toHaveBeenCalled();
    unbind?.();
    h.ctrl.destroy();
  });

  it('handles hover open delay, close grace onto popover, session lookup cache, and Escape/scroll/outside dismiss', async () => {
    vi.useFakeTimers();
    const h = setupHarness({
      lookupImpl: async () => makeLookup({ found: false, queueable: true }),
    });
    const linkA = makeFakeAnchor('https://example.org/linked-essay', 'Great essay');
    const linkATracking = makeFakeAnchor(
      'https://www.example.org/linked-essay/?utm_source=newsletter',
      'Same essay again',
    );
    const popoverEl = makeFakeEventTarget();
    const prose = makeFakeEventTarget([linkA, linkATracking]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:1');
    h.ctrl.setPopoverEl(popoverEl as unknown as HTMLElement);

    // Hovering opens only after open delay
    prose.dispatch('pointerover', { target: linkA, pointerType: 'mouse' });
    vi.advanceTimersByTime(READER_LINK_HOVER_OPEN_DELAY_MS - 1);
    expect(h.ctrl.activeMode).toBe('closed');
    vi.advanceTimersByTime(1);
    expect(h.ctrl.activeMode).toBe('popover');
    expect(h.ctrl.activeHref).toBe('https://example.org/linked-essay');
    expect(h.lookup).toHaveBeenCalledTimes(1);

    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.ctrl.libraryState).toBe('not_in_library');

    // Leaving anchor starts close grace; entering popover cancels close so pill stays open
    prose.dispatch('pointerout', { target: linkA, relatedTarget: null, pointerType: 'mouse' });
    vi.advanceTimersByTime(READER_LINK_HOVER_CLOSE_GRACE_MS - 50);
    expect(h.ctrl.activeMode).toBe('popover');
    h.ctrl.handlePopoverPointerEnter();
    vi.advanceTimersByTime(READER_LINK_HOVER_CLOSE_GRACE_MS + 100);
    expect(h.ctrl.activeMode).toBe('popover');

    // Leaving popover closes after grace
    h.ctrl.handlePopoverPointerLeave({
      pointerType: 'mouse',
      relatedTarget: null,
    } as unknown as PointerEvent);
    vi.advanceTimersByTime(READER_LINK_HOVER_CLOSE_GRACE_MS);
    expect(h.ctrl.activeMode).toBe('closed');

    // Keyboard focus opens immediately and reuses session cache for tracking-param variant
    prose.dispatch('focusin', { target: linkATracking });
    expect(h.ctrl.activeMode).toBe('popover');
    expect(h.lookup).toHaveBeenCalledTimes(1);
    expect(h.ctrl.libraryState).toBe('not_in_library');

    // Escape dismisses popover and stops propagation so reader back shortcut does not fire
    const escEv = h.fakeWindow.dispatch('keydown', { key: 'Escape' });
    expect(escEv.defaultPrevented).toBe(true);
    expect(escEv.stopImmediatePropagation).toHaveBeenCalledTimes(1);
    expect(h.ctrl.activeMode).toBe('closed');

    // Window scroll dismisses popover
    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeMode).toBe('popover');
    h.fakeWindow.dispatch('scroll', {});
    expect(h.ctrl.activeMode).toBe('closed');

    // Outside pointerdown dismisses popover
    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeMode).toBe('popover');
    h.fakeWindow.dispatch('pointerdown', { target: {} });
    expect(h.ctrl.activeMode).toBe('closed');

    // Normal desktop left-click preserves default navigation and dismisses popover
    prose.dispatch('focusin', { target: linkA });
    const normalClick = prose.dispatch('click', {
      target: linkA,
      altKey: false,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(normalClick.defaultPrevented).toBe(false);
    expect(h.ctrl.activeMode).toBe('closed');

    unbind?.();
    h.ctrl.destroy();
  });

  it('preserves Link B open timer when Link A close-grace timer fires mid-transition', () => {
    vi.useFakeTimers();
    const h = setupHarness();
    const linkA = makeFakeAnchor('https://example.org/link-a', 'Link A');
    const linkB = makeFakeAnchor('https://example.org/link-b', 'Link B');
    const prose = makeFakeEventTarget([linkA, linkB]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:hover-ab');

    // Open popover on Link A
    prose.dispatch('pointerover', { target: linkA, pointerType: 'mouse' });
    vi.advanceTimersByTime(READER_LINK_HOVER_OPEN_DELAY_MS);
    expect(h.ctrl.activeMode).toBe('popover');
    expect(h.ctrl.activeHref).toBe('https://example.org/link-a');

    // Leave Link A -> close-grace (250ms) starts; 100ms later hover Link B -> open delay (200ms -> t=300ms) starts
    prose.dispatch('pointerout', { target: linkA, relatedTarget: null, pointerType: 'mouse' });
    vi.advanceTimersByTime(100);
    prose.dispatch('pointerover', { target: linkB, pointerType: 'mouse' });

    // At t=250ms, Link A close-grace fires, closing A's stale popover WITHOUT cancelling Link B's open timer
    vi.advanceTimersByTime(READER_LINK_HOVER_CLOSE_GRACE_MS - 100);
    expect(h.ctrl.activeMode).toBe('closed');

    // At t=300ms (50ms later), Link B's open timer fires and opens on Link B!
    vi.advanceTimersByTime(50);
    expect(h.ctrl.activeMode).toBe('popover');
    expect(h.ctrl.activeHref).toBe('https://example.org/link-b');

    unbind?.();
    h.ctrl.destroy();
  });

  it('ignores stale async lookup results when switching links before an earlier lookup resolves', async () => {
    let resolveA!: (value: ItemLookupResponse) => void;
    let resolveB!: (value: ItemLookupResponse) => void;
    const h = setupHarness({
      lookupImpl: (url) =>
        new Promise<ItemLookupResponse>((resolve) => {
          if (url.endsWith('/a')) resolveA = resolve;
          else resolveB = resolve;
        }),
    });
    const linkA = makeFakeAnchor('https://example.org/a', 'A');
    const linkB = makeFakeAnchor('https://example.org/b', 'B');
    const prose = makeFakeEventTarget([linkA, linkB]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:race');

    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeHref).toBe('https://example.org/a');
    expect(h.ctrl.lookupLoading).toBe(true);

    // Switch to B before A resolves
    prose.dispatch('focusin', { target: linkB });
    expect(h.ctrl.activeHref).toBe('https://example.org/b');

    // B resolves first -> queued
    resolveB(makeLookup({ found: true, entry_id: 'b-1', title: 'B Title', in_queue: true }));
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.ctrl.lookup?.entry_id).toBe('b-1');
    expect(h.ctrl.libraryState).toBe('in_queue');

    // Stale A resolves late (even ignoring abort) -> must NOT clobber B
    resolveA(makeLookup({ found: true, entry_id: 'a-1', title: 'A Title', is_finished: true }));
    await Promise.resolve();
    await Promise.resolve();
    expect(h.ctrl.activeHref).toBe('https://example.org/b');
    expect(h.ctrl.lookup?.entry_id).toBe('b-1');
    expect(h.ctrl.libraryState).toBe('in_queue');

    unbind?.();
    h.ctrl.destroy();
  });

  it('supports keyboard Tab into popover, Shift+Tab back, Tab past end, Escape without re-open loop, and sheet close without flashing popover', () => {
    let activeEl: unknown = null;
    const linkA = makeFakeAnchor('https://example.org/kbd-a', 'Link A');
    const nextEl = makeFakeAnchor('https://example.org/kbd-next', 'Next Link');
    const firstBtn = makeFakeButton();
    const lastBtn = makeFakeButton();
    const popoverEl = makeFakeEventTarget([firstBtn, lastBtn]);

    const h = setupHarness({
      getActiveElement: () => activeEl as Element | null,
      getNextFocusableAfter: () => nextEl as unknown as HTMLElement,
    });
    const prose = makeFakeEventTarget([linkA, nextEl]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:kbd');
    h.ctrl.setPopoverEl(popoverEl as unknown as HTMLElement);

    // 1. Focus Link A -> popover opens
    activeEl = linkA;
    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeMode).toBe('popover');

    // 2. Tab from Link A -> moves into firstBtn inside popover
    const tabIn = h.fakeWindow.dispatch('keydown', { key: 'Tab', shiftKey: false });
    expect(tabIn.defaultPrevented).toBe(true);
    expect(firstBtn.focus).toHaveBeenCalledTimes(1);

    // 3. Shift+Tab on firstBtn -> returns focus to Link A with preventScroll and suppresses re-trigger
    activeEl = firstBtn;
    const shiftTabBack = h.fakeWindow.dispatch('keydown', { key: 'Tab', shiftKey: true });
    expect(shiftTabBack.defaultPrevented).toBe(true);
    expect(linkA.focus).toHaveBeenCalledWith({ preventScroll: true });
    activeEl = linkA;
    prose.dispatch('focusin', { target: linkA });
    expect(h.lookup).toHaveBeenCalledTimes(1);

    // 4. Tab from lastBtn -> closes popover and moves focus to next focusable after Link A
    activeEl = lastBtn;
    const tabOut = h.fakeWindow.dispatch('keydown', { key: 'Tab', shiftKey: false });
    expect(tabOut.defaultPrevented).toBe(true);
    expect(h.ctrl.activeMode).toBe('closed');
    expect(nextEl.focus).toHaveBeenCalledTimes(1);

    // 5. Escape from inside popover -> restores focus to Link A with preventScroll and does NOT re-open popover
    activeEl = linkA;
    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeMode).toBe('popover');
    activeEl = firstBtn;
    const escEv = h.fakeWindow.dispatch('keydown', { key: 'Escape' });
    expect(escEv.defaultPrevented).toBe(true);
    expect(h.ctrl.activeMode).toBe('closed');
    expect(linkA.focus).toHaveBeenLastCalledWith({ preventScroll: true });
    // Simulated synchronous focusin triggered by linkA.focus() must NOT re-open popover!
    activeEl = linkA;
    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeMode).toBe('closed');

    // 6. Opening touch sheet and closing it suppresses restored focusin so hover popover never flashes
    prose.dispatch('pointerdown', { target: linkA, pointerType: 'touch' });
    prose.dispatch('click', {
      target: linkA,
      altKey: false,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(h.ctrl.activeMode).toBe('sheet');
    h.ctrl.close();
    expect(h.ctrl.activeMode).toBe('closed');
    // Simulated focus restoration from ModalDialog back to linkA
    prose.dispatch('focusin', { target: linkA });
    expect(h.ctrl.activeMode).toBe('closed');

    unbind?.();
    h.ctrl.destroy();
  });

  it('handles Alt+Click instant-queue for new URL, video URL, existing entry, already-in-queue, and cached/uncached non-queueable URLs', async () => {
    const newUrl = 'https://example.org/fresh-article';
    const ytUrl = 'https://youtu.be/dQw4w9WgXcQ';
    const inboxUrl = 'https://example.org/inbox-item';
    const queuedUrl = 'https://example.org/queued-item';
    const blockedUrl = 'https://example.org/blocked-private';

    const h = setupHarness({
      lookupImpl: async (url) => {
        if (url === inboxUrl) {
          return makeLookup({
            found: true,
            entry_id: 'inbox-1',
            title: 'Inbox Essay',
            in_inbox: true,
            in_queue: false,
          });
        }
        if (url === queuedUrl) {
          return makeLookup({
            found: true,
            entry_id: 'queued-1',
            title: 'Already Queued Essay',
            in_queue: true,
            found_in: [],
          });
        }
        if (url === blockedUrl) {
          return makeLookup({ found: false, queueable: false });
        }
        return makeLookup({ found: false, queueable: true, canonical_url: url });
      },
      saveImpl: async (body, foundIn) =>
        makeSaveResponse({
          id: body.url === ytUrl ? 'yt-saved-1' : 'art-saved-1',
          url: body.url,
          entry_kind: body.url === ytUrl ? 'video' : 'article',
          content_type: body.url === ytUrl ? 'video' : 'article',
          title: 'Server Enriched Title',
          metadata: foundIn ? { found_in: [foundIn] } : null,
        }),
    });

    const aNew = makeFakeAnchor(newUrl, 'click here');
    const aYt = makeFakeAnchor(ytUrl, 'Watch talk');
    const aInbox = makeFakeAnchor(inboxUrl, 'Inbox link');
    const aQueued = makeFakeAnchor(queuedUrl, 'Queued link');
    const aBlocked = makeFakeAnchor(blockedUrl, 'Blocked link');
    const prose = makeFakeEventTarget([aNew, aYt, aInbox, aQueued, aBlocked]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:2');

    // 1. New article URL -> saves with found_in (and NO anchor text title override), updates cache, provides Undo
    const ev1 = prose.dispatch('click', {
      target: aNew,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(ev1.defaultPrevented).toBe(true);
    await vi.waitFor(() => expect(h.save).toHaveBeenCalledTimes(1));
    expect(h.save).toHaveBeenCalledWith(
      { url: newUrl },
      expect.objectContaining({
        entry_id: 'article-cur',
        title: 'Current Article',
        url: 'https://source.example.org/current',
        source_name: 'Systems Blog',
      }),
    );
    expect(h.notifyToast).toHaveBeenCalledWith('Added to Queue', {
      onUndo: expect.any(Function),
    });
    expect(h.ctrl.peekCache(newUrl)?.in_queue).toBe(true);
    expect(h.onMutated).toHaveBeenCalledTimes(1);

    // 2. YouTube URL -> shows Video Queue toast with Undo
    prose.dispatch('click', {
      target: aYt,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    await vi.waitFor(() => expect(h.save).toHaveBeenCalledTimes(2));
    expect(h.notifyToast).toHaveBeenCalledWith('Added to Video Queue', {
      onUndo: expect.any(Function),
    });

    // 3. Existing inbox entry -> attaches found_in + add_to_queue: true
    prose.dispatch('click', {
      target: aInbox,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    await vi.waitFor(() => expect(h.attachFoundIn).toHaveBeenCalledTimes(1));
    expect(h.attachFoundIn).toHaveBeenCalledWith('inbox-1', {
      found_in: expect.objectContaining({ entry_id: 'article-cur' }),
      add_to_queue: true,
    });
    expect(h.ctrl.peekCache(inboxUrl)?.in_queue).toBe(true);

    // 4. Already in queue without origin -> attaches found_in with add_to_queue: false, then second Alt+Click reports Already in Queue
    prose.dispatch('click', {
      target: aQueued,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    await vi.waitFor(() => expect(h.attachFoundIn).toHaveBeenCalledTimes(2));
    expect(h.attachFoundIn).toHaveBeenLastCalledWith('queued-1', {
      found_in: expect.objectContaining({ entry_id: 'article-cur' }),
      add_to_queue: false,
    });
    expect(h.notifyToast).toHaveBeenCalledWith('Saved source link', undefined);

    prose.dispatch('click', {
      target: aQueued,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    await vi.waitFor(() => expect(h.notifyToast).toHaveBeenCalledWith('Already in Queue', undefined));
    expect(h.attachFoundIn).toHaveBeenCalledTimes(2);

    // 5. Uncached non-queueable URL -> prevents default, does not call save, shows error toast
    const blockedEv1 = prose.dispatch('click', {
      target: aBlocked,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(blockedEv1.defaultPrevented).toBe(true);
    await vi.waitFor(() =>
      expect(h.notifyToast).toHaveBeenCalledWith('This link cannot be queued.', { isError: true }),
    );
    expect(h.save).toHaveBeenCalledTimes(2);

    // 6. Cached non-queueable URL on repeat Alt+Click -> ALSO prevents default & shows error toast immediately
    const blockedEv2 = prose.dispatch('click', {
      target: aBlocked,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(blockedEv2.defaultPrevented).toBe(true);
    expect(blockedEv2.stopPropagation).toHaveBeenCalled();

    unbind?.();
    h.ctrl.destroy();
  });

  it('deduplicates concurrent mutations across popover and Alt+Click and aborts in-flight lookup before save', async () => {
    const lookupSignals: AbortSignal[] = [];
    let resolveSave!: (value: SaveItemResponse) => void;
    const targetUrl = 'https://example.org/concurrent-target';

    const h = setupHarness({
      lookupImpl: (_url, signal) =>
        new Promise<ItemLookupResponse>(() => {
          if (signal) lookupSignals.push(signal);
        }),
      saveImpl: () =>
        new Promise<SaveItemResponse>((resolve) => {
          resolveSave = resolve;
        }),
    });

    const anchor = makeFakeAnchor(targetUrl, 'Target');
    const prose = makeFakeEventTarget([anchor]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:concurrent');

    // Open popover -> lookup starts in-flight
    prose.dispatch('focusin', { target: anchor });
    expect(lookupSignals).toHaveLength(1);
    expect(lookupSignals[0]!.aborted).toBe(false);

    // Trigger queueCurrentLink -> immediately aborts slow lookup and marks mutation busy
    const p1 = h.ctrl.queueCurrentLink();
    expect(lookupSignals[0]!.aborted).toBe(true);
    expect(h.ctrl.actionBusy).toBe(true);

    // Second concurrent queueCurrentLink AND quickQueueLink on same URL are rejected while in-flight
    expect(await h.ctrl.queueCurrentLink()).toBe(false);
    expect(await h.ctrl.quickQueueLink(targetUrl)).toBe(false);
    expect(h.save).toHaveBeenCalledTimes(1);

    resolveSave(makeSaveResponse({ id: 'saved-conc', url: targetUrl }));
    expect(await p1).toBe(true);
    expect(h.ctrl.actionBusy).toBe(false);
    expect(h.ctrl.lookup?.in_queue).toBe(true);
    expect(h.ctrl.peekCache(targetUrl)?.in_queue).toBe(true);

    unbind?.();
    h.ctrl.destroy();
  });

  it('exposes lookup_error state, recovers via retryLookup(), handles mutation errors, and uses addToQueue when origin is unavailable', async () => {
    const targetUrl = 'https://example.org/retry-after-err';
    const existingNoOriginUrl = 'https://example.org/existing-no-origin';

    // 1. Lookup throws -> lookupError becomes true, libraryState is 'lookup_error', retryLookup() recovers cleanly
    let attempts = 0;
    const h1 = setupHarness({
      lookupImpl: async (url) => {
        attempts += 1;
        if (attempts === 1) {
          throw new Error('offline');
        }
        return makeLookup({
          found: true,
          entry_id: 'recovered-1',
          title: 'Recovered Essay',
          canonical_url: url,
          in_queue: true,
        });
      },
    });
    const anchor1 = makeFakeAnchor(targetUrl, 'Offline lookup');
    const prose1 = makeFakeEventTarget([anchor1]);
    const unbind1 = h1.ctrl.bindProse(prose1 as unknown as HTMLElement, 'art:err1');

    prose1.dispatch('focusin', { target: anchor1 });
    await vi.waitFor(() => expect(h1.ctrl.lookupLoading).toBe(false));
    expect(h1.ctrl.lookupError).toBe(true);
    expect(h1.ctrl.libraryState).toBe('lookup_error');
    expect(h1.lookup).toHaveBeenCalledTimes(1);

    h1.ctrl.retryLookup();
    await vi.waitFor(() => expect(h1.ctrl.lookupLoading).toBe(false));
    expect(h1.lookup).toHaveBeenCalledTimes(2);
    expect(h1.ctrl.lookupError).toBe(false);
    expect(h1.ctrl.libraryState).toBe('in_queue');
    expect(h1.ctrl.lookup?.entry_id).toBe('recovered-1');
    unbind1?.();
    h1.ctrl.destroy();

    // 2. Mutation throws -> shows error toast and resets actionBusy
    const h2 = setupHarness({
      saveImpl: async () => {
        throw new Error('boom');
      },
    });
    const anchor2 = makeFakeAnchor(targetUrl, 'Fail save');
    const prose2 = makeFakeEventTarget([anchor2]);
    const unbind2 = h2.ctrl.bindProse(prose2 as unknown as HTMLElement, 'art:err2');
    prose2.dispatch('focusin', { target: anchor2 });
    await vi.waitFor(() => expect(h2.ctrl.lookupLoading).toBe(false));
    expect(await h2.ctrl.queueCurrentLink()).toBe(false);
    expect(h2.notifyToast).toHaveBeenCalledWith('Unable to add link to Queue.', { isError: true });
    expect(h2.ctrl.actionBusy).toBe(false);
    unbind2?.();
    h2.ctrl.destroy();

    // 3. Existing library entry when origin is null -> calls addToQueue instead of re-saving via items.save
    const h3 = setupHarness({
      origin: { source: null },
      lookupImpl: async () =>
        makeLookup({
          found: true,
          entry_id: 'existing-77',
          title: 'Existing Entry',
          is_finished: true,
          in_queue: false,
        }),
    });
    const anchor3 = makeFakeAnchor(existingNoOriginUrl, 'Existing');
    const prose3 = makeFakeEventTarget([anchor3]);
    const unbind3 = h3.ctrl.bindProse(prose3 as unknown as HTMLElement, 'art:err3');
    prose3.dispatch('focusin', { target: anchor3 });
    await vi.waitFor(() => expect(h3.ctrl.lookupLoading).toBe(false));
    expect(await h3.ctrl.queueCurrentLink()).toBe(true);
    expect(h3.addToQueue).toHaveBeenCalledWith('existing-77', expect.objectContaining({ url: existingNoOriginUrl }));
    expect(h3.save).not.toHaveBeenCalled();
    expect(h3.ctrl.lookup?.in_queue).toBe(true);
    unbind3?.();
    h3.ctrl.destroy();
  });

  it('coexists cleanly with video-embed click handlers on figure.video-embed > a', async () => {
    const ytUrl = 'https://youtu.be/dQw4w9WgXcQ';
    const h = setupHarness({
      saveImpl: async (body, foundIn) =>
        makeSaveResponse({
          id: 'yt-1',
          url: body.url,
          entry_kind: 'video',
          content_type: 'video',
          metadata: foundIn ? { found_in: [foundIn] } : null,
        }),
    });
    const videoPoster = makeFakeAnchor(ytUrl, 'Watch talk', { parentIsVideoEmbed: true });
    const prose = makeFakeEventTarget([videoPoster]);

    // Simulate attachProseVideoEmbedHandlers attached first: intercepts unmodified left-click
    const videoEmbedTriggered = vi.fn();
    prose.addEventListener('click', (raw) => {
      const e = raw as MouseEvent;
      if (!e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey) {
        videoEmbedTriggered();
        e.preventDefault();
      }
    });

    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:embed');

    // Normal click: video embed handles and prevents default; readerLinks ignores defaultPrevented event
    const normalEv = prose.dispatch('click', {
      target: videoPoster,
      altKey: false,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(normalEv.defaultPrevented).toBe(true);
    expect(videoEmbedTriggered).toHaveBeenCalledTimes(1);
    expect(h.save).not.toHaveBeenCalled();

    // Alt+Click on video poster: video embed ignores altKey, readerLinks queues to Video Queue!
    const altEv = prose.dispatch('click', {
      target: videoPoster,
      altKey: true,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(altEv.defaultPrevented).toBe(true);
    expect(videoEmbedTriggered).toHaveBeenCalledTimes(1);
    await vi.waitFor(() => expect(h.save).toHaveBeenCalledTimes(1));
    expect(h.notifyToast).toHaveBeenCalledWith('Added to Video Queue', {
      onUndo: expect.any(Function),
    });

    unbind?.();
    h.ctrl.destroy();
  });

  it('supports Remove from Queue, cache/state updates, and Undo on Added to Queue toast', async () => {
    const queuedUrl = 'https://example.org/removable';
    const h = setupHarness({
      lookupImpl: async () =>
        makeLookup({
          found: true,
          entry_id: 'rem-1',
          title: 'Removable Essay',
          in_queue: true,
        }),
    });
    const anchor = makeFakeAnchor(queuedUrl, 'Removable');
    const prose = makeFakeEventTarget([anchor]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:rem');

    prose.dispatch('focusin', { target: anchor });
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.ctrl.libraryState).toBe('in_queue');

    // Remove from Queue flips state & cache to in_queue: false and offers Undo
    expect(await h.ctrl.removeCurrentLinkFromQueue()).toBe(true);
    expect(h.removeFromQueue).toHaveBeenCalledWith('rem-1', expect.objectContaining({ url: queuedUrl }));
    expect(h.ctrl.lookup?.in_queue).toBe(false);
    expect(h.ctrl.peekCache(queuedUrl)?.in_queue).toBe(false);
    expect(h.onMutated).toHaveBeenCalledTimes(1);
    expect(h.notifyToast).toHaveBeenCalledWith('Removed from Queue', {
      onUndo: expect.any(Function),
    });

    // Invoking Undo on Removed from Queue re-adds to queue and updates cache back to in_queue: true
    const removeUndo = h.notifyToast.mock.calls[0]?.[1]?.onUndo;
    await removeUndo?.();
    expect(h.addToQueue).toHaveBeenCalledWith('rem-1', expect.objectContaining({ url: queuedUrl }));
    expect(h.ctrl.lookup?.in_queue).toBe(true);
    expect(h.ctrl.peekCache(queuedUrl)?.in_queue).toBe(true);

    // Queueing a brand-new link exposes onUndo that calls undoQueue with was_newly_inserted: true
    // and resets cache to found: false when deleted_entry is true.
    const freshUrl = 'https://example.org/undo-fresh';
    h.lookup.mockResolvedValueOnce(
      makeLookup({ found: false, queueable: true, canonical_url: freshUrl }),
    );
    h.save.mockResolvedValueOnce(
      makeSaveResponse({ id: 'fresh-saved-1', url: freshUrl, was_newly_inserted: true }),
    );
    await h.ctrl.quickQueueLink(freshUrl);
    expect(h.ctrl.peekCache(freshUrl)?.in_queue).toBe(true);
    expect(h.ctrl.peekCache(freshUrl)?.found).toBe(true);
    const addedCall = h.notifyToast.mock.calls.find(([msg]) => msg === 'Added to Queue');
    await addedCall?.[1]?.onUndo?.();
    expect(h.undoQueue).toHaveBeenCalledWith('fresh-saved-1', { was_newly_inserted: true });
    expect(h.ctrl.peekCache(freshUrl)?.found).toBe(false);
    expect(h.ctrl.peekCache(freshUrl)?.in_queue).toBe(false);
    expect(h.ctrl.peekCache(freshUrl)?.entry_id).toBeNull();

    unbind?.();
    h.ctrl.destroy();
  });

  it('passes lookup canonical_url to save, clears lookup cache on clearCache(), and handles undoQueue deleted_entry false vs true', async () => {
    const rawYtUrl = 'https://youtu.be/dQw4w9WgXcQ?t=42';
    const canonicalYtUrl = 'https://www.youtube.com/watch?v=dQw4w9WgXcQ';
    const articleUrl = 'https://example.org/nav-cache-test';
    const touchedUrl = 'https://example.org/touched-undo';

    let navStatusFinished = false;
    const h = setupHarness({
      lookupImpl: async (url) => {
        if (url === rawYtUrl) {
          return makeLookup({
            found: false,
            queueable: true,
            canonical_url: canonicalYtUrl,
          });
        }
        if (url === articleUrl) {
          return makeLookup({
            found: true,
            entry_id: 'nav-1',
            title: 'Nav Test Essay',
            canonical_url: articleUrl,
            is_finished: navStatusFinished,
            in_queue: !navStatusFinished,
          });
        }
        return makeLookup({ found: false, queueable: true, canonical_url: url });
      },
      saveImpl: async (body, foundIn) =>
        makeSaveResponse({
          id: body.url === canonicalYtUrl ? 'yt-canon-1' : 'touched-1',
          url: body.url,
          entry_kind: body.url === canonicalYtUrl ? 'video' : 'article',
          content_type: body.url === canonicalYtUrl ? 'video' : 'article',
          was_newly_inserted: body.url === canonicalYtUrl,
          metadata: foundIn ? { found_in: [foundIn] } : null,
        }),
    });

    const aYt = makeFakeAnchor(rawYtUrl, 'Watch talk');
    const aNav = makeFakeAnchor(articleUrl, 'Nav essay');
    const aTouched = makeFakeAnchor(touchedUrl, 'Touched essay');
    const prose = makeFakeEventTarget([aYt, aNav, aTouched]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:canon-undo');

    // 1. Popover queueCurrentLink passes canonical_url (not raw shortened/timestamped href) to save
    prose.dispatch('focusin', { target: aYt });
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(await h.ctrl.queueCurrentLink()).toBe(true);
    expect(h.save).toHaveBeenCalledWith(
      { url: canonicalYtUrl },
      expect.objectContaining({ entry_id: 'article-cur' }),
    );
    expect(h.ctrl.libraryState).toBe('in_queue');

    // Undo while popover is still open with deleted_entry: true resets both cache AND active lookup to found: false
    const ytUndo = h.notifyToast.mock.calls.at(-1)?.[1]?.onUndo;
    h.undoQueue.mockResolvedValueOnce({ removed_from_queue: true, deleted_entry: true });
    await ytUndo?.();
    expect(h.undoQueue).toHaveBeenCalledWith('yt-canon-1', { was_newly_inserted: true });
    expect(h.ctrl.lookup?.found).toBe(false);
    expect(h.ctrl.libraryState).toBe('not_in_library');
    expect(h.ctrl.peekCache(rawYtUrl)?.found).toBe(false);
    expect(h.ctrl.peekCache(canonicalYtUrl)?.found).toBe(false);

    // 2. quickQueueLink also passes canonical_url to save
    h.ctrl.clearCache();
    await h.ctrl.quickQueueLink(rawYtUrl);
    expect(h.save).toHaveBeenLastCalledWith(
      { url: canonicalYtUrl },
      expect.objectContaining({ entry_id: 'article-cur' }),
    );

    // 3. Undo when deleted_entry is false (e.g. existing or user-touched entry) keeps found: true and flips in_queue: false
    prose.dispatch('focusin', { target: aTouched });
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(await h.ctrl.queueCurrentLink()).toBe(true);
    const touchedUndo = h.notifyToast.mock.calls.at(-1)?.[1]?.onUndo;
    h.undoQueue.mockResolvedValueOnce({ removed_from_queue: true, deleted_entry: false });
    await touchedUndo?.();
    expect(h.undoQueue).toHaveBeenLastCalledWith('touched-1', { was_newly_inserted: false });
    expect(h.ctrl.lookup?.found).toBe(true);
    expect(h.ctrl.lookup?.in_queue).toBe(false);
    expect(h.ctrl.peekCache(touchedUrl)?.found).toBe(true);
    expect(h.ctrl.peekCache(touchedUrl)?.in_queue).toBe(false);

    // 4. clearCache() forces a fresh lookup on re-focus after external mutation/navigation
    const lookupsBeforeNav = h.lookup.mock.calls.length;
    prose.dispatch('focusin', { target: aNav });
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.ctrl.libraryState).toBe('in_queue');
    expect(h.lookup.mock.calls.length).toBe(lookupsBeforeNav + 1);
    h.ctrl.close();

    // Without clearCache(), re-focusing hits cache without calling lookup again
    navStatusFinished = true;
    prose.dispatch('focusin', { target: aNav });
    expect(h.lookup.mock.calls.length).toBe(lookupsBeforeNav + 1);
    expect(h.ctrl.libraryState).toBe('in_queue');
    h.ctrl.close();

    // After clearCache(), re-focusing issues fresh lookup and sees updated finished status
    h.ctrl.clearCache();
    expect(h.ctrl.cachedLookupCount).toBe(0);
    prose.dispatch('focusin', { target: aNav });
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.lookup.mock.calls.length).toBe(lookupsBeforeNav + 2);
    expect(h.ctrl.libraryState).toBe('finished');

    unbind?.();
    h.ctrl.destroy();
  });

  it('aborts in-flight lookups on unmount/article change and cleans up all event listeners', () => {
    const signals: AbortSignal[] = [];
    const h = setupHarness({
      lookupImpl: (_url, signal) =>
        new Promise<ItemLookupResponse>(() => {
          if (signal) signals.push(signal);
        }),
    });
    const linkA = makeFakeAnchor('https://example.org/slow-lookup', 'Slow');
    const prose = makeFakeEventTarget([linkA]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:3');

    prose.dispatch('focusin', { target: linkA });
    expect(signals).toHaveLength(1);
    expect(signals[0]!.aborted).toBe(false);
    expect(h.fakeWindow.listeners.get('keydown')?.size).toBe(1);

    // Unbinding aborts in-flight lookup and removes prose + window listeners
    unbind?.();
    expect(signals[0]!.aborted).toBe(true);
    expect(h.ctrl.activeMode).toBe('closed');
    expect(prose.listeners.get('click')?.size ?? 0).toBe(0);
    expect(prose.listeners.get('pointerover')?.size ?? 0).toBe(0);
    expect(h.fakeWindow.listeners.get('keydown')?.size ?? 0).toBe(0);
    expect(h.fakeWindow.listeners.get('scroll')?.size ?? 0).toBe(0);
    expect(h.fakeWindow.listeners.get('pointerdown')?.size ?? 0).toBe(0);

    h.ctrl.destroy();
  });

  it('opens Link Action Sheet on touch tap, skips video-embed posters on touch, and detects server-resolved self-links', async () => {
    const h = setupHarness({
      lookupImpl: async (url) => {
        if (url === 'https://short.example/self-alias') {
          return makeLookup({
            found: true,
            entry_id: 'article-cur',
            title: 'Current Article',
            in_inbox: true,
          });
        }
        return makeLookup({ found: false, queueable: true, canonical_url: url });
      },
    });
    const touchLink = makeFakeAnchor('https://example.org/touch-target', 'Tap me');
    const videoPoster = makeFakeAnchor('https://youtu.be/dQw4w9WgXcQ', 'Play video', {
      parentIsVideoEmbed: true,
    });
    const selfAlias = makeFakeAnchor('https://short.example/self-alias', 'Self alias');
    const prose = makeFakeEventTarget([touchLink, videoPoster, selfAlias]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'art:4');

    // Touch tap opens sheet (and does not flash hover popover)
    prose.dispatch('pointerdown', { target: touchLink, pointerType: 'touch' });
    prose.dispatch('focusin', { target: touchLink });
    expect(h.ctrl.activeMode).toBe('closed');

    const tapEv = prose.dispatch('click', {
      target: touchLink,
      altKey: false,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(tapEv.defaultPrevented).toBe(true);
    expect(h.ctrl.activeMode).toBe('sheet');
    expect(h.ctrl.activeHref).toBe('https://example.org/touch-target');
    expect(h.ctrl.activeAnchorText).toBe('Tap me');
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.ctrl.libraryState).toBe('not_in_library');

    // Queueing from sheet saves and closes when closeOnSuccess=true
    const queuedOk = await h.ctrl.queueCurrentLink({ closeOnSuccess: true });
    expect(queuedOk).toBe(true);
    expect(h.ctrl.activeMode).toBe('closed');
    expect(h.ctrl.peekCache('https://example.org/touch-target')?.in_queue).toBe(true);

    // Touch tap on figure.video-embed poster anchor is NOT intercepted
    prose.dispatch('pointerdown', { target: videoPoster, pointerType: 'touch' });
    const posterClick = prose.dispatch('click', {
      target: videoPoster,
      altKey: false,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
    });
    expect(posterClick.defaultPrevented).toBe(false);
    expect(h.ctrl.activeMode).toBe('closed');

    // Server-resolved self-link flips to 'self' and blocks queueing
    prose.dispatch('focusin', { target: selfAlias });
    await vi.waitFor(() => expect(h.ctrl.lookupLoading).toBe(false));
    expect(h.ctrl.isSelfLink).toBe(true);
    expect(h.ctrl.libraryState).toBe('self');
    expect(await h.ctrl.queueCurrentLink()).toBe(false);

    // Copy action works and emits feedback
    const copiedOk = await h.ctrl.copyCurrentLink();
    expect(copiedOk).toBe(true);
    expect(h.copyText).toHaveBeenCalledWith('https://short.example/self-alias');
    expect(h.ctrl.copied).toBe(true);

    unbind?.();
    h.ctrl.destroy();
  });

  it('keeps popover open on focusout with null relatedTarget during actionBusy or while pointer is inside popover', async () => {
    vi.useFakeTimers();
    let resolveSave!: (value: SaveItemResponse) => void;
    const h = setupHarness({
      lookupImpl: async () => makeLookup({ found: false, queueable: true }),
      saveImpl: () =>
        new Promise<SaveItemResponse>((resolve) => {
          resolveSave = resolve;
        }),
    });
    const link = makeFakeAnchor('https://example.org/stay-open', 'Stay open');
    const prose = makeFakeEventTarget([link]);
    const unbind = h.ctrl.bindProse(prose as unknown as HTMLElement, 'doc:stay-open');

    prose.dispatch('pointerover', { target: link, pointerType: 'mouse' });
    await vi.advanceTimersByTimeAsync(READER_LINK_HOVER_OPEN_DELAY_MS);
    expect(h.ctrl.activeMode).toBe('popover');

    // Pointer enters popover; null-relatedTarget focusout (e.g. button swapped on click) stays open
    h.ctrl.handlePopoverPointerEnter();
    h.ctrl.handlePopoverFocusOut({ relatedTarget: null } as unknown as FocusEvent);
    expect(h.ctrl.activeMode).toBe('popover');

    // Even when pointer leaves popover, focusout while actionBusy stays open (keyboard Enter flow)
    h.ctrl.handlePopoverPointerLeave({
      pointerType: 'mouse',
      relatedTarget: null,
    } as unknown as PointerEvent);
    const savePromise = h.ctrl.queueCurrentLink();
    expect(h.ctrl.actionBusy).toBe(true);
    h.ctrl.handlePopoverFocusOut({ relatedTarget: null } as unknown as FocusEvent);
    expect(h.ctrl.activeMode).toBe('popover');

    resolveSave(
      makeSaveResponse({ id: 'saved-stay-open', url: 'https://example.org/stay-open' }),
    );
    await savePromise;
    expect(h.ctrl.activeMode).toBe('popover');
    expect(h.ctrl.libraryState).toBe('in_queue');

    // Focus moving to an external element outside popover/anchor still closes cleanly
    h.ctrl.handlePopoverFocusOut({
      relatedTarget: makeFakeAnchor('https://other.example', 'Outside'),
    } as unknown as FocusEvent);
    expect(h.ctrl.activeMode).toBe('closed');

    unbind?.();
    h.ctrl.destroy();
  });
});
