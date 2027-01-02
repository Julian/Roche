use std::collections::HashSet;

use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        EditMergeAuthority, EntryBibliographicSnapshot, EntryStateSnapshot,
        extract_entry_edited_hlc, extract_entry_edited_hlc_from_value, is_editable_ident_scheme,
        is_reserved_sync_ident_scheme, merge_entry_metadata_json, normalize_incoming_entry_state,
        pick_richer_text, resolve_merged_entry_fields, resolve_merged_entry_state,
    },
    hlc::{clamp_incoming_timestamp, clamp_incoming_timestamp_opt, compare_hlc},
    url_guard::is_syncable_public_url,
};
use sqlx::SqliteConnection;

use super::{
    super::super::{
        SyncRepo,
        models::{PreparedSyncEntry, SyncEntryState},
    },
    EntryStateRow, ExistingContentRow, ExistingEntryRow, Pass1bItem, WorkMergeTarget,
    has_content_payload, metadata_json_matches_incoming,
    pass1b_cache::Pass1bCache,
};
use crate::db::{
    ContentType, DbResult as Result, EntryIdentifier, EntryKind, InboxState, MediaRepo,
    entries_core,
    media::{EnclosureKind, EnclosureSpec},
};

pub(super) struct ContentMergePolicy {
    pub(super) incoming_won_entry_hlc: bool,
    pub(super) authority: EditMergeAuthority,
    pub(super) db_created_new: bool,
}

struct ReconcileIdentContext<'a> {
    existing_id: &'a str,
    existing: &'a ExistingEntryRow,
    merged: &'a ExistingEntryRow,
    authority: EditMergeAuthority,
    content_incoming_wins: bool,
    incoming_omits_url: bool,
    existing_omits_url: bool,
    work_idents: &'a [EntryIdentifier],
}

