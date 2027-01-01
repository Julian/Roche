// AUTO-GENERATED from Rust DTOs via `ts-rs` (`server/src/api/ts_bindings.rs`).
// Do not edit manually. Regenerate with:
//   ROCHE_UPDATE_TS_BINDINGS=1 SQLX_OFFLINE=true cargo test -p roche-server web_ts_bindings_are_up_to_date

export type TierLetter = "S" | "A" | "B" | "C" | "D";

export type ItemMetadata = PodcastEpisodeMeta & { fetch_error?: ArticleFetchError | null, found_in?: Array<FoundInSource>, epub_position?: EpubReadingPosition | null } & Record<string, unknown>;

export const WANT_TO_READ_COLLECTION_ID = "2ef71101-a716-5331-9515-cb7b5ce8b3c3";
export const WANT_TO_READ_SLUG = "want:read";
export const IN_PROGRESS_MIN_PROGRESS = 0.03;
export const READER_AUTO_READ_THRESHOLD = 0.98;
export const MIN_K = 2;
export const MAX_K_DEFAULT = 5;
export const FOCUSED_REFINE_EXTENSION_ROUNDS = 5;
export const FOCUSED_REFINE_MIN_EXTRA_ROUNDS = 2;
export const MAX_FOCUSED_CUSTOM_ROUNDS = 50;
export const MAX_SIMULCAST_GROUP_SIZE = 6;
export const MAX_REBROADCAST_CHAIN_SIZE = 12;
export const MAX_DEARROW_BATCH_VIDEO_IDS = 100;
export const MAX_BOARD_PREVIEW_BATCH_URLS = 30;
export const MAX_BATCH_DISMISS_IDS = 5000;

export type EntryKind = "article" | "paper" | "video" | "podcast_episode" | "song" | "movie" | "book" | "game" | "album" | "tv" | "artist" | "podcast" | "publication" | "channel" | "collection";

export type ContentType = "article" | "video" | "paper" | "audio" | "pdf" | "epub";

export type MediaType = "video" | "audio" | "pdf" | "epub" | "thumbnail";

export type FeedType = "rss" | "podcast" | "youtube" | "arxiv";

export type ItemStatus = "unread" | "archived";

export type ItemStatusFilter = "unread" | "finished" | "dismissed" | "archived" | "all";

export type InboxState = "none" | "unread" | "dismissed";

export type EntryTriageState = "new" | "finished" | "dismissed";

export type ConsumptionStatus = "started" | "consumed" | "abandoned";

export type CollectionRole = "list" | "want" | "system" | "tag" | "feed";

export type ListStatusFilter = "engaged" | "consumed" | "started" | "all";

export type ItemSortField = "created_at" | "published_at" | "added_at" | "title" | "relevance";

export type SortOrder = "asc" | "desc";

export type ProgressSource = "reader" | "audio" | "video";

export type BoardType = "hacker_news";

export type BoardOrderMode = "ranked" | "chronological";

export type NewEpisodesAction = "inbox" | "queue_top" | "queue_bottom";

export type VolumeBoost = "off" | "light_reduction" | "heavy_reduction" | "light_boost" | "medium_boost" | "heavy_boost";

export type AudioQueuePlacement = "top" | "next" | "end";

export type WebLinkIcon = "wikipedia" | "spotify" | "film" | "book" | "paper" | "game" | "rss" | "discussion" | "external";

export type PdfMode = "extracted" | "pdf" | "split";

export type BoardReaderFallbackReason = "self_post_empty" | "pdf" | "video" | "paper" | "bot_challenge" | "fetch_failed" | "unextractable";

export type ArticleFetchErrorKind = "bot_challenge" | "http_status" | "timeout" | "network" | "unextractable";

export type TvPlaybackStatus = "playing" | "paused" | "buffering" | "idle";

export type TvControlAction = "play" | "pause" | "seek" | "stop" | "next" | "previous" | "volume";

export type LinkStatus = "linked" | "rejected";

export type FeedLinkOrigin = "auto" | "manual";

export type EntryLinkOrigin = "auto_url" | "auto_match" | "manual";

export type FeedMatchReason = "site_url_youtube_match" | "exact_normalized_title" | "observed_cross_links" | "shared_domain_and_title" | "partial_title_overlap";

export type EpubVersion = "epub2" | "epub3" | "unknown";

export type HexColor = string;

export type PodcastChapter = { title: string, start_ms: number, link?: string | null, image_url?: string | null, };

export type PodcastEpisodeMeta = { chapters?: Array<PodcastChapter>, podcastindex_chapter_url?: string, podcastindex_transcript_url?: string, podcastindex_transcript_type?: string, enclosure_mime_type?: string, enclosure_file_size?: number, video_url?: string, };

export type ArticleFetchError = { kind: ArticleFetchErrorKind, message: string, status?: number | null, provider?: string | null, at?: string | null, };

export type PodcastFeedSettings = { auto_download_episodes: boolean, custom_playback_speed: number | null, skip_intro_secs: number, skip_ending_secs: number, skip_silence: boolean | null, volume_boost: VolumeBoost | null, new_episodes_action: NewEpisodesAction, include_filter: string, exclude_filter: string, min_duration_secs: number | null, };

export type PodcastFeedSettingsPatch = { auto_download_episodes?: boolean, custom_playback_speed?: number | null, skip_intro_secs?: number, skip_ending_secs?: number, skip_silence?: boolean | null, volume_boost?: VolumeBoost | null, new_episodes_action?: NewEpisodesAction, include_filter?: string, exclude_filter?: string, min_duration_secs?: number | null, };

