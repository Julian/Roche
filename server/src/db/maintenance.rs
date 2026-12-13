use std::collections::{BTreeMap, HashSet};

use anyhow::Result;
use chrono::{DateTime, Utc};
use sqlx::SqlitePool;

use super::{
    ActivityAction, ActivityEntityType, ContentType, Db, EntryKind, FeedType, SyncRepo, WriteLock,
    WriteTx, begin_write, boards, entries_core, feeds, sync,
};

impl Db {
    pub(super) async fn run_startup_maintenance(&self) {
        const CANONICALIZE_URL_IDENTIFIERS_TASK: &str = "canonicalize_entry_url_identifiers";
        const REPAIR_IMPLICIT_PODCASTS_TASK: &str = "repair_implicit_podcast_misclassifications_v1";
        const DECOUPLE_RSS_AUDIO_ENTRIES_TASK: &str = "decouple_rss_audio_entries_v1";
        const BACKFILL_URL_MATCH_KEYS_TASK: &str = "backfill_url_match_keys_v1";
        const SCRUB_BOARD_SUBMITTER_CREATORS_TASK: &str = "scrub_board_submitter_creators_v1";

        self.run_maintenance_task_once(CANONICALIZE_URL_IDENTIFIERS_TASK, async {
            self.canonicalize_entry_url_identifiers().await
        })
        .await;
        self.run_maintenance_task_once(REPAIR_IMPLICIT_PODCASTS_TASK, async {
            self.repair_implicit_podcast_misclassifications().await
        })
        .await;
        self.run_maintenance_task_once(DECOUPLE_RSS_AUDIO_ENTRIES_TASK, async {
            self.decouple_rss_audio_entries().await
        })
        .await;
        self.run_maintenance_task_once(BACKFILL_URL_MATCH_KEYS_TASK, async {
            self.backfill_url_match_keys().await
        })
        .await;
        self.run_maintenance_task_once(SCRUB_BOARD_SUBMITTER_CREATORS_TASK, async {
            self.scrub_board_submitter_creators().await
        })
        .await;
    }

