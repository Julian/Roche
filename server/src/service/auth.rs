use std::{
    net::{IpAddr, Ipv4Addr, SocketAddr},
    sync::{Arc, Mutex},
    time::Duration,
};

use governor::{DefaultDirectRateLimiter, Quota, RateLimiter};
use hex::FromHex;
use hmac::{Hmac, KeyInit, Mac};
use moka::{policy::EvictionPolicy, sync::Cache};
use rand::{Rng as _, RngExt, seq::IndexedRandom};
use sha2::Sha256;
use subtle::ConstantTimeEq;
use uuid::Uuid;

use super::{AppError, RocheService};
use crate::{
    db::{AuthRepo, DbResult, DeviceToken},
    util::{
        clock::now_utc,
        hash::sha256_hex,
        rate_limit::{check_retry_after_secs, per_minute_quota},
    },
};

pub const MIN_TOKEN_BYTES: usize = 16;

#[must_use]
pub fn generate_token(length: usize) -> String {
    let byte_len = length.max(MIN_TOKEN_BYTES);
    let mut bytes = vec![0u8; byte_len];
    rand::rng().fill_bytes(&mut bytes);
    hex::encode(bytes)
}

#[must_use]
pub fn hash_token(token: &str) -> String {
    sha256_hex(token)
}

fn generate_human_readable_pairing_code() -> String {
    const WORDS: &[&str] = &[
        "guitarist",
        "revenue",
        "lantern",
        "horizon",
        "cascade",
        "whisper",
        "velvet",
        "thunder",
        "meadow",
        "crystal",
        "shadow",
        "ember",
        "frost",
        "storm",
        "harbor",
        "orbit",
        "pixel",
        "nebula",
        "quantum",
        "zephyr",
        "compass",
        "granite",
        "beacon",
        "falcon",
        "glacier",
        "monolith",
        "prism",
        "solstice",
        "tempest",
        "voyager",
        "wildfire",
        "zenith",
    ];

    let mut rng = rand::rng();
    let num = rng.random_range(1000..10000u16);
    let words: Vec<&str> = (0..4).filter_map(|_| WORDS.choose(&mut rng).copied()).collect();

    format!("{num}-{}", words.join("-"))
}

pub async fn create_pairing_code(repo: AuthRepo<'_>, ttl_seconds: u64) -> DbResult<String> {
    let code = generate_human_readable_pairing_code();
    let ttl = i64::try_from(ttl_seconds).unwrap_or(300).max(1);
    let expires_at = now_utc().saturating_add(jiff::SignedDuration::from_secs(ttl));
    repo.save_pairing_code(&code, expires_at).await?;
    Ok(code)
}

pub async fn create_device_token(
    repo: AuthRepo<'_>,
    device_name: &str,
    token_length: usize,
) -> DbResult<String> {
    let token = generate_token(token_length);
    let token_hash = hash_token(&token);
    let id = Uuid::new_v4().to_string();
    repo.create_device_token(&id, device_name, &token_hash).await?;
    Ok(token)
}

const MAX_DEVICE_NAME_LEN: usize = 128;
const MAX_TAILSCALE_LOGIN_KEY_LEN: usize = 256;
const PAIR_RATE_LIMIT_WINDOW: Duration = Duration::from_secs(60);
const PAIR_RATE_LIMIT_MAX_FAILURES: u32 = 4;
const PAIR_PRE_DB_MAX_ATTEMPTS: u32 = 12;
const MAX_TRACKED_PAIRING_IPS: usize = 4_096;
const MAX_TAILSCALE_WEB_TOKENS_PER_USER: i64 = 3;
pub(super) const MAX_CACHED_TAILSCALE_WEB_SESSIONS: usize = 256;
pub(super) const WEB_SESSION_TOUCH_INTERVAL: Duration = Duration::from_secs(60);
pub(super) const MAX_TRACKED_WEB_SESSION_TOUCHES: usize = 1_024;
pub const WEB_SESSION_TTL_DAYS: i64 = 30;
pub const WEB_SESSION_MAX_AGE_SECS: u64 = 30 * 24 * 60 * 60;

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum PairingClientKey {
    DirectIp(IpAddr),
    TailscaleLogin(String),
}

