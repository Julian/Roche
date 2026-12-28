import { onDestroy, untrack } from 'svelte';
import { apiErrorMessage } from '../api/client';
import { endpoints } from '../api/endpoints';
import type {
  AttachFoundInRequest,
  AttachFoundInResponse,
  FoundInSource,
  ItemLookupResponse,
  SaveItemRequest,
  SaveItemResponse,
  UndoInlineQueueRequest,
  UndoInlineQueueResponse,
} from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
import { router } from '../router.svelte';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import {
  buildReaderHref,
  extractProseAnchorHref,
  hasOriginInFoundIn,
  isQueueableVideoHref,
  isSelfReferenceLookup,
  isSelfReferenceUrl,
  isVideoEmbedPosterAnchor,
  normalizeComparableUrl,
  sanitizeFoundInOrigin,
  type PageLocationLike,
} from './foundIn';
import { safeHttpHref } from './urlSecurity';
import {
  addItemToQueue,
  extractYouTubeVideoId,
  isVideoItem,
  removeItemFromQueue,
  type VideoLikeItem,
} from './video';

export const READER_LINK_HOVER_OPEN_DELAY_MS = 200;
export const READER_LINK_HOVER_CLOSE_GRACE_MS = 250;
const TOUCH_TAP_MAX_AGE_MS = 1_500;
const COPY_FEEDBACK_MS = 1_500;
const MAX_LOOKUP_CACHE_SIZE = 200;

const FOCUSABLE_SELECTOR =
  'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

export type ReaderLinkOverlayMode = 'closed' | 'popover' | 'sheet';

export type ReaderLinkLibraryState =
  | 'loading'
  | 'lookup_error'
  | 'self'
  | 'non_queueable'
  | 'in_queue'
  | 'finished'
  | 'in_inbox'
  | 'dismissed'
  | 'existing_other'
  | 'not_in_library';

export interface ReaderLinksOrigin {
  source: FoundInSource | null;
  selfEntryIds?: readonly string[];
  selfUrls?: readonly (string | null | undefined)[];
}

export interface ReaderLinksApi {
  lookup(url: string, signal?: AbortSignal): Promise<ItemLookupResponse>;
  save(body: SaveItemRequest, foundIn?: FoundInSource | null): Promise<SaveItemResponse>;
  attachFoundIn(id: string, body: AttachFoundInRequest): Promise<AttachFoundInResponse>;
  undoQueue?: (id: string, body: UndoInlineQueueRequest) => Promise<UndoInlineQueueResponse>;
  addToQueue?: (itemId: string, item: VideoLikeItem | null | undefined) => Promise<string>;
  removeFromQueue?: (itemId: string, item: VideoLikeItem | null | undefined) => Promise<string>;
}

export interface AnchorRectLike {
  top: number;
  bottom: number;
  left: number;
  right: number;
  width: number;
  height: number;
}

export interface ReaderLinksWindowLike {
  addEventListener(
    type: string,
    listener: EventListenerOrEventListenerObject,
    options?: boolean | AddEventListenerOptions,
  ): void;
  removeEventListener(
    type: string,
    listener: EventListenerOrEventListenerObject,
    options?: boolean | EventListenerOptions,
  ): void;
}

export interface ReaderLinksToastOptions {
  isError?: boolean;
  undoLabel?: string;
  onUndo?: () => void | Promise<void>;
}

export interface ReaderLinksOptions {
  getOrigin: () => ReaderLinksOrigin;
  getReturnTo?: () => string;
  onMutated?: () => void;
  onBeforeCast?: () => void;
  api?: ReaderLinksApi;
  notifyToast?: (message: string, opts?: ReaderLinksToastOptions) => void;
  copyText?: (text: string) => Promise<void>;
  getPageLocation?: () => PageLocationLike | null;
  getActiveElement?: () => Element | null;
  getNextFocusableAfter?: (
    anchor: HTMLElement,
    popoverEl: HTMLElement | null,
  ) => HTMLElement | null;
  now?: () => number;
  hoverOpenDelayMs?: number;
  hoverCloseGraceMs?: number;
  windowObj?: ReaderLinksWindowLike | null;
}

function defaultCopyText(text: string): Promise<void> {
  if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
    return navigator.clipboard.writeText(text);
  }
  return Promise.reject(new Error('Clipboard unavailable'));
}

function defaultPageLocation(): PageLocationLike | null {
  return typeof window !== 'undefined' ? window.location : null;
}

function defaultActiveElement(): Element | null {
  return typeof document !== 'undefined' ? document.activeElement : null;
}

function readAnchorRect(anchor: HTMLElement): AnchorRectLike {
  if (typeof anchor.getBoundingClientRect !== 'function') {
    return { top: 0, bottom: 0, left: 0, right: 0, width: 0, height: 0 };
  }
  const r = anchor.getBoundingClientRect();
  return {
    top: r.top,
    bottom: r.bottom,
    left: r.left,
    right: r.right,
    width: r.width,
    height: r.height,
  };
}

function nodeContains(container: HTMLElement | null, target: EventTarget | null): boolean {
  if (!container || !target) return false;
  if (container === target) return true;
  if (typeof container.contains !== 'function') return false;
  try {
    return container.contains(target as Node);
  } catch {
    return false;
  }
}

function isFocusableElement(el: HTMLElement | null | undefined): el is HTMLElement {
  if (!el || typeof el.focus !== 'function') return false;
  if ('disabled' in el && Boolean((el as HTMLButtonElement).disabled)) return false;
  if (el.getAttribute?.('aria-disabled') === 'true') return false;
  if (typeof el.closest === 'function' && el.closest('[inert]') !== null) return false;
  if (
    typeof el.getClientRects === 'function' &&
    'offsetParent' in el &&
    el.getClientRects().length === 0
  ) {
    return false;
  }
  return true;
}

function getFocusableElements(container: HTMLElement | null): HTMLElement[] {
  if (!container || typeof container.querySelectorAll !== 'function') return [];
  const all = Array.from(container.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR));
  return all.filter(isFocusableElement);
}

function defaultNextFocusableAfter(
  anchor: HTMLElement,
  popoverEl: HTMLElement | null,
): HTMLElement | null {
  if (typeof document === 'undefined' || !document.body) return null;
  const candidates = getFocusableElements(document.body).filter(
    (el) => !nodeContains(popoverEl, el),
  );
  const idx = candidates.indexOf(anchor);
  if (idx < 0) return null;
  return candidates[idx + 1] ?? null;
}

