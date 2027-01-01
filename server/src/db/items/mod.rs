use roche_core::{
    UtcDateTime,
    boards::{DiscussionLink, extract_discussions_with_hn_ids},
    found_in::FoundInSource,
    identity::STARRED_COLLECTION_ID,
};
use serde::{Deserialize, Serialize};
use sqlx::{QueryBuilder, Sqlite, SqlitePool};
use url::Url;

mod batch;
mod found_in;
mod fts;
mod mutations;
#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod perf_parity_tests;
mod queries;
#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests;

pub use super::entries_core::{
    EFFECTIVE_READ_PROGRESS_SQL_I, ENTRY_AUDIO_URL_SUBQUERY_SQL_I, ENTRY_DURATION_SUBQUERY_SQL_I,
    ENTRY_PRIMARY_FEED_JOIN_SQL_I, ENTRY_VIDEO_URL_SUBQUERY_SQL_I, HAS_AUDIO_SELF_SQL_I,
    HAS_LINKED_AUDIO_SQL_I, HAS_LINKED_PODCAST_SQL_I, HAS_LINKED_VIDEO_SQL_I, IS_ANY_FEED_ITEM_SQL,
    IS_FEED_INBOX_ITEM_SQL, IS_GROUP_CONSUMED_SQL_I, IS_GROUP_DISMISSED_SQL_I,
    IS_IN_ANY_WANT_QUEUE_SQL_I, IS_IN_ANY_WANT_QUEUE_SQL_SIB, IS_LIVE_ITEM_SQL,
    IS_LIVE_SIBLING_SQL, IS_REBROADCAST_SQL_I, IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I,
    IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I, IS_UPDATED_REBROADCAST_SQL_I, LINKED_SIBLING_COUNT_SQL_I,
    REBROADCAST_EDITION_COUNT_SQL_I, SIBLING_HIGHER_PRIORITY_SQL_I, SIBLING_IS_FEED_INBOX_SQL,
    SIBLING_IS_HIDDEN_FEED_SQL, has_linked_content_type_sql_i,
};
use super::{
    ContentType, EntryKind, EntryTriageState, InboxState, ItemSortField, ItemStatus,
    ItemStatusFilter, SortOrder, WriteLock,
    content_codec::{CONTENT_HTML_BYTES_SQL, CONTENT_HTML_VALUE_SQL, DecodedContentHtml},
    entries_core::ENTRY_DEFAULT_CONTENT_TYPE_SQL,
    read_cache::ClockedReadCache,
};

pub use batch::ArchiveBatchOutcome;
pub use found_in::{FoundInTargetResolution, ItemUrlLookupMatch, ResolvedFoundInTarget};
pub use fts::MAX_SEARCH_QUERY_CHARS;
pub use fts::SearchTerm;
pub use mutations::{
    SaveManualItemOutcome, UndoInlineQueueOutcome, set_collection_flag_membership_in_tx,
    set_favorite_membership_in_tx,
};

#[derive(Debug, Clone, Copy)]
pub enum ItemContentProjection {
    Full,
    List,
    MetadataOnly,
}

