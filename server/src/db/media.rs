use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use sqlx::{SqliteConnection, SqlitePool};
use uuid::Uuid;

use super::{
    ActivityAction, ActivityEntityType, DbResult as Result, MediaType, SyncRepo, WriteLock,
    entries_core,
    sync::{
        deterministic_enclosure_media_id, deterministic_entity_uuid,
        deterministic_video_enclosure_media_id,
    },
};
use crate::util::clock::now_utc;

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
#[allow(clippy::struct_field_names)]
pub struct Media {
    pub id: String,
    pub item_id: String,
    pub media_type: MediaType,
    #[serde(default, skip_serializing)]
    pub path: String,
    pub file_size: Option<i64>,
    pub duration: Option<i64>,
}

pub struct MediaRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
}

pub struct NewMediaSpec<'a> {
    pub media_type: MediaType,
    pub path: &'a str,
    pub file_size: Option<i64>,
    pub duration: Option<i64>,
}

impl<'a> MediaRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    async fn insert_media_row_in_tx(
        tx: &mut SqliteConnection,
        item_id: &str,
        spec: &NewMediaSpec<'_>,
        now: DateTime<Utc>,
    ) -> Result<Media> {
        if let Some(existing_id) = sqlx::query_scalar::<_, String>(
            "SELECT id FROM entry_media WHERE entry_id = ? AND local_path = ? LIMIT 1",
        )
        .bind(item_id)
        .bind(spec.path)
        .fetch_optional(&mut *tx)
        .await?
        {
            sqlx::query(
                "UPDATE entry_media
                 SET media_type = ?, file_size = ?, duration = ?
                 WHERE id = ?",
            )
            .bind(spec.media_type)
            .bind(spec.file_size)
            .bind(spec.duration)
            .bind(&existing_id)
            .execute(&mut *tx)
            .await?;

            SyncRepo::record_activity(
                tx,
                ActivityEntityType::Media,
                &existing_id,
                ActivityAction::Update,
                now,
            )
            .await?;

            return Ok(Media {
                id: existing_id,
                item_id: item_id.to_owned(),
                media_type: spec.media_type,
                path: spec.path.to_owned(),
                file_size: spec.file_size,
                duration: spec.duration,
            });
        }

        let id = Uuid::new_v4().to_string();
        sqlx::query!(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, local_path, file_size, duration, created_at)
             VALUES (?, ?, ?, NULL, ?, ?, ?, ?)",
            id,
            item_id,
            spec.media_type as _,
            spec.path,
            spec.file_size,
            spec.duration,
            now as _,
        )
        .execute(&mut *tx)
        .await?;

        SyncRepo::record_activity(tx, ActivityEntityType::Media, &id, ActivityAction::Create, now)
            .await?;

        Ok(Media {
            id,
            item_id: item_id.to_owned(),
            media_type: spec.media_type,
            path: spec.path.to_owned(),
            file_size: spec.file_size,
            duration: spec.duration,
        })
    }

    pub async fn create_batch(
        &self,
        item_id: &str,
        specs: &[NewMediaSpec<'_>],
    ) -> Result<Vec<Media>> {
        if specs.is_empty() {
            return Ok(Vec::new());
        }
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let mut out = Vec::with_capacity(specs.len());

        for spec in specs {
            out.push(Self::insert_media_row_in_tx(tx.conn(), item_id, spec, now).await?);
        }

        tx.commit().await?;
        Ok(out)
    }

    #[allow(clippy::too_many_arguments)]
    async fn upsert_enclosure_media_in_tx(
        conn: &mut SqliteConnection,
        enc_id: &str,
        entry_id: &str,
        media_type: MediaType,
        remote_url: Option<&str>,
        file_size: Option<i64>,
        duration: Option<i64>,
        created_at: DateTime<Utc>,
        overwrite: bool,
    ) -> std::result::Result<(), sqlx::Error> {
        let clean_url = remote_url.map(str::trim).filter(|s| !s.is_empty());
        let clean_size = file_size.filter(|&s| s > 0);
        let clean_dur = duration.filter(|&d| d > 0);
        if clean_url.is_none() && clean_size.is_none() && clean_dur.is_none() {
            return Ok(());
        }
        let sql = if overwrite {
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, local_path, file_size, duration, created_at)
             VALUES (?, ?, ?, ?, NULL, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                 remote_url = COALESCE(excluded.remote_url, entry_media.remote_url),
                 file_size = COALESCE(excluded.file_size, entry_media.file_size),
                 duration = COALESCE(excluded.duration, entry_media.duration)"
        } else {
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, local_path, file_size, duration, created_at)
             VALUES (?, ?, ?, ?, NULL, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                 remote_url = COALESCE(entry_media.remote_url, excluded.remote_url),
                 file_size = COALESCE(entry_media.file_size, excluded.file_size),
                 duration = COALESCE(entry_media.duration, excluded.duration)"
        };
        sqlx::query(sql)
            .bind(enc_id)
            .bind(entry_id)
            .bind(media_type)
            .bind(clean_url)
            .bind(clean_size)
            .bind(clean_dur)
            .bind(created_at)
            .execute(&mut *conn)
            .await?;
        Ok(())
    }

    pub(crate) async fn upsert_audio_enclosure_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        audio_url: Option<&str>,
        duration: Option<i64>,
        created_at: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        Self::upsert_audio_enclosure_with_size_in_tx(
            conn, entry_id, audio_url, None, duration, created_at,
        )
        .await
    }

    pub(crate) async fn upsert_audio_enclosure_with_size_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        audio_url: Option<&str>,
        file_size: Option<i64>,
        duration: Option<i64>,
        created_at: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let enc_id = deterministic_enclosure_media_id(entry_id);
        Self::upsert_enclosure_media_in_tx(
            conn,
            &enc_id,
            entry_id,
            MediaType::Audio,
            audio_url,
            file_size,
            duration,
            created_at,
            false,
        )
        .await
    }

    pub(crate) async fn upsert_audio_enclosure_overwrite_with_size_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        audio_url: Option<&str>,
        file_size: Option<i64>,
        duration: Option<i64>,
        created_at: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let enc_id = deterministic_enclosure_media_id(entry_id);
        Self::upsert_enclosure_media_in_tx(
            conn,
            &enc_id,
            entry_id,
            MediaType::Audio,
            audio_url,
            file_size,
            duration,
            created_at,
            true,
        )
        .await
    }

    pub(crate) async fn upsert_video_enclosure_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        video_url: Option<&str>,
        file_size: Option<i64>,
        duration: Option<i64>,
        created_at: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let enc_id = deterministic_video_enclosure_media_id(entry_id);
        Self::upsert_enclosure_media_in_tx(
            conn,
            &enc_id,
            entry_id,
            MediaType::Video,
            video_url,
            file_size,
            duration,
            created_at,
            false,
        )
        .await
    }

    pub(crate) async fn upsert_video_enclosure_overwrite_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        video_url: Option<&str>,
        file_size: Option<i64>,
        duration: Option<i64>,
        created_at: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let enc_id = deterministic_video_enclosure_media_id(entry_id);
        Self::upsert_enclosure_media_in_tx(
            conn,
            &enc_id,
            entry_id,
            MediaType::Video,
            video_url,
            file_size,
            duration,
            created_at,
            true,
        )
        .await
    }

    pub async fn has_duration(&self, entry_id: &str) -> Result<bool> {
        let found: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM entry_media WHERE entry_id = ? AND duration IS NOT NULL LIMIT 1",
        )
        .bind(entry_id)
        .fetch_optional(self.pool)
        .await?;
        Ok(found.is_some())
    }

    /// Loads the latest non-null media duration per entry ID in a single chunked query,
    /// preferring downloaded local media (`local_path IS NOT NULL`) over remote metadata rows.
    pub async fn durations_for_entries(
        &self,
        entry_ids: &[String],
    ) -> Result<HashMap<String, i64>> {
        if entry_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut unique_ids: Vec<&str> = Vec::with_capacity(entry_ids.len());
        let mut seen = HashSet::with_capacity(entry_ids.len());
        for id in entry_ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed) {
                unique_ids.push(trimmed);
            }
        }
        if unique_ids.is_empty() {
            return Ok(HashMap::new());
        }

        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String, i64)> = crate::db::query_util::fetch_chunked_by_ids(
            &mut conn,
            &unique_ids,
            "SELECT entry_id, duration
             FROM entry_media
             WHERE entry_id IN (",
            ") AND duration IS NOT NULL
             ORDER BY entry_id ASC,
                      CASE WHEN local_path IS NOT NULL THEN 0 ELSE 1 END ASC,
                      created_at DESC",
        )
        .await?;
        let mut out = HashMap::with_capacity(rows.len());
        for (entry_id, duration) in rows {
            out.entry(entry_id).or_insert(duration);
        }
        Ok(out)
    }

    pub(crate) async fn upsert_video_metadata_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        source_url: Option<&str>,
        duration: i64,
        created_at: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        if duration <= 0 {
            return Ok(());
        }
        let clean_url = source_url.map(str::trim).filter(|s| !s.is_empty());
        let media_id = deterministic_entity_uuid("video_meta", entry_id);
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, local_path, file_size, duration, created_at)
             VALUES (?, ?, 'video', ?, NULL, NULL, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                 remote_url = COALESCE(excluded.remote_url, entry_media.remote_url),
                 duration = COALESCE(excluded.duration, entry_media.duration)",
        )
        .bind(&media_id)
        .bind(entry_id)
        .bind(clean_url)
        .bind(duration)
        .bind(created_at)
        .execute(&mut *conn)
        .await?;
        Ok(())
    }

    pub async fn upsert_video_metadata(
        &self,
        entry_id: &str,
        source_url: Option<&str>,
        duration: i64,
    ) -> Result<()> {
        if duration <= 0 {
            return Ok(());
        }
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        Self::upsert_video_metadata_in_tx(tx.conn(), entry_id, source_url, duration, now).await?;
        entries_core::touch_entry_sync_seq_in_tx(tx.conn(), entry_id, now).await?;
        tx.commit().await?;
        Ok(())
    }

    pub async fn create(
        &self,
        item_id: &str,
        media_type: MediaType,
        path: &str,
        file_size: Option<i64>,
        duration: Option<i64>,
    ) -> Result<Media> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let media = Self::insert_media_row_in_tx(
            tx.conn(),
            item_id,
            &NewMediaSpec { media_type, path, file_size, duration },
            now,
        )
        .await?;
        tx.commit().await?;
        Ok(media)
    }

    pub async fn get(&self, id: &str) -> Result<Option<Media>> {
        Ok(sqlx::query_as!(
            Media,
            "SELECT m.id,
                    m.entry_id AS item_id,
                    m.media_type AS \"media_type: MediaType\",
                    m.local_path AS \"path!: String\",
                    m.file_size,
                    m.duration
             FROM entry_media m
             WHERE m.local_path IS NOT NULL AND m.id = ?",
            id,
        )
        .fetch_optional(self.pool)
        .await?)
    }

    pub async fn list_for_item(&self, item_id: &str) -> Result<Vec<Media>> {
        Ok(sqlx::query_as!(
            Media,
            "SELECT m.id,
                    m.entry_id AS item_id,
                    m.media_type AS \"media_type: MediaType\",
                    m.local_path AS \"path!: String\",
                    m.file_size,
                    m.duration
             FROM entry_media m
             WHERE m.local_path IS NOT NULL AND m.entry_id = ?",
            item_id,
        )
        .fetch_all(self.pool)
        .await?)
    }

    /// Lists downloaded media files belonging to items in `feed_id` that will NOT remain readable
    /// after deleting `feed_id` (i.e. items that are neither saved in a `list`/`want` collection
    /// such as `Starred` or `Want to Read`, nor cross-posted in another subscribed feed).
    pub async fn list_exclusively_owned_by_feed(&self, feed_id: &str) -> Result<Vec<Media>> {
        Ok(sqlx::query_as::<_, Media>(
            "SELECT m.id,
                    m.entry_id AS item_id,
                    m.media_type,
                    m.local_path AS path,
                    m.file_size,
                    m.duration
             FROM entry_media m
             WHERE m.local_path IS NOT NULL
               AND EXISTS (
                   SELECT 1 FROM collection_entries ce
                   WHERE ce.entry_id = m.entry_id AND ce.collection_id = ?
               )
               AND NOT EXISTS (
                   SELECT 1 FROM collection_entries ce2
                   LEFT JOIN collection_specs cs2 ON cs2.collection_id = ce2.collection_id
                   WHERE ce2.entry_id = m.entry_id
                     AND ce2.collection_id != ?
                     AND (
                         cs2.collection_role IN ('list', 'want')
                         OR EXISTS (
                             SELECT 1 FROM feed_sources fs2
                             WHERE fs2.collection_id = ce2.collection_id
                         )
                     )
               )",
        )
        .bind(feed_id)
        .bind(feed_id)
        .fetch_all(self.pool)
        .await?)
    }

    async fn delete_local_in_tx(
        tx: &mut SqliteConnection,
        id: &str,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let res =
            sqlx::query!("DELETE FROM entry_media WHERE id = ? AND local_path IS NOT NULL", id,)
                .execute(&mut *tx)
                .await?;
        if res.rows_affected() > 0 {
            SyncRepo::record_activity(
                tx,
                ActivityEntityType::Media,
                id,
                ActivityAction::Delete,
                now,
            )
            .await?;
        }
        Ok(())
    }

    pub async fn delete(&self, id: &str) -> Result<()> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        Self::delete_local_in_tx(tx.conn(), id, now).await?;
        tx.commit().await?;
        Ok(())
    }

    /// Deletes any remaining local media rows for `media_list` in a single write transaction
    /// (recording delete activity for each deleted row) and returns `media_list` so callers
    /// can unlink the corresponding files on disk.
    pub async fn delete_rows_returning(&self, media_list: Vec<Media>) -> Result<Vec<Media>> {
        if media_list.is_empty() {
            return Ok(media_list);
        }
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        for media in &media_list {
            Self::delete_local_in_tx(tx.conn(), &media.id, now).await?;
        }
        tx.commit().await?;
        Ok(media_list)
    }

    pub async fn find_orphaned(&self) -> Result<Vec<Media>> {
        Ok(sqlx::query_as::<_, Media>(
            "SELECT m.id,
                    m.entry_id AS item_id,
                    m.media_type,
                    m.local_path AS path,
                    m.file_size,
                    m.duration
             FROM entry_media m
             WHERE m.local_path IS NOT NULL
               AND (
                   m.entry_id NOT IN (SELECT id FROM entries WHERE merged_into_id IS NULL)
                   OR (
                       NOT EXISTS (
                           SELECT 1 FROM entry_state es
                           WHERE es.entry_id = m.entry_id AND es.inbox_state IN ('unread', 'dismissed')
                       )
                       AND NOT EXISTS (
                           SELECT 1 FROM entry_content ec
                           WHERE ec.entry_id = m.entry_id
                       )
                       AND NOT EXISTS (
                           SELECT 1 FROM collection_entries ce
                           JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                           WHERE ce.entry_id = m.entry_id AND cs.collection_role IN ('list', 'want')
                       )
                   )
               )",
        )
        .fetch_all(self.pool)
        .await?)
    }

    pub async fn list_registered_item_ids(&self) -> Result<std::collections::HashSet<String>> {
        let rows = sqlx::query_scalar!(
            "SELECT DISTINCT entry_id AS \"entry_id!: String\" FROM entry_media WHERE local_path IS NOT NULL",
        )
        .fetch_all(self.pool)
        .await?;
        Ok(rows.into_iter().collect())
    }
}