function findAnchorTarget(
  proseEl: HTMLElement,
  target: EventTarget | null,
): HTMLAnchorElement | null {
  if (!target || typeof (target as Element).closest !== 'function') return null;
  const anchor = (target as Element).closest('a[href]') as HTMLAnchorElement | null;
  if (!anchor) return null;
  if (!nodeContains(proseEl, anchor)) return null;
  return anchor;
}

function toLookupFromSave(
  saved: SaveItemResponse,
  origin: FoundInSource | null,
  prev: ItemLookupResponse | null,
): ItemLookupResponse {
  const existingFoundIn = saved.metadata?.found_in ?? prev?.found_in ?? [];
  const nextFoundIn =
    existingFoundIn.length > 0 ? existingFoundIn : origin ? [origin] : [];
  return {
    found: true,
    queueable: true,
    canonical_url: saved.url || prev?.canonical_url || null,
    entry_id: saved.id,
    title: saved.title_plain || saved.title,
    feed_title: saved.feed_title ?? prev?.feed_title ?? null,
    entry_kind: saved.entry_kind,
    content_type: saved.content_type,
    in_queue: true,
    is_finished: saved.is_finished,
    is_dismissed: saved.status === 'archived' && !saved.is_finished,
    in_inbox: saved.inbox_state === 'unread',
    is_starred: saved.is_favorite,
    found_in: nextFoundIn,
  };
}

function toLookupFromAttach(
  res: AttachFoundInResponse,
  origin: FoundInSource | null,
  prev: ItemLookupResponse | null,
): ItemLookupResponse {
  const mappedFoundIn: FoundInSource[] = res.found_in.map((link) => ({
    entry_id: link.target_entry_id ?? link.entry_id ?? null,
    title: link.title,
    url: link.url ?? null,
    source_name: link.source_name ?? null,
    saved_at: link.saved_at ?? null,
  }));
  const nextFoundIn =
    mappedFoundIn.length > 0
      ? mappedFoundIn
      : origin
        ? [...(prev?.found_in ?? []), origin]
        : (prev?.found_in ?? []);
  return {
    found: true,
    queueable: true,
    canonical_url: prev?.canonical_url ?? res.detail.url,
    entry_id: res.detail.id,
    title: prev?.title ?? res.detail.title,
    feed_title: res.detail.feed_title ?? prev?.feed_title ?? null,
    entry_kind: res.detail.entry_kind,
    content_type: res.detail.content_type,
    in_queue: res.in_queue,
    is_finished: res.detail.is_finished,
    is_dismissed: res.detail.status === 'archived' && !res.detail.is_finished,
    in_inbox: res.detail.inbox_state === 'unread',
    is_starred: res.detail.is_favorite,
    found_in: nextFoundIn,
  };
}

/**
 * Svelte 5 rune state controller for inline prose links in `ReaderPage` and `BoardReaderPage`:
 * handles hover/focus floating action pill, keyboard `Tab` / `Escape` navigation, `Alt+Click`
 * instant queueing, touch Link Action Sheet, lazy URL lookup with in-memory session cache,
 * `AbortController` cleanup, queue removal + undo, and `found_in` provenance.
 */
export class ReaderLinksController {
  activeMode = $state<ReaderLinkOverlayMode>('closed');
  activeHref = $state<string | null>(null);
  activeAnchorText = $state('');
  activeAnchorEl = $state<HTMLAnchorElement | null>(null);
  activeRect = $state<AnchorRectLike | null>(null);
  lookup = $state<ItemLookupResponse | null>(null);
  lookupLoading = $state(false);
  lookupError = $state(false);
  actionBusy = $state(false);
  copied = $state(false);

  readonly #options: ReaderLinksOptions;
  readonly #api: ReaderLinksApi;
  readonly #cache = new Map<string, ItemLookupResponse>();
  readonly #pendingMutationKeys = new Set<string>();

  #popoverEl: HTMLElement | null = null;
  #proseEl: HTMLElement | null = null;
  #hoveredAnchorEl: HTMLAnchorElement | null = null;
  #pointerInsidePopover = false;
  #suppressFocusAnchor: HTMLAnchorElement | null = null;
  #openTimer: ReturnType<typeof setTimeout> | null = null;
  #closeTimer: ReturnType<typeof setTimeout> | null = null;
  #copyTimer: ReturnType<typeof setTimeout> | null = null;
  #lookupAbort: AbortController | null = null;
  #lookupGen = 0;
  #cacheGen = 0;
  #windowListening = false;
  #destroyed = false;

  #lastPointerType: string | null = null;
  #lastPointerAnchor: HTMLAnchorElement | null = null;
  #lastPointerDownAt = 0;
  #pointerDownInsideProse = false;

  constructor(options: ReaderLinksOptions) {
    this.#options = options;
    this.#api = options.api ?? endpoints.items;
  }

  get originContext(): ReaderLinksOrigin {
    return this.#options.getOrigin();
  }

  get validOrigin(): FoundInSource | null {
    return sanitizeFoundInOrigin(this.originContext.source);
  }

  get hasValidOrigin(): boolean {
    return this.validOrigin !== null;
  }

  get isSelfLink(): boolean {
    if (!this.activeHref) return false;
    const ctx = this.originContext;
    return isSelfReferenceLookup(
      this.lookup,
      this.activeHref,
      ctx.source,
      ctx.selfEntryIds,
      ctx.selfUrls,
    );
  }

  get alreadyHasOrigin(): boolean {
    return hasOriginInFoundIn(this.lookup?.found_in, this.validOrigin);
  }

  get isVideoLink(): boolean {
    return isQueueableVideoHref(this.activeHref, this.lookup);
  }

  get youtubeVideoId(): string | null {
    return extractYouTubeVideoId(this.activeHref);
  }

  get canCastToTv(): boolean {
    return Boolean(this.youtubeVideoId && smartTube.activeDevice);
  }

  get activeTvLabel(): string {
    return smartTube.activeDevice?.name?.trim() || 'TV';
  }

