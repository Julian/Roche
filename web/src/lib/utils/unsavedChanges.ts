import { tick } from 'svelte';
import type { Board, BoardOrderMode, CatalogEntry, EntryKind, Feed, FeedType } from '../api/types';
import { confirmDialog } from '../stores/confirm.svelte';
import { formatIsoDateInput } from './dates';
import { clampFeedPollInterval } from './feedSubscribe';
import { parseCsvList } from './format';
import {
  buildPodcastUpdatePayload,
  podcastSettingsDraftFromFeed,
  type PodcastSettingsDraft,
} from './podcastSettings';
import { normalizeUrlInput } from './urlSecurity';

const DISCARD_CHANGES_TITLE = 'Discard unsaved changes?';
const DISCARD_CHANGES_MESSAGE = 'You have unsaved changes that will be lost.';
const DISCARD_CONFIRM_LABEL = 'Discard';
const DISCARD_CANCEL_LABEL = 'Keep Editing';

export interface FeedEditDraft {
  url: string;
  title: string;
  poll_interval: string | number | null;
  feed_type: FeedType;
  include_shorts: boolean;
  fetch_full_content: boolean;
  show_in_inbox: boolean;
  podcast: PodcastSettingsDraft;
}

function normalizedSavedFeedPollInterval(feed: Pick<Feed, 'poll_interval'>): number {
  return clampFeedPollInterval(feed.poll_interval) ?? feed.poll_interval;
}

export function createFeedEditDraft(feed: Feed): FeedEditDraft {
  return {
    url: feed.url,
    title: feed.title ?? '',
    poll_interval: String(normalizedSavedFeedPollInterval(feed)),
    feed_type: feed.feed_type,
    include_shorts: Boolean(feed.include_shorts),
    fetch_full_content: Boolean(feed.fetch_full_content),
    show_in_inbox: Boolean(feed.show_in_inbox),
    podcast: podcastSettingsDraftFromFeed(feed),
  };
}

function trimmedText(value: string | number | null | undefined): string {
  return value == null ? '' : String(value).trim();
}

function normalizedUrl(raw: string | null | undefined): string {
  const clean = trimmedText(raw);
  if (!clean) return '';
  return normalizeUrlInput(clean) ?? clean;
}

function isNumericFieldDirty(
  draftVal: string | number | null | undefined,
  savedVal: number,
): boolean {
  const raw = trimmedText(draftVal);
  if (!raw) return true;
  const parsed = Number.parseInt(raw, 10);
  if (!Number.isFinite(parsed) || String(parsed) !== String(Number(raw))) {
    return raw !== String(savedVal);
  }
  return parsed !== savedVal;
}

function isPodcastSettingsDraftDirty(
  feed: Pick<
    Feed,
    | 'auto_download_episodes'
    | 'custom_playback_speed'
    | 'skip_intro_secs'
    | 'skip_ending_secs'
    | 'skip_silence'
    | 'volume_boost'
    | 'new_episodes_action'
    | 'include_filter'
    | 'exclude_filter'
    | 'min_duration_secs'
  >,
  draft: PodcastSettingsDraft,
): boolean {
  const initial = buildPodcastUpdatePayload(podcastSettingsDraftFromFeed(feed));
  const current = buildPodcastUpdatePayload(draft);
  return (
    current.auto_download_episodes !== initial.auto_download_episodes ||
    current.custom_playback_speed !== initial.custom_playback_speed ||
    current.skip_intro_secs !== initial.skip_intro_secs ||
    current.skip_ending_secs !== initial.skip_ending_secs ||
    current.skip_silence !== initial.skip_silence ||
    current.volume_boost !== initial.volume_boost ||
    current.new_episodes_action !== initial.new_episodes_action ||
    current.include_filter !== initial.include_filter ||
    current.exclude_filter !== initial.exclude_filter ||
    current.min_duration_secs !== initial.min_duration_secs
  );
}

export function isFeedEditDraftDirty(feed: Feed, draft: FeedEditDraft): boolean {
  if (normalizedUrl(draft.url) !== normalizedUrl(feed.url)) return true;
  if (trimmedText(draft.title) !== trimmedText(feed.title)) return true;
  if (isNumericFieldDirty(draft.poll_interval, normalizedSavedFeedPollInterval(feed))) return true;
  if (draft.feed_type !== feed.feed_type) return true;
  if (Boolean(draft.show_in_inbox) !== Boolean(feed.show_in_inbox)) return true;
  if (
    feed.feed_type === 'youtube' &&
    Boolean(draft.include_shorts) !== Boolean(feed.include_shorts)
  ) {
    return true;
  }
  if (
    feed.feed_type === 'rss' &&
    Boolean(draft.fetch_full_content) !== Boolean(feed.fetch_full_content)
  ) {
    return true;
  }
  if (feed.feed_type === 'podcast' && isPodcastSettingsDraftDirty(feed, draft.podcast)) {
    return true;
  }
  return false;
}