export type WebExternalLink = { label: string, href: string, icon: WebLinkIcon, };

export type DiscussionLink = { source: string, url: string, external_id?: string | null, label?: string | null, };

export type FoundInSource = { entry_id?: string | null, title: string, url?: string | null, source_name?: string | null, saved_at?: string | null, };

export type EntryIdentifier = { scheme: string, value: string, };

export type RankingScore = { mean: number, variance: number, };

export type EpubReadingPosition = { spine_index: number, chapter_progress: number, fragment?: string | null, updated_hlc?: string | null, };

export type EpubIdentifier = { scheme: string | null, value: string, };

export type EpubMetadata = { title: string | null, subtitle: string | null, authors: Array<string>, contributors: Array<string>, description: string | null, publisher: string | null, language: string | null, published_at: string | null, release_year: number | null, isbn: string | null, identifiers: Array<EpubIdentifier>, subjects: Array<string>, series_name: string | null, series_index: string | null, cover_path: string | null, cover_media_type: string | null, epub_version: EpubVersion, };

export type EpubSpineItem = { index: number, idref: string, path: string, media_type: string, linear: boolean, };

export type EpubTocEntry = { index: number, parent_index: number | null, depth: number, label: string, href: string | null, spine_index: number | null, fragment: string | null, };

export type EpubLandmarks = { bodymatter_spine_index: number | null, toc_spine_index: number | null, cover_spine_index: number | null, };

export type EpubPackage = { package_path: string, metadata: EpubMetadata, spine: Array<EpubSpineItem>, toc: Array<EpubTocEntry>, landmarks: EpubLandmarks, };

export type EpubRenderedChapter = { spine_index: number, path: string, title: string | null, html: string, plain_char_count: number, word_count: number, reading_minutes: number | null, };

export type EpubSearchMatch = { spine_index: number, chapter_title: string | null, snippet: string, char_offset: number, };

export type EpubPackageResponse = { media_id: string, package: EpubPackage, spine_weights: Array<number>, cover_media_id?: string | null, };

export type EpubSearchResponse = { matches: Array<EpubSearchMatch>, };

export type SessionStatus = { authenticated: boolean, csrf_token: string | null, tailscale_enabled: boolean, tailscale_user: string | null, is_refreshing: boolean, active_refresh_count: number, unread_items_count: number, };

export type WebLoginRequest = { pairing_code: string, device_name?: string | null, };

export type WebLoginResponse = { authenticated: boolean, csrf_token: string, };

export type SyncStatus = { status: string, unread_items_count: number, is_refreshing: boolean, active_refresh_count: number, timestamp: string, };

export type RefreshAllResponse = { total: number, };

export type Tag = { id: string, name: string, color: HexColor | null, created_at: string, unread_count: number, };

export type TagsListResponse = { tags: Array<Tag>, };

export type MediaAsset = { id: string, item_id: string, media_type: MediaType, file_size: number | null, duration: number | null, };

export type Feed = { id: string, feed_type: FeedType, url: string, site_url: string | null, title: string | null, description: string | null, thumbnail_url: string | null, language: string | null, poll_interval: number, last_polled: string | null, last_polled_by: string | null, last_error: string | null, last_error_by: string | null, consecutive_failures: number, is_active: boolean, include_shorts: boolean, fetch_full_content: boolean, show_in_inbox: boolean, created_at: string, unread_count: number, consumed_count: number, entry_count: number, latest_entry_at: string | null, auto_download_episodes: boolean, custom_playback_speed: number | null, skip_intro_secs: number, skip_ending_secs: number, skip_silence: boolean | null, volume_boost: VolumeBoost | null, new_episodes_action: NewEpisodesAction, include_filter: string, exclude_filter: string, min_duration_secs: number | null, };

export type FeedsListResponse = { feeds: Array<Feed>, title_plain: { [key in string]: string }, favicon_candidates: { [key in string]: Array<string> }, };

export type CreateFeedRequest = { url: string, feed_type?: FeedType, title?: string | null, description?: string | null, include_shorts?: boolean | null, fetch_full_content?: boolean | null, show_in_inbox?: boolean | null, auto_download_episodes?: boolean, custom_playback_speed?: number | null, skip_intro_secs?: number, skip_ending_secs?: number, skip_silence?: boolean | null, volume_boost?: VolumeBoost | null, new_episodes_action?: NewEpisodesAction, include_filter?: string, exclude_filter?: string, min_duration_secs?: number | null, };

export type UpdateFeedRequest = { url?: string, title?: string, poll_interval?: number, is_active?: boolean, feed_type?: FeedType, include_shorts?: boolean, fetch_full_content?: boolean, show_in_inbox?: boolean, auto_download_episodes?: boolean, custom_playback_speed?: number | null, skip_intro_secs?: number, skip_ending_secs?: number, skip_silence?: boolean | null, volume_boost?: VolumeBoost | null, new_episodes_action?: NewEpisodesAction, include_filter?: string, exclude_filter?: string, min_duration_secs?: number | null, };

export type OpmlImportResponse = { imported_count: number, feeds: Array<Feed>, };

export type AntennaPodImportReport = { dry_run: boolean, feeds_created: number, feeds_matched: number, feeds_updated: number, feeds_skipped: number, episodes_created: number, episodes_updated: number, episodes_skipped: number, finished_logged: number, favorites_added: number, chapters_imported: number, queue_items_restored: number, warning_count: number, warnings: Array<string>, };

