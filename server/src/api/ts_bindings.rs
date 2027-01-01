#![expect(clippy::unwrap_used)]

use std::{
    collections::{BTreeSet, HashSet},
    fmt::Write as _,
    path::PathBuf,
};

use roche_core::{
    boards::{BoardOrderMode, BoardType, DiscussionLink},
    crdt::EpubReadingPosition,
    dearrow::{DeArrowBranding, DeArrowPresentation, DeArrowThumbnailSource, DeArrowTitleSource},
    domain::{
        AudioQueuePlacement, CollectionRole, ConsumptionStatus, ContentType, EntryIdentifier,
        EntryKind, EntryTriageState, FeedType, HexColor, InboxState, ItemSortField, ItemStatus,
        ItemStatusFilter, ListStatusFilter, MediaType, NewEpisodesAction, PodcastFeedSettings,
        PodcastFeedSettingsPatch, ProgressSource, SortOrder, VolumeBoost,
    },
    epub::{
        EpubIdentifier, EpubLandmarks, EpubMetadata, EpubPackage, EpubRenderedChapter,
        EpubSearchMatch, EpubSpineItem, EpubTocEntry, EpubVersion,
    },
    feeds::{AntennaPodImportReport, PodcastChapter, PodcastEpisodeMeta},
    fetch_error::{ArticleFetchError, ArticleFetchErrorKind},
    found_in::FoundInSource,
    ranking::Score,
    rebroadcast::RebroadcastLinkOrigin,
    simulcast::{EntryLinkOrigin, FeedLinkOrigin, LinkStatus},
    simulcast_match::FeedMatchReason,
};
use ts_rs::{Config, TS};

use super::{
    BackgroundQuery,
    audio_queue::{AddAudioQueueItemRequest, ReorderAudioQueueRequest},
    auth::{SessionStatusResponse, WebLoginRequest, WebLoginResponse},
    boards::{BoardItemsPagePayload, BoardItemsQuery, BoardsListResponse, UpdateBoardRequest},
    catalog::{
        AddCollectionEntryRequest, CreateCollectionRequest, GeneratorAdvanceRequest,
        GeneratorAdvanceResponse, GeneratorUpdateRequest, MergeEntryRequest, UpdateDiaryLogRequest,
        UpsertEntryResponse,
    },
    dearrow::DeArrowBrandingRequest,
    documents::{EpubSearchQuery, UploadDocumentQuery},
    feeds::{BackfillFeedRequest, CreateFeedRequest, FeedsListResponse, OpmlImportResponse},
    items::{
        AddItemTagRequest, ArchiveBatchRequest, ArchiveBatchResponse, AttachFoundInRequest,
        AttachFoundInResponse, ItemLookupResponse, RestoreBatchRequest, RestoreBatchResponse,
        SaveItemRequest, SaveItemResponse, UndoInlineQueueRequest, UndoInlineQueueResponse,
        UpdateItemRequest,
    },
    previews::BoardPreviewsRequest,
    rebroadcast::{EntryRebroadcastResponse, LinkRebroadcastRequest, RebroadcastScanRequest},
    simulcast::{
        EntryLinksResponse, FeedLinkMutationRequest, FeedLinksResponse, LinkCandidateItem,
        LinkCandidatesResponse, LinkEntriesRequest, SimulcastScanRequest,
    },
    tags::TagsListResponse,
    tv::{
        ControlTvRequest, PairTvDeviceRequest, PlayTvRequest, QueueTvRequest, TvDevicesResponse,
        TvPairResponse,
    },
    views::{
        AudioQueueResponse, BoardDismissViewRequest, BoardDismissViewResponse,
        BoardPromoteViewResponse, BoardReaderRichPayload, BoardUndismissViewRequest,
        BoardUndismissViewResponse, DiaryPagePayload, DiaryPageQuery, EntryDetailRichPayload,
        EntryDetailRichQuery, EntryLogRequest, EntryLogResponse, EntryParentListLink,
        EntryQueueToggleRequest, FetchFullContentRequest, FinishItemRequest, FinishItemResponse,
        HomePayload, HomeQueueItem, InboxPagePayload, ItemReaderPayload, ItemReaderQuery,
        ListDetailPayload, ListDetailQuery, ListsOverviewPayload, ListsOverviewQuery, PdfMode,
        QueuesPayload, QuickLogApiResponse, RankSessionApiQuery, RankSessionPayload,
        RankSubmitRequest, RankSubmitResponse, ReaderAudioSource, ReaderDiscussionLink,
        ReaderFoundInLink, ReaderLinkedSource, ReaderNewerEditionHint, ReaderRebroadcastEdition,
        ReaderRebroadcastInfo, ReaderStandaloneRebroadcast, ReaderVideoSource, RefreshAllResponse,
        ResolveAddListEntryRequest, ResolveAddListEntryResponse, RichSearchPayload,
        UnfinishItemRequest, WantCompleteRequest, WantCompleteResponse,
        links::{WebExternalLink, WebLinkIcon},
    },
};
use crate::{
    db::{
        Board, BoardItemState, BoardItemView, BoardPromoteAction, CatalogEntry,
        CollectionGeneratorState, CollectionSummary, ComparisonRecord, ConsumptionLogRow,
        ConsumptionLogView, EntryDetailView, Feed, FeedLinkView, Item, ItemFilter, Media, Tag,
        TvDeviceSummary, UpsertEntryInput, WantSearchMatch,
    },
    service::{
        BoardDismissOutcome, BoardPreviewsResponse, BoardPromoteResult, BoardReaderFallbackReason,
        BoardReaderView, CreateBoardInput, DeArrowBrandingResponse, DiscoveredEntryLinkView,
        EntryListAppearance, EntryQueueToggleOutcome, EpubPackageResponse, EpubSearchResponse,
        FeedBackfillResult, FeedLinkSuggestionView, InProgressRow, ItemDetail,
        MAX_BOARD_PREVIEW_BATCH_URLS, QuickLogInput, RankedCollectionView, RankedEntryRow,
        RebroadcastScanSummary, SimulcastScanReport, SyncStatus, TvControlAction, TvControlResult,
        TvDeviceStatus, TvPlayResult, TvQueueResult, UpdateEntryPatch, UpdateFeedInput,
        WorkspaceSearchResults,
        enrich::{AlbumTrack, DiscographyAlbum},
        smarttube::{TvPlaybackState, TvPlaybackStatus},
    },
};

