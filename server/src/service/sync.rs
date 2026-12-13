use std::collections::HashSet;

use chrono::{DateTime, Utc};
use roche_core::boards::BoardSourceSpec;
use serde::Serialize;
use url::Url;

use super::{AppError, RocheService};
use crate::{
    content::{HtmlSanitizer, MAX_SUMMARY_CHARS},
    db::{
        ActivityEntry, PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncBoardItem,
        PreparedSyncEntry, SyncBoardItemRecord, SyncBoardRecord, SyncCollectionMembershipsSnapshot,
        SyncEntryRecord, deterministic_feed_id,
    },
    domain::ItemStatus,
    feeds::FeedSource,
    ingest::FeedIngester,
    util::{
        clock::now_utc,
        url_guard::{parse_public_url, validate_public_url},
    },
};

const MAX_SYNC_PEER_ID_LEN: usize = 128;
const MAX_SYNC_URL_LEN: usize = 2048;

const MAX_SYNC_ENTRIES: usize = 15_000;
const MAX_SYNC_TOMBSTONES: usize = 10_000;
const MAX_SYNC_COLLECTION_ENTRIES: usize = 25_000;
const MAX_SYNC_GENERATORS: usize = 64;
const MAX_SYNC_CONSUMPTION_LOG: usize = 25_000;
const MAX_SYNC_COMPARISONS: usize = 25_000;
const MAX_SYNC_BOARDS: usize = 256;
const MAX_SYNC_BOARD_ITEM_STATES: usize = 25_000;
const MAX_SYNC_BOARD_SNAPSHOT_ITEMS: usize = 500;

fn is_valid_sync_item_url(url: &Url) -> bool {
    matches!(url.scheme(), "http" | "https")
        && url.host_str().is_some()
        && url.username().is_empty()
        && url.password().is_none()
        && url.as_str().len() <= MAX_SYNC_URL_LEN
}

#[derive(Debug, Clone, Serialize)]
pub struct SyncStatus {
    pub status: &'static str,
    pub feeds_count: usize,
    pub unread_items_count: i64,
    pub archived_items_count: i64,
    pub latest_activity_id: i64,
    pub is_refreshing: bool,
    pub active_refresh_count: usize,
    pub timestamp: DateTime<Utc>,
}

#[derive(Debug, Clone, Serialize)]
pub struct SyncChanges {
    pub changes: Vec<ActivityEntry>,
    pub next_since_id: i64,
    pub latest_activity_id: i64,
    pub has_more: bool,
}

pub struct SyncService<'a> {
    pub(super) service: &'a RocheService,
}

impl SyncService<'_> {
    pub async fn status(&self) -> Result<SyncStatus, AppError> {
        let feeds_count = self.service.db.feeds().count().await?;
        let unread_items_count = self.service.db.items().count_unread().await?;
        let archived_items_count =
            self.service.db.items().count_by_status(ItemStatus::Archived).await?;
        let latest_activity_id = self.service.db.sync().latest_activity_id().await?;

        let active_refresh_count = self.service.active_refresh_count();
        Ok(SyncStatus {
            status: "ok",
            feeds_count,
            unread_items_count,
            archived_items_count,
            latest_activity_id,
            is_refreshing: active_refresh_count > 0,
            active_refresh_count,
            timestamp: now_utc(),
        })
    }

    pub async fn changes(
        &self,
        since_id: Option<i64>,
        limit: Option<i64>,
    ) -> Result<SyncChanges, AppError> {
        let since = since_id.unwrap_or(0).max(0);
        let lim = limit.unwrap_or(500).clamp(1, 1000);
        let mut changes =
            self.service.db.sync().list_changes_since(since, lim.saturating_add(1)).await?;
        let limit_usize = usize::try_from(lim).unwrap_or(500);
        let has_more = changes.len() > limit_usize;
        changes.truncate(limit_usize);
        let next_since_id = changes.last().map_or(since, |c| c.id);
        let latest_activity_id = self.service.db.sync().latest_activity_id().await?;
        Ok(SyncChanges { changes, next_since_id, latest_activity_id, has_more })
    }

    pub async fn peer_sync(&self, mut req: PeerSyncRequest) -> Result<PeerSyncResponse, AppError> {
        validate_peer_sync_limits(&req)?;
        sanitize_peer_sync_request(&mut req);

        // Run HTML sanitization and URL parsing off the SQLite write lock
        let prepared_entries = if req.entries.is_empty() {
            Vec::new()
        } else {
            let raw = std::mem::take(&mut req.entries);
            tokio::task::spawn_blocking(move || prepare_sync_entries(raw)).await.map_err(|e| {
                AppError::Internal(anyhow::anyhow!("Sync entry preparation failed: {e}"))
            })?
        };
        let prepared_boards = if req.boards.is_empty() {
            Vec::new()
        } else {
            let raw_boards = std::mem::take(&mut req.boards);
            tokio::task::spawn_blocking(move || prepare_sync_boards(raw_boards)).await.map_err(
                |e| AppError::Internal(anyhow::anyhow!("Sync board preparation failed: {e}")),
            )?
        };

        let (response, mut inserted_candidates) = self
            .service
            .db
            .sync()
            .merge_peer_state_prepared(&req, &prepared_entries, &prepared_boards)
            .await?;
        inserted_candidates.retain(|(_, c)| validate_public_url(&c.url).is_ok());

        if !inserted_candidates.is_empty() {
            let service_clone = self.service.clone();
            self.service.spawn_background(async move {
                let ctx = service_clone.media_ingest_context();
                FeedIngester::ingest_items_concurrently(&ctx, &inserted_candidates).await;
            });
        }

        Ok(response)
    }

    pub async fn collection_memberships_snapshot(
        &self,
    ) -> Result<SyncCollectionMembershipsSnapshot, AppError> {
        Ok(self.service.db.sync().list_collection_memberships_snapshot().await?)
    }
}