impl SyncRepo<'_> {
    #[expect(clippy::too_many_lines)]
    pub(super) async fn merge_entry_content_in_tx(
        tx: &mut SqliteConnection,
        target_id: &str,
        prep: &PreparedSyncEntry,
        policy: ContentMergePolicy,
        now: UtcDateTime,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        let rec = &prep.record;
        if !has_content_payload(prep) {
            return Ok(true);
        }

        let incoming_won_entry_hlc = policy.incoming_won_entry_hlc;
        let db_created_new = policy.db_created_new;
        let existing_content = cache.get_existing_content_in_tx(tx, target_id).await?;

        let merged_html = existing_content.as_ref().map_or_else(
            || prep.clean_html.clone(),
            |ex| {
                pick_richer_text(ex.content_html.as_deref(), prep.clean_html.as_deref())
                    .map(str::to_owned)
            },
        );
        let merged_ct = match &existing_content {
            None => prep.resolved_content_type,
            Some(ex)
                if policy.authority == EditMergeAuthority::Unedited
                    && matches!(
                        (ex.content_type, prep.resolved_content_type),
                        (ContentType::Article, ContentType::Epub)
                            | (ContentType::Epub, ContentType::Article)
                    ) =>
            {
                ContentType::Epub
            }
            Some(_) if incoming_won_entry_hlc && rec.content.is_some() => {
                prep.resolved_content_type
            }
            Some(ex) => ex.content_type,
        };
        let html_and_ct_clean =
            merged_html == prep.clean_html && merged_ct == prep.resolved_content_type;

        if existing_content.as_ref().is_none_or(|ex| {
            ex.content_html.as_deref() != merged_html.as_deref() || ex.content_type != merged_ct
        }) {
            crate::db::content_codec::upsert_encoded_entry_content_overwrite_in_tx(
                &mut *tx,
                target_id,
                merged_html.as_deref(),
                merged_ct,
            )
            .await?;
            cache.prefetched_content_ids.insert(target_id.to_owned());
            cache.existing_contents.insert(
                target_id.to_owned(),
                ExistingContentRow { content_html: merged_html, content_type: merged_ct },
            );
        }

        let meta_file_size = rec
            .metadata
            .as_ref()
            .and_then(|m| m.get("enclosure_file_size"))
            .and_then(serde_json::Value::as_i64)
            .filter(|&s| s > 0);
        let safe_created = clamp_incoming_timestamp(rec.created_at.unwrap_or(now), now);
        let has_incoming_audio = prep.clean_audio_url.is_some()
            || (merged_ct == ContentType::Audio && prep.clean_duration.is_some());
        let should_write_audio = has_incoming_audio
            && (existing_content.is_none()
                || incoming_won_entry_hlc
                || merged_ct == ContentType::Audio);
        if should_write_audio {
            let audio_size = prep.clean_audio_url.is_some().then_some(meta_file_size).flatten();
            MediaRepo::upsert_enclosure_media_in_tx(
                tx,
                &EnclosureSpec {
                    entry_id: target_id,
                    kind: EnclosureKind::Audio,
                    remote_url: prep.clean_audio_url.as_deref(),
                    file_size: audio_size,
                    duration: prep.clean_duration,
                    created_at: safe_created,
                },
                incoming_won_entry_hlc && prep.clean_audio_url.is_some(),
            )
            .await?;
        } else if !db_created_new
            && incoming_won_entry_hlc
            && rec.content.is_some()
            && prep.clean_audio_url.is_none()
            && (merged_ct != ContentType::Audio || prep.clean_duration.is_none())
        {
            sqlx::query(
                "DELETE FROM entry_media
                 WHERE entry_id = ? AND media_type = 'audio' AND local_path IS NULL",
            )
            .bind(target_id)
            .execute(&mut *tx)
            .await?;
        }

        if let Some(ref vid_url) = prep.clean_video_url {
            let video_size = prep.clean_audio_url.is_none().then_some(meta_file_size).flatten();
            MediaRepo::upsert_enclosure_media_in_tx(
                tx,
                &EnclosureSpec {
                    entry_id: target_id,
                    kind: EnclosureKind::Video,
                    remote_url: Some(vid_url.as_str()),
                    file_size: video_size,
                    duration: prep.clean_duration,
                    created_at: safe_created,
                },
                incoming_won_entry_hlc,
            )
            .await?;
        } else if !db_created_new
            && incoming_won_entry_hlc
            && rec.content.is_some()
            && !matches!(merged_ct, ContentType::Video | ContentType::Audio)
        {
            sqlx::query(
                "DELETE FROM entry_media
                 WHERE entry_id = ? AND media_type = 'video' AND local_path IS NULL AND id LIKE 'enclosure:%'",
            )
            .bind(target_id)
            .execute(&mut *tx)
            .await?;
        } else if merged_ct == ContentType::Video
            && let Some(dur) = prep.clean_duration
        {
            MediaRepo::upsert_video_metadata_in_tx(
                tx,
                target_id,
                prep.parsed_url.as_ref().map(url::Url::as_str),
                dur,
                safe_created,
            )
            .await?;
        }
        let media_clean = if db_created_new {
            prep.clean_duration.is_none()
                || has_incoming_audio
                || prep.clean_video_url.is_some()
                || merged_ct == ContentType::Video
        } else {
            html_and_ct_clean
                && incoming_won_entry_hlc
                && cache.track_echo
                && persisted_entry_media_matches_in_tx(
                    tx,
                    target_id,
                    prep.clean_audio_url.as_deref(),
                    prep.clean_video_url.as_deref(),
                    prep.clean_duration,
                )
                .await?
        };
        Ok(html_and_ct_clean && media_clean)
    }

    pub(super) async fn merge_entry_state_in_tx(
        tx: &mut SqliteConnection,
        target_id: &str,
        st: &SyncEntryState,
        st_hlc: &str,
        now: UtcDateTime,
        cache: &mut Pass1bCache,
    ) -> Result<(bool, bool)> {
        let inc_snap = EntryStateSnapshot {
            inbox_state: st.inbox_state,
            read_at: st.read_at,
            progress: st.progress,
            interaction_updated_at: st.interaction_updated_at,
            hlc: st_hlc.to_owned(),
        };
        let existing_state = cache.get_existing_state_in_tx(tx, target_id).await?;

        if let Some(existing) = existing_state {
            let ex_snap = EntryStateSnapshot {
                inbox_state: existing.inbox_state,
                read_at: existing.read_at,
                progress: existing.progress,
                interaction_updated_at: existing.interaction_updated_at,
                hlc: existing.hlc.clone(),
            };
            let next = resolve_merged_entry_state(&ex_snap, &inc_snap, now);
            let state_clean = !compare_hlc(st_hlc, &existing.hlc).is_lt()
                && entry_state_matches_incoming(&next, st, st_hlc, now);
            if next.inbox_state != existing.inbox_state
                || next.read_at != existing.read_at
                || (next.progress - existing.progress).abs() > f64::EPSILON
                || next.interaction_updated_at != existing.interaction_updated_at
                || next.hlc != existing.hlc
            {
                sqlx::query(
                    "UPDATE entry_state
                     SET inbox_state = ?,
                         read_at = ?,
                         progress = ?,
                         interaction_updated_at = ?,
                         updated_at = ?,
                         hlc = ?
                     WHERE entry_id = ?",
                )
                .bind(next.inbox_state)
                .bind(next.read_at)
                .bind(next.progress)
                .bind(next.interaction_updated_at)
                .bind(now)
                .bind(&next.hlc)
                .bind(target_id)
                .execute(&mut *tx)
                .await?;
                cache.prefetched_state_ids.insert(target_id.to_owned());
                cache.existing_states.insert(
                    target_id.to_owned(),
                    EntryStateRow {
                        inbox_state: next.inbox_state,
                        read_at: next.read_at,
                        progress: next.progress,
                        interaction_updated_at: next.interaction_updated_at,
                        hlc: next.hlc,
                    },
                );
            }
            return Ok((false, state_clean));
        }

        let normalized = normalize_incoming_entry_state(&inc_snap, now);
        let state_clean = entry_state_matches_incoming(&normalized, st, st_hlc, now);
        let was_new_inbox_item =
            matches!(normalized.inbox_state, InboxState::Unread | InboxState::Dismissed);
        sqlx::query(
            "INSERT INTO entry_state
             (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(target_id)
        .bind(normalized.inbox_state)
        .bind(normalized.read_at)
        .bind(normalized.progress)
        .bind(normalized.interaction_updated_at)
        .bind(now)
        .bind(&normalized.hlc)
        .execute(&mut *tx)
        .await?;
        cache.prefetched_state_ids.insert(target_id.to_owned());
        cache.existing_states.insert(
            target_id.to_owned(),
            EntryStateRow {
                inbox_state: normalized.inbox_state,
                read_at: normalized.read_at,
                progress: normalized.progress,
                interaction_updated_at: normalized.interaction_updated_at,
                hlc: normalized.hlc,
            },
        );
        Ok((was_new_inbox_item, state_clean))
    }

    async fn existing_entry_has_html_for_fetch_error_in_tx(
        tx: &mut SqliteConnection,
        existing_id: &str,
        existing_metadata_json: &str,
        incoming_metadata: Option<&serde_json::Value>,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        let involves_fetch_error = existing_metadata_json
            .contains(roche_core::fetch_error::ENTRY_FETCH_ERROR_META_KEY)
            || incoming_metadata_has_fetch_error(incoming_metadata);
        if involves_fetch_error {
            Ok(cache
                .get_existing_content_in_tx(tx, existing_id)
                .await?
                .is_some_and(|c| c.content_html.as_deref().is_some_and(|h| !h.trim().is_empty())))
        } else {
            Ok(cache
                .existing_contents
                .get(existing_id)
                .and_then(|c| c.content_html.as_deref())
                .is_some_and(|h| !h.trim().is_empty()))
        }
    }

    pub(super) async fn merge_into_existing_entry_row_in_tx(
        tx: &mut SqliteConnection,
        existing_id: &str,
        item: &Pass1bItem<'_>,
        target: &WorkMergeTarget<'_>,
        cache: &mut Pass1bCache,
        since_seq: i64,
    ) -> Result<(bool, EditMergeAuthority, bool)> {
        let Some(existing) = cache.get_existing_entry_in_tx(tx, existing_id).await? else {
            return Ok((false, EditMergeAuthority::Unedited, false));
        };
        cache.ensure_owned_idents_loaded_in_tx(tx, existing_id).await?;

        let existing_has_html = Self::existing_entry_has_html_for_fetch_error_in_tx(
            tx,
            existing_id,
            &existing.metadata_json,
            item.prep.record.metadata.as_ref(),
            cache,
        )
        .await?;
        let (mut merged, changed, authority, content_incoming_wins) =
            compute_merged_entry_row(&existing, item.prep, target, existing_has_html);
        let incoming_omits_url =
            entries_core::should_preserve_omitted_url_identity(merged.kind, &item.work_idents);
        let existing_omits_url = cache.entry_omits_url_identity(existing.kind, existing_id);
        let omit_merged_url_match_key =
            if content_incoming_wins { incoming_omits_url } else { existing_omits_url };
        if changed {
            let merged_url_match_key = (!omit_merged_url_match_key)
                .then(|| {
                    merged.url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key)
                })
                .flatten();
            sqlx::query(
                "UPDATE entries
                 SET kind = ?,
                     title = ?,
                     creators_json = ?,
                     url = ?,
                     url_match_key = ?,
                     published_at = ?,
                     release_year = ?,
                     summary = ?,
                     thumbnail_url = ?,
                     metadata_json = ?,
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(merged.kind)
            .bind(&merged.title)
            .bind(&merged.creators_json)
            .bind(merged.url.as_deref())
            .bind(merged_url_match_key.as_deref())
            .bind(merged.published_at)
            .bind(merged.release_year)
            .bind(merged.summary.as_deref())
            .bind(merged.thumbnail_url.as_deref())
            .bind(&merged.metadata_json)
            .bind(target.now)
            .bind(&merged.hlc)
            .bind(existing_id)
            .execute(&mut *tx)
            .await?;
            if let Some(ref mk) = merged_url_match_key {
                cache.present_url_match_keys.insert(mk.clone());
            }
            merged.sync_seq = since_seq.saturating_add(1);
            cache.prefetched_entry_ids.insert(existing_id.to_owned());
            cache.existing_entries.insert(existing_id.to_owned(), merged.clone());
        }

        // Reconcile editable document identifiers, DAI URL rotations, and podcast repair pruning
        let idents_clean = Self::reconcile_existing_entry_identifiers_in_tx(
            tx,
            &ReconcileIdentContext {
                existing_id,
                existing: &existing,
                merged: &merged,
                authority,
                content_incoming_wins,
                incoming_omits_url,
                existing_omits_url,
                work_idents: &item.work_idents,
            },
            cache,
        )
        .await?;

        let rec = &item.prep.record;
        let inc_creators_json =
            serde_json::to_string(&rec.creators).unwrap_or_else(|_| "[]".to_owned());
        let row_matches_incoming = existing.sync_seq <= since_seq
            && authority != EditMergeAuthority::ExistingEdit
            && merged.kind == target.target_kind
            && merged.title == target.final_title
            && merged.creators_json == inc_creators_json
            && merged.url == rec.url
            && merged.published_at == rec.published_at
            && merged.release_year == rec.release_year
            && merged.summary == item.prep.clean_summary
            && merged.thumbnail_url == item.prep.clean_thumb
            && merged.hlc == target.entry_hlc
            && metadata_json_matches_incoming(&merged.metadata_json, rec.metadata.as_ref())
            && idents_clean;
        Ok((content_incoming_wins, authority, row_matches_incoming))
    }

    async fn reconcile_existing_entry_identifiers_in_tx(
        tx: &mut SqliteConnection,
        ctx: &ReconcileIdentContext<'_>,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        let mut all_clean = true;
        if ctx.authority == EditMergeAuthority::IncomingEdit {
            sqlx::query(
                "DELETE FROM entry_identifiers
                 WHERE entry_id = ? AND scheme IN ('doi', 'isbn', 'arxiv')",
            )
            .bind(ctx.existing_id)
            .execute(&mut *tx)
            .await?;
            cache.record_deleted_editable_idents(ctx.existing_id);
        }
        if (ctx.authority == EditMergeAuthority::IncomingEdit || ctx.content_incoming_wins)
            && ctx.merged.url != ctx.existing.url
            && let Some(ref old_url) = ctx.existing.url
        {
            let old_norm = crate::db::normalize_identifier_value(ctx.existing.kind, "url", old_url);
            if !old_norm.is_empty() {
                sqlx::query(
                    "DELETE FROM entry_identifiers
                     WHERE entry_id = ? AND scheme = 'url' AND value = ?",
                )
                .bind(ctx.existing_id)
                .bind(&old_norm)
                .execute(&mut *tx)
                .await?;
                cache.record_deleted_identifier(ctx.existing_id, "url", &old_norm);
            }
        }
        if ctx.content_incoming_wins && ctx.incoming_omits_url {
            Self::prune_repaired_podcast_identifiers_in_tx(
                tx,
                ctx.existing_id,
                ctx.merged.kind,
                ctx.work_idents,
                cache,
            )
            .await?;
        }

        for ident in ctx.work_idents {
            let scheme = crate::db::normalize_identifier_scheme(&ident.scheme);
            if is_reserved_sync_ident_scheme(&scheme) {
                continue;
            }
            if ctx.authority == EditMergeAuthority::ExistingEdit
                && is_editable_ident_scheme(&scheme)
            {
                all_clean = false;
                continue;
            }
            let val = crate::db::normalize_identifier_value(ctx.merged.kind, &scheme, &ident.value);
            if scheme.is_empty() || val.is_empty() {
                continue;
            }
            if !ctx.content_incoming_wins && ctx.existing_omits_url {
                if scheme == "url" {
                    all_clean = false;
                    continue;
                }
                if scheme == roche_core::identity::SCHEME_FEED_GUID
                    && !cache.is_identifier_known_present(ctx.existing_id, &scheme, &val)
                {
                    all_clean = false;
                    continue;
                }
            }
            if cache.is_identifier_known_present(ctx.existing_id, &scheme, &val) {
                continue;
            }
            let inserted = entries_core::upsert_entry_identifier_changed_in_tx(
                tx,
                ctx.existing_id,
                &scheme,
                &val,
            )
            .await?;
            if inserted {
                cache.record_inserted_identifier(ctx.existing_id, scheme, val);
            } else {
                all_clean = false;
                cache.invalidate_identifier_lookup(&scheme, &val);
            }
        }
        Ok(all_clean)
    }

    fn is_stale_fallback_only_podcast_upgrade(
        existing_id: &str,
        incoming_guids: &HashSet<String>,
        incoming_real_prefixes: &HashSet<String>,
        cache: &Pass1bCache,
    ) -> bool {
        if incoming_guids.is_empty() || !incoming_real_prefixes.is_empty() {
            return false;
        }
        let existing_real_prefixes: HashSet<String> = cache
            .owned_idents
            .get(existing_id)
            .and_then(|m| m.get(roche_core::identity::SCHEME_FEED_GUID))
            .map_or_default(|existing_guids| {
                existing_guids
                    .iter()
                    .filter(|g| !roche_core::feeds::is_antennapod_fallback_feed_guid(g))
                    .filter_map(|g| g.split_once(':').map(|(fid, _)| format!("{fid}:")))
                    .collect()
            });
        incoming_guids.iter().all(|g| {
            roche_core::feeds::is_antennapod_fallback_feed_guid(g)
                && g.split_once(':')
                    .is_some_and(|(fid, _)| existing_real_prefixes.contains(&format!("{fid}:")))
        })
    }

    async fn prune_repaired_podcast_identifiers_in_tx(
        tx: &mut SqliteConnection,
        existing_id: &str,
        merged_kind: EntryKind,
        work_idents: &[EntryIdentifier],
        cache: &mut Pass1bCache,
    ) -> Result<()> {
        let incoming_guids: HashSet<String> = work_idents
            .iter()
            .filter(|i| {
                crate::db::normalize_identifier_scheme(&i.scheme)
                    == roche_core::identity::SCHEME_FEED_GUID
            })
            .map(|i| {
                crate::db::normalize_identifier_value(
                    merged_kind,
                    roche_core::identity::SCHEME_FEED_GUID,
                    &i.value,
                )
            })
            .filter(|v| !v.is_empty())
            .collect();
        let incoming_real_prefixes: HashSet<String> = incoming_guids
            .iter()
            .filter(|g| !roche_core::feeds::is_antennapod_fallback_feed_guid(g))
            .filter_map(|g| g.split_once(':').map(|(fid, _)| format!("{fid}:")))
            .collect();
        // Never allow a stale `ap-fallback:`-only sync record to strip a real same-feed GUID or
        // URL identity from an already-upgraded episode.
        if Self::is_stale_fallback_only_podcast_upgrade(
            existing_id,
            &incoming_guids,
            &incoming_real_prefixes,
            cache,
        ) {
            return Ok(());
        }
        let existing_had_url = cache.entry_has_scheme(existing_id, "url");
        if existing_had_url {
            sqlx::query("DELETE FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'")
                .bind(existing_id)
                .execute(&mut *tx)
                .await?;
            cache.record_deleted_scheme(existing_id, "url");
            sqlx::query(
                "UPDATE entries SET url_match_key = NULL WHERE id = ? AND url_match_key IS NOT NULL",
            )
            .bind(existing_id)
            .execute(&mut *tx)
            .await?;
        }
        let incoming_feed_prefixes: HashSet<String> = incoming_guids
            .iter()
            .filter_map(|g| g.split_once(':').map(|(fid, _)| format!("{fid}:")))
            .collect();
        let incoming_fallback_only_prefixes: HashSet<String> = incoming_guids
            .iter()
            .filter(|g| roche_core::feeds::is_antennapod_fallback_feed_guid(g))
            .filter_map(|g| g.split_once(':').map(|(fid, _)| format!("{fid}:")))
            .filter(|p| !incoming_real_prefixes.contains(p))
            .collect();
        let stale_guids: Vec<String> = cache
            .owned_idents
            .get(existing_id)
            .and_then(|m| m.get(roche_core::identity::SCHEME_FEED_GUID))
            .map_or_default(|existing_guids| {
                existing_guids
                    .iter()
                    .filter(|g| {
                        let protected_real =
                            !roche_core::feeds::is_antennapod_fallback_feed_guid(g)
                                && incoming_fallback_only_prefixes.iter().any(|p| g.starts_with(p));
                        !protected_real
                            && !incoming_guids.contains(g.as_str())
                            && (existing_had_url
                                || incoming_feed_prefixes.iter().any(|p| g.starts_with(p)))
                    })
                    .cloned()
                    .collect()
            });
        for stale in stale_guids {
            sqlx::query(
                "DELETE FROM entry_identifiers
                 WHERE entry_id = ? AND scheme = ? AND value = ?",
            )
            .bind(existing_id)
            .bind(roche_core::identity::SCHEME_FEED_GUID)
            .bind(&stale)
            .execute(&mut *tx)
            .await?;
            cache.record_deleted_identifier(
                existing_id,
                roche_core::identity::SCHEME_FEED_GUID,
                &stale,
            );
        }
        Ok(())
    }
}

async fn persisted_entry_media_matches_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    expected_audio_url: Option<&str>,
    expected_video_url: Option<&str>,
    expected_duration: Option<i64>,
) -> Result<bool> {
    let rows: Vec<(String, String, Option<String>, Option<i64>)> = sqlx::query_as(
        "SELECT id, media_type, remote_url, duration
         FROM entry_media
         WHERE entry_id = ? AND (remote_url IS NOT NULL OR duration IS NOT NULL)
         ORDER BY created_at DESC",
    )
    .bind(entry_id)
    .fetch_all(&mut *tx)
    .await?;

    let mut audio_url: Option<String> = None;
    let mut video_url: Option<String> = None;
    let mut duration: Option<i64> = None;
    for (id, media_type, remote_url, row_dur) in rows {
        if audio_url.is_none() && media_type == "audio" && remote_url.is_some() {
            audio_url = remote_url;
        } else if video_url.is_none()
            && media_type == "video"
            && crate::db::sync::models::is_enclosure_media_id(&id)
            && remote_url.is_some()
        {
            video_url = remote_url;
        }
        if duration.is_none() && row_dur.is_some() {
            duration = row_dur;
        }
    }
    let eff_audio = audio_url.as_deref().map(str::trim).filter(|u| is_syncable_public_url(u));
    let eff_video = video_url.as_deref().map(str::trim).filter(|u| is_syncable_public_url(u));
    Ok(eff_audio == expected_audio_url
        && eff_video == expected_video_url
        && duration == expected_duration)
}

