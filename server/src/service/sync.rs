use std::collections::HashSet;

use roche_core::UtcDateTime;
use roche_core::{
    boards::BoardSourceSpec,
    crdt::{MAX_SYNC_BOARD_SNAPSHOT_ITEMS, MAX_SYNC_BOARDS, MAX_SYNC_GENERATORS},
    html::{HtmlSanitizer, MAX_SUMMARY_CHARS},
    identity::deterministic_feed_id,
    media_urls::{extract_first_image_url_with_base, resolve_and_validate_thumbnail_url},
    url_guard::{
        MAX_SYNC_URL_LEN, is_syncable_item_url, is_syncable_public_url, is_syncable_tombstone,
        parse_syncable_item_url,
    },
};
use serde::Serialize;
use url::Url;

use super::{AppError, RocheService};
use crate::{
    db::{
        EntryIdentifier, PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard,
        PreparedSyncBoardItem, PreparedSyncEntry, SanitizedSyncEntryFields, SyncBoardItemRecord,
        SyncBoardRecord, SyncCollectionMembershipsSnapshot, SyncEntryRecord,
        SyncMembershipRepairRequest, SyncMembershipRepairResponse,
    },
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
const MAX_SYNC_FEED_LINKS: usize = 2_000;
const MAX_SYNC_ENTRY_LINKS: usize = 25_000;
const MAX_SYNC_REBROADCAST_LINKS: usize = 25_000;
const MAX_SYNC_REBROADCAST_CUES: usize = 10_000;
const OFFLOAD_TOMBSTONE_SANITIZE_THRESHOLD: usize = 64;

struct SanitizedEntryUrls {
    parsed_url: Option<Url>,
    raw_url_is_public: bool,
    clean_audio_url: Option<String>,
    clean_video_url: Option<String>,
    server_modified: bool,
    feed_url_rewritten: bool,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct SyncStatus {
    pub status: &'static str,
    pub unread_items_count: i64,
    pub is_refreshing: bool,
    pub active_refresh_count: usize,
    pub timestamp: UtcDateTime,
}

pub struct SyncService<'a> {
    pub(super) service: &'a RocheService,
}

impl SyncService<'_> {
    pub async fn status(&self) -> Result<SyncStatus, AppError> {
        let unread_items_count = self.service.db.items().count_unread().await?;

        let active_refresh_count = self.service.active_refresh_count();
        Ok(SyncStatus {
            status: "ok",
            unread_items_count,
            is_refreshing: active_refresh_count > 0,
            active_refresh_count,
            timestamp: now_utc(),
        })
    }

    pub async fn peer_sync(&self, req: PeerSyncRequest) -> Result<PeerSyncResponse, AppError> {
        validate_peer_sync_limits(&req)?;
        let offload_prepare = !req.entries.is_empty()
            || !req.boards.is_empty()
            || req.tombstones.len() > OFFLOAD_TOMBSTONE_SANITIZE_THRESHOLD;

        // Run request URL sanitization, HTML cleaning, and board preparation off the async
        // runtime (and off the SQLite write lock) whenever the request has non-trivial work.
        let (req, prepared_entries, prepared_boards, has_ranking_changes) = if offload_prepare {
            tokio::task::spawn_blocking(move || sanitize_and_prepare_peer_sync_request(req))
                .await
                .map_err(|e| {
                AppError::Internal(anyhow::anyhow!("Sync request preparation failed: {e}"))
            })?
        } else {
            sanitize_and_prepare_peer_sync_request(req)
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
                let inserted_ids: Vec<String> =
                    inserted_candidates.iter().map(|(id, _)| id.clone()).collect();
                if let Ok(by_feed) =
                    ctx.db.rebroadcast().group_podcast_entry_ids_by_feed(&inserted_ids).await
                {
                    for (feed_id, entry_ids) in by_feed {
                        crate::service::auto_detect_rebroadcasts_after_feed_poll(
                            ctx.db, &feed_id, &entry_ids,
                        )
                        .await;
                    }
                }
            });
        }

        Ok(response)
    }

    pub async fn collection_memberships_snapshot(
        &self,
    ) -> Result<SyncCollectionMembershipsSnapshot, AppError> {
        Ok(self.service.db.sync().list_collection_memberships_snapshot().await?)
    }

    pub async fn repair_collection_memberships(
        &self,
        req: SyncMembershipRepairRequest,
    ) -> Result<SyncMembershipRepairResponse, AppError> {
        Ok(self.service.db.sync().repair_collection_memberships(&req).await?)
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
        ("feed_links", req.feed_links.len(), MAX_SYNC_FEED_LINKS),
        ("entry_links", req.entry_links.len(), MAX_SYNC_ENTRY_LINKS),
        ("rebroadcast_links", req.rebroadcast_links.len(), MAX_SYNC_REBROADCAST_LINKS),
        ("rebroadcast_cues", req.rebroadcast_cues.len(), MAX_SYNC_REBROADCAST_CUES),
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

fn sanitize_peer_sync_request_entries(
    req: &mut PeerSyncRequest,
) -> Vec<(SyncEntryRecord, SanitizedEntryUrls)> {
    let mut skipped_feed_ids = HashSet::new();
    let raw_entries = std::mem::take(&mut req.entries);
    let mut kept_entries: Vec<(SyncEntryRecord, SanitizedEntryUrls)> =
        Vec::with_capacity(raw_entries.len());
    for mut entry in raw_entries {
        if let Some(urls) = sanitize_sync_entry_urls_parsed(&mut entry, &mut skipped_feed_ids) {
            kept_entries.push((entry, urls));
        }
    }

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
        req.feed_links.retain(|fl| {
            !skipped_feed_ids.contains(fl.feed_a_id.trim())
                && !skipped_feed_ids.contains(fl.feed_b_id.trim())
        });
        req.entry_links.retain(|el| {
            !skipped_feed_ids.contains(el.entry_a_id.trim())
                && !skipped_feed_ids.contains(el.entry_b_id.trim())
        });
        req.rebroadcast_links.retain(|rl| {
            !skipped_feed_ids.contains(rl.original_entry_id.trim())
                && !skipped_feed_ids.contains(rl.rebroadcast_entry_id.trim())
        });
        req.rebroadcast_cues.retain(|rc| !skipped_feed_ids.contains(rc.entry_id.trim()));
        if !orphaned_feed_items.is_empty() {
            let still_linked: HashSet<&str> =
                req.collection_entries.iter().map(|ce| ce.entry_id.trim()).collect();
            let dropped_orphans: HashSet<String> = orphaned_feed_items
                .into_iter()
                .filter(|id| !still_linked.contains(id.as_str()))
                .collect();
            if !dropped_orphans.is_empty() {
                kept_entries.retain(|(e, _)| !dropped_orphans.contains(e.id.trim()));
                req.entry_links.retain(|el| {
                    !dropped_orphans.contains(el.entry_a_id.trim())
                        && !dropped_orphans.contains(el.entry_b_id.trim())
                });
                req.rebroadcast_links.retain(|rl| {
                    !dropped_orphans.contains(rl.original_entry_id.trim())
                        && !dropped_orphans.contains(rl.rebroadcast_entry_id.trim())
                });
                req.rebroadcast_cues.retain(|rc| !dropped_orphans.contains(rc.entry_id.trim()));
            }
        }
    }

    kept_entries
}