export type FeedBackfillRequest = { continuation?: string | null, api_key?: string | null, client_version?: string | null, oldest_published_at?: string | null, max_pages?: number | null, skip_known_pages?: boolean | null, archive_only?: boolean | null, };

export type FeedBackfillResponse = { feed_id: string, pages_fetched: number, videos_seen: number, inserted: number, linked: number, existing: number, skipped_shorts: number, continuation: string | null, api_key: string | null, client_version: string | null, oldest_published_at?: string | null, has_more: boolean, };

export type Item = { id: string, entry_kind: EntryKind, feed_id: string | null, feed_url: string | null, feed_title: string | null, feed_thumbnail_url: string | null, feed_show_in_inbox: boolean, title: string, url: string, author: string | null, published_at: string | null, created_at: string, summary: string | null, content_html: string | null, thumbnail_url: string | null, audio_url: string | null, video_url?: string | null, content_type: ContentType, status: ItemStatus, inbox_state: InboxState, in_want_to_read: boolean, is_favorite: boolean, is_finished: boolean, read_at: string | null, read_progress: number, interaction_updated_at: string | null, thumbnail_media_id: string | null, duration: number | null, tag_names: Array<string>, discussions: Array<DiscussionLink>, linked_count: number, has_linked_audio: boolean, has_linked_video: boolean, is_rebroadcast: boolean, is_updated_rebroadcast: boolean, rebroadcast_edition_count: number, };

export type ItemDetail = { tags: Array<Tag>, media: Array<MediaAsset>, metadata?: ItemMetadata | null, id: string, entry_kind: EntryKind, feed_id: string | null, feed_url: string | null, feed_title: string | null, feed_thumbnail_url: string | null, feed_show_in_inbox: boolean, title: string, url: string, author: string | null, published_at: string | null, created_at: string, summary: string | null, content_html: string | null, thumbnail_url: string | null, audio_url: string | null, video_url?: string | null, content_type: ContentType, status: ItemStatus, inbox_state: InboxState, in_want_to_read: boolean, is_favorite: boolean, is_finished: boolean, read_at: string | null, read_progress: number, interaction_updated_at: string | null, thumbnail_media_id: string | null, duration: number | null, tag_names: Array<string>, discussions: Array<DiscussionLink>, linked_count: number, has_linked_audio: boolean, has_linked_video: boolean, is_rebroadcast: boolean, is_updated_rebroadcast: boolean, rebroadcast_edition_count: number, };

export type ItemLookupResponse = { found: boolean, queueable: boolean, canonical_url?: string | null, entry_id?: string | null, title?: string | null, feed_title?: string | null, entry_kind?: EntryKind | null, content_type?: ContentType | null, in_queue: boolean, is_finished: boolean, is_dismissed: boolean, in_inbox: boolean, is_starred: boolean, found_in?: Array<FoundInSource>, };

export type SaveItemResponse = { title_plain: string, was_newly_inserted: boolean, tags: Array<Tag>, media: Array<MediaAsset>, metadata?: ItemMetadata | null, id: string, entry_kind: EntryKind, feed_id: string | null, feed_url: string | null, feed_title: string | null, feed_thumbnail_url: string | null, feed_show_in_inbox: boolean, title: string, url: string, author: string | null, published_at: string | null, created_at: string, summary: string | null, content_html: string | null, thumbnail_url: string | null, audio_url: string | null, video_url?: string | null, content_type: ContentType, status: ItemStatus, inbox_state: InboxState, in_want_to_read: boolean, is_favorite: boolean, is_finished: boolean, read_at: string | null, read_progress: number, interaction_updated_at: string | null, thumbnail_media_id: string | null, duration: number | null, tag_names: Array<string>, discussions: Array<DiscussionLink>, linked_count: number, has_linked_audio: boolean, has_linked_video: boolean, is_rebroadcast: boolean, is_updated_rebroadcast: boolean, rebroadcast_edition_count: number, };

export type InboxPagePayload = { title_html: { [key in string]: string }, title_plain: { [key in string]: string }, favicon_candidates: { [key in string]: Array<string> }, items: Array<Item>, page: number, per_page: number, has_more: boolean, };

export type SaveItemRequest = { url: string, title?: string | null, tags?: Array<string>, found_in?: FoundInSource | null, };

export type AttachFoundInRequest = { found_in: FoundInSource, add_to_queue?: boolean, };

export type AttachFoundInResponse = { detail: ItemDetail, in_queue: boolean, found_in: Array<ReaderFoundInLink>, };

export type UndoInlineQueueRequest = { was_newly_inserted?: boolean, };

export type UndoInlineQueueResponse = { deleted_entry: boolean, };

export type UpdateItemRequest = { status?: ItemStatus | null, is_favorite?: boolean | null, read_progress?: number | null, progress_source?: ProgressSource | null, epub_position?: EpubReadingPosition | null, };

export type ArchiveBatchRequest = { item_ids?: Array<string>, feed_id?: string | null, all_unread?: boolean, older_than_days?: number | null, dry_run?: boolean, };

export type ArchiveBatchResponse = { archived_count: number, archived_ids: Array<string>, protected_count: number, remaining_count: number, };

export type RestoreBatchRequest = { item_ids: Array<string>, };

export type RestoreBatchResponse = { restored_count: number, };

export type AddItemTagRequest = { tag_id?: string | null, name?: string | null, };