    /// Clears legacy board-submitter usernames (e.g. HN `by`) that older versions copied into
    /// `entries.creators_json` on external board articles, bumping HLC so peers replicate the fix.
    pub(super) async fn scrub_board_submitter_creators(&self) -> Result<()> {
        let mut tx = begin_write(&self.pool, &self.write_lock).await?;
        let now = crate::util::clock::now_utc();
        let rows: Vec<(String, String, String, String)> = sqlx::query_as(
            "SELECT DISTINCT e.id, e.creators_json, e.metadata_json, b.author
             FROM entries e
             JOIN board_items b
               ON (e.url = b.url OR (e.url_match_key IS NOT NULL AND e.url_match_key = b.url_match_key))
             WHERE e.merged_into_id IS NULL
               AND e.creators_json != '[]'
               AND b.author IS NOT NULL
               AND TRIM(b.author) != ''
               AND (b.discussion_url IS NULL OR b.discussion_url != b.url)",
        )
        .fetch_all(tx.conn())
        .await?;

        let mut scrubbed_ids: HashSet<String> = HashSet::new();
        for (entry_id, creators_json, metadata_json, submitter) in rows {
            if scrubbed_ids.contains(&entry_id)
                || roche_core::crdt::is_entry_user_edited(&metadata_json)
                || !boards::creators_json_matches_submitter(&creators_json, &submitter)
            {
                continue;
            }
            let hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries
                 SET creators_json = '[]',
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(now)
            .bind(&hlc)
            .bind(&entry_id)
            .execute(tx.conn())
            .await?;
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::Entry,
                &entry_id,
                ActivityAction::Update,
                now,
            )
            .await?;
            scrubbed_ids.insert(entry_id);
        }
        tx.commit().await?;
        Ok(())
    }

    pub(super) async fn decouple_rss_audio_entries(&self) -> Result<()> {
        let mut tx = begin_write(&self.pool, &self.write_lock).await?;
        let now = crate::util::clock::now_utc();
        let rows: Vec<(String, EntryKind, ContentType, Option<String>)> = sqlx::query_as(
            "SELECT e.id, e.kind, ec.content_type, e.url
             FROM entries e
             JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.merged_into_id IS NULL
               AND (e.kind = 'podcast_episode' OR ec.content_type = 'audio')
               AND EXISTS (
                   SELECT 1 FROM collection_entries ce_f
                   JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                   WHERE ce_f.entry_id = e.id
               )
               AND NOT EXISTS (
                   SELECT 1 FROM collection_entries ce_p
                   JOIN feed_sources fs_p ON fs_p.collection_id = ce_p.collection_id
                   WHERE ce_p.entry_id = e.id AND fs_p.source_type = 'podcast'
               )",
        )
        .fetch_all(tx.conn())
        .await?;

        feeds::reclassify_rss_audio_rows_in_tx(&mut tx, rows, now).await?;
        tx.commit().await?;
        Ok(())
    }

    pub(super) async fn repair_implicit_podcast_misclassifications(&self) -> Result<()> {
        let mut tx = begin_write(&self.pool, &self.write_lock).await?;
        let now = crate::util::clock::now_utc();
        let deleted_media_entry_ids =
            Self::delete_bogus_webpage_audio_enclosures_in_tx(&mut tx).await?;
        let reverted_entry_ids = Self::revert_orphan_audio_entries_in_tx(&mut tx, now).await?;
        for entry_id in deleted_media_entry_ids.difference(&reverted_entry_ids) {
            entries_core::touch_entry_with_hlc_in_tx(&mut tx, entry_id, now).await?;
        }
        Self::revert_majority_non_audio_podcast_feeds_in_tx(&mut tx, now).await?;
        tx.commit().await?;
        Ok(())
    }

    async fn delete_bogus_webpage_audio_enclosures_in_tx(
        tx: &mut WriteTx<'_>,
    ) -> Result<HashSet<String>> {
        let audio_media_rows: Vec<(String, String, String, String)> = sqlx::query_as(
            "SELECT em.id, em.entry_id, em.remote_url, e.url
             FROM entry_media em
             JOIN entries e ON e.id = em.entry_id
             WHERE em.media_type = 'audio'
               AND em.local_path IS NULL
               AND (em.duration IS NULL OR em.duration <= 0)
               AND em.remote_url IS NOT NULL
               AND e.url IS NOT NULL",
        )
        .fetch_all(tx.conn())
        .await?;

        let mut affected_entries = HashSet::new();
        for (media_id, entry_id, remote_url, entry_url) in audio_media_rows {
            let same_url =
                sync::canonicalize_sync_url(&remote_url) == sync::canonicalize_sync_url(&entry_url);
            let is_direct_audio = url::Url::parse(remote_url.trim())
                .is_ok_and(|parsed| crate::util::media_urls::is_direct_audio_url(&parsed));
            if same_url && !is_direct_audio {
                sqlx::query("DELETE FROM entry_media WHERE id = ?")
                    .bind(&media_id)
                    .execute(tx.conn())
                    .await?;
                affected_entries.insert(entry_id);
            }
        }
        Ok(affected_entries)
    }

    async fn revert_orphan_audio_entries_in_tx(
        tx: &mut WriteTx<'_>,
        now: DateTime<Utc>,
    ) -> Result<HashSet<String>> {
        let orphan_audio_entries: Vec<(String, EntryKind, Option<String>)> = sqlx::query_as(
            "SELECT e.id, e.kind, e.url
             FROM entries e
             JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.merged_into_id IS NULL
               AND ec.content_type = 'audio'
               AND NOT EXISTS (
                   SELECT 1 FROM entry_media em
                   WHERE em.entry_id = e.id
                     AND em.media_type = 'audio'
                     AND (em.remote_url IS NOT NULL OR em.local_path IS NOT NULL)
               )",
        )
        .fetch_all(tx.conn())
        .await?;

        let mut reverted_entries = HashSet::new();
        for (entry_id, existing_kind, entry_url) in orphan_audio_entries {
            let has_video_enclosure: bool = sqlx::query_scalar::<_, i64>(
                "SELECT 1 FROM entry_media
                 WHERE entry_id = ?
                   AND media_type = 'video'
                   AND id LIKE 'enclosure:%'
                   AND (remote_url IS NOT NULL OR local_path IS NOT NULL)
                 LIMIT 1",
            )
            .bind(&entry_id)
            .fetch_optional(tx.conn())
            .await?
            .is_some();

            let (reclassified_ct, target_kind) = if has_video_enclosure {
                let kind = if existing_kind == EntryKind::PodcastEpisode {
                    EntryKind::PodcastEpisode
                } else {
                    existing_kind
                };
                (ContentType::Video, kind)
            } else {
                let ct = entry_url
                    .as_deref()
                    .and_then(|raw| url::Url::parse(raw.trim()).ok())
                    .map_or(ContentType::Article, |parsed| {
                        roche_core::classify::classify_url(&parsed)
                    });
                if ct == ContentType::Audio {
                    continue;
                }
                let kind = if existing_kind == EntryKind::PodcastEpisode {
                    EntryKind::from_content_type(ct)
                } else {
                    existing_kind
                };
                (ct, kind)
            };
            sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                .bind(reclassified_ct)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
            sqlx::query(
                "DELETE FROM entry_media
                 WHERE entry_id = ?
                   AND media_type = 'audio'
                   AND remote_url IS NULL
                   AND local_path IS NULL",
            )
            .bind(&entry_id)
            .execute(tx.conn())
            .await?;
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(target_kind)
                .bind(now)
                .bind(&entry_hlc)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
            reverted_entries.insert(entry_id);
        }
        Ok(reverted_entries)
    }

    async fn revert_majority_non_audio_podcast_feeds_in_tx(
        tx: &mut WriteTx<'_>,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let podcast_feeds: Vec<(String, FeedType, EntryKind)> = sqlx::query_as(
            "SELECT fs.collection_id, fs.source_type, e.kind
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE e.merged_into_id IS NULL
               AND (fs.source_type = 'podcast' OR e.kind = 'podcast')",
        )
        .fetch_all(tx.conn())
        .await?;

        for (feed_id, source_type, entry_kind) in podcast_feeds {
            let majority_non_audio = if source_type == FeedType::Podcast {
                let (total_items, audio_items): (i64, i64) = sqlx::query_as(
                    "SELECT COUNT(*),
                            COALESCE(SUM(CASE
                                WHEN ec.content_type = 'audio'
                                  OR EXISTS (
                                      SELECT 1 FROM entry_media em
                                      WHERE em.entry_id = ie.id
                                        AND (
                                            em.media_type = 'audio'
                                            OR (em.media_type = 'video' AND em.id LIKE 'enclosure:%')
                                        )
                                        AND (em.remote_url IS NOT NULL OR em.local_path IS NOT NULL)
                                  )
                                THEN 1 ELSE 0 END), 0)
                     FROM collection_entries ce
                     JOIN entries ie ON ie.id = ce.entry_id
                     JOIN entry_content ec ON ec.entry_id = ie.id
                     WHERE ce.collection_id = ?
                       AND ie.merged_into_id IS NULL",
                )
                .bind(&feed_id)
                .fetch_one(tx.conn())
                .await?;
                total_items > 0 && audio_items * 2 < total_items
            } else {
                false
            };

            let target_source_type = if majority_non_audio { FeedType::Rss } else { source_type };
            let expected_kind = feeds::entry_kind_for_feed_type(target_source_type);
            if target_source_type != source_type {
                let fs_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "UPDATE feed_sources SET source_type = ?, hlc = ? WHERE collection_id = ?",
                )
                .bind(target_source_type)
                .bind(&fs_hlc)
                .bind(&feed_id)
                .execute(tx.conn())
                .await?;
            }
            if entry_kind != expected_kind {
                let entry_hlc = tx.next_hlc().await?;
                sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
                    .bind(expected_kind)
                    .bind(now)
                    .bind(&entry_hlc)
                    .bind(&feed_id)
                    .execute(tx.conn())
                    .await?;
            }
        }
        Ok(())
    }

    async fn canonicalize_entry_url_identifiers(&self) -> Result<()> {
        let entry_urls = sqlx::query!(
            "SELECT id, url AS \"url!: String\" FROM entries
             WHERE url IS NOT NULL AND TRIM(url) != '' AND merged_into_id IS NULL",
        )
        .fetch_all(&self.pool)
        .await?;

        let feed_urls = sqlx::query!(
            "SELECT collection_id, feed_url FROM feed_sources WHERE TRIM(feed_url) != ''",
        )
        .fetch_all(&self.pool)
        .await?;

        let mut tx = begin_write(&self.pool, &self.write_lock).await?;
        for row in entry_urls {
            let entry_id = row.id;
            let raw_url = row.url;
            let canon = sync::canonicalize_sync_url(&raw_url);
            if canon.is_empty() {
                continue;
            }
            let legacy_lower = raw_url.trim().to_lowercase();
            if legacy_lower != canon {
                sqlx::query!(
                    "DELETE FROM entry_identifiers
                     WHERE entry_id = ? AND scheme = 'url' AND value = ?",
                    entry_id,
                    legacy_lower,
                )
                .execute(tx.conn())
                .await?;
            }
            sqlx::query!(
                "INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id)
                 VALUES ('url', ?, ?)",
                canon,
                entry_id,
            )
            .execute(tx.conn())
            .await?;
        }

        for row in feed_urls {
            let collection_id = row.collection_id;
            let raw_feed_url = row.feed_url;
            let canon = sync::canonicalize_sync_url(&raw_feed_url);
            if canon.is_empty() {
                continue;
            }
            let legacy_lower = raw_feed_url.trim().to_lowercase();
            if legacy_lower != canon {
                sqlx::query!(
                    "DELETE FROM entry_identifiers
                     WHERE entry_id = ? AND scheme = 'feed_url' AND value = ?",
                    collection_id,
                    legacy_lower,
                )
                .execute(tx.conn())
                .await?;
            }
            sqlx::query!(
                "INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id)
                 VALUES ('feed_url', ?, ?)",
                canon,
                collection_id,
            )
            .execute(tx.conn())
            .await?;
        }

        tx.commit().await?;
        Ok(())
    }

    async fn backfill_url_match_keys(&self) -> Result<()> {
        let entry_rows: Vec<(String, String)> = sqlx::query_as(
            "SELECT id, url FROM entries
             WHERE url IS NOT NULL AND TRIM(url) != '' AND url_match_key IS NULL",
        )
        .fetch_all(&self.pool)
        .await?;

        let board_rows: Vec<(String, String, String)> = sqlx::query_as(
            "SELECT board_id, external_id, url FROM board_items
             WHERE TRIM(url) != '' AND url_match_key IS NULL",
        )
        .fetch_all(&self.pool)
        .await?;

        if entry_rows.is_empty() && board_rows.is_empty() {
            return Ok(());
        }

        let mut tx = begin_write(&self.pool, &self.write_lock).await?;
        for (entry_id, raw_url) in entry_rows {
            if let Some(key) = roche_core::identity::canonicalize_url_match_key(&raw_url) {
                sqlx::query("UPDATE entries SET url_match_key = ? WHERE id = ?")
                    .bind(&key)
                    .bind(&entry_id)
                    .execute(tx.conn())
                    .await?;
            }
        }
        for (board_id, external_id, raw_url) in board_rows {
            if let Some(key) = roche_core::identity::canonicalize_url_match_key(&raw_url) {
                sqlx::query(
                    "UPDATE board_items SET url_match_key = ?
                     WHERE board_id = ? AND external_id = ?",
                )
                .bind(&key)
                .bind(&board_id)
                .bind(&external_id)
                .execute(tx.conn())
                .await?;
            }
        }
        tx.commit().await?;
        Ok(())
    }

    pub(crate) async fn run_maintenance_task_once<Fut, E>(&self, task_name: &str, task: Fut)
    where
        Fut: std::future::Future<Output = std::result::Result<(), E>>,
        E: std::fmt::Display,
    {
        match self.is_maintenance_completed(task_name).await {
            Ok(true) => return,
            Ok(false) => {}
            Err(e) => {
                tracing::warn!(
                    task = task_name,
                    error = %e,
                    "Failed to check maintenance_runs state"
                );
            }
        }

        match task.await {
            Ok(()) => {
                if let Err(e) = self.record_maintenance_completed(task_name).await {
                    tracing::warn!(
                        task = task_name,
                        error = %e,
                        "Failed to record completed maintenance task"
                    );
                }
            }
            Err(e) => {
                tracing::warn!(task = task_name, error = %e, "Startup maintenance task failed");
            }
        }
    }

    async fn is_maintenance_completed(&self, task_name: &str) -> Result<bool> {
        let found = sqlx::query_scalar!(
            "SELECT 1 AS \"found!: i64\" FROM maintenance_runs WHERE task_name = ? LIMIT 1",
            task_name,
        )
        .fetch_optional(&self.pool)
        .await?;
        Ok(found.is_some())
    }

    async fn record_maintenance_completed(&self, task_name: &str) -> Result<()> {
        let completed_at = crate::util::clock::now_utc().to_rfc3339();
        let mut tx = begin_write(&self.pool, &self.write_lock).await?;
        sqlx::query!(
            "INSERT OR REPLACE INTO maintenance_runs (task_name, completed_at) VALUES (?, ?)",
            task_name,
            completed_at,
        )
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(())
    }
}