#[expect(clippy::too_many_lines)]
pub fn push_item_select_projection(
    qb: &mut QueryBuilder<Sqlite>,
    proj: ItemContentProjection,
    from_clause: &str,
) {
    let content_html_expr = match proj {
        ItemContentProjection::Full => CONTENT_HTML_VALUE_SQL.to_owned(),
        ItemContentProjection::List => format!(
            "CASE WHEN {CONTENT_HTML_BYTES_SQL} <= 65536 THEN {CONTENT_HTML_VALUE_SQL} ELSE NULL END"
        ),
        ItemContentProjection::MetadataOnly => "NULL".to_owned(),
    };

    qb.push(
        "SELECT i.id,
       i.kind AS entry_kind,
       fs_primary.collection_id AS feed_id,
       fs_primary.feed_url AS feed_url,
       fs_primary.site_url AS feed_site_url,
       fs_primary.feed_title AS feed_title,
       fe_primary.thumbnail_url AS feed_thumbnail_url,
       EXISTS (
           SELECT 1 FROM collection_entries ce_si
           JOIN feed_sources fs_si ON fs_si.collection_id = ce_si.collection_id
           WHERE ce_si.entry_id = i.id AND fs_si.show_in_inbox = 1
       ) AS feed_show_in_inbox,
       i.title,
       COALESCE(i.url, 'https://roche.local/entry/' || i.id) AS url,
       (SELECT group_concat(value, ', ') FROM json_each(i.creators_json)) AS author,
       i.published_at,
       i.created_at,
       i.summary, ",
    )
    .push(content_html_expr)
    .push(" AS content_html, i.thumbnail_url, ")
    .push(ENTRY_AUDIO_URL_SUBQUERY_SQL_I)
    .push(" AS audio_url, ")
    .push(ENTRY_VIDEO_URL_SUBQUERY_SQL_I)
    .push(" AS video_url, ")
    .push(ENTRY_DEFAULT_CONTENT_TYPE_SQL)
    .push(
        " AS content_type,
       CASE
           WHEN ",
    )
    .push(IS_GROUP_DISMISSED_SQL_I)
    .push(
        " THEN 'archived'
           WHEN COALESCE(es.inbox_state, 'none') = 'none'
                AND es.read_at IS NOT NULL
                AND NOT ",
    )
    .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
    .push(
        " THEN 'archived'
           ELSE 'unread'
       END AS status,
       COALESCE(es.inbox_state, 'none') AS inbox_state, ",
    )
    .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
    .push(
        " AS in_want_to_read,
       (ce_fav.entry_id IS NOT NULL) AS is_favorite, ",
    )
    .push(IS_GROUP_CONSUMED_SQL_I)
    .push(
        " AS is_finished,
       es.read_at, ",
    )
    .push(EFFECTIVE_READ_PROGRESS_SQL_I)
    .push(
        " AS read_progress,
       es.interaction_updated_at,
       (SELECT m.id
        FROM entry_media m
        WHERE m.entry_id = i.id AND m.local_path IS NOT NULL AND m.media_type = 'thumbnail'
        ORDER BY m.created_at DESC
        LIMIT 1) AS thumbnail_media_id, ",
    )
    .push(ENTRY_DURATION_SUBQUERY_SQL_I)
    .push(
        " AS duration,
       COALESCE((
           SELECT json_group_array(name) FROM (
               SELECT e_t.title AS name
               FROM collection_entries ce_t
               JOIN collection_specs cs_t ON cs_t.collection_id = ce_t.collection_id
               JOIN entries e_t ON e_t.id = ce_t.collection_id
               WHERE ce_t.entry_id = i.id
                 AND cs_t.collection_role = 'tag'
                 AND e_t.merged_into_id IS NULL
               ORDER BY ",
    )
    .push(crate::db::sql_order_by_title!("e_t.title", "ASC"))
    .push(
        ", e_t.id ASC
           )
       ), '[]') AS tag_names,
       json_object(
           'metadata_json', COALESCE(i.metadata_json, '{}'),
           'hn_ids', COALESCE((
               SELECT json_group_array(ei_hn.value)
               FROM entry_identifiers ei_hn
               WHERE ei_hn.entry_id = i.id AND ei_hn.scheme = 'hacker_news'
           ), '[]')
       ) AS discussions, ",
    )
    .push(LINKED_SIBLING_COUNT_SQL_I)
    .push(" AS linked_count, ")
    .push(HAS_LINKED_AUDIO_SQL_I)
    .push(" AS has_linked_audio, ")
    .push(HAS_LINKED_VIDEO_SQL_I)
    .push(" AS has_linked_video, ")
    .push(IS_REBROADCAST_SQL_I)
    .push(" AS is_rebroadcast, ")
    .push(IS_UPDATED_REBROADCAST_SQL_I)
    .push(" AS is_updated_rebroadcast, ")
    .push(REBROADCAST_EDITION_COUNT_SQL_I)
    .push(
        " AS rebroadcast_edition_count
",
    )
    .push(from_clause)
    .push(
        "
LEFT JOIN entry_state es ON es.entry_id = i.id
LEFT JOIN entry_content ec ON ec.entry_id = i.id
",
    )
    .push(ENTRY_PRIMARY_FEED_JOIN_SQL_I)
    .push(" LEFT JOIN collection_entries ce_fav ON ce_fav.collection_id = ")
    .push_bind(STARRED_COLLECTION_ID)
    .push(" AND ce_fav.entry_id = i.id");
}