export type AudioQueueResponse = { items: Array<Item>, title_html?: { [key in string]: string }, title_plain?: { [key in string]: string }, favicon_candidates?: { [key in string]: Array<string> }, remaining_duration_secs: number, };

export type AddAudioQueueItemRequest = { entry_id: string, placement?: AudioQueuePlacement, active_entry_id?: string | null, };

export type ReorderAudioQueueRequest = { entry_ids: Array<string>, };

export type CatalogEntry = { id: string, kind: EntryKind, title: string, creators: Array<string>, url: string | null, published_at: string | null, release_year: number | null, summary: string | null, thumbnail_url: string | null, metadata: Record<string, unknown>, identifiers: Array<EntryIdentifier>, merged_into_id: string | null, created_at: string, updated_at: string, };

export type UpsertEntryInput = { id?: string | null, kind?: EntryKind | null, title: string, creators?: Array<string>, url?: string | null, published_at?: string | null, release_year?: number | null, summary?: string | null, thumbnail_url?: string | null, metadata?: Record<string, unknown> | null, identifiers?: Array<EntryIdentifier>, parent_collection_id?: string | null, parent_position?: number | null, };

export type UpsertEntryResponse = { title_plain: string, id: string, kind: EntryKind, title: string, creators: Array<string>, url: string | null, published_at: string | null, release_year: number | null, summary: string | null, thumbnail_url: string | null, metadata: Record<string, unknown>, identifiers: Array<EntryIdentifier>, merged_into_id: string | null, created_at: string, updated_at: string, };

export type UpdateEntryRequest = { kind?: EntryKind | null, title?: string | null, creators?: Array<string> | null, url?: string | null, published_at?: string | null,
/**
 * Optional human-friendly date string (e.g. `"2026-10-20"`, `"2026-10"`, `"2026"`) when callers
 * prefer date strings over RFC3339 `published_at`.
 */
published_date?: string | null, release_year?: number | null, summary?: string | null, thumbnail_url?: string | null, doi?: string | null, isbn?: string | null, arxiv_id?: string | null, };

export type ConsumptionLogRow = { id: string, entry_id: string, ts: string, status: ConsumptionStatus, notes: string | null, created_at: string, };

export type ConsumptionLogView = { id: string, entry: CatalogEntry, ts: string, status: ConsumptionStatus, notes: string | null, created_at: string, };

export type ComparisonRecord = { id: string, ts: string, scope_collection_id: string | null, ordering: Array<Array<string>>, created_at: string, };

export type CollectionSummary = { id: string, slug: string | null, title: string, summary: string | null, kind: EntryKind, role: CollectionRole, rule_json: string | null, color: HexColor | null, member_count: number, comparison_count: number, has_generator: boolean, created_at: string, updated_at: string, };

export type CollectionGeneratorState = { collection_id: string, collection_slug: string | null, collection_title: string, enabled: boolean, current_entry: CatalogEntry | null, drawn_at: string | null, updated_at: string, total_pool: number, consumed_count: number, abandoned_count: number, remaining_count: number, };

export type RankedEntryRow = { rank: number, entry: CatalogEntry, score: RankingScore, tier: TierLetter | null, bar_pct: number, added_at: string | null, is_unranked: boolean, };

export type RankedCollectionView = { collection: CollectionSummary, is_priority_scope: boolean, comparison_count: number, rows: Array<RankedEntryRow>, };

export type EntryDetailView = { entry: CatalogEntry, children: Array<CatalogEntry>, parents: Array<CatalogEntry>, log_history: Array<ConsumptionLogRow>, total_log_count: number, };

export type EntryListAppearance = { slug: string, title: string, rank: number | null, total: number, tier: TierLetter | null, };

export type AlbumTrack = { number: number, disc: number, title: string, duration_ms: number | null, artists: Array<string>, spotify_uri: string | null, entry_id: string | null, };

export type DiscographyAlbum = { title: string, release_year: number | null, release_type: string, thumbnail_url: string | null, apple_music_id: string | null, };

export type EntryParentListLink = { id: string, slug: string, title: string, has_generator: boolean, is_editable_manual: boolean, };

export type WantSearchMatch = { queue_id: string, queue_title: string, entry: CatalogEntry, };

export type CreateCollectionRequest = { title: string, slug?: string | null, role?: CollectionRole, summary?: string | null, color?: string | null, };

export type AddCollectionEntryRequest = { entry_id: string, position?: number | null, };

export type ResolveAddListEntryRequest = { title_or_id: string, kind?: string | null, creators?: Array<string>, release_year?: number | null, };

export type ResolveAddListEntryResponse = { title_plain: string, entry: CatalogEntry, linked_existing: boolean, };

export type EntryQueueToggleRequest = { queue?: string | null, };

export type EntryQueueToggleOutcome = { in_queue: boolean, queue_title: string, };

export type EntryLogRequest = { status: ConsumptionStatus, notes?: string | null, rank_after?: boolean, };

export type EntryLogResponse = { logged: ConsumptionLogView, rank_slug: string | null, };

export type UpdateDiaryLogRequest = { status?: ConsumptionStatus | null, notes?: string | null, ts?: string | null, };

export type MergeEntryRequest = { canonical_id: string, };

export type GeneratorUpdateRequest = { enabled?: boolean | null, current_entry_id?: string | null, drawn_at?: string | null, };

export type GeneratorAdvanceRequest = { notes?: string | null, };

export type GeneratorAdvanceResponse = { completed_entry: CatalogEntry, completed_title_plain: string, generator: CollectionGeneratorState, };