type ClientLimiterCache = Cache<PairingClientKey, Arc<DefaultDirectRateLimiter>>;

#[derive(Debug)]
struct PairingRateLimiterState {
    active_hash: Option<String>,
    by_client: ClientLimiterCache,
    pre_db_by_client: ClientLimiterCache,
}

impl Default for PairingRateLimiterState {
    fn default() -> Self {
        Self {
            active_hash: None,
            by_client: PairingRateLimiter::new_client_cache(),
            pre_db_by_client: PairingRateLimiter::new_client_cache(),
        }
    }
}

#[derive(Debug, Default)]
pub(super) struct PairingRateLimiter {
    state: Mutex<PairingRateLimiterState>,
}

impl PairingRateLimiter {
    fn new_client_cache() -> ClientLimiterCache {
        Cache::builder()
            .max_capacity(MAX_TRACKED_PAIRING_IPS as u64)
            .time_to_idle(PAIR_RATE_LIMIT_WINDOW)
            .eviction_policy(EvictionPolicy::lru())
            .build()
    }

    fn check_in_cache(
        cache: &ClientLimiterCache,
        client: PairingClientKey,
        quota: Quota,
    ) -> Result<(), u64> {
        let limiter = cache.get_with(client, || Arc::new(RateLimiter::direct(quota)));
        check_retry_after_secs(&limiter, PAIR_RATE_LIMIT_WINDOW.as_secs())
    }

    /// Lightweight in-memory flood guard checked BEFORE touching SQLite so sustained
    /// unauthenticated bursts cannot force unbounded DB reads.
    fn check_pre_db(&self, client: &PairingClientKey) -> Result<(), u64> {
        let cache = {
            let guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            guard.pre_db_by_client.clone()
        };
        Self::check_in_cache(&cache, client.clone(), per_minute_quota(PAIR_PRE_DB_MAX_ATTEMPTS))
    }

    fn check_and_record(
        &self,
        active_hash: Option<&str>,
        client: PairingClientKey,
    ) -> Result<(), u64> {
        let cache = {
            let mut guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            if guard.active_hash.as_deref() != active_hash {
                guard.active_hash = active_hash.map(str::to_owned);
                guard.by_client = Self::new_client_cache();
            }
            guard.by_client.clone()
        };
        Self::check_in_cache(&cache, client, per_minute_quota(PAIR_RATE_LIMIT_MAX_FAILURES))
    }

    fn reset(&self) {
        let mut guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.active_hash = None;
        guard.by_client = Self::new_client_cache();
        guard.pre_db_by_client = Self::new_client_cache();
    }
}

pub struct AuthService<'a> {
    pub(super) service: &'a RocheService,
}

