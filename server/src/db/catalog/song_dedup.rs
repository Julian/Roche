use std::collections::{BTreeSet, HashMap, HashSet};

use sqlx::SqliteConnection;

use super::{
    CatalogRepo,
    models::{CatalogResult, EntryIdentifier, RawEntryRow, raw_entry_columns},
};
use crate::{
    db::{entries_core, sync::SyncRepo},
    domain::{ActivityAction, ActivityEntityType},
};

/// Lightweight snapshot of a live catalog song used for canonical deduplication planning.
#[derive(Debug, Clone)]
pub struct SongDedupSnapshot {
    pub id: String,
    pub title: String,
    pub creators: Vec<String>,
    pub album_titles: Vec<String>,
    pub release_year: Option<i32>,
    pub duration_ms: Option<u64>,
    pub preferred_spotify_uri: Option<String>,
    pub identifiers: Vec<EntryIdentifier>,
    pub play_count: usize,
    pub activity_count: usize,
}

/// One canonical merge instruction: fold every ID in `duplicate_ids` into `canonical_id`.
#[derive(Debug, Clone)]
pub struct SongDedupMergeOp {
    pub canonical_id: String,
    pub duplicate_ids: Vec<String>,
    /// Most-played Spotify URI across the merged group to prefer for playback.
    pub preferred_spotify_uri: Option<String>,
}

/// One canonical identifier (`musicbrainz_recording` / `isrc`) to persist onto a live song.
#[derive(Debug, Clone)]
pub struct SongDedupIdentifierOp {
    pub entry_id: String,
    pub scheme: String,
    pub value: String,
}

/// Backfilled Spotify metadata (`duration_ms`, `release_year`) to persist onto a live song
/// entry only when the corresponding field is currently missing.
#[derive(Debug, Clone)]
pub struct SongDedupMetadataOp {
    pub entry_id: String,
    pub duration_ms: Option<u64>,
    pub release_year: Option<i32>,
}

/// Atomic batch of canonical song merges, newly verified identifiers, and backfilled metadata to
/// apply.
#[derive(Debug, Clone, Default)]
pub struct SongDedupApplyPlan {
    pub merges: Vec<SongDedupMergeOp>,
    pub canonical_identifiers: Vec<SongDedupIdentifierOp>,
    pub metadata_updates: Vec<SongDedupMetadataOp>,
}

/// Counters returned by [`CatalogRepo::apply_song_dedup_plan`].
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SongDedupApplyCounts {
    pub groups_merged: usize,
    pub duplicates_folded: usize,
    pub identifiers_persisted: usize,
    pub metadata_updated: usize,
}

