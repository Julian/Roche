use std::fmt;

use serde::{Deserialize, Serialize};
use sqlx::SqlitePool;

use super::{DbResult as Result, WriteLock};

/// Internal database row for a paired `SmartTube` / `YouTube` Lounge TV device.
///
/// Never serialized directly to HTTP API responses; convert to [`TvDeviceSummary`] before
/// returning over the wire.
#[derive(Clone, sqlx::FromRow)]
pub struct TvDeviceRow {
    pub id: String,
    pub name: String,
    pub screen_id: String,
    pub lounge_token: String,
    pub token_expires_at: i64,
    pub created_at: String,
    pub updated_at: String,
}

impl fmt::Debug for TvDeviceRow {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("TvDeviceRow")
            .field("id", &self.id)
            .field("name", &self.name)
            .field("screen_id", &self.screen_id)
            .field("lounge_token", &"[REDACTED]")
            .field("token_expires_at", &self.token_expires_at)
            .field("created_at", &self.created_at)
            .field("updated_at", &self.updated_at)
            .finish()
    }
}

impl TvDeviceRow {
    #[must_use]
    pub fn into_summary(self) -> TvDeviceSummary {
        TvDeviceSummary {
            id: self.id,
            name: self.name,
            screen_id: self.screen_id,
            created_at: self.created_at,
            updated_at: self.updated_at,
        }
    }
}

/// Public API projection of a paired TV device (intentionally excludes `lounge_token`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "TvDevice"))]
pub struct TvDeviceSummary {
    pub id: String,
    pub name: String,
    pub screen_id: String,
    pub created_at: String,
    pub updated_at: String,
}

pub struct TvDeviceRepo<'a> {
    pool: &'a SqlitePool,
    write_lock: &'a WriteLock,
}