export type QuickLogRequest = { title: string, kind: string, action: string, creators?: Array<string>, release_year?: number | null, identifier?: string | null, notes?: string | null, rank_after?: boolean, };

export type QuickLogResponse = { title_plain: string, action: string, entry: CatalogEntry, queue_title: string | null, rank_slug: string | null, rank_want: boolean, };

export type WantCompleteRequest = { rank_after?: boolean, };

export type WantCompleteResponse = { logged: ConsumptionLogView, rank_slug: string | null, };

export type Board = { id: string, adapter_type: BoardType, source_key: string, source_url: string, source_config_json: string, title: string, order_mode: BoardOrderMode, poll_interval: number, is_active: boolean, last_polled_at: string | null, last_polled_by: string | null, last_error: string | null, last_error_by: string | null, consecutive_failures: number, snapshot_fetched_at: string | null, snapshot_hlc: string, created_at: string, updated_at: string, item_count: number, visible_count: number, };

export type BoardsListResponse = { boards: Array<Board>, title_plain: { [key in string]: string }, };

export type CreateBoardRequest = { adapter_type?: BoardType | null, url?: string | null, section?: string | null, title?: string | null, order_mode?: BoardOrderMode | null, poll_interval?: number | null, };

export type UpdateBoardRequest = { title?: string | null, order_mode?: BoardOrderMode | null, poll_interval?: number | null, is_active?: boolean | null, };

export type BoardItemState = { board_id: string, external_id: string, seen_at: string | null, dismissed_at: string | null, last_seen_in_snapshot_at: string, updated_at: string, hlc: string, };

export type BoardItemView = { board_id: string, external_id: string, rank: number, title: string, title_html: string, url: string, discussion_url: string | null, author: string | null, domain: string | null, published_at: string | null, score: number | null, comment_count: number | null, summary: string | null, self_text_html: string | null, thumbnail_url: string | null, fetched_at: string, is_seen: boolean, seen_at: string | null, is_dismissed: boolean, dismissed_at: string | null, linked_entry_id: string | null, in_want_to_read: boolean, is_favorite: boolean, is_finished: boolean, linked_feed_id: string | null, linked_feed_title: string | null, linked_inbox_state: InboxState | null, linked_read_progress: number, dismissed_in_feed: boolean, };

export type BoardItemsPagePayload = { board_title_plain: string, title_plain: { [key in string]: string }, favicon_candidates: { [key in string]: Array<string> }, board: Board, items: Array<BoardItemView>, page: number, per_page: number, has_more_buffered: boolean, has_more_live: boolean, is_live_page: boolean, next_live_offset: number | null, };

export type BoardReaderView = { board: Board, item: BoardItemView, thumbnail_url: string | null, fallback_reason?: BoardReaderFallbackReason | null, linked_entry: Item | null, };

export type BoardReaderRichPayload = { view: BoardReaderView, board_title_plain: string, title_html: string, title_plain: string, favicon_candidates: Array<string>, content_html: string | null, fallback_summary_html: string | null, reading_minutes: number | null, tags: Array<Tag>, can_rank: boolean, rank_slug: string | null, };

export type BoardDismissOutcome = { board_id: string, external_id: string, dismissed_at: string, replacement_item: BoardItemView | null, };

export type BoardDismissViewRequest = { backfill_offset?: number | null, url?: string | null, };

export type BoardDismissViewResponse = { outcome: BoardDismissOutcome, replacement_title_plain: string | null, replacement_favicon_candidates: Array<string> | null, visible_count: number, dismissed_count: number, };

export type BoardUndismissViewRequest = { url?: string | null, };

export type BoardUndismissViewResponse = { state: BoardItemState, visible_count: number, dismissed_count: number, };

export type BoardPromoteAction = { "action": "queue" } | { "action": "star" } | { "action": "finish", notes?: string | null, };

export type BoardPromoteResult = { entry_id: string, item: Item, board_item: BoardItemView | null, };

export type BoardPromoteViewResponse = { result: BoardPromoteResult, board_item_title_plain: string | null, board_item_favicon_candidates: Array<string> | null, rank_slug: string | null, };

export type BoardPreviewsRequest = { urls: Array<string>, };

export type BoardPreviewsResponse = {
/**
 * Map of requested URL -> resolved thumbnail URL (present with `None` when authoritatively
 * checked and no usable preview image was found, so clients don't keep retrying).
 */
previews: { [key in string]: string | null },
/**
 * Requested URLs that encountered transient errors / timeouts / cooldowns / offline mode.
 */
failed_urls: Array<string>, };

export type InProgressRow = { "source": "item", item: Item, activity_at: string, } | { "source": "catalog", log_id: string, entry: CatalogEntry, ts: string, notes: string | null, activity_at: string, };

export type HomeQueueItem = { entry: CatalogEntry, added_at?: string | null, };

export type HomePayload = { in_progress: Array<InProgressRow>, unread_total: number, queue_items: Array<HomeQueueItem>, queue_total: number, active_generators: Array<CollectionGeneratorState>, generator_external_links: { [key in string]: Array<WebExternalLink> }, generator_tags: { [key in string]: Array<string> }, recent_diary: Array<ConsumptionLogView>, artist_links: { [key in string]: string }, diary_tiers: Record<string, TierLetter>, reader_item_ids: Array<string>, subscribed_feed_ids: Array<string>, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, favicon_candidates: { [key in string]: Array<string> }, entry_feed_titles: { [key in string]: string }, entry_durations: { [key in string]: number }, found_in_by_entry_id?: { [key in string]: Array<ReaderFoundInLink> }, is_refreshing: boolean, };