pub fn item_select_query_builder(proj: ItemContentProjection) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::<Sqlite>::new("");
    push_item_select_projection(&mut qb, proj, "FROM entries i");
    qb
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(transparent)]
pub struct TagNames(pub Vec<String>);

impl std::str::FromStr for TagNames {
    type Err = serde_json::Error;

    fn from_str(value: &str) -> std::result::Result<Self, Self::Err> {
        serde_json::from_str(value).map(Self)
    }
}

impl TryFrom<&str> for TagNames {
    type Error = serde_json::Error;

    fn try_from(value: &str) -> std::result::Result<Self, Self::Error> {
        value.parse()
    }
}

#[derive(Debug, Clone, Deserialize)]
struct RawItemDiscussionsPayload {
    #[serde(default)]
    metadata_json: String,
    #[serde(default)]
    hn_ids: Vec<String>,
}

#[derive(Debug, Clone, sqlx::Type)]
#[sqlx(transparent)]
struct RawDiscussionsJson(String);

impl TryFrom<RawDiscussionsJson> for Vec<DiscussionLink> {
    type Error = serde_json::Error;

    fn try_from(raw: RawDiscussionsJson) -> std::result::Result<Self, Self::Error> {
        let payload: RawItemDiscussionsPayload = serde_json::from_str(&raw.0)?;
        Ok(extract_discussions_with_hn_ids(&payload.metadata_json, &payload.hn_ids))
    }
}

const fn default_item_entry_kind() -> EntryKind {
    EntryKind::Article
}

/// Read-only reader/inbox item projection over unified `entries` and satellite tables
/// (`entry_state`, `entry_content`, `entry_media`, `collection_entries`, `feed_sources`).
///
/// Only rows matching `merged_into_id IS NULL` and [`IS_LIVE_ITEM_SQL`] are exposed as `Item`s.
#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[expect(clippy::struct_excessive_bools)]
pub struct Item {
    pub id: String,
    #[serde(default = "default_item_entry_kind")]
    pub entry_kind: EntryKind,
    pub feed_id: Option<String>,
    #[serde(default)]
    pub feed_url: Option<String>,
    #[serde(skip)]
    pub feed_site_url: Option<String>,
    pub feed_title: Option<String>,
    #[serde(default)]
    pub feed_thumbnail_url: Option<String>,
    #[serde(default)]
    pub feed_show_in_inbox: bool,
    pub title: String,
    #[sqlx(try_from = "&'a str")]
    pub url: Url,
    pub author: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub created_at: UtcDateTime,
    pub summary: Option<String>,
    #[sqlx(try_from = "DecodedContentHtml")]
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    #[serde(default)]
    pub audio_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub video_url: Option<String>,
    pub content_type: ContentType,
    pub status: ItemStatus,
    #[serde(default)]
    pub inbox_state: InboxState,
    #[serde(default)]
    pub in_want_to_read: bool,
    pub is_favorite: bool,
    #[serde(default)]
    pub is_finished: bool,
    pub read_at: Option<UtcDateTime>,
    pub read_progress: f64,
    #[serde(default)]
    pub interaction_updated_at: Option<UtcDateTime>,
    pub thumbnail_media_id: Option<String>,
    pub duration: Option<i64>,
    #[serde(default)]
    #[sqlx(try_from = "&'a str")]
    #[cfg_attr(test, ts(as = "Vec<String>"))]
    pub tag_names: TagNames,
    #[serde(default)]
    #[sqlx(try_from = "RawDiscussionsJson")]
    pub discussions: Vec<DiscussionLink>,
    #[serde(default)]
    pub linked_count: i64,
    #[serde(default)]
    pub has_linked_audio: bool,
    #[serde(default)]
    pub has_linked_video: bool,
    #[serde(default)]
    pub is_rebroadcast: bool,
    #[serde(default)]
    pub is_updated_rebroadcast: bool,
    #[serde(default)]
    pub rebroadcast_edition_count: i64,
}