impl<'a> TvDeviceRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    pub async fn list(&self) -> Result<Vec<TvDeviceSummary>> {
        let rows = sqlx::query_as::<_, TvDeviceSummary>(
            "SELECT id, name, screen_id, created_at, updated_at
             FROM tv_devices
             ORDER BY created_at ASC, id ASC",
        )
        .fetch_all(self.pool)
        .await?;
        Ok(rows)
    }

    pub async fn get(&self, id: &str) -> Result<Option<TvDeviceRow>> {
        let row = sqlx::query_as::<_, TvDeviceRow>(
            "SELECT id, name, screen_id, lounge_token, token_expires_at, created_at, updated_at
             FROM tv_devices
             WHERE id = ?",
        )
        .bind(id)
        .fetch_optional(self.pool)
        .await?;
        Ok(row)
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn upsert_paired(
        &self,
        id: &str,
        custom_name: Option<&str>,
        fallback_name: &str,
        screen_id: &str,
        lounge_token: &str,
        token_expires_at: i64,
        now: &str,
    ) -> Result<TvDeviceRow> {
        let initial_name = custom_name.unwrap_or(fallback_name);
        let _write_guard = self.write_lock.acquire().await?;
        let row = sqlx::query_as::<_, TvDeviceRow>(
            "INSERT INTO tv_devices
                 (id, name, screen_id, lounge_token, token_expires_at, created_at, updated_at)
             VALUES (?, ?, ?, ?, ?, ?, ?)
             ON CONFLICT(screen_id) DO UPDATE SET
                 name = COALESCE(?, tv_devices.name),
                 lounge_token = excluded.lounge_token,
                 token_expires_at = excluded.token_expires_at,
                 updated_at = excluded.updated_at
             RETURNING id, name, screen_id, lounge_token, token_expires_at, created_at, updated_at",
        )
        .bind(id)
        .bind(initial_name)
        .bind(screen_id)
        .bind(lounge_token)
        .bind(token_expires_at)
        .bind(now)
        .bind(now)
        .bind(custom_name)
        .fetch_one(self.pool)
        .await?;
        Ok(row)
    }

    pub async fn update_token(
        &self,
        id: &str,
        lounge_token: &str,
        token_expires_at: i64,
        now: &str,
    ) -> Result<()> {
        let _write_guard = self.write_lock.acquire().await?;
        sqlx::query(
            "UPDATE tv_devices
             SET lounge_token = ?, token_expires_at = ?, updated_at = ?
             WHERE id = ?",
        )
        .bind(lounge_token)
        .bind(token_expires_at)
        .bind(now)
        .bind(id)
        .execute(self.pool)
        .await?;
        Ok(())
    }

    pub async fn delete(&self, id: &str) -> Result<bool> {
        let _write_guard = self.write_lock.acquire().await?;
        let result =
            sqlx::query("DELETE FROM tv_devices WHERE id = ?").bind(id).execute(self.pool).await?;
        Ok(result.rows_affected() > 0)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use crate::db::Db;

    #[tokio::test]
    async fn test_tv_device_repo_crud_and_redaction() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.tv_devices();

        assert_eq!(repo.list().await.unwrap().len(), 0);
        assert!(repo.get("missing").await.unwrap().is_none());

        let paired = repo
            .upsert_paired(
                "tv-1",
                Some("Living Room TV"),
                "SmartTube TV",
                "screen-abc",
                "secret-lounge-token-1",
                1_800_000_000_000,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();
        assert_eq!(paired.id, "tv-1");
        assert_eq!(paired.name, "Living Room TV");
        assert_eq!(paired.screen_id, "screen-abc");
        assert_eq!(paired.lounge_token, "secret-lounge-token-1");
        assert_eq!(paired.token_expires_at, 1_800_000_000_000);

        // Debug output must redact lounge_token.
        let debug_str = format!("{paired:?}");
        assert!(!debug_str.contains("secret-lounge-token-1"));
        assert!(debug_str.contains("[REDACTED]"));

        // Serialized summary must never contain lounge_token.
        let summary_json = serde_json::to_string(&paired.into_summary()).unwrap();
        assert!(!summary_json.contains("secret-lounge-token-1"));
        assert!(!summary_json.contains("lounge_token"));

        // update_token updates token, expiration, and updated_at.
        repo.update_token(
            "tv-1",
            "secret-lounge-token-3",
            2_000_000_000_000,
            "2026-12-06T02:00:00Z",
        )
        .await
        .unwrap();
        let fetched = repo.get("tv-1").await.unwrap().unwrap();
        assert_eq!(fetched.lounge_token, "secret-lounge-token-3");
        assert_eq!(fetched.token_expires_at, 2_000_000_000_000);
        assert_eq!(fetched.updated_at, "2026-12-06T02:00:00Z");

        let listed = repo.list().await.unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].id, "tv-1");
        assert_eq!(listed[0].name, "Living Room TV");
        assert_eq!(listed[0].screen_id, "screen-abc");

        assert!(repo.delete("tv-1").await.unwrap());
        assert!(!repo.delete("tv-1").await.unwrap());
        assert_eq!(repo.list().await.unwrap().len(), 0);
    }

    #[tokio::test]
    async fn test_tv_device_repo_upsert_preserves_custom_name_and_enforces_checks() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.tv_devices();

        let initial = repo
            .upsert_paired(
                "tv-1",
                Some("Living Room TV"),
                "SmartTube TV",
                "screen-abc",
                "secret-lounge-token-1",
                1_800_000_000_000,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();
        assert_eq!(initial.name, "Living Room TV");

        // Re-pairing the same screen_id without custom_name preserves existing custom name, id, and created_at.
        let preserved = repo
            .upsert_paired(
                "tv-2-ignored",
                None,
                "SmartTube Default",
                "screen-abc",
                "secret-lounge-token-1b",
                1_850_000_000_000,
                "2026-12-06T00:30:00Z",
            )
            .await
            .unwrap();
        assert_eq!(preserved.id, "tv-1");
        assert_eq!(preserved.name, "Living Room TV");
        assert_eq!(preserved.lounge_token, "secret-lounge-token-1b");
        assert_eq!(preserved.created_at, "2026-12-06T00:00:00Z");

        // Re-pairing the same screen_id with an explicit custom_name updates the name while keeping id/created_at.
        let repaired = repo
            .upsert_paired(
                "tv-3-ignored",
                Some("Basement TV"),
                "SmartTube TV",
                "screen-abc",
                "secret-lounge-token-2",
                1_900_000_000_000,
                "2026-12-06T01:00:00Z",
            )
            .await
            .unwrap();
        assert_eq!(repaired.id, "tv-1");
        assert_eq!(repaired.name, "Basement TV");
        assert_eq!(repaired.lounge_token, "secret-lounge-token-2");
        assert_eq!(repaired.created_at, "2026-12-06T00:00:00Z");
        assert_eq!(repaired.updated_at, "2026-12-06T01:00:00Z");

        // CHECK constraints reject blank names and negative token_expires_at.
        assert!(
            repo.upsert_paired(
                "tv-bad-name",
                Some("   "),
                "   ",
                "screen-bad-1",
                "tok",
                0,
                "2026-12-06T01:00:00Z",
            )
            .await
            .is_err()
        );
        assert!(
            repo.upsert_paired(
                "tv-bad-exp",
                Some("TV"),
                "TV",
                "screen-bad-2",
                "tok",
                -1,
                "2026-12-06T01:00:00Z",
            )
            .await
            .is_err()
        );
    }
}