export type WorkspaceSearchResults = { query: string, feeds: Array<Feed>, catalog_entries: Array<CatalogEntry>, collections: Array<CollectionSummary>, want_entries: Array<WantSearchMatch>, inbox_items: Array<Item>, diary_logs: Array<ConsumptionLogView>, feeds_has_more: boolean, catalog_entries_has_more: boolean, collections_has_more: boolean, want_entries_has_more: boolean, inbox_items_has_more: boolean, diary_logs_has_more: boolean, };

export type RichSearchPayload = { results: WorkspaceSearchResults, collection_previews: { [key in string]: Array<[string, string]> }, artist_links: { [key in string]: string }, reader_item_ids: Array<string>, subscribed_feed_ids: Array<string>, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, favicon_candidates: { [key in string]: Array<string> }, entry_feed_titles: { [key in string]: string }, };

export type ReaderDiscussionLink = { label: string, url: string, };

export type ReaderFoundInLink = { entry_id?: string | null, target_entry_id?: string | null, title: string, url?: string | null, source_name?: string | null, saved_at?: string | null, };

export type ReaderLinkedSource = { entry_id: string, feed_id: string | null, feed_title: string | null, feed_type: FeedType | null, url: string | null, title: string, entry_kind: EntryKind, content_type: ContentType, thumbnail_url: string | null, feed_thumbnail_url: string | null, favicon_candidates: Array<string>, duration: number | null, is_current: boolean, link_origin: EntryLinkOrigin | null, };

export type RebroadcastLinkOrigin = "auto_match" | "manual";

export type ReaderRebroadcastEdition = { entry_id: string, title: string, published_at: string | null, duration: number | null, is_current: boolean, is_latest: boolean, is_consumed: boolean, has_updates: boolean, link_origin: RebroadcastLinkOrigin | null, };

export type ReaderNewerEditionHint = { entry_id: string, title: string, published_at: string | null, has_updates: boolean, };

export type ReaderRebroadcastInfo = { requested_entry_id: string, resolved_entry_id: string, redirected_to_latest: boolean, original_published_at: string | null, editions: Array<ReaderRebroadcastEdition>, newer_unconsumed_edition?: ReaderNewerEditionHint | null, notes_fallback_entry_id?: string | null, notes_fallback_published_at?: string | null, };

export type ReaderStandaloneRebroadcast = { cues: Array<string>, has_updates: boolean, original_air_hint?: string | null, };

export type ReaderAudioSource = { entry_id: string, feed_id: string | null, feed_title: string | null, audio_url: string | null, audio_media_id: string | null, artwork_url: string | null, duration: number | null, read_progress: number, in_audio_queue: boolean, };

export type ReaderVideoSource = { entry_id: string, feed_id: string | null, feed_title: string | null, url: string | null, youtube_video_id: string | null, direct_video_url: string | null, video_media_id: string | null, thumbnail_url: string | null, duration: number | null, is_static_video: boolean, };

export type ItemReaderPayload = { detail: ItemDetail, feed: Feed | null, feed_title_plain: string | null, title_html: string, title_plain: string, favicon_candidates: Array<string>, summary_html: string | null, content_html: string | null, reading_minutes: number | null, triage_state: EntryTriageState, is_consumed: boolean, can_rank: boolean, rank_slug: string | null, rank_entry_id?: string | null, entry_release_year: number | null, pdf_media_id: string | null, epub_media_id?: string | null, epub_position?: EpubReadingPosition | null, video_media_id: string | null, audio_media_id: string | null, video_url?: string | null, metadata?: ItemMetadata | null, fetch_error?: ArticleFetchError | null, chapters?: Array<PodcastChapter>, podcast_transcript_url?: string | null, pdf_mode: PdfMode | null, pdf_unextracted: boolean, discussions: Array<ReaderDiscussionLink>, found_in?: Array<ReaderFoundInLink>, linked_sources: Array<ReaderLinkedSource>, audio_source: ReaderAudioSource | null, video_source: ReaderVideoSource | null, group_progress: number, rebroadcast?: ReaderRebroadcastInfo | null, standalone_rebroadcast?: ReaderStandaloneRebroadcast | null, };

export type LinkEntriesRequest = { target_entry_id: string, };

export type EntryLinksResponse = { entry_id: string, linked_sources: Array<ReaderLinkedSource>, };

export type LinkRebroadcastRequest = { target_entry_id: string, has_updates: boolean, };

export type EntryRebroadcastResponse = { entry_id: string, rebroadcast?: ReaderRebroadcastInfo | null, };

export type RebroadcastScanRequest = { dry_run: boolean, feed_id?: string | null, all_feeds: boolean, min_confidence?: number | null, };

export type RebroadcastScanSummary = { dry_run: boolean, feeds_scanned: number, entries_scanned: number, matches_found: number, chains_found: number, standalone_found: number, links_created: number, links_updated: number, cues_created: number, queue_swapped: number, queue_pruned: number, };

export type LinkCandidateItem = { entry_id: string, title: string, url: string | null, thumbnail_url: string | null, feed_id: string | null, feed_title: string | null, feed_type: FeedType | null, feed_thumbnail_url: string | null, favicon_candidates: Array<string>, entry_kind: EntryKind, content_type: ContentType, published_at: string | null, duration: number | null, };

