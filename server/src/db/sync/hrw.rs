use jiff::SignedDuration;
use roche_core::hrw::{
    DEFAULT_ONLINE_PEER_WEIGHT, MAX_CELLULAR_PEER_WEIGHT, MAX_PEER_WEIGHT, NetworkTier,
    PEER_LEASE_TTL_MINUTES, PeerNode, PollableFeed, SERVER_PEER_ID, bound_peer_weight,
};
use roche_core::{UtcDateTime, time::duration_days};
use sqlx::SqliteConnection;

use super::{SERVER_PEER_DEVICE_NAME, SyncRepo};
use crate::db::{Board, DbResult as Result, Feed};

impl PollableFeed for Board {
    fn url_str(&self) -> &str {
        self.source_url.as_str()
    }

    fn poll_interval_mins(&self) -> i64 {
        self.poll_interval
    }

    fn is_active(&self) -> bool {
        self.is_active
    }

    fn last_polled(&self) -> Option<UtcDateTime> {
        self.last_polled_at
    }

    fn last_polled_by(&self) -> Option<&str> {
        self.last_polled_by.as_deref()
    }

    fn last_error(&self) -> Option<&str> {
        self.last_error.as_deref()
    }

    fn last_error_by(&self) -> Option<&str> {
        self.last_error_by.as_deref()
    }

    fn consecutive_failures(&self) -> i64 {
        self.consecutive_failures
    }
}

impl PollableFeed for Feed {
    fn url_str(&self) -> &str {
        self.url.as_str()
    }

    fn poll_interval_mins(&self) -> i64 {
        self.poll_interval
    }

    fn is_active(&self) -> bool {
        self.is_active
    }

    fn last_polled(&self) -> Option<UtcDateTime> {
        self.last_polled
    }

    fn last_polled_by(&self) -> Option<&str> {
        self.last_polled_by.as_deref()
    }

    fn last_error(&self) -> Option<&str> {
        self.last_error.as_deref()
    }

    fn last_error_by(&self) -> Option<&str> {
        self.last_error_by.as_deref()
    }

    fn consecutive_failures(&self) -> i64 {
        self.consecutive_failures
    }
}

