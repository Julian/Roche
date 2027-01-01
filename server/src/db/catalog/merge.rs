use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        EntryStateSnapshot, merge_entry_state_for_duplicate_fold, rewrite_ordering_after_merge,
        tombstone_beats_record,
    },
    identity::{
        UP_NEXT_COLLECTION_ID, canonical_ordering_json, collection_entry_natural_key,
        deterministic_auto_consumption_log_id, deterministic_comparison_id,
    },
};
use sqlx::SqliteConnection;

use super::{
    CatalogRepo,
    models::{CatalogEntry, RawEntryRow, is_dynamic_rule, raw_entry_columns},
};
use crate::{
    db::{
        DbError, DbResult, MediaRepo, WriteTx,
        entries_core::{self, EntryStateUpsert},
        media::{EnclosureKind, EnclosureSpec},
        sync::SyncRepo,
    },
    domain::{ActivityEntityType, CollectionRole, InboxState},
};

impl CatalogRepo<'_> {
    /// Post-hoc deduplication: folds `duplicate_id` into `canonical_id`, rewriting identifiers,
    /// media, collection memberships, consumption logs, comparisons, and active generators atomically.
    pub async fn merge_entries(
        &self,
        duplicate_id: &str,
        canonical_id: &str,
    ) -> DbResult<CatalogEntry> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let dup_resolved = Self::follow_merged_id_in_tx(tx.conn(), duplicate_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Duplicate entry '{duplicate_id}'")))?;
        let canon_resolved = Self::follow_merged_id_in_tx(tx.conn(), canonical_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Canonical entry '{canonical_id}'")))?;

        if dup_resolved == canon_resolved {
            return Err(DbError::InvalidInput("Cannot merge an entry into itself".to_owned()));
        }

        Self::validate_mergeable_specs_in_tx(tx.conn(), &dup_resolved, &canon_resolved).await?;
        Self::fold_live_duplicate_in_tx(&mut tx, &dup_resolved, &canon_resolved, now).await?;

        tx.commit().await?;
        self.get_entry(&canon_resolved)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{canon_resolved}'")))
    }

    pub(crate) async fn validate_mergeable_specs_in_tx(
        tx: &mut SqliteConnection,
        dup_resolved: &str,
        canon_resolved: &str,
    ) -> DbResult<()> {
        let dup_spec = sqlx::query!(
            r#"SELECT collection_role as "collection_role!: CollectionRole",
                      rule_json as "rule_json?"
               FROM collection_specs
               WHERE collection_id = ?"#,
            dup_resolved,
        )
        .fetch_optional(&mut *tx)
        .await?
        .map(|r| (r.collection_role, is_dynamic_rule(r.rule_json.as_deref())));
        let canon_spec = sqlx::query!(
            r#"SELECT collection_role as "collection_role!: CollectionRole",
                      rule_json as "rule_json?"
               FROM collection_specs
               WHERE collection_id = ?"#,
            canon_resolved,
        )
        .fetch_optional(&mut *tx)
        .await?
        .map(|r| (r.collection_role, is_dynamic_rule(r.rule_json.as_deref())));

        match (dup_spec, canon_spec) {
            (None, None) => {}
            (Some((dup_role, dup_dynamic)), _)
                if dup_dynamic
                    || roche_core::identity::is_protected_system_collection_id(dup_resolved)
                    || matches!(
                        dup_role,
                        CollectionRole::System | CollectionRole::Feed | CollectionRole::Tag
                    ) =>
            {
                let kind_label = if dup_dynamic { "dynamic" } else { "protected" };
                return Err(DbError::InvalidInput(format!(
                    "Cannot merge {kind_label} {dup_role:?} collection '{dup_resolved}' as duplicate"
                )));
            }
            (Some((dup_role, false)), Some((canon_role, false))) if dup_role == canon_role => {}
            (Some(_), _) => {
                return Err(DbError::InvalidInput(
                    "Manual collections can only be merged into another manual collection of the same role"
                        .to_owned(),
                ));
            }
            (None, Some((canon_role, canon_dynamic))) => {
                let kind_label = if canon_dynamic { "dynamic" } else { "manual" };
                return Err(DbError::InvalidInput(format!(
                    "Cannot merge non-collection entry '{dup_resolved}' into {kind_label} {canon_role:?} collection '{canon_resolved}'"
                )));
            }
        }

        let dup_parents = sqlx::query_scalar!(
            r#"SELECT collection_id as "collection_id!" FROM collection_entries
               WHERE entry_id = ? AND collection_id != ?"#,
            dup_resolved,
            canon_resolved,
        )
        .fetch_all(&mut *tx)
        .await?;
        for parent_col_id in dup_parents {
            if Self::would_introduce_collection_cycle_in_tx(tx, &parent_col_id, canon_resolved)
                .await?
            {
                return Err(DbError::InvalidInput(
                    "Merging entries would create a collection cycle".to_owned(),
                ));
            }
        }

        let dup_children = sqlx::query_scalar!(
            r#"SELECT entry_id as "entry_id!" FROM collection_entries
               WHERE collection_id = ? AND entry_id != ?"#,
            dup_resolved,
            canon_resolved,
        )
        .fetch_all(&mut *tx)
        .await?;
        for child_entry_id in dup_children {
            if Self::would_introduce_collection_cycle_in_tx(tx, canon_resolved, &child_entry_id)
                .await?
            {
                return Err(DbError::InvalidInput(
                    "Merging entries would create a collection cycle".to_owned(),
                ));
            }
        }

        Ok(())
    }

    pub(crate) async fn fold_live_duplicate_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        // Compress any prior chains pointing to `dup_resolved`
        let chain_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries SET merged_into_id = ?, updated_at = ?, hlc = ? WHERE merged_into_id = ?",
        )
        .bind(canon_resolved)
        .bind(now)
        .bind(&chain_hlc)
        .bind(dup_resolved)
        .execute(tx.conn())
        .await?;

        let meta_changed =
            Self::backfill_metadata_for_fold_in_tx(tx, dup_resolved, canon_resolved, now).await?;

        // Remove duplicate manual collection spec if present (identifiers re-point below)
        sqlx::query!(
            "DELETE FROM collection_specs
             WHERE collection_id = ?
               AND rule_json IS NULL
               AND collection_role IN ('list', 'want')",
            dup_resolved,
        )
        .execute(tx.conn())
        .await?;

        // Re-point all identifiers (preserving multi-valued schemes such as syndicated URLs)
        sqlx::query!(
            "UPDATE OR IGNORE entry_identifiers SET entry_id = ? WHERE entry_id = ?",
            canon_resolved,
            dup_resolved,
        )
        .execute(tx.conn())
        .await?;
        sqlx::query!("DELETE FROM entry_identifiers WHERE entry_id = ?", dup_resolved)
            .execute(tx.conn())
            .await?;

        Self::migrate_media_for_fold_in_tx(tx, dup_resolved, canon_resolved, now).await?;
        Self::migrate_content_for_fold_in_tx(tx, dup_resolved, canon_resolved, meta_changed, now)
            .await?;
        Self::migrate_state_for_fold_in_tx(tx, dup_resolved, canon_resolved, now).await?;
        Self::migrate_collections_for_fold_in_tx(tx, dup_resolved, canon_resolved, now).await?;
        Self::migrate_consumption_logs_for_fold_in_tx(tx, dup_resolved, canon_resolved, now)
            .await?;
        Self::migrate_comparisons_for_fold_in_tx(tx, dup_resolved, canon_resolved, now).await?;
        Self::migrate_generators_for_fold_in_tx(tx, dup_resolved, canon_resolved, now).await?;
        crate::db::SimulcastRepo::rewrite_links_for_merged_entry_in_tx(
            tx,
            dup_resolved,
            canon_resolved,
            now,
        )
        .await?;
        crate::db::RebroadcastRepo::rewrite_rebroadcast_rows_for_merged_entry_in_tx(
            tx,
            dup_resolved,
            canon_resolved,
            now,
        )
        .await?;

        // Mark duplicate as merged tombstone (`entries_fts_au` removes it from FTS automatically)
        let dup_tomb_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE entries SET merged_into_id = ?, updated_at = ?, hlc = ? WHERE id = ?")
            .bind(canon_resolved)
            .bind(now)
            .bind(&dup_tomb_hlc)
            .bind(dup_resolved)
            .execute(tx.conn())
            .await?;

        Ok(())
    }

    async fn backfill_metadata_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        let dup_row: RawEntryRow =
            sqlx::query_as(concat!("SELECT ", raw_entry_columns!(), " FROM entries WHERE id = ?"))
                .bind(dup_resolved)
                .fetch_one(tx.conn())
                .await?;

        let dup_url = dup_row.url.as_deref();
        let dup_summary = dup_row.summary.as_deref();
        let dup_thumb = dup_row.thumbnail_url.as_deref();
        let canon_meta_str: String =
            sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                .bind(canon_resolved)
                .fetch_one(tx.conn())
                .await?;
        let dup_meta_val = serde_json::from_str::<serde_json::Value>(&dup_row.metadata_json).ok();
        let merged_meta = roche_core::crdt::merge_entry_metadata_json(
            &canon_meta_str,
            dup_meta_val.as_ref(),
            false,
        );
        let meta_changed = merged_meta != canon_meta_str;
        let backfill_hlc = tx.next_hlc().await?;
        let dup_url_match_key = dup_url.and_then(roche_core::identity::canonicalize_url_match_key);
        sqlx::query(
            "UPDATE entries
             SET creators_json = CASE WHEN creators_json = '[]' AND ? != '[]' THEN ? ELSE creators_json END,
                 url = COALESCE(url, ?),
                 url_match_key = CASE WHEN url IS NULL THEN ? ELSE url_match_key END,
                 published_at = COALESCE(published_at, ?),
                 release_year = COALESCE(release_year, ?),
                 summary = COALESCE(summary, ?),
                 thumbnail_url = COALESCE(thumbnail_url, ?),
                 metadata_json = ?,
                 updated_at = ?,
                 hlc = CASE
                     WHEN (creators_json = '[]' AND ? != '[]')
                       OR (url IS NULL AND ? IS NOT NULL)
                       OR (published_at IS NULL AND ? IS NOT NULL)
                       OR (release_year IS NULL AND ? IS NOT NULL)
                       OR (summary IS NULL AND ? IS NOT NULL)
                       OR (thumbnail_url IS NULL AND ? IS NOT NULL)
                       OR ?
                     THEN ?
                     ELSE hlc
                 END
             WHERE id = ?",
        )
        .bind(&dup_row.creators_json)
        .bind(&dup_row.creators_json)
        .bind(dup_url)
        .bind(dup_url_match_key.as_deref())
        .bind(dup_row.published_at)
        .bind(dup_row.release_year)
        .bind(dup_summary)
        .bind(dup_thumb)
        .bind(&merged_meta)
        .bind(now)
        .bind(&dup_row.creators_json)
        .bind(dup_url)
        .bind(dup_row.published_at)
        .bind(dup_row.release_year)
        .bind(dup_summary)
        .bind(dup_thumb)
        .bind(meta_changed)
        .bind(&backfill_hlc)
        .bind(canon_resolved)
        .execute(tx.conn())
        .await?;

        Ok(meta_changed)
    }

    async fn migrate_media_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let dup_remote_media: Vec<(String, Option<String>, Option<i64>)> = sqlx::query_as(
            "SELECT media_type, remote_url, duration
             FROM entry_media
             WHERE entry_id = ? AND local_path IS NULL",
        )
        .bind(dup_resolved)
        .fetch_all(tx.conn())
        .await?;
        if !dup_remote_media.is_empty() {
            for (media_type, remote_url, duration) in dup_remote_media {
                match media_type.as_str() {
                    "audio" => {
                        MediaRepo::upsert_enclosure_media_in_tx(
                            tx.conn(),
                            &EnclosureSpec {
                                entry_id: canon_resolved,
                                kind: EnclosureKind::Audio,
                                remote_url: remote_url.as_deref(),
                                file_size: None,
                                duration,
                                created_at: now,
                            },
                            false,
                        )
                        .await?;
                    }
                    "video" => {
                        if let Some(dur) = duration.filter(|&d| d > 0)
                            && let Some(url) =
                                remote_url.as_deref().map(str::trim).filter(|s| !s.is_empty())
                        {
                            MediaRepo::upsert_video_metadata_in_tx(
                                tx.conn(),
                                canon_resolved,
                                Some(url),
                                dur,
                                now,
                            )
                            .await?;
                        }
                    }
                    _ => {}
                }
            }
            sqlx::query!(
                "DELETE FROM entry_media WHERE entry_id = ? AND local_path IS NULL",
                dup_resolved
            )
            .execute(tx.conn())
            .await?;
        }
        sqlx::query!(
            "UPDATE entry_media
             SET entry_id = ?
             WHERE entry_id = ? AND local_path IS NOT NULL",
            canon_resolved,
            dup_resolved,
        )
        .execute(tx.conn())
        .await?;
        Ok(())
    }

    async fn migrate_content_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        meta_changed: bool,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let dup_content =
            crate::db::content_codec::select_entry_content_in_tx(tx.conn(), dup_resolved).await?;
        if let Some((dup_html, dup_ct)) = dup_content {
            let content_changed = crate::db::entries_core::upsert_entry_content_in_tx(
                tx.conn(),
                canon_resolved,
                dup_html.as_deref(),
                dup_ct,
                false,
            )
            .await?;
            let cleared_err = dup_html.as_deref().is_some_and(|h| !h.trim().is_empty())
                && crate::db::entries_core::clear_entry_fetch_error_in_tx(
                    tx.conn(),
                    canon_resolved,
                )
                .await?;
            if (content_changed || cleared_err) && !meta_changed {
                crate::db::entries_core::touch_entry_with_hlc_in_tx(tx, canon_resolved, now)
                    .await?;
            }
            sqlx::query!("DELETE FROM entry_content WHERE entry_id = ?", dup_resolved)
                .execute(tx.conn())
                .await?;
        }
        Ok(())
    }

    async fn migrate_state_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let dup_state = sqlx::query!(
            r#"SELECT inbox_state as "inbox_state!",
                      read_at as "read_at?: UtcDateTime",
                      progress as "progress!: f64",
                      interaction_updated_at as "interaction_updated_at?: UtcDateTime"
               FROM entry_state WHERE entry_id = ?"#,
            dup_resolved,
        )
        .fetch_optional(tx.conn())
        .await?;
        if let Some(ds) = dup_state {
            let canon_state = sqlx::query!(
                r#"SELECT inbox_state as "inbox_state!",
                          read_at as "read_at?: UtcDateTime",
                          progress as "progress!: f64",
                          interaction_updated_at as "interaction_updated_at?: UtcDateTime"
                   FROM entry_state WHERE entry_id = ?"#,
                canon_resolved,
            )
            .fetch_optional(tx.conn())
            .await?;

            let parse_inbox = |raw: &str| match raw {
                "dismissed" => InboxState::Dismissed,
                "unread" => InboxState::Unread,
                _ => InboxState::None,
            };
            let dup_snap = EntryStateSnapshot {
                inbox_state: parse_inbox(&ds.inbox_state),
                read_at: ds.read_at,
                progress: ds.progress,
                interaction_updated_at: ds.interaction_updated_at,
                hlc: String::new(),
            };
            let canon_snap = canon_state.map(|cs| EntryStateSnapshot {
                inbox_state: parse_inbox(&cs.inbox_state),
                read_at: cs.read_at,
                progress: cs.progress,
                interaction_updated_at: cs.interaction_updated_at,
                hlc: String::new(),
            });
            let (merged_inbox, merged_read_at, merged_progress, merged_inter_ts) =
                merge_entry_state_for_duplicate_fold(canon_snap.as_ref(), &dup_snap);

            entries_core::upsert_entry_state_in_tx(
                tx,
                &EntryStateUpsert {
                    entry_id: canon_resolved,
                    inbox_state: merged_inbox,
                    read_at: merged_read_at,
                    progress: merged_progress,
                    interaction_updated_at: merged_inter_ts,
                    updated_at: now,
                },
            )
            .await?;
            sqlx::query!("DELETE FROM entry_state WHERE entry_id = ?", dup_resolved)
                .execute(tx.conn())
                .await?;
        }
        Ok(())
    }

    async fn migrate_collections_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        Self::migrate_duplicate_member_collections_in_tx(tx, dup_resolved, canon_resolved).await?;
        sqlx::query!("DELETE FROM collection_entries WHERE entry_id = ?", dup_resolved)
            .execute(tx.conn())
            .await?;

        let ce_parent_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
             SELECT ?, entry_id, position, ?, ?
             FROM collection_entries
             WHERE collection_id = ? AND entry_id != ?",
        )
        .bind(canon_resolved)
        .bind(now)
        .bind(&ce_parent_hlc)
        .bind(dup_resolved)
        .bind(canon_resolved)
        .execute(tx.conn())
        .await?;
        sqlx::query!("DELETE FROM collection_entries WHERE collection_id = ?", dup_resolved)
            .execute(tx.conn())
            .await?;
        Ok(())
    }

    async fn migrate_consumption_logs_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let dup_auto_id = deterministic_auto_consumption_log_id(dup_resolved);
        let canon_auto_id = deterministic_auto_consumption_log_id(canon_resolved);
        let dup_auto_row = sqlx::query!(
            r#"SELECT ts as "ts!: UtcDateTime", notes as "notes?"
               FROM consumption_log WHERE id = ?"#,
            &dup_auto_id,
        )
        .fetch_optional(tx.conn())
        .await?;
        if let Some(auto_row) = dup_auto_row {
            let auto_notes = auto_row.notes.as_deref();
            let auto_hlc = tx.next_hlc().await?;
            sqlx::query(
                "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
                 VALUES (?, ?, ?, 'consumed', ?, ?, ?)
                 ON CONFLICT(id) DO UPDATE SET
                    notes = COALESCE(consumption_log.notes, excluded.notes),
                    created_at = excluded.created_at,
                    hlc = excluded.hlc",
            )
            .bind(&canon_auto_id)
            .bind(canon_resolved)
            .bind(auto_row.ts)
            .bind(auto_notes)
            .bind(now)
            .bind(&auto_hlc)
            .execute(tx.conn())
            .await?;
            sqlx::query!("DELETE FROM consumption_log WHERE id = ?", &dup_auto_id)
                .execute(tx.conn())
                .await?;
        }

        let log_repoint_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE consumption_log SET entry_id = ?, created_at = ?, hlc = ? WHERE entry_id = ?",
        )
        .bind(canon_resolved)
        .bind(now)
        .bind(&log_repoint_hlc)
        .bind(dup_resolved)
        .execute(tx.conn())
        .await?;
        Ok(())
    }

    async fn migrate_comparisons_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        // Rewrite comparisons involving `dup_resolved` (in ordering OR scope_collection_id)
        // using new deterministic comparison IDs + causal HLC so additive peer sync converges!
        let comp_rows: Vec<(String, UtcDateTime, Option<String>, String)> = sqlx::query_as(
            "SELECT id, ts, scope_collection_id, ordering_json
             FROM comparisons
             WHERE id IN (
                 SELECT comparison_id FROM comparison_entries WHERE entry_id = ?
                 UNION
                 SELECT id FROM comparisons WHERE scope_collection_id = ?
             )",
        )
        .bind(dup_resolved)
        .bind(dup_resolved)
        .fetch_all(tx.conn())
        .await?;

        for (comp_id, comp_ts, scope_collection_id, ordering_json) in comp_rows {
            let scope_matches = scope_collection_id.as_deref() == Some(dup_resolved);
            let parsed: Vec<Vec<String>> = serde_json::from_str(&ordering_json).unwrap_or_default();
            let ordering_matches =
                parsed.iter().any(|group| group.iter().any(|id| id == dup_resolved));
            if !scope_matches && !ordering_matches {
                continue;
            }

            sqlx::query!("DELETE FROM comparisons WHERE id = ?", &comp_id)
                .execute(tx.conn())
                .await?;

            let new_scope = scope_collection_id
                .map(|sc| if sc == dup_resolved { canon_resolved.to_owned() } else { sc });
            let rewritten = rewrite_ordering_after_merge(&parsed, dup_resolved, canon_resolved);
            let total_items: usize = rewritten.iter().map(Vec::len).sum();
            if total_items >= 2 {
                let new_comp_id = deterministic_comparison_id(
                    new_scope.as_deref(),
                    comp_ts.timestamp_millis(),
                    &rewritten,
                );
                let new_json = canonical_ordering_json(&rewritten);
                let new_scope_ref = new_scope.as_deref();
                let comp_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "INSERT OR IGNORE INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at, hlc)
                     VALUES (?, ?, ?, ?, ?, ?)",
                )
                .bind(&new_comp_id)
                .bind(comp_ts)
                .bind(new_scope_ref)
                .bind(&new_json)
                .bind(now)
                .bind(&comp_hlc)
                .execute(tx.conn())
                .await?;
            }
        }
        Ok(())
    }

    async fn migrate_generators_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let gen_ptr_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE collection_generators
             SET current_entry_id = ?, updated_at = ?, hlc = ?
             WHERE current_entry_id = ?",
        )
        .bind(canon_resolved)
        .bind(now)
        .bind(&gen_ptr_hlc)
        .bind(dup_resolved)
        .execute(tx.conn())
        .await?;

        let dup_gen: Option<(bool, Option<String>, Option<UtcDateTime>)> = sqlx::query_as(
            "SELECT enabled, current_entry_id, drawn_at
             FROM collection_generators
             WHERE collection_id = ?",
        )
        .bind(dup_resolved)
        .fetch_optional(tx.conn())
        .await?;

        let Some((dup_enabled, dup_cur_entry, dup_drawn_at)) = dup_gen else {
            return Ok(());
        };

        let canon_spec: Option<(CollectionRole, Option<String>)> = sqlx::query_as(
            "SELECT collection_role, rule_json FROM collection_specs WHERE collection_id = ?",
        )
        .bind(canon_resolved)
        .fetch_optional(tx.conn())
        .await?;
        let canon_eligible = canon_spec.is_some_and(|(role, rule_json)| {
            Self::is_generator_eligible(canon_resolved, role, is_dynamic_rule(rule_json.as_deref()))
        });
        let canon_gen_exists: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM collection_generators WHERE collection_id = ?")
                .bind(canon_resolved)
                .fetch_optional(tx.conn())
                .await?;

        sqlx::query("DELETE FROM collection_generators WHERE collection_id = ?")
            .bind(dup_resolved)
            .execute(tx.conn())
            .await?;

        if canon_eligible && canon_gen_exists.is_none() {
            Self::transfer_owned_generator_for_fold_in_tx(
                tx,
                canon_resolved,
                dup_enabled,
                dup_cur_entry,
                dup_drawn_at,
                now,
            )
            .await?;
        } else {
            SyncRepo::record_tombstone(
                tx,
                ActivityEntityType::CollectionGenerator,
                dup_resolved,
                now,
            )
            .await?;
            // Ensure canonical's existing generator HLC strictly exceeds `dup_resolved`'s
            // tombstone HLC via the next causal HLC tick (same ms, counter + 1).
            if canon_gen_exists.is_some() {
                let bump_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "UPDATE collection_generators
                     SET updated_at = ?, hlc = ?
                     WHERE collection_id = ?",
                )
                .bind(now)
                .bind(&bump_hlc)
                .bind(canon_resolved)
                .execute(tx.conn())
                .await?;
            }
        }
        Ok(())
    }

    async fn transfer_owned_generator_for_fold_in_tx(
        tx: &mut WriteTx<'_>,
        canon_resolved: &str,
        enabled: bool,
        mut current_entry_id: Option<String>,
        mut drawn_at: Option<UtcDateTime>,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        if let Some(ref cur_id) = current_entry_id {
            let in_pool: Option<i64> = sqlx::query_scalar(
                "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(canon_resolved)
            .bind(cur_id)
            .fetch_optional(tx.conn())
            .await?;
            if in_pool.is_none() || Self::is_entry_terminal_in_tx(tx.conn(), cur_id).await? {
                current_entry_id = None;
                drawn_at = None;
            }
        }
        if enabled && current_entry_id.is_none() {
            current_entry_id = Self::draw_random_remaining_in_tx(tx.conn(), canon_resolved).await?;
            drawn_at = current_entry_id.as_ref().map(|_| now);
        }
        SyncRepo::clear_tombstone(
            tx.conn(),
            ActivityEntityType::CollectionGenerator,
            canon_resolved,
        )
        .await?;
        let migrated_gen_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT INTO collection_generators
             (collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?)",
        )
        .bind(canon_resolved)
        .bind(enabled)
        .bind(current_entry_id.as_deref())
        .bind(drawn_at)
        .bind(now)
        .bind(&migrated_gen_hlc)
        .execute(tx.conn())
        .await?;
        Ok(())
    }

    async fn is_canonical_terminal_for_up_next_in_tx(
        conn: &mut SqliteConnection,
        canon_resolved: &str,
        dup_resolved: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let found: Option<i64> = sqlx::query_scalar(
            "SELECT 1 WHERE
                EXISTS (
                    SELECT 1 FROM consumption_log
                    WHERE entry_id IN (?, ?) AND status = 'consumed'
                )
                OR EXISTS (
                    SELECT 1 FROM entry_state es
                    WHERE es.entry_id = ?
                      AND (
                          es.inbox_state = 'dismissed'
                          OR (
                              es.inbox_state = 'none'
                              AND es.read_at IS NOT NULL
                              AND NOT EXISTS (
                                  SELECT 1 FROM collection_entries ce_w
                                  JOIN collection_specs cs_w
                                    ON cs_w.collection_id = ce_w.collection_id
                                  WHERE ce_w.entry_id = es.entry_id
                                    AND cs_w.collection_role = 'want'
                              )
                          )
                      )
                )",
        )
        .bind(canon_resolved)
        .bind(dup_resolved)
        .bind(canon_resolved)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(found.is_some())
    }

    async fn migrate_duplicate_member_collections_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let dup_memberships: Vec<(String, Option<f64>, UtcDateTime, String)> = sqlx::query_as(
            "SELECT collection_id, position, added_at, hlc
             FROM collection_entries
             WHERE entry_id = ? AND collection_id != ?",
        )
        .bind(dup_resolved)
        .bind(canon_resolved)
        .fetch_all(tx.conn())
        .await?;

        if dup_memberships.is_empty() {
            return Ok(());
        }

        let has_up_next = dup_memberships.iter().any(|(cid, _, _, _)| cid == UP_NEXT_COLLECTION_ID);
        let canon_is_terminal_for_up_next = has_up_next
            && Self::is_canonical_terminal_for_up_next_in_tx(
                tx.conn(),
                canon_resolved,
                dup_resolved,
            )
            .await?;

        for (collection_id, dup_pos, dup_added_at, dup_hlc) in dup_memberships {
            if collection_id == UP_NEXT_COLLECTION_ID && canon_is_terminal_for_up_next {
                continue;
            }

            let effective_hlc =
                if dup_hlc.trim().is_empty() { tx.next_hlc().await? } else { dup_hlc };
            let nat_key = collection_entry_natural_key(&collection_id, canon_resolved);
            let tomb_hlc: Option<String> = sqlx::query_scalar(
                "SELECT hlc FROM sync_tombstones
                 WHERE entity_type = 'collection_entry' AND natural_key = ?",
            )
            .bind(&nat_key)
            .fetch_optional(tx.conn())
            .await?;
            if let Some(ref thlc) = tomb_hlc {
                if tombstone_beats_record(thlc, &effective_hlc) {
                    continue;
                }
                SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &nat_key)
                    .await?;
            }

            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
                 VALUES (?, ?, ?, ?, ?)
                 ON CONFLICT(collection_id, entry_id) DO UPDATE SET
                     position = CASE
                         WHEN excluded.hlc > collection_entries.hlc
                         THEN COALESCE(excluded.position, collection_entries.position)
                         ELSE COALESCE(collection_entries.position, excluded.position)
                     END,
                     added_at = CASE
                         WHEN excluded.hlc > collection_entries.hlc THEN excluded.added_at
                         ELSE collection_entries.added_at
                     END,
                     hlc = CASE
                         WHEN excluded.hlc > collection_entries.hlc THEN excluded.hlc
                         ELSE collection_entries.hlc
                     END
                 WHERE excluded.hlc > collection_entries.hlc
                    OR (collection_entries.position IS NULL AND excluded.position IS NOT NULL)",
            )
            .bind(&collection_id)
            .bind(canon_resolved)
            .bind(dup_pos)
            .bind(dup_added_at)
            .bind(&effective_hlc)
            .execute(tx.conn())
            .await?;
        }

        Ok(())
    }
}