  get readerHref(): string | null {
    if (!this.lookup?.found || !this.lookup.entry_id || this.isSelfLink) return null;
    const returnTo = this.#options.getReturnTo ? this.#options.getReturnTo() : router.fullPath;
    return buildReaderHref(this.lookup.entry_id, returnTo);
  }

  get libraryState(): ReaderLinkLibraryState {
    if (this.isSelfLink) return 'self';
    if (this.lookupLoading && !this.lookup) return 'loading';
    if (this.lookupError && !this.lookup) return 'lookup_error';
    if (!this.lookup) return 'not_in_library';
    if (!this.lookup.found) {
      return this.lookup.queueable === false ? 'non_queueable' : 'not_in_library';
    }
    if (this.lookup.in_queue) return 'in_queue';
    if (this.lookup.is_finished) return 'finished';
    if (this.lookup.in_inbox) return 'in_inbox';
    if (this.lookup.is_dismissed) return 'dismissed';
    return 'existing_other';
  }

  get cachedLookupCount(): number {
    return this.#cache.size;
  }

  peekCache(href: string): ItemLookupResponse | undefined {
    return this.#cache.get(this.#cacheKey(href));
  }

  clearCache(): void {
    this.#cacheGen += 1;
    this.#cache.clear();
  }

  retryLookup = (): void => {
    const href = this.activeHref;
    if (!href || this.activeMode === 'closed' || this.lookupLoading) return;
    this.lookupError = false;
    this.lookup = null;
    void this.#runLookup(href, { bypassCache: true });
  };

  /**
   * Arms a one-shot guard so programmatic focus restoration back onto `anchor` (e.g. after
   * closing `ReaderLinkSheet` or dismissing `ReaderLinkPopover` via `Escape`) does not
   * immediately re-open the desktop hover/focus popover.
   */
  suppressNextFocusOn = (anchor: HTMLAnchorElement | null): void => {
    this.#suppressFocusAnchor = anchor;
  };

  setPopoverEl = (el: HTMLElement | null): void => {
    this.#popoverEl = el;
  };

  refreshActiveRect = (): AnchorRectLike | null => {
    if (!this.activeAnchorEl) return null;
    if ('isConnected' in this.activeAnchorEl && !this.activeAnchorEl.isConnected) {
      this.close();
      return null;
    }
    const next = readAnchorRect(this.activeAnchorEl);
    this.activeRect = next;
    return next;
  };

  handlePopoverPointerEnter = (): void => {
    this.#pointerInsidePopover = true;
    this.#clearCloseTimer();
  };

  handlePopoverPointerLeave = (e: PointerEvent): void => {
    if (e.pointerType === 'touch') return;
    this.#pointerInsidePopover = false;
    if (this.activeMode !== 'popover') return;
    if (nodeContains(this.activeAnchorEl, e.relatedTarget)) return;
    this.#scheduleClose();
  };

  handlePopoverFocusIn = (): void => {
    this.#clearCloseTimer();
  };

