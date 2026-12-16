use std::collections::HashSet;

use chrono::{DateTime, Utc};
use roche_core::{
    boards::BoardSourceSpec,
    crdt::{MAX_SYNC_BOARD_SNAPSHOT_ITEMS, MAX_SYNC_BOARDS, MAX_SYNC_GENERATORS},
    identity::deterministic_feed_id,
    url_guard::{
        MAX_SYNC_URL_LEN, is_syncable_item_url, is_syncable_public_url, is_syncable_tombstone,
    },
};
use serde::Serialize;
use url::Url;

use super::{AppError, RocheService};
use crate::{
    content::{HtmlSanitizer, MAX_SUMMARY_CHARS},
    db::{
        EntryIdentifier, PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard,
        PreparedSyncBoardItem, PreparedSyncEntry, SyncBoardItemRecord, SyncBoardRecord,
        SyncCollectionMembershipsSnapshot, SyncEntryRecord,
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

const MAX_SYNC_ENTRIES: usize = 15_000;
const MAX_SYNC_TOMBSTONES: usize = 10_000;
const MAX_SYNC_COLLECTION_ENTRIES: usize = 25_000;
const MAX_SYNC_CONSUMPTION_LOG: usize = 25_000;
const MAX_SYNC_COMPARISONS: usize = 25_000;
const MAX_SYNC_BOARD_ITEM_STATES: usize = 25_000;

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct SyncStatus {
    pub status: &'static str,
    pub feeds_count: usize,
    pub unread_items_count: i64,
    pub archived_items_count: i64,
    pub is_refreshing: bool,
    pub active_refresh_count: usize,
    pub timestamp: DateTime<Utc>,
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

        let active_refresh_count = self.service.active_refresh_count();
        Ok(SyncStatus {
            status: "ok",
            feeds_count,
            unread_items_count,
            archived_items_count,
            is_refreshing: active_refresh_count > 0,
            active_refresh_count,
            timestamp: now_utc(),
        })
    }

    pub async fn peer_sync(&self, mut req: PeerSyncRequest) -> Result<PeerSyncResponse, AppError> {
        validate_peer_sync_limits(&req)?;
        sanitize_peer_sync_request(&mut req);
        let has_ranking_changes = !req.comparisons.is_empty()
            || req.entries.iter().any(|e| e.merged_into_id.is_some())
            || req
                .tombstones
                .iter()
                .any(|t| t.entity_type == crate::db::ActivityEntityType::Comparison);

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
        if has_ranking_changes {
            self.service.spawn_ep_cache_warm();
        }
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

    req.tombstones.retain(|t| {
        let valid = is_syncable_tombstone(t.entity_type.as_str(), &t.natural_key);
        if !valid {
            tracing::warn!(
                entity_type = t.entity_type.as_str(),
                "Skipping non-syncable tombstone in peer_sync"
            );
        }
        valid
    });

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

fn sanitize_sync_media_url(raw: Option<&str>) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
    if trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let parsed = parse_public_url(trimmed).ok()?;
    (parsed.as_str().len() <= MAX_SYNC_URL_LEN).then(|| String::from(parsed))
}

fn record_skipped_feed(skipped_feed_ids: &mut HashSet<String>, entry_id: &str, raw_feed_url: &str) {
    let trimmed_id = entry_id.trim();
    if !trimmed_id.is_empty() {
        skipped_feed_ids.insert(trimmed_id.to_owned());
    }
    let trimmed_url = raw_feed_url.trim();
    if !trimmed_url.is_empty() {
        skipped_feed_ids.insert(deterministic_feed_id(trimmed_url));
    }
}

fn sanitize_sync_entry_identifiers(identifiers: &mut Vec<EntryIdentifier>) {
    identifiers.retain(|ident| match ident.scheme.trim().to_ascii_lowercase().as_str() {
        "url" => is_syncable_item_url(&ident.value),
        "feed_url" => is_syncable_public_url(&ident.value),
        _ => true,
    });
}

fn sanitize_sync_feed_source(
    entry_id: &str,
    fs: &mut crate::db::SyncFeedSource,
    skipped_feed_ids: &mut HashSet<String>,
) -> bool {
    let raw_feed_url = fs.feed_url.trim();
    let parsed_feed_url = match parse_public_url(raw_feed_url) {
        Ok(parsed)
            if raw_feed_url.len() <= MAX_SYNC_URL_LEN
                && parsed.as_str().len() <= MAX_SYNC_URL_LEN =>
        {
            parsed
        }
        Ok(oversized) => {
            tracing::warn!(
                id = %entry_id,
                url_len = raw_feed_url.len().max(oversized.as_str().len()),
                "Skipping oversized feed URL in peer_sync"
            );
            record_skipped_feed(skipped_feed_ids, entry_id, oversized.as_str());
            return false;
        }
        Err(err) => {
            tracing::warn!(
                id = %entry_id,
                error = %err,
                "Skipping non-public or disallowed feed URL in peer_sync"
            );
            record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
            return false;
        }
    };
    match FeedSource::Url(parsed_feed_url).into_feed_url(fs.source_type) {
        Ok((resolved_type, validated_url)) => {
            fs.source_type = resolved_type;
            fs.feed_url = validated_url.to_string();
            let had_site_url = fs.site_url.as_deref().is_some_and(|s| !s.trim().is_empty());
            fs.site_url = sanitize_sync_media_url(fs.site_url.as_deref());
            if had_site_url && fs.site_url.is_none() {
                tracing::warn!(
                    id = %entry_id,
                    "Clearing invalid or disallowed site_url on synced feed in peer_sync"
                );
            }
            true
        }
        Err(err) => {
            tracing::warn!(
                id = %entry_id,
                error = %err,
                "Skipping incompatible feed URL in peer_sync"
            );
            record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
            false
        }
    }
}

fn sanitize_sync_entry_urls(
    entry: &mut SyncEntryRecord,
    skipped_feed_ids: &mut HashSet<String>,
) -> bool {
    if let Some(ref mut fs) = entry.feed_source {
        if !sanitize_sync_feed_source(&entry.id, fs, skipped_feed_ids) {
            return false;
        }
        sanitize_sync_entry_identifiers(&mut entry.identifiers);
        if entry.thumbnail_url.as_deref().is_some_and(|u| u.trim().len() > MAX_SYNC_URL_LEN) {
            tracing::warn!(
                id = %entry.id,
                "Clearing oversized thumbnail_url on synced feed in peer_sync"
            );
            entry.thumbnail_url = None;
        }
        return true;
    }

    if let Some(raw_url) = entry.url.as_deref().map(str::trim).filter(|s| !s.is_empty())
        && !is_syncable_item_url(raw_url)
    {
        tracing::warn!(
            id = %entry.id,
            "Skipping or clearing invalid entry URL in peer_sync"
        );
        if entry.state.is_some() || entry.content.is_some() {
            return false;
        }
        entry.url = None;
    }

    sanitize_sync_entry_identifiers(&mut entry.identifiers);

    if let Some(ref mut ct) = entry.content {
        let had_audio = ct.audio_url.as_deref().is_some_and(|s| !s.trim().is_empty());
        ct.audio_url = sanitize_sync_media_url(ct.audio_url.as_deref());
        if had_audio && ct.audio_url.is_none() {
            tracing::warn!(
                id = %entry.id,
                "Clearing invalid or disallowed audio_url on synced entry in peer_sync"
            );
        }

        let had_video = ct.video_url.as_deref().is_some_and(|s| !s.trim().is_empty());
        ct.video_url = sanitize_sync_media_url(ct.video_url.as_deref());
        if had_video && ct.video_url.is_none() {
            tracing::warn!(
                id = %entry.id,
                "Clearing invalid or disallowed video_url on synced entry in peer_sync"
            );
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
pub fn prepare_sync_entry(mut rec: SyncEntryRecord) -> PreparedSyncEntry {
    let is_user_edited =
        roche_core::crdt::extract_entry_edited_hlc_from_value(rec.metadata.as_ref()).is_some();
    if !is_user_edited {
        if let Some(ref mut fs) = rec.feed_source {
            let clean_title = roche_core::math::normalize_plain_text(&rec.title);
            if !clean_title.is_empty() {
                rec.title = clean_title;
            }
            if let Some(ref mut feed_title) = fs.feed_title {
                let clean_feed_title = roche_core::math::normalize_plain_text(feed_title);
                if !clean_feed_title.is_empty() {
                    *feed_title = clean_feed_title;
                }
            }
        } else {
            let clean_title = roche_core::math::normalize_title_text(&rec.title);
            if !clean_title.is_empty() {
                rec.title = clean_title;
            }
        }
    }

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
            .map(|s| HtmlSanitizer::plain_text_excerpt_preserving_math(s, MAX_SUMMARY_CHARS))
            .filter(|s| !s.is_empty())
            .or_else(|| {
                clean_html
                    .as_deref()
                    .map(|h| HtmlSanitizer::plain_text_excerpt_from_clean(h, MAX_SUMMARY_CHARS))
                    .filter(|s| !s.is_empty())
            })
    } else {
        rec.summary
            .as_deref()
            .map(roche_core::math::normalize_plain_paragraphs)
            .filter(|s| !s.is_empty())
    };

    let clean_thumb = if rec.feed_source.is_some() {
        rec.thumbnail_url
            .as_deref()
            .and_then(|u| roche_core::url_guard::resolve_and_validate_favicon_url(u, None))
    } else {
        rec.thumbnail_url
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
            })
    };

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
            let clean_board_title = roche_core::math::normalize_plain_text(&board.title);
            if !clean_board_title.is_empty() {
                board.title = clean_board_title;
            }
            let snapshot_items = board
                .snapshot_items
                .take()
                .map(|items| items.into_iter().filter_map(prepare_sync_board_item).collect());
            Some(PreparedSyncBoard::from_sanitized_fields(board, spec, snapshot_items))
        })
        .collect()
}

