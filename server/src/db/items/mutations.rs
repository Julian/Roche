use std::collections::HashSet;

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    crdt::tombstone_beats_record,
    hlc::{compare_hlc, max_hlc},
    identity::{
        STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID,
        canonicalize_sync_url, canonicalize_url_match_key, collection_entry_natural_key,
        deterministic_item_id, item_natural_key,
    },
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};
#[cfg(test)]
use url::Url;

use super::{
    IS_IN_ANY_WANT_QUEUE_SQL_I, IS_LIVE_ITEM_SQL, Item, ItemContentProjection, ItemRepo,
    ManualItemInput,
    found_in::{
        merge_entry_found_in_in_tx, prepare_found_in_source,
        resolve_live_manual_save_dedup_id_in_tx, restore_dismissed_non_feed_state_in_tx,
    },
    item_select_query_builder,
};
#[cfg(test)]
use super::{NewItem, TagNames};
use crate::db::DbResult as Result;

#[derive(sqlx::FromRow)]
#[allow(clippy::struct_excessive_bools)]
struct ExistingItemStateRow {
    kind: EntryKind,
    content_type: ContentType,
    has_audio_media: bool,
    has_video_media: bool,
    inbox_state: InboxState,
    is_favorite: bool,
    in_want_to_read: bool,
    progress: f64,
    read_at: Option<UtcDateTime>,
}
#[cfg(test)]
use crate::db::Tag;
#[cfg(test)]
use crate::domain::FeedType;
use crate::{
    db::{
        ActivityEntityType, BoardRepo, CatalogRepo, ConsumptionLogView, ConsumptionStatus,
        ContentType, EntryKind, InboxState, ItemStatus, MediaRepo, ReadAtPatch, SyncRepo, TagRepo,
        WriteTx,
        entries_core::{
            self, DEDUP_CONTAINER_KINDS_SQL, ENTRY_DEFAULT_CONTENT_TYPE_SQL, EntryInsertParams,
            EntryMetadataBackfill, EntryStateUpsert,
        },
        media::{EnclosureKind, EnclosureSpec},
    },
    domain::{ProgressSource, READER_AUTO_READ_THRESHOLD},
    util::{clock::now_utc, media_urls::extract_arxiv_id},
};

#[derive(Clone, Copy)]
enum DeleteDetachScope {
    WantAndStarred,
    UpNextAndTags { detach_tags: bool },
}

/// Returns whether reaching `progress` from `progress_source` should automatically mark
/// the entry **Finished** (logging `'consumed'` and clearing it from New / Want queues).
///
/// Rules:
/// - Must reach `progress >= READER_AUTO_READ_THRESHOLD` (`0.98`).
/// - Plain **Videos** (`EntryKind::Video`) NEVER auto-finish (explicit Finish only).
/// - **Podcast episodes** auto-finish on audio playback (`Audio`), video enclosure playback
///   (`Video`), or untagged (`None`) when playable media exists, never from scrolling show notes
///   (`Reader`).
/// - **Articles / Papers** auto-finish on reader scroll (`Reader` / `None`) or audio playback (`Audio` when playable).
/// - **Dismiss** never calls this — dismissing an item never logs `'consumed'`.
pub(super) fn should_auto_finish_from_progress(
    entry_kind: EntryKind,
    content_type: ContentType,
    has_audio_media: bool,
    has_video_media: bool,
    progress: f64,
    progress_source: Option<ProgressSource>,
) -> bool {
    if !progress.is_finite() || progress < READER_AUTO_READ_THRESHOLD {
        return false;
    }
    if entry_kind == EntryKind::Video {
        return false;
    }
    let is_audio_only = content_type == ContentType::Audio;
    let has_audio = is_audio_only || has_audio_media;
    let has_video = content_type == ContentType::Video || has_video_media;
    match entry_kind {
        EntryKind::PodcastEpisode => match progress_source {
            Some(ProgressSource::Reader) => false,
            Some(ProgressSource::Audio) => has_audio,
            Some(ProgressSource::Video) => has_video,
            None => has_audio || has_video,
        },
        EntryKind::Article | EntryKind::Paper => {
            if content_type == ContentType::Video {
                return false;
            }
            match progress_source {
                Some(ProgressSource::Audio) => has_audio,
                Some(ProgressSource::Video) => false,
                Some(ProgressSource::Reader) => !is_audio_only,
                None => !is_audio_only || has_audio,
            }
        }
        EntryKind::Book if content_type == ContentType::Epub => {
            matches!(progress_source, Some(ProgressSource::Reader) | None)
        }
        _ => false,
    }
}

async fn find_existing_consumed_log_for_entries_in_tx(
    conn: &mut SqliteConnection,
    entry_ids: &[String],
) -> std::result::Result<Option<(String, String)>, sqlx::Error> {
    if entry_ids.is_empty() {
        return Ok(None);
    }
    let mut qb = QueryBuilder::<Sqlite>::new(
        "SELECT id, entry_id FROM consumption_log WHERE status = 'consumed' AND entry_id IN (",
    );
    crate::db::query_util::push_bound_id_list(&mut qb, entry_ids);
    qb.push(") ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ts) DESC, id DESC LIMIT 1");
    qb.build_query_as().fetch_optional(&mut *conn).await
}

async fn remove_entries_from_audio_and_want_queues_in_tx(
    tx: &mut WriteTx<'_>,
    entry_ids: &[String],
    now: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    for eid in entry_ids {
        let _ = crate::db::remove_entry_from_audio_queue_in_tx(tx, eid, now).await?;
        crate::db::catalog::remove_from_want_queues_in_tx(tx, eid, now).await?;
    }
    Ok(())
}

async fn restore_dismissed_linked_siblings_in_tx(
    tx: &mut WriteTx<'_>,
    sibling_ids: &[String],
    reset_progress_ids: &HashSet<String>,
    now: UtcDateTime,
) -> Result<()> {
    for sib_id in sibling_ids {
        let row: Option<(InboxState, f64, Option<UtcDateTime>)> = sqlx::query_as(
            "SELECT inbox_state, progress, read_at FROM entry_state WHERE entry_id = ?",
        )
        .bind(sib_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((cur_inbox, cur_progress, cur_read_at)) = row else {
            continue;
        };
        let reset_prog = reset_progress_ids.contains(sib_id);
        if cur_inbox == InboxState::Dismissed {
            let next_progress = if reset_prog { 0.0 } else { cur_progress };
            entries_core::upsert_entry_state_in_tx(
                tx,
                &EntryStateUpsert {
                    entry_id: sib_id,
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: next_progress,
                    interaction_updated_at: Some(now),
                    updated_at: now,
                },
            )
            .await?;
            BoardRepo::clear_board_dismissals_for_entry_in_tx(tx, sib_id, now).await?;
        } else if reset_prog && (cur_progress > 0.0 || cur_read_at.is_some()) {
            entries_core::upsert_entry_state_in_tx(
                tx,
                &EntryStateUpsert {
                    entry_id: sib_id,
                    inbox_state: cur_inbox,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(now),
                    updated_at: now,
                },
            )
            .await?;
        }
    }
    Ok(())
}

async fn ensure_auto_finished_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    ts: UtcDateTime,
) -> Result<()> {
    let sibling_ids =
        crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(tx.conn(), entry_id).await?;
    let rebroadcast_satisfying_ids =
        crate::db::RebroadcastRepo::list_satisfying_rebroadcast_ids_in_tx(tx.conn(), entry_id)
            .await?;
    let rebroadcast_satisfied_ids =
        crate::db::RebroadcastRepo::list_satisfied_rebroadcast_ids_in_tx(tx.conn(), entry_id)
            .await?;
    let mut idempotent_check_ids = sibling_ids.clone();
    idempotent_check_ids.extend(rebroadcast_satisfying_ids);
    let sibling_already_consumed =
        find_existing_consumed_log_for_entries_in_tx(tx.conn(), &idempotent_check_ids)
            .await?
            .is_some();
    if !sibling_already_consumed {
        let _ = CatalogRepo::ensure_auto_consumed_with_parents_in_tx(tx, entry_id, None, ts, ts)
            .await?;
    }
    let _ = crate::db::remove_entry_from_audio_queue_in_tx(tx, entry_id, ts).await?;
    crate::db::catalog::remove_from_want_queues_in_tx(tx, entry_id, ts).await?;
    let mut prune_ids = sibling_ids;
    prune_ids.extend(rebroadcast_satisfied_ids);
    remove_entries_from_audio_and_want_queues_in_tx(tx, &prune_ids, ts).await?;
    Ok(())
}

pub async fn set_collection_flag_membership_in_tx(
    tx: &mut WriteTx<'_>,
    collection_id: &str,
    entry_id: &str,
    present: bool,
    now: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    let nat_key = collection_entry_natural_key(collection_id, entry_id);
    if present {
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &nat_key).await?;
        let ce_hlc = tx.next_hlc().await?;
        let res = sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(collection_id)
        .bind(entry_id)
        .bind(now)
        .bind(&ce_hlc)
        .execute(tx.conn())
        .await?;
        if res.rows_affected() > 0 {
            crate::db::FeedRepo::bump_private_feed_member_on_promotion_in_tx(tx.conn(), entry_id)
                .await?;
        }
    } else {
        let res =
            sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
                .bind(collection_id)
                .bind(entry_id)
                .execute(tx.conn())
                .await?;
        if res.rows_affected() > 0 {
            SyncRepo::record_tombstone(tx, ActivityEntityType::CollectionEntry, &nat_key, now)
                .await?;
        }
    }
    Ok(())
}

fn clean_non_empty(value: Option<&str>) -> Option<&str> {
    value.map(str::trim).filter(|s| !s.is_empty())
}

pub async fn set_favorite_membership_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    is_favorite: bool,
    now: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    set_collection_flag_membership_in_tx(tx, STARRED_COLLECTION_ID, entry_id, is_favorite, now)
        .await
}

/// Outcome returned by [`ItemRepo::save_manual_input_with_outcome`].
#[derive(Debug, Clone)]
pub struct SaveManualItemOutcome {
    pub item: Item,
    #[cfg(test)]
    pub tags: Vec<Tag>,
    pub was_newly_inserted: bool,
}