/// Deduplicates case-variant legacy `tags` (e.g. `"Systems"` + `"systems"`) on pre-v010 databases
/// before `010_unified_entries_model.sql` migrates `tags` into `collection_specs(slug = 'tag:' || LOWER(TRIM(name)))`,
/// preserving the committed `010` migration checksum while preventing `UNIQUE` slug crashes.
pub async fn prepare_pre_v010_schema_if_needed(pool: &SqlitePool) -> Result<()> {
    let has_legacy_tags = sqlx::query_scalar!(
        "SELECT 1 AS \"found!: i64\" FROM sqlite_master WHERE type = 'table' AND name = 'tags' LIMIT 1",
    )
    .fetch_optional(pool)
    .await?;
    if has_legacy_tags.is_none() {
        return Ok(());
    }

    let raw_tags: Vec<(String, String)> =
        sqlx::query_as("SELECT id, name FROM tags ORDER BY created_at ASC, id ASC")
            .fetch_all(pool)
            .await?;
    if raw_tags.len() < 2 {
        return Ok(());
    }

    let mut groups: BTreeMap<String, Vec<(String, String)>> = BTreeMap::new();
    for (id, name) in raw_tags {
        let key = name.trim().to_lowercase();
        groups.entry(key).or_default().push((id, name));
    }

    let has_duplicates = groups.values().any(|g| g.len() > 1);
    if !has_duplicates {
        return Ok(());
    }

    let startup_lock = WriteLock::new();
    let mut tx = begin_write(pool, &startup_lock).await?;
    for (_, mut group) in groups {
        if group.len() < 2 {
            continue;
        }
        // Prefer deterministic tag ID if one of the rows already uses it; otherwise keep earliest.
        group.sort_by_key(|(id, name)| usize::from(id != &sync::deterministic_tag_id(name)));
        let survivor_id = &group[0].0;
        for (dup_id, _) in &group[1..] {
            sqlx::query(
                "INSERT OR IGNORE INTO item_tags (item_id, tag_id)
                 SELECT item_id, ? FROM item_tags WHERE tag_id = ?",
            )
            .bind(survivor_id)
            .bind(dup_id)
            .execute(tx.conn())
            .await?;
            sqlx::query("DELETE FROM item_tags WHERE tag_id = ?")
                .bind(dup_id)
                .execute(tx.conn())
                .await?;
            sqlx::query("DELETE FROM tags WHERE id = ?").bind(dup_id).execute(tx.conn()).await?;
        }
    }
    tx.commit().await?;
    Ok(())
}