impl CatalogRepo<'_> {
    /// Loads every live (`merged_into_id IS NULL`) song along with its identifiers and
    /// consumption/comparison activity counts for deduplication analysis.
    pub async fn load_live_songs_for_dedup(&self) -> CatalogResult<Vec<SongDedupSnapshot>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_rows: Vec<RawEntryRow> = sqlx::query_as(concat!(
            "SELECT ",
            raw_entry_columns!(),
            " FROM entries
              WHERE kind = 'song' AND merged_into_id IS NULL
              ORDER BY id ASC"
        ))
        .fetch_all(tx.conn())
        .await?;

        if raw_rows.is_empty() {
            tx.commit().await?;
            return Ok(Vec::new());
        }

        let log_counts = load_song_log_counts_in_tx(tx.conn()).await?;
        let album_titles_map = load_song_album_titles_in_tx(tx.conn()).await?;
        let song_id_set: HashSet<&str> = raw_rows.iter().map(|r| r.id.as_str()).collect();
        let comp_counts = load_song_comparison_counts_in_tx(tx.conn(), &song_id_set).await?;
        let entries = Self::hydrate_entries_in_tx(tx.conn(), raw_rows).await?;
        tx.commit().await?;

        let snapshots = entries
            .into_iter()
            .map(|entry| {
                let duration_ms = entry
                    .metadata
                    .get("duration_ms")
                    .and_then(serde_json::Value::as_u64)
                    .filter(|&ms| ms > 0);
                let preferred_spotify_uri = entry
                    .metadata
                    .get("preferred_spotify_uri")
                    .and_then(serde_json::Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(ToOwned::to_owned);
                let (plays, total_logs) = log_counts.get(&entry.id).copied().unwrap_or((0, 0));
                let comps = comp_counts.get(&entry.id).copied().unwrap_or(0);
                let album_titles = album_titles_map.get(&entry.id).cloned().unwrap_or_default();
                SongDedupSnapshot {
                    id: entry.id,
                    title: entry.title,
                    creators: entry.creators,
                    album_titles,
                    release_year: entry.release_year,
                    duration_ms,
                    preferred_spotify_uri,
                    identifiers: entry.identifiers,
                    play_count: plays,
                    activity_count: total_logs.saturating_add(comps),
                }
            })
            .collect();
        Ok(snapshots)
    }

    /// Atomically folds every confirmed duplicate song group, persists newly verified canonical
    /// identifiers (`musicbrainz_recording`, `isrc`), and writes backfilled metadata inside a
    /// single write transaction.
    pub async fn apply_song_dedup_plan(
        &self,
        plan: &SongDedupApplyPlan,
    ) -> CatalogResult<SongDedupApplyCounts> {
        if plan.merges.is_empty()
            && plan.canonical_identifiers.is_empty()
            && plan.metadata_updates.is_empty()
        {
            return Ok(SongDedupApplyCounts::default());
        }

        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let mut counts = SongDedupApplyCounts::default();

        // Map planned duplicates -> canonicals so backfilled survivor metadata is persisted BEFORE
        // folding duplicates (preventing a duplicate's stale DB `release_year` / `duration_ms`
        // from clobbering the survivor's backfilled values inside `fold_live_duplicate_in_tx`).
        let dup_to_canon: HashMap<&str, &str> = plan
            .merges
            .iter()
            .flat_map(|op| {
                op.duplicate_ids
                    .iter()
                    .map(move |dup_id| (dup_id.as_str(), op.canonical_id.as_str()))
            })
            .collect();

        let mut metadata_updated_entries: BTreeSet<String> = BTreeSet::new();
        for op in &plan.metadata_updates {
            if let Some(target_id) =
                Self::persist_backfilled_metadata_in_tx(&mut tx, op, &dup_to_canon, now).await?
            {
                counts.metadata_updated += 1;
                metadata_updated_entries.insert(target_id);
            }
        }

        let mut recorded_update_activity =
            Self::apply_merge_ops_in_tx(&mut tx, &plan.merges, now, &mut counts).await?;

        let mut newly_annotated_entries: BTreeSet<String> = BTreeSet::new();
        for ident in &plan.canonical_identifiers {
            if let Some(target_id) =
                Self::persist_canonical_identifier_in_tx(tx.conn(), ident).await?
            {
                counts.identifiers_persisted += 1;
                newly_annotated_entries.insert(target_id);
            }
        }

        // Always bump HLC (and sync_seq) for entries that gained new canonical identifiers so
        // peer sync reliably replicates them, even if neither `fold_live_duplicate_in_tx` nor
        // `persist_backfilled_metadata_in_tx` touched any column on the live entry.
        for entry_id in &newly_annotated_entries {
            if !metadata_updated_entries.contains(entry_id) {
                entries_core::touch_entry_with_hlc_in_tx(&mut tx, entry_id, now).await?;
            }
        }

        for entry_id in newly_annotated_entries.union(&metadata_updated_entries) {
            if recorded_update_activity.insert(entry_id.clone()) {
                SyncRepo::record_activity(
                    tx.conn(),
                    ActivityEntityType::Entry,
                    entry_id,
                    ActivityAction::Update,
                    now,
                )
                .await?;
            }
        }

        tx.commit().await?;
        Ok(counts)
    }

    async fn apply_merge_ops_in_tx(
        tx: &mut crate::db::WriteTx<'_>,
        merges: &[SongDedupMergeOp],
        now: chrono::DateTime<chrono::Utc>,
        counts: &mut SongDedupApplyCounts,
    ) -> CatalogResult<HashSet<String>> {
        let mut touched_by_fold: HashSet<String> = HashSet::new();
        for op in merges {
            let Some(canon_resolved) =
                Self::follow_merged_id_in_tx(tx.conn(), &op.canonical_id).await?
            else {
                continue;
            };
            let mut folded_in_group = 0usize;
            for dup_id in &op.duplicate_ids {
                let Some(dup_resolved) = Self::follow_merged_id_in_tx(tx.conn(), dup_id).await?
                else {
                    continue;
                };
                if dup_resolved == canon_resolved {
                    continue;
                }
                Self::validate_mergeable_specs_in_tx(tx.conn(), &dup_resolved, &canon_resolved)
                    .await?;
                Self::fold_live_duplicate_in_tx(tx, &dup_resolved, &canon_resolved, now).await?;
                folded_in_group += 1;
            }
            if folded_in_group > 0 {
                if let Some(ref preferred_uri) = op.preferred_spotify_uri {
                    Self::set_preferred_spotify_uri_in_tx(tx, &canon_resolved, preferred_uri, now)
                        .await?;
                }
                counts.groups_merged += 1;
                counts.duplicates_folded += folded_in_group;
                touched_by_fold.insert(canon_resolved);
            }
        }
        Ok(touched_by_fold)
    }

    async fn resolve_planned_target_id_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        dup_to_canon: &HashMap<&str, &str>,
    ) -> CatalogResult<Option<String>> {
        let Some(mut cur) = Self::follow_merged_id_in_tx(&mut *conn, entry_id).await? else {
            return Ok(None);
        };
        if cur != entry_id
            && let Some(&planned_next) = dup_to_canon.get(entry_id)
            && let Some(resolved_next) =
                Self::follow_merged_id_in_tx(&mut *conn, planned_next).await?
        {
            cur = resolved_next;
        }
        for _ in 0..64 {
            let Some(&planned_next) = dup_to_canon.get(cur.as_str()) else {
                break;
            };
            let Some(resolved_next) =
                Self::follow_merged_id_in_tx(&mut *conn, planned_next).await?
            else {
                break;
            };
            if resolved_next == cur {
                break;
            }
            cur = resolved_next;
        }
        Ok(Self::follow_merged_id_in_tx(&mut *conn, &cur).await?)
    }

    async fn persist_backfilled_metadata_in_tx(
        tx: &mut crate::db::WriteTx<'_>,
        op: &SongDedupMetadataOp,
        dup_to_canon: &HashMap<&str, &str>,
        now: chrono::DateTime<chrono::Utc>,
    ) -> CatalogResult<Option<String>> {
        let desired_duration_ms = op.duration_ms.filter(|&ms| ms > 0);
        let desired_release_year = op.release_year.filter(|yr| (1900..=2100).contains(yr));
        if desired_duration_ms.is_none() && desired_release_year.is_none() {
            return Ok(None);
        }

        let Some(target_id) =
            Self::resolve_planned_target_id_in_tx(tx.conn(), &op.entry_id, dup_to_canon).await?
        else {
            return Ok(None);
        };

        let Some((cur_meta_str, cur_release_year)): Option<(String, Option<i32>)> =
            sqlx::query_as("SELECT metadata_json, release_year FROM entries WHERE id = ?")
                .bind(&target_id)
                .fetch_optional(tx.conn())
                .await?
        else {
            return Ok(None);
        };

        let mut obj = serde_json::from_str::<serde_json::Value>(&cur_meta_str)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let cur_duration_ms =
            obj.get("duration_ms").and_then(serde_json::Value::as_u64).filter(|&ms| ms > 0);
        let duration_changed = match (cur_duration_ms, desired_duration_ms) {
            (None, Some(ms)) => {
                obj.insert("duration_ms".to_owned(), serde_json::json!(ms));
                true
            }
            _ => false,
        };
        let next_release_year = match (cur_release_year, desired_release_year) {
            (None, Some(yr)) => Some(yr),
            _ => None,
        };
        if !duration_changed && next_release_year.is_none() {
            return Ok(None);
        }

        let next_meta = if duration_changed {
            serde_json::to_string(&serde_json::Value::Object(obj)).unwrap_or(cur_meta_str)
        } else {
            cur_meta_str
        };
        let final_release_year = next_release_year.or(cur_release_year);
        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET metadata_json = ?, release_year = ?, updated_at = ?, hlc = ?
             WHERE id = ?",
        )
        .bind(&next_meta)
        .bind(final_release_year)
        .bind(now)
        .bind(&hlc)
        .bind(&target_id)
        .execute(tx.conn())
        .await?;
        Ok(Some(target_id))
    }

    async fn set_preferred_spotify_uri_in_tx(
        tx: &mut crate::db::WriteTx<'_>,
        entry_id: &str,
        preferred_uri: &str,
        now: chrono::DateTime<chrono::Utc>,
    ) -> CatalogResult<()> {
        let (cur_meta_str, cur_url): (String, Option<String>) =
            sqlx::query_as("SELECT metadata_json, url FROM entries WHERE id = ?")
                .bind(entry_id)
                .fetch_one(tx.conn())
                .await?;
        let mut obj = serde_json::from_str::<serde_json::Value>(&cur_meta_str)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let meta_changed = obj.get("preferred_spotify_uri").and_then(serde_json::Value::as_str)
            != Some(preferred_uri);
        if meta_changed {
            obj.insert(
                "preferred_spotify_uri".to_owned(),
                serde_json::Value::String(preferred_uri.to_owned()),
            );
        }
        let preferred_web_url = roche_core::external_links::external_identifier_url_for_kind(
            "spotify",
            preferred_uri,
            Some(crate::domain::EntryKind::Song),
        );
        let next_url = match (cur_url.as_deref(), preferred_web_url.as_deref()) {
            (Some(existing), Some(pref_web))
                if is_spotify_web_url(existing) && existing != pref_web =>
            {
                Some(pref_web.to_owned())
            }
            _ => None,
        };
        if !meta_changed && next_url.is_none() {
            return Ok(());
        }
        let next_meta = if meta_changed {
            serde_json::to_string(&serde_json::Value::Object(obj)).unwrap_or(cur_meta_str)
        } else {
            cur_meta_str
        };
        let final_url = next_url.as_deref().or(cur_url.as_deref());
        let final_url_match_key =
            final_url.and_then(roche_core::identity::canonicalize_url_match_key);
        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET metadata_json = ?, url = ?, url_match_key = ?, updated_at = ?, hlc = ?
             WHERE id = ?",
        )
        .bind(&next_meta)
        .bind(final_url)
        .bind(final_url_match_key.as_deref())
        .bind(now)
        .bind(&hlc)
        .bind(entry_id)
        .execute(tx.conn())
        .await?;
        if let Some(ref updated_url) = next_url {
            let norm_url = roche_core::identity_norm::normalize_identifier_value(
                crate::domain::EntryKind::Song,
                "url",
                updated_url,
            );
            if !norm_url.is_empty() {
                entries_core::upsert_entry_identifier_in_tx(tx.conn(), entry_id, "url", &norm_url)
                    .await?;
            }
        }
        Ok(())
    }

    async fn persist_canonical_identifier_in_tx(
        conn: &mut SqliteConnection,
        ident: &SongDedupIdentifierOp,
    ) -> CatalogResult<Option<String>> {
        let Some(target_id) = Self::follow_merged_id_in_tx(&mut *conn, &ident.entry_id).await?
        else {
            return Ok(None);
        };
        if let Some(existing_owner) =
            entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, &ident.scheme, &ident.value)
                .await?
        {
            let resolved_owner = Self::follow_merged_id_in_tx(&mut *conn, &existing_owner).await?;
            if resolved_owner.as_deref() != Some(target_id.as_str()) {
                return Ok(None);
            }
            if existing_owner != target_id {
                sqlx::query(
                    "UPDATE entry_identifiers
                     SET entry_id = ?
                     WHERE scheme = ? AND value = ?",
                )
                .bind(&target_id)
                .bind(&ident.scheme)
                .bind(&ident.value)
                .execute(&mut *conn)
                .await?;
                return Ok(Some(target_id));
            }
            return Ok(None);
        }

        let inserted = entries_core::upsert_entry_identifier_changed_in_tx(
            &mut *conn,
            &target_id,
            &ident.scheme,
            &ident.value,
        )
        .await?;
        Ok(inserted.then_some(target_id))
    }
}