impl SyncRepo<'_> {
    pub async fn get_peer_weight(&self, peer_id: &str) -> Result<Option<f64>> {
        Ok(sqlx::query_scalar("SELECT weight FROM peer_nodes WHERE peer_id = ?")
            .bind(peer_id)
            .fetch_optional(self.pool)
            .await?)
    }

    pub async fn prune_stale_peer_nodes(&self, older_than_days: i64) -> Result<u64> {
        let cutoff =
            crate::util::clock::now_utc().saturating_sub(duration_days(older_than_days.max(1)));
        let _write_guard = self.write_lock.acquire().await?;
        let res = sqlx::query(
            "DELETE FROM peer_nodes
             WHERE peer_id != ?
               AND strftime('%Y-%m-%dT%H:%M:%fZ', last_seen_at)
                 < strftime('%Y-%m-%dT%H:%M:%fZ', ?)",
        )
        .bind(SERVER_PEER_ID)
        .bind(cutoff)
        .execute(self.pool)
        .await?;
        Ok(res.rows_affected())
    }

    pub async fn upsert_peer_node(
        &self,
        peer_id: &str,
        device_name: &str,
        network_tier: NetworkTier,
        weight: f64,
        now: UtcDateTime,
    ) -> Result<()> {
        let clamped_weight = bound_peer_weight(network_tier, Some(weight));
        let _write_guard = self.write_lock.acquire().await?;
        sqlx::query!(
            "INSERT INTO peer_nodes (peer_id, device_name, network_tier, weight, last_seen_at)
             VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(peer_id) DO UPDATE SET
                 device_name = excluded.device_name,
                 network_tier = excluded.network_tier,
                 weight = excluded.weight,
                 last_seen_at = excluded.last_seen_at",
            peer_id,
            device_name,
            network_tier as _,
            clamped_weight,
            now as _,
        )
        .execute(self.pool)
        .await?;
        Ok(())
    }

    pub async fn list_active_peers(&self, now: UtcDateTime) -> Result<Vec<PeerNode>> {
        let mut conn = self.pool.acquire().await?;
        Self::list_active_peers_in_tx(&mut conn, now).await
    }

    pub(super) async fn list_active_peers_in_tx(
        conn: &mut SqliteConnection,
        now: UtcDateTime,
    ) -> Result<Vec<PeerNode>> {
        let cutoff = now.saturating_sub(SignedDuration::from_mins(PEER_LEASE_TTL_MINUTES));
        Ok(sqlx::query_as!(
            PeerNode,
            "SELECT peer_id,
                    device_name,
                    network_tier AS \"network_tier: NetworkTier\",
                    weight,
                    last_seen_at AS \"last_seen_at: UtcDateTime\"
             FROM peer_nodes
             WHERE strftime('%Y-%m-%dT%H:%M:%fZ', last_seen_at) >= strftime('%Y-%m-%dT%H:%M:%fZ', ?)
             ORDER BY peer_id ASC",
            cutoff as _,
        )
        .fetch_all(conn)
        .await?)
    }

    pub(super) async fn ensure_server_peer_in_tx(
        conn: &mut SqliteConnection,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let wifi_tier = NetworkTier::Wifi;
        sqlx::query!(
            "INSERT INTO peer_nodes (peer_id, device_name, network_tier, weight, last_seen_at)
             VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(peer_id) DO UPDATE SET
                 device_name = excluded.device_name,
                 last_seen_at = excluded.last_seen_at",
            SERVER_PEER_ID,
            SERVER_PEER_DEVICE_NAME,
            wifi_tier as _,
            DEFAULT_ONLINE_PEER_WEIGHT,
            now as _,
        )
        .execute(conn)
        .await?;
        Ok(())
    }

    #[expect(clippy::too_many_arguments)]
    pub(super) async fn upsert_peer_in_tx(
        conn: &mut SqliteConnection,
        peer_id: &str,
        device_name: &str,
        network_tier: NetworkTier,
        measured_weight: Option<f64>,
        now: UtcDateTime,
        mark_synced_epoch: Option<i64>,
        mark_resync_min_retained_seq: Option<i64>,
    ) -> std::result::Result<(), sqlx::Error> {
        let initial_weight = bound_peer_weight(network_tier, measured_weight);
        let bounded_measured = measured_weight.map(|w| bound_peer_weight(network_tier, Some(w)));
        let max_tier_weight = match network_tier {
            NetworkTier::Offline => 0.0,
            NetworkTier::Cellular => MAX_CELLULAR_PEER_WEIGHT,
            NetworkTier::Wifi | NetworkTier::Wired => MAX_PEER_WEIGHT,
        };
        let initial_epoch = mark_synced_epoch.unwrap_or(0);
        let initial_resync_min_retained_seq = mark_resync_min_retained_seq.unwrap_or(0);
        sqlx::query(
            "INSERT INTO peer_nodes (peer_id, device_name, network_tier, weight, last_seen_at, synced_epoch, resync_min_retained_seq)
             VALUES (?, ?, ?, ?, ?, ?, ?)
             ON CONFLICT(peer_id) DO UPDATE SET
                 device_name = excluded.device_name,
                 network_tier = excluded.network_tier,
                 weight = CASE
                     WHEN excluded.network_tier = 'offline' THEN 0.0
                     WHEN ? IS NOT NULL THEN ?
                     WHEN peer_nodes.weight > 0.0 THEN MIN(peer_nodes.weight, ?)
                     ELSE excluded.weight
                 END,
                 last_seen_at = excluded.last_seen_at,
                 synced_epoch = CASE
                     WHEN ? IS NOT NULL THEN MAX(peer_nodes.synced_epoch, ?)
                     ELSE peer_nodes.synced_epoch
                 END,
                 resync_min_retained_seq = COALESCE(?, peer_nodes.resync_min_retained_seq)",
        )
        .bind(peer_id)
        .bind(device_name)
        .bind(network_tier)
        .bind(initial_weight)
        .bind(now)
        .bind(initial_epoch)
        .bind(initial_resync_min_retained_seq)
        .bind(bounded_measured)
        .bind(bounded_measured)
        .bind(max_tier_weight)
        .bind(mark_synced_epoch)
        .bind(initial_epoch)
        .bind(mark_resync_min_retained_seq)
        .execute(conn)
        .await?;
        Ok(())
    }

    pub(super) async fn update_peer_paging_bounds_in_tx(
        conn: &mut SqliteConnection,
        peer_id: &str,
        paging_floor_seq: i64,
        paging_target_seq: i64,
    ) -> std::result::Result<(), sqlx::Error> {
        sqlx::query(
            "UPDATE peer_nodes
             SET paging_floor_seq = ?, paging_target_seq = ?
             WHERE peer_id = ?",
        )
        .bind(paging_floor_seq.max(0))
        .bind(paging_target_seq.max(0))
        .bind(peer_id)
        .execute(conn)
        .await?;
        Ok(())
    }

    pub(super) async fn update_peer_paging_bounds(
        &self,
        peer_id: &str,
        paging_floor_seq: i64,
        paging_target_seq: i64,
    ) -> Result<()> {
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        Self::update_peer_paging_bounds_in_tx(
            tx.conn(),
            peer_id,
            paging_floor_seq,
            paging_target_seq,
        )
        .await?;
        tx.commit().await?;
        Ok(())
    }
}