  handlePopoverFocusOut = (e: FocusEvent): void => {
    if (this.activeMode !== 'popover') return;
    if (this.actionBusy) return;
    if (
      nodeContains(this.#popoverEl, e.relatedTarget) ||
      nodeContains(this.activeAnchorEl, e.relatedTarget)
    ) {
      return;
    }
    if (
      e.relatedTarget === null &&
      (this.#pointerInsidePopover || this.#hoveredAnchorEl === this.activeAnchorEl)
    ) {
      return;
    }
    this.close();
  };

  /**
   * Attaches prose event listeners to `proseEl` and returns a cleanup function suitable for
   * Svelte `$effect`. Pass `contentKey` (e.g. article ID + HTML) so navigation cleanly resets.
   */
  bindProse(proseEl: HTMLElement | null, contentKey?: string | null): (() => void) | undefined {
    this.close();
    this.#suppressFocusAnchor = null;
    this.#proseEl = proseEl;
    if (!proseEl || !contentKey) {
      return undefined;
    }

    const onPointerDown = (raw: Event): void => {
      const e = raw as PointerEvent;
      this.#suppressFocusAnchor = null;
      this.#pointerDownInsideProse = true;
      const anchor = findAnchorTarget(proseEl, e.target);
      this.#lastPointerType = e.pointerType ?? null;
      this.#lastPointerAnchor = anchor;
      this.#lastPointerDownAt = this.#now();
    };

    const onPointerUpOrCancel = (): void => {
      this.#pointerDownInsideProse = false;
    };

    const onPointerOver = (raw: Event): void => {
      const e = raw as PointerEvent;
      if (e.pointerType === 'touch') return;
      if (this.activeMode === 'sheet') return;

      const anchor = findAnchorTarget(proseEl, e.target);
      if (!anchor) return;
      if (isVideoEmbedPosterAnchor(anchor)) return;

      const href = extractProseAnchorHref(anchor, this.#pageLocation());
      if (!href) return;
      if (this.#isClientSelfUrl(href)) return;

      this.#suppressFocusAnchor = null;
      this.#hoveredAnchorEl = anchor;

      if (this.activeMode === 'popover' && this.activeAnchorEl === anchor) {
        this.#clearCloseTimer();
        return;
      }

      this.#scheduleOpen(anchor, href);
    };

    const onPointerOut = (raw: Event): void => {
      const e = raw as PointerEvent;
      if (e.pointerType === 'touch') return;

      const anchor = findAnchorTarget(proseEl, e.target);
      if (!anchor) return;
      if (nodeContains(anchor, e.relatedTarget)) return;

      if (this.#hoveredAnchorEl === anchor) {
        this.#hoveredAnchorEl = null;
        this.#clearOpenTimer();
      }

      if (this.activeMode === 'popover' && this.activeAnchorEl === anchor) {
        if (nodeContains(this.#popoverEl, e.relatedTarget)) return;
        this.#scheduleClose();
      }
    };

    const onFocusIn = (raw: Event): void => {
      const e = raw as FocusEvent;
      if (this.activeMode === 'sheet') return;
      if (this.#pointerDownInsideProse) return;

      const anchor = findAnchorTarget(proseEl, e.target);
      if (!anchor) {
        this.#suppressFocusAnchor = null;
        return;
      }
      if (this.#suppressFocusAnchor === anchor) {
        this.#suppressFocusAnchor = null;
        return;
      }
      this.#suppressFocusAnchor = null;

      if (
        this.#lastPointerType === 'touch' &&
        this.#lastPointerAnchor === anchor &&
        this.#now() - this.#lastPointerDownAt < TOUCH_TAP_MAX_AGE_MS
      ) {
        return;
      }
      if (isVideoEmbedPosterAnchor(anchor)) return;

      const href = extractProseAnchorHref(anchor, this.#pageLocation());
      if (!href) return;
      if (this.#isClientSelfUrl(href)) return;

      this.#clearOpenTimer();
      this.#clearCloseTimer();
      this.#openPopover(anchor, href);
    };

    const onFocusOut = (raw: Event): void => {
      const e = raw as FocusEvent;
      if (this.activeMode !== 'popover') return;
      if (
        nodeContains(this.#popoverEl, e.relatedTarget) ||
        nodeContains(this.activeAnchorEl, e.relatedTarget)
      ) {
        return;
      }
      this.close();
    };

    const onClick = (raw: Event): void => {
      const e = raw as MouseEvent;
      if (e.defaultPrevented) return;
      const anchor = findAnchorTarget(proseEl, e.target);
      const wasTouch =
        this.#lastPointerType === 'touch' &&
        this.#lastPointerAnchor === anchor &&
        this.#now() - this.#lastPointerDownAt < TOUCH_TAP_MAX_AGE_MS;
      this.#pointerDownInsideProse = false;
      this.#lastPointerAnchor = null;

      if (!anchor) return;
      const href = extractProseAnchorHref(anchor, this.#pageLocation());
      if (!href) return;

      // Alt+Click (Option+Click on macOS): queue immediately without leaving the article.
      if (e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey) {
        if (this.#isClientSelfUrl(href)) return;
        const cached = this.peekCache(href);
        if (cached && this.#isSelfByLookup(cached, href)) return;

        e.preventDefault();
        e.stopPropagation();
        this.close();

        if (cached && !cached.found && cached.queueable === false) {
          this.#toast('This link cannot be queued.', { isError: true });
          return;
        }
        void this.quickQueueLink(href, this.#extractAnchorText(anchor));
        return;
      }

      // Touch tap on an inline link: open accessible Link Action Sheet.
      if (wasTouch && !e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey) {
        if (isVideoEmbedPosterAnchor(anchor)) return;
        e.preventDefault();
        e.stopPropagation();
        this.openSheetForAnchor(anchor, href);
        return;
      }

      // Normal desktop click: preserve default browser / SmartTube behavior and dismiss hover pill.
      if (this.activeMode === 'popover') {
        this.close();
      }
    };

    const win = this.#getWindow();
    proseEl.addEventListener('pointerdown', onPointerDown);
    proseEl.addEventListener('pointerup', onPointerUpOrCancel);
    proseEl.addEventListener('pointercancel', onPointerUpOrCancel);
    win?.addEventListener('pointerup', onPointerUpOrCancel, true);
    win?.addEventListener('pointercancel', onPointerUpOrCancel, true);
    proseEl.addEventListener('pointerover', onPointerOver);
    proseEl.addEventListener('pointerout', onPointerOut);
    proseEl.addEventListener('focusin', onFocusIn);
    proseEl.addEventListener('focusout', onFocusOut);
    proseEl.addEventListener('click', onClick);

    return () => {
      proseEl.removeEventListener('pointerdown', onPointerDown);
      proseEl.removeEventListener('pointerup', onPointerUpOrCancel);
      proseEl.removeEventListener('pointercancel', onPointerUpOrCancel);
      win?.removeEventListener('pointerup', onPointerUpOrCancel, true);
      win?.removeEventListener('pointercancel', onPointerUpOrCancel, true);
      proseEl.removeEventListener('pointerover', onPointerOver);
      proseEl.removeEventListener('pointerout', onPointerOut);
      proseEl.removeEventListener('focusin', onFocusIn);
      proseEl.removeEventListener('focusout', onFocusOut);
      proseEl.removeEventListener('click', onClick);
      if (this.#proseEl === proseEl) {
        this.#proseEl = null;
      }
      this.#hoveredAnchorEl = null;
      this.#suppressFocusAnchor = null;
      this.#pointerDownInsideProse = false;
      this.#lastPointerAnchor = null;
      this.close();
    };
  }

  openSheetForAnchor(anchor: HTMLAnchorElement, href: string): void {
    this.#clearOpenTimer();
    this.#clearCloseTimer();
    this.#detachWindowListeners();
    this.activeMode = 'sheet';
    this.activeAnchorEl = anchor;
    this.activeHref = href;
    this.activeAnchorText = this.#extractAnchorText(anchor);
    this.activeRect = readAnchorRect(anchor);
    this.copied = false;
    this.#clearCopyTimer();
    this.#syncActionBusy();
    void this.#runLookup(href);
  }

  close = (): void => {
    this.#closeOverlay({ preserveOpenTimer: false });
  };

  async queueCurrentLink(opts: { closeOnSuccess?: boolean } = {}): Promise<boolean> {
    const href = this.activeHref;
    if (!href || this.isSelfLink) return false;
    if (this.lookup && !this.lookup.found && this.lookup.queueable === false) return false;

    const key = this.#cacheKey(href);
    if (this.#pendingMutationKeys.has(key)) return false;

    const currentLookup = this.lookup;
    const origin = this.validOrigin;
    const videoHint = this.isVideoLink;

    this.#abortLookup();
    const myCacheGen = this.#cacheGen;
    this.#pendingMutationKeys.add(key);
    this.#syncActionBusy();
    try {
      let nextLookup: ItemLookupResponse;
      let isVideoResult = videoHint;
      let wasNewlyInserted = false;

      if (currentLookup?.found && currentLookup.entry_id) {
        if (origin) {
          const res = await this.#api.attachFoundIn(currentLookup.entry_id, {
            found_in: origin,
            add_to_queue: true,
          });
          nextLookup = toLookupFromAttach(res, origin, currentLookup);
          isVideoResult = isVideoResult || isVideoItem(res.detail);
        } else {
          await this.#addToQueue(currentLookup.entry_id, {
            entry_kind: currentLookup.entry_kind,
            content_type: currentLookup.content_type,
            url: href,
          });
          nextLookup = { ...currentLookup, in_queue: true };
        }
      } else {
        const saveUrl = this.#resolveSaveUrl(href, currentLookup);
        const saved = await this.#api.save({ url: saveUrl }, origin);
        wasNewlyInserted = Boolean(saved.was_newly_inserted);
        nextLookup = toLookupFromSave(saved, origin, currentLookup);
        isVideoResult = isVideoResult || isVideoItem(saved);
      }

      if (this.#destroyed) return false;
      if (myCacheGen === this.#cacheGen) {
        this.#storeCache(href, nextLookup);
      }
      if (this.activeHref === href) {
        this.lookup = nextLookup;
        this.lookupLoading = false;
        this.lookupError = false;
      }
      const undoEntryId = nextLookup.entry_id ?? null;
      const undoWasNewlyInserted = wasNewlyInserted;
      this.#toast(
        isVideoResult ? 'Added to Video Queue' : 'Added to Queue',
        undoEntryId
          ? {
              onUndo: async () => {
                await this.#undoQueuedEntry(href, undoEntryId, nextLookup, undoWasNewlyInserted);
              },
            }
          : undefined,
      );
      this.#notifyMutated();
      if (opts.closeOnSuccess) {
        this.close();
      }
      return true;
    } catch (err) {
      if (!this.#destroyed) {
        this.#toast(apiErrorMessage(err, 'Unable to add link to Queue.'), { isError: true });
      }
      return false;
    } finally {
      this.#pendingMutationKeys.delete(key);
      this.#syncActionBusy();
    }
  }

  async removeCurrentLinkFromQueue(opts: { closeOnSuccess?: boolean } = {}): Promise<boolean> {
    const href = this.activeHref;
    const currentLookup = this.lookup;
    if (!href || !currentLookup?.found || !currentLookup.entry_id || !currentLookup.in_queue) {
      return false;
    }
    const ok = await this.#removeEntryFromQueue(href, currentLookup.entry_id, currentLookup);
    if (ok && opts.closeOnSuccess) {
      this.close();
    }
    return ok;
  }

  async noteFoundHere(opts: { closeOnSuccess?: boolean } = {}): Promise<boolean> {
    const href = this.activeHref;
    const currentLookup = this.lookup;
    const origin = this.validOrigin;
    if (!href || !currentLookup?.found || !currentLookup.entry_id || !origin) return false;
    if (this.isSelfLink) return false;

    const key = this.#cacheKey(href);
    if (this.#pendingMutationKeys.has(key)) return false;

    this.#abortLookup();
    const myCacheGen = this.#cacheGen;
    this.#pendingMutationKeys.add(key);
    this.#syncActionBusy();
    try {
      const res = await this.#api.attachFoundIn(currentLookup.entry_id, {
        found_in: origin,
        add_to_queue: false,
      });
      if (this.#destroyed) return false;
      const nextLookup = toLookupFromAttach(res, origin, currentLookup);
      if (myCacheGen === this.#cacheGen) {
        this.#storeCache(href, nextLookup);
      }
      if (this.activeHref === href) {
        this.lookup = nextLookup;
        this.lookupLoading = false;
        this.lookupError = false;
      }
      this.#toast('Saved source link');
      this.#notifyMutated();
      if (opts.closeOnSuccess) {
        this.close();
      }
      return true;
    } catch (err) {
      if (!this.#destroyed) {
        this.#toast(apiErrorMessage(err, 'Unable to save source link.'), { isError: true });
      }
      return false;
    } finally {
      this.#pendingMutationKeys.delete(key);
      this.#syncActionBusy();
    }
  }

  async quickQueueLink(href: string, _anchorText = ''): Promise<boolean> {
    if (this.#destroyed || this.#isClientSelfUrl(href)) return false;
    const key = this.#cacheKey(href);
    if (this.#pendingMutationKeys.has(key)) return false;

    const myCacheGen = this.#cacheGen;
    this.#pendingMutationKeys.add(key);
    this.#syncActionBusy();
    try {
      let matched = this.peekCache(href) ?? null;
      if (!matched) {
        matched = await this.#api.lookup(href);
        if (this.#destroyed) return false;
        if (myCacheGen === this.#cacheGen) {
          this.#storeCache(href, matched);
        }
      }

      if (this.#isSelfByLookup(matched, href)) {
        return false;
      }
      if (!matched.found && matched.queueable === false) {
        this.#toast('This link cannot be queued.', { isError: true });
        return false;
      }

      const origin = this.validOrigin;

      if (matched.found && matched.entry_id) {
        if (matched.in_queue) {
          if (origin && !hasOriginInFoundIn(matched.found_in, origin)) {
            const res = await this.#api.attachFoundIn(matched.entry_id, {
              found_in: origin,
              add_to_queue: false,
            });
            if (this.#destroyed) return false;
            const updated = toLookupFromAttach(res, origin, matched);
            if (myCacheGen === this.#cacheGen) {
              this.#storeCache(href, updated);
            }
            this.#syncActiveLookupIfMatches(href, updated);
            this.#toast('Saved source link');
            this.#notifyMutated();
            return true;
          }
          this.#toast('Already in Queue');
          return true;
        }

        let nextLookup: ItemLookupResponse;
        let isVideo = isQueueableVideoHref(href, matched);
        if (origin) {
          const res = await this.#api.attachFoundIn(matched.entry_id, {
            found_in: origin,
            add_to_queue: true,
          });
          if (this.#destroyed) return false;
          nextLookup = toLookupFromAttach(res, origin, matched);
          isVideo = isVideo || isVideoItem(res.detail);
        } else {
          await this.#addToQueue(matched.entry_id, {
            entry_kind: matched.entry_kind,
            content_type: matched.content_type,
            url: href,
          });
          if (this.#destroyed) return false;
          nextLookup = { ...matched, in_queue: true };
        }
        if (myCacheGen === this.#cacheGen) {
          this.#storeCache(href, nextLookup);
        }
        this.#syncActiveLookupIfMatches(href, nextLookup);
        const undoEntryId = nextLookup.entry_id ?? null;
        this.#toast(
          isVideo ? 'Added to Video Queue' : 'Added to Queue',
          undoEntryId
            ? {
                onUndo: async () => {
                  await this.#undoQueuedEntry(href, undoEntryId, nextLookup, false);
                },
              }
            : undefined,
        );
        this.#notifyMutated();
        return true;
      }

      const saveUrl = this.#resolveSaveUrl(href, matched);
      const saved = await this.#api.save({ url: saveUrl }, origin);
      if (this.#destroyed) return false;
      const wasNewlyInserted = Boolean(saved.was_newly_inserted);
      const nextLookup = toLookupFromSave(saved, origin, matched);
      if (myCacheGen === this.#cacheGen) {
        this.#storeCache(href, nextLookup);
      }
      this.#syncActiveLookupIfMatches(href, nextLookup);
      const isVideo = isQueueableVideoHref(href, nextLookup) || isVideoItem(saved);
      const undoEntryId = nextLookup.entry_id ?? null;
      this.#toast(
        isVideo ? 'Added to Video Queue' : 'Added to Queue',
        undoEntryId
          ? {
              onUndo: async () => {
                await this.#undoQueuedEntry(href, undoEntryId, nextLookup, wasNewlyInserted);
              },
            }
          : undefined,
      );
      this.#notifyMutated();
      return true;
    } catch (err) {
      if (!this.#destroyed) {
        this.#toast(apiErrorMessage(err, 'Unable to queue link.'), { isError: true });
      }
      return false;
    } finally {
      this.#pendingMutationKeys.delete(key);
      this.#syncActionBusy();
    }
  }

  async copyCurrentLink(): Promise<boolean> {
    const href = this.activeHref;
    if (!href) return false;
    try {
      await (this.#options.copyText ?? defaultCopyText)(href);
      if (this.#destroyed) return false;
      this.copied = true;
      this.#clearCopyTimer();
      this.#copyTimer = setTimeout(() => {
        this.#copyTimer = null;
        this.copied = false;
      }, COPY_FEEDBACK_MS);
      this.#toast('Link copied');
      return true;
    } catch {
      if (!this.#destroyed) {
        this.#toast('Unable to copy link.', { isError: true });
      }
      return false;
    }
  }

  async castCurrentLinkToTv(): Promise<boolean> {
    const videoId = this.youtubeVideoId;
    if (!videoId || !smartTube.activeDevice) return false;
    const title =
      this.lookup?.title?.trim() ||
      this.activeAnchorText.trim() ||
      'YouTube Video';
    const itemId = this.lookup?.found ? (this.lookup.entry_id ?? null) : null;
    const channel = this.lookup?.found ? (this.lookup.feed_title ?? null) : null;
    this.#options.onBeforeCast?.();
    this.close();
    return smartTube.playVideo({ videoId, itemId, title, channel });
  }

  destroy(): void {
    this.#destroyed = true;
    this.close();
    this.clearCache();
    this.#pendingMutationKeys.clear();
    this.actionBusy = false;
    this.#proseEl = null;
    this.#popoverEl = null;
    this.#hoveredAnchorEl = null;
    this.#suppressFocusAnchor = null;
  }

  async #undoQueuedEntry(
    href: string,
    entryId: string,
    prevLookup: ItemLookupResponse,
    wasNewlyInserted: boolean,
  ): Promise<void> {
    const key = this.#cacheKey(href);
    if (this.#pendingMutationKeys.has(key)) return;

    if (this.activeHref && this.#cacheKey(this.activeHref) === key) {
      this.#abortLookup();
    }
    const myCacheGen = this.#cacheGen;
    this.#pendingMutationKeys.add(key);
    this.#syncActionBusy();
    try {
      const res = await this.#undoQueue(entryId, {
        was_newly_inserted: wasNewlyInserted,
      });
      if (this.#destroyed) {
        this.#notifyMutated();
        return;
      }
      const nextLookup: ItemLookupResponse = res.deleted_entry
        ? {
            found: false,
            queueable: true,
            canonical_url: prevLookup.canonical_url ?? null,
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
          }
        : {
            ...prevLookup,
            in_queue: false,
          };
      if (myCacheGen === this.#cacheGen) {
        this.#storeCache(href, nextLookup);
      }
      this.#syncActiveLookupIfMatches(href, nextLookup);
      this.#notifyMutated();
    } finally {
      this.#pendingMutationKeys.delete(key);
      this.#syncActionBusy();
    }
  }

  async #removeEntryFromQueue(
    href: string,
    entryId: string,
    prevLookup: ItemLookupResponse,
    opts: { silent?: boolean } = {},
  ): Promise<boolean> {
    const key = this.#cacheKey(href);
    if (this.#pendingMutationKeys.has(key)) return false;

    if (this.activeHref && this.#cacheKey(this.activeHref) === key) {
      this.#abortLookup();
    }
    const myCacheGen = this.#cacheGen;
    this.#pendingMutationKeys.add(key);
    this.#syncActionBusy();
    try {
      await this.#removeFromQueue(entryId, {
        entry_kind: prevLookup.entry_kind,
        content_type: prevLookup.content_type,
        url: href,
      });
      if (this.#destroyed) return false;
      const nextLookup: ItemLookupResponse = {
        ...prevLookup,
        in_queue: false,
      };
      if (myCacheGen === this.#cacheGen) {
        this.#storeCache(href, nextLookup);
      }
      this.#syncActiveLookupIfMatches(href, nextLookup);
      this.#notifyMutated();
      if (!opts.silent) {
        this.#toast('Removed from Queue', {
          onUndo: async () => {
            const undoCacheGen = this.#cacheGen;
            await this.#addToQueue(entryId, {
              entry_kind: nextLookup.entry_kind,
              content_type: nextLookup.content_type,
              url: href,
            });
            if (this.#destroyed) {
              this.#notifyMutated();
              return;
            }
            const restored: ItemLookupResponse = { ...nextLookup, in_queue: true };
            if (undoCacheGen === this.#cacheGen) {
              this.#storeCache(href, restored);
            }
            this.#syncActiveLookupIfMatches(href, restored);
            this.#notifyMutated();
          },
        });
      }
      return true;
    } catch (err) {
      if (!this.#destroyed && !opts.silent) {
        this.#toast(apiErrorMessage(err, 'Unable to remove link from Queue.'), {
          isError: true,
        });
      }
      if (opts.silent) throw err;
      return false;
    } finally {
      this.#pendingMutationKeys.delete(key);
      this.#syncActionBusy();
    }
  }

  #closeOverlay(opts: { preserveOpenTimer?: boolean } = {}): void {
    untrack(() => {
      if (this.activeMode === 'sheet' && this.activeAnchorEl) {
        this.suppressNextFocusOn(this.activeAnchorEl);
      }
      if (!opts.preserveOpenTimer) {
        this.#clearOpenTimer();
      }
      this.#clearCloseTimer();
      this.#clearCopyTimer();
      this.#abortLookup();
      this.#detachWindowListeners();
      this.#pointerInsidePopover = false;
      this.activeMode = 'closed';
      this.activeHref = null;
      this.activeAnchorText = '';
      this.activeAnchorEl = null;
      this.activeRect = null;
      this.lookup = null;
      this.lookupLoading = false;
      this.lookupError = false;
      this.copied = false;
      this.#syncActionBusy();
    });
  }

