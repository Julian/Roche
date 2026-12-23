use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
pub use roche_core::domain::{DynamicCollectionRule, EntryIdentifier};
use roche_core::external_links::EXTERNAL_ID_DISPLAY_ORDER;
use serde::{Deserialize, Serialize};

use crate::{
    db::{DbError, DbResult},
    domain::{CollectionRole, ConsumptionStatus, ContentType, EntryKind, HexColor},
    util::Patch,
};

#[must_use]
pub fn is_dynamic_rule(rule_json: Option<&str>) -> bool {
    rule_json.is_some_and(|s| !s.trim().is_empty())
}

#[must_use]
pub fn collection_immutable_reason(
    role: CollectionRole,
    rule_json: Option<&str>,
) -> Option<&'static str> {
    if is_dynamic_rule(rule_json) {
        Some("dynamic")
    } else if role == CollectionRole::Feed {
        Some("feed")
    } else {
        None
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct CatalogEntry {
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    pub creators: Vec<String>,
    pub url: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
    #[cfg_attr(test, ts(type = "Record<string, unknown>"))]
    pub metadata: serde_json::Value,
    pub identifiers: Vec<EntryIdentifier>,
    pub merged_into_id: Option<String>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
}

impl CatalogEntry {
    /// Returns `true` when `metadata` carries a non-blank `media_art_attempted_at` stamp.
    #[must_use]
    pub fn has_media_art_attempt_stamp_value(metadata: &serde_json::Value) -> bool {
        metadata
            .get("media_art_attempted_at")
            .and_then(serde_json::Value::as_str)
            .is_some_and(|s| !s.trim().is_empty())
    }

    /// Returns `true` when this entry's metadata carries a non-blank `media_art_attempted_at` stamp.
    #[must_use]
    pub fn has_media_art_attempt_stamp(&self) -> bool {
        Self::has_media_art_attempt_stamp_value(&self.metadata)
    }

    /// Returns the preferred Spotify identifier for playback when multiple Spotify track URIs
    /// exist on a merged entry (honoring `metadata.preferred_spotify_uri` if still attached),
    /// falling back to the first `spotify` identifier.
    #[must_use]
    pub fn preferred_spotify_uri(&self) -> Option<&str> {
        let preferred = self
            .metadata
            .get("preferred_spotify_uri")
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty());
        if let Some(pref) = preferred
            && let Some(matched) = self
                .identifiers
                .iter()
                .find(|id| id.scheme.eq_ignore_ascii_case("spotify") && id.value == pref)
        {
            return Some(matched.value.as_str());
        }
        self.identifiers
            .iter()
            .find(|id| id.scheme.eq_ignore_ascii_case("spotify"))
            .map(|id| id.value.as_str())
    }

    #[must_use]
    pub fn identifier(&self, scheme: &str) -> Option<&str> {
        if scheme.eq_ignore_ascii_case("spotify") {
            return self.preferred_spotify_uri();
        }
        self.identifiers
            .iter()
            .find(|id| id.scheme.eq_ignore_ascii_case(scheme))
            .map(|id| id.value.as_str())
    }

    /// Resolves the best web/open URL for this entry (`entries.url` first, then ordered `identifiers`).
    #[must_use]
    pub fn primary_open_url(&self) -> Option<String> {
        if let Some(u) = self.url.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            let is_spotify_url = crate::util::is_spotify_web_url(u);
            if is_spotify_url
                && let Some(pref_uri) = self.preferred_spotify_uri()
                && let Some(pref_url) = roche_core::external_links::external_identifier_url_for_kind(
                    "spotify",
                    pref_uri,
                    Some(self.kind),
                )
            {
                return Some(pref_url);
            }
            return Some(u.to_owned());
        }
        for ident in self.sorted_external_identifiers() {
            if let Some(ext_url) = ident.external_url() {
                return Some(ext_url);
            }
        }
        None
    }

    #[must_use]
    pub fn sorted_external_identifiers(&self) -> Vec<&EntryIdentifier> {
        let preferred_spotify = self.preferred_spotify_uri();
        let mut list: Vec<&EntryIdentifier> = self
            .identifiers
            .iter()
            .filter(|i| !matches!(i.scheme.as_str(), "slug" | "tag"))
            .collect();
        list.sort_by(|a, b| {
            let ra = EXTERNAL_ID_DISPLAY_ORDER
                .iter()
                .position(|&s| s == a.scheme)
                .unwrap_or(EXTERNAL_ID_DISPLAY_ORDER.len());
            let rb = EXTERNAL_ID_DISPLAY_ORDER
                .iter()
                .position(|&s| s == b.scheme)
                .unwrap_or(EXTERNAL_ID_DISPLAY_ORDER.len());
            let a_not_pref = !(a.scheme.eq_ignore_ascii_case("spotify")
                && preferred_spotify == Some(a.value.as_str()));
            let b_not_pref = !(b.scheme.eq_ignore_ascii_case("spotify")
                && preferred_spotify == Some(b.value.as_str()));
            ra.cmp(&rb)
                .then_with(|| a.scheme.cmp(&b.scheme))
                .then_with(|| a_not_pref.cmp(&b_not_pref))
                .then_with(|| a.value.cmp(&b.value))
        });
        list
    }
}