fn sanitize_and_prepare_peer_sync_request(
    mut req: PeerSyncRequest,
) -> (PeerSyncRequest, Vec<PreparedSyncEntry>, Vec<PreparedSyncBoard>, bool) {
    let kept_entries = sanitize_peer_sync_request_entries(&mut req);
    let has_ranking_changes = !req.comparisons.is_empty()
        || kept_entries.iter().any(|(e, _)| e.merged_into_id.is_some())
        || req
            .tombstones
            .iter()
            .any(|t| t.entity_type == crate::db::ActivityEntityType::Comparison);

    let prepared_entries: Vec<PreparedSyncEntry> = kept_entries
        .into_iter()
        .map(|(entry, urls)| prepare_sync_entry_with_urls(entry, urls))
        .collect();
    let prepared_boards = if req.boards.is_empty() {
        Vec::new()
    } else {
        prepare_sync_boards(std::mem::take(&mut req.boards))
    };

    (req, prepared_entries, prepared_boards, has_ranking_changes)
}

#[cfg(test)]
fn sanitize_peer_sync_request(req: &mut PeerSyncRequest) {
    let kept = sanitize_peer_sync_request_entries(req);
    req.entries = kept.into_iter().map(|(e, _)| e).collect();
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

fn sanitize_sync_entry_identifiers(identifiers: &mut Vec<EntryIdentifier>) -> bool {
    let orig_len = identifiers.len();
    identifiers.retain(|ident| match ident.scheme.trim().to_ascii_lowercase().as_str() {
        "url" => is_syncable_item_url(&ident.value),
        "feed_url" => is_syncable_public_url(&ident.value),
        _ => true,
    });
    identifiers.len() != orig_len
}

fn sanitize_sync_feed_source(
    entry_id: &str,
    fs: &mut crate::db::SyncFeedSource,
    skipped_feed_ids: &mut HashSet<String>,
) -> Option<(bool, bool)> {
    let raw_feed_url = fs.feed_url.trim();
    if raw_feed_url.len() > MAX_SYNC_URL_LEN {
        tracing::warn!(
            id = %entry_id,
            url_len = raw_feed_url.len(),
            "Skipping oversized feed URL in peer_sync"
        );
        record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
        return None;
    }
    let unwrapped_feed_url = roche_core::feeds::unwrap_feed_subscription_url(raw_feed_url);
    let candidate_feed_url = unwrapped_feed_url.as_deref().unwrap_or(raw_feed_url);
    let parsed_feed_url = match parse_public_url(candidate_feed_url) {
        Ok(parsed)
            if candidate_feed_url.len() <= MAX_SYNC_URL_LEN
                && parsed.as_str().len() <= MAX_SYNC_URL_LEN =>
        {
            parsed
        }
        Ok(oversized) => {
            tracing::warn!(
                id = %entry_id,
                url_len = candidate_feed_url.len().max(oversized.as_str().len()),
                "Skipping oversized feed URL in peer_sync"
            );
            record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
            record_skipped_feed(skipped_feed_ids, entry_id, oversized.as_str());
            return None;
        }
        Err(err) => {
            tracing::warn!(
                id = %entry_id,
                error = %err,
                "Skipping non-public or disallowed feed URL in peer_sync"
            );
            record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
            return None;
        }
    };
    if roche_core::feeds::is_feed_subscription_wrapper_url(&parsed_feed_url) {
        tracing::warn!(
            id = %entry_id,
            "Skipping un-unwrappable subscription wrapper feed URL in peer_sync"
        );
        record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
        return None;
    }
    match FeedSource::Url(parsed_feed_url).into_feed_url(fs.source_type) {
        Ok((resolved_type, validated_url)) => {
            let validated_str = validated_url.to_string();
            let orig_site_url = fs.site_url.clone();
            let feed_url_rewritten = unwrapped_feed_url.is_some()
                || roche_core::identity::feed_natural_key(&validated_str)
                    != roche_core::identity::feed_natural_key(raw_feed_url);
            let mut modified = feed_url_rewritten
                || resolved_type != fs.source_type
                || validated_str != fs.feed_url;
            fs.source_type = resolved_type;
            fs.feed_url = validated_str;
            let had_site_url = fs.site_url.as_deref().is_some_and(|s| !s.trim().is_empty());
            fs.site_url = sanitize_sync_media_url(fs.site_url.as_deref());
            if fs.site_url != orig_site_url {
                modified = true;
            }
            if had_site_url && fs.site_url.is_none() {
                tracing::warn!(
                    id = %entry_id,
                    "Clearing invalid or disallowed site_url on synced feed in peer_sync"
                );
            }
            Some((modified, feed_url_rewritten))
        }
        Err(err) => {
            tracing::warn!(
                id = %entry_id,
                error = %err,
                "Skipping incompatible feed URL in peer_sync"
            );
            record_skipped_feed(skipped_feed_ids, entry_id, raw_feed_url);
            None
        }
    }
}

#[cfg(test)]
fn sanitize_sync_entry_urls(
    entry: &mut SyncEntryRecord,
    skipped_feed_ids: &mut HashSet<String>,
) -> bool {
    sanitize_sync_entry_urls_parsed(entry, skipped_feed_ids).is_some()
}

fn sanitize_feed_entry_urls_parsed(
    entry: &mut SyncEntryRecord,
    skipped_feed_ids: &mut HashSet<String>,
) -> Option<SanitizedEntryUrls> {
    let (mut server_modified, feed_url_rewritten) = {
        let fs = entry.feed_source.as_mut()?;
        sanitize_sync_feed_source(&entry.id, fs, skipped_feed_ids)?
    };
    server_modified |= sanitize_sync_entry_identifiers(&mut entry.identifiers);
    if entry.thumbnail_url.as_deref().is_some_and(|u| u.trim().len() > MAX_SYNC_URL_LEN) {
        tracing::warn!(
            id = %entry.id,
            "Clearing oversized thumbnail_url on synced feed in peer_sync"
        );
        entry.thumbnail_url = None;
        server_modified = true;
    }
    let (parsed_url, raw_url_is_public) = parse_optional_entry_url_once(entry.url.as_deref());
    let clean_audio_url =
        entry.content.as_ref().and_then(|ct| sanitize_sync_media_url(ct.audio_url.as_deref()));
    let clean_video_url =
        entry.content.as_ref().and_then(|ct| sanitize_sync_media_url(ct.video_url.as_deref()));
    if entry
        .content
        .as_ref()
        .is_some_and(|ct| ct.audio_url != clean_audio_url || ct.video_url != clean_video_url)
    {
        server_modified = true;
    }
    Some(SanitizedEntryUrls {
        parsed_url,
        raw_url_is_public,
        clean_audio_url,
        clean_video_url,
        server_modified,
        feed_url_rewritten,
    })
}

fn sanitize_sync_entry_urls_parsed(
    entry: &mut SyncEntryRecord,
    skipped_feed_ids: &mut HashSet<String>,
) -> Option<SanitizedEntryUrls> {
    if entry.feed_source.is_some() {
        return sanitize_feed_entry_urls_parsed(entry, skipped_feed_ids);
    }

    let mut server_modified = false;
    let (parsed_url, raw_url_is_public) =
        if let Some(raw_url) = entry.url.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            if let Some((parsed, is_pub)) = parse_syncable_item_url(raw_url) {
                (Some(parsed), is_pub)
            } else {
                tracing::warn!(
                    id = %entry.id,
                    "Skipping or clearing invalid entry URL in peer_sync"
                );
                if entry.state.is_some() || entry.content.is_some() {
                    return None;
                }
                entry.url = None;
                server_modified = true;
                (None, false)
            }
        } else {
            (None, false)
        };

    server_modified |= sanitize_sync_entry_identifiers(&mut entry.identifiers);

    let mut clean_audio_url = None;
    let mut clean_video_url = None;
    if let Some(ref mut ct) = entry.content {
        let orig_audio = ct.audio_url.clone();
        let had_audio = ct.audio_url.as_deref().is_some_and(|s| !s.trim().is_empty());
        ct.audio_url = sanitize_sync_media_url(ct.audio_url.as_deref());
        if ct.audio_url != orig_audio {
            server_modified = true;
        }
        if had_audio && ct.audio_url.is_none() {
            tracing::warn!(
                id = %entry.id,
                "Clearing invalid or disallowed audio_url on synced entry in peer_sync"
            );
        }
        clean_audio_url.clone_from(&ct.audio_url);

        let orig_video = ct.video_url.clone();
        let had_video = ct.video_url.as_deref().is_some_and(|s| !s.trim().is_empty());
        ct.video_url = sanitize_sync_media_url(ct.video_url.as_deref());
        if ct.video_url != orig_video {
            server_modified = true;
        }
        if had_video && ct.video_url.is_none() {
            tracing::warn!(
                id = %entry.id,
                "Clearing invalid or disallowed video_url on synced entry in peer_sync"
            );
        }
        clean_video_url.clone_from(&ct.video_url);
    }

    if entry.thumbnail_url.as_deref().is_some_and(|u| u.trim().len() > MAX_SYNC_URL_LEN) {
        tracing::warn!(
            id = %entry.id,
            "Clearing oversized thumbnail_url on synced entry in peer_sync"
        );
        entry.thumbnail_url = None;
        server_modified = true;
    }

    Some(SanitizedEntryUrls {
        parsed_url,
        raw_url_is_public,
        clean_audio_url,
        clean_video_url,
        server_modified,
        feed_url_rewritten: false,
    })
}