export interface BoardSettingsDraft {
  title: string;
  orderMode: BoardOrderMode;
  pollInterval: string | number | null;
}

export function isBoardSettingsDraftDirty(
  board: Pick<Board, 'title' | 'order_mode' | 'poll_interval'>,
  draft: BoardSettingsDraft,
): boolean {
  return (
    trimmedText(draft.title) !== trimmedText(board.title) ||
    draft.orderMode !== board.order_mode ||
    isNumericFieldDirty(draft.pollInterval, board.poll_interval)
  );
}

export interface EntryEditDraft {
  kind: EntryKind;
  title: string;
  creators: string;
  publishedDate: string;
  releaseYear: string | number | null;
  summary: string;
  url: string;
  thumbnailUrl: string;
  doi: string;
  arxiv: string;
  isbn: string;
}

function findIdentifierValue(entry: CatalogEntry, scheme: string): string {
  return entry.identifiers.find((i) => i.scheme === scheme)?.value ?? '';
}

export function createEntryEditDraft(entry: CatalogEntry): EntryEditDraft {
  return {
    kind: entry.kind,
    title: entry.title,
    creators: entry.creators.join(', '),
    publishedDate: formatIsoDateInput(entry.published_at),
    releaseYear: entry.release_year != null ? String(entry.release_year) : '',
    summary: entry.summary ?? '',
    url: entry.url ?? '',
    thumbnailUrl: entry.thumbnail_url ?? '',
    doi: findIdentifierValue(entry, 'doi'),
    arxiv: findIdentifierValue(entry, 'arxiv'),
    isbn: findIdentifierValue(entry, 'isbn'),
  };
}