fn validate_peer_sync_limits(req: &PeerSyncRequest) -> Result<(), AppError> {
    let trimmed_peer = req.peer_id.trim();
    if trimmed_peer.is_empty() || trimmed_peer.len() > MAX_SYNC_PEER_ID_LEN {
        return Err(AppError::bad_request("peer_id must be non-empty and at most 128 characters"));
    }

    for (field, len, limit) in [
        ("entries", req.entries.len(), MAX_SYNC_ENTRIES),
        ("tombstones", req.tombstones.len(), MAX_SYNC_TOMBSTONES),
        ("collection_entries", req.collection_entries.len(), MAX_SYNC_COLLECTION_ENTRIES),
        ("collection_generators", req.collection_generators.len(), MAX_SYNC_GENERATORS),
        ("consumption_log", req.consumption_log.len(), MAX_SYNC_CONSUMPTION_LOG),
        ("comparisons", req.comparisons.len(), MAX_SYNC_COMPARISONS),
        ("boards", req.boards.len(), MAX_SYNC_BOARDS),
        ("board_item_states", req.board_item_states.len(), MAX_SYNC_BOARD_ITEM_STATES),
    ] {
        if len > limit {
            return Err(AppError::payload_too_large(format!(
                "peer_sync '{field}' array ({len}) exceeds per-request limit ({limit}); paginate into smaller batches"
            )));
        }
    }
    for board in &req.boards {
        if let Some(ref items) = board.snapshot_items
            && items.len() > MAX_SYNC_BOARD_SNAPSHOT_ITEMS
        {
            return Err(AppError::payload_too_large(format!(
                "peer_sync board snapshot_items ({}) exceeds per-board limit ({MAX_SYNC_BOARD_SNAPSHOT_ITEMS})",
                items.len()
            )));
        }
    }
    Ok(())
}

fn sanitize_peer_sync_request(req: &mut PeerSyncRequest) {
    let mut skipped_feed_ids = HashSet::new();
    req.entries.retain_mut(|entry| sanitize_sync_entry_urls(entry, &mut skipped_feed_ids));

    if !skipped_feed_ids.is_empty() {
        let mut orphaned_feed_items = HashSet::new();
        for ce in &req.collection_entries {
            if skipped_feed_ids.contains(ce.collection_id.trim()) {
                orphaned_feed_items.insert(ce.entry_id.trim().to_owned());
            }
        }
        req.collection_entries.retain(|ce| !skipped_feed_ids.contains(ce.collection_id.trim()));
        if !orphaned_feed_items.is_empty() {
            let still_linked: HashSet<&str> =
                req.collection_entries.iter().map(|ce| ce.entry_id.trim()).collect();
            req.entries.retain(|e| {
                let id = e.id.trim();
                !orphaned_feed_items.contains(id) || still_linked.contains(id)
            });
        }
    }
}