fn parse_optional_entry_url_once(raw_url: Option<&str>) -> (Option<Url>, bool) {
    let Some(trimmed) = raw_url.map(str::trim).filter(|s| !s.is_empty()) else {
        return (None, false);
    };
    if let Some((parsed, is_pub)) = parse_syncable_item_url(trimmed) {
        return (Some(parsed), is_pub);
    }
    (Url::parse(trimmed).ok(), false)
}

#[cfg(test)]
#[must_use]
pub fn prepare_sync_entry(rec: SyncEntryRecord) -> PreparedSyncEntry {
    let (parsed_url, raw_url_is_public) = parse_optional_entry_url_once(rec.url.as_deref());
    let clean_audio_url =
        rec.content.as_ref().and_then(|c| sanitize_sync_media_url(c.audio_url.as_deref()));
    let clean_video_url =
        rec.content.as_ref().and_then(|c| sanitize_sync_media_url(c.video_url.as_deref()));
    let server_modified = rec
        .content
        .as_ref()
        .is_some_and(|c| c.audio_url != clean_audio_url || c.video_url != clean_video_url);
    prepare_sync_entry_with_urls(
        rec,
        SanitizedEntryUrls {
            parsed_url,
            raw_url_is_public,
            clean_audio_url,
            clean_video_url,
            server_modified,
            feed_url_rewritten: false,
        },
    )
}