macro_rules! raw_entry_columns {
    () => {
        "id, kind, title, creators_json, url, published_at, release_year, summary, \
         thumbnail_url, metadata_json, merged_into_id, created_at, updated_at"
    };
    (e) => {
        "e.id, e.kind, e.title, e.creators_json, e.url, e.published_at, e.release_year, \
         e.summary, e.thumbnail_url, e.metadata_json, e.merged_into_id, e.created_at, \
         e.updated_at"
    };
}

pub(super) use raw_entry_columns;

macro_rules! raw_collection_columns {
    () => {
        "e.id, cs.slug, e.title, e.summary, e.kind, cs.collection_role, \
         cs.rule_json, cs.color, \
         EXISTS (SELECT 1 FROM collection_generators cg WHERE cg.collection_id = e.id) AS has_generator, \
         e.created_at, e.updated_at"
    };
}

pub(super) use raw_collection_columns;

#[derive(Debug, Clone, sqlx::FromRow)]
pub(super) struct RawEntryRow {
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    pub creators_json: String,
    pub url: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
    pub metadata_json: String,
    pub merged_into_id: Option<String>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
}

impl RawEntryRow {
    pub fn into_entry(self, identifiers: Vec<EntryIdentifier>) -> CatalogEntry {
        let creators: Vec<String> = serde_json::from_str(&self.creators_json).unwrap_or_default();
        let metadata: serde_json::Value = serde_json::from_str(&self.metadata_json)
            .unwrap_or_else(|_| serde_json::Value::Object(serde_json::Map::new()));
        CatalogEntry {
            id: self.id,
            kind: self.kind,
            title: self.title,
            creators,
            url: self.url,
            published_at: self.published_at,
            release_year: self.release_year,
            summary: self.summary,
            thumbnail_url: self.thumbnail_url,
            metadata,
            identifiers,
            merged_into_id: self.merged_into_id,
            created_at: self.created_at,
            updated_at: self.updated_at,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct UpsertEntryInput {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub id: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub kind: Option<EntryKind>,
    pub title: String,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub creators: Vec<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub url: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub published_at: Option<UtcDateTime>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub release_year: Option<i32>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub summary: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub thumbnail_url: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable, type = "Record<string, unknown> | null"))]
    pub metadata: Option<serde_json::Value>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub identifiers: Vec<EntryIdentifier>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub parent_collection_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub parent_position: Option<f64>,
}

/// Partial update payload for explicitly editing an existing non-collection catalog entry.
#[derive(Debug, Clone, Default)]
pub struct UpdateEntryInput {
    pub kind: Option<EntryKind>,
    pub title: Option<String>,
    pub creators: Option<Vec<String>>,
    pub url: Patch<String>,
    pub published_at: Patch<UtcDateTime>,
    pub release_year: Patch<i32>,
    pub summary: Patch<String>,
    pub thumbnail_url: Patch<String>,
    /// Per-scheme identifier replacements (`(scheme, Some(value))` to set/replace,
    /// `(scheme, None)` to clear identifiers for that scheme on this entry).
    pub identifier_updates: Vec<(String, Option<String>)>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct CollectionSummary {
    pub id: String,
    pub slug: Option<String>,
    pub title: String,
    pub summary: Option<String>,
    pub kind: EntryKind,
    pub role: CollectionRole,
    pub rule_json: Option<String>,
    pub color: Option<HexColor>,
    pub member_count: usize,
    pub comparison_count: usize,
    pub has_generator: bool,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
}

impl CollectionSummary {
    #[must_use]
    pub fn is_dynamic(&self) -> bool {
        is_dynamic_rule(self.rule_json.as_deref())
    }