fn prepare_sync_board_item(mut item: SyncBoardItemRecord) -> Option<PreparedSyncBoardItem> {
    let clean_title = roche_core::math::normalize_title_text(&item.title);
    if !clean_title.is_empty() {
        item.title = clean_title;
    }
    item.author = item
        .author
        .as_deref()
        .map(roche_core::math::normalize_plain_text)
        .filter(|a| !a.is_empty());
    let raw_url = item.url.trim();
    if raw_url.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let parsed_url = parse_public_url(raw_url).ok()?;
    if parsed_url.as_str().len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let clean_disc = item
        .discussion_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty() && s.len() <= MAX_SYNC_URL_LEN)
        .and_then(|u| parse_public_url(u).ok())
        .filter(|u| u.as_str().len() <= MAX_SYNC_URL_LEN)
        .map(String::from);
    let clean_self_text = item
        .self_text_html
        .as_deref()
        .map(|h| HtmlSanitizer::clean_with_base(h, Some(&parsed_url)))
        .filter(|h| !h.trim().is_empty());
    let clean_summary = item
        .summary
        .as_deref()
        .map(|s| HtmlSanitizer::plain_text_excerpt_preserving_math(s, MAX_SUMMARY_CHARS))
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
    use std::collections::HashSet;

    use chrono::Utc;
    use roche_core::{
        boards::{BoardOrderMode, BoardType},
        identity::{deterministic_board_id, deterministic_feed_id},
    };
    use url::Url;

    use super::{
        MAX_SYNC_URL_LEN, prepare_sync_boards, prepare_sync_entry, sanitize_peer_sync_request,
        sanitize_sync_entry_urls, sanitize_sync_media_url,
    };
    use crate::{
        db::{
            Db, EntryIdentifier, PeerSyncRequest, SyncBoardItemRecord, SyncBoardRecord,
            SyncCollectionEntryRecord, SyncEntryContent, SyncEntryRecord, SyncFeedSource,
        },
        domain::{ContentType, EntryKind, FeedType},
    };

    fn sample_sync_entry(id: &str) -> SyncEntryRecord {
        SyncEntryRecord {
            id: id.to_owned(),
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
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        }
    }

    #[test]
    fn test_sanitize_sync_entry_urls_rejects_parser_differential_and_oversized_feed_urls() {
        let oversized = format!("https://example.com/{}.xml", "a".repeat(MAX_SYNC_URL_LEN));
        for bad_url in [
            "http://0x7f000001/feed.xml",
            "http://0177.0.0.1/feed.xml",
            "https://0x5db8d822/feed.xml",
            "https://example.com\\@127.0.0.1/feed.xml",
            "https://example.com/feed\r\n.xml",
            "ht\ttps://example.com/feed.xml",
            "http://127.0.0.1/feed.xml",
            oversized.as_str(),
        ] {
            let mut entry = sample_sync_entry("feed-bad");
            entry.kind = EntryKind::Collection;
            entry.url = None;
            entry.feed_source = Some(SyncFeedSource {
                feed_url: bad_url.to_owned(),
                source_type: FeedType::Rss,
                ..SyncFeedSource::default()
            });
            let mut skipped = HashSet::new();
            assert!(
                !sanitize_sync_entry_urls(&mut entry, &mut skipped),
                "expected feed URL to be rejected: {bad_url:?}"
            );
            assert!(skipped.contains("feed-bad"));
            if let Ok(parsed) = Url::parse(bad_url.trim()) {
                assert!(
                    skipped.contains(&deterministic_feed_id(parsed.as_str())),
                    "expected deterministic feed id in skipped set for {bad_url:?}"
                );
            }
        }

        // Orphaned feed items linked via deterministic_feed_id to a blocked parser-differential feed
        // must still be pruned by sanitize_peer_sync_request.
        let backslash_feed_url = "https://example.com\\@127.0.0.1/feed.xml";
        let blocked_det_id =
            deterministic_feed_id(Url::parse(backslash_feed_url).unwrap().as_str());
        let mut feed_entry = sample_sync_entry("");
        feed_entry.kind = EntryKind::Collection;
        feed_entry.url = None;
        feed_entry.feed_source = Some(SyncFeedSource {
            feed_url: backslash_feed_url.to_owned(),
            source_type: FeedType::Rss,
            ..SyncFeedSource::default()
        });
        let orphan_item = sample_sync_entry("item-orphan");
        let mut req = PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![feed_entry, orphan_item],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: blocked_det_id,
                entry_id: "item-orphan".to_owned(),
                position: None,
                added_at: Utc::now(),
                hlc: String::new(),
            }],
            ..PeerSyncRequest::default()
        };
        sanitize_peer_sync_request(&mut req);
        assert!(req.entries.is_empty());
        assert!(req.collection_entries.is_empty());

        // Valid public feed URL is accepted and canonicalized.
        let mut valid_feed = sample_sync_entry("feed-good");
        valid_feed.kind = EntryKind::Collection;
        valid_feed.url = None;
        valid_feed.feed_source = Some(SyncFeedSource {
            feed_url: "  HTTPS://Example.COM:443/feed.xml  ".to_owned(),
            source_type: FeedType::Rss,
            ..SyncFeedSource::default()
        });
        let mut skipped = HashSet::new();
        assert!(sanitize_sync_entry_urls(&mut valid_feed, &mut skipped));
        assert!(skipped.is_empty());
        assert_eq!(
            valid_feed.feed_source.as_ref().unwrap().feed_url,
            "https://example.com/feed.xml"
        );
    }

    #[test]
    fn test_sanitize_sync_entry_urls_prunes_orphans_on_incompatible_feed_url() {
        // Incompatible feed URL (fails `FeedSource::into_feed_url`) must also record
        // deterministic_feed_id so linked collection_entries and orphaned items are pruned.
        let incompatible_url = "https://example.com/feed.xml";
        let incompatible_det_id = deterministic_feed_id(incompatible_url);
        let mut yt_feed = sample_sync_entry("");
        yt_feed.kind = EntryKind::Collection;
        yt_feed.url = None;
        yt_feed.feed_source = Some(SyncFeedSource {
            feed_url: incompatible_url.to_owned(),
            source_type: FeedType::Youtube,
            ..SyncFeedSource::default()
        });
        let mut skipped_incompat = HashSet::new();
        assert!(!sanitize_sync_entry_urls(&mut yt_feed, &mut skipped_incompat));
        assert!(skipped_incompat.contains(&incompatible_det_id));

        let mut req_incompat = PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![yt_feed, sample_sync_entry("item-yt-orphan")],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: incompatible_det_id,
                entry_id: "item-yt-orphan".to_owned(),
                position: None,
                added_at: Utc::now(),
                hlc: String::new(),
            }],
            ..PeerSyncRequest::default()
        };
        sanitize_peer_sync_request(&mut req_incompat);
        assert!(req_incompat.entries.is_empty());
        assert!(req_incompat.collection_entries.is_empty());
    }

    #[test]
    fn test_sanitize_sync_entry_urls_clears_bad_media_urls_and_canonicalizes_valid_ones() {
        assert_eq!(sanitize_sync_media_url(None), None);
        assert_eq!(sanitize_sync_media_url(Some("")), None);
        assert_eq!(sanitize_sync_media_url(Some("   ")), None);
        assert_eq!(
            sanitize_sync_media_url(Some("  HTTPS://CDN.Example.COM:443/ep1.mp3?x=1  ")).as_deref(),
            Some("https://cdn.example.com/ep1.mp3?x=1")
        );

        let oversized = format!("https://cdn.example.com/{}.mp3", "a".repeat(MAX_SYNC_URL_LEN));
        for bad_media in [
            "http://0x7f000001/a.mp3",
            "http://0177.0.0.1/a.mp3",
            "https://0x5db8d822/a.mp3",
            "https://example.com\\@127.0.0.1/a.mp3",
            "https://example.com/a\r\n.mp3",
            "https://user:pass@cdn.example.com/a.mp3",
            "http://127.0.0.1/a.mp3",
            oversized.as_str(),
        ] {
            let mut entry = sample_sync_entry("media-bad");
            entry.content = Some(SyncEntryContent {
                content_type: ContentType::Audio,
                content_html: None,
                audio_url: Some(bad_media.to_owned()),
                video_url: Some(bad_media.to_owned()),
                duration: Some(120),
            });
            let mut skipped = HashSet::new();
            assert!(sanitize_sync_entry_urls(&mut entry, &mut skipped));
            let ct = entry.content.as_ref().unwrap();
            assert_eq!(ct.audio_url, None, "expected audio_url to be cleared for {bad_media:?}");
            assert_eq!(ct.video_url, None, "expected video_url to be cleared for {bad_media:?}");
        }

        // Blank values normalize to None, and valid public media URLs are canonicalized cleanly.
        let mut entry = sample_sync_entry("media-good");
        entry.content = Some(SyncEntryContent {
            content_type: ContentType::Video,
            content_html: None,
            audio_url: Some("  HTTPS://CDN.Example.COM:443/ep1.mp3  ".to_owned()),
            video_url: Some("  HTTPS://Media.Example.ORG:443/ep1.mp4  ".to_owned()),
            duration: Some(300),
        });
        let mut skipped = HashSet::new();
        assert!(sanitize_sync_entry_urls(&mut entry, &mut skipped));
        let ct = entry.content.as_ref().unwrap();
        assert_eq!(ct.audio_url.as_deref(), Some("https://cdn.example.com/ep1.mp3"));
        assert_eq!(ct.video_url.as_deref(), Some("https://media.example.org/ep1.mp4"));

        entry.content.as_mut().unwrap().audio_url = Some("   ".to_owned());
        entry.content.as_mut().unwrap().video_url = Some(String::new());
        assert!(sanitize_sync_entry_urls(&mut entry, &mut skipped));
        let ct = entry.content.as_ref().unwrap();
        assert_eq!(ct.audio_url, None);
        assert_eq!(ct.video_url, None);
    }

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
            title: "<i>Ask</i> HN &mdash; Top".to_owned(),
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
                author: Some("<b>mallory</b> &amp; co".to_owned()),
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
        assert_eq!(prepared_boards[0].snapshot_items.as_ref().map(Vec::len), Some(1));
        let req =
            PeerSyncRequest { peer_id: "untrusted-peer".to_owned(), ..PeerSyncRequest::default() };
        db.sync().merge_peer_state_prepared(&req, &[], &prepared_boards).await.unwrap();

        assert_eq!(db.boards().get(&board_id).await.unwrap().unwrap().title, "Ask HN — Top");
        let stored = db.boards().get_item(&board_id, "9001").await.unwrap().unwrap();
        assert_eq!(stored.author.as_deref(), Some("mallory & co"));
        let html = stored.self_text_html.as_deref().unwrap();
        assert!(html.contains("Safe text"));
        assert!(!html.contains("<script"), "script tag must be stripped: {html}");
        assert!(!html.contains("onerror"), "inline event handler must be stripped: {html}");
        assert_eq!(stored.summary.as_deref(), Some("Safe text"));
        assert!(db.boards().get_item(&board_id, "9002").await.unwrap().is_none());
    }

    #[test]
    fn test_sanitize_sync_entry_rejects_parser_differential_urls_and_bad_identifiers() {
        let prefix = "https://example.com/";
        let exact_2048 = format!("{prefix}{}", "a".repeat(MAX_SYNC_URL_LEN - prefix.len()));
        let over_2049 = format!("{exact_2048}a");

        // Exact 2048-byte URL is accepted on an inbox item, and URL/feed_url identifiers are
        // filtered symmetrically with outbound sync.
        let mut ok_entry = sample_sync_entry("entry-2048");
        ok_entry.url = Some(exact_2048);
        ok_entry.content = Some(SyncEntryContent::default());
        ok_entry.identifiers = vec![
            EntryIdentifier {
                scheme: "url".to_owned(),
                value: "https://example.com/item".to_owned(),
            },
            EntryIdentifier { scheme: "url".to_owned(), value: "localpdf://doc-1".to_owned() },
            EntryIdentifier {
                scheme: "url".to_owned(),
                value: "https://user:pass@example.com/secret".to_owned(),
            },
            EntryIdentifier {
                scheme: "feed_url".to_owned(),
                value: "https://example.com/rss.xml".to_owned(),
            },
            EntryIdentifier {
                scheme: "feed_url".to_owned(),
                value: "http://127.0.0.1/private.xml".to_owned(),
            },
            EntryIdentifier { scheme: "isbn".to_owned(), value: "9780262033848".to_owned() },
        ];
        let mut skipped = HashSet::new();
        assert!(sanitize_sync_entry_urls(&mut ok_entry, &mut skipped));
        let kept_idents: Vec<(&str, &str)> =
            ok_entry.identifiers.iter().map(|i| (i.scheme.as_str(), i.value.as_str())).collect();
        assert_eq!(
            kept_idents,
            vec![
                ("url", "https://example.com/item"),
                ("feed_url", "https://example.com/rss.xml"),
                ("isbn", "9780262033848"),
            ]
        );

        // Parser-differential & >2048-byte item URLs are rejected on inbox entries and cleared on
        // pure catalog entries.
        for bad_url in [
            "https://example.com\\@127.0.0.1/article",
            "https://example.com/a\r\nX-Injected: 1",
            "ht\ttps://example.com/article",
            "https:example.com/article",
            "https://@example.com/article",
            "localpdf://doc-1",
            over_2049.as_str(),
        ] {
            let mut inbox = sample_sync_entry("inbox-bad");
            inbox.url = Some(bad_url.to_owned());
            inbox.content = Some(SyncEntryContent::default());
            let mut skipped_inbox = HashSet::new();
            assert!(
                !sanitize_sync_entry_urls(&mut inbox, &mut skipped_inbox),
                "inbox entry with bad URL must be rejected: {bad_url:?}"
            );

            let mut catalog = sample_sync_entry("catalog-bad");
            catalog.kind = EntryKind::Book;
            catalog.url = Some(bad_url.to_owned());
            let mut skipped_cat = HashSet::new();
            assert!(sanitize_sync_entry_urls(&mut catalog, &mut skipped_cat));
            assert_eq!(catalog.url, None, "catalog entry with bad URL must clear url: {bad_url:?}");
        }
    }

    #[test]
    fn test_sanitize_peer_sync_filters_non_syncable_tombstones() {
        // Inbound tombstones filter out localpdf, private/tailnet feeds, and credentialed URLs.
        let now = Utc::now();
        let make_tomb =
            |entity_type: crate::db::ActivityEntityType, key: &str| crate::db::SyncTombstone {
                entity_type,
                natural_key: key.to_owned(),
                deleted_at: now,
                hlc: "001795463000000-0000-peer-a".to_owned(),
            };
        let mut req = PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            tombstones: vec![
                make_tomb(crate::db::ActivityEntityType::Item, "manual\0https://example.com/ok"),
                make_tomb(crate::db::ActivityEntityType::Item, "manual\0localpdf://doc-1"),
                make_tomb(
                    crate::db::ActivityEntityType::Item,
                    "manual\0https://user:pass@example.com/secret",
                ),
                make_tomb(crate::db::ActivityEntityType::Feed, "https://example.com/rss.xml"),
                make_tomb(crate::db::ActivityEntityType::Feed, "http://192.168.1.5/rss.xml"),
                make_tomb(
                    crate::db::ActivityEntityType::Feed,
                    "https://node.tail1234.ts.net/rss.xml",
                ),
                make_tomb(
                    crate::db::ActivityEntityType::Feed,
                    "550e8400-e29b-41d4-a716-446655440000",
                ),
                make_tomb(
                    crate::db::ActivityEntityType::CollectionEntry,
                    "col-1\0localpdf://doc-1",
                ),
                make_tomb(crate::db::ActivityEntityType::Board, "hacker_news\0top"),
                make_tomb(crate::db::ActivityEntityType::Board, "rss\0http://127.0.0.1/board"),
            ],
            ..PeerSyncRequest::default()
        };
        sanitize_peer_sync_request(&mut req);
        let kept_keys: Vec<&str> = req.tombstones.iter().map(|t| t.natural_key.as_str()).collect();
        assert_eq!(
            kept_keys,
            vec![
                "manual\0https://example.com/ok",
                "https://example.com/rss.xml",
                "550e8400-e29b-41d4-a716-446655440000",
                "hacker_news\0top",
            ]
        );
    }

    #[test]
    fn test_prepare_sync_entry_cleans_catalog_summary_and_respects_edited_hlc() {
        let base_entry = SyncEntryRecord {
            id: "entry-1".to_owned(),
            kind: roche_core::domain::EntryKind::Paper,
            title: r#"<span class="j"><i>Nature</i></span> &mdash; Study"#.to_owned(),
            creators: Vec::new(),
            url: Some("https://example.com/paper".to_owned()),
            published_at: None,
            release_year: None,
            summary: Some(
                "<p>In <i>Nature</i>, we prove $x < y$ and &alpha;-synuclein.</p>\n\nSecond paragraph with Vec<T> &mdash; details."
                    .to_owned(),
            ),
            thumbnail_url: None,
            metadata: None,
            identifiers: Vec::new(),
            merged_into_id: None,
            created_at: None,
            updated_at: None,
            hlc: "001795463000000-0000-peer-a".to_owned(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        };

        // Unedited catalog-only entry cleans summary HTML (preserving `\n\n` paragraphs) AND
        // normalizes title cleanly.
        let prepared = prepare_sync_entry(base_entry.clone());
        assert_eq!(prepared.record.title, "<i>Nature</i> — Study");
        assert_eq!(
            prepared.clean_summary.as_deref(),
            Some(
                "In Nature, we prove $x < y$ and α-synuclein.\n\nSecond paragraph with Vec<T> — details."
            )
        );

        // User-edited entry (`edited_hlc` set) preserves exact user title verbatim while still
        // sanitizing catalog summary HTML.
        let mut edited = base_entry;
        edited.title = "Custom <span class=\"raw\">Title</span>".to_owned();
        edited.metadata = Some(serde_json::json!({ "edited_hlc": "001795463000001-0000-peer-a" }));
        let prepared_edited = prepare_sync_entry(edited);
        assert_eq!(prepared_edited.record.title, "Custom <span class=\"raw\">Title</span>");
        assert_eq!(
            prepared_edited.clean_summary.as_deref(),
            Some(
                "In Nature, we prove $x < y$ and α-synuclein.\n\nSecond paragraph with Vec<T> — details."
            )
        );
    }
}