function arraysEqual(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

export function isEntryEditDraftDirty(
  baseline: CatalogEntry | EntryEditDraft,
  draft: EntryEditDraft,
): boolean {
  const initial: EntryEditDraft =
    'identifiers' in baseline ? createEntryEditDraft(baseline) : baseline;
  if (draft.kind !== initial.kind) return true;
  if (trimmedText(draft.title) !== trimmedText(initial.title)) return true;
  if (trimmedText(draft.summary) !== trimmedText(initial.summary)) return true;
  if (normalizedUrl(draft.url) !== normalizedUrl(initial.url)) return true;
  if (normalizedUrl(draft.thumbnailUrl) !== normalizedUrl(initial.thumbnailUrl)) return true;
  if (draft.kind === 'artist') return false;
  if (!arraysEqual(parseCsvList(draft.creators), parseCsvList(initial.creators))) return true;
  if (trimmedText(draft.publishedDate) !== trimmedText(initial.publishedDate)) return true;
  if (trimmedText(draft.releaseYear) !== trimmedText(initial.releaseYear)) return true;
  if (trimmedText(draft.doi) !== trimmedText(initial.doi)) return true;
  if (trimmedText(draft.arxiv) !== trimmedText(initial.arxiv)) return true;
  if (trimmedText(draft.isbn) !== trimmedText(initial.isbn)) return true;
  return false;
}

export interface QuickLogFormDraft {
  title: string;
  creators: string;
  releaseYear: string | number | null;
  identifier: string;
  notes: string;
}

export function isQuickLogDraftDirty(draft: QuickLogFormDraft): boolean {
  return (
    trimmedText(draft.title).length > 0 ||
    trimmedText(draft.creators).length > 0 ||
    trimmedText(draft.releaseYear).length > 0 ||
    trimmedText(draft.identifier).length > 0 ||
    trimmedText(draft.notes).length > 0
  );
}

export interface QuickSaveUrlFormDraft {
  url: string;
  title: string;
  tags: string;
}

export function isQuickSaveUrlDraftDirty(draft: QuickSaveUrlFormDraft): boolean {
  return (
    trimmedText(draft.url).length > 0 ||
    trimmedText(draft.title).length > 0 ||
    trimmedText(draft.tags).length > 0
  );
}

export interface UploadDocumentDraft {
  hasFile: boolean;
  title: string;
  tags: string;
  kind: string;
}

export function isUploadDocumentDraftDirty(draft: UploadDocumentDraft): boolean {
  return (
    Boolean(draft.hasFile) ||
    trimmedText(draft.title).length > 0 ||
    trimmedText(draft.tags).length > 0 ||
    trimmedText(draft.kind).length > 0
  );
}

export interface CastPairingDraft {
  pairingCode: string;
  deviceName: string;
}

export function isCastPairingDraftDirty(draft: CastPairingDraft): boolean {
  return trimmedText(draft.pairingCode).length > 0 || trimmedText(draft.deviceName).length > 0;
}

/**
 * Returns true only when a pointer/mouse event targeted `dialogEl` itself at coordinates
 * strictly outside its bounding box (excluding vertical scrollbars and borders).
 */
export function isBackdropPointerHit(
  dialogEl: Pick<HTMLElement, 'getBoundingClientRect'> | null,
  e: Pick<MouseEvent, 'target' | 'clientX' | 'clientY'>,
): boolean {
  if (!dialogEl || (e.target as unknown) !== dialogEl) return false;
  const rect = dialogEl.getBoundingClientRect();
  return (
    e.clientX < rect.left ||
    e.clientX > rect.right ||
    e.clientY < rect.top ||
    e.clientY > rect.bottom
  );
}

/** Guards Escape handlers against non-Escape keys, already-handled events, and active IME composition. */
export function shouldIgnoreEscapeKey(
  e: Pick<KeyboardEvent, 'key' | 'defaultPrevented' | 'isComposing'> & { keyCode?: number },
): boolean {
  return e.key !== 'Escape' || e.defaultPrevented || e.isComposing || e.keyCode === 229;
}

export interface DiscardGuardOptions {
  isOpen: () => boolean;
  isDirty: () => boolean;
  isBusy?: () => boolean;
  getRestoreFocusEl?: () => HTMLElement | null;
  getFallbackFocusEl?: () => HTMLElement | null;
  onConfirmDiscard: () => void;
  onKeepEditing?: () => void;
}

export interface DiscardGuardController {
  isConfirming: () => boolean;
  requestClose: () => Promise<boolean>;
}

/**
 * Shared state machine for prompting before discarding unsaved changes.
 * Prevents re-entrant prompts, blocks dismissal while a request is busy, and awaits
 * Svelte's effect tick so ConfirmModal finishes closing before the host closes or re-shows.
 */
export function createDiscardGuard(opts: DiscardGuardOptions): DiscardGuardController {
  let confirming = false;

  return {
    isConfirming: () => confirming,
    async requestClose(): Promise<boolean> {
      if (!opts.isOpen() || confirming || opts.isBusy?.()) return false;
      if (!opts.isDirty()) {
        opts.onConfirmDiscard();
        return true;
      }
      confirming = true;
      try {
        const confirmed = await confirmDialog.ask({
          title: DISCARD_CHANGES_TITLE,
          message: DISCARD_CHANGES_MESSAGE,
          confirmLabel: DISCARD_CONFIRM_LABEL,
          cancelLabel: DISCARD_CANCEL_LABEL,
          destructive: true,
          triggerEl: opts.getRestoreFocusEl?.() ?? undefined,
          fallbackFocusEl: opts.getFallbackFocusEl?.() ?? undefined,
        });
        if (!opts.isOpen()) return false;
        await tick();
        if (!opts.isOpen()) return false;
        if (confirmed) {
          opts.onConfirmDiscard();
          return true;
        }
        opts.onKeepEditing?.();
        return false;
      } finally {
        confirming = false;
      }
    },
  };
}

interface RegisteredUnsavedSurface {
  isDirty: () => boolean;
  onDiscard?: () => void;
}

const unsavedSurfaces = new Map<symbol, RegisteredUnsavedSurface>();
let beforeUnloadAttached = false;
let confirmingNavigationDiscard = false;

function handleBeforeUnload(e: BeforeUnloadEvent): void {
  if (!hasAnyUnsavedChanges()) return;
  e.preventDefault();
  e.returnValue = '';
}

export function registerUnsavedSurface(isDirty: () => boolean, onDiscard?: () => void): () => void {
  const token = Symbol('unsaved-surface');
  unsavedSurfaces.set(token, { isDirty, onDiscard });
  if (!beforeUnloadAttached && typeof window !== 'undefined') {
    window.addEventListener('beforeunload', handleBeforeUnload);
    beforeUnloadAttached = true;
  }
  return () => {
    unsavedSurfaces.delete(token);
    if (unsavedSurfaces.size === 0 && beforeUnloadAttached && typeof window !== 'undefined') {
      window.removeEventListener('beforeunload', handleBeforeUnload);
      beforeUnloadAttached = false;
    }
  };
}

export function hasAnyUnsavedChanges(): boolean {
  for (const surface of unsavedSurfaces.values()) {
    if (surface.isDirty()) return true;
  }
  return false;
}

export async function confirmDiscardBeforeNavigate(): Promise<boolean> {
  if (!hasAnyUnsavedChanges()) return true;
  if (confirmingNavigationDiscard || confirmDialog.open) return false;
  confirmingNavigationDiscard = true;
  try {
    const confirmed = await confirmDialog.ask({
      title: DISCARD_CHANGES_TITLE,
      message: DISCARD_CHANGES_MESSAGE,
      confirmLabel: DISCARD_CONFIRM_LABEL,
      cancelLabel: DISCARD_CANCEL_LABEL,
      destructive: true,
    });
    if (!confirmed) return false;
    await tick();
    for (const surface of Array.from(unsavedSurfaces.values())) {
      if (surface.isDirty()) {
        surface.onDiscard?.();
      }
    }
    return true;
  } finally {
    confirmingNavigationDiscard = false;
  }
}