fn normalize_sync_entry_titles(rec: &mut SyncEntryRecord) -> bool {
    let is_user_edited =
        roche_core::crdt::extract_entry_edited_hlc_from_value(rec.metadata.as_ref()).is_some();
    if is_user_edited {
        return false;
    }
    let mut modified = false;
    if let Some(ref mut fs) = rec.feed_source {
        let clean_title = roche_core::math::normalize_plain_text(&rec.title);
        if !clean_title.is_empty() && clean_title != rec.title {
            rec.title = clean_title;
            modified = true;
        }
        if let Some(ref mut feed_title) = fs.feed_title {
            let clean_feed_title = roche_core::math::normalize_plain_text(feed_title);
            if !clean_feed_title.is_empty() && clean_feed_title != *feed_title {
                *feed_title = clean_feed_title;
                modified = true;
            }
        }
    } else {
        let clean_title = roche_core::math::normalize_title_text(&rec.title);
        if !clean_title.is_empty() && clean_title != rec.title {
            rec.title = clean_title;
            modified = true;
        }
    }
    modified
}

fn resolve_sync_entry_summary_and_thumb(
    rec: &SyncEntryRecord,
    parsed_url: Option<&Url>,
    clean_html: Option<&str>,
) -> (Option<String>, Option<String>) {
    let clean_summary = if rec.content.is_some() || rec.state.is_some() {
        rec.summary
            .as_deref()
            .map(|s| HtmlSanitizer::plain_text_excerpt_preserving_math(s, MAX_SUMMARY_CHARS))
            .filter(|s| !s.is_empty())
            .or_else(|| {
                clean_html
                    .map(|h| HtmlSanitizer::plain_text_excerpt_from_clean(h, MAX_SUMMARY_CHARS))
                    .filter(|s| !s.is_empty())
            })
    } else {
        rec.summary
            .as_deref()
            .map(roche_core::math::normalize_plain_paragraphs)
            .filter(|s| !s.is_empty())
    };

    let is_user_edited =
        roche_core::crdt::extract_entry_edited_hlc_from_value(rec.metadata.as_ref()).is_some();

    let clean_thumb = if rec.feed_source.is_some() {
        rec.thumbnail_url
            .as_deref()
            .and_then(|u| roche_core::feeds::resolve_and_validate_favicon_url(u, None))
    } else {
        rec.thumbnail_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(|u| resolve_and_validate_thumbnail_url(u, parsed_url))
            .or_else(|| {
                if is_user_edited {
                    None
                } else {
                    clean_html.and_then(|h| extract_first_image_url_with_base(h, parsed_url))
                }
            })
    };

    (clean_summary, clean_thumb)
}