fn entry_state_matches_incoming(
    persisted: &EntryStateSnapshot,
    st: &SyncEntryState,
    st_hlc: &str,
    now: UtcDateTime,
) -> bool {
    let clamped_interaction = clamp_incoming_timestamp_opt(st.interaction_updated_at, now);
    let expected_interaction = clamped_interaction.map(UtcDateTime::trunc_millis);
    !st.hlc.trim().is_empty()
        && st_hlc == st.hlc.trim()
        && clamped_interaction == st.interaction_updated_at
        && persisted.inbox_state == st.inbox_state
        && persisted.read_at == st.read_at
        && (persisted.progress - st.progress).abs() <= f64::EPSILON
        && persisted.interaction_updated_at == expected_interaction
        && persisted.hlc == st_hlc
}

fn incoming_metadata_has_fetch_error(meta: Option<&serde_json::Value>) -> bool {
    meta.and_then(serde_json::Value::as_object)
        .and_then(|obj| obj.get(roche_core::fetch_error::ENTRY_FETCH_ERROR_META_KEY))
        .is_some_and(|v| !v.is_null())
}

fn compute_merged_entry_row(
    existing: &ExistingEntryRow,
    prep: &PreparedSyncEntry,
    target: &WorkMergeTarget<'_>,
    existing_has_html: bool,
) -> (ExistingEntryRow, bool, EditMergeAuthority, bool) {
    let rec = &prep.record;
    let ex_creators: Vec<String> =
        serde_json::from_str(&existing.creators_json).unwrap_or_default();
    let ex_snap = EntryBibliographicSnapshot {
        kind: existing.kind,
        title: existing.title.clone(),
        creators: ex_creators,
        url: existing.url.clone(),
        published_at: existing.published_at,
        release_year: existing.release_year,
        summary: existing.summary.clone(),
        thumbnail_url: existing.thumbnail_url.clone(),
        edited_hlc: extract_entry_edited_hlc(&existing.metadata_json),
        hlc: existing.hlc.clone(),
    };
    let inc_snap = EntryBibliographicSnapshot {
        kind: target.target_kind,
        title: target.final_title.to_owned(),
        creators: rec.creators.clone(),
        url: rec.url.clone(),
        published_at: rec.published_at,
        release_year: rec.release_year,
        summary: prep.clean_summary.clone(),
        thumbnail_url: prep.clean_thumb.clone(),
        edited_hlc: extract_entry_edited_hlc_from_value(rec.metadata.as_ref()).map(str::to_owned),
        hlc: target.entry_hlc.to_owned(),
    };
    let merged = resolve_merged_entry_fields(&ex_snap, &inc_snap, target.now, true);
    let creators_json = serde_json::to_string(&merged.creators).unwrap_or_else(|_| "[]".to_owned());
    let clamped_incoming_meta = roche_core::crdt::clamp_entry_metadata_epub_position_hlc(
        rec.metadata.as_ref(),
        target.entry_hlc,
        target.now,
        target.peer_id,
    );
    let mut metadata_json = merge_entry_metadata_json(
        &existing.metadata_json,
        clamped_incoming_meta.as_deref(),
        merged.metadata_incoming_wins,
    );
    let incoming_omits_fetch_error = !incoming_metadata_has_fetch_error(rec.metadata.as_ref());
    if existing_has_html
        || prep.clean_html.as_deref().is_some_and(|h| !h.trim().is_empty())
        || (merged.metadata_incoming_wins && incoming_omits_fetch_error)
    {
        metadata_json =
            roche_core::fetch_error::clear_fetch_error_in_metadata_json(&metadata_json).0;
    }

    let changed = merged.kind != existing.kind
        || merged.title != existing.title
        || creators_json != existing.creators_json
        || merged.url != existing.url
        || merged.published_at != existing.published_at
        || merged.release_year != existing.release_year
        || merged.summary != existing.summary
        || merged.thumbnail_url != existing.thumbnail_url
        || metadata_json != existing.metadata_json
        || merged.hlc != existing.hlc;

    (
        ExistingEntryRow {
            kind: merged.kind,
            title: merged.title,
            creators_json,
            url: merged.url,
            published_at: merged.published_at,
            release_year: merged.release_year,
            summary: merged.summary,
            thumbnail_url: merged.thumbnail_url,
            metadata_json,
            hlc: merged.hlc,
            sync_seq: existing.sync_seq,
        },
        changed,
        merged.authority,
        merged.content_incoming_wins,
    )
}
