use anyhow::Result;
use sqlx::SqlitePool;

use super::{WriteLock, begin_write};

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