fn prepare_sync_entry_with_urls(
    mut rec: SyncEntryRecord,
    urls: SanitizedEntryUrls,
) -> PreparedSyncEntry {
    let server_modified = urls.server_modified | normalize_sync_entry_titles(&mut rec);

    let raw_html = rec.content.as_ref().and_then(|c| c.content_html.as_deref());
    let clean_html = raw_html
        .map(|h| HtmlSanitizer::clean_with_base(h, urls.parsed_url.as_ref()))
        .filter(|h| !h.trim().is_empty());
    let (clean_summary, clean_thumb) =
        resolve_sync_entry_summary_and_thumb(&rec, urls.parsed_url.as_ref(), clean_html.as_deref());

    PreparedSyncEntry::from_sanitized_fields(
        rec,
        SanitizedSyncEntryFields {
            parsed_url: urls.parsed_url,
            raw_url_is_public: urls.raw_url_is_public,
            clean_html,
            clean_summary,
            clean_thumb,
            clean_audio_url: urls.clean_audio_url,
            clean_video_url: urls.clean_video_url,
            server_modified,
            feed_url_rewritten: urls.feed_url_rewritten,
        },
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
            let title_modified = !clean_board_title.is_empty() && clean_board_title != board.title;
            if title_modified {
                board.title = clean_board_title;
            }
            let orig_item_count = board.snapshot_items.as_ref().map(Vec::len);
            let snapshot_items: Option<Vec<PreparedSyncBoardItem>> = board
                .snapshot_items
                .take()
                .map(|items| items.into_iter().filter_map(prepare_sync_board_item).collect());
            let dropped_items = orig_item_count != snapshot_items.as_ref().map(Vec::len);
            let mut prepared =
                PreparedSyncBoard::from_sanitized_fields(board, spec, snapshot_items);
            if title_modified || dropped_items {
                prepared.server_modified = true;
            }
            Some(prepared)
        })
        .collect()
}