fn is_spotify_web_url(raw: &str) -> bool {
    url::Url::parse(raw).is_ok_and(|parsed| {
        matches!(parsed.scheme(), "http" | "https")
            && parsed.host_str().is_some_and(|h| {
                let norm = h.trim_end_matches('.');
                norm.eq_ignore_ascii_case("open.spotify.com")
                    || norm.eq_ignore_ascii_case("play.spotify.com")
            })
    })
}

async fn load_song_album_titles_in_tx(
    conn: &mut SqliteConnection,
) -> std::result::Result<HashMap<String, Vec<String>>, sqlx::Error> {
    let rows: Vec<(String, String)> = sqlx::query_as(
        "SELECT ce.entry_id, album.title
         FROM collection_entries ce
         JOIN entries song ON song.id = ce.entry_id
         JOIN entries album ON album.id = ce.collection_id
         WHERE song.kind = 'song'
           AND song.merged_into_id IS NULL
           AND album.kind = 'album'
           AND album.merged_into_id IS NULL
         ORDER BY album.title ASC",
    )
    .fetch_all(&mut *conn)
    .await?;
    let mut map: HashMap<String, Vec<String>> = HashMap::new();
    for (song_id, album_title) in rows {
        let trimmed = album_title.trim();
        if !trimmed.is_empty() {
            map.entry(song_id).or_default().push(trimmed.to_owned());
        }
    }
    Ok(map)
}