/// Verifies `PRAGMA foreign_key_check` reports zero orphaned foreign-key references after migrations.
pub async fn verify_foreign_key_integrity(pool: &SqlitePool) -> Result<()> {
    let violations: Vec<(String, Option<i64>, String, i64)> =
        sqlx::query_as("PRAGMA foreign_key_check").fetch_all(pool).await?;
    if !violations.is_empty() {
        anyhow::bail!(
            "SQLite foreign_key_check failed with {} violation(s): {:?}",
            violations.len(),
            violations.first()
        );
    }
    Ok(())
}

/// Verifies `entries_fts` integrity against `entries` + `entry_content` and rebuilds the FTS5 index when needed.
///
/// Rebuilds automatically if implicit `rowid` compaction (e.g. from an external SQLite `VACUUM`
/// or dump/restore) or b-tree corruption desynchronized it.
#[cfg(test)]
pub async fn verify_and_heal_fts_index(pool: &SqlitePool) -> Result<bool> {
    let lock = WriteLock::new();
    verify_and_heal_fts_index_with_lock(pool, &lock).await
}

pub(super) async fn verify_and_heal_fts_index_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<bool> {
    let btree_ok = sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('integrity-check')")
        .execute(pool)
        .await
        .is_ok();

    let desynced = if btree_ok {
        sqlx::query_scalar!(
            "SELECT (EXISTS (
                 SELECT 1 FROM entries e
                 LEFT JOIN entries_fts f ON f.rowid = e.rowid AND f.entry_id = e.id
                 WHERE e.merged_into_id IS NULL AND f.rowid IS NULL
             ) OR (
                 (SELECT COUNT(*) FROM entries_fts) !=
                 (SELECT COUNT(*) FROM entries WHERE merged_into_id IS NULL)
             )) AS \"mismatch!: bool\"",
        )
        .fetch_one(pool)
        .await?
    } else {
        true
    };

    if !desynced {
        return Ok(false);
    }

    tracing::warn!(
        "entries_fts integrity/rowid check failed (likely after external VACUUM); rebuilding FTS5 index"
    );
    let mut tx = begin_write(pool, write_lock).await?;
    sqlx::query!("DELETE FROM entries_fts").execute(tx.conn()).await?;
    sqlx::query!(
        "INSERT INTO entries_fts (rowid, entry_id, title, creators, summary, content_html)
         SELECT e.rowid, e.id, e.title, e.creators_json, COALESCE(e.summary, ''), COALESCE(ec.content_html, '')
         FROM entries e
         LEFT JOIN entry_content ec ON ec.entry_id = e.id
         WHERE e.merged_into_id IS NULL",
    )
    .execute(tx.conn())
    .await?;
    tx.commit().await?;
    Ok(true)
}