struct GeneratedBundle {
    content: String,
    declared_names: HashSet<String>,
    referenced_names: BTreeSet<String>,
}

fn push_decl<T: TS + 'static>(cfg: &Config, bundle: &mut GeneratedBundle) {
    let ident = T::ident(cfg);
    assert!(
        bundle.declared_names.insert(ident.clone()),
        "Duplicate TypeScript declaration generated for `{ident}`"
    );
    for dep in T::dependencies(cfg) {
        bundle.referenced_names.insert(dep.ts_name);
    }
    let decl = T::decl(cfg);
    let _ = writeln!(bundle.content, "export {decl}\n");
}

#[expect(clippy::too_many_lines)]
fn render_web_ts_bindings() -> GeneratedBundle {
    let cfg = Config::new().with_large_int("number");
    let mut bundle = GeneratedBundle {
        content: String::from(
            "// AUTO-GENERATED from Rust DTOs via `ts-rs` (`server/src/api/ts_bindings.rs`).\n\
             // Do not edit manually. Regenerate with:\n\
             //   ROCHE_UPDATE_TS_BINDINGS=1 SQLX_OFFLINE=true cargo test -p roche-server web_ts_bindings_are_up_to_date\n\n\
             export type TierLetter = \"S\" | \"A\" | \"B\" | \"C\" | \"D\";\n\n\
             export type ItemMetadata = PodcastEpisodeMeta & { fetch_error?: ArticleFetchError | null, found_in?: Array<FoundInSource>, epub_position?: EpubReadingPosition | null } & Record<string, unknown>;\n\n",
        ),
        declared_names: HashSet::from(["TierLetter".to_owned(), "ItemMetadata".to_owned()]),
        referenced_names: BTreeSet::new(),
    };

    let _ = writeln!(
        bundle.content,
        "export const WANT_TO_READ_COLLECTION_ID = {wtr_id:?};\n\
         export const WANT_TO_READ_SLUG = {wtr_slug:?};\n\
         export const IN_PROGRESS_MIN_PROGRESS = {in_prog};\n\
         export const READER_AUTO_READ_THRESHOLD = {auto_read};\n\
         export const MIN_K = {min_k};\n\
         export const MAX_K_DEFAULT = {max_k};\n\
         export const FOCUSED_REFINE_EXTENSION_ROUNDS = {focused_refine_ext};\n\
         export const FOCUSED_REFINE_MIN_EXTRA_ROUNDS = {focused_refine_min};\n\
         export const MAX_FOCUSED_CUSTOM_ROUNDS = {max_focused_custom_rounds};\n\
         export const MAX_SIMULCAST_GROUP_SIZE = {max_simulcast};\n\
         export const MAX_REBROADCAST_CHAIN_SIZE = {max_rebroadcast};\n\
         export const MAX_DEARROW_BATCH_VIDEO_IDS = {max_dearrow_batch};\n\
         export const MAX_BOARD_PREVIEW_BATCH_URLS = {max_board_preview_batch};\n\
         export const MAX_BATCH_DISMISS_IDS = {max_batch_dismiss_ids};\n",
        wtr_id = roche_core::identity::WANT_TO_READ_COLLECTION_ID,
        wtr_slug = roche_core::identity::WANT_TO_READ_SLUG,
        in_prog = roche_core::domain::IN_PROGRESS_MIN_PROGRESS,
        auto_read = roche_core::domain::READER_AUTO_READ_THRESHOLD,
        min_k = roche_core::ranking::MIN_K,
        max_k = roche_core::ranking::MAX_K_DEFAULT,
        focused_refine_ext = roche_core::ranking::FOCUSED_REFINE_EXTENSION_ROUNDS,
        focused_refine_min = roche_core::ranking::FOCUSED_REFINE_MIN_EXTRA_ROUNDS,
        max_focused_custom_rounds = roche_core::ranking::MAX_FOCUSED_CUSTOM_ROUNDS,
        max_simulcast = roche_core::simulcast::MAX_SIMULCAST_GROUP_SIZE,
        max_rebroadcast = roche_core::rebroadcast::MAX_REBROADCAST_CHAIN_SIZE,
        max_dearrow_batch = roche_core::dearrow::MAX_DEARROW_BATCH_VIDEO_IDS,
        max_board_preview_batch = MAX_BOARD_PREVIEW_BATCH_URLS,
        max_batch_dismiss_ids = roche_core::domain::MAX_BATCH_DISMISS_IDS,
    );

    // --- Domain Enums ---
    push_decl::<EntryKind>(&cfg, &mut bundle);
    push_decl::<ContentType>(&cfg, &mut bundle);
    push_decl::<MediaType>(&cfg, &mut bundle);
    push_decl::<FeedType>(&cfg, &mut bundle);
    push_decl::<ItemStatus>(&cfg, &mut bundle);
    push_decl::<ItemStatusFilter>(&cfg, &mut bundle);
    push_decl::<InboxState>(&cfg, &mut bundle);
    push_decl::<EntryTriageState>(&cfg, &mut bundle);
    push_decl::<ConsumptionStatus>(&cfg, &mut bundle);
    push_decl::<CollectionRole>(&cfg, &mut bundle);
    push_decl::<ListStatusFilter>(&cfg, &mut bundle);
    push_decl::<ItemSortField>(&cfg, &mut bundle);
    push_decl::<SortOrder>(&cfg, &mut bundle);
    push_decl::<ProgressSource>(&cfg, &mut bundle);
    push_decl::<BoardType>(&cfg, &mut bundle);
    push_decl::<BoardOrderMode>(&cfg, &mut bundle);
    push_decl::<NewEpisodesAction>(&cfg, &mut bundle);
    push_decl::<VolumeBoost>(&cfg, &mut bundle);
    push_decl::<AudioQueuePlacement>(&cfg, &mut bundle);
    push_decl::<WebLinkIcon>(&cfg, &mut bundle);
    push_decl::<PdfMode>(&cfg, &mut bundle);
    push_decl::<BoardReaderFallbackReason>(&cfg, &mut bundle);
    push_decl::<ArticleFetchErrorKind>(&cfg, &mut bundle);
    push_decl::<TvPlaybackStatus>(&cfg, &mut bundle);
    push_decl::<TvControlAction>(&cfg, &mut bundle);
    push_decl::<LinkStatus>(&cfg, &mut bundle);
    push_decl::<FeedLinkOrigin>(&cfg, &mut bundle);
    push_decl::<EntryLinkOrigin>(&cfg, &mut bundle);
    push_decl::<FeedMatchReason>(&cfg, &mut bundle);
    push_decl::<EpubVersion>(&cfg, &mut bundle);

    // --- Core & Shared Wire Models ---
    push_decl::<HexColor>(&cfg, &mut bundle);
    push_decl::<PodcastChapter>(&cfg, &mut bundle);
    push_decl::<PodcastEpisodeMeta>(&cfg, &mut bundle);
    push_decl::<ArticleFetchError>(&cfg, &mut bundle);
    push_decl::<PodcastFeedSettings>(&cfg, &mut bundle);
    push_decl::<PodcastFeedSettingsPatch>(&cfg, &mut bundle);
    push_decl::<WebExternalLink>(&cfg, &mut bundle);
    push_decl::<DiscussionLink>(&cfg, &mut bundle);
    push_decl::<FoundInSource>(&cfg, &mut bundle);
    push_decl::<EntryIdentifier>(&cfg, &mut bundle);
    push_decl::<Score>(&cfg, &mut bundle);
    push_decl::<EpubReadingPosition>(&cfg, &mut bundle);
    push_decl::<EpubIdentifier>(&cfg, &mut bundle);
    push_decl::<EpubMetadata>(&cfg, &mut bundle);
    push_decl::<EpubSpineItem>(&cfg, &mut bundle);
    push_decl::<EpubTocEntry>(&cfg, &mut bundle);
    push_decl::<EpubLandmarks>(&cfg, &mut bundle);
    push_decl::<EpubPackage>(&cfg, &mut bundle);
    push_decl::<EpubRenderedChapter>(&cfg, &mut bundle);
    push_decl::<EpubSearchMatch>(&cfg, &mut bundle);
    push_decl::<EpubPackageResponse>(&cfg, &mut bundle);
    push_decl::<EpubSearchResponse>(&cfg, &mut bundle);

    // --- Auth & Sync ---
    push_decl::<SessionStatusResponse>(&cfg, &mut bundle);
    push_decl::<WebLoginRequest>(&cfg, &mut bundle);
    push_decl::<WebLoginResponse>(&cfg, &mut bundle);
    push_decl::<SyncStatus>(&cfg, &mut bundle);
    push_decl::<RefreshAllResponse>(&cfg, &mut bundle);

    // --- Tags, Media, Feeds & Items ---
    push_decl::<Tag>(&cfg, &mut bundle);
    push_decl::<TagsListResponse>(&cfg, &mut bundle);
    push_decl::<Media>(&cfg, &mut bundle);
    push_decl::<Feed>(&cfg, &mut bundle);
    push_decl::<FeedsListResponse>(&cfg, &mut bundle);
    push_decl::<CreateFeedRequest>(&cfg, &mut bundle);
    push_decl::<UpdateFeedInput>(&cfg, &mut bundle);
    push_decl::<OpmlImportResponse>(&cfg, &mut bundle);
    push_decl::<AntennaPodImportReport>(&cfg, &mut bundle);
    push_decl::<BackfillFeedRequest>(&cfg, &mut bundle);
    push_decl::<FeedBackfillResult>(&cfg, &mut bundle);
    push_decl::<Item>(&cfg, &mut bundle);
    push_decl::<ItemDetail>(&cfg, &mut bundle);
    push_decl::<ItemLookupResponse>(&cfg, &mut bundle);
    push_decl::<SaveItemResponse>(&cfg, &mut bundle);
    push_decl::<InboxPagePayload>(&cfg, &mut bundle);
    push_decl::<SaveItemRequest>(&cfg, &mut bundle);
    push_decl::<AttachFoundInRequest>(&cfg, &mut bundle);
    push_decl::<AttachFoundInResponse>(&cfg, &mut bundle);
    push_decl::<UndoInlineQueueRequest>(&cfg, &mut bundle);
    push_decl::<UndoInlineQueueResponse>(&cfg, &mut bundle);
    push_decl::<UpdateItemRequest>(&cfg, &mut bundle);
    push_decl::<ArchiveBatchRequest>(&cfg, &mut bundle);
    push_decl::<ArchiveBatchResponse>(&cfg, &mut bundle);
    push_decl::<RestoreBatchRequest>(&cfg, &mut bundle);
    push_decl::<RestoreBatchResponse>(&cfg, &mut bundle);
    push_decl::<AddItemTagRequest>(&cfg, &mut bundle);

    // --- Synced Audio Queue ---
    push_decl::<AudioQueueResponse>(&cfg, &mut bundle);
    push_decl::<AddAudioQueueItemRequest>(&cfg, &mut bundle);
    push_decl::<ReorderAudioQueueRequest>(&cfg, &mut bundle);

    // --- Catalog, Lists, Diary & Ranking ---
    push_decl::<CatalogEntry>(&cfg, &mut bundle);
    push_decl::<UpsertEntryInput>(&cfg, &mut bundle);
    push_decl::<UpsertEntryResponse>(&cfg, &mut bundle);
    push_decl::<UpdateEntryPatch>(&cfg, &mut bundle);
    push_decl::<ConsumptionLogRow>(&cfg, &mut bundle);
    push_decl::<ConsumptionLogView>(&cfg, &mut bundle);
    push_decl::<ComparisonRecord>(&cfg, &mut bundle);
    push_decl::<CollectionSummary>(&cfg, &mut bundle);
    push_decl::<CollectionGeneratorState>(&cfg, &mut bundle);
    push_decl::<RankedEntryRow>(&cfg, &mut bundle);
    push_decl::<RankedCollectionView>(&cfg, &mut bundle);
    push_decl::<EntryDetailView>(&cfg, &mut bundle);
    push_decl::<EntryListAppearance>(&cfg, &mut bundle);
    push_decl::<AlbumTrack>(&cfg, &mut bundle);
    push_decl::<DiscographyAlbum>(&cfg, &mut bundle);
    push_decl::<EntryParentListLink>(&cfg, &mut bundle);
    push_decl::<WantSearchMatch>(&cfg, &mut bundle);
    push_decl::<CreateCollectionRequest>(&cfg, &mut bundle);
    push_decl::<AddCollectionEntryRequest>(&cfg, &mut bundle);
    push_decl::<ResolveAddListEntryRequest>(&cfg, &mut bundle);
    push_decl::<ResolveAddListEntryResponse>(&cfg, &mut bundle);
    push_decl::<EntryQueueToggleRequest>(&cfg, &mut bundle);
    push_decl::<EntryQueueToggleOutcome>(&cfg, &mut bundle);
    push_decl::<EntryLogRequest>(&cfg, &mut bundle);
    push_decl::<EntryLogResponse>(&cfg, &mut bundle);
    push_decl::<UpdateDiaryLogRequest>(&cfg, &mut bundle);
    push_decl::<MergeEntryRequest>(&cfg, &mut bundle);
    push_decl::<GeneratorUpdateRequest>(&cfg, &mut bundle);
    push_decl::<GeneratorAdvanceRequest>(&cfg, &mut bundle);
    push_decl::<GeneratorAdvanceResponse>(&cfg, &mut bundle);
    push_decl::<QuickLogInput>(&cfg, &mut bundle);
    push_decl::<QuickLogApiResponse>(&cfg, &mut bundle);
    push_decl::<WantCompleteRequest>(&cfg, &mut bundle);
    push_decl::<WantCompleteResponse>(&cfg, &mut bundle);

    // --- Boards ---
    push_decl::<Board>(&cfg, &mut bundle);
    push_decl::<BoardsListResponse>(&cfg, &mut bundle);
    push_decl::<CreateBoardInput>(&cfg, &mut bundle);
    push_decl::<UpdateBoardRequest>(&cfg, &mut bundle);
    push_decl::<BoardItemState>(&cfg, &mut bundle);
    push_decl::<BoardItemView>(&cfg, &mut bundle);
    push_decl::<BoardItemsPagePayload>(&cfg, &mut bundle);
    push_decl::<BoardReaderView>(&cfg, &mut bundle);
    push_decl::<BoardReaderRichPayload>(&cfg, &mut bundle);
    push_decl::<BoardDismissOutcome>(&cfg, &mut bundle);
    push_decl::<BoardDismissViewRequest>(&cfg, &mut bundle);
    push_decl::<BoardDismissViewResponse>(&cfg, &mut bundle);
    push_decl::<BoardUndismissViewRequest>(&cfg, &mut bundle);
    push_decl::<BoardUndismissViewResponse>(&cfg, &mut bundle);
    push_decl::<BoardPromoteAction>(&cfg, &mut bundle);
    push_decl::<BoardPromoteResult>(&cfg, &mut bundle);
    push_decl::<BoardPromoteViewResponse>(&cfg, &mut bundle);
    push_decl::<BoardPreviewsRequest>(&cfg, &mut bundle);
    push_decl::<BoardPreviewsResponse>(&cfg, &mut bundle);

    // --- Rich Web BFF View Payloads ---
    push_decl::<InProgressRow>(&cfg, &mut bundle);
    push_decl::<HomeQueueItem>(&cfg, &mut bundle);
    push_decl::<HomePayload>(&cfg, &mut bundle);
    push_decl::<WorkspaceSearchResults>(&cfg, &mut bundle);
    push_decl::<RichSearchPayload>(&cfg, &mut bundle);
    push_decl::<ReaderDiscussionLink>(&cfg, &mut bundle);
    push_decl::<ReaderFoundInLink>(&cfg, &mut bundle);
    push_decl::<ReaderLinkedSource>(&cfg, &mut bundle);
    push_decl::<RebroadcastLinkOrigin>(&cfg, &mut bundle);
    push_decl::<ReaderRebroadcastEdition>(&cfg, &mut bundle);
    push_decl::<ReaderNewerEditionHint>(&cfg, &mut bundle);
    push_decl::<ReaderRebroadcastInfo>(&cfg, &mut bundle);
    push_decl::<ReaderStandaloneRebroadcast>(&cfg, &mut bundle);
    push_decl::<ReaderAudioSource>(&cfg, &mut bundle);
    push_decl::<ReaderVideoSource>(&cfg, &mut bundle);
    push_decl::<ItemReaderPayload>(&cfg, &mut bundle);
    push_decl::<LinkEntriesRequest>(&cfg, &mut bundle);
    push_decl::<EntryLinksResponse>(&cfg, &mut bundle);
    push_decl::<LinkRebroadcastRequest>(&cfg, &mut bundle);
    push_decl::<EntryRebroadcastResponse>(&cfg, &mut bundle);
    push_decl::<RebroadcastScanRequest>(&cfg, &mut bundle);
    push_decl::<RebroadcastScanSummary>(&cfg, &mut bundle);
    push_decl::<LinkCandidateItem>(&cfg, &mut bundle);
    push_decl::<LinkCandidatesResponse>(&cfg, &mut bundle);
    push_decl::<FeedLinkView>(&cfg, &mut bundle);
    push_decl::<FeedLinkSuggestionView>(&cfg, &mut bundle);
    push_decl::<FeedLinksResponse>(&cfg, &mut bundle);
    push_decl::<FeedLinkMutationRequest>(&cfg, &mut bundle);
    push_decl::<SimulcastScanRequest>(&cfg, &mut bundle);
    push_decl::<DiscoveredEntryLinkView>(&cfg, &mut bundle);
    push_decl::<SimulcastScanReport>(&cfg, &mut bundle);
    push_decl::<FetchFullContentRequest>(&cfg, &mut bundle);
    push_decl::<FinishItemRequest>(&cfg, &mut bundle);
    push_decl::<FinishItemResponse>(&cfg, &mut bundle);
    push_decl::<UnfinishItemRequest>(&cfg, &mut bundle);
    push_decl::<ListsOverviewPayload>(&cfg, &mut bundle);
    push_decl::<ListDetailPayload>(&cfg, &mut bundle);
    push_decl::<EntryDetailRichPayload>(&cfg, &mut bundle);
    push_decl::<DiaryPagePayload>(&cfg, &mut bundle);
    push_decl::<QueuesPayload>(&cfg, &mut bundle);
    push_decl::<RankSessionPayload>(&cfg, &mut bundle);
    push_decl::<RankSubmitRequest>(&cfg, &mut bundle);
    push_decl::<RankSubmitResponse>(&cfg, &mut bundle);

    // --- API Query Parameters ---
    push_decl::<BackgroundQuery>(&cfg, &mut bundle);
    push_decl::<ItemFilter>(&cfg, &mut bundle);
    push_decl::<BoardItemsQuery>(&cfg, &mut bundle);
    push_decl::<ItemReaderQuery>(&cfg, &mut bundle);
    push_decl::<ListsOverviewQuery>(&cfg, &mut bundle);
    push_decl::<ListDetailQuery>(&cfg, &mut bundle);
    push_decl::<EntryDetailRichQuery>(&cfg, &mut bundle);
    push_decl::<DiaryPageQuery>(&cfg, &mut bundle);
    push_decl::<RankSessionApiQuery>(&cfg, &mut bundle);
    push_decl::<UploadDocumentQuery>(&cfg, &mut bundle);
    push_decl::<EpubSearchQuery>(&cfg, &mut bundle);

    // --- SmartTube / TV Casting ---
    push_decl::<TvDeviceSummary>(&cfg, &mut bundle);
    push_decl::<TvPlaybackState>(&cfg, &mut bundle);
    push_decl::<TvDevicesResponse>(&cfg, &mut bundle);
    push_decl::<PairTvDeviceRequest>(&cfg, &mut bundle);
    push_decl::<TvPairResponse>(&cfg, &mut bundle);
    push_decl::<TvDeviceStatus>(&cfg, &mut bundle);
    push_decl::<PlayTvRequest>(&cfg, &mut bundle);
    push_decl::<TvPlayResult>(&cfg, &mut bundle);
    push_decl::<QueueTvRequest>(&cfg, &mut bundle);
    push_decl::<TvQueueResult>(&cfg, &mut bundle);
    push_decl::<ControlTvRequest>(&cfg, &mut bundle);
    push_decl::<TvControlResult>(&cfg, &mut bundle);

    // --- DeArrow YouTube Branding ---
    push_decl::<DeArrowTitleSource>(&cfg, &mut bundle);
    push_decl::<DeArrowThumbnailSource>(&cfg, &mut bundle);
    push_decl::<DeArrowBranding>(&cfg, &mut bundle);
    push_decl::<DeArrowPresentation>(&cfg, &mut bundle);
    push_decl::<DeArrowBrandingRequest>(&cfg, &mut bundle);
    push_decl::<DeArrowBrandingResponse>(&cfg, &mut bundle);

    let normalized = bundle.content.lines().map(str::trim_end).collect::<Vec<_>>().join("\n");
    bundle.content = format!("{}\n", normalized.trim_end());

    bundle
}