export type LinkCandidatesResponse = { candidates: Array<LinkCandidateItem>, };

export type FeedLinkView = { feed_a_id: string, feed_a_title: string | null, feed_a_type: FeedType, feed_a_thumbnail_url: string | null, feed_a_favicon_candidates: Array<string>, feed_b_id: string, feed_b_title: string | null, feed_b_type: FeedType, feed_b_thumbnail_url: string | null, feed_b_favicon_candidates: Array<string>, status: LinkStatus, origin: FeedLinkOrigin, static_video_feed_id: string | null, updated_at: string, newly_linked_entries?: number | null, };

export type FeedLinkSuggestionView = { feed_a_id: string, feed_a_title: string, feed_a_type: FeedType, feed_a_thumbnail_url: string | null, feed_a_favicon_candidates: Array<string>, feed_b_id: string, feed_b_title: string, feed_b_type: FeedType, feed_b_thumbnail_url: string | null, feed_b_favicon_candidates: Array<string>, reason: FeedMatchReason, confidence: number, observed_cross_links: number, };

export type FeedLinksResponse = { links: Array<FeedLinkView>, suggestions: Array<FeedLinkSuggestionView>, };

export type FeedLinkMutationRequest = { feed_a_id: string, feed_b_id: string, static_video_feed_id?: string | null, };

export type SimulcastScanRequest = { dry_run: boolean, feed_id?: string | null, };

export type DiscoveredEntryLinkView = { entry_a_id: string, entry_a_title: string, entry_a_feed_id: string, entry_a_feed_title: string, entry_a_duration: number | null, entry_b_id: string, entry_b_title: string, entry_b_feed_id: string, entry_b_feed_title: string, entry_b_duration: number | null, origin: EntryLinkOrigin, confidence: number, reason: string, };

export type SimulcastScanReport = { dry_run: boolean, feeds_scanned: number, feed_links_created: number, entry_links_created: number, proposed_feed_links: Array<FeedLinkSuggestionView>, suggested_feed_links: Array<FeedLinkSuggestionView>, proposed_entry_links: Array<DiscoveredEntryLinkView>, };

export type FetchFullContentRequest = { undo_auto_finish?: boolean, requeue_non_feed?: boolean, };

export type FinishItemRequest = { notes?: string | null, };

export type FinishItemResponse = { item: ItemDetail, rank_slug: string | null, rank_entry_id?: string | null, };

export type UnfinishItemRequest = { requeue?: boolean, };

export type ListsOverviewPayload = { collections: Array<CollectionSummary>, dynamic_collection_ids: Array<string>, previews: { [key in string]: Array<[string, string]> }, generators: { [key in string]: CollectionGeneratorState }, generator_external_links: { [key in string]: Array<WebExternalLink> }, search_entries: Array<CatalogEntry> | null, search_truncated: boolean, invalid_kind: string | null, reader_item_ids: Array<string>, subscribed_feed_ids: Array<string>, artist_links: { [key in string]: string }, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, };

export type ListDetailPayload = { view: RankedCollectionView, is_dynamic: boolean, can_rank: boolean, status_filter: ListStatusFilter, default_status_filter: ListStatusFilter, total_matching: number, full_total: number, all_total: number, full_tier_counts: [number, number, number, number, number], kind_counts: Array<[EntryKind, number]>, page_num: number, total_pages: number, reader_item_ids: Array<string>, subscribed_feed_ids: Array<string>, artist_links: { [key in string]: string }, generator: CollectionGeneratorState | null, generator_external_links: Array<WebExternalLink>, generator_tags: Array<string>, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, entry_feed_titles: { [key in string]: string }, };

export type EntryDetailRichPayload = { detail: EntryDetailView, needs_enrich: boolean, can_refresh: boolean, appearances: Array<EntryListAppearance>, child_tiers: Record<string, TierLetter>, child_release_types: { [key in string]: string }, artist_subtitle: string | null, has_reader_item: boolean, is_subscribed_feed: boolean, child_reader_item_ids: Array<string>, artist_links: { [key in string]: string }, external_links: Array<WebExternalLink>, tags: Array<string>, tracks: Array<AlbumTrack>, external_discography: Array<DiscographyAlbum>, external_discography_title_plain: Array<string>, want_queue_slug: string | null, parent_lists: Array<EntryParentListLink>, available_manual_lists: Array<CollectionSummary>, title_html: string, title_plain: string, creators_plain: Array<string>, summary_html: string | null, child_title_html: { [key in string]: string }, child_title_plain: { [key in string]: string }, favicon_candidates: Array<string>, merge_preview: EntryDetailView | null, merge_preview_error: string | null, };

export type DiaryPagePayload = { entries: Array<ConsumptionLogView>, total_for_filter: number, total_all_years: number, page_num: number, total_pages: number, year_counts: Array<[number, number]>, non_song_kind_counts: Array<[EntryKind, number]>, has_songs: boolean, cadence_year: number | null, cadence_months: Array<[string, number]>, reader_item_ids: Array<string>, subscribed_feed_ids: Array<string>, artist_links: { [key in string]: string }, diary_tiers: Record<string, TierLetter>, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, entry_feed_titles: { [key in string]: string }, };

export type QueuesPayload = { in_progress: Array<InProgressRow>, queue: RankedCollectionView, total_items: number, artist_links: { [key in string]: string }, reader_item_ids: Array<string>, subscribed_feed_ids: Array<string>, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, favicon_candidates: { [key in string]: Array<string> }, entry_durations: { [key in string]: number }, entry_feed_titles: { [key in string]: string }, found_in_by_entry_id?: { [key in string]: Array<ReaderFoundInLink> }, };