impl Item {
    /// Whether this item is an explicit podcast episode (`entries.kind == 'podcast_episode'`).
    #[must_use]
    pub const fn is_podcast_episode(&self) -> bool {
        matches!(self.entry_kind, EntryKind::PodcastEpisode)
    }

    /// Whether this item is playable in the synced audio queue: has a non-blank `audio_url`, or is
    /// a podcast episode with a non-blank `video_url`.
    #[must_use]
    pub fn is_audio_queue_playable(&self) -> bool {
        self.audio_url.as_deref().is_some_and(|u| !u.trim().is_empty())
            || (self.is_podcast_episode()
                && self.video_url.as_deref().is_some_and(|u| !u.trim().is_empty()))
    }

    /// Canonical 3-state triage classification (`New`, `Finished`, or `Dismissed`).
    #[must_use]
    pub const fn triage_state(&self) -> EntryTriageState {
        if self.is_finished {
            EntryTriageState::Finished
        } else if matches!(self.status, ItemStatus::Archived) {
            EntryTriageState::Dismissed
        } else {
            EntryTriageState::New
        }
    }
}

#[cfg(test)]
#[derive(Debug, Clone, Copy)]
pub struct NewItem<'a> {
    pub feed_id: Option<&'a str>,
    pub title: &'a str,
    pub url: &'a Url,
    pub author: Option<&'a str>,
    pub published_at: Option<UtcDateTime>,
    pub summary: Option<&'a str>,
    pub content_type: ContentType,
}

#[derive(Debug, Clone, Copy)]
pub struct ManualItemInput<'a> {
    pub url: &'a Url,
    pub title: &'a str,
    pub summary: Option<&'a str>,
    pub content_html: Option<&'a str>,
    pub thumbnail_url: Option<&'a str>,
    pub audio_url: Option<&'a str>,
    pub duration: Option<i64>,
    pub content_type: ContentType,
    pub tags: &'a [String],
    pub found_in: Option<&'a FoundInSource>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct ItemPage {
    pub items: Vec<Item>,
    pub page: usize,
    pub per_page: usize,
    pub has_more: bool,
}

#[derive(Debug, Default, Clone, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(default)]
pub struct ItemFilter {
    #[cfg_attr(test, ts(optional = nullable))]
    pub status: Option<ItemStatusFilter>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub feed_id: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub tag_id: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub collection_id: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub inbox_only: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub in_progress_only: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub content_type: Option<ContentType>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub has_audio: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub podcast_only: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub include_content: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub search: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub sort: Option<ItemSortField>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub order: Option<SortOrder>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub page: Option<usize>,
    #[cfg_attr(test, ts(optional = nullable))]
    pub per_page: Option<usize>,
}

pub struct ItemRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
    pub(crate) unread_count_cache: &'a ClockedReadCache<i64>,
}

impl<'a> ItemRepo<'a> {
    #[must_use]
    pub(crate) const fn new(
        pool: &'a SqlitePool,
        write_lock: &'a WriteLock,
        unread_count_cache: &'a ClockedReadCache<i64>,
    ) -> Self {
        Self { pool, write_lock, unread_count_cache }
    }
}