/// Outcome returned by [`ItemRepo::undo_inline_queue`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UndoInlineQueueOutcome {
    pub resolved_id: String,
    pub deleted_entry: bool,
}

#[allow(clippy::struct_excessive_bools)]
struct DocumentEnrichmentOptions<'a> {
    thumbnail_url: Option<&'a str>,
    content_html: Option<&'a str>,
    overwrite_html: bool,
    respect_user_edits: bool,
    promote_article_to_kind: Option<EntryKind>,
    force_content_type: Option<ContentType>,
    clear_fetch_error_without_html: bool,
}

#[derive(sqlx::FromRow)]
struct UndoInlineQueueTargetRow {
    kind: EntryKind,
    content_type: Option<ContentType>,
    url: Option<String>,
    metadata_json: String,
    feed_url: Option<String>,
    omits_url_identity: bool,
}

impl ItemRepo<'_> {
    #[cfg(test)]
    pub async fn save_manual_input_with_tags(
        &self,
        input: &ManualItemInput<'_>,
    ) -> Result<(Item, Vec<Tag>)> {
        let outcome = self.save_manual_input_with_outcome(input).await?;
        Ok((outcome.item, outcome.tags))
    }

    pub async fn save_manual_input_with_outcome(
        &self,
        input: &ManualItemInput<'_>,
    ) -> Result<SaveManualItemOutcome> {
        let url_str = input.url.as_str();
        let trimmed_title = input.title.trim();
        let det_item_id = deterministic_item_id(None, url_str);
        let canon_url = canonicalize_sync_url(url_str);
        let url_match_key = canonicalize_url_match_key(url_str);
        let arxiv_id = extract_arxiv_id(url_str);
        let now = now_utc();
        let clean_duration = input.duration.filter(|&d| d > 0);
        let entry_kind = EntryKind::for_feed_item(None, input.content_type);
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        SyncRepo::clear_tombstone(
            tx.conn(),
            ActivityEntityType::Item,
            &item_natural_key(None, url_str),
        )
        .await?;

        // Upfront deduplication restricted to live readable entries (matching
        // `lookup_by_canonical_url` and Android `findExistingItemForSavedUrl`): avoids hijacking
        // non-live catalog works (`Book`/`Movie`/`Game`) or ambiguous shared-URL podcast episodes
        // while matching versioned arXiv IDs and direct deterministic IDs consistently.
        let existing_dedup = resolve_live_manual_save_dedup_id_in_tx(
            tx.conn(),
            &det_item_id,
            &canon_url,
            url_str,
            url_match_key.as_deref(),
            arxiv_id.as_deref(),
        )
        .await?;

        let (final_item_id, was_newly_inserted) = Self::upsert_or_insert_manual_item_in_tx(
            &mut tx,
            existing_dedup,
            det_item_id,
            entry_kind,
            trimmed_title,
            input,
            now,
        )
        .await?;

        set_collection_flag_membership_in_tx(
            &mut tx,
            WANT_TO_READ_COLLECTION_ID,
            &final_item_id,
            true,
            now,
        )
        .await?;

        entries_core::upsert_url_and_arxiv_identifiers_in_tx(
            tx.conn(),
            &final_item_id,
            &canon_url,
            arxiv_id.as_deref(),
        )
        .await?;

        MediaRepo::upsert_enclosure_media_in_tx(
            tx.conn(),
            &EnclosureSpec {
                entry_id: &final_item_id,
                kind: EnclosureKind::Audio,
                remote_url: input.audio_url,
                file_size: None,
                duration: clean_duration,
                created_at: now,
            },
            false,
        )
        .await?;

        let mut seen_names = HashSet::new();
        #[cfg(test)]
        let mut attached_tags = Vec::new();
        for tag_name in input.tags {
            let trimmed = tag_name.trim();
            if trimmed.is_empty() || !seen_names.insert(trimmed.to_owned()) {
                continue;
            }
            let tag =
                TagRepo::get_or_create_and_attach_in_tx(&mut tx, &final_item_id, trimmed, now)
                    .await?;
            #[cfg(test)]
            attached_tags.push(tag);
            #[cfg(not(test))]
            let _ = tag;
        }

        let mut qb = item_select_query_builder(ItemContentProjection::Full);
        qb.push(" WHERE i.id = ").push_bind(&final_item_id);
        let item: Item = qb.build_query_as().fetch_one(tx.conn()).await?;

        tx.commit().await?;
        Ok(SaveManualItemOutcome {
            item,
            #[cfg(test)]
            tags: attached_tags,
            was_newly_inserted,
        })
    }

    async fn upsert_or_insert_manual_item_in_tx(
        tx: &mut WriteTx<'_>,
        existing_dedup: Option<String>,
        det_item_id: String,
        entry_kind: EntryKind,
        trimmed_title: &str,
        input: &ManualItemInput<'_>,
        now: UtcDateTime,
    ) -> std::result::Result<(String, bool), sqlx::Error> {
        if let Some(existing_id) = existing_dedup {
            Self::update_existing_manual_item_in_tx(
                tx,
                &existing_id,
                &det_item_id,
                trimmed_title,
                input,
                now,
            )
            .await?;
            if let Some(found_in) = input.found_in {
                let _ = merge_entry_found_in_in_tx(
                    tx,
                    &existing_id,
                    found_in,
                    Some(input.url.as_str()),
                    now,
                )
                .await?;
            }
            return Ok((existing_id, false));
        }
        let det_occupied: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                .bind(&det_item_id)
                .fetch_optional(tx.conn())
                .await?;
        let insert_id =
            if det_occupied.is_some() { uuid::Uuid::new_v4().to_string() } else { det_item_id };
        Self::insert_new_manual_item_in_tx(tx, &insert_id, entry_kind, input, now).await?;
        Ok((insert_id, true))
    }

    async fn insert_new_manual_item_in_tx(
        tx: &mut WriteTx<'_>,
        det_item_id: &str,
        entry_kind: EntryKind,
        input: &ManualItemInput<'_>,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let metadata_json = input
            .found_in
            .and_then(|raw| prepare_found_in_source(raw, now))
            .filter(|src| {
                !roche_core::found_in::is_self_reference(
                    src,
                    Some(det_item_id),
                    Some(input.url.as_str()),
                )
            })
            .map_or_else(
                || "{}".to_owned(),
                |src| roche_core::found_in::merge_found_in_into_metadata_json("{}", &[src]),
            );
        entries_core::insert_entry_row_in_tx(
            tx,
            &EntryInsertParams {
                url: Some(input.url.as_str()),
                summary: input.summary,
                thumbnail_url: input.thumbnail_url,
                metadata_json: &metadata_json,
                ..EntryInsertParams::minimal(det_item_id, entry_kind, input.title, now, now)
            },
        )
        .await?;
        entries_core::insert_entry_content_in_tx(
            tx.conn(),
            det_item_id,
            input.content_html,
            input.content_type,
        )
        .await?;
        entries_core::ensure_entry_state_in_tx(tx, det_item_id, InboxState::None, now).await
    }

    async fn update_existing_manual_item_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        det_item_id: &str,
        trimmed_title: &str,
        input: &ManualItemInput<'_>,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let has_feed_source: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             WHERE ce.entry_id = ? LIMIT 1",
        )
        .bind(existing_id)
        .fetch_optional(tx.conn())
        .await?;

        let url_str = input.url.as_str();
        let existing_title_row: Option<(String, Option<String>)> =
            sqlx::query_as("SELECT title, url FROM entries WHERE id = ?")
                .bind(existing_id)
                .fetch_optional(tx.conn())
                .await?;
        let existing_is_placeholder = existing_title_row.as_ref().is_some_and(|(t, u)| {
            roche_core::document_meta::is_placeholder_entry_title(t, u.as_deref().or(Some(url_str)))
        });
        let has_explicit_non_placeholder_title = !trimmed_title.is_empty()
            && !roche_core::document_meta::is_placeholder_entry_title(trimmed_title, Some(url_str));
        let replace_title = has_explicit_non_placeholder_title
            && (existing_id == det_item_id || existing_is_placeholder);
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET title = CASE WHEN ? THEN ? ELSE title END,
                 summary = COALESCE(summary, ?),
                 thumbnail_url = COALESCE(thumbnail_url, ?),
                 updated_at = ?,
                 hlc = CASE
                     WHEN (? AND title IS NOT ?)
                       OR (summary IS NULL AND ? IS NOT NULL)
                       OR (thumbnail_url IS NULL AND ? IS NOT NULL)
                     THEN ?
                     ELSE hlc
                 END
             WHERE id = ?",
        )
        .bind(replace_title)
        .bind(input.title)
        .bind(input.summary)
        .bind(input.thumbnail_url)
        .bind(now)
        .bind(replace_title)
        .bind(input.title)
        .bind(input.summary)
        .bind(input.thumbnail_url)
        .bind(&entry_hlc)
        .bind(existing_id)
        .execute(tx.conn())
        .await?;

        if input.content_html.is_some_and(|h| !h.trim().is_empty()) {
            crate::db::content_codec::upsert_encoded_entry_content_html_only_in_tx(
                tx.conn(),
                existing_id,
                input.content_html,
                input.content_type,
            )
            .await?;
            if entries_core::clear_entry_fetch_error_in_tx(tx.conn(), existing_id).await? {
                entries_core::touch_entry_with_hlc_in_tx(tx, existing_id, now).await?;
            }
        } else {
            crate::db::content_codec::upsert_encoded_entry_content_if_empty_in_tx(
                tx.conn(),
                existing_id,
                None,
                input.content_type,
                false,
            )
            .await?;
        }

        if has_feed_source.is_some() {
            // Feed entries preserve existing `inbox_state` and `read_at`; only insert a default
            // state row when none exists yet.
            entries_core::ensure_entry_state_in_tx(tx, existing_id, InboxState::Unread, now)
                .await?;
        } else {
            // Non-feed entries preserve `read_at` and `consumption_log` when finished, and only
            // clear `inbox_state = 'none', read_at = NULL` for dismissed/non-finished entries.
            entries_core::ensure_entry_state_in_tx(tx, existing_id, InboxState::None, now).await?;
            restore_dismissed_non_feed_state_in_tx(tx, existing_id, now).await?;
        }
        Ok(())
    }

    async fn is_safe_to_delete_on_inline_queue_undo_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        entry_kind: EntryKind,
        content_type: Option<ContentType>,
        metadata_json: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let deletable_kind = entry_kind.is_reader_openable()
            || (entry_kind == EntryKind::Book && content_type == Some(ContentType::Epub));
        if !deletable_kind || roche_core::crdt::is_entry_user_edited(metadata_json) {
            return Ok(false);
        }
        // Called AFTER detaching from the canonical Queue (`want:read`), so any remaining
        // `collection_entries` row (Starred, Up Next, feeds, user lists, or tags) marks the
        // entry as touched and prevents deletion.
        let touched: Option<i64> = sqlx::query_scalar(
            "SELECT 1
             WHERE EXISTS (SELECT 1 FROM consumption_log WHERE entry_id = ?)
                OR EXISTS (SELECT 1 FROM collection_entries WHERE entry_id = ?)
                OR EXISTS (SELECT 1 FROM comparison_entries WHERE entry_id = ?)
                OR EXISTS (
                    SELECT 1 FROM collection_generators
                    WHERE current_entry_id = ? AND current_entry_id IS NOT NULL
                )
                OR EXISTS (
                    SELECT 1 FROM entry_state
                    WHERE entry_id = ?
                      AND (inbox_state != 'none' OR read_at IS NOT NULL OR progress > 0.0)
                )
                OR EXISTS (
                    SELECT 1 FROM entry_links
                    WHERE status = 'linked' AND (entry_a_id = ? OR entry_b_id = ?)
                )
                OR EXISTS (
                    SELECT 1 FROM rebroadcast_links
                    WHERE status = 'linked'
                      AND (original_entry_id = ? OR rebroadcast_entry_id = ?)
                )
                OR EXISTS (SELECT 1 FROM entries WHERE merged_into_id = ?)",
        )
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(touched.is_none())
    }

    async fn load_undo_inline_queue_target_in_tx(
        conn: &mut SqliteConnection,
        canon_id: &str,
    ) -> std::result::Result<Option<UndoInlineQueueTargetRow>, sqlx::Error> {
        let mut meta_qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.kind,
                    ec.content_type,
                    i.url,
                    COALESCE(i.metadata_json, '{}') AS metadata_json,
                    (SELECT fs.feed_url
                     FROM collection_entries ce
                     JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                     WHERE ce.entry_id = i.id
                     ORDER BY ce.added_at ASC, ce.collection_id ASC
                     LIMIT 1) AS feed_url,
                    (EXISTS (
                        SELECT 1 FROM entry_identifiers ei
                        WHERE ei.entry_id = i.id AND ei.scheme = 'feed_guid'
                    ) AND NOT EXISTS (
                        SELECT 1 FROM entry_identifiers ei
                        WHERE ei.entry_id = i.id AND ei.scheme = 'url'
                    )) AS omits_url_identity
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.id = ",
        );
        meta_qb
            .push_bind(canon_id)
            .push(" AND i.merged_into_id IS NULL AND i.kind NOT IN ")
            .push(DEDUP_CONTAINER_KINDS_SQL)
            .push(" AND ")
            .push(IS_LIVE_ITEM_SQL);
        meta_qb.build_query_as().fetch_optional(conn).await
    }

    async fn delete_untouched_inline_queue_entry_in_tx(
        tx: &mut WriteTx<'_>,
        canon_id: &str,
        target: &UndoInlineQueueTargetRow,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        if !Self::is_safe_to_delete_on_inline_queue_undo_in_tx(
            tx.conn(),
            canon_id,
            target.kind,
            target.content_type,
            &target.metadata_json,
        )
        .await?
        {
            return Ok(false);
        }
        let deleted =
            Self::delete_inbox_item_preserving_history_at_hlc_in_tx(tx, canon_id, true, now, None)
                .await?;
        if !deleted {
            return Ok(false);
        }
        let still_exists: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                .bind(canon_id)
                .fetch_optional(tx.conn())
                .await?;
        if still_exists.is_some() {
            return Ok(false);
        }
        if target.omits_url_identity {
            SyncRepo::record_tombstone(tx, ActivityEntityType::Entry, canon_id, now).await?;
        } else if let Some(ref item_url) = target.url
            && !item_url.is_empty()
        {
            SyncRepo::record_tombstone(
                tx,
                ActivityEntityType::Item,
                &item_natural_key(target.feed_url.as_deref(), item_url),
                now,
            )
            .await?;
        }
        Ok(true)
    }

    /// Undoes an inline-link queue action (mirroring Android `undoInlineLinkQueueInDb`):
    /// - Follows `merged_into_id` on `id` (returning `Ok(None)` when not found or non-live).
    /// - Always removes the entry from the canonical Queue (`want:read`), recording
    ///   `CollectionEntry` tombstones just like `remove_collection_entry`.
    /// - When `was_newly_inserted` is `true` and the entry is completely untouched (not starred,
    ///   no `consumption_log`, no feed/list/tag/queue memberships, no comparisons/generators, no
    ///   active links, no `edited_hlc`, no reader progress/dismissal), cleanly deletes the entry
    ///   and records its sync tombstone.
    pub async fn undo_inline_queue(
        &self,
        id: &str,
        was_newly_inserted: bool,
    ) -> Result<Option<UndoInlineQueueOutcome>> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(tx.conn(), id.trim()).await?
        else {
            return Ok(None);
        };
        let Some(target) = Self::load_undo_inline_queue_target_in_tx(tx.conn(), &canon_id).await?
        else {
            return Ok(None);
        };

        let want_col_ids: Vec<String> = sqlx::query_scalar(
            "SELECT ce.collection_id
             FROM collection_entries ce
             LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE ce.entry_id = ?
               AND (ce.collection_id = ? OR cs.collection_role = 'want')",
        )
        .bind(&canon_id)
        .bind(WANT_TO_READ_COLLECTION_ID)
        .fetch_all(tx.conn())
        .await?;

        for col_id in want_col_ids {
            let _ = CatalogRepo::remove_collection_member_by_id_in_tx(
                &mut tx, &col_id, &canon_id, now, true,
            )
            .await?;
        }

        let deleted_entry = was_newly_inserted
            && Self::delete_untouched_inline_queue_entry_in_tx(&mut tx, &canon_id, &target, now)
                .await?;

        tx.commit().await?;
        Ok(Some(UndoInlineQueueOutcome { resolved_id: canon_id, deleted_entry }))
    }

    #[cfg(test)]
    pub async fn update(
        &self,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        read_at: ReadAtPatch,
    ) -> Result<bool> {
        self.update_with_source(id, status, is_favorite, read_progress, read_at, None).await
    }

    pub async fn update_with_source(
        &self,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        read_at: ReadAtPatch,
        progress_source: Option<ProgressSource>,
    ) -> Result<bool> {
        self.update_with_source_and_epub_position(
            id,
            status,
            is_favorite,
            read_progress,
            read_at,
            progress_source,
            None,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn update_with_source_and_epub_position(
        &self,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        read_at: ReadAtPatch,
        progress_source: Option<ProgressSource>,
        epub_position: Option<&roche_core::crdt::EpubReadingPosition>,
    ) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let found = Self::update_in_tx(
            &mut tx,
            id,
            status,
            is_favorite,
            read_progress,
            read_at,
            progress_source,
            now,
            true,
        )
        .await?;
        if found {
            if let Some(pos) = epub_position {
                let cur_meta: Option<String> =
                    sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                        .bind(id)
                        .fetch_optional(tx.conn())
                        .await?;
                if let Some(cur_json) = cur_meta {
                    if let Some(cur_hlc) = serde_json::from_str::<serde_json::Value>(&cur_json)
                        .ok()
                        .and_then(|v| roche_core::crdt::extract_epub_position_from_value(Some(&v)))
                        .and_then(|cur| cur.updated_hlc)
                    {
                        tx.witness_hlc(&cur_hlc, now.timestamp_millis()).await?;
                    }
                    let pos_hlc = tx.next_hlc().await?;
                    if let Some(next_json) =
                        roche_core::crdt::write_epub_position_into_metadata_json(
                            &cur_json, pos, &pos_hlc,
                        )
                    {
                        sqlx::query(
                            "UPDATE entries SET metadata_json = ?, updated_at = ?, hlc = ? WHERE id = ?",
                        )
                        .bind(&next_json)
                        .bind(now)
                        .bind(&pos_hlc)
                        .bind(id)
                        .execute(tx.conn())
                        .await?;
                    }
                }
            }
            if status == Some(ItemStatus::Unread) {
                let mut restore_ids =
                    crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(tx.conn(), id).await?;
                restore_ids.extend(
                    crate::db::RebroadcastRepo::list_satisfying_rebroadcast_ids_in_tx(
                        tx.conn(),
                        id,
                    )
                    .await?,
                );
                if !restore_ids.is_empty() {
                    let empty = HashSet::new();
                    restore_dismissed_linked_siblings_in_tx(&mut tx, &restore_ids, &empty, now)
                        .await?;
                }
            } else if status == Some(ItemStatus::Archived) {
                let satisfied_rebroadcast_ids =
                    crate::db::RebroadcastRepo::list_satisfied_rebroadcast_ids_in_tx(tx.conn(), id)
                        .await?;
                remove_entries_from_audio_and_want_queues_in_tx(
                    &mut tx,
                    &satisfied_rebroadcast_ids,
                    now,
                )
                .await?;
            }
            tx.commit().await?;
        }
        Ok(found)
    }

    /// Atomically marks a live reader item finished (`Archived`, `read_progress = 1.0`, `read_at = now`)
    /// and logs a `'consumed'` diary entry inside a single SQLite write transaction.
    ///
    /// If a linked simulcast sibling already has a `'consumed'` log, keeps completion idempotent
    /// (avoiding duplicate Diary rows) while still removing `id` and all live linked siblings from
    /// Audio `Up Next` and Want queues.
    ///
    /// Returns `Ok(None)` if `id` is not a live reader item, or `Ok(Some(logged))`.
    pub async fn finish_reader_item(
        &self,
        id: &str,
        notes: Option<&str>,
    ) -> Result<Option<ConsumptionLogView>> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let found = Self::update_in_tx(
            &mut tx,
            id,
            Some(ItemStatus::Archived),
            None,
            Some(1.0),
            ReadAtPatch::MarkRead(now),
            None,
            now,
            false,
        )
        .await?;
        if !found {
            return Ok(None);
        }

        let sibling_ids =
            crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(tx.conn(), id).await?;
        let rebroadcast_satisfying_ids =
            crate::db::RebroadcastRepo::list_satisfying_rebroadcast_ids_in_tx(tx.conn(), id)
                .await?;
        let rebroadcast_satisfied_ids =
            crate::db::RebroadcastRepo::list_satisfied_rebroadcast_ids_in_tx(tx.conn(), id).await?;
        let mut idempotent_check_ids = sibling_ids.clone();
        idempotent_check_ids.extend(rebroadcast_satisfying_ids);
        let (log_id, canon_id) = if let Some((existing_log_id, existing_canon_id)) =
            find_existing_consumed_log_for_entries_in_tx(tx.conn(), &idempotent_check_ids).await?
        {
            if let Some(clean_notes) = clean_non_empty(notes) {
                let next_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "UPDATE consumption_log
                     SET notes = ?, hlc = ?
                     WHERE id = ? AND (notes IS NULL OR TRIM(notes) = '')",
                )
                .bind(clean_notes)
                .bind(&next_hlc)
                .bind(&existing_log_id)
                .execute(tx.conn())
                .await?;
            }
            let _ = crate::db::remove_entry_from_audio_queue_in_tx(&mut tx, id, now).await?;
            crate::db::catalog::remove_from_want_queues_in_tx(&mut tx, id, now).await?;
            (existing_log_id, existing_canon_id)
        } else {
            CatalogRepo::log_consumption_in_tx(
                &mut tx,
                id,
                ConsumptionStatus::Consumed,
                notes,
                now,
                now,
            )
            .await?
        };
        let mut prune_ids = sibling_ids;
        prune_ids.extend(rebroadcast_satisfied_ids);
        remove_entries_from_audio_and_want_queues_in_tx(&mut tx, &prune_ids, now).await?;
        tx.commit().await?;

        let logged = CatalogRepo::new(self.pool, self.write_lock)
            .load_consumption_log_view(&log_id, &canon_id)
            .await?;
        Ok(Some(logged))
    }

    async fn reset_reader_item_to_unread_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        requeue_non_feed: bool,
        now: UtcDateTime,
    ) -> Result<bool> {
        let has_feed = sqlx::query_scalar::<_, i64>(
            "SELECT 1 FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             WHERE ce.entry_id = ? LIMIT 1",
        )
        .bind(id)
        .fetch_optional(tx.conn())
        .await?
        .is_some();

        let status_patch =
            if has_feed || requeue_non_feed { Some(ItemStatus::Unread) } else { None };
        let found = Self::update_in_tx(
            tx,
            id,
            status_patch,
            None,
            Some(0.0),
            ReadAtPatch::MarkUnread,
            None,
            now,
            false,
        )
        .await?;
        if !found {
            return Ok(false);
        }

        if !has_feed && requeue_non_feed {
            set_collection_flag_membership_in_tx(tx, WANT_TO_READ_COLLECTION_ID, id, true, now)
                .await?;
        }
        Ok(true)
    }

    async fn clear_consumed_and_restore_siblings_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        now: UtcDateTime,
    ) -> Result<bool> {
        let deleted_own = CatalogRepo::delete_consumed_logs_for_entry_in_tx(tx, id, now).await?;
        let sibling_ids =
            crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(tx.conn(), id).await?;
        let rebroadcast_satisfying_ids =
            crate::db::RebroadcastRepo::list_satisfying_rebroadcast_ids_in_tx(tx.conn(), id)
                .await?;
        let mut cleared_siblings = HashSet::new();
        for sib_id in &sibling_ids {
            if CatalogRepo::delete_consumed_logs_for_entry_in_tx(tx, sib_id, now).await? > 0 {
                cleared_siblings.insert(sib_id.clone());
            }
        }
        if deleted_own == 0
            && cleared_siblings.is_empty()
            && !rebroadcast_satisfying_ids.is_empty()
            && crate::db::RebroadcastRepo::any_entry_has_consumed_log_in_tx(
                tx.conn(),
                &rebroadcast_satisfying_ids,
            )
            .await?
        {
            return Err(crate::db::DbError::InvalidInput(
                "Finished status is inherited from another linked rebroadcast edition; open that edition or unlink this rebroadcast to change it."
                    .to_owned(),
            ));
        }
        // Always restore dismissed feed siblings (and satisfying rebroadcast editions whose
        // dismissal would otherwise keep `id` hidden) and reset progress/read_at on siblings
        // whose consumed logs were cleared.
        let mut restore_ids = sibling_ids;
        restore_ids.extend(rebroadcast_satisfying_ids);
        restore_dismissed_linked_siblings_in_tx(tx, &restore_ids, &cleared_siblings, now).await?;
        Ok(deleted_own > 0 || !cleared_siblings.is_empty())
    }

    /// Atomically undoes reader completion in a single SQLite write transaction:
    /// deletes `consumed` diary logs on `id` AND any live linked siblings (recording sync
    /// tombstones) and resets `progress = 0.0` / `read_at = NULL`.
    ///
    /// When `requeue_non_feed` is `true`, non-feed items are re-attached to the Queue and
    /// any dismissed linked siblings are restored to `'unread'`.
    /// When `requeue_non_feed` is `false` (for example, unfinishing a promoted Board story),
    /// non-feed items keep `inbox_state = 'none'` and preserve their existing Queue
    /// membership without being forcibly added to the Queue.
    pub async fn unfinish_reader_item_with_options(
        &self,
        id: &str,
        requeue_non_feed: bool,
    ) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        if !Self::reset_reader_item_to_unread_in_tx(&mut tx, id, requeue_non_feed, now).await? {
            return Ok(false);
        }

        let _ = Self::clear_consumed_and_restore_siblings_in_tx(&mut tx, id, now).await?;
        tx.commit().await?;
        Ok(true)
    }

    /// Reverses a recent, un-noted auto-finish (e.g., from a short RSS teaser) without deleting
    /// historical or annotated Diary logs and without un-dismissing Dismissed items.
    /// Returns `Ok(true)` if a recent auto-finish was undone.
    pub async fn undo_recent_auto_finish_for_reader_item(
        &self,
        id: &str,
        requeue_non_feed: bool,
        max_age: SignedDuration,
    ) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let (deleted_recent, has_remaining_consumed) =
            CatalogRepo::delete_recent_auto_consumed_log_for_entry_in_tx(&mut tx, id, now, max_age)
                .await?;
        if !deleted_recent {
            return Ok(false);
        }

        if !has_remaining_consumed
            && !Self::reset_reader_item_to_unread_in_tx(&mut tx, id, requeue_non_feed, now).await?
        {
            return Ok(false);
        }

        tx.commit().await?;
        Ok(true)
    }

    /// Strictly dismisses a live reader item without ever logging `'consumed'`.
    ///
    /// If the item (or a linked sibling) was previously Finished, deletes its `'consumed'` diary
    /// logs (recording sync tombstones) and resets `progress = 0.0` so it moves cleanly into
    /// **Dismissed**. Sets `inbox_state = 'dismissed'` on `id` ONLY (non-destructive to untouched
    /// linked siblings, which inherit dismissed state via `IS_GROUP_DISMISSED_SQL` and recover
    /// cleanly on Split).
    pub async fn dismiss(&self, id: &str) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let mut deleted_logs =
            CatalogRepo::delete_consumed_logs_for_entry_in_tx(&mut tx, id, now).await?;
        let sibling_ids =
            crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(tx.conn(), id).await?;
        let mut cleared_siblings = Vec::new();
        for sib_id in &sibling_ids {
            let removed =
                CatalogRepo::delete_consumed_logs_for_entry_in_tx(&mut tx, sib_id, now).await?;
            if removed > 0 {
                deleted_logs = deleted_logs.saturating_add(removed);
                cleared_siblings.push(sib_id.clone());
            }
        }
        if deleted_logs == 0 {
            let rebroadcast_satisfying_ids =
                crate::db::RebroadcastRepo::list_satisfying_rebroadcast_ids_in_tx(tx.conn(), id)
                    .await?;
            if !rebroadcast_satisfying_ids.is_empty()
                && crate::db::RebroadcastRepo::any_entry_has_consumed_log_in_tx(
                    tx.conn(),
                    &rebroadcast_satisfying_ids,
                )
                .await?
            {
                return Err(crate::db::DbError::InvalidInput(
                    "Finished status is inherited from another linked rebroadcast edition; open that edition or unlink this rebroadcast to change it."
                        .to_owned(),
                ));
            }
        }
        let progress_patch = (deleted_logs > 0).then_some(0.0);
        let found = Self::update_in_tx(
            &mut tx,
            id,
            Some(ItemStatus::Archived),
            None,
            progress_patch,
            ReadAtPatch::MarkUnread,
            None,
            now,
            false,
        )
        .await?;
        if !found {
            return Ok(false);
        }
        // Prune older editions (and newer un-updated editions) satisfied by dismissing `id` from
        // Audio Up Next & Want queues without deleting historical Diary logs on older editions.
        let satisfied_rebroadcast_ids =
            crate::db::RebroadcastRepo::list_satisfied_rebroadcast_ids_in_tx(tx.conn(), id).await?;
        remove_entries_from_audio_and_want_queues_in_tx(&mut tx, &satisfied_rebroadcast_ids, now)
            .await?;
        // Reset progress/read_at on linked siblings whose `'consumed'` logs were deleted during
        // dismiss, while preserving their raw `inbox_state` so Split recovers cleanly.
        for sib_id in &cleared_siblings {
            let row: Option<(InboxState, f64, Option<UtcDateTime>)> = sqlx::query_as(
                "SELECT inbox_state, progress, read_at FROM entry_state WHERE entry_id = ?",
            )
            .bind(sib_id)
            .fetch_optional(tx.conn())
            .await?;
            if let Some((cur_inbox, cur_progress, cur_read_at)) = row
                && (cur_progress > 0.0 || cur_read_at.is_some())
            {
                entries_core::upsert_entry_state_in_tx(
                    &mut tx,
                    &EntryStateUpsert {
                        entry_id: sib_id,
                        inbox_state: cur_inbox,
                        read_at: None,
                        progress: 0.0,
                        interaction_updated_at: Some(now),
                        updated_at: now,
                    },
                )
                .await?;
            }
        }
        tx.commit().await?;
        Ok(true)
    }

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    async fn update_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        read_at: ReadAtPatch,
        progress_source: Option<ProgressSource>,
        now: UtcDateTime,
        allow_auto_log: bool,
    ) -> Result<bool> {
        let mut check_qb = QueryBuilder::<Sqlite>::new("SELECT i.kind, ");
        check_qb.push(ENTRY_DEFAULT_CONTENT_TYPE_SQL).push(
            " AS content_type,
                    EXISTS (
                        SELECT 1 FROM entry_media m_aud
                        WHERE m_aud.entry_id = i.id
                          AND m_aud.media_type = 'audio'
                          AND (m_aud.remote_url IS NOT NULL OR m_aud.local_path IS NOT NULL)
                    ) AS has_audio_media,
                    EXISTS (
                        SELECT 1 FROM entry_media m_vid
                        WHERE m_vid.entry_id = i.id
                          AND m_vid.media_type = 'video'
                          AND m_vid.id LIKE 'enclosure:%'
                          AND (m_vid.remote_url IS NOT NULL OR m_vid.local_path IS NOT NULL)
                    ) AS has_video_media,
                    COALESCE(es.inbox_state, 'none') AS inbox_state,
                    EXISTS (
                        SELECT 1 FROM collection_entries ce_fav
                        WHERE ce_fav.collection_id = ",
        );
        check_qb
            .push_bind(STARRED_COLLECTION_ID)
            .push(
                " AND ce_fav.entry_id = i.id
                    ) AS is_favorite, ",
            )
            .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
            .push(
                " AS in_want_to_read,
                    COALESCE(es.progress, 0.0) AS progress,
                    es.read_at
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.id = ",
            )
            .push_bind(id)
            .push(" AND i.merged_into_id IS NULL AND ")
            .push(IS_LIVE_ITEM_SQL);

        let existing: Option<ExistingItemStateRow> =
            check_qb.build_query_as().fetch_optional(tx.conn()).await?;

        let Some(ExistingItemStateRow {
            kind: entry_kind,
            content_type,
            has_audio_media,
            has_video_media,
            inbox_state: cur_inbox,
            is_favorite: current_favorite,
            in_want_to_read: current_in_wtr,
            progress: current_progress,
            read_at: current_read_at,
        }) = existing
        else {
            return Ok(false);
        };

        let current_status = if cur_inbox == InboxState::Dismissed
            || (cur_inbox == InboxState::None && current_read_at.is_some() && !current_in_wtr)
        {
            ItemStatus::Archived
        } else {
            ItemStatus::Unread
        };
        let auto_finish = allow_auto_log
            && status.is_none()
            && read_at != ReadAtPatch::MarkUnread
            && read_progress.is_some_and(|p| {
                should_auto_finish_from_progress(
                    entry_kind,
                    content_type,
                    has_audio_media,
                    has_video_media,
                    p,
                    progress_source,
                )
            });
        let effective_status = if auto_finish { Some(ItemStatus::Archived) } else { status };
        let target_status = effective_status.unwrap_or(current_status);
        let target_inbox = if cur_inbox == InboxState::None {
            InboxState::None
        } else {
            InboxState::from(target_status)
        };
        let target_in_wtr = if cur_inbox == InboxState::None {
            match effective_status {
                Some(ItemStatus::Archived) => false,
                Some(ItemStatus::Unread) => true,
                None => current_in_wtr,
            }
        } else {
            current_in_wtr
        };
        let target_read_at = match target_status {
            ItemStatus::Archived => match read_at {
                ReadAtPatch::MarkRead(explicit_ts) => Some(explicit_ts),
                ReadAtPatch::MarkUnread => {
                    if cur_inbox == InboxState::None && status == Some(ItemStatus::Archived) {
                        current_read_at.or(Some(now))
                    } else {
                        None
                    }
                }
                ReadAtPatch::Unchanged => {
                    if auto_finish || cur_inbox == InboxState::None {
                        current_read_at.or(Some(now))
                    } else {
                        current_read_at
                    }
                }
            },
            ItemStatus::Unread => match read_at {
                ReadAtPatch::MarkRead(explicit_ts) => Some(explicit_ts),
                ReadAtPatch::MarkUnread => None,
                ReadAtPatch::Unchanged => {
                    if current_status == ItemStatus::Archived {
                        None
                    } else {
                        current_read_at
                    }
                }
            },
        };
        let target_favorite = is_favorite.unwrap_or(current_favorite);
        let target_progress = read_progress.unwrap_or(current_progress);

        let status_changed = target_status != current_status;
        let wtr_changed = target_in_wtr != current_in_wtr;
        let read_at_changed = target_read_at != current_read_at;
        let fav_changed = target_favorite != current_favorite;
        let progress_changed = (target_progress - current_progress).abs() > f64::EPSILON;

        if !status_changed && !wtr_changed && !read_at_changed && !fav_changed && !progress_changed
        {
            if auto_finish {
                ensure_auto_finished_in_tx(tx, id, target_read_at.unwrap_or(now)).await?;
            } else if target_status == ItemStatus::Archived {
                let _ = crate::db::remove_entry_from_audio_queue_in_tx(tx, id, now).await?;
            }
            return Ok(true);
        }

        entries_core::upsert_entry_state_in_tx(
            tx,
            &EntryStateUpsert {
                entry_id: id,
                inbox_state: target_inbox,
                read_at: target_read_at,
                progress: target_progress,
                interaction_updated_at: Some(now),
                updated_at: now,
            },
        )
        .await?;

        if cur_inbox == InboxState::Dismissed && target_inbox == InboxState::Unread {
            BoardRepo::clear_board_dismissals_for_entry_in_tx(tx, id, now).await?;
        }

        if fav_changed {
            set_favorite_membership_in_tx(tx, id, target_favorite, now).await?;
        }
        if wtr_changed {
            if target_in_wtr {
                set_collection_flag_membership_in_tx(tx, WANT_TO_READ_COLLECTION_ID, id, true, now)
                    .await?;
            } else {
                crate::db::catalog::remove_from_want_queues_in_tx(tx, id, now).await?;
            }
        }

        if auto_finish {
            ensure_auto_finished_in_tx(tx, id, target_read_at.unwrap_or(now)).await?;
        }
        if target_status == ItemStatus::Archived {
            let _ = crate::db::remove_entry_from_audio_queue_in_tx(tx, id, now).await?;
        }

        Ok(true)
    }

    #[cfg(test)]
    pub async fn archive(&self, id: &str) -> Result<bool> {
        self.dismiss(id).await
    }

    pub async fn unarchive(&self, id: &str) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let cleared_any = Self::clear_consumed_and_restore_siblings_in_tx(&mut tx, id, now).await?;
        let progress_patch = cleared_any.then_some(0.0);
        let found = Self::update_in_tx(
            &mut tx,
            id,
            Some(ItemStatus::Unread),
            None,
            progress_patch,
            ReadAtPatch::MarkUnread,
            None,
            now,
            false,
        )
        .await?;
        if !found {
            return Ok(false);
        }
        tx.commit().await?;
        Ok(true)
    }

    pub(crate) async fn entry_has_catalog_history_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let preserved: Option<i64> = sqlx::query_scalar(
            "SELECT 1
             WHERE EXISTS (SELECT 1 FROM consumption_log WHERE entry_id = ?)
                OR EXISTS (
                    SELECT 1 FROM collection_entries ce
                    JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                    WHERE ce.entry_id = ? AND cs.collection_role IN ('list', 'want')
                )
                OR EXISTS (
                    SELECT 1 FROM collection_generators
                    WHERE current_entry_id = ? AND current_entry_id IS NOT NULL
                )
                OR EXISTS (SELECT 1 FROM comparison_entries WHERE entry_id = ?)",
        )
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .bind(entry_id)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(preserved.is_some())
    }

    fn append_delete_detach_filter(
        qb: &mut QueryBuilder<Sqlite>,
        item_id: &str,
        scope: DeleteDetachScope,
        is_sync: bool,
    ) {
        qb.push(" WHERE entry_id = ").push_bind(item_id).push(" AND (");
        match scope {
            DeleteDetachScope::WantAndStarred => {
                if is_sync {
                    qb.push("collection_id IN (")
                        .push_bind(STARRED_COLLECTION_ID)
                        .push(", ")
                        .push_bind(WANT_TO_READ_COLLECTION_ID)
                        .push(")");
                } else {
                    qb.push("collection_id = ").push_bind(STARRED_COLLECTION_ID);
                }
                qb.push(
                    " OR collection_id IN (
                         SELECT collection_id FROM collection_specs WHERE collection_role = 'want'
                     )",
                );
            }
            DeleteDetachScope::UpNextAndTags { detach_tags } => {
                qb.push("collection_id = ").push_bind(UP_NEXT_COLLECTION_ID);
                if detach_tags {
                    qb.push(
                        " OR collection_id IN (
                             SELECT collection_id FROM collection_specs WHERE collection_role = 'tag'
                         )",
                    );
                }
            }
        }
        qb.push(")");
    }

    async fn detach_collections_for_delete_in_tx(
        tx: &mut WriteTx<'_>,
        item_id: &str,
        scope: DeleteDetachScope,
        now: UtcDateTime,
        sync_hlc: Option<&str>,
    ) -> std::result::Result<(), sqlx::Error> {
        if let Some(tomb_hlc) = sync_hlc {
            let mut qb =
                QueryBuilder::<Sqlite>::new("SELECT collection_id, hlc FROM collection_entries");
            Self::append_delete_detach_filter(&mut qb, item_id, scope, true);
            let rows: Vec<(String, String)> = qb.build_query_as().fetch_all(tx.conn()).await?;
            for (col_id, row_hlc) in rows {
                if compare_hlc(&row_hlc, tomb_hlc).is_le() {
                    sqlx::query(
                        "DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
                    )
                    .bind(&col_id)
                    .bind(item_id)
                    .execute(tx.conn())
                    .await?;
                }
            }
            return Ok(());
        }

        let mut qb = QueryBuilder::<Sqlite>::new("DELETE FROM collection_entries");
        Self::append_delete_detach_filter(&mut qb, item_id, scope, false);
        qb.push(" RETURNING collection_id");
        let detached_cols: Vec<String> = qb.build_query_scalar().fetch_all(tx.conn()).await?;
        for col_id in detached_cols {
            let nat_key = collection_entry_natural_key(&col_id, item_id);
            SyncRepo::record_tombstone(tx, ActivityEntityType::CollectionEntry, &nat_key, now)
                .await?;
        }
        Ok(())
    }

    async fn should_skip_synced_delete_in_tx(
        conn: &mut SqliteConnection,
        item_id: &str,
        tomb_hlc: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let row: Option<(String, Option<String>)> = sqlx::query_as(
            "SELECT e.hlc, es.hlc
             FROM entries e
             LEFT JOIN entry_state es ON es.entry_id = e.id
             WHERE e.id = ?",
        )
        .bind(item_id)
        .fetch_optional(&mut *conn)
        .await?;
        let Some((entry_hlc, state_hlc_opt)) = row else {
            return Ok(true);
        };
        Ok(!tombstone_beats_record(tomb_hlc, &entry_hlc)
            || state_hlc_opt.as_deref().is_some_and(|sh| !tombstone_beats_record(tomb_hlc, sh)))
    }

    async fn has_newer_up_next_membership_in_tx(
        conn: &mut SqliteConnection,
        item_id: &str,
        tomb_hlc: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let up_next_hlc: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(item_id)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(up_next_hlc.as_deref().is_some_and(|h| compare_hlc(h, tomb_hlc).is_gt()))
    }

    async fn preserve_deleted_item_state_in_tx(
        tx: &mut WriteTx<'_>,
        item_id: &str,
        now: UtcDateTime,
        sync_tomb: Option<(&str, UtcDateTime)>,
        has_newer_up_next: bool,
    ) -> std::result::Result<bool, sqlx::Error> {
        let exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ?")
            .bind(item_id)
            .fetch_optional(tx.conn())
            .await?;
        if exists.is_none() {
            return Ok(false);
        }
        let sync_hlc = sync_tomb.map(|(h, _)| h);
        let (state_hlc, interaction_ts) = if let Some((tomb_hlc, deleted_at)) = sync_tomb {
            let existing_state_hlc: Option<String> =
                sqlx::query_scalar("SELECT hlc FROM entry_state WHERE entry_id = ?")
                    .bind(item_id)
                    .fetch_optional(tx.conn())
                    .await?;
            let resolved_hlc = existing_state_hlc
                .as_deref()
                .map_or_else(|| tomb_hlc.to_owned(), |ex| max_hlc(ex, tomb_hlc).to_owned());
            (resolved_hlc, deleted_at)
        } else {
            (tx.next_hlc().await?, now)
        };
        sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
             VALUES (?, 'none', NULL, 0.0, ?, ?, ?)
             ON CONFLICT(entry_id) DO UPDATE SET
                 inbox_state = 'none',
                 read_at = NULL,
                 interaction_updated_at = excluded.interaction_updated_at,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(item_id)
        .bind(interaction_ts)
        .bind(now)
        .bind(&state_hlc)
        .execute(tx.conn())
        .await?;

        let has_readable_list: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries ce
             JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE ce.entry_id = ? AND cs.collection_role IN ('list', 'want')
             LIMIT 1",
        )
        .bind(item_id)
        .fetch_optional(tx.conn())
        .await?;
        let keep_readable_content = has_readable_list.is_some() || has_newer_up_next;

        if !keep_readable_content {
            sqlx::query("DELETE FROM entry_content WHERE entry_id = ?")
                .bind(item_id)
                .execute(tx.conn())
                .await?;
        }

        Self::detach_collections_for_delete_in_tx(
            tx,
            item_id,
            DeleteDetachScope::UpNextAndTags { detach_tags: !keep_readable_content },
            now,
            sync_hlc,
        )
        .await?;
        Ok(true)
    }

    /// Removes an item from Inbox (or deletes a saved item) while preserving its `entries` record
    /// when catalog history (consumption log, comparisons, lists/want queues, or active generator)
    /// or a newer `Up Next` queue membership references it.
    pub(crate) async fn delete_inbox_item_preserving_history_at_hlc_in_tx(
        tx: &mut WriteTx<'_>,
        item_id: &str,
        detach_want_queues: bool,
        now: UtcDateTime,
        sync_tombstone: Option<(&str, UtcDateTime)>,
    ) -> std::result::Result<bool, sqlx::Error> {
        let sync_tomb = sync_tombstone.and_then(|(raw_hlc, deleted_at)| {
            let clean = raw_hlc.trim();
            (!clean.is_empty()).then_some((clean, deleted_at))
        });
        let sync_hlc = sync_tomb.map(|(h, _)| h);

        if let Some((tomb_hlc, _)) = sync_tomb
            && Self::should_skip_synced_delete_in_tx(tx.conn(), item_id, tomb_hlc).await?
        {
            return Ok(false);
        }

        if detach_want_queues {
            Self::detach_collections_for_delete_in_tx(
                tx,
                item_id,
                DeleteDetachScope::WantAndStarred,
                now,
                sync_hlc,
            )
            .await?;
        }

        let has_newer_up_next = if let Some((tomb_hlc, _)) = sync_tomb {
            Self::has_newer_up_next_membership_in_tx(tx.conn(), item_id, tomb_hlc).await?
        } else {
            false
        };

        if Self::entry_has_catalog_history_in_tx(tx.conn(), item_id).await? || has_newer_up_next {
            return Self::preserve_deleted_item_state_in_tx(
                tx,
                item_id,
                now,
                sync_tomb,
                has_newer_up_next,
            )
            .await;
        }

        if sync_hlc.is_none() {
            let _ = crate::db::remove_entry_from_audio_queue_in_tx(tx, item_id, now).await?;
        }
        let res = sqlx::query("DELETE FROM entries WHERE id = ?")
            .bind(item_id)
            .execute(tx.conn())
            .await?;
        Ok(res.rows_affected() > 0)
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn apply_background_enrichment(
        &self,
        id: &str,
        title: Option<&str>,
        authors: &[String],
        published_at: Option<UtcDateTime>,
        summary: Option<&str>,
        thumbnail_url: Option<&str>,
        content_html: Option<&str>,
    ) -> Result<()> {
        let backfill = EntryMetadataBackfill {
            title: clean_non_empty(title),
            heal_unnormalized_title: false,
            creators_json: crate::db::serialize_creators_json(authors),
            published_at,
            release_year: published_at.map(UtcDateTime::year),
            summary: clean_non_empty(summary),
            thumbnail_url: clean_non_empty(thumbnail_url),
            promote_article_to_kind: None,
            respect_user_edits: true,
        };
        let clean_html = content_html.filter(|s| !s.trim().is_empty());
        if backfill.is_empty() && clean_html.is_none() {
            return Ok(());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let live: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM entries e
             JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.id = ? AND e.merged_into_id IS NULL",
        )
        .bind(id)
        .fetch_optional(tx.conn())
        .await?;
        if live.is_none() {
            return Ok(());
        }

        let meta_changed =
            entries_core::backfill_entry_metadata_in_tx(&mut tx, id, &backfill, now).await?;

        if let Some(html) = clean_html {
            let _ = crate::db::content_codec::update_encoded_entry_content_if_empty_in_tx(
                tx.conn(),
                id,
                html,
            )
            .await?;
            if entries_core::clear_entry_fetch_error_in_tx(tx.conn(), id).await? && !meta_changed {
                entries_core::touch_entry_with_hlc_in_tx(&mut tx, id, now).await?;
            }
        }

        tx.commit().await?;
        Ok(())
    }

    /// Applies auto-discovered bibliographic metadata (title, authors, publication date/year,
    /// summary, DOI, arXiv ID, ISBN, and optional reader HTML) to any live non-collection entry.
    ///
    /// Only fills missing fields and upgrades placeholder titles (filenames, raw URLs, etc.).
    /// When `force_refresh` is `false`, skips entries carrying an explicit user `"edited_hlc"`.
    /// Returns `true` if any field or identifier was updated.
    pub async fn apply_document_enrichment(
        &self,
        id: &str,
        meta: &roche_core::document_meta::ExtractedDocumentMetadata,
        thumbnail_url: Option<&str>,
        content_html: Option<&str>,
        force_refresh: bool,
    ) -> Result<bool> {
        self.apply_document_enrichment_with_options(
            id,
            meta,
            DocumentEnrichmentOptions {
                thumbnail_url,
                content_html,
                overwrite_html: force_refresh,
                respect_user_edits: !force_refresh,
                promote_article_to_kind: None,
                force_content_type: None,
                clear_fetch_error_without_html: false,
            },
        )
        .await
    }

    /// Persists full article HTML fetched from the original web page, replacing any prior
    /// truncated feed body while still respecting user-edited metadata fields.
    pub async fn save_fetched_article_content(
        &self,
        id: &str,
        content_html: &str,
        meta: &roche_core::document_meta::ExtractedDocumentMetadata,
        thumbnail_url: Option<&str>,
    ) -> Result<bool> {
        if content_html.trim().is_empty() {
            return Ok(false);
        }
        self.apply_document_enrichment_with_options(
            id,
            meta,
            DocumentEnrichmentOptions {
                thumbnail_url,
                content_html: Some(content_html),
                overwrite_html: true,
                respect_user_edits: true,
                promote_article_to_kind: None,
                force_content_type: None,
                clear_fetch_error_without_html: false,
            },
        )
        .await
    }

    async fn resolve_live_canonical_entry_kind_in_tx(
        conn: &mut SqliteConnection,
        id: &str,
        exclude_collections: bool,
    ) -> std::result::Result<Option<(String, EntryKind)>, sqlx::Error> {
        let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, id).await? else {
            return Ok(None);
        };
        let existing_kind: Option<EntryKind> =
            sqlx::query_scalar("SELECT kind FROM entries WHERE id = ? AND merged_into_id IS NULL")
                .bind(&canon_id)
                .fetch_optional(&mut *conn)
                .await?;
        let Some(entry_kind) =
            existing_kind.filter(|&k| !exclude_collections || k != EntryKind::Collection)
        else {
            return Ok(None);
        };
        Ok(Some((canon_id, entry_kind)))
    }

    async fn attach_document_identifiers_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        entry_kind: EntryKind,
        meta: &roche_core::document_meta::ExtractedDocumentMetadata,
    ) -> std::result::Result<bool, sqlx::Error> {
        let mut ident_added = false;
        let ident_pairs: [(&str, Option<&str>); 3] = [
            ("doi", meta.doi.as_deref()),
            ("arxiv", meta.arxiv_id.as_deref()),
            ("isbn", meta.isbn.as_deref()),
        ];
        for (scheme, raw_val) in ident_pairs {
            if let Some(val) = clean_non_empty(raw_val) {
                let norm = crate::db::normalize_identifier_value(entry_kind, scheme, val);
                if !norm.is_empty()
                    && entries_core::upsert_entry_identifier_changed_in_tx(
                        &mut *conn, entry_id, scheme, &norm,
                    )
                    .await?
                {
                    ident_added = true;
                }
            }
        }
        Ok(ident_added)
    }

    async fn upsert_entry_content_with_hlc_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        entry_kind: EntryKind,
        html: &str,
        overwrite_html: bool,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        let default_ct =
            entries_core::resolve_entry_content_type_in_tx(tx.conn(), entry_id, entry_kind).await?;
        let saved = entries_core::upsert_entry_content_in_tx(
            tx.conn(),
            entry_id,
            Some(html),
            default_ct,
            overwrite_html,
        )
        .await?;
        if saved {
            entries_core::touch_entry_with_hlc_in_tx(tx, entry_id, now).await?;
        }
        Ok(saved)
    }

    async fn apply_document_enrichment_with_options(
        &self,
        id: &str,
        meta: &roche_core::document_meta::ExtractedDocumentMetadata,
        opts: DocumentEnrichmentOptions<'_>,
    ) -> Result<bool> {
        let clean_html = opts.content_html.filter(|s| !s.trim().is_empty());
        let has_idents = meta.doi.is_some() || meta.arxiv_id.is_some() || meta.isbn.is_some();
        let backfill_probe = EntryMetadataBackfill {
            title: clean_non_empty(meta.title.as_deref()),
            heal_unnormalized_title: false,
            creators_json: crate::db::serialize_creators_json(&meta.authors),
            published_at: meta.published_at,
            release_year: meta.release_year.or_else(|| meta.published_at.map(UtcDateTime::year)),
            summary: clean_non_empty(meta.summary.as_deref()),
            thumbnail_url: clean_non_empty(opts.thumbnail_url),
            promote_article_to_kind: opts.promote_article_to_kind,
            respect_user_edits: opts.respect_user_edits,
        };
        if backfill_probe.is_empty()
            && clean_html.is_none()
            && !has_idents
            && opts.force_content_type.is_none()
            && !opts.clear_fetch_error_without_html
        {
            return Ok(false);
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let Some((canon_id, cur_kind)) =
            Self::resolve_live_canonical_entry_kind_in_tx(tx.conn(), id, true).await?
        else {
            return Ok(false);
        };

        let backfill = EntryMetadataBackfill {
            promote_article_to_kind: opts
                .promote_article_to_kind
                .filter(|_| cur_kind == EntryKind::Article),
            ..backfill_probe
        };
        let hlc_touched =
            entries_core::backfill_entry_metadata_in_tx(&mut tx, &canon_id, &backfill, now).await?;

        let effective_kind = if backfill.promote_article_to_kind.is_some() {
            sqlx::query_scalar::<_, EntryKind>("SELECT kind FROM entries WHERE id = ?")
                .bind(&canon_id)
                .fetch_optional(tx.conn())
                .await?
                .unwrap_or(cur_kind)
        } else {
            cur_kind
        };

        let mut needs_hlc_touch =
            Self::attach_document_identifiers_in_tx(tx.conn(), &canon_id, effective_kind, meta)
                .await?;

        if let Some(html) = clean_html {
            let target_ct = match opts.force_content_type {
                Some(ct) => ct,
                None => {
                    entries_core::resolve_entry_content_type_in_tx(
                        tx.conn(),
                        &canon_id,
                        effective_kind,
                    )
                    .await?
                }
            };
            needs_hlc_touch |= entries_core::upsert_entry_content_in_tx(
                tx.conn(),
                &canon_id,
                Some(html),
                target_ct,
                opts.overwrite_html,
            )
            .await?;
            needs_hlc_touch |=
                entries_core::clear_entry_fetch_error_in_tx(tx.conn(), &canon_id).await?;
        } else {
            if let Some(ct) = opts.force_content_type {
                needs_hlc_touch |=
                    entries_core::upsert_entry_content_in_tx(tx.conn(), &canon_id, None, ct, false)
                        .await?;
            }
            if opts.clear_fetch_error_without_html {
                needs_hlc_touch |=
                    entries_core::clear_entry_fetch_error_in_tx(tx.conn(), &canon_id).await?;
            }
        }

        if needs_hlc_touch && !hlc_touched {
            entries_core::touch_entry_with_hlc_in_tx(&mut tx, &canon_id, now).await?;
        }

        tx.commit().await?;
        Ok(hlc_touched || needs_hlc_touch)
    }

    /// Persists OPF metadata for an inspected local/remote EPUB and ensures its `entry_content`
    /// row exists with `ContentType::Epub` so catalog `Book` entries become reader-openable.
    pub async fn apply_epub_document_enrichment(
        &self,
        id: &str,
        meta: &roche_core::document_meta::ExtractedDocumentMetadata,
        force_refresh: bool,
    ) -> Result<bool> {
        self.apply_document_enrichment_with_options(
            id,
            meta,
            DocumentEnrichmentOptions {
                thumbnail_url: None,
                content_html: None,
                overwrite_html: false,
                respect_user_edits: !force_refresh,
                promote_article_to_kind: None,
                force_content_type: Some(ContentType::Epub),
                clear_fetch_error_without_html: true,
            },
        )
        .await
    }

    /// Upgrades an existing entry (for example an extension-less URL saved as `Article` whose
    /// upstream responded with `application/epub+zip`) to `EntryKind::Book` + `ContentType::Epub`,
    /// backfilling extracted OPF metadata and identifiers and clearing any stale HTML fetch error.
    pub async fn promote_entry_to_epub(
        &self,
        id: &str,
        meta: &roche_core::document_meta::ExtractedDocumentMetadata,
    ) -> Result<bool> {
        self.apply_document_enrichment_with_options(
            id,
            meta,
            DocumentEnrichmentOptions {
                thumbnail_url: None,
                content_html: None,
                overwrite_html: false,
                respect_user_edits: true,
                promote_article_to_kind: Some(EntryKind::Book),
                force_content_type: Some(ContentType::Epub),
                clear_fetch_error_without_html: true,
            },
        )
        .await
    }

    /// Records a sanitized upstream fetch/extraction error inside `entries.metadata_json.fetch_error`
    /// for a live non-collection entry when `entry_content` does not already contain body HTML.
    pub async fn record_fetch_error(
        &self,
        id: &str,
        error: &roche_core::fetch_error::ArticleFetchError,
    ) -> Result<bool> {
        let Some(clean) = error.normalized() else {
            return Ok(false);
        };
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let Some((canon_id, _)) =
            Self::resolve_live_canonical_entry_kind_in_tx(tx.conn(), id, true).await?
        else {
            return Ok(false);
        };
        let existing_html =
            crate::db::content_codec::select_entry_content_html_in_tx(tx.conn(), &canon_id).await?;
        if existing_html.as_deref().is_some_and(|h| !h.trim().is_empty()) {
            return Ok(false);
        }
        let changed =
            entries_core::set_entry_fetch_error_in_tx(&mut tx, &canon_id, Some(&clean), now)
                .await?;
        tx.commit().await?;
        Ok(changed)
    }

    /// Caches fetched Podcasting 2.0 JSON chapters into `entries.metadata_json.chapters` when the
    /// live entry does not already have non-empty chapters, ticking `updated_at` and `hlc` only
    /// when `metadata_json` actually changes.
    pub async fn save_podcast_chapters_if_empty(
        &self,
        id: &str,
        chapters: &[roche_core::feeds::PodcastChapter],
    ) -> Result<bool> {
        if chapters.is_empty() {
            return Ok(false);
        }
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let Some((canon_id, _)) =
            Self::resolve_live_canonical_entry_kind_in_tx(tx.conn(), id, true).await?
        else {
            return Ok(false);
        };
        let cur_meta: Option<String> =
            sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                .bind(&canon_id)
                .fetch_optional(tx.conn())
                .await?;
        let Some(cur_meta) = cur_meta else {
            return Ok(false);
        };
        let incoming_meta = roche_core::feeds::PodcastEpisodeMeta {
            chapters: chapters.to_vec(),
            ..Default::default()
        };
        let Some(next_meta) =
            roche_core::feeds::backfill_podcast_metadata_json(&cur_meta, &incoming_meta, None)
        else {
            return Ok(false);
        };
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE entries SET metadata_json = ?, updated_at = ?, hlc = ? WHERE id = ?")
            .bind(&next_meta)
            .bind(now)
            .bind(&entry_hlc)
            .bind(&canon_id)
            .execute(tx.conn())
            .await?;
        tx.commit().await?;
        Ok(true)
    }

    /// Saves lazily extracted reader HTML (e.g. reflowed PDF prose + `MathML`) when `entry_content`
    /// does not already store body HTML. Does not modify bibliographic metadata or `edited_hlc`.
    #[cfg(test)]
    pub async fn save_extracted_content_html_if_empty(&self, id: &str, html: &str) -> Result<bool> {
        self.save_paper_reader_html(id, html, false).await
    }

    /// Persists full paper reader HTML (official arXiv HTML5+`MathML` or reflowed PDF prose),
    /// filling empty `entry_content` and, when `upgrade_abstract_only` is `true`, upgrading legacy
    /// abstract-only stubs or short RSS teaser blurbs without touching bibliographic metadata or
    /// `edited_hlc`.
    pub async fn save_paper_reader_html(
        &self,
        id: &str,
        html: &str,
        upgrade_abstract_only: bool,
    ) -> Result<bool> {
        if html.trim().is_empty() {
            return Ok(false);
        }
        // Precompute a bounded excerpt length of the incoming HTML *before* acquiring the global
        // DB write lock so a multi-megabyte arXiv HTML5 document never stalls concurrent writers.
        let incoming_excerpt_len = if upgrade_abstract_only {
            let owned = html.to_owned();
            tokio::task::spawn_blocking(move || {
                roche_core::html::HtmlSanitizer::plain_text_excerpt_from_clean(&owned, 900)
                    .chars()
                    .count()
            })
            .await
            .unwrap_or(0)
        } else {
            0
        };
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let Some((canon_id, kind)) =
            Self::resolve_live_canonical_entry_kind_in_tx(tx.conn(), id, true).await?
        else {
            return Ok(false);
        };
        let overwrite = if upgrade_abstract_only {
            let existing_html =
                crate::db::content_codec::select_entry_content_html_in_tx(tx.conn(), &canon_id)
                    .await?;
            match existing_html.as_deref().filter(|s| !s.trim().is_empty()) {
                None => true,
                Some(cur_html) => {
                    let summary: Option<String> =
                        sqlx::query_scalar("SELECT summary FROM entries WHERE id = ?")
                            .bind(&canon_id)
                            .fetch_optional(tx.conn())
                            .await?
                            .flatten();
                    match roche_core::html::classify_paper_reader_html(cur_html, summary.as_deref())
                    {
                        roche_core::html::PaperHtmlClassification::Empty
                        | roche_core::html::PaperHtmlClassification::AbstractOnly => true,
                        roche_core::html::PaperHtmlClassification::FullBody => false,
                        roche_core::html::PaperHtmlClassification::ShortTeaser { plain_chars } => {
                            incoming_excerpt_len >= plain_chars.saturating_mul(2).max(200)
                        }
                    }
                }
            }
        } else {
            false
        };
        let saved = Self::upsert_entry_content_with_hlc_in_tx(
            &mut tx, &canon_id, kind, html, overwrite, now,
        )
        .await?;
        if saved {
            let _ = entries_core::clear_entry_fetch_error_in_tx(tx.conn(), &canon_id).await?;
        }
        tx.commit().await?;
        Ok(saved)
    }

    pub async fn backfill_metadata(
        &self,
        id: &str,
        title: Option<&str>,
        author: Option<&str>,
        summary: Option<&str>,
    ) -> Result<()> {
        let backfill = EntryMetadataBackfill {
            title: clean_non_empty(title),
            heal_unnormalized_title: false,
            creators_json: clean_non_empty(author).and_then(|a| serde_json::to_string(&[a]).ok()),
            published_at: None,
            release_year: None,
            summary: clean_non_empty(summary),
            thumbnail_url: None,
            promote_article_to_kind: None,
            respect_user_edits: true,
        };
        if backfill.is_empty() {
            return Ok(());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let _ = entries_core::backfill_entry_metadata_in_tx(&mut tx, id, &backfill, now).await?;
        tx.commit().await?;
        Ok(())
    }
}

#[cfg(test)]
impl ItemRepo<'_> {
    pub async fn create(&self, new_item: &NewItem<'_>) -> Result<Item> {
        let feed_meta: Option<(String, FeedType, bool)> = match new_item.feed_id {
            Some(fid) => {
                sqlx::query_as(
                    "SELECT feed_url, source_type, show_in_inbox FROM feed_sources WHERE collection_id = ?",
                )
                .bind(fid)
                .fetch_optional(self.pool)
                .await?
            }
            None => None,
        };
        let feed_url = feed_meta.as_ref().map(|(u, _, _)| u.clone());
        let feed_type = feed_meta.as_ref().map(|(_, ft, _)| *ft);
        let feed_show_in_inbox = feed_meta.as_ref().is_some_and(|(_, _, s)| *s);
        let url_str = new_item.url.as_str();
        let id = deterministic_item_id(feed_url.as_deref(), url_str);
        let canon_url = canonicalize_sync_url(url_str);
        let now = now_utc();
        let entry_kind = EntryKind::for_feed_item(feed_type, new_item.content_type);
        let creators_json = clean_non_empty(new_item.author)
            .and_then(|a| serde_json::to_string(&[a]).ok())
            .unwrap_or_else(|| "[]".to_owned());

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        Self::insert_created_item_rows_in_tx(
            &mut tx,
            &id,
            new_item,
            entry_kind,
            &creators_json,
            &canon_url,
            now,
        )
        .await?;
        tx.commit().await?;

        Ok(Item {
            id,
            entry_kind,
            feed_id: new_item.feed_id.map(String::from),
            feed_url,
            feed_site_url: None,
            feed_title: None,
            feed_thumbnail_url: None,
            feed_show_in_inbox,
            title: new_item.title.to_string(),
            url: new_item.url.clone(),
            author: new_item.author.map(String::from),
            published_at: new_item.published_at,
            created_at: now,
            summary: new_item.summary.map(String::from),
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            video_url: None,
            content_type: new_item.content_type,
            status: ItemStatus::Unread,
            inbox_state: InboxState::Unread,
            in_want_to_read: false,
            is_favorite: false,
            is_finished: false,
            read_at: None,
            read_progress: 0.0,
            interaction_updated_at: None,
            thumbnail_media_id: None,
            duration: None,
            tag_names: TagNames::default(),
            discussions: Vec::new(),
            linked_count: 0,
            has_linked_audio: false,
            has_linked_video: false,
            is_rebroadcast: false,
            is_updated_rebroadcast: false,
            rebroadcast_edition_count: 0,
        })
    }

    async fn insert_created_item_rows_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        new_item: &NewItem<'_>,
        entry_kind: EntryKind,
        creators_json: &str,
        canon_url: &str,
        now: UtcDateTime,
    ) -> Result<()> {
        entries_core::insert_entry_row_in_tx(
            tx,
            &EntryInsertParams {
                creators_json,
                url: Some(new_item.url.as_str()),
                published_at: new_item.published_at,
                release_year: new_item.published_at.map(UtcDateTime::year),
                summary: new_item.summary,
                ..EntryInsertParams::minimal(id, entry_kind, new_item.title, now, now)
            },
        )
        .await?;

        entries_core::insert_entry_content_in_tx(tx.conn(), id, None, new_item.content_type)
            .await?;
        entries_core::ensure_entry_state_in_tx(tx, id, InboxState::Unread, now).await?;
        entries_core::upsert_entry_identifier_in_tx(tx.conn(), id, "url", canon_url).await?;

        if let Some(fid) = new_item.feed_id {
            let ce_hlc = tx.next_hlc().await?;
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
                 VALUES (?, ?, ?, ?)",
            )
            .bind(fid)
            .bind(id)
            .bind(now)
            .bind(&ce_hlc)
            .execute(tx.conn())
            .await?;
        }
        Ok(())
    }

    pub async fn save_manual_with_tags(
        &self,
        url: &Url,
        title: &str,
        tags: &[String],
    ) -> Result<(Item, Vec<Tag>)> {
        self.save_manual_input_with_tags(&ManualItemInput {
            url,
            title,
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: crate::db::ContentType::Article,
            tags,
            found_in: None,
        })
        .await
    }

    /// Atomically undoes reader completion in a single SQLite write transaction:
    /// deletes `consumed` diary logs (recording sync tombstones), resets the item to
    /// `Unread` / `progress = 0.0` / `read_at = NULL`, and re-attaches saved non-feed items
    /// to the Queue.
    pub async fn unfinish_reader_item(&self, id: &str) -> Result<bool> {
        self.unfinish_reader_item_with_options(id, true).await
    }

    /// Toggles `is_favorite` (Starred membership) for a live item via [`Self::update_with_source`],
    /// returning `Ok(Some(new_is_favorite))` or `Ok(None)` if not found.
    pub async fn toggle_star(&self, id: &str) -> Result<Option<bool>> {
        let Some(item) = self.get(id).await? else {
            return Ok(None);
        };
        let next = !item.is_favorite;
        let updated = self
            .update_with_source(id, None, Some(next), None, ReadAtPatch::Unchanged, None)
            .await?;
        Ok(updated.then_some(next))
    }

    pub async fn delete(&self, id: &str) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let mut key_qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.url,
                    (SELECT fs.feed_url
                     FROM collection_entries ce
                     JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                     WHERE ce.entry_id = i.id
                     ORDER BY ce.added_at ASC, ce.collection_id ASC
                     LIMIT 1) AS feed_url,
                    (EXISTS (
                        SELECT 1 FROM entry_identifiers ei
                        WHERE ei.entry_id = i.id AND ei.scheme = 'feed_guid'
                    ) AND NOT EXISTS (
                        SELECT 1 FROM entry_identifiers ei
                        WHERE ei.entry_id = i.id AND ei.scheme = 'url'
                    )) AS omits_url_identity
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.id = ",
        );
        key_qb.push_bind(id).push(" AND i.merged_into_id IS NULL AND ").push(IS_LIVE_ITEM_SQL);
        let existing_keys: Option<(Option<String>, Option<String>, bool)> =
            key_qb.build_query_as().fetch_optional(tx.conn()).await?;
        let Some((item_url_opt, feed_url, omits_url_identity)) = existing_keys else {
            return Ok(false);
        };
        let item_url = item_url_opt.unwrap_or_default();

        let deleted =
            Self::delete_inbox_item_preserving_history_at_hlc_in_tx(&mut tx, id, true, now, None)
                .await?;
        if !deleted {
            return Ok(false);
        }
        if omits_url_identity {
            let still_exists: Option<i64> =
                sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                    .bind(id)
                    .fetch_optional(tx.conn())
                    .await?;
            if still_exists.is_none() {
                SyncRepo::record_tombstone(&mut tx, ActivityEntityType::Entry, id, now).await?;
            }
        } else if !item_url.is_empty() {
            SyncRepo::record_tombstone(
                &mut tx,
                ActivityEntityType::Item,
                &item_natural_key(feed_url.as_deref(), &item_url),
                now,
            )
            .await?;
        }
        tx.commit().await?;
        Ok(true)
    }
}