#[test]
fn web_ts_bindings_are_up_to_date() {
    let bundle = render_web_ts_bindings();

    assert!(
        !bundle.content.contains("bigint"),
        "Generated TypeScript bindings must map JSON integers to `number`, never `bigint`"
    );

    let missing: Vec<&String> = bundle
        .referenced_names
        .iter()
        .filter(|name| !bundle.declared_names.contains(*name))
        .collect();
    assert!(
        missing.is_empty(),
        "Generated TypeScript bindings reference undeclared types: {missing:?}"
    );

    let generated_path =
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../web/src/lib/api/types.generated.ts");

    if std::env::var_os("ROCHE_UPDATE_TS_BINDINGS").is_some() {
        std::fs::write(&generated_path, &bundle.content).unwrap();
        return;
    }

    let existing = std::fs::read_to_string(&generated_path).unwrap_or_else(|err| {
        panic!(
            "Failed to read {} ({err}). Run `ROCHE_UPDATE_TS_BINDINGS=1 SQLX_OFFLINE=true cargo test -p roche-server web_ts_bindings_are_up_to_date` to generate it.",
            generated_path.display()
        )
    });

    assert!(
        existing == bundle.content,
        "`web/src/lib/api/types.generated.ts` is out of date with Rust API DTOs.\n\
         Run `ROCHE_UPDATE_TS_BINDINGS=1 SQLX_OFFLINE=true cargo test -p roche-server web_ts_bindings_are_up_to_date` to update it."
    );
}