  #openPopover(anchor: HTMLAnchorElement, href: string): void {
    const switchingAnchor = this.activeAnchorEl !== anchor || this.activeHref !== href;
    this.activeMode = 'popover';
    this.activeAnchorEl = anchor;
    this.activeHref = href;
    this.activeAnchorText = this.#extractAnchorText(anchor);
    this.activeRect = readAnchorRect(anchor);
    if (switchingAnchor) {
      this.copied = false;
      this.#clearCopyTimer();
    }
    this.#syncActionBusy();
    this.#attachWindowListeners();
    void this.#runLookup(href);
  }

  async #runLookup(
    href: string,
    opts: { bypassCache?: boolean } = {},
  ): Promise<ItemLookupResponse | null> {
    if (!opts.bypassCache) {
      const cached = this.peekCache(href);
      if (cached) {
        this.#abortLookup();
        this.lookup = cached;
        this.lookupLoading = false;
        this.lookupError = false;
        return cached;
      }
    }

    this.#abortLookup();
    const myGen = ++this.#lookupGen;
    const myCacheGen = this.#cacheGen;
    const ac = new AbortController();
    this.#lookupAbort = ac;
    this.lookup = null;
    this.lookupLoading = true;
    this.lookupError = false;

    try {
      const res = await this.#api.lookup(href, ac.signal);
      if (this.#destroyed || ac.signal.aborted || myGen !== this.#lookupGen) {
        return null;
      }
      if (myCacheGen === this.#cacheGen) {
        this.#storeCache(href, res);
      }
      if (this.activeHref === href) {
        this.lookup = res;
        this.lookupLoading = false;
        this.lookupError = false;
      }
      return res;
    } catch {
      if (this.#destroyed || ac.signal.aborted || myGen !== this.#lookupGen) {
        return null;
      }
      if (this.activeHref === href) {
        this.lookupLoading = false;
        this.lookupError = true;
      }
      return null;
    } finally {
      if (this.#lookupAbort === ac) {
        this.#lookupAbort = null;
      }
    }
  }

  #scheduleOpen(anchor: HTMLAnchorElement, href: string): void {
    this.#clearOpenTimer();
    const delay = this.#options.hoverOpenDelayMs ?? READER_LINK_HOVER_OPEN_DELAY_MS;
    this.#openTimer = setTimeout(() => {
      this.#openTimer = null;
      if (this.#destroyed || this.activeMode === 'sheet') return;
      if (this.#hoveredAnchorEl !== anchor) return;
      this.#clearCloseTimer();
      this.#openPopover(anchor, href);
    }, delay);
  }

  #scheduleClose(): void {
    this.#clearCloseTimer();
    const grace = this.#options.hoverCloseGraceMs ?? READER_LINK_HOVER_CLOSE_GRACE_MS;
    this.#closeTimer = setTimeout(() => {
      this.#closeTimer = null;
      if (this.#destroyed || this.activeMode !== 'popover' || this.actionBusy) return;
      const hoveringOtherAnchor = Boolean(
        this.#hoveredAnchorEl && this.#hoveredAnchorEl !== this.activeAnchorEl,
      );
      this.#closeOverlay({ preserveOpenTimer: hoveringOtherAnchor });
    }, grace);
  }

  #clearOpenTimer(): void {
    if (this.#openTimer !== null) {
      clearTimeout(this.#openTimer);
      this.#openTimer = null;
    }
  }

  #clearCloseTimer(): void {
    if (this.#closeTimer !== null) {
      clearTimeout(this.#closeTimer);
      this.#closeTimer = null;
    }
  }

  #clearCopyTimer(): void {
    if (this.#copyTimer !== null) {
      clearTimeout(this.#copyTimer);
      this.#copyTimer = null;
    }
  }

  #abortLookup(): void {
    this.#lookupGen += 1;
    if (this.#lookupAbort) {
      this.#lookupAbort.abort();
      this.#lookupAbort = null;
    }
  }

  #onWindowKeyDown = (raw: Event): void => {
    const e = raw as KeyboardEvent;
    if (this.activeMode !== 'popover') return;

    if (e.key === 'Escape') {
      e.preventDefault();
      e.stopImmediatePropagation?.();
      const anchor = this.activeAnchorEl;
      const activeEl = this.#getActiveElement();
      const focusWasInPopover = nodeContains(this.#popoverEl, activeEl);
      this.#closeOverlay();
      if (focusWasInPopover && anchor && typeof anchor.focus === 'function') {
        this.suppressNextFocusOn(anchor);
        anchor.focus({ preventScroll: true });
      }
      return;
    }

    if (e.key === 'Tab') {
      const anchor = this.activeAnchorEl;
      const activeEl = this.#getActiveElement();
      const popoverFocusables = getFocusableElements(this.#popoverEl);

      // Tab forward from the anchored prose link enters the floating pill.
      if (!e.shiftKey && anchor && activeEl === anchor) {
        if (popoverFocusables.length > 0) {
          e.preventDefault();
          popoverFocusables[0]!.focus();
        } else {
          this.#closeOverlay();
        }
        return;
      }

      // Shift+Tab from the anchored prose link closes the pill and lets native reverse-tab continue.
      if (e.shiftKey && anchor && activeEl === anchor) {
        this.#closeOverlay();
        return;
      }

      // Shift+Tab from the first pill control returns to the anchored prose link without re-triggering.
      if (e.shiftKey && popoverFocusables.length > 0 && activeEl === popoverFocusables[0]) {
        if (anchor && typeof anchor.focus === 'function') {
          e.preventDefault();
          this.suppressNextFocusOn(anchor);
          anchor.focus({ preventScroll: true });
        }
        return;
      }

      // Tab past the last pill control closes the pill and advances cleanly past the anchor.
      if (
        !e.shiftKey &&
        popoverFocusables.length > 0 &&
        activeEl === popoverFocusables[popoverFocusables.length - 1]
      ) {
        e.preventDefault();
        const popover = this.#popoverEl;
        const nextEl = anchor
          ? (this.#options.getNextFocusableAfter ?? defaultNextFocusableAfter)(anchor, popover)
          : null;
        this.#closeOverlay();
        if (nextEl && typeof nextEl.focus === 'function') {
          nextEl.focus();
        } else if (anchor && typeof anchor.focus === 'function') {
          this.suppressNextFocusOn(anchor);
          anchor.focus({ preventScroll: true });
        }
      }
    }
  };

  #onWindowScroll = (): void => {
    if (this.activeMode === 'popover') {
      this.#closeOverlay();
    }
  };

  #onWindowPointerDown = (raw: Event): void => {
    if (this.activeMode !== 'popover') return;
    const target = raw.target;
    if (nodeContains(this.#popoverEl, target) || nodeContains(this.activeAnchorEl, target)) {
      return;
    }
    this.#closeOverlay();
  };

  #getWindow(): ReaderLinksWindowLike | null {
    if (this.#options.windowObj !== undefined) return this.#options.windowObj;
    return typeof window !== 'undefined' ? window : null;
  }

  #getActiveElement(): Element | null {
    return (this.#options.getActiveElement ?? defaultActiveElement)();
  }

  #attachWindowListeners(): void {
    if (this.#windowListening) return;
    const win = this.#getWindow();
    if (!win) return;
    win.addEventListener('keydown', this.#onWindowKeyDown, true);
    win.addEventListener('scroll', this.#onWindowScroll, { passive: true, capture: true });
    win.addEventListener('pointerdown', this.#onWindowPointerDown, true);
    this.#windowListening = true;
  }

  #detachWindowListeners(): void {
    if (!this.#windowListening) return;
    const win = this.#getWindow();
    if (win) {
      win.removeEventListener('keydown', this.#onWindowKeyDown, true);
      win.removeEventListener('scroll', this.#onWindowScroll, true);
      win.removeEventListener('pointerdown', this.#onWindowPointerDown, true);
    }
    this.#windowListening = false;
  }

  #cacheKey(href: string): string {
    return normalizeComparableUrl(href) ?? href;
  }

  #storeCache(href: string, value: ItemLookupResponse): void {
    const primaryKey = this.#cacheKey(href);
    this.#cache.set(primaryKey, value);
    if (value.canonical_url) {
      const canonKey = this.#cacheKey(value.canonical_url);
      if (canonKey !== primaryKey) {
        this.#cache.set(canonKey, value);
      }
    }
    while (this.#cache.size > MAX_LOOKUP_CACHE_SIZE) {
      const oldest = this.#cache.keys().next().value;
      if (oldest === undefined) break;
      this.#cache.delete(oldest);
    }
  }

  #syncActiveLookupIfMatches(href: string, nextLookup: ItemLookupResponse): void {
    if (!this.activeHref) return;
    const activeKey = this.#cacheKey(this.activeHref);
    const matchesHref = activeKey === this.#cacheKey(href);
    const matchesCanonical = Boolean(
      nextLookup.canonical_url && activeKey === this.#cacheKey(nextLookup.canonical_url),
    );
    if (matchesHref || matchesCanonical) {
      this.lookup = nextLookup;
      this.lookupLoading = false;
      this.lookupError = false;
    }
  }

  #resolveSaveUrl(href: string, lookup: ItemLookupResponse | null): string {
    const canonical = lookup?.canonical_url?.trim();
    return canonical && safeHttpHref(canonical) ? canonical : href;
  }

  #syncActionBusy(): void {
    this.actionBusy = Boolean(
      this.activeHref && this.#pendingMutationKeys.has(this.#cacheKey(this.activeHref)),
    );
  }

  #undoQueue(id: string, body: UndoInlineQueueRequest): Promise<UndoInlineQueueResponse> {
    return (this.#api.undoQueue ?? endpoints.items.undoQueue)(id, body);
  }

  #addToQueue(itemId: string, item: VideoLikeItem | null | undefined): Promise<string> {
    return (this.#api.addToQueue ?? addItemToQueue)(itemId, item);
  }

  #removeFromQueue(itemId: string, item: VideoLikeItem | null | undefined): Promise<string> {
    return (this.#api.removeFromQueue ?? removeItemFromQueue)(itemId, item);
  }

  #isClientSelfUrl(href: string): boolean {
    const ctx = this.originContext;
    return isSelfReferenceUrl(href, ctx.source, ctx.selfUrls);
  }

  #isSelfByLookup(lookup: ItemLookupResponse, href: string): boolean {
    const ctx = this.originContext;
    return isSelfReferenceLookup(lookup, href, ctx.source, ctx.selfEntryIds, ctx.selfUrls);
  }

  #extractAnchorText(anchor: HTMLAnchorElement): string {
    return (anchor.textContent ?? '').replace(/\s+/g, ' ').trim();
  }

  #pageLocation(): PageLocationLike | null {
    return (this.#options.getPageLocation ?? defaultPageLocation)();
  }

  #now(): number {
    return (this.#options.now ?? Date.now)();
  }

  #toast(message: string, opts?: ReaderLinksToastOptions): void {
    if (this.#options.notifyToast) {
      this.#options.notifyToast(message, opts);
    } else {
      toast.show(message, opts);
    }
  }

  #notifyMutated(): void {
    if (this.#options.onMutated) {
      this.#options.onMutated();
    } else {
      refresh.invalidateData();
    }
  }
}

/**
 * Creates a component-scoped `ReaderLinksController` with automatic unmount cleanup.
 */
export function createReaderLinks(options: ReaderLinksOptions): ReaderLinksController {
  const controller = new ReaderLinksController(options);
  onDestroy(() => {
    controller.destroy();
  });
  return controller;
}