impl AuthService<'_> {
    #[must_use]
    pub fn resolve_pairing_client_key(
        &self,
        peer_addr: Option<SocketAddr>,
        tailscale_user_login: Option<&str>,
        x_forwarded_for: Option<&str>,
    ) -> PairingClientKey {
        if self.service.config.tailscale.enabled
            && peer_addr.is_some_and(|addr| addr.ip().to_canonical().is_loopback())
        {
            if let Some(ts_login) =
                tailscale_user_login.map(|s| s.trim().to_ascii_lowercase()).filter(|s| {
                    !s.is_empty()
                        && s.len() <= MAX_TAILSCALE_LOGIN_KEY_LEN
                        && !s.contains(',')
                        && !s.chars().any(char::is_control)
                })
            {
                return PairingClientKey::TailscaleLogin(ts_login);
            }
            if let Some(fwd_ip) = x_forwarded_for
                .and_then(|s| s.rsplit(',').next())
                .and_then(|raw| raw.trim().parse::<IpAddr>().ok())
            {
                return PairingClientKey::DirectIp(fwd_ip.to_canonical());
            }
        }
        PairingClientKey::DirectIp(
            peer_addr.map_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED), |addr| addr.ip().to_canonical()),
        )
    }

    pub async fn pair_device_for_request(
        &self,
        device_name: &str,
        pairing_code: &str,
        peer_addr: Option<SocketAddr>,
        tailscale_user_login: Option<&str>,
        x_forwarded_for: Option<&str>,
    ) -> Result<String, AppError> {
        let key = self.resolve_pairing_client_key(peer_addr, tailscale_user_login, x_forwarded_for);
        self.pair_device_with_key(device_name, pairing_code, key).await
    }

    pub async fn pair_web_session_for_request(
        &self,
        label: &str,
        pairing_code: &str,
        peer_addr: Option<SocketAddr>,
        tailscale_user_login: Option<&str>,
        x_forwarded_for: Option<&str>,
    ) -> Result<String, AppError> {
        let key = self.resolve_pairing_client_key(peer_addr, tailscale_user_login, x_forwarded_for);
        self.pair_web_session_with_key(label, pairing_code, key).await
    }

    pub async fn issue_pairing_code(&self) -> Result<String, AppError> {
        let code =
            create_pairing_code(self.service.db.auth(), self.service.config.auth.pairing_code_ttl)
                .await?;
        self.service.pairing_limiter.reset();
        Ok(code)
    }

    async fn consume_pairing_code_for_label(
        &self,
        label: &str,
        pairing_code: &str,
        client_key: PairingClientKey,
    ) -> Result<String, AppError> {
        let trimmed_name = label.trim();
        if trimmed_name.is_empty() {
            return Err(AppError::bad_request("device_name cannot be empty"));
        }
        if trimmed_name.len() > MAX_DEVICE_NAME_LEN {
            return Err(AppError::bad_request(format!(
                "device_name cannot exceed {MAX_DEVICE_NAME_LEN} characters"
            )));
        }

        if let Err(retry_after_secs) = self.service.pairing_limiter.check_pre_db(&client_key) {
            return Err(AppError::pairing_rate_limited(
                "Too many failed pairing attempts; please wait before retrying",
                retry_after_secs,
            ));
        }

        let active_hash = self.service.db.auth().active_pairing_code_hash().await?;

        if let Err(retry_after_secs) =
            self.service.pairing_limiter.check_and_record(active_hash.as_deref(), client_key)
        {
            return Err(AppError::pairing_rate_limited(
                "Too many failed pairing attempts; please wait before retrying",
                retry_after_secs,
            ));
        }

        if active_hash.is_none() {
            return Err(AppError::pairing_code_invalid("Invalid or expired pairing code"));
        }

        if !self.service.db.auth().consume_valid_pairing_code(pairing_code.trim()).await? {
            return Err(AppError::pairing_code_invalid("Invalid or expired pairing code"));
        }

        self.service.pairing_limiter.reset();
        Ok(trimmed_name.to_owned())
    }

    async fn create_web_session_token(&self, label: &str) -> Result<String, AppError> {
        let raw_token = generate_token(self.service.config.auth.token_length);
        let token_hash = hash_token(&raw_token);
        let id = Uuid::new_v4().to_string();
        let expires_at =
            now_utc().saturating_add(roche_core::time::duration_days(WEB_SESSION_TTL_DAYS));
        self.service.db.auth().create_web_session(&id, label, &token_hash, expires_at).await?;
        Ok(raw_token)
    }

    pub async fn pair_device_with_key(
        &self,
        device_name: &str,
        pairing_code: &str,
        client_key: PairingClientKey,
    ) -> Result<String, AppError> {
        let trimmed_name =
            self.consume_pairing_code_for_label(device_name, pairing_code, client_key).await?;
        let token = create_device_token(
            self.service.db.auth(),
            &trimmed_name,
            self.service.config.auth.token_length,
        )
        .await?;
        Ok(token)
    }

    pub async fn pair_web_session_with_key(
        &self,
        label: &str,
        pairing_code: &str,
        client_key: PairingClientKey,
    ) -> Result<String, AppError> {
        let trimmed_name =
            self.consume_pairing_code_for_label(label, pairing_code, client_key).await?;
        self.create_web_session_token(&trimmed_name).await
    }

    fn claim_touch_slot(&self, cache_key: String) -> bool {
        let comp =
            self.service.web_session_last_touch.entry(cache_key).and_compute_with(|maybe_entry| {
                if maybe_entry.is_some() {
                    moka::ops::compute::Op::Nop
                } else {
                    moka::ops::compute::Op::Put(())
                }
            });
        matches!(comp, moka::ops::compute::CompResult::Inserted(_))
    }

    pub async fn authenticate_device(&self, bearer_token: &str) -> Result<String, AppError> {
        let token_hash = hash_token(bearer_token);
        let Some((token_id, db_needs_touch)) =
            self.service.db.auth().lookup_valid_device_token_id(&token_hash).await?
        else {
            return Err(AppError::token_invalid("Invalid or revoked bearer token"));
        };

        if db_needs_touch && self.claim_touch_slot(format!("device:{token_id}")) {
            let db = self.service.db.clone();
            let tid = token_id.clone();
            self.service.spawn_background(async move {
                let _ = db.auth().touch_device_token_last_used(&tid).await;
            });
        }

        Ok(token_id)
    }

    pub async fn authenticate_web_session(
        &self,
        raw_session_token: &str,
    ) -> Result<String, AppError> {
        let token_hash = hash_token(raw_session_token);
        let Some((session_id, db_needs_touch)) =
            self.service.db.auth().lookup_valid_web_session_id(&token_hash).await?
        else {
            return Err(AppError::token_invalid("Invalid or expired web session"));
        };

        if db_needs_touch && self.claim_touch_slot(session_id.clone()) {
            let db = self.service.db.clone();
            let sid = session_id.clone();
            self.service.spawn_background(async move {
                let _ = db.auth().touch_web_session_last_used(&sid).await;
            });
        }

        Ok(session_id)
    }

    pub async fn verify_sync_peer_binding(
        &self,
        token_id: &str,
        raw_peer_id: &str,
    ) -> Result<(), AppError> {
        let peer_id = raw_peer_id.trim();
        if peer_id.is_empty() || peer_id.len() > 64 {
            return Err(AppError::bad_request("peer_id must be 1..=64 characters"));
        }
        if peer_id.eq_ignore_ascii_case(roche_core::hrw::SERVER_PEER_ID) {
            return Err(AppError::forbidden(
                "Client devices cannot use the reserved server peer_id",
            ));
        }
        if !self.service.db.auth().bind_or_verify_peer_id(token_id, peer_id).await? {
            return Err(AppError::forbidden(
                "This device token is bound to a different peer_id or the peer_id is claimed by another device",
            ));
        }
        Ok(())
    }

    pub async fn count_devices(&self) -> Result<i64, AppError> {
        Ok(self.service.db.auth().count_devices().await?)
    }

    pub async fn list_devices(&self) -> Result<Vec<DeviceToken>, AppError> {
        Ok(self.service.db.auth().list_devices().await?)
    }

    pub async fn revoke_device(&self, id: &str) -> Result<(), AppError> {
        if !self.service.db.auth().revoke_device(id).await? {
            return Err(AppError::not_found("Device not found"));
        }
        Ok(())
    }

    fn csrf_mac_bytes(raw_session_token: &str) -> [u8; 32] {
        type HmacSha256 = Hmac<Sha256>;
        let mut mac = HmacSha256::new_from_slice(b"roche-web-csrf-hmac-v1")
            .expect("HMAC-SHA256 accepts keys of any size");
        mac.update(raw_session_token.as_bytes());
        mac.finalize().into_bytes().into()
    }

    #[must_use]
    pub fn csrf_token_for_session(&self, raw_session_token: &str) -> String {
        let _ = self;
        let base = Self::csrf_mac_bytes(raw_session_token);
        let mut mask = [0u8; 32];
        rand::rng().fill_bytes(&mut mask);
        let mut out = [0u8; 64];
        out[..32].copy_from_slice(&mask);
        for i in 0..32 {
            out[32 + i] = base[i] ^ mask[i];
        }
        hex::encode(out)
    }

    #[must_use]
    pub fn verify_csrf_token(&self, raw_session_token: &str, candidate: &str) -> bool {
        let _ = self;
        let Ok(decoded) = <[u8; 64]>::from_hex(candidate.trim()) else {
            return false;
        };
        let mut unmasked = [0u8; 32];
        for i in 0..32 {
            unmasked[i] = decoded[i] ^ decoded[32 + i];
        }
        let exp_bytes = Self::csrf_mac_bytes(raw_session_token);
        bool::from(exp_bytes.ct_eq(&unmasked))
    }

    pub async fn mint_tailscale_web_session(&self, login: &str) -> Result<String, AppError> {
        let clean_login = login.trim().to_ascii_lowercase();
        if let Some(existing) = self.service.tailscale_web_sessions.get(&clean_login)
            && self.authenticate_web_session(&existing).await.is_ok()
        {
            return Ok(existing);
        }

        let raw_name = format!("Roche Web ({clean_login})");
        let safe_name: String = raw_name.chars().take(MAX_DEVICE_NAME_LEN).collect();
        let minted = self.create_web_session_token(&safe_name).await?;
        let auth_repo = self.service.db.auth();
        let _ = auth_repo.prune_expired_web_sessions().await;
        let _ = auth_repo
            .prune_excess_web_sessions(&safe_name, MAX_TAILSCALE_WEB_TOKENS_PER_USER)
            .await;
        self.service.tailscale_web_sessions.insert(clean_login, minted.clone());
        Ok(minted)
    }

    pub async fn revoke_session_token(&self, raw_session_token: &str) -> Result<bool, AppError> {
        let token_to_revoke = raw_session_token.to_owned();
        let _ = self
            .service
            .tailscale_web_sessions
            .invalidate_entries_if(move |_, tok| tok == &token_to_revoke);
        let token_hash = hash_token(raw_session_token);
        Ok(self.service.db.auth().revoke_web_session_by_token_hash(&token_hash).await?)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::net::{IpAddr, Ipv4Addr};

    use super::*;
    use crate::db::Db;

    #[tokio::test]
    async fn test_pairing_code_lifecycle_and_brute_force_lockout() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let code = create_pairing_code(db.auth(), 300).await.unwrap();

        // Raw pairing code is never stored in plaintext in the database
        let stored_code: String = sqlx::query_scalar!("SELECT code FROM pairing_codes")
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_ne!(stored_code, code);
        assert_eq!(stored_code, hash_token(&code));

        // Submitting the stored SHA-256 hash directly as the pairing code is rejected
        assert!(!db.auth().consume_valid_pairing_code(&stored_code).await.unwrap());

        // Auto-capitalized code from mobile keyboards still matches case-insensitively
        assert!(db.auth().consume_valid_pairing_code(&code.to_ascii_uppercase()).await.unwrap());
        assert!(!db.auth().consume_valid_pairing_code(&code).await.unwrap());

        // Brute-force protection: 5 wrong attempts from a single IP do not burn the code,
        // while 25 wrong attempts across IPs invalidate the active code
        let code2 = create_pairing_code(db.auth(), 300).await.unwrap();
        for _ in 0..5 {
            assert!(!db.auth().consume_valid_pairing_code("0000-wrong-code").await.unwrap());
        }
        assert!(db.auth().active_pairing_code_hash().await.unwrap().is_some());
        for _ in 5..25 {
            assert!(!db.auth().consume_valid_pairing_code("0000-wrong-code").await.unwrap());
        }
        assert!(!db.auth().consume_valid_pairing_code(&code2).await.unwrap());
    }

    #[tokio::test]
    async fn test_token_lifecycle_hashes_and_updates_last_used() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "test-device", 32).await.unwrap();
        let hashed = hash_token(&token);
        assert!(db.auth().validate_device_token(&hashed).await.unwrap());

        // Raw token is not stored in plaintext in the database
        let raw_count: i64 = sqlx::query_scalar!(
            "SELECT COUNT(*) AS \"count!: i64\" FROM device_tokens WHERE token = ?",
            token,
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(raw_count, 0);

        let last_used: Option<String> =
            sqlx::query_scalar!("SELECT last_used_at FROM device_tokens WHERE token = ?", hashed,)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(last_used.is_some());
    }

    #[tokio::test]
    async fn test_authenticate_device_is_lock_free_and_updates_last_used_asynchronously() {
        let temp_dir = tempfile::tempdir().unwrap();
        let db_path = temp_dir.path().join("auth-async-touch.db");
        let db = Db::connect(&db_path).await.unwrap();
        let token = create_device_token(db.auth(), "async-phone", 32).await.unwrap();
        let hashed = hash_token(&token);
        let service = RocheService::new(
            db.clone(),
            crate::ingest::OfflineFeedFetcher,
            crate::config::Config::default(),
        );

        // Hold an exclusive write transaction so any synchronous write_lock acquisition would hang.
        let active_write = db.begin_write().await.unwrap();

        let token_id = tokio::time::timeout(
            Duration::from_secs(2),
            service.auth().authenticate_device(&token),
        )
        .await
        .expect("authenticate_device must not block on write_lock")
        .unwrap();
        assert_ne!(token_id, "");

        // A second immediate auth call within the 60s throttle window reuses the touch slot and
        // does not spawn a duplicate background touch task.
        let token_id_2 = tokio::time::timeout(
            Duration::from_secs(2),
            service.auth().authenticate_device(&token),
        )
        .await
        .expect("second authenticate_device must not block on write_lock")
        .unwrap();
        assert_eq!(token_id_2, token_id);
        assert_eq!(service.background_task_count(), 1);

        active_write.commit().await.unwrap();
        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);

        let last_used: Option<String> =
            sqlx::query_scalar("SELECT last_used_at FROM device_tokens WHERE token = ?")
                .bind(&hashed)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(
            last_used.is_some(),
            "background touch task must persist device_tokens.last_used_at once write_lock releases"
        );

        db.pool().close().await;
    }

    #[test]
    fn test_pairing_rate_limiter_bounds_tracked_ips_and_evicts_oldest() {
        let limiter = PairingRateLimiter::default();
        let active_hash = Some("hash-1");

        for idx in 0..(MAX_TRACKED_PAIRING_IPS + 8) {
            let hi = u8::try_from((idx >> 8) & 0xff).unwrap();
            let lo = u8::try_from(idx & 0xff).unwrap();
            let ip = IpAddr::V4(Ipv4Addr::new(198, 51, hi, lo));
            assert!(limiter.check_and_record(active_hash, PairingClientKey::DirectIp(ip)).is_ok());
        }

        let guard = limiter.state.lock().unwrap();
        guard.by_client.run_pending_tasks();
        assert_eq!(
            usize::try_from(guard.by_client.entry_count()).unwrap(),
            MAX_TRACKED_PAIRING_IPS
        );
    }

    #[test]
    fn test_pairing_rate_limiter_isolates_tailscale_logins_behind_loopback() {
        let limiter = PairingRateLimiter::default();
        let active_hash = Some("hash-ts");

        for _ in 0..PAIR_RATE_LIMIT_MAX_FAILURES {
            assert!(
                limiter
                    .check_and_record(
                        active_hash,
                        PairingClientKey::TailscaleLogin("alice@tailnet.ts.net".to_owned()),
                    )
                    .is_ok()
            );
        }
        let retry_after = limiter
            .check_and_record(
                active_hash,
                PairingClientKey::TailscaleLogin("alice@tailnet.ts.net".to_owned()),
            )
            .unwrap_err();
        assert!((1..=PAIR_RATE_LIMIT_WINDOW.as_secs()).contains(&retry_after));

        // Another Tailscale user behind the same 127.0.0.1 `tailscale serve` proxy is unaffected.
        assert!(
            limiter
                .check_and_record(
                    active_hash,
                    PairingClientKey::TailscaleLogin("bob@tailnet.ts.net".to_owned()),
                )
                .is_ok()
        );
    }
}
