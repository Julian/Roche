// Strongly-typed `/api/v1/*` API client built over `./client` and Rust-generated `./types`.
// Preserves exact `api.{get,post,patch,put,delete}` call shapes for request spies and CSRF retry.

import { api, buildQuery } from './client';
import type {
  AddAudioQueueItemRequest,
  AddCollectionEntryRequest,
  AddItemTagRequest,
  AntennaPodImportReport,
  ArchiveBatchRequest,
  ArchiveBatchResponse,
  AttachFoundInRequest,
  AttachFoundInResponse,
  AudioQueueResponse,
  BackgroundQuery,
  Board,
  BoardDismissViewRequest,
  BoardDismissViewResponse,
  BoardItemsPagePayload,
  BoardItemsQuery,
  BoardItemState,
  BoardPreviewsRequest,
  BoardPreviewsResponse,
  BoardPromoteAction,
  BoardPromoteViewResponse,
  BoardReaderRichPayload,
  BoardsListResponse,
  BoardUndismissViewRequest,
  BoardUndismissViewResponse,
  CatalogEntry,
  CollectionGeneratorState,
  CollectionSummary,
  ConsumptionLogView,
  ControlTvRequest,
  CreateBoardRequest,
  CreateCollectionRequest,
  CreateFeedRequest,
  DeArrowBrandingRequest,
  DeArrowBrandingResponse,
  DiaryPagePayload,
  DiaryPageQuery,
  EntryDetailRichPayload,
  EntryDetailRichQuery,
  EntryDetailView,
  EntryLinksResponse,
  EntryLogRequest,
  EntryLogResponse,
  EntryQueueToggleOutcome,
  EntryQueueToggleRequest,
  EntryRebroadcastResponse,
  EpubPackageResponse,
  EpubRenderedChapter,
  EpubSearchResponse,
  Feed,
  FeedBackfillRequest,
  FeedBackfillResponse,
  FeedLinkMutationRequest,
  FeedLinksResponse,
  FeedLinkView,
  FeedsListResponse,
  FetchFullContentRequest,
  FinishItemRequest,
  FinishItemResponse,
  FoundInSource,
  GeneratorAdvanceRequest,
  GeneratorAdvanceResponse,
  GeneratorUpdateRequest,
  HomePayload,
  InboxPagePayload,
  ItemDetail,
  ItemFilter,
  ItemLookupResponse,
  ItemReaderPayload,
  ItemReaderQuery,
  LinkCandidatesResponse,
  LinkEntriesRequest,
  LinkRebroadcastRequest,
  ListDetailPayload,
  ListDetailQuery,
  ListsOverviewPayload,
  ListsOverviewQuery,
  MergeEntryRequest,
  OpmlImportResponse,
  PairTvDeviceRequest,
  PlayTvRequest,
  QueueTvRequest,
  QueuesPayload,
  QuickLogRequest,
  QuickLogResponse,
  RankSessionApiQuery,
  RankSessionPayload,
  RankSubmitRequest,
  RankSubmitResponse,
  RebroadcastScanRequest,
  RebroadcastScanSummary,
  RefreshAllResponse,
  ReorderAudioQueueRequest,
  ResolveAddListEntryRequest,
  ResolveAddListEntryResponse,
  RestoreBatchRequest,
  RestoreBatchResponse,
  RichSearchPayload,
  SaveItemRequest,
  SaveItemResponse,
  SessionStatus,
  SimulcastScanReport,
  SimulcastScanRequest,
  SyncStatus,
  TagsListResponse,
  TvControlResponse,
  TvDevicesResponse,
  TvPairResponse,
  TvPlayResponse,
  TvQueueResponse,
  TvStatusResponse,
  UndoInlineQueueRequest,
  UndoInlineQueueResponse,
  UnfinishItemRequest,
  UpdateBoardRequest,
  UpdateDiaryLogRequest,
  UpdateEntryRequest,
  UpdateFeedRequest,
  UpdateItemRequest,
  UploadDocumentQuery,
  UpsertEntryInput,
  UpsertEntryResponse,
  WantCompleteRequest,
  WantCompleteResponse,
  WebLoginRequest,
  WebLoginResponse,
} from './types';