fn sanitize_sync_entry_urls(
    entry: &mut SyncEntryRecord,
    skipped_feed_ids: &mut HashSet<String>,
) -> bool {
    if let Some(ref mut fs) = entry.feed_source {
        let Ok(parsed_feed_url) = Url::parse(fs.feed_url.trim()) else {
            if !entry.id.trim().is_empty() {
                skipped_feed_ids.insert(entry.id.trim().to_owned());
            }
            return false;
        };
        if let Err(err) = validate_public_url(&parsed_feed_url) {
            tracing::warn!(
                url = %parsed_feed_url,
                error = %err,
                "Skipping non-public or disallowed feed URL in peer_sync"
            );
            if !entry.id.trim().is_empty() {
                skipped_feed_ids.insert(entry.id.trim().to_owned());
            }
            skipped_feed_ids.insert(deterministic_feed_id(parsed_feed_url.as_str()));
            return false;
        }
        return match FeedSource::Url(parsed_feed_url).into_feed_url(fs.source_type) {
            Ok((resolved_type, validated_url)) => {
                fs.source_type = resolved_type;
                fs.feed_url = validated_url.to_string();
                true
            }
            Err(err) => {
                tracing::warn!(
                    url = %fs.feed_url,
                    error = %err,
                    "Skipping incompatible feed URL in peer_sync"
                );
                if !entry.id.trim().is_empty() {
                    skipped_feed_ids.insert(entry.id.trim().to_owned());
                }
                false
            }
        };
    }

    if let Some(raw_url) = entry.url.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        let valid = Url::parse(raw_url).as_ref().is_ok_and(is_valid_sync_item_url);
        if !valid {
            tracing::warn!(
                url = %raw_url,
                "Skipping or clearing invalid entry URL in peer_sync"
            );
            if entry.state.is_some() || entry.content.is_some() {
                return false;
            }
            entry.url = None;
        }
    }

    if let Some(ref mut ct) = entry.content {
        if ct.audio_url.as_deref().map(str::trim).filter(|s| !s.is_empty()).is_some_and(|u| {
            !Url::parse(u).is_ok_and(|parsed| {
                is_valid_sync_item_url(&parsed) && validate_public_url(&parsed).is_ok()
            })
        }) {
            tracing::warn!(
                id = %entry.id,
                "Clearing invalid or disallowed audio_url on synced entry in peer_sync"
            );
            ct.audio_url = None;
        }
        if ct.video_url.as_deref().map(str::trim).filter(|s| !s.is_empty()).is_some_and(|u| {
            !Url::parse(u).is_ok_and(|parsed| {
                is_valid_sync_item_url(&parsed) && validate_public_url(&parsed).is_ok()
            })
        }) {
            tracing::warn!(
                id = %entry.id,
                "Clearing invalid or disallowed video_url on synced entry in peer_sync"
            );
            ct.video_url = None;
        }
    }

    if entry.thumbnail_url.as_deref().is_some_and(|u| u.trim().len() > MAX_SYNC_URL_LEN) {
        tracing::warn!(
            id = %entry.id,
            "Clearing oversized thumbnail_url on synced entry in peer_sync"
        );
        entry.thumbnail_url = None;
    }

    if let Some(ref mut meta) = entry.metadata {
        roche_core::feeds::sanitize_entry_metadata_podcast_fields(meta);
    }
    true
}

#[must_use]
pub fn prepare_sync_entries(entries: Vec<SyncEntryRecord>) -> Vec<PreparedSyncEntry> {
    entries.into_iter().map(prepare_sync_entry).collect()
}

#[must_use]
pub fn prepare_sync_entry(rec: SyncEntryRecord) -> PreparedSyncEntry {
    let parsed_url = rec
        .url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|u| Url::parse(u).ok());

    let raw_html = rec.content.as_ref().and_then(|c| c.content_html.as_deref());
    let clean_html = raw_html
        .map(|h| HtmlSanitizer::clean_with_base(h, parsed_url.as_ref()))
        .filter(|h| !h.trim().is_empty());

    let clean_summary = if rec.content.is_some() || rec.state.is_some() {
        rec.summary
            .as_deref()
            .map(|s| HtmlSanitizer::plain_text_excerpt(s, MAX_SUMMARY_CHARS))
            .filter(|s| !s.is_empty())
            .or_else(|| {
                clean_html
                    .as_deref()
                    .map(|h| HtmlSanitizer::plain_text_excerpt_from_clean(h, MAX_SUMMARY_CHARS))
                    .filter(|s| !s.is_empty())
            })
    } else {
        rec.summary.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
    };

    let clean_thumb = rec
        .thumbnail_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|u| {
            HtmlSanitizer::resolve_and_validate_thumbnail_url(u, parsed_url.as_ref())
                .or_else(|| parse_public_url(u).ok().map(String::from))
        })
        .or_else(|| {
            clean_html.as_deref().and_then(|h| {
                HtmlSanitizer::extract_first_image_url_with_base(h, parsed_url.as_ref())
            })
        });

    PreparedSyncEntry::from_sanitized_fields(
        rec,
        parsed_url,
        clean_html,
        clean_summary,
        clean_thumb,
    )
}