export type RankSessionPayload = { collection: CollectionSummary, want: boolean, is_priority_scope: boolean, kind_filter?: EntryKind | null, comparison_count: number, total_rows: number, compared_rows: number, round: number, skip: number, max_rounds: number, focus_id: string | null, focus_row: RankedEntryRow | null, focus_is_compared: boolean, focus_compared_rank: number | null, focus_compared_tier: TierLetter | null, focus_neighbors: Array<RankedEntryRow>, cluster: Array<CatalogEntry>, priority_ids: Array<string>, artist_links: { [key in string]: string }, open_urls: { [key in string]: string }, title_html: { [key in string]: string }, title_plain: { [key in string]: string }, covered: string, skipped: string, excluded: string, skip_skipped: string, skip_notice: string | null, skip_exhausted: boolean, settled: boolean, settled_reason: string | null, focus_missing: boolean, pending_enrich_ids: Array<string>, };

export type RankSubmitRequest = { ordering: Array<Array<string>>, want?: boolean, covered?: string | null, excluded?: string | null, round_excluded?: Array<string>, k?: number | null, };

export type RankSubmitResponse = { comparison: ComparisonRecord, next_covered: string, next_excluded: string, undo_excluded: string | null, want: boolean, };

export type BackgroundQuery = { background?: boolean, };

export type ItemFilter = { status?: ItemStatusFilter | null, feed_id?: string | null, tag_id?: string | null, collection_id?: string | null, inbox_only?: boolean | null, in_progress_only?: boolean | null, content_type?: ContentType | null, has_audio?: boolean | null, podcast_only?: boolean | null, include_content?: boolean | null, search?: string | null, sort?: ItemSortField | null, order?: SortOrder | null, page?: number | null, per_page?: number | null, };

export type BoardItemsQuery = { page?: number | null, per_page?: number | null, include_dismissed?: boolean | null, dismissed_only?: boolean | null, live_more?: boolean | null, live_offset?: number | null, };

export type ItemReaderQuery = { view?: string | null,
/**
 * Set to `"exact"` (e.g. from Diary links or the Reader Editions switcher) to open the
 * specifically requested edition instead of resolving to the canonical latest edition.
 */
edition?: string | null, };

export type ListsOverviewQuery = { q?: string | null, kind?: string | null, };

export type ListDetailQuery = { page?: number | null, status?: string | null, tier?: string | null, kind?: string | null, q?: string | null, };

export type EntryDetailRichQuery = { merge_preview?: string | null, };

export type DiaryPageQuery = { year?: number | null, status?: string | null, kind?: string | null, page?: number | null, };

export type RankSessionApiQuery = { want?: boolean, kind?: string | null, focus?: string | null, round?: number | null, skip?: number | null, max_rounds?: number | null, min_rounds?: number | null, done?: boolean, random?: number | null, covered?: string | null, skipped?: string | null, excluded?: string | null, add_skipped?: string | null, round_excluded?: string | null, active_ids?: string | null, k?: number | null, };

export type UploadDocumentQuery = { filename?: string | null, title?: string | null, kind?: EntryKind | null,
/**
 * Optional comma-separated list of tags to apply to the uploaded document.
 */
tags?: string | null, want_to_read?: boolean | null, };

export type EpubSearchQuery = { q: string, limit?: number | null, };

export type TvDevice = { id: string, name: string, created_at: string, updated_at: string, };

export type TvPlaybackState = { state: TvPlaybackStatus, video_id: string | null, current_time: number, duration: number, item_id: string | null, title: string | null, channel: string | null, };

export type TvDevicesResponse = { devices: Array<TvDevice>, };

export type PairTvDeviceRequest = { pairing_code: string, name?: string | null, };

export type TvPairResponse = { device: TvDevice, };

export type TvStatusResponse = { online: boolean, playback: TvPlaybackState | null, volume: number | null, };

export type PlayTvRequest = { video_id?: string | null, item_id?: string | null, start_seconds?: number | null, };

export type TvPlayResponse = { ok: boolean, video_id: string, playback: TvPlaybackState | null, };

export type QueueTvRequest = { video_id?: string | null, item_id?: string | null, };

export type TvQueueResponse = { ok: boolean, video_id: string, };

export type ControlTvRequest = { action: TvControlAction, position_seconds?: number | null, volume?: number | null, };

export type TvControlResponse = { ok: boolean, playback: TvPlaybackState | null, };

export type DeArrowTitleSource = "crowdsourced" | "formatted" | "original";

export type DeArrowThumbnailSource = "crowdsourced" | "fallback_frame" | "original";

export type DeArrowBranding = { video_id: string, title: string | null, title_is_original: boolean, thumbnail_timestamp: number | null, thumbnail_is_original: boolean, thumbnail_is_crowdsourced: boolean, thumbnail_url: string | null, };

export type DeArrowPresentation = { video_id: string, display_title: string, title_source: DeArrowTitleSource, primary_thumbnail_url: string | null, fallback_thumbnail_url: string | null, thumbnail_source: DeArrowThumbnailSource, has_override: boolean, };

export type DeArrowBrandingRequest = { video_ids: Array<string>, };

export type DeArrowBrandingResponse = { entries: { [key in string]: DeArrowBranding }, failed_ids: Array<string>, };