const enc = encodeURIComponent;

type MutateOpts = Parameters<typeof api.post>[2];

function getJson<T>(path: string, signal?: AbortSignal): Promise<T> {
  return signal ? api.get<T>(path, signal) : api.get<T>(path);
}

function postJson<T>(path: string, body?: unknown, opts?: MutateOpts): Promise<T> {
  if (opts) return api.post<T>(path, body, opts);
  if (body !== undefined) return api.post<T>(path, body);
  return api.post<T>(path);
}

function patchJson<T>(path: string, body?: unknown, opts?: MutateOpts): Promise<T> {
  if (opts) return api.patch<T>(path, body, opts);
  if (body !== undefined) return api.patch<T>(path, body);
  return api.patch<T>(path);
}

function queryString(
  params?: Record<string, string | number | boolean | null | undefined>,
): string {
  return params ? buildQuery(params) : '';
}

export type InboxQueryParams = ItemFilter;

export const endpoints = {
  auth: {
    session(signal?: AbortSignal): Promise<SessionStatus> {
      return getJson<SessionStatus>('/api/v1/auth/session', signal);
    },
    login(body: WebLoginRequest): Promise<WebLoginResponse> {
      return api.post<WebLoginResponse>('/api/v1/auth/login', body, {
        skipUnauthorizedHandler: true,
      });
    },
    loginTailscale(): Promise<WebLoginResponse> {
      return api.post<WebLoginResponse>(
        '/api/v1/auth/login/tailscale',
        {},
        {
          skipUnauthorizedHandler: true,
        },
      );
    },
    logout(): Promise<void> {
      return api.post<void>('/api/v1/auth/logout', undefined, {
        skipUnauthorizedHandler: true,
      });
    },
  },

  home: {
    get(signal?: AbortSignal): Promise<HomePayload> {
      return getJson<HomePayload>('/api/v1/home', signal);
    },
    searchRich(q: string, limit = 24, signal?: AbortSignal): Promise<RichSearchPayload> {
      const qs = buildQuery({ q, limit });
      return getJson<RichSearchPayload>(`/api/v1/search/rich${qs}`, signal);
    },
  },

  refresh: {
    all(): Promise<RefreshAllResponse> {
      return api.post<RefreshAllResponse>('/api/v1/refresh-all', {});
    },
  },

  sync: {
    status(signal?: AbortSignal): Promise<SyncStatus> {
      return getJson<SyncStatus>('/api/v1/sync/status', signal);
    },
  },

  tags: {
    list(signal?: AbortSignal): Promise<TagsListResponse> {
      return getJson<TagsListResponse>('/api/v1/tags', signal);
    },
  },

  media: {
    url(mediaId: string): string {
      return `/api/v1/media/${enc(mediaId)}`;
    },
  },

  documents: {
    upload(
      file: Blob | ArrayBuffer | ArrayBufferView,
      query?: UploadDocumentQuery,
      opts?: { signal?: AbortSignal; contentType?: string },
    ): Promise<SaveItemResponse> {
      const qs = query ? buildQuery(query) : '';
      return api.post<SaveItemResponse>(`/api/v1/documents/upload${qs}`, file, {
        contentType: opts?.contentType ?? 'application/octet-stream',
        signal: opts?.signal,
      });
    },
  },

  items: {
    inbox(params: InboxQueryParams, signal?: AbortSignal): Promise<InboxPagePayload> {
      return getJson<InboxPagePayload>(`/api/v1/items/inbox${queryString(params)}`, signal);
    },
    lookup(url: string, signal?: AbortSignal): Promise<ItemLookupResponse> {
      const qs = buildQuery({ url });
      return getJson<ItemLookupResponse>(`/api/v1/items/lookup${qs}`, signal);
    },
    save(body: SaveItemRequest, foundIn?: FoundInSource | null): Promise<SaveItemResponse> {
      const payload: SaveItemRequest =
        foundIn !== undefined && body.found_in === undefined
          ? { ...body, found_in: foundIn }
          : body;
      return api.post<SaveItemResponse>('/api/v1/items/save', payload);
    },
    attachFoundIn(id: string, body: AttachFoundInRequest): Promise<AttachFoundInResponse> {
      return api.post<AttachFoundInResponse>(`/api/v1/items/${enc(id)}/found-in`, body);
    },
    undoQueue(id: string, body: UndoInlineQueueRequest): Promise<UndoInlineQueueResponse> {
      return api.post<UndoInlineQueueResponse>(`/api/v1/items/${enc(id)}/undo-queue`, body);
    },
    update(id: string, body: UpdateItemRequest, opts?: MutateOpts): Promise<ItemDetail> {
      return patchJson<ItemDetail>(`/api/v1/items/${enc(id)}`, body, opts);
    },
    reader(id: string, opts?: ItemReaderQuery, signal?: AbortSignal): Promise<ItemReaderPayload> {
      const qs =
        opts?.view || opts?.edition ? buildQuery({ view: opts.view, edition: opts.edition }) : '';
      return getJson<ItemReaderPayload>(`/api/v1/items/${enc(id)}/reader${qs}`, signal);
    },
    epubPackage(id: string, signal?: AbortSignal): Promise<EpubPackageResponse> {
      return getJson<EpubPackageResponse>(`/api/v1/items/${enc(id)}/epub/package`, signal);
    },
    epubChapter(
      id: string,
      spineIndex: number,
      signal?: AbortSignal,
    ): Promise<EpubRenderedChapter> {
      const safeIdx = Number.isFinite(spineIndex) ? Math.max(0, Math.trunc(spineIndex)) : 0;
      return getJson<EpubRenderedChapter>(
        `/api/v1/items/${enc(id)}/epub/chapters/${safeIdx}`,
        signal,
      );
    },
    epubSearch(
      id: string,
      q: string,
      limit?: number | null,
      signal?: AbortSignal,
    ): Promise<EpubSearchResponse> {
      const qs = buildQuery({ q, limit });
      return getJson<EpubSearchResponse>(`/api/v1/items/${enc(id)}/epub/search${qs}`, signal);
    },
    audioUrl(id: string): string {
      return `/api/v1/items/${enc(id)}/audio`;
    },
    fetchFullContent(
      id: string,
      body?: FetchFullContentRequest,
      opts?: MutateOpts,
    ): Promise<ItemReaderPayload> {
      return postJson<ItemReaderPayload>(`/api/v1/items/${enc(id)}/fetch-full-content`, body, opts);
    },
    finish(id: string, body?: FinishItemRequest): Promise<FinishItemResponse> {
      return postJson<FinishItemResponse>(`/api/v1/items/${enc(id)}/finish`, body);
    },
    unfinish(id: string, body?: UnfinishItemRequest): Promise<ItemDetail> {
      return postJson<ItemDetail>(`/api/v1/items/${enc(id)}/unfinish`, body);
    },
    dismiss(id: string): Promise<ItemDetail> {
      return api.post<ItemDetail>(`/api/v1/items/${enc(id)}/dismiss`);
    },
    markNew(id: string): Promise<ItemDetail> {
      return api.post<ItemDetail>(`/api/v1/items/${enc(id)}/mark-new`);
    },
    dismissBatch(body: ArchiveBatchRequest, signal?: AbortSignal): Promise<ArchiveBatchResponse> {
      return signal
        ? api.post<ArchiveBatchResponse>('/api/v1/items/dismiss-batch', body, { signal })
        : api.post<ArchiveBatchResponse>('/api/v1/items/dismiss-batch', body);
    },
    restoreBatch(body: RestoreBatchRequest): Promise<RestoreBatchResponse> {
      return api.post<RestoreBatchResponse>('/api/v1/items/restore-batch', body);
    },
    addTag(itemId: string, body: AddItemTagRequest): Promise<ItemDetail> {
      return api.post<ItemDetail>(`/api/v1/items/${enc(itemId)}/tags`, body);
    },
    removeTag(itemId: string, tagId: string): Promise<void> {
      return api.delete<void>(`/api/v1/items/${enc(itemId)}/tags/${enc(tagId)}`);
    },
  },

  simulcast: {
    linkEntries(entryId: string, targetEntryId: string): Promise<EntryLinksResponse> {
      const body: LinkEntriesRequest = { target_entry_id: targetEntryId };
      return api.post<EntryLinksResponse>(`/api/v1/entries/${enc(entryId)}/links`, body);
    },
    unlinkEntryPair(entryId: string, targetEntryId: string): Promise<EntryLinksResponse> {
      return api.delete<EntryLinksResponse>(
        `/api/v1/entries/${enc(entryId)}/links/${enc(targetEntryId)}`,
      );
    },
    splitEntry(entryId: string): Promise<EntryLinksResponse> {
      return api.post<EntryLinksResponse>(`/api/v1/entries/${enc(entryId)}/split`);
    },
    searchLinkCandidates(
      entryId: string,
      q?: string | null,
      limit?: number | null,
      signal?: AbortSignal,
    ): Promise<LinkCandidatesResponse> {
      const qs = buildQuery({ q, limit });
      return getJson<LinkCandidatesResponse>(
        `/api/v1/entries/${enc(entryId)}/link-candidates${qs}`,
        signal,
      );
    },
    listFeedLinks(signal?: AbortSignal): Promise<FeedLinksResponse> {
      return getJson<FeedLinksResponse>('/api/v1/feed-links', signal);
    },
    createFeedLink(body: FeedLinkMutationRequest): Promise<FeedLinkView> {
      return api.post<FeedLinkView>('/api/v1/feed-links', body);
    },
    updateFeedLink(body: FeedLinkMutationRequest): Promise<FeedLinkView> {
      return api.patch<FeedLinkView>('/api/v1/feed-links', body);
    },
    deleteFeedLink(feedAId: string, feedBId: string): Promise<void> {
      return api.delete<void>(`/api/v1/feed-links/${enc(feedAId)}/${enc(feedBId)}`);
    },
    scanSimulcasts(body?: SimulcastScanRequest): Promise<SimulcastScanReport> {
      return postJson<SimulcastScanReport>('/api/v1/simulcast/scan', body);
    },
  },

  rebroadcast: {
    scan(body?: RebroadcastScanRequest): Promise<RebroadcastScanSummary> {
      return postJson<RebroadcastScanSummary>('/api/v1/rebroadcast/scan', body);
    },
    linkEntries(
      entryId: string,
      targetEntryId: string,
      hasUpdates = false,
    ): Promise<EntryRebroadcastResponse> {
      const body: LinkRebroadcastRequest = {
        target_entry_id: targetEntryId,
        has_updates: hasUpdates,
      };
      return api.post<EntryRebroadcastResponse>(
        `/api/v1/entries/${enc(entryId)}/rebroadcasts`,
        body,
      );
    },
    unlinkPair(entryId: string, targetEntryId: string): Promise<EntryRebroadcastResponse> {
      return api.delete<EntryRebroadcastResponse>(
        `/api/v1/entries/${enc(entryId)}/rebroadcasts/${enc(targetEntryId)}`,
      );
    },
    unlinkEntry(entryId: string): Promise<EntryRebroadcastResponse> {
      return api.post<EntryRebroadcastResponse>(
        `/api/v1/entries/${enc(entryId)}/rebroadcasts/unlink`,
      );
    },
    dismissCue(entryId: string): Promise<void> {
      return api.delete<void>(`/api/v1/entries/${enc(entryId)}/rebroadcast-cue`);
    },
    searchCandidates(
      entryId: string,
      q?: string | null,
      limit?: number | null,
      signal?: AbortSignal,
    ): Promise<LinkCandidatesResponse> {
      const qs = buildQuery({ q, limit });
      return getJson<LinkCandidatesResponse>(
        `/api/v1/entries/${enc(entryId)}/rebroadcast-candidates${qs}`,
        signal,
      );
    },
  },

  feeds: {
    exportUrl: '/api/v1/export/feeds' as const,
    list(signal?: AbortSignal): Promise<FeedsListResponse> {
      return getJson<FeedsListResponse>('/api/v1/feeds', signal);
    },
    create(body: CreateFeedRequest, opts?: BackgroundQuery): Promise<Feed> {
      const qs = opts?.background ? '?background=true' : '';
      return api.post<Feed>(`/api/v1/feeds${qs}`, body);
    },
    update(id: string, body: UpdateFeedRequest, opts?: BackgroundQuery): Promise<Feed> {
      const qs = opts?.background ? '?background=true' : '';
      return api.patch<Feed>(`/api/v1/feeds/${enc(id)}${qs}`, body);
    },
    delete(id: string): Promise<void> {
      return api.delete<void>(`/api/v1/feeds/${enc(id)}`);
    },
    refresh(id: string, opts?: BackgroundQuery): Promise<Feed> {
      const qs = opts?.background ? '?background=true' : '';
      return api.post<Feed>(`/api/v1/feeds/${enc(id)}/refresh${qs}`);
    },
    archive(id: string): Promise<Feed> {
      return api.post<Feed>(`/api/v1/feeds/${enc(id)}/archive`);
    },
    unarchive(id: string): Promise<Feed> {
      return api.post<Feed>(`/api/v1/feeds/${enc(id)}/unarchive`);
    },
    backfill(id: string, body: FeedBackfillRequest): Promise<FeedBackfillResponse> {
      return api.post<FeedBackfillResponse>(`/api/v1/feeds/${enc(id)}/backfill`, body);
    },
    importOpml(
      opml: string | Blob | ArrayBuffer | ArrayBufferView,
      opts?: BackgroundQuery,
    ): Promise<OpmlImportResponse> {
      const qs = opts?.background ? '?background=true' : '';
      if (typeof opml === 'string') {
        return api.post<OpmlImportResponse>(`/api/v1/import/opml${qs}`, { opml });
      }
      return api.post<OpmlImportResponse>(`/api/v1/import/opml${qs}`, opml, {
        contentType: 'application/xml',
      });
    },
    importAntennaPod(
      file: Blob | ArrayBuffer,
      opts?: { dryRun?: boolean; background?: boolean; signal?: AbortSignal },
    ): Promise<AntennaPodImportReport> {
      const qs = buildQuery({
        dry_run: opts?.dryRun,
        background: opts?.background,
      });
      return api.post<AntennaPodImportReport>(`/api/v1/import/antennapod${qs}`, file, {
        contentType: 'application/octet-stream',
        signal: opts?.signal,
      });
    },
  },

  boards: {
    list(signal?: AbortSignal): Promise<BoardsListResponse> {
      return getJson<BoardsListResponse>('/api/v1/boards', signal);
    },
    create(body: CreateBoardRequest): Promise<Board> {
      return api.post<Board>('/api/v1/boards', body);
    },
    update(id: string, body: UpdateBoardRequest): Promise<Board> {
      return api.patch<Board>(`/api/v1/boards/${enc(id)}`, body);
    },
    delete(id: string): Promise<void> {
      return api.delete<void>(`/api/v1/boards/${enc(id)}`);
    },
    refresh(id: string, opts?: BackgroundQuery): Promise<Board> {
      const qs = opts?.background ? '?background=true' : '';
      return api.post<Board>(`/api/v1/boards/${enc(id)}/refresh${qs}`);
    },
    archive(id: string): Promise<Board> {
      return api.post<Board>(`/api/v1/boards/${enc(id)}/archive`);
    },
    unarchive(id: string): Promise<Board> {
      return api.post<Board>(`/api/v1/boards/${enc(id)}/unarchive`);
    },
    items(
      id: string,
      params?: BoardItemsQuery,
      signal?: AbortSignal,
    ): Promise<BoardItemsPagePayload> {
      return getJson<BoardItemsPagePayload>(
        `/api/v1/boards/${enc(id)}/items${queryString(params)}`,
        signal,
      );
    },
    markSeen(boardId: string, externalId: string, opts?: MutateOpts): Promise<BoardItemState> {
      return postJson<BoardItemState>(
        `/api/v1/boards/${enc(boardId)}/items/${enc(externalId)}/seen`,
        undefined,
        opts,
      );
    },
    readerView(
      boardId: string,
      externalId: string,
      signal?: AbortSignal,
    ): Promise<BoardReaderRichPayload> {
      return getJson<BoardReaderRichPayload>(
        `/api/v1/boards/${enc(boardId)}/items/${enc(externalId)}/reader-view`,
        signal,
      );
    },
    dismissView(
      boardId: string,
      externalId: string,
      body?: BoardDismissViewRequest,
    ): Promise<BoardDismissViewResponse> {
      return postJson<BoardDismissViewResponse>(
        `/api/v1/boards/${enc(boardId)}/items/${enc(externalId)}/dismiss-view`,
        body,
      );
    },
    undismissView(
      boardId: string,
      externalId: string,
      body?: BoardUndismissViewRequest,
    ): Promise<BoardUndismissViewResponse> {
      return postJson<BoardUndismissViewResponse>(
        `/api/v1/boards/${enc(boardId)}/items/${enc(externalId)}/undismiss-view`,
        body,
      );
    },
    promoteView(
      boardId: string,
      externalId: string,
      action: BoardPromoteAction,
    ): Promise<BoardPromoteViewResponse> {
      return api.post<BoardPromoteViewResponse>(
        `/api/v1/boards/${enc(boardId)}/items/${enc(externalId)}/promote-view`,
        action,
      );
    },
    previews(urls: string[], signal?: AbortSignal): Promise<BoardPreviewsResponse> {
      const body: BoardPreviewsRequest = { urls };
      return api.post<BoardPreviewsResponse>('/api/v1/boards/previews', body, { signal });
    },
  },

  audioQueue: {
    get(signal?: AbortSignal): Promise<AudioQueueResponse> {
      return getJson<AudioQueueResponse>('/api/v1/audio-queue', signal);
    },
    addItem(body: AddAudioQueueItemRequest): Promise<AudioQueueResponse> {
      return api.post<AudioQueueResponse>('/api/v1/audio-queue/items', body);
    },
    reorder(entryIds: string[]): Promise<AudioQueueResponse> {
      const body: ReorderAudioQueueRequest = { entry_ids: entryIds };
      return api.put<AudioQueueResponse>('/api/v1/audio-queue/order', body);
    },
    removeItem(entryId: string): Promise<AudioQueueResponse> {
      return api.delete<AudioQueueResponse>(`/api/v1/audio-queue/items/${enc(entryId)}`);
    },
    clear(): Promise<AudioQueueResponse> {
      return api.delete<AudioQueueResponse>('/api/v1/audio-queue');
    },
  },

  tv: {
    listDevices(signal?: AbortSignal): Promise<TvDevicesResponse> {
      return getJson<TvDevicesResponse>('/api/v1/tv/devices', signal);
    },
    pair(body: PairTvDeviceRequest): Promise<TvPairResponse> {
      return api.post<TvPairResponse>('/api/v1/tv/devices/pair', body);
    },
    deleteDevice(id: string): Promise<void> {
      return api.delete<void>(`/api/v1/tv/devices/${enc(id)}`);
    },
    status(id: string, signal?: AbortSignal): Promise<TvStatusResponse> {
      return getJson<TvStatusResponse>(`/api/v1/tv/devices/${enc(id)}/status`, signal);
    },
    play(id: string, body: PlayTvRequest): Promise<TvPlayResponse> {
      return api.post<TvPlayResponse>(`/api/v1/tv/devices/${enc(id)}/play`, body);
    },
    queue(id: string, body: QueueTvRequest): Promise<TvQueueResponse> {
      return api.post<TvQueueResponse>(`/api/v1/tv/devices/${enc(id)}/queue`, body);
    },
    control(id: string, body: ControlTvRequest): Promise<TvControlResponse> {
      return api.post<TvControlResponse>(`/api/v1/tv/devices/${enc(id)}/control`, body);
    },
  },

  catalog: {
    listsOverview(
      params?: ListsOverviewQuery,
      signal?: AbortSignal,
    ): Promise<ListsOverviewPayload> {
      return getJson<ListsOverviewPayload>(
        `/api/v1/catalog/lists/overview${queryString(params)}`,
        signal,
      );
    },
    createList(body: CreateCollectionRequest): Promise<CollectionSummary> {
      return api.post<CollectionSummary>('/api/v1/catalog/lists', body);
    },
    listDetail(
      slug: string,
      params?: ListDetailQuery,
      signal?: AbortSignal,
    ): Promise<ListDetailPayload> {
      return getJson<ListDetailPayload>(
        `/api/v1/catalog/lists/${enc(slug)}/detail${queryString(params)}`,
        signal,
      );
    },
    addListEntry(slugOrId: string, body: AddCollectionEntryRequest): Promise<void> {
      return api.post<void>(`/api/v1/catalog/lists/${enc(slugOrId)}/entries`, body);
    },
    resolveAddListEntry(
      slug: string,
      body: ResolveAddListEntryRequest,
    ): Promise<ResolveAddListEntryResponse> {
      return api.post<ResolveAddListEntryResponse>(
        `/api/v1/catalog/lists/${enc(slug)}/entries/resolve`,
        body,
      );
    },
    removeListEntry(slugOrId: string, entryId: string): Promise<void> {
      return api.delete<void>(`/api/v1/catalog/lists/${enc(slugOrId)}/entries/${enc(entryId)}`);
    },
    updateGenerator(slug: string, body: GeneratorUpdateRequest): Promise<CollectionGeneratorState> {
      return api.patch<CollectionGeneratorState>(
        `/api/v1/catalog/lists/${enc(slug)}/generator`,
        body,
      );
    },
    finishGenerator(
      slug: string,
      body?: GeneratorAdvanceRequest,
    ): Promise<GeneratorAdvanceResponse> {
      return postJson<GeneratorAdvanceResponse>(
        `/api/v1/catalog/lists/${enc(slug)}/generator/finish`,
        body,
      );
    },
    abandonGenerator(
      slug: string,
      body?: GeneratorAdvanceRequest,
    ): Promise<GeneratorAdvanceResponse> {
      return postJson<GeneratorAdvanceResponse>(
        `/api/v1/catalog/lists/${enc(slug)}/generator/abandon`,
        body,
      );
    },
    upsertEntry(body: UpsertEntryInput): Promise<UpsertEntryResponse> {
      return api.post<UpsertEntryResponse>('/api/v1/catalog/entries', body);
    },
    updateEntry(id: string, body: UpdateEntryRequest): Promise<EntryDetailView> {
      return api.patch<EntryDetailView>(`/api/v1/catalog/entries/${enc(id)}`, body);
    },
    entryDetail(
      id: string,
      params?: EntryDetailRichQuery,
      signal?: AbortSignal,
    ): Promise<EntryDetailRichPayload> {
      const qs = params?.merge_preview ? buildQuery({ merge_preview: params.merge_preview }) : '';
      return getJson<EntryDetailRichPayload>(
        `/api/v1/catalog/entries/${enc(id)}/detail${qs}`,
        signal,
      );
    },
    enrichEntry(id: string): Promise<EntryDetailView> {
      return api.post<EntryDetailView>(`/api/v1/catalog/entries/${enc(id)}/enrich`);
    },
    refreshEntryMetadata(id: string): Promise<EntryDetailView> {
      return api.post<EntryDetailView>(`/api/v1/catalog/entries/${enc(id)}/refresh-metadata`);
    },
    toggleEntryQueue(id: string, body?: EntryQueueToggleRequest): Promise<EntryQueueToggleOutcome> {
      return postJson<EntryQueueToggleOutcome>(
        `/api/v1/catalog/entries/${enc(id)}/queue-toggle`,
        body,
      );
    },
    logEntry(id: string, body: EntryLogRequest): Promise<EntryLogResponse> {
      return api.post<EntryLogResponse>(`/api/v1/catalog/entries/${enc(id)}/log`, body);
    },
    mergeEntry(id: string, canonicalId: string): Promise<CatalogEntry> {
      const body: MergeEntryRequest = { canonical_id: canonicalId };
      return api.post<CatalogEntry>(`/api/v1/catalog/entries/${enc(id)}/merge`, body);
    },
    diaryPage(params?: DiaryPageQuery, signal?: AbortSignal): Promise<DiaryPagePayload> {
      return getJson<DiaryPagePayload>(`/api/v1/catalog/diary/page${queryString(params)}`, signal);
    },
    updateDiaryLog(id: string, body: UpdateDiaryLogRequest): Promise<ConsumptionLogView> {
      return api.patch<ConsumptionLogView>(`/api/v1/catalog/diary/${enc(id)}`, body);
    },
    deleteDiaryLog(id: string): Promise<void> {
      return api.delete<void>(`/api/v1/catalog/diary/${enc(id)}`);
    },
    quickLog(body: QuickLogRequest): Promise<QuickLogResponse> {
      return api.post<QuickLogResponse>('/api/v1/catalog/quick-log', body);
    },
    queues(sort?: string, signal?: AbortSignal): Promise<QueuesPayload> {
      const qs = sort ? buildQuery({ sort }) : '';
      return getJson<QueuesPayload>(`/api/v1/catalog/queues${qs}`, signal);
    },
    completeWant(
      queueSlug: string,
      entryId: string,
      body?: WantCompleteRequest,
    ): Promise<WantCompleteResponse> {
      return postJson<WantCompleteResponse>(
        `/api/v1/catalog/want/${enc(queueSlug)}/complete/${enc(entryId)}`,
        body,
      );
    },
    removeWant(queueSlug: string, entryId: string): Promise<CatalogEntry> {
      return api.delete<CatalogEntry>(`/api/v1/catalog/want/${enc(queueSlug)}/${enc(entryId)}`);
    },
    rankSession(
      slug: string,
      params?: RankSessionApiQuery,
      signal?: AbortSignal,
    ): Promise<RankSessionPayload> {
      return getJson<RankSessionPayload>(
        `/api/v1/catalog/rank/${enc(slug)}/session${queryString(params)}`,
        signal,
      );
    },
    submitRank(slug: string, body: RankSubmitRequest): Promise<RankSubmitResponse> {
      return api.post<RankSubmitResponse>(`/api/v1/catalog/rank/${enc(slug)}/submit`, body);
    },
    undoComparison(id: string): Promise<void> {
      return api.post<void>(`/api/v1/catalog/comparisons/${enc(id)}/undo`);
    },
  },

  dearrow: {
    branding(body: DeArrowBrandingRequest, signal?: AbortSignal): Promise<DeArrowBrandingResponse> {
      return api.post<DeArrowBrandingResponse>('/api/v1/dearrow/branding', body, { signal });
    },
  },
};