fn prepare_sync_board_item(mut item: SyncBoardItemRecord) -> Option<PreparedSyncBoardItem> {
    let clean_title = roche_core::math::normalize_title_text(&item.title);
    let title_modified = !clean_title.is_empty() && clean_title != item.title;
    if title_modified {
        item.title = clean_title;
    }
    let orig_author = item.author.clone();
    item.author = item
        .author
        .as_deref()
        .map(roche_core::math::normalize_plain_text)
        .filter(|a| !a.is_empty());
    let author_modified = item.author != orig_author;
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
    let mut prepared = PreparedSyncBoardItem::from_sanitized_fields(
        item,
        parsed_url.to_string(),
        clean_disc,
        clean_summary,
        clean_self_text,
    )?;
    if title_modified || author_modified {
        prepared.server_modified = true;
    }
    Some(prepared)
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use std::collections::HashSet;

    use roche_core::UtcDateTime;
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
                added_at: UtcDateTime::now(),
                hlc: String::new(),
            }],
            entry_links: vec![crate::db::SyncEntryLinkRecord {
                entry_a_id: "item-orphan".to_owned(),
                entry_b_id: "item-public".to_owned(),
                status: roche_core::simulcast::LinkStatus::Linked,
                origin: roche_core::simulcast::EntryLinkOrigin::Manual,
                confidence: None,
                created_at: UtcDateTime::now(),
                updated_at: UtcDateTime::now(),
                hlc: String::new(),
            }],
            ..PeerSyncRequest::default()
        };
        sanitize_peer_sync_request(&mut req);
        assert!(req.entries.is_empty());
        assert!(req.collection_entries.is_empty());
        assert!(
            req.entry_links.is_empty(),
            "entry_links referencing orphaned private-feed items must be stripped"
        );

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

        // Bare un-unwrappable Subscribe on Android root URL is rejected cleanly.
        let mut bare_soa_feed = sample_sync_entry("feed-bare-soa");
        bare_soa_feed.kind = EntryKind::Collection;
        bare_soa_feed.url = None;
        bare_soa_feed.feed_source = Some(SyncFeedSource {
            feed_url: "https://subscribeonandroid.com/".to_owned(),
            source_type: FeedType::Podcast,
            ..SyncFeedSource::default()
        });
        let mut skipped_soa = HashSet::new();
        assert!(!sanitize_sync_entry_urls(&mut bare_soa_feed, &mut skipped_soa));
        assert!(skipped_soa.contains("feed-bare-soa"));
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
                added_at: UtcDateTime::now(),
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
        let now = UtcDateTime::now();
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
        let now = UtcDateTime::now();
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

    #[test]
    fn test_single_pass_url_and_metadata_preparation_matches_from_sanitized_fields_parity() {
        // 1. Podcast episode with direct public mp3 URL + podcast metadata sanitization.
        let mut ep = sample_sync_entry("ep-direct-audio");
        ep.kind = EntryKind::PodcastEpisode;
        ep.url = Some("  HTTPS://CDN.Example.ORG:443/shows/ep1.mp3  ".to_owned());
        ep.metadata = Some(serde_json::json!({
            "enclosure_file_size": 12345,
            "podcastindex_chapter_url": "http://127.0.0.1/ssrf-chapters.json",
            "podcastindex_transcript_url": "https://cdn.example.org/transcript.vtt"
        }));

        // 2. arXiv paper URL extracts arxiv_id and canonicalizes URL in one pass.
        let mut paper = sample_sync_entry("arxiv-paper");
        paper.kind = EntryKind::Paper;
        paper.url = Some("https://arxiv.org/abs/2301.07041v2".to_owned());

        // 3. Private/LAN syncable item URL is preserved as canon_url, NOT treated as public audio.
        let mut lan_audio = sample_sync_entry("lan-audio");
        lan_audio.kind = EntryKind::PodcastEpisode;
        lan_audio.url = Some("http://192.168.1.10/local.mp3".to_owned());

        let req = PeerSyncRequest {
            peer_id: "peer-parity".to_owned(),
            entries: vec![ep, paper, lan_audio],
            ..PeerSyncRequest::default()
        };
        let (_sanitized_req, prepared, _boards, _ranking) =
            super::sanitize_and_prepare_peer_sync_request(req);
        assert_eq!(prepared.len(), 3);

        // Podcast episode checks
        assert_eq!(prepared[0].canon_url.as_deref(), Some("https://cdn.example.org/shows/ep1.mp3"));
        assert_eq!(
            prepared[0].clean_audio_url.as_deref(),
            Some("https://cdn.example.org/shows/ep1.mp3")
        );
        assert_eq!(prepared[0].resolved_content_type, ContentType::Audio);
        let ep_meta = prepared[0].record.metadata.as_ref().unwrap();
        assert!(
            ep_meta.get("podcastindex_chapter_url").is_none(),
            "SSRF podcastindex_chapter_url must be stripped"
        );
        assert_eq!(
            ep_meta.get("podcastindex_transcript_url").and_then(serde_json::Value::as_str),
            Some("https://cdn.example.org/transcript.vtt")
        );

        // arXiv checks
        assert_eq!(prepared[1].arxiv_id.as_deref(), Some("2301.07041v2"));
        assert_eq!(prepared[1].canon_url.as_deref(), Some("https://arxiv.org/abs/2301.07041v2"));

        // LAN item checks: canon_url kept, public direct audio fallback NOT populated.
        assert_eq!(prepared[2].canon_url.as_deref(), Some("http://192.168.1.10/local.mp3"));
        assert!(prepared[2].clean_audio_url.is_none());

        // Non-HTTP `arxiv:` scheme still extracts arXiv ID when prepared directly.
        let mut bare_arxiv = sample_sync_entry("bare-arxiv");
        bare_arxiv.kind = EntryKind::Paper;
        bare_arxiv.url = Some("arxiv:2301.07041".to_owned());
        let prep_bare = prepare_sync_entry(bare_arxiv);
        assert_eq!(prep_bare.arxiv_id.as_deref(), Some("2301.07041"));
    }

    #[test]
    fn test_prepare_sync_entry_respects_user_cleared_thumbnail_and_rejects_svg_non_feed_thumbs() {
        let html_with_img =
            r#"<article><p>Lead</p><img src="https://cdn.example.com/body-hero.jpg"></article>"#;

        // 1. Unedited non-feed entry with thumbnail_url: None extracts first body image.
        let mut unedited = sample_sync_entry("unedited-thumb");
        unedited.url = Some("https://blog.example.com/post-1".to_owned());
        unedited.content = Some(SyncEntryContent {
            content_type: ContentType::Article,
            content_html: Some(html_with_img.to_owned()),
            audio_url: None,
            video_url: None,
            duration: None,
        });
        let prep_unedited = prepare_sync_entry(unedited.clone());
        assert_eq!(
            prep_unedited.clean_thumb.as_deref(),
            Some("https://cdn.example.com/body-hero.jpg")
        );

        // 2. User-edited entry (`edited_hlc` set) with thumbnail_url: None must NOT resurrect
        //    a thumbnail from content_html.
        let mut edited_cleared = unedited;
        edited_cleared.id = "edited-cleared-thumb".to_owned();
        edited_cleared.metadata =
            Some(serde_json::json!({ "edited_hlc": "001795463000005-0000-peer-a" }));
        let prep_edited = prepare_sync_entry(edited_cleared);
        assert_eq!(prep_edited.clean_thumb, None);

        // 3. Non-feed entries must NOT bypass resolve_and_validate_thumbnail_url for .svg / .ico
        //    / emoji / tracking pixels.
        for bad_thumb in [
            "https://blog.example.com/logo.svg",
            "https://blog.example.com/favicon.ico",
            "https://s.w.org/images/core/emoji/15/72x72/1f600.png",
            "https://blog.example.com/pixel.gif",
        ] {
            let mut rec = sample_sync_entry("bad-non-feed-thumb");
            rec.url = Some("https://blog.example.com/post-2".to_owned());
            rec.thumbnail_url = Some(bad_thumb.to_owned());
            let prep = prepare_sync_entry(rec);
            assert_eq!(
                prep.clean_thumb, None,
                "non-feed sync entry must reject disallowed thumbnail {bad_thumb}"
            );
        }

        // 4. Feed entries still allow valid .svg and .ico favicons via favicon validator.
        let mut feed_rec = sample_sync_entry("feed-svg-icon");
        feed_rec.kind = EntryKind::Collection;
        feed_rec.url = Some("https://blog.example.com/".to_owned());
        feed_rec.thumbnail_url = Some("https://blog.example.com/logo.svg".to_owned());
        feed_rec.feed_source = Some(SyncFeedSource {
            feed_url: "https://blog.example.com/feed.xml".to_owned(),
            source_type: FeedType::Rss,
            ..SyncFeedSource::default()
        });
        let prep_feed = prepare_sync_entry(feed_rec);
        assert_eq!(prep_feed.clean_thumb.as_deref(), Some("https://blog.example.com/logo.svg"));
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_peer_sync_unwraps_subscribeonandroid_and_pcast_and_rejects_bare_or_ssrf() {
        let wrapped_soa = "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/";
        let unwrapped_soa = "https://oxfordacademic.blubrry.net/feed/podcast/";
        let wrapped_pcast = "pcast://shows.example.com/feed.xml";
        let unwrapped_pcast = "https://shows.example.com/feed.xml";

        let peer_hlc = roche_core::hlc::HlcTimestamp::from_datetime(
            UtcDateTime::now() + jiff::SignedDuration::from_secs(10),
            "peer-soa",
        )
        .encode();
        let make_feed_entry = |id: &str, url: &str| SyncEntryRecord {
            id: id.to_owned(),
            kind: EntryKind::Podcast,
            title: "VSI Podcast".to_owned(),
            creators: Vec::new(),
            url: None,
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            identifiers: Vec::new(),
            merged_into_id: None,
            created_at: Some(UtcDateTime::now()),
            updated_at: Some(UtcDateTime::now()),
            hlc: peer_hlc.clone(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: Some(SyncFeedSource {
                feed_url: url.to_owned(),
                source_type: FeedType::Podcast,
                feed_title: Some("VSI Podcast".to_owned()),
                hlc: peer_hlc.clone(),
                ..SyncFeedSource::default()
            }),
        };

        // 1. Valid wrapped subscribeonandroid.com and pcast:// unwrap cleanly with server_modified=true
        let mut skipped = HashSet::new();
        let mut soa_rec = make_feed_entry(&deterministic_feed_id(wrapped_soa), wrapped_soa);
        let soa_urls =
            super::sanitize_sync_entry_urls_parsed(&mut soa_rec, &mut skipped).expect("kept");
        assert!(soa_urls.server_modified);
        assert_eq!(soa_rec.feed_source.as_ref().unwrap().feed_url, unwrapped_soa);

        let mut pcast_rec = make_feed_entry(&deterministic_feed_id(wrapped_pcast), wrapped_pcast);
        let pcast_urls =
            super::sanitize_sync_entry_urls_parsed(&mut pcast_rec, &mut skipped).expect("kept");
        assert!(pcast_urls.server_modified);
        assert_eq!(pcast_rec.feed_source.as_ref().unwrap().feed_url, unwrapped_pcast);

        let wrapped_gpod = "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8?sa=X&ved=1";
        let unwrapped_gpod =
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/";
        let mut gpod_rec = make_feed_entry(&deterministic_feed_id(wrapped_gpod), wrapped_gpod);
        let gpod_urls =
            super::sanitize_sync_entry_urls_parsed(&mut gpod_rec, &mut skipped).expect("kept");
        assert!(gpod_urls.server_modified);
        assert_eq!(gpod_rec.feed_source.as_ref().unwrap().feed_url, unwrapped_gpod);

        // 2. Bare/malformed wrappers and SSRF/credentialed wrapped targets are rejected
        for bad_url in [
            "https://subscribeonandroid.com/",
            "https://www.subscribeonandroid.com",
            "https://subscribeonandroid.com/127.0.0.1/feed.xml",
            "https://podcasts.google.com/feed",
            "https://podcasts.google.com/feed/",
            "https://podcasts.google.com/feed/!!!",
            "https://podcasts.google.com/feed/aGVsbG8=",
            "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA",
            "https://podcasts.google.com/feed/aHR0cHM6Ly91c2VyOnBhc3NAZXhhbXBsZS5jb20vZmVlZC54bWw=",
            "pcast://127.0.0.1/feed.xml",
            "pcast://user:pass@example.com/feed.xml",
        ] {
            let mut bad_skipped = HashSet::new();
            let mut bad_rec = make_feed_entry("bad-feed", bad_url);
            assert!(
                !sanitize_sync_entry_urls(&mut bad_rec, &mut bad_skipped),
                "must reject {bad_url}"
            );
            assert!(bad_skipped.contains("bad-feed"));
        }

        // 3. End-to-end SyncService::peer_sync matches a wrapped subscribeonandroid.com feed onto a
        //    legacy uppercase/non-normalized Server feed via natural key without duplicating, and
        //    mints a strictly newer server HLC > H_peer so dirty/strict-LWW peers converge cleanly!
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let existing = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse(unwrapped_soa).unwrap(),
                Some("VSI Podcast"),
                None,
            )
            .await
            .unwrap();
        // Simulate legacy non-normalized feed_url casing while retaining canonical natural-key identifier
        sqlx::query("UPDATE feed_sources SET feed_url = ? WHERE collection_id = ?")
            .bind("https://OXFORDACADEMIC.BLUBRRY.NET/feed/podcast/")
            .bind(&existing.id)
            .execute(db.pool())
            .await
            .unwrap();
        let svc = crate::service::RocheService::new(
            db.clone(),
            crate::ingest::OfflineFeedFetcher,
            crate::config::Config::default(),
        );
        let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
        let req = PeerSyncRequest {
            peer_id: "peer-soa".to_owned(),
            device_name: Some("Android".to_owned()),
            since_seq: seq_before,
            omit_unchanged_echo: true,
            entries: vec![make_feed_entry(&deterministic_feed_id(wrapped_soa), wrapped_soa)],
            ..PeerSyncRequest::default()
        };
        let resp = svc.sync().peer_sync(req).await.unwrap();
        let feeds = db.feeds().list().await.unwrap();
        assert_eq!(
            feeds.len(),
            1,
            "must match legacy non-normalized server feed via natural key without duplicating"
        );
        assert_eq!(feeds[0].id, existing.id);
        assert_eq!(feeds[0].url.as_str(), unwrapped_soa);
        let echoed_existing = resp
            .entries
            .iter()
            .find(|e| e.id == existing.id)
            .expect("server must echo unwrapped feed back to peer");
        let echoed_existing_fs = echoed_existing.feed_source.as_ref().unwrap();
        assert_eq!(echoed_existing_fs.feed_url, unwrapped_soa);
        assert!(
            roche_core::hlc::compare_hlc(&echoed_existing_fs.hlc, &peer_hlc).is_gt(),
            "rewritten feed_url must advance server HLC strictly above peer HLC"
        );

        // 4. Brand-new wrapped feed synced with `since_seq > 0` ALSO receives a strictly newer
        //    server HLC > H_peer and is echoed back cleanly!
        let seq_before_new: i64 =
            sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
                .fetch_one(db.pool())
                .await
                .unwrap();
        let brand_new_id = deterministic_feed_id(wrapped_pcast);
        let new_resp = svc
            .sync()
            .peer_sync(PeerSyncRequest {
                peer_id: "peer-soa".to_owned(),
                device_name: Some("Android".to_owned()),
                since_seq: seq_before_new,
                omit_unchanged_echo: true,
                entries: vec![make_feed_entry(&brand_new_id, wrapped_pcast)],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();
        let echoed_new = new_resp
            .entries
            .iter()
            .find(|e| e.id == brand_new_id)
            .expect("brand-new rewritten wrapped feed must echo back with unwrapped URL");
        let echoed_new_fs = echoed_new.feed_source.as_ref().unwrap();
        assert_eq!(echoed_new_fs.feed_url, unwrapped_pcast);
        assert!(
            roche_core::hlc::compare_hlc(&echoed_new_fs.hlc, &peer_hlc).is_gt(),
            "brand-new rewritten feed must mint server HLC strictly > peer HLC"
        );
    }
}