async fn load_song_log_counts_in_tx(
    conn: &mut SqliteConnection,
) -> std::result::Result<HashMap<String, (usize, usize)>, sqlx::Error> {
    let rows: Vec<(String, i64, i64)> = sqlx::query_as(
        "SELECT cl.entry_id,
                SUM(CASE WHEN cl.status = 'consumed' THEN 1 ELSE 0 END) AS consumed_cnt,
                COUNT(*) AS total_cnt
         FROM consumption_log cl
         JOIN entries e ON e.id = cl.entry_id
         WHERE e.kind = 'song' AND e.merged_into_id IS NULL
         GROUP BY cl.entry_id",
    )
    .fetch_all(&mut *conn)
    .await?;
    Ok(rows
        .into_iter()
        .map(|(id, consumed, total)| {
            (id, (usize::try_from(consumed).unwrap_or(0), usize::try_from(total).unwrap_or(0)))
        })
        .collect())
}

async fn load_song_comparison_counts_in_tx(
    conn: &mut SqliteConnection,
    song_ids: &HashSet<&str>,
) -> std::result::Result<HashMap<String, usize>, sqlx::Error> {
    let orderings: Vec<String> =
        sqlx::query_scalar("SELECT ordering_json FROM comparisons").fetch_all(&mut *conn).await?;
    let mut counts: HashMap<String, usize> = HashMap::new();
    for raw in orderings {
        let Ok(groups) = serde_json::from_str::<Vec<Vec<String>>>(&raw) else {
            continue;
        };
        for group in groups {
            for id in group {
                if song_ids.contains(id.as_str()) {
                    *counts.entry(id).or_insert(0) += 1;
                }
            }
        }
    }
    Ok(counts)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::{
        db::{Db, EntryIdentifier, UpsertEntryInput},
        domain::EntryKind,
    };

    async fn seed_song(
        db: &Db,
        title: &str,
        artist: &str,
        spotify_uri: &str,
        duration_ms: Option<u64>,
        release_year: Option<i32>,
    ) -> String {
        let metadata = duration_ms.map(|ms| serde_json::json!({ "duration_ms": ms }));
        db.catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: title.to_owned(),
                creators: vec![artist.to_owned()],
                release_year,
                metadata,
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: spotify_uri.to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap()
            .id
    }

    async fn entry_hlc(db: &Db, entry_id: &str) -> String {
        sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(entry_id)
            .fetch_one(db.pool())
            .await
            .unwrap()
    }

    async fn update_activity_count(db: &Db, entry_id: &str) -> i64 {
        sqlx::query_scalar(
            "SELECT COUNT(*) FROM activity_log
             WHERE entity_type = 'entry' AND entity_id = ? AND action = 'update'",
        )
        .bind(entry_id)
        .fetch_one(db.pool())
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn test_apply_song_dedup_plan_persists_backfilled_metadata() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let song_id = seed_song(
            &db,
            "Wish You Were Here",
            "Pink Floyd",
            "spotify:track:6mFkJmJqdDVQ1REhVfGgd1",
            None,
            None,
        )
        .await;

        let hlc_before = entry_hlc(&db, &song_id).await;
        let activity_before = update_activity_count(&db, &song_id).await;

        let plan = SongDedupApplyPlan {
            merges: Vec::new(),
            canonical_identifiers: Vec::new(),
            metadata_updates: vec![SongDedupMetadataOp {
                entry_id: song_id.clone(),
                duration_ms: Some(334_743),
                release_year: Some(1975),
            }],
        };

        let counts = db.catalog().apply_song_dedup_plan(&plan).await.unwrap();
        assert_eq!(
            counts,
            SongDedupApplyCounts {
                groups_merged: 0,
                duplicates_folded: 0,
                identifiers_persisted: 0,
                metadata_updated: 1,
            }
        );

        let (meta_json, release_year, hlc_after): (String, Option<i32>, String) =
            sqlx::query_as("SELECT metadata_json, release_year, hlc FROM entries WHERE id = ?")
                .bind(&song_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        let meta: serde_json::Value = serde_json::from_str(&meta_json).unwrap();
        assert_eq!(meta.get("duration_ms").and_then(serde_json::Value::as_u64), Some(334_743));
        assert_eq!(release_year, Some(1975));
        assert!(hlc_after > hlc_before, "HLC must advance after metadata backfill");
        assert_eq!(update_activity_count(&db, &song_id).await, activity_before + 1);

        let snapshots = db.catalog().load_live_songs_for_dedup().await.unwrap();
        let snap = snapshots.iter().find(|s| s.id == song_id).unwrap();
        assert_eq!(snap.duration_ms, Some(334_743));
        assert_eq!(snap.release_year, Some(1975));
    }

    #[tokio::test]
    async fn test_apply_song_dedup_plan_metadata_idempotent_and_non_overwriting() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let existing_id = seed_song(
            &db,
            "Time",
            "Pink Floyd",
            "spotify:track:3TO7bbrUKrOSPGRTB5MeCz",
            Some(413_947),
            Some(1973),
        )
        .await;
        let zero_dur_id = seed_song(
            &db,
            "Money",
            "Pink Floyd",
            "spotify:track:0vFOzaXqZHahrZp6enQwQb",
            Some(0),
            None,
        )
        .await;

        // Zero duration_ms counts as missing and should be backfilled.
        let fill_counts = db
            .catalog()
            .apply_song_dedup_plan(&SongDedupApplyPlan {
                metadata_updates: vec![SongDedupMetadataOp {
                    entry_id: zero_dur_id.clone(),
                    duration_ms: Some(382_834),
                    release_year: Some(1973),
                }],
                ..SongDedupApplyPlan::default()
            })
            .await
            .unwrap();
        assert_eq!(fill_counts.metadata_updated, 1);

        let existing_hlc = entry_hlc(&db, &existing_id).await;
        let zero_hlc = entry_hlc(&db, &zero_dur_id).await;
        let existing_act = update_activity_count(&db, &existing_id).await;
        let zero_act = update_activity_count(&db, &zero_dur_id).await;

        // Re-running with conflicting values or out-of-range fields must perform 0 updates.
        let noop_counts = db
            .catalog()
            .apply_song_dedup_plan(&SongDedupApplyPlan {
                metadata_updates: vec![
                    SongDedupMetadataOp {
                        entry_id: existing_id.clone(),
                        duration_ms: Some(999_999),
                        release_year: Some(2023),
                    },
                    SongDedupMetadataOp {
                        entry_id: zero_dur_id.clone(),
                        duration_ms: Some(111_111),
                        release_year: Some(2011),
                    },
                    SongDedupMetadataOp {
                        entry_id: existing_id.clone(),
                        duration_ms: Some(0),
                        release_year: Some(1850),
                    },
                ],
                ..SongDedupApplyPlan::default()
            })
            .await
            .unwrap();
        assert_eq!(noop_counts.metadata_updated, 0);
        assert_eq!(entry_hlc(&db, &existing_id).await, existing_hlc);
        assert_eq!(entry_hlc(&db, &zero_dur_id).await, zero_hlc);
        assert_eq!(update_activity_count(&db, &existing_id).await, existing_act);
        assert_eq!(update_activity_count(&db, &zero_dur_id).await, zero_act);

        let snapshots = db.catalog().load_live_songs_for_dedup().await.unwrap();
        let s1 = snapshots.iter().find(|s| s.id == existing_id).unwrap();
        assert_eq!(s1.duration_ms, Some(413_947));
        assert_eq!(s1.release_year, Some(1973));
        let s2 = snapshots.iter().find(|s| s.id == zero_dur_id).unwrap();
        assert_eq!(s2.duration_ms, Some(382_834));
        assert_eq!(s2.release_year, Some(1973));
    }

    #[tokio::test]
    async fn test_apply_song_dedup_plan_merge_and_metadata_in_same_tx() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let survivor_id = seed_song(
            &db,
            "Heroes",
            "David Bowie",
            "spotify:track:7Jh1bpe76CNTCgdgAdBw4Z",
            None,
            None,
        )
        .await;
        let duplicate_id = seed_song(
            &db,
            "Heroes - 2017 Remaster",
            "David Bowie",
            "spotify:track:1111111111111111111111",
            None,
            None,
        )
        .await;
        assert_ne!(survivor_id, duplicate_id);
        let activity_before = update_activity_count(&db, &survivor_id).await;

        let plan = SongDedupApplyPlan {
            merges: vec![SongDedupMergeOp {
                canonical_id: survivor_id.clone(),
                duplicate_ids: vec![duplicate_id.clone()],
                preferred_spotify_uri: None,
            }],
            canonical_identifiers: vec![SongDedupIdentifierOp {
                entry_id: survivor_id.clone(),
                scheme: "isrc".to_owned(),
                value: "USJT11700001".to_owned(),
            }],
            metadata_updates: vec![
                SongDedupMetadataOp {
                    entry_id: survivor_id.clone(),
                    duration_ms: Some(371_413),
                    release_year: Some(1977),
                },
                // Follows merged chain from `duplicate_id` -> `survivor_id` and must NOT overwrite.
                SongDedupMetadataOp {
                    entry_id: duplicate_id.clone(),
                    duration_ms: Some(372_000),
                    release_year: Some(2017),
                },
            ],
        };

        let counts = db.catalog().apply_song_dedup_plan(&plan).await.unwrap();
        assert_eq!(
            counts,
            SongDedupApplyCounts {
                groups_merged: 1,
                duplicates_folded: 1,
                identifiers_persisted: 1,
                metadata_updated: 1,
            }
        );

        let snapshots = db.catalog().load_live_songs_for_dedup().await.unwrap();
        assert_eq!(snapshots.len(), 1);
        assert_eq!(snapshots[0].id, survivor_id);
        assert_eq!(snapshots[0].duration_ms, Some(371_413));
        assert_eq!(snapshots[0].release_year, Some(1977));
        assert!(
            snapshots[0]
                .identifiers
                .iter()
                .any(|i| i.scheme == "isrc" && i.value == "USJT11700001")
        );
        // Merge + identifier + metadata on the same survivor in one tx records at most one Update.
        assert_eq!(update_activity_count(&db, &survivor_id).await, activity_before + 1);
    }

    fn single_group_plan(
        canon_id: &str,
        dup_id: &str,
        isrc: &str,
        duration_ms: u64,
        release_year: i32,
    ) -> SongDedupApplyPlan {
        SongDedupApplyPlan {
            merges: vec![SongDedupMergeOp {
                canonical_id: canon_id.to_owned(),
                duplicate_ids: vec![dup_id.to_owned()],
                preferred_spotify_uri: None,
            }],
            canonical_identifiers: vec![SongDedupIdentifierOp {
                entry_id: canon_id.to_owned(),
                scheme: "isrc".to_owned(),
                value: isrc.to_owned(),
            }],
            metadata_updates: vec![SongDedupMetadataOp {
                entry_id: canon_id.to_owned(),
                duration_ms: Some(duration_ms),
                release_year: Some(release_year),
            }],
        }
    }

    #[tokio::test]
    async fn test_apply_song_dedup_plan_incremental_sequential_transactions() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let g1_canon = seed_song(
            &db,
            "Paranoid Android",
            "Radiohead",
            "spotify:track:6LgJvl0Xdtc73RJ1mmpotq",
            None,
            None,
        )
        .await;
        let g1_dup = seed_song(
            &db,
            "Paranoid Android - Remastered",
            "Radiohead",
            "spotify:track:2222222222222222222222",
            None,
            None,
        )
        .await;
        let g2_canon = seed_song(
            &db,
            "Karma Police",
            "Radiohead",
            "spotify:track:63OQupATfueTdZMWTxW03A",
            None,
            None,
        )
        .await;
        let g2_dup = seed_song(
            &db,
            "Karma Police - Remastered",
            "Radiohead",
            "spotify:track:3333333333333333333333",
            None,
            None,
        )
        .await;

        let expected = SongDedupApplyCounts {
            groups_merged: 1,
            duplicates_folded: 1,
            identifiers_persisted: 1,
            metadata_updated: 1,
        };
        let p1 = single_group_plan(&g1_canon, &g1_dup, "GBAYE9701371", 387_213, 1997);
        assert_eq!(db.catalog().apply_song_dedup_plan(&p1).await.unwrap(), expected);

        // After transaction 1, Group 1 is committed while Group 2 remains untouched.
        let mid_snaps = db.catalog().load_live_songs_for_dedup().await.unwrap();
        assert_eq!(mid_snaps.len(), 3);
        let mid_g1 = mid_snaps.iter().find(|s| s.id == g1_canon).unwrap();
        assert_eq!(mid_g1.duration_ms, Some(387_213));
        assert_eq!(mid_g1.release_year, Some(1997));

        let p2 = single_group_plan(&g2_canon, &g2_dup, "GBAYE9701375", 264_066, 1997);
        assert_eq!(db.catalog().apply_song_dedup_plan(&p2).await.unwrap(), expected);

        let final_snaps = db.catalog().load_live_songs_for_dedup().await.unwrap();
        assert_eq!(final_snaps.len(), 2);
        let f1 = final_snaps.iter().find(|s| s.id == g1_canon).unwrap();
        let f2 = final_snaps.iter().find(|s| s.id == g2_canon).unwrap();
        assert_eq!(f1.duration_ms, Some(387_213));
        assert_eq!(f1.release_year, Some(1997));
        assert_eq!(f2.duration_ms, Some(264_066));
        assert_eq!(f2.release_year, Some(1997));
    }

    #[tokio::test]
    async fn test_apply_song_dedup_plan_survivor_backfill_beats_duplicate_db_metadata() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let survivor_id = seed_song(
            &db,
            "Heroes",
            "David Bowie",
            "spotify:track:7Jh1bpe76CNTCgdgAdBw4Z",
            None,
            None,
        )
        .await;
        let duplicate_id = seed_song(
            &db,
            "Heroes - 2017 Remaster",
            "David Bowie",
            "spotify:track:4444444444444444444444",
            Some(260_000),
            Some(2017),
        )
        .await;
        assert_ne!(survivor_id, duplicate_id);
        let activity_before = update_activity_count(&db, &survivor_id).await;

        let plan = SongDedupApplyPlan {
            merges: vec![SongDedupMergeOp {
                canonical_id: survivor_id.clone(),
                duplicate_ids: vec![duplicate_id],
                preferred_spotify_uri: None,
            }],
            canonical_identifiers: Vec::new(),
            metadata_updates: vec![SongDedupMetadataOp {
                entry_id: survivor_id.clone(),
                duration_ms: Some(259_000),
                release_year: Some(1977),
            }],
        };

        let counts = db.catalog().apply_song_dedup_plan(&plan).await.unwrap();
        assert_eq!(counts.groups_merged, 1);
        assert_eq!(counts.duplicates_folded, 1);
        assert_eq!(counts.metadata_updated, 1);

        let snapshots = db.catalog().load_live_songs_for_dedup().await.unwrap();
        assert_eq!(snapshots.len(), 1);
        assert_eq!(snapshots[0].id, survivor_id);
        assert_eq!(snapshots[0].release_year, Some(1977));
        assert_eq!(snapshots[0].duration_ms, Some(259_000));
        assert_eq!(update_activity_count(&db, &survivor_id).await, activity_before + 1);
    }
}