#[must_use]
pub fn prepare_sync_boards(boards: Vec<SyncBoardRecord>) -> Vec<PreparedSyncBoard> {
    boards
        .into_iter()
        .filter_map(|mut board| {
            let Ok(spec) = BoardSourceSpec::validate_config(
                board.adapter_type,
                &board.source_key,
                &board.source_url,
                &board.source_config_json,
            ) else {
                tracing::warn!(
                    board_id = %board.id,
                    source_url = %board.source_url,
                    "Skipping invalid or disallowed board in peer_sync"
                );
                return None;
            };
            let snapshot_items = board
                .snapshot_items
                .take()
                .map(|items| items.into_iter().filter_map(prepare_sync_board_item).collect());
            Some(PreparedSyncBoard::from_sanitized_fields(board, spec, snapshot_items))
        })
        .collect()
}

fn prepare_sync_board_item(item: SyncBoardItemRecord) -> Option<PreparedSyncBoardItem> {
    let parsed_url = parse_public_url(&item.url).ok()?;
    if parsed_url.as_str().len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let clean_disc = item
        .discussion_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty() && s.len() <= MAX_SYNC_URL_LEN)
        .and_then(|u| parse_public_url(u).ok().map(String::from));
    let clean_self_text = item
        .self_text_html
        .as_deref()
        .map(|h| HtmlSanitizer::clean_with_base(h, Some(&parsed_url)))
        .filter(|h| !h.trim().is_empty());
    let clean_summary = item
        .summary
        .as_deref()
        .map(|s| HtmlSanitizer::plain_text_excerpt(s, MAX_SUMMARY_CHARS))
        .filter(|s| !s.is_empty())
        .or_else(|| {
            clean_self_text
                .as_deref()
                .map(|h| HtmlSanitizer::plain_text_excerpt_from_clean(h, MAX_SUMMARY_CHARS))
                .filter(|s| !s.is_empty())
        });
    PreparedSyncBoardItem::from_sanitized_fields(
        item,
        parsed_url.to_string(),
        clean_disc,
        clean_summary,
        clean_self_text,
    )
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use chrono::Utc;
    use roche_core::boards::{BoardOrderMode, BoardType};

    use super::{prepare_sync_boards, prepare_sync_entry};
    use crate::{
        db::{
            Db, PeerSyncRequest, SyncBoardItemRecord, SyncBoardRecord, SyncEntryContent,
            SyncEntryRecord, deterministic_board_id,
        },
        domain::{ContentType, EntryKind},
    };

    #[test]
    fn test_prepare_sync_entry_sanitizes_html_and_extracts_excerpt_and_thumbnail() {
        let rec = SyncEntryRecord {
            id: "entry-1".to_owned(),
            kind: EntryKind::Article,
            title: "Example".to_owned(),
            creators: Vec::new(),
            url: Some("https://example.com/posts/1".to_owned()),
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            identifiers: Vec::new(),
            merged_into_id: None,
            created_at: None,
            updated_at: None,
            hlc: String::new(),
            content: Some(SyncEntryContent {
                content_type: ContentType::Article,
                content_html: Some(
                    "<script>alert(1)</script><p>Hello <b>world</b></p><img src=\"/hero.png\">"
                        .to_owned(),
                ),
                audio_url: None,
                video_url: None,
                duration: None,
            }),
            state: None,
            collection_spec: None,
            feed_source: None,
        };

        let prepared = prepare_sync_entry(rec);
        let html = prepared.clean_html.as_deref().unwrap_or("");
        assert!(!html.contains("<script"));
        assert!(html.contains("<p>Hello <b>world</b></p>"));
        assert_eq!(prepared.clean_summary.as_deref(), Some("Hello world"));
        assert_eq!(prepared.clean_thumb.as_deref(), Some("https://example.com/hero.png"));
    }

    #[tokio::test]
    async fn test_prepare_and_merge_board_snapshot_sanitizes_self_text_html_off_write_lock() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = Utc::now();
        let board_id = deterministic_board_id("hacker_news", "ask");

        let raw_boards = vec![SyncBoardRecord {
            id: board_id.clone(),
            adapter_type: BoardType::HackerNews,
            source_key: "ask".to_owned(),
            source_url: "https://news.ycombinator.com/ask".to_owned(),
            source_config_json: r#"{"section":"ask"}"#.to_owned(),
            title: "Ask HN".to_owned(),
            order_mode: BoardOrderMode::Ranked,
            poll_interval: 30,
            is_active: true,
            last_polled_at: Some(now),
            last_polled_by: Some("untrusted-peer".to_owned()),
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            snapshot_fetched_at: Some(now),
            snapshot_hlc: "001795463000000-0001-untrusted-peer".to_owned(),
            created_at: now,
            updated_at: now,
            hlc: "001795463000000-0000-untrusted-peer".to_owned(),
            snapshot_items: Some(vec![SyncBoardItemRecord {
                external_id: "9001".to_owned(),
                rank: 1,
                title: "Ask HN: Security test".to_owned(),
                url: "https://news.ycombinator.com/item?id=9001".to_owned(),
                discussion_url: Some("https://news.ycombinator.com/item?id=9001".to_owned()),
                author: Some("mallory".to_owned()),
                domain: Some("news.ycombinator.com".to_owned()),
                published_at: Some(now),
                score: Some(10),
                comment_count: Some(2),
                summary: None,
                self_text_html: Some(
                    r#"<p>Safe text</p><script>alert(1)</script><img src="https://example.com/a.png" onerror="steal()">"#
                        .to_owned(),
                ),
                metadata_json: "{}".to_owned(),
                fetched_at: now,
            },
            SyncBoardItemRecord {
                external_id: "9002".to_owned(),
                rank: 2,
                title: "Blocked Private URL Item".to_owned(),
                url: "http://127.0.0.1/internal".to_owned(),
                discussion_url: None,
                author: None,
                domain: None,
                published_at: Some(now),
                score: None,
                comment_count: None,
                summary: None,
                self_text_html: None,
                metadata_json: "{}".to_owned(),
                fetched_at: now,
            }]),
        },
        SyncBoardRecord {
            id: "invalid-board".to_owned(),
            adapter_type: BoardType::HackerNews,
            source_key: "nonexistent-section".to_owned(),
            source_url: "http://127.0.0.1/ssrf".to_owned(),
            source_config_json: r#"{"section":"nonexistent"}"#.to_owned(),
            title: "Invalid Board".to_owned(),
            order_mode: BoardOrderMode::Ranked,
            poll_interval: 30,
            is_active: true,
            last_polled_at: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            snapshot_fetched_at: None,
            snapshot_hlc: String::new(),
            created_at: now,
            updated_at: now,
            hlc: "001795463000000-0000-untrusted-peer".to_owned(),
            snapshot_items: None,
        }];

        let prepared_boards = prepare_sync_boards(raw_boards);
        assert_eq!(prepared_boards.len(), 1, "invalid board spec must be dropped off-lock");
        assert_eq!(
            prepared_boards[0].snapshot_items.as_ref().map(Vec::len),
            Some(1),
            "private-IP snapshot item must be dropped off-lock"
        );
        let req =
            PeerSyncRequest { peer_id: "untrusted-peer".to_owned(), ..PeerSyncRequest::default() };
        db.sync().merge_peer_state_prepared(&req, &[], &prepared_boards).await.unwrap();

        let stored = db.boards().get_item(&board_id, "9001").await.unwrap().unwrap();
        let html = stored.self_text_html.as_deref().unwrap();
        assert!(html.contains("Safe text"));
        assert!(!html.contains("<script"), "script tag must be stripped: {html}");
        assert!(!html.contains("onerror"), "inline event handler must be stripped: {html}");
        assert_eq!(stored.summary.as_deref(), Some("Safe text"));
        assert!(db.boards().get_item(&board_id, "9002").await.unwrap().is_none());
    }
}
