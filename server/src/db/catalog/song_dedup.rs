use std::collections::{BTreeSet, HashMap, HashSet};

use sqlx::SqliteConnection;

use super::{
    CatalogRepo,
    models::{CatalogResult, EntryIdentifier, RawEntryRow, raw_entry_columns},
};
use crate::db::{
    entries_core,
    sync::SyncRepo,
    types::{ActivityAction, ActivityEntityType},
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
    pub identifiers: Vec<EntryIdentifier>,
    pub activity_count: usize,
}

/// One canonical merge instruction: fold every ID in `duplicate_ids` into `canonical_id`.
#[derive(Debug, Clone)]
pub struct SongDedupMergeOp {
    pub canonical_id: String,
    pub duplicate_ids: Vec<String>,
}

/// One canonical identifier (`musicbrainz_recording` / `isrc`) to persist onto a live song.
#[derive(Debug, Clone)]
pub struct SongDedupIdentifierOp {
    pub entry_id: String,
    pub scheme: String,
    pub value: String,
}

/// Atomic batch of canonical song merges and newly verified identifiers to apply.
#[derive(Debug, Clone, Default)]
pub struct SongDedupApplyPlan {
    pub merges: Vec<SongDedupMergeOp>,
    pub canonical_identifiers: Vec<SongDedupIdentifierOp>,
}

/// Counters returned by [`CatalogRepo::apply_song_dedup_plan`].
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SongDedupApplyCounts {
    pub groups_merged: usize,
    pub duplicates_folded: usize,
    pub identifiers_persisted: usize,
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
                let logs = log_counts.get(&entry.id).copied().unwrap_or(0);
                let comps = comp_counts.get(&entry.id).copied().unwrap_or(0);
                let album_titles = album_titles_map.get(&entry.id).cloned().unwrap_or_default();
                SongDedupSnapshot {
                    id: entry.id,
                    title: entry.title,
                    creators: entry.creators,
                    album_titles,
                    release_year: entry.release_year,
                    duration_ms,
                    identifiers: entry.identifiers,
                    activity_count: logs.saturating_add(comps),
                }
            })
            .collect();
        Ok(snapshots)
    }

    /// Atomically folds every confirmed duplicate song group and persists newly verified canonical
    /// identifiers (`musicbrainz_recording`, `isrc`) inside a single write transaction.
    pub async fn apply_song_dedup_plan(
        &self,
        plan: &SongDedupApplyPlan,
    ) -> CatalogResult<SongDedupApplyCounts> {
        if plan.merges.is_empty() && plan.canonical_identifiers.is_empty() {
            return Ok(SongDedupApplyCounts::default());
        }

        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let mut counts = SongDedupApplyCounts::default();
        let mut touched_by_fold: HashSet<String> = HashSet::new();

        for op in &plan.merges {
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
                Self::fold_live_duplicate_in_tx(&mut tx, &dup_resolved, &canon_resolved, now)
                    .await?;
                folded_in_group += 1;
            }
            if folded_in_group > 0 {
                counts.groups_merged += 1;
                counts.duplicates_folded += folded_in_group;
                touched_by_fold.insert(canon_resolved);
            }
        }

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
        // peer sync reliably replicates them, even if `fold_live_duplicate_in_tx` did not touch
        // any metadata column on the survivor.
        for entry_id in newly_annotated_entries {
            entries_core::touch_entry_with_hlc_in_tx(&mut tx, &entry_id, now).await?;
            if !touched_by_fold.contains(&entry_id) {
                SyncRepo::record_activity(
                    tx.conn(),
                    ActivityEntityType::Entry,
                    &entry_id,
                    ActivityAction::Update,
                    now,
                )
                .await?;
            }
        }

        tx.commit().await?;
        Ok(counts)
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
) -> std::result::Result<HashMap<String, usize>, sqlx::Error> {
    let rows: Vec<(String, i64)> = sqlx::query_as(
        "SELECT cl.entry_id, COUNT(*)
         FROM consumption_log cl
         JOIN entries e ON e.id = cl.entry_id
         WHERE e.kind = 'song' AND e.merged_into_id IS NULL
         GROUP BY cl.entry_id",
    )
    .fetch_all(&mut *conn)
    .await?;
    Ok(rows.into_iter().map(|(id, count)| (id, usize::try_from(count).unwrap_or(0))).collect())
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