    #[must_use]
    pub fn is_manual(&self) -> bool {
        !self.is_dynamic() && self.role != CollectionRole::Feed
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct ConsumptionLogView {
    pub id: String,
    pub entry: CatalogEntry,
    pub ts: UtcDateTime,
    pub status: ConsumptionStatus,
    pub notes: Option<String>,
    pub created_at: UtcDateTime,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct ConsumptionLogRow {
    pub id: String,
    pub entry_id: String,
    pub ts: UtcDateTime,
    pub status: ConsumptionStatus,
    pub notes: Option<String>,
    pub created_at: UtcDateTime,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct ComparisonRecord {
    pub id: String,
    pub ts: UtcDateTime,
    pub scope_collection_id: Option<String>,
    pub ordering: Vec<Vec<String>>,
    pub created_at: UtcDateTime,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct CollectionGeneratorState {
    pub collection_id: String,
    pub collection_slug: Option<String>,
    pub collection_title: String,
    pub enabled: bool,
    pub current_entry: Option<CatalogEntry>,
    pub drawn_at: Option<UtcDateTime>,
    pub updated_at: UtcDateTime,
    pub total_pool: usize,
    pub consumed_count: usize,
    pub abandoned_count: usize,
    pub remaining_count: usize,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum DiaryKindFilter {
    /// Default diary view: excludes container kinds and individual `song` plays so large music
    /// streaming histories do not drown out books, albums, films, and articles.
    #[default]
    DefaultNonSong,
    /// Include all diary-visible kinds, including individual `song` plays.
    All,
    /// Restrict strictly to a single [`EntryKind`].
    Only(EntryKind),
}

impl DiaryKindFilter {
    /// Parses a `?kind=` / `--kind` filter value (`""`/`None` -> `DefaultNonSong`,
    /// `"all"` -> `All`, otherwise [`EntryKind::parse_flexible`]).
    pub fn parse_optional(raw: Option<&str>) -> DbResult<Self> {
        let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(Self::DefaultNonSong);
        };
        if trimmed.eq_ignore_ascii_case("all") {
            return Ok(Self::All);
        }
        let kind =
            EntryKind::parse_flexible(trimmed).map_err(|e| DbError::InvalidInput(e.to_string()))?;
        if matches!(
            kind,
            EntryKind::Artist | EntryKind::Podcast | EntryKind::Publication | EntryKind::Channel
        ) {
            return Err(DbError::InvalidInput(format!(
                "Kind '{}' is a container and does not appear in Diary",
                kind.as_str()
            )));
        }
        Ok(Self::Only(kind))
    }

    /// Returns `true` when diary SQL queries should drive from `entries CROSS JOIN consumption_log`
    /// so sparse non-song views avoid scanning large song-play histories.
    #[must_use]
    pub(crate) const fn drives_from_entries(self) -> bool {
        match self {
            Self::DefaultNonSong => true,
            Self::Only(k) => !matches!(k, EntryKind::Song),
            Self::All => false,
        }
    }
}

/// Filter and pagination parameters shared across diary listing and aggregation queries.
#[derive(Debug, Clone, Copy)]
pub struct DiaryQuery {
    pub year: Option<i32>,
    pub status: Option<ConsumptionStatus>,
    pub kind_filter: DiaryKindFilter,
    pub limit: usize,
    pub offset: usize,
}

impl Default for DiaryQuery {
    fn default() -> Self {
        Self {
            year: None,
            status: None,
            kind_filter: DiaryKindFilter::DefaultNonSong,
            limit: 50,
            offset: 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct EntryDetailView {
    pub entry: CatalogEntry,
    pub children: Vec<CatalogEntry>,
    pub parents: Vec<CatalogEntry>,
    pub log_history: Vec<ConsumptionLogRow>,
    #[serde(default)]
    pub total_log_count: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct WantSearchMatch {
    pub queue_id: String,
    pub queue_title: String,
    pub entry: CatalogEntry,
}

/// A non-merged, diary-visible catalog entry whose latest `consumption_log` status is `started`
/// (with no subsequent or same-timestamp `consumed`/`abandoned` log).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ActiveStartedEntry {
    pub log_id: String,
    pub entry: CatalogEntry,
    pub ts: UtcDateTime,
    pub notes: Option<String>,
}

#[derive(Debug, Clone, sqlx::FromRow)]
pub(super) struct RawCollectionRow {
    pub id: String,
    pub slug: Option<String>,
    pub title: String,
    pub summary: Option<String>,
    pub kind: EntryKind,
    pub collection_role: CollectionRole,
    pub rule_json: Option<String>,
    pub color: Option<String>,
    pub has_generator: bool,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
}

impl RawCollectionRow {
    #[must_use]
    pub fn is_dynamic(&self) -> bool {
        is_dynamic_rule(self.rule_json.as_deref())
    }

    #[must_use]
    pub fn immutable_reason(&self) -> Option<&'static str> {
        collection_immutable_reason(self.collection_role, self.rule_json.as_deref())
    }

    #[must_use]
    pub fn into_summary(self, member_count: usize, comparison_count: usize) -> CollectionSummary {
        CollectionSummary {
            id: self.id,
            slug: self.slug,
            title: self.title,
            summary: self.summary,
            kind: self.kind,
            role: self.collection_role,
            rule_json: self.rule_json,
            color: HexColor::from_stored_tolerant(self.color.as_deref()),
            member_count,
            comparison_count,
            has_generator: self.has_generator,
            created_at: self.created_at,
            updated_at: self.updated_at,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct BatchEntryInput {
    #[serde(default)]
    pub ref_key: Option<String>,
    #[serde(flatten)]
    pub entry: UpsertEntryInput,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BatchLogInput {
    pub entry_ref: String,
    pub status: ConsumptionStatus,
    #[serde(default)]
    pub notes: Option<String>,
    #[serde(default)]
    pub ts: Option<UtcDateTime>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BatchComparisonInput {
    #[serde(default)]
    pub scope_collection_id: Option<String>,
    pub ordering: Vec<Vec<String>>,
    #[serde(default)]
    pub ts: Option<UtcDateTime>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct BatchCollectionMemberInput {
    pub entry_ref: String,
    #[serde(default)]
    pub position: Option<f64>,
    #[serde(default)]
    pub added_at: Option<UtcDateTime>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BatchCollectionInput {
    #[serde(default)]
    pub ref_key: Option<String>,
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub slug: Option<String>,
    #[serde(default = "default_batch_collection_role")]
    pub role: CollectionRole,
    #[serde(default)]
    pub summary: Option<String>,
    #[serde(default)]
    pub color: Option<String>,
    #[serde(default)]
    pub members: Vec<BatchCollectionMemberInput>,
    #[serde(default)]
    pub replace_members: bool,
}

impl Default for BatchCollectionInput {
    fn default() -> Self {
        Self {
            ref_key: None,
            id: None,
            title: String::new(),
            slug: None,
            role: default_batch_collection_role(),
            summary: None,
            color: None,
            members: Vec::new(),
            replace_members: false,
        }
    }
}

const fn default_batch_collection_role() -> CollectionRole {
    CollectionRole::List
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct BatchGeneratorInput {
    pub collection_ref: String,
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub current_entry_ref: Option<String>,
    #[serde(default)]
    pub drawn_at: Option<UtcDateTime>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct CatalogBatchInput {
    #[serde(default)]
    pub collections: Vec<BatchCollectionInput>,
    #[serde(default)]
    pub entries: Vec<BatchEntryInput>,
    #[serde(default)]
    pub logs: Vec<BatchLogInput>,
    #[serde(default)]
    pub comparisons: Vec<BatchComparisonInput>,
    #[serde(default)]
    pub generators: Vec<BatchGeneratorInput>,
    #[serde(default)]
    pub dry_run: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct CatalogBatchResult {
    pub collections_processed: usize,
    pub entries_processed: usize,
    pub logs_recorded: usize,
    pub comparisons_recorded: usize,
    pub generators_updated: usize,
    pub dry_run: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct CatalogBatchStreamResult {
    pub batches_processed: usize,
    pub collections_processed: usize,
    pub entries_processed: usize,
    pub logs_recorded: usize,
    pub comparisons_recorded: usize,
    pub generators_updated: usize,
    pub dry_run: bool,
}

impl CatalogBatchStreamResult {
    pub const fn accumulate(&mut self, batch: &CatalogBatchResult) {
        self.batches_processed += 1;
        self.collections_processed += batch.collections_processed;
        self.entries_processed += batch.entries_processed;
        self.logs_recorded += batch.logs_recorded;
        self.comparisons_recorded += batch.comparisons_recorded;
        self.generators_updated += batch.generators_updated;
    }
}

/// Sort order for Want queue overviews (`/api/v1/catalog/queues`).
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WantQueueSort {
    #[default]
    AddedDesc,
    Priority,
    PublishedDesc,
    TitleAsc,
}

impl WantQueueSort {
    /// Parses an optional `?sort=` query parameter, defaulting to [`Self::AddedDesc`].
    #[must_use]
    pub fn parse_optional(raw: Option<&str>) -> Self {
        match raw.map(str::trim).map(str::to_ascii_lowercase).as_deref() {
            Some("priority") => Self::Priority,
            Some("published_desc") => Self::PublishedDesc,
            Some("title_asc") => Self::TitleAsc,
            _ => Self::AddedDesc,
        }
    }
}

/// Pure database snapshot of a collection and its rankable members, consumed by
/// `CatalogService` to run EP inference and cluster selection outside the DB layer.
#[derive(Debug, Clone)]
pub struct CollectionRankingInputs {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub members: Vec<CatalogEntry>,
    pub added_at_by_id: HashMap<String, UtcDateTime>,
}

/// Lightweight collection snapshot containing only rankable member IDs (avoiding full-collection
/// hydration when only a small comparison cluster is needed).
#[derive(Debug, Clone)]
pub struct CollectionRankableIds {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub member_ids: Vec<String>,
}

/// Minimal compared-member projection needed for ranking, tier/band splitting, and filtering
/// without loading `summary`, `metadata_json`, `entry_identifiers`, or `added_at` for off-page rows.
#[derive(Debug, Clone)]
pub struct ComparedMemberStub {
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    pub creators: Vec<String>,
    pub release_year: Option<i32>,
}

#[derive(Debug, Clone, sqlx::FromRow)]
pub(super) struct RawComparedStubRow {
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    pub creators_json: String,
    pub release_year: Option<i32>,
}

impl RawComparedStubRow {
    pub(super) fn into_stub(self) -> ComparedMemberStub {
        let creators: Vec<String> = serde_json::from_str(&self.creators_json).unwrap_or_default();
        ComparedMemberStub {
            id: self.id,
            kind: self.kind,
            title: self.title,
            creators,
            release_year: self.release_year,
        }
    }
}

/// Lightweight paginated metadata snapshot for a collection: full counts, per-kind counts, and
/// minimal stub records ONLY for compared members (never hydrating off-page or uncompared rows).
#[derive(Debug, Clone)]
pub struct CollectionPageMeta {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub default_status_filter: roche_core::domain::ListStatusFilter,
    pub total_count: usize,
    pub all_total_count: usize,
    pub kind_counts: Vec<(EntryKind, usize)>,
    pub all_kind_counts: Vec<(EntryKind, usize)>,
    pub compared_members: Vec<ComparedMemberStub>,
    pub present_member_ids: HashSet<String>,
    pub present_in_full_ids: HashSet<String>,
}

/// Batched read snapshot for a manual, non-generator Want queue loaded in a single overview
/// transaction (eliminating N+1 per-queue queries on `/api/v1/catalog/queues`).
#[derive(Debug, Clone, Default)]
pub struct ManualWantQueueBatch {
    pub total_count: usize,
    pub revision: (i64, i64, i64),
    pub orderings: Vec<Vec<Vec<String>>>,
    pub compared_members: Vec<CatalogEntry>,
    pub uncompared_slice: Vec<CatalogEntry>,
    pub added_at_by_id: HashMap<String, UtcDateTime>,
}

/// Database-ready payload for a single locally imported document (PDF or HTML).
#[derive(Debug, Clone)]
pub struct LocalDocDbInput {
    pub entry: UpsertEntryInput,
    pub content_type: ContentType,
    pub content_html: Option<String>,
    pub collections: Vec<String>,
    pub position: Option<f64>,
    pub want_to_read: bool,
    pub tags: Vec<String>,
}

/// Atomic batch of collections and local documents to persist via
/// [`super::CatalogRepo::apply_local_document_batch`].
#[derive(Debug, Clone, Default)]
pub struct LocalDocDbBatch {
    pub collections: Vec<BatchCollectionInput>,
    pub documents: Vec<LocalDocDbInput>,
    pub dry_run: bool,
}

/// Per-document persistence outcome returned by [`super::CatalogRepo::apply_local_document_batch`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LocalDocDbAppliedItem {
    pub entry_id: String,
    pub persisted_url: Option<String>,
    pub created: bool,
    pub added_to_want_to_read: bool,
}

/// Summary outcome returned by [`super::CatalogRepo::apply_local_document_batch`].
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LocalDocDbBatchResult {
    pub collections_processed: usize,
    pub items: Vec<LocalDocDbAppliedItem>,
}

/// Lightweight reader metadata for an already-loaded live entry, fetched via a single query
/// instead of hydrating full children, parents, and consumption log history.
#[derive(Debug, Clone, Default, sqlx::FromRow)]
pub struct EntryReaderMeta {
    pub release_year: Option<i32>,
    pub arxiv_id: Option<String>,
    pub has_parent_collection: bool,
}
