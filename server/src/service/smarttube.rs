use std::{fmt, time::Duration};
#[cfg(test)]
use std::{future::Future, pin::Pin, sync::Arc};

use roche_core::{
    lounge::{
        LOUNGE_BASE_URL, LOUNGE_ORIGIN, LoungeParseError, LoungePlayerStatus, MAX_PLAYBACK_SECONDS,
        ParsedLoungeBindState, ParsedLoungeScreen, ParsedLoungeTokenRefresh, ParsedYouTubeOembed,
        compute_resume_start_seconds, format_lounge_seconds, is_valid_playback_seconds,
        parse_availability_response_result, parse_get_screen_response_result,
        parse_lounge_bind_chunks, parse_lounge_token_batch_list, parse_pairing_code,
        parse_youtube_oembed_response, sanitize_tv_name, youtube_oembed_url,
    },
    media_urls::{extract_youtube_video_id, is_valid_youtube_video_id},
};
use serde::{Deserialize, Serialize};
use url::Url;
use uuid::Uuid;

use super::{AppError, RocheService};
use crate::{
    content::HttpFetchError,
    db::{TvDeviceRow, TvDeviceSummary},
    ingest::{FeedFetcher as _, is_offline_blocked},
    util::{
        MonotonicTestClock, StaleCacheOutcome, StaleLookup, StaleTtlPolicy, StaleWhileErrorCache,
        clock::now_utc, keyed_locks::KeyedAsyncLocks,
    },
};

const PROACTIVE_TOKEN_REFRESH_MARGIN_MS: i64 = 60_000;
const MAX_OEMBED_CACHE_WEIGHT_BYTES: u64 = 2 * 1024 * 1024;
const MAX_OEMBED_RESPONSE_BYTES: usize = 32 * 1024;
const OEMBED_FETCH_TIMEOUT: Duration = Duration::from_secs(3);

const OEMBED_TTL_POLICY: StaleTtlPolicy = StaleTtlPolicy {
    positive_fresh: Duration::from_hours(1),
    positive_stale: Duration::from_hours(24),
    authoritative_empty: Duration::from_mins(15),
    transient_error: Duration::from_mins(2),
};

/// Bounded in-memory cache of `YouTube` oEmbed lookups (`video_id` -> title & channel) with
/// single-flight dedup and negative caching for unavailable/private videos.
#[derive(Debug, Clone)]
pub struct YouTubeOembedCache {
    entries: StaleWhileErrorCache<String, ParsedYouTubeOembed>,
    locks: KeyedAsyncLocks<String, ()>,
    clock: MonotonicTestClock,
}

impl Default for YouTubeOembedCache {
    fn default() -> Self {
        Self::new()
    }
}

impl YouTubeOembedCache {
    #[must_use]
    pub fn new() -> Self {
        Self {
            entries: StaleWhileErrorCache::with_weigher(
                MAX_OEMBED_CACHE_WEIGHT_BYTES,
                OEMBED_TTL_POLICY,
                |key: &String, val: Option<&ParsedYouTubeOembed>| {
                    let payload = val.map_or(32usize, |v| {
                        64usize
                            .saturating_add(v.title.len())
                            .saturating_add(v.author_name.as_ref().map_or(0, String::len))
                    });
                    u32::try_from(payload.saturating_add(key.len()).saturating_add(64))
                        .unwrap_or(u32::MAX)
                },
            ),
            locks: KeyedAsyncLocks::new(),
            clock: MonotonicTestClock::new(),
        }
    }
}

use crate::content::SafeHttpClient;

#[cfg(test)]
type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;
type LoungeCommandSpec = (&'static str, Vec<(&'static str, String)>);

/// Test-only transport abstraction for injecting scripted `YouTube` Lounge / `SmartTube`
/// responses into [`RocheService`].
#[cfg(test)]
pub trait LoungeTransport: Send + Sync + 'static {
    fn post_form<'a>(
        &'a self,
        url: &'a str,
        form: &'a [(&'a str, &'a str)],
        extra_headers: &'a [(&'a str, &'a str)],
    ) -> BoxFuture<'a, Result<(u16, String), AppError>>;
}

/// Cheaply cloneable `YouTube` Lounge / `SmartTube` HTTP transport handle stored on
/// [`RocheService`], dispatching directly between live HTTP and fail-closed offline mode without
/// boxing futures in production.
#[derive(Clone)]
pub enum DynLoungeTransport {
    Online(SafeHttpClient),
    Offline,
    #[cfg(test)]
    Custom(Arc<dyn LoungeTransport>),
}

impl fmt::Debug for DynLoungeTransport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Online(client) => {
                f.debug_tuple("DynLoungeTransport::Online").field(client).finish()
            }
            Self::Offline => f.write_str("DynLoungeTransport::Offline"),
            #[cfg(test)]
            Self::Custom(_) => f.write_str("DynLoungeTransport::Custom(<dyn LoungeTransport>)"),
        }
    }
}

impl DynLoungeTransport {
    pub fn online() -> Result<Self, HttpFetchError> {
        Ok(Self::Online(SafeHttpClient::new_no_redirect(Duration::from_secs(15))?))
    }

    #[must_use]
    pub const fn offline() -> Self {
        Self::Offline
    }

    #[cfg(test)]
    #[must_use]
    pub fn new(transport: impl LoungeTransport) -> Self {
        Self::Custom(Arc::new(transport))
    }

    pub async fn post_form(
        &self,
        url: &str,
        form: &[(&str, &str)],
        extra_headers: &[(&str, &str)],
    ) -> Result<(u16, String), AppError> {
        match self {
            Self::Online(client) => {
                client.post_form_text_with_status(url, form, extra_headers).await.map_err(|err| {
                    let safe =
                        crate::util::url_guard::sanitize_upstream_error(&anyhow::Error::from(err));
                    tracing::warn!(error = %safe, "TV Lounge HTTP request failed");
                    AppError::bad_gateway(format!("TV request failed: {safe}"))
                })
            }
            Self::Offline => {
                Err(AppError::bad_gateway("TV casting is unavailable in offline mode"))
            }
            #[cfg(test)]
            Self::Custom(transport) => transport.post_form(url, form, extra_headers).await,
        }
    }
}

/// Cached active `YouTube` Lounge `BrowserChannel` session per paired TV `device_id`.
#[derive(Clone)]
pub struct LoungeSession {
    sid: String,
    gsessionid: String,
    rid: u64,
    ofs: u64,
    client_id: String,
}

impl fmt::Debug for LoungeSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LoungeSession")
            .field("sid", &"[REDACTED]")
            .field("gsessionid", &"[REDACTED]")
            .field("rid", &self.rid)
            .field("ofs", &self.ofs)
            .field("client_id", &self.client_id)
            .finish()
    }
}

/// Per-device serialized `YouTube` Lounge session cache preventing races on `RID`/`ofs`,
/// token refresh, and session teardown during `delete`.
pub type LoungeSessionStore = KeyedAsyncLocks<String, Option<LoungeSession>>;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum TvPlaybackStatus {
    Playing,
    Paused,
    Buffering,
    Idle,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct TvPlaybackState {
    pub state: TvPlaybackStatus,
    #[serde(default)]
    pub video_id: Option<String>,
    #[serde(default)]
    pub current_time: f64,
    #[serde(default)]
    pub duration: f64,
    #[serde(default)]
    pub item_id: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub channel: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "TvStatusResponse"))]
pub struct TvDeviceStatus {
    pub online: bool,
    pub playback: Option<TvPlaybackState>,
    #[serde(default)]
    pub volume: Option<u8>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "TvPlayResponse"))]
pub struct TvPlayResult {
    pub ok: bool,
    pub video_id: String,
    pub playback: Option<TvPlaybackState>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "TvQueueResponse"))]
pub struct TvQueueResult {
    pub ok: bool,
    pub video_id: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "TvControlResponse"))]
pub struct TvControlResult {
    pub ok: bool,
    pub playback: Option<TvPlaybackState>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum TvControlAction {
    Play,
    Pause,
    Seek,
    Stop,
    Next,
    Previous,
    Volume,
}

enum AvailabilityProbe {
    Online,
    Offline,
    TokenExpired,
}

enum BindAttempt {
    Connected(Box<(LoungeSession, Option<TvPlaybackState>, Option<u8>)>),
    ScreenDisconnected,
    RetryableStatus(u16),
}

enum CommandAttempt {
    Succeeded(ParsedLoungeBindState),
    ScreenDisconnected,
    RetryableStatus(u16),
}

struct BindAndSendConnected {
    device: TvDeviceRow,
    playback: Option<TvPlaybackState>,
    volume: Option<u8>,
    performed_fresh_bind: bool,
}

enum BindAndSendOutcome {
    Connected(Box<BindAndSendConnected>),
    ScreenDisconnected,
}

enum RebindOutcome {
    Connected(Box<(Option<TvPlaybackState>, Option<u8>)>),
    ScreenDisconnected,
}

fn stable_client_id(device_id: &str) -> String {
    format!("roche-{device_id}")
}

pub struct SmartTubeService<'a> {
    pub(super) service: &'a RocheService,
}

impl SmartTubeService<'_> {
    pub async fn list_devices(&self) -> Result<Vec<TvDeviceSummary>, AppError> {
        Ok(self.service.db.tv_devices().list().await?)
    }

    pub async fn pair(
        &self,
        pairing_code: &str,
        custom_name: Option<&str>,
    ) -> Result<TvDeviceSummary, AppError> {
        let normalized_code = normalize_pairing_code(pairing_code)?;
        let url = format!("{LOUNGE_BASE_URL}/pairing/get_screen");
        let (status, body) = self
            .service
            .lounge_transport
            .post_form(
                &url,
                &[("pairing_code", normalized_code.as_str())],
                &[("Origin", LOUNGE_ORIGIN)],
            )
            .await?;

        if matches!(status, 400 | 404) {
            return Err(AppError::bad_request("Invalid or expired TV code"));
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!("TV linking failed with HTTP {status}")));
        }

        let screen = parse_screen_response(&body)?;
        let clean_custom_name = custom_name.and_then(sanitize_tv_name);
        let new_id = Uuid::new_v4().to_string();
        let now = now_utc().to_rfc3339();
        let row = self
            .service
            .db
            .tv_devices()
            .upsert_paired(
                &new_id,
                clean_custom_name.as_deref(),
                &screen.name,
                &screen.screen_id,
                &screen.lounge_token,
                screen.expiration_ms,
                &now,
            )
            .await?;

        let device_lock = self.service.lounge_sessions.lock_for(&row.id);
        *device_lock.lock().await = None;
        Ok(row.into_summary())
    }

    pub async fn delete(&self, id: &str) -> Result<(), AppError> {
        let device_lock = self.service.lounge_sessions.lock_for(id);
        let mut session_guard = device_lock.lock().await;
        *session_guard = None;
        let deleted = self.service.db.tv_devices().delete(id).await?;
        self.service.lounge_sessions.remove(id);
        drop(session_guard);
        if !deleted {
            return Err(AppError::not_found("TV device not found"));
        }
        Ok(())
    }

    pub async fn status(&self, id: &str) -> Result<TvDeviceStatus, AppError> {
        let (mut device, mut session_guard) = self.lock_device(id).await?;
        device = self.refresh_token_if_expiring_locked(device, &mut session_guard).await?;

        let is_online = match self.probe_availability(&device).await? {
            AvailabilityProbe::Online => true,
            AvailabilityProbe::Offline => false,
            AvailabilityProbe::TokenExpired => {
                device = self.refresh_token_locked(&device, &mut session_guard).await?;
                matches!(self.probe_availability(&device).await?, AvailabilityProbe::Online)
            }
        };

        if !is_online {
            *session_guard = None;
            return Ok(TvDeviceStatus { online: false, playback: None, volume: None });
        }

        let BindAndSendConnected { device, mut playback, mut volume, performed_fresh_bind } =
            match self
                .bind_and_send_locked(device, &mut session_guard, "getNowPlaying", &[])
                .await?
            {
                BindAndSendOutcome::Connected(boxed) => *boxed,
                BindAndSendOutcome::ScreenDisconnected => {
                    return Ok(TvDeviceStatus { online: false, playback: None, volume: None });
                }
            };
        if playback.is_none() && !performed_fresh_bind {
            let (rebound_pb, rebound_vol) =
                match self.rebind_for_playback_locked(device, &mut session_guard).await? {
                    RebindOutcome::Connected(boxed) => *boxed,
                    RebindOutcome::ScreenDisconnected => {
                        return Ok(TvDeviceStatus { online: false, playback: None, volume: None });
                    }
                };
            playback = rebound_pb;
            volume = rebound_vol.or(volume);
        }
        drop(session_guard);
        self.enrich_playback_metadata(&mut playback).await;
        Ok(TvDeviceStatus { online: true, playback, volume })
    }

    pub async fn play(
        &self,
        id: &str,
        video_id: Option<&str>,
        item_id: Option<&str>,
        start_seconds: Option<f64>,
    ) -> Result<TvPlayResult, AppError> {
        // Preserve 404-before-400 without holding the per-device lock across item lookup.
        let _ = self.get_device(id).await?;
        let (resolved_video_id, resolved_start) =
            self.resolve_video_target(video_id, item_id, start_seconds).await?;
        let current_time = format_lounge_seconds(resolved_start.unwrap_or(0.0));
        let params = [
            ("videoId", resolved_video_id.clone()),
            ("videoIds", resolved_video_id.clone()),
            ("currentIndex", "0".to_owned()),
            ("currentTime", current_time),
        ];

        let (device, mut session_guard) = self.lock_device(id).await?;
        let mut playback = match self
            .bind_and_send_locked(device, &mut session_guard, "setPlaylist", &params)
            .await?
        {
            BindAndSendOutcome::Connected(boxed) => boxed.playback,
            BindAndSendOutcome::ScreenDisconnected => {
                return Err(AppError::bad_gateway("TV is offline or disconnected"));
            }
        };
        drop(session_guard);
        self.enrich_playback_metadata(&mut playback).await;
        Ok(TvPlayResult { ok: true, video_id: resolved_video_id, playback })
    }

    pub async fn queue(
        &self,
        id: &str,
        video_id: Option<&str>,
        item_id: Option<&str>,
    ) -> Result<TvQueueResult, AppError> {
        let _ = self.get_device(id).await?;
        let (resolved_video_id, _) = self.resolve_video_target(video_id, item_id, None).await?;
        let params = [("videoId", resolved_video_id.clone())];

        let (device, mut session_guard) = self.lock_device(id).await?;
        if matches!(
            self.bind_and_send_locked(device, &mut session_guard, "addVideo", &params).await?,
            BindAndSendOutcome::ScreenDisconnected
        ) {
            return Err(AppError::bad_gateway("TV is offline or disconnected"));
        }
        drop(session_guard);
        Ok(TvQueueResult { ok: true, video_id: resolved_video_id })
    }

    pub async fn control(
        &self,
        id: &str,
        action: TvControlAction,
        position_seconds: Option<f64>,
        volume: Option<u8>,
    ) -> Result<TvControlResult, AppError> {
        let (device, mut session_guard) = self.lock_device(id).await?;
        let (sc, params) = build_control_command(action, position_seconds, volume)?;
        let mut playback =
            match self.bind_and_send_locked(device, &mut session_guard, sc, &params).await? {
                BindAndSendOutcome::Connected(boxed) => boxed.playback,
                BindAndSendOutcome::ScreenDisconnected => {
                    return Err(AppError::bad_gateway("TV is offline or disconnected"));
                }
            };
        drop(session_guard);
        self.enrich_playback_metadata(&mut playback).await;
        Ok(TvControlResult { ok: true, playback })
    }

    async fn enrich_playback_metadata(&self, playback: &mut Option<TvPlaybackState>) {
        let Some(pb) = playback.as_mut() else {
            return;
        };
        if pb.state == TvPlaybackStatus::Idle {
            return;
        }
        let Some(video_id) = pb.video_id.as_deref() else {
            return;
        };

        let watch_url = format!("https://www.youtube.com/watch?v={video_id}");
        if let Ok(lookup) = self.service.items().lookup_by_url(&watch_url).await
            && let Some(matched) = lookup.matched
        {
            pb.item_id = Some(matched.entry_id);
            let clean_title = matched.title.trim();
            if !clean_title.is_empty() {
                pb.title = Some(clean_title.to_owned());
            }
            if let Some(feed_title) = matched.feed_title.as_deref().map(str::trim)
                && !feed_title.is_empty()
            {
                pb.channel = Some(feed_title.to_owned());
            }
        }

        if (pb.title.is_none() || pb.channel.is_none())
            && let Some(oembed) = self.lookup_youtube_oembed(video_id).await
        {
            if pb.title.is_none() {
                pb.title = Some(oembed.title);
            }
            if pb.channel.is_none() {
                pb.channel = oembed.author_name;
            }
        }
    }

    async fn lookup_youtube_oembed(&self, video_id: &str) -> Option<ParsedYouTubeOembed> {
        let cache = &self.service.youtube_oembed_cache;
        let now = cache.clock.now();
        let initial_existing = match cache.entries.lookup(video_id, now) {
            StaleLookup::Hit(StaleCacheOutcome::Found(val)) => return Some(val),
            StaleLookup::Hit(StaleCacheOutcome::Empty | StaleCacheOutcome::Failed) => return None,
            StaleLookup::Miss(existing) => existing,
        };

        if self.service.fetcher.is_offline() {
            return match cache.entries.serve_stale_read_only(initial_existing, now) {
                StaleCacheOutcome::Found(val) => Some(val),
                StaleCacheOutcome::Empty | StaleCacheOutcome::Failed => None,
            };
        }
        drop(initial_existing);

        let _lock = cache.locks.acquire(video_id).await;
        let now = cache.clock.now();
        let existing = match cache.entries.lookup(video_id, now) {
            StaleLookup::Hit(StaleCacheOutcome::Found(val)) => return Some(val),
            StaleLookup::Hit(StaleCacheOutcome::Empty | StaleCacheOutcome::Failed) => return None,
            StaleLookup::Miss(existing) => existing,
        };

        let oembed_url_str = youtube_oembed_url(video_id)?;
        let parsed_url = Url::parse(&oembed_url_str).ok()?;
        let fetch_res = tokio::time::timeout(
            OEMBED_FETCH_TIMEOUT,
            self.service.fetcher.fetch_json_no_retry(&parsed_url, MAX_OEMBED_RESPONSE_BYTES),
        )
        .await;
        let finished_at = cache.clock.now();
        let outcome = match fetch_res {
            Ok(Ok(body)) => parse_youtube_oembed_response(&body).map_or_else(
                || {
                    cache.entries.fallback_or_record_failure(
                        video_id.to_owned(),
                        existing,
                        finished_at,
                    )
                },
                |parsed| {
                    cache.entries.insert_positive(video_id.to_owned(), parsed.clone(), finished_at);
                    StaleCacheOutcome::Found(parsed)
                },
            ),
            Ok(Err(err)) if is_authoritative_oembed_miss(&err) => {
                cache.entries.insert_empty(video_id.to_owned(), finished_at);
                StaleCacheOutcome::Empty
            }
            Ok(Err(err)) if is_offline_blocked(&err) => {
                cache.entries.serve_stale_read_only(existing, finished_at)
            }
            Ok(Err(_)) | Err(_) => {
                cache.entries.fallback_or_record_failure(video_id.to_owned(), existing, finished_at)
            }
        };
        match outcome {
            StaleCacheOutcome::Found(val) => Some(val),
            StaleCacheOutcome::Empty | StaleCacheOutcome::Failed => None,
        }
    }

    async fn refresh_token_locked(
        &self,
        device: &TvDeviceRow,
        session_guard: &mut Option<LoungeSession>,
    ) -> Result<TvDeviceRow, AppError> {
        *session_guard = None;
        let url = format!("{LOUNGE_BASE_URL}/pairing/get_lounge_token_batch");
        let (status, body) = self
            .service
            .lounge_transport
            .post_form(
                &url,
                &[("screen_ids", device.screen_id.as_str())],
                &[("Origin", LOUNGE_ORIGIN)],
            )
            .await?;
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV token refresh failed with HTTP {status}"
            )));
        }
        let tokens = parse_token_batch_response(&body)?;
        let refreshed =
            tokens.into_iter().find(|t| t.screen_id == device.screen_id).ok_or_else(|| {
                AppError::bad_gateway("TV token refresh response did not match screen")
            })?;

        let now = now_utc().to_rfc3339();
        self.service
            .db
            .tv_devices()
            .update_token(&device.id, &refreshed.lounge_token, refreshed.expiration_ms, &now)
            .await?;

        Ok(TvDeviceRow {
            id: device.id.clone(),
            name: device.name.clone(),
            screen_id: device.screen_id.clone(),
            lounge_token: refreshed.lounge_token,
            token_expires_at: refreshed.expiration_ms,
            created_at: device.created_at.clone(),
            updated_at: now,
        })
    }

    async fn probe_availability(
        &self,
        device: &TvDeviceRow,
    ) -> Result<AvailabilityProbe, AppError> {
        let url = format!("{LOUNGE_BASE_URL}/pairing/get_screen_availability");
        let (status, body) = self
            .service
            .lounge_transport
            .post_form(
                &url,
                &[("lounge_token", device.lounge_token.as_str())],
                &[("Origin", LOUNGE_ORIGIN)],
            )
            .await?;
        if matches!(status, 400 | 401 | 410) {
            return Ok(AvailabilityProbe::TokenExpired);
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV availability check failed with HTTP {status}"
            )));
        }
        let online = parse_availability_response(&body, Some(&device.screen_id))?;
        if online { Ok(AvailabilityProbe::Online) } else { Ok(AvailabilityProbe::Offline) }
    }

    async fn lock_device(
        &self,
        id: &str,
    ) -> Result<(TvDeviceRow, tokio::sync::OwnedMutexGuard<Option<LoungeSession>>), AppError> {
        let guard = self.service.lounge_sessions.lock_for(id).lock_owned().await;
        match self.get_device(id).await {
            Ok(device) => Ok((device, guard)),
            Err(err) => {
                if matches!(err, AppError::NotFound(_)) {
                    self.service.lounge_sessions.release_and_remove_if_unshared(id, guard);
                } else {
                    drop(guard);
                }
                Err(err)
            }
        }
    }

    async fn get_device(&self, id: &str) -> Result<TvDeviceRow, AppError> {
        self.service
            .db
            .tv_devices()
            .get(id)
            .await?
            .ok_or_else(|| AppError::not_found("TV device not found"))
    }

    async fn refresh_token_if_expiring_locked(
        &self,
        device: TvDeviceRow,
        session_guard: &mut Option<LoungeSession>,
    ) -> Result<TvDeviceRow, AppError> {
        let now_ms = now_utc().timestamp_millis();
        if device.token_expires_at > 0
            && now_ms >= device.token_expires_at.saturating_sub(PROACTIVE_TOKEN_REFRESH_MARGIN_MS)
        {
            return self.refresh_token_locked(&device, session_guard).await;
        }
        Ok(device)
    }

    async fn bind_session(&self, device: &TvDeviceRow) -> Result<BindAttempt, AppError> {
        let client_id = stable_client_id(&device.id);
        let bind_url = build_bind_url(&client_id, None);
        let headers =
            [("Origin", LOUNGE_ORIGIN), ("X-YouTube-LoungeId-Token", device.lounge_token.as_str())];
        let (status, body) =
            self.service.lounge_transport.post_form(&bind_url, &[("count", "0")], &headers).await?;

        if matches!(status, 400 | 401 | 410) {
            return Ok(BindAttempt::RetryableStatus(status));
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV session bind failed with HTTP {status}"
            )));
        }

        let parsed = parse_lounge_bind_chunks(&body);
        if parsed.screen_disconnected {
            return Ok(BindAttempt::ScreenDisconnected);
        }
        let playback = bind_state_to_tv_playback(&parsed);
        let volume = parsed.volume;
        let (Some(sid), Some(gsessionid)) = (parsed.sid, parsed.gsessionid) else {
            return Err(AppError::bad_gateway(
                "TV session bind response did not contain session IDs",
            ));
        };
        let session = LoungeSession { sid, gsessionid, rid: 2, ofs: 0, client_id };
        Ok(BindAttempt::Connected(Box::new((session, playback, volume))))
    }

    async fn rebind_for_playback_locked(
        &self,
        mut device: TvDeviceRow,
        session_guard: &mut Option<LoungeSession>,
    ) -> Result<RebindOutcome, AppError> {
        for attempt in 0..2 {
            match self.bind_session(&device).await? {
                BindAttempt::Connected(boxed) => {
                    let (session, playback, volume) = *boxed;
                    *session_guard = Some(session);
                    return Ok(RebindOutcome::Connected(Box::new((playback, volume))));
                }
                BindAttempt::ScreenDisconnected => {
                    *session_guard = None;
                    return Ok(RebindOutcome::ScreenDisconnected);
                }
                BindAttempt::RetryableStatus(_) if attempt == 0 => {
                    device = self.refresh_token_locked(&device, session_guard).await?;
                }
                BindAttempt::RetryableStatus(status) => {
                    *session_guard = None;
                    return Err(AppError::bad_gateway(format!(
                        "TV session bind failed with HTTP {status}"
                    )));
                }
            }
        }
        Ok(RebindOutcome::Connected(Box::new((None, None))))
    }

    async fn send_command_on_session(
        &self,
        device: &TvDeviceRow,
        session: &LoungeSession,
        sc: &str,
        params: &[(&str, String)],
    ) -> Result<CommandAttempt, AppError> {
        let cmd_url = build_bind_url(&session.client_id, Some(session));
        let ofs_str = session.ofs.to_string();
        let mut owned_form: Vec<(String, String)> = Vec::with_capacity(3 + params.len());
        owned_form.push(("count".to_owned(), "1".to_owned()));
        owned_form.push(("ofs".to_owned(), ofs_str));
        owned_form.push(("req0__sc".to_owned(), sc.to_owned()));
        for (key, value) in params {
            owned_form.push((format!("req0_{key}"), value.clone()));
        }
        let form_refs: Vec<(&str, &str)> =
            owned_form.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
        let headers =
            [("Origin", LOUNGE_ORIGIN), ("X-YouTube-LoungeId-Token", device.lounge_token.as_str())];

        let (status, body) =
            self.service.lounge_transport.post_form(&cmd_url, &form_refs, &headers).await?;
        if matches!(status, 400 | 401 | 410) {
            return Ok(CommandAttempt::RetryableStatus(status));
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV command '{sc}' failed with HTTP {status}"
            )));
        }

        let parsed = parse_lounge_bind_chunks(&body);
        if parsed.screen_disconnected {
            return Ok(CommandAttempt::ScreenDisconnected);
        }
        Ok(CommandAttempt::Succeeded(parsed))
    }

    async fn bind_and_send_locked(
        &self,
        mut device: TvDeviceRow,
        session_guard: &mut Option<LoungeSession>,
        sc: &str,
        params: &[(&str, String)],
    ) -> Result<BindAndSendOutcome, AppError> {
        device = self.refresh_token_if_expiring_locked(device, session_guard).await?;

        for attempt in 0..2 {
            let (mut session, bind_playback, bind_volume, performed_fresh_bind) =
                if let Some(cached) = session_guard.clone() {
                    (cached, None, None, false)
                } else {
                    match self.bind_session(&device).await? {
                        BindAttempt::Connected(boxed) => {
                            let (session, pb, vol) = *boxed;
                            (session, pb, vol, true)
                        }
                        BindAttempt::ScreenDisconnected => {
                            *session_guard = None;
                            return Ok(BindAndSendOutcome::ScreenDisconnected);
                        }
                        BindAttempt::RetryableStatus(_) if attempt == 0 => {
                            device = self.refresh_token_locked(&device, session_guard).await?;
                            continue;
                        }
                        BindAttempt::RetryableStatus(status) => {
                            *session_guard = None;
                            return Err(AppError::bad_gateway(format!(
                                "TV session bind failed with HTTP {status}"
                            )));
                        }
                    }
                };

            match self.send_command_on_session(&device, &session, sc, params).await? {
                CommandAttempt::Succeeded(parsed) => {
                    let cmd_playback = bind_state_to_tv_playback(&parsed);
                    let volume = parsed.volume.or(bind_volume);
                    session.rid = session.rid.saturating_add(1);
                    session.ofs = session.ofs.saturating_add(1);
                    if let Some(new_sid) = parsed.sid {
                        session.sid = new_sid;
                    }
                    if let Some(new_gsid) = parsed.gsessionid {
                        session.gsessionid = new_gsid;
                    }
                    *session_guard = Some(session);
                    // Only `getNowPlaying` may fall back to the initial bind's `nowPlaying` state;
                    // mutating commands must never return stale pre-command playback metadata.
                    let playback = if sc == "getNowPlaying" {
                        cmd_playback.or(bind_playback)
                    } else {
                        cmd_playback
                    };
                    return Ok(BindAndSendOutcome::Connected(Box::new(BindAndSendConnected {
                        device,
                        playback,
                        volume,
                        performed_fresh_bind,
                    })));
                }
                CommandAttempt::ScreenDisconnected => {
                    *session_guard = None;
                    return Ok(BindAndSendOutcome::ScreenDisconnected);
                }
                CommandAttempt::RetryableStatus(_) if attempt == 0 => {
                    device = self.refresh_token_locked(&device, session_guard).await?;
                }
                CommandAttempt::RetryableStatus(status) => {
                    *session_guard = None;
                    return Err(AppError::bad_gateway(format!(
                        "TV command '{sc}' failed with HTTP {status}"
                    )));
                }
            }
        }

        Err(AppError::bad_gateway(format!("TV command '{sc}' failed after retry")))
    }

    async fn resolve_video_target(
        &self,
        video_id: Option<&str>,
        item_id: Option<&str>,
        start_seconds: Option<f64>,
    ) -> Result<(String, Option<f64>), AppError> {
        if let Some(explicit_start) = start_seconds {
            validate_playback_seconds("start_seconds", explicit_start)?;
        }

        let clean_item_id = item_id.map(str::trim).filter(|s| !s.is_empty());

        if let Some(raw_vid) = video_id.map(str::trim).filter(|s| !s.is_empty()) {
            if !is_valid_youtube_video_id(raw_vid) {
                return Err(AppError::bad_request("Invalid YouTube video ID"));
            }
            let resolved_start = match (start_seconds, clean_item_id) {
                (Some(s), _) => Some(s),
                (None, Some(id)) => {
                    self.resolve_group_resume_seconds_for_item(id, Some(raw_vid)).await
                }
                (None, None) => None,
            };
            return Ok((raw_vid.to_owned(), resolved_start));
        }

        let Some(raw_item_id) = clean_item_id else {
            return Err(AppError::bad_request("Either video_id or item_id is required"));
        };

        let detail = self.service.items().get(raw_item_id).await?;
        let self_vid = extract_youtube_video_id(&detail.item.url);
        let siblings = if self_vid.is_none() || start_seconds.is_none() {
            self.service
                .db()
                .simulcast()
                .list_linked_entries(&detail.item.id)
                .await
                .unwrap_or_default()
        } else {
            Vec::new()
        };

        let (extracted_vid, preferred_duration) = if let Some(vid) = self_vid {
            (vid, detail.item.duration)
        } else if let Some((sib_vid, sib_duration)) = find_linked_youtube_video_target(&siblings) {
            (sib_vid, sib_duration.or(detail.item.duration))
        } else {
            return Err(AppError::bad_request("Item URL is not a supported YouTube video"));
        };

        let resolved_start = start_seconds.or_else(|| {
            let progress = crate::db::compute_group_progress(&detail.item, &siblings);
            let dur = preferred_duration.or_else(|| siblings.iter().find_map(|s| s.duration));
            let seconds = compute_resume_start_seconds(progress, dur);
            (seconds > 0.0).then_some(seconds)
        });

        Ok((extracted_vid, resolved_start))
    }

    async fn resolve_group_resume_seconds_for_item(
        &self,
        item_id: &str,
        target_video_id: Option<&str>,
    ) -> Option<f64> {
        let detail = self.service.items().get(item_id).await.ok()?;
        let siblings = self
            .service
            .db()
            .simulcast()
            .list_linked_entries(&detail.item.id)
            .await
            .unwrap_or_default();
        let progress = crate::db::compute_group_progress(&detail.item, &siblings);
        let self_matches_target = target_video_id
            .is_some_and(|vid| extract_youtube_video_id(&detail.item.url).as_deref() == Some(vid));
        let matching_sib_dur = target_video_id.and_then(|vid| {
            siblings.iter().find_map(|sib| {
                (extract_sibling_youtube_video_id(sib).as_deref() == Some(vid))
                    .then_some(sib.duration)
                    .flatten()
            })
        });
        let dur = if self_matches_target {
            detail
                .item
                .duration
                .or(matching_sib_dur)
                .or_else(|| siblings.iter().find_map(|s| s.duration))
        } else {
            matching_sib_dur
                .or(detail.item.duration)
                .or_else(|| siblings.iter().find_map(|s| s.duration))
        };
        let seconds = compute_resume_start_seconds(progress, dur);
        (seconds > 0.0).then_some(seconds)
    }
}

fn extract_sibling_youtube_video_id(sib: &crate::db::LinkedEntrySummary) -> Option<String> {
    for raw in [sib.url.as_deref(), sib.video_url.as_deref()].into_iter().flatten() {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let Ok(parsed) = url::Url::parse(trimmed)
            && roche_core::url_guard::validate_public_url(&parsed).is_ok()
            && let Some(vid) = extract_youtube_video_id(&parsed)
        {
            return Some(vid);
        }
    }
    None
}

fn find_linked_youtube_video_target(
    siblings: &[crate::db::LinkedEntrySummary],
) -> Option<(String, Option<i64>)> {
    siblings
        .iter()
        .filter_map(|sib| {
            let vid = extract_sibling_youtube_video_id(sib)?;
            let pref = u8::from(sib.entry_kind != crate::db::EntryKind::Video);
            Some((pref, sib.entry_id.as_str(), vid, sib.duration))
        })
        .min_by(|(pa, ida, _, _), (pb, idb, _, _)| {
            pa.cmp(pb).then_with(|| ida.as_bytes().cmp(idb.as_bytes()))
        })
        .map(|(_, _, vid, dur)| (vid, dur))
}

fn validate_playback_seconds(field_name: &str, seconds: f64) -> Result<(), AppError> {
    if !is_valid_playback_seconds(seconds) {
        return Err(AppError::bad_request(format!(
            "{field_name} must be a finite number between 0 and {MAX_PLAYBACK_SECONDS:.0}"
        )));
    }
    Ok(())
}

/// Strips whitespace and hyphens and validates a 9..=16 ASCII digit `SmartTube` pairing code.
pub fn normalize_pairing_code(raw: &str) -> Result<String, AppError> {
    parse_pairing_code(raw)
        .ok_or_else(|| AppError::bad_request("TV code must contain 9 to 16 digits"))
}

fn build_control_command(
    action: TvControlAction,
    position_seconds: Option<f64>,
    volume: Option<u8>,
) -> Result<LoungeCommandSpec, AppError> {
    match action {
        TvControlAction::Play => Ok(("play", Vec::new())),
        TvControlAction::Pause => Ok(("pause", Vec::new())),
        TvControlAction::Stop => Ok(("stopVideo", Vec::new())),
        TvControlAction::Next => Ok(("next", Vec::new())),
        TvControlAction::Previous => Ok(("previous", Vec::new())),
        TvControlAction::Seek => {
            let Some(pos) = position_seconds else {
                return Err(AppError::bad_request("position_seconds is required for seek action"));
            };
            validate_playback_seconds("position_seconds", pos)?;
            Ok(("seekTo", vec![("newTime", format_lounge_seconds(pos))]))
        }
        TvControlAction::Volume => {
            let Some(vol) = volume else {
                return Err(AppError::bad_request("volume is required for volume action"));
            };
            Ok(("setVolume", vec![("volume", vol.min(100).to_string())]))
        }
    }
}

fn build_bind_url(client_id: &str, session: Option<&LoungeSession>) -> String {
    let mut query = url::form_urlencoded::Serializer::new(String::new());
    query.append_pair("device", "REMOTE_CONTROL");
    query.append_pair("id", client_id);
    query.append_pair("name", "Roche");
    query.append_pair("mdx-version", "3");
    query.append_pair("VER", "8");
    query.append_pair("v", "2");
    query.append_pair("t", "1");
    if let Some(sess) = session {
        let rid_str = sess.rid.to_string();
        query.append_pair("RID", &rid_str);
        query.append_pair("SID", &sess.sid);
        query.append_pair("gsessionid", &sess.gsessionid);
    } else {
        query.append_pair("ui", "1");
        query.append_pair("RID", "1");
    }
    query.append_pair("CVER", "1");
    format!("{LOUNGE_BASE_URL}/bc/bind?{}", query.finish())
}

/// Parses `POST /api/lounge/pairing/get_screen` JSON response.
pub fn parse_screen_response(body: &str) -> Result<ParsedLoungeScreen, AppError> {
    parse_get_screen_response_result(body, now_utc().timestamp_millis()).map_err(|err| match err {
        LoungeParseError::MissingScreen => AppError::bad_request("Invalid or expired TV code"),
        LoungeParseError::InvalidJson => {
            AppError::bad_gateway("Invalid JSON in TV linking response")
        }
        LoungeParseError::InvalidScreenId => {
            AppError::bad_gateway("TV linking response missing valid screen.screenId")
        }
        LoungeParseError::InvalidLoungeToken => {
            AppError::bad_gateway("TV linking response missing valid screen.loungeToken")
        }
        LoungeParseError::MissingScreensArray => {
            AppError::bad_gateway("Invalid TV linking response")
        }
    })
}

/// Parses `POST /api/lounge/pairing/get_lounge_token_batch` JSON response.
pub fn parse_token_batch_response(body: &str) -> Result<Vec<ParsedLoungeTokenRefresh>, AppError> {
    parse_lounge_token_batch_list(body, now_utc().timestamp_millis()).map_err(|err| match err {
        LoungeParseError::InvalidJson => {
            AppError::bad_gateway("Invalid JSON in TV token refresh response")
        }
        _ => AppError::bad_gateway("TV token refresh response missing screens array"),
    })
}

/// Parses `POST /api/lounge/pairing/get_screen_availability` JSON response.
pub fn parse_availability_response(
    body: &str,
    expected_screen_id: Option<&str>,
) -> Result<bool, AppError> {
    parse_availability_response_result(body, expected_screen_id)
        .map_err(|_| AppError::bad_gateway("Invalid JSON in TV availability response"))
}

const fn map_player_status(status: LoungePlayerStatus) -> TvPlaybackStatus {
    match status {
        LoungePlayerStatus::Playing => TvPlaybackStatus::Playing,
        LoungePlayerStatus::Paused => TvPlaybackStatus::Paused,
        LoungePlayerStatus::Buffering => TvPlaybackStatus::Buffering,
        LoungePlayerStatus::Idle => TvPlaybackStatus::Idle,
    }
}

fn is_authoritative_oembed_miss(err: &anyhow::Error) -> bool {
    err.chain().find_map(|cause| cause.downcast_ref::<HttpFetchError>()).is_some_and(|http_err| {
        matches!(
            http_err,
            HttpFetchError::HttpStatus { status }
                if matches!(status.as_u16(), 400 | 401 | 403 | 404)
        )
    })
}

fn bind_state_to_tv_playback(parsed: &ParsedLoungeBindState) -> Option<TvPlaybackState> {
    if !parsed.has_playback_update() {
        return None;
    }
    let state = match parsed.player_status {
        Some(status) => map_player_status(status),
        None if parsed.playback_cleared => TvPlaybackStatus::Idle,
        // Lounge initial `nowPlaying` frames frequently omit `"state"` when a video is active.
        None if parsed.video_id.is_some() => TvPlaybackStatus::Playing,
        // Time-only frames without `videoId` or `state` should not fabricate `Idle`.
        None => return None,
    };
    Some(TvPlaybackState {
        state,
        video_id: parsed.video_id.clone(),
        current_time: parsed.current_time_sec.unwrap_or(0.0),
        duration: parsed.duration_sec.unwrap_or(0.0),
        item_id: None,
        title: None,
        channel: None,
    })
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use std::collections::VecDeque;

    use tokio::sync::Mutex;
    use url::Url;

    use super::*;
    use crate::{
        config::Config,
        db::{Db, NewItem},
        domain::ContentType,
    };

    struct NoopFetcher;

    impl crate::ingest::FeedFetcher for NoopFetcher {
        fn fetch_feed(&self, _url: &Url) -> impl Future<Output = anyhow::Result<String>> {
            std::future::ready(Ok(String::new()))
        }
    }

    #[derive(Debug, Clone)]
    struct RecordedCall {
        url: String,
        form: Vec<(String, String)>,
        headers: Vec<(String, String)>,
    }

    type ScriptedResponseQueue = Arc<Mutex<VecDeque<Result<(u16, String), AppError>>>>;

    #[derive(Clone, Default)]
    struct ScriptedLoungeTransport {
        responses: ScriptedResponseQueue,
        calls: Arc<Mutex<Vec<RecordedCall>>>,
    }

    impl ScriptedLoungeTransport {
        fn new(responses: Vec<Result<(u16, String), AppError>>) -> Self {
            Self {
                responses: Arc::new(Mutex::new(VecDeque::from(responses))),
                calls: Arc::new(Mutex::new(Vec::new())),
            }
        }

        async fn recorded_calls(&self) -> Vec<RecordedCall> {
            self.calls.lock().await.clone()
        }
    }

    impl LoungeTransport for ScriptedLoungeTransport {
        fn post_form<'a>(
            &'a self,
            url: &'a str,
            form: &'a [(&'a str, &'a str)],
            extra_headers: &'a [(&'a str, &'a str)],
        ) -> BoxFuture<'a, Result<(u16, String), AppError>> {
            let url = url.to_owned();
            let form: Vec<(String, String)> =
                form.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())).collect();
            let headers: Vec<(String, String)> =
                extra_headers.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())).collect();
            Box::pin(async move {
                self.calls.lock().await.push(RecordedCall { url, form, headers });
                let next = self.responses.lock().await.pop_front();
                next.unwrap_or_else(|| Err(AppError::bad_gateway("unexpected extra lounge call")))
            })
        }
    }

    fn frame_chunk(json: &str) -> String {
        format!("{}\n{json}\n", json.len())
    }

    #[test]
    fn test_normalize_pairing_code_strips_separators_and_validates_digits() {
        assert_eq!(normalize_pairing_code("123-456-789-012").unwrap(), "123456789012");
        assert_eq!(normalize_pairing_code(" 123 456 789 ").unwrap(), "123456789");
        assert_eq!(normalize_pairing_code("1234567890123456").unwrap(), "1234567890123456");

        assert!(matches!(normalize_pairing_code("12345678"), Err(AppError::BadRequest(_))));
        assert!(matches!(
            normalize_pairing_code("12345678901234567"),
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(normalize_pairing_code("123-456-78a-012"), Err(AppError::BadRequest(_))));
    }

    #[test]
    fn test_lounge_session_debug_redacts_secrets() {
        let session = LoungeSession {
            sid: "SUPER-SECRET-SID".to_owned(),
            gsessionid: "SUPER-SECRET-GSID".to_owned(),
            rid: 5,
            ofs: 3,
            client_id: "client-1".to_owned(),
        };
        let rendered = format!("{session:?}");
        assert!(!rendered.contains("SUPER-SECRET-SID"));
        assert!(!rendered.contains("SUPER-SECRET-GSID"));
        assert!(rendered.contains("[REDACTED]"));
    }

    #[test]
    fn test_pure_parsers_screen_token_availability_and_chunks() {
        let screen = parse_screen_response(
            r#"{"screen":{"screenId":"scr-1","loungeToken":"tok-secret","name":"Living\u0000 Room\n","expiration":"1750000000000"}}"#,
        )
        .unwrap();
        assert_eq!(screen.screen_id, "scr-1");
        assert_eq!(screen.lounge_token, "tok-secret");
        assert_eq!(screen.name, "Living Room");
        assert_eq!(screen.expiration_ms, 1_750_000_000_000);
        assert!(!format!("{screen:?}").contains("tok-secret"));

        assert!(matches!(parse_screen_response("{}"), Err(AppError::BadRequest(_))));

        // Reject control characters and oversized fields
        assert!(matches!(
            parse_screen_response(r#"{"screen":{"screenId":"scr\r\n1","loungeToken":"tok-1"}}"#),
            Err(AppError::BadGateway(_))
        ));
        let oversized = "a".repeat(roche_core::lounge::MAX_LOUNGE_FIELD_LEN + 1);
        assert!(matches!(
            parse_screen_response(&format!(
                r#"{{"screen":{{"screenId":"scr-1","loungeToken":"{oversized}"}}}}"#
            )),
            Err(AppError::BadGateway(_))
        ));

        let tokens = parse_token_batch_response(
            r#"{"screens":[{"screenId":"scr-1","loungeToken":"tok-new","expiration":1760000000000},{"screenId":"bad\nid","loungeToken":"tok-bad"}]}"#,
        )
        .unwrap();
        assert_eq!(tokens.len(), 1);
        assert_eq!(tokens[0].lounge_token, "tok-new");
        assert!(!format!("{:?}", tokens[0]).contains("tok-new"));

        assert!(parse_availability_response(r#"{"screens":[{"status":"online"}]}"#, None).unwrap());
        assert!(
            !parse_availability_response(r#"{"screens":[{"status":"offline"}]}"#, None).unwrap()
        );
        assert!(!parse_availability_response(r#"{"screens":[]}"#, None).unwrap());

        // Stream with nowPlaying + onStateChange omitting videoId, duration, AND currentTime
        let stream = format!(
            "{}{}{}{}",
            frame_chunk(r#"[[0,["c","SID-ABC","",8]],[1,["S","GSID-XYZ"]]]"#),
            frame_chunk(
                r#"[[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"42.5","duration":"213","state":"1"}]]]"#
            ),
            frame_chunk(r#"[[3,["onStateChange",{"currentTime":"55","state":"2"}]]]"#),
            frame_chunk(r#"[[4,["onStateChange",{"state":"3"}]]]"#),
        );
        let parsed = parse_lounge_bind_chunks(&stream);
        assert_eq!(parsed.sid.as_deref(), Some("SID-ABC"));
        assert_eq!(parsed.gsessionid.as_deref(), Some("GSID-XYZ"));
        let pb = bind_state_to_tv_playback(&parsed).unwrap();
        assert_eq!(pb.state, TvPlaybackStatus::Buffering);
        assert_eq!(pb.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert!((pb.current_time - 55.0).abs() < 1e-6);
        assert!((pb.duration - 213.0).abs() < 1e-6);

        let idle = parse_lounge_bind_chunks(&frame_chunk(r#"[[0,["nowPlaying",{}]]]"#));
        let idle_pb = bind_state_to_tv_playback(&idle).unwrap();
        assert_eq!(idle_pb.state, TvPlaybackStatus::Idle);
        assert!(idle_pb.video_id.is_none());
        assert!(idle_pb.current_time.abs() < 1e-6);
        assert!(idle_pb.duration.abs() < 1e-6);
    }

    #[test]
    fn test_parse_lounge_chunks_handles_multiline_utf8_crlf_truncated_and_invalid_ids() {
        // 1. Multi-line pretty-printed JSON + CRLF framing
        let pretty =
            "[\n  [0, [\"c\", \"SID-PRETTY\", \"\", 8]],\n  [1, [\"S\", \"GSID-PRETTY\"]]\n]";
        let crlf_stream = format!("{}\r\n{pretty}\r\n", pretty.len());
        let parsed_pretty = parse_lounge_bind_chunks(&crlf_stream);
        assert_eq!(parsed_pretty.sid.as_deref(), Some("SID-PRETTY"));
        assert_eq!(parsed_pretty.gsessionid.as_deref(), Some("GSID-PRETTY"));

        // 2. Multi-byte UTF-8 / emoji payload framed by Unicode char count instead of byte count
        let emoji_json = r#"[[0,["nowPlaying",{"videoId":"dQw4w9WgXcQ","title":"🎵 日本語 🎬","currentTime":"18","duration":"120","state":"1"}]]]"#;
        let char_framed = format!("{}\n{emoji_json}\n", emoji_json.chars().count());
        let parsed_emoji = parse_lounge_bind_chunks(&char_framed);
        let emoji_pb = bind_state_to_tv_playback(&parsed_emoji).unwrap();
        assert_eq!(emoji_pb.state, TvPlaybackStatus::Playing);
        assert_eq!(emoji_pb.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert!((emoji_pb.current_time - 18.0).abs() < 1e-6);

        // 3. Truncated trailing chunk after valid chunk must not panic and preserves earlier data
        let truncated = format!(
            "{}500\n[[2,[\"nowPlaying\",{{\"videoId\":\"cut-off",
            frame_chunk(r#"[[0,["c","SID-OK","",8]],[1,["S","GSID-OK"]]]"#)
        );
        let parsed_trunc = parse_lounge_bind_chunks(&truncated);
        assert_eq!(parsed_trunc.sid.as_deref(), Some("SID-OK"));
        assert_eq!(parsed_trunc.gsessionid.as_deref(), Some("GSID-OK"));

        // 4. Control chars in SID / GSID are rejected
        let bad_ids = parse_lounge_bind_chunks(&frame_chunk(
            r#"[[0,["c","SID\r\nBAD","",8]],[1,["S","GSID\u0000BAD"]]]"#,
        ));
        assert!(bad_ids.sid.is_none());
        assert!(bad_ids.gsessionid.is_none());
    }

    #[tokio::test]
    async fn test_offline_lounge_transport_returns_bad_gateway() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());
        let err = service.smarttube().pair("123-456-789-012", Some("TV")).await.unwrap_err();
        assert!(matches!(err, AppError::BadGateway(msg) if msg.contains("offline mode")));
    }

    #[tokio::test]
    async fn test_pair_play_queue_control_status_and_retry_on_401_410() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let bind_body = frame_chunk(r#"[[0,["c","SID-1","",8]],[1,["S","GSID-1"]]]"#);
        let bind_body_2 = frame_chunk(r#"[[0,["c","SID-2","",8]],[1,["S","GSID-2"]]]"#);
        let play_resp = frame_chunk(
            r#"[[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"90","duration":"300","state":"1"}]]]"#,
        );
        let pause_resp = frame_chunk(
            r#"[[3,["onStateChange",{"videoId":"dQw4w9WgXcQ","currentTime":"95","duration":"300","state":"2"}]]]"#,
        );

        let transport = ScriptedLoungeTransport::new(vec![
            // 1. pair()
            Ok((
                200,
                r#"{"screen":{"screenId":"scr-living","loungeToken":"tok-1","name":"SmartTube","expiration":9999999999999}}"#
                    .to_owned(),
            )),
            // 2. re-pair same screen_id with custom_name=None -> preserves "Living Room"
            Ok((
                200,
                r#"{"screen":{"screenId":"scr-living","loungeToken":"tok-1","name":"SmartTube Default","expiration":9999999999999}}"#
                    .to_owned(),
            )),
            // 3. play() with BOTH video_id + item_id and start_seconds=None -> bind + setPlaylist using item progress
            Ok((200, bind_body)),
            Ok((200, play_resp)),
            // 4. queue() -> reuses cached session, sends addVideo -> gets 401 -> refreshes token -> re-binds -> succeeds!
            Ok((401, String::new())),
            Ok((
                200,
                r#"{"screens":[{"screenId":"scr-living","loungeToken":"tok-2","expiration":9999999999999}]}"#
                    .to_owned(),
            )),
            Ok((200, bind_body_2)),
            Ok((200, String::new())),
            // 5. control(pause) -> reuses refreshed session SID-2
            Ok((200, pause_resp)),
            // 6. control(seek) + control(volume clamped)
            Ok((200, String::new())),
            Ok((200, String::new())),
            // 7. status() -> offline -> clears session
            Ok((200, r#"{"screens":[{"status":"offline"}]}"#.to_owned())),
        ]);

        let service = RocheService::new(db.clone(), NoopFetcher, Config::default())
            .with_lounge_transport(transport.clone());

        // Pair device with control chars stripped
        let dev =
            service.smarttube().pair("123 456 789 012", Some("Living\x07 Room\n")).await.unwrap();
        assert_eq!(dev.name, "Living Room");
        assert_eq!(db.tv_devices().get(&dev.id).await.unwrap().unwrap().screen_id, "scr-living");

        // Re-pair same screen without custom name preserves custom name and device id
        let repaired = service.smarttube().pair("123-456-789-012", None).await.unwrap();
        assert_eq!(repaired.id, dev.id);
        assert_eq!(repaired.name, "Living Room");

        // Create a YouTube item with 30% progress and 300s duration -> default start_seconds = 90s
        let yt_url = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Test Video",
                url: &yt_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        db.media().upsert_video_metadata(&item.id, Some(yt_url.as_str()), 300).await.unwrap();
        db.items()
            .update(&item.id, None, None, Some(0.30), crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap();

        // Pass BOTH explicit video_id and item_id with start_seconds=None -> still picks up item resume time!
        let play_res = service
            .smarttube()
            .play(&dev.id, Some("dQw4w9WgXcQ"), Some(&item.id), None)
            .await
            .unwrap();
        assert!(play_res.ok);
        assert_eq!(play_res.video_id, "dQw4w9WgXcQ");
        assert_eq!(play_res.playback.as_ref().unwrap().state, TvPlaybackStatus::Playing);

        // Queue triggers 401 -> token refresh -> rebind -> addVideo
        let queue_res =
            service.smarttube().queue(&dev.id, Some("abc12345678"), None).await.unwrap();
        assert!(queue_res.ok);
        assert_eq!(queue_res.video_id, "abc12345678");

        // Verify refreshed token persisted in DB
        let stored = db.tv_devices().get(&dev.id).await.unwrap().unwrap();
        assert_eq!(stored.lounge_token, "tok-2");

        // Control: pause, seek, volume (clamped > 100 -> 100)
        let ctrl =
            service.smarttube().control(&dev.id, TvControlAction::Pause, None, None).await.unwrap();
        assert_eq!(ctrl.playback.unwrap().state, TvPlaybackStatus::Paused);

        let _ = service
            .smarttube()
            .control(&dev.id, TvControlAction::Seek, Some(125.5), None)
            .await
            .unwrap();
        let _ = service
            .smarttube()
            .control(&dev.id, TvControlAction::Volume, None, Some(150))
            .await
            .unwrap();

        // Status offline clears cached session
        let status = service.smarttube().status(&dev.id).await.unwrap();
        assert!(!status.online);
        assert!(status.playback.is_none());
        let session_after_offline = service.lounge_sessions.lock_for(&dev.id).lock().await.clone();
        assert!(session_after_offline.is_none());

        // Inspect recorded calls to verify wire protocol params
        let calls = transport.recorded_calls().await;
        assert_eq!(calls.len(), 12);
        assert!(calls[0].url.ends_with("/pairing/get_screen"));
        assert!(calls[0].headers.contains(&("Origin".to_owned(), LOUNGE_ORIGIN.to_owned())));
        assert!(
            calls[3].headers.contains(&("X-YouTube-LoungeId-Token".to_owned(), "tok-1".to_owned()))
        );
        assert!(calls[3].form.contains(&("req0__sc".to_owned(), "setPlaylist".to_owned())));
        assert!(calls[3].form.contains(&("req0_currentTime".to_owned(), "90".to_owned())));
        assert!(calls[5].url.ends_with("/pairing/get_lounge_token_batch"));
        assert!(calls[7].form.contains(&("req0__sc".to_owned(), "addVideo".to_owned())));
        assert!(!calls[7].url.contains("loungeIdToken="));
        assert!(
            calls[7].headers.contains(&("X-YouTube-LoungeId-Token".to_owned(), "tok-2".to_owned()))
        );
        assert!(calls[8].form.contains(&("req0__sc".to_owned(), "pause".to_owned())));
        assert!(calls[9].form.contains(&("req0__sc".to_owned(), "seekTo".to_owned())));
        assert!(calls[9].form.contains(&("req0_newTime".to_owned(), "125.5".to_owned())));
        assert!(calls[10].form.contains(&("req0__sc".to_owned(), "setVolume".to_owned())));
        assert!(calls[10].form.contains(&("req0_volume".to_owned(), "100".to_owned())));
    }

    #[tokio::test]
    async fn test_status_rebinds_on_empty_get_now_playing_ack_and_proactive_refresh() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let near_expiry_ms = now_utc().timestamp_millis() + 30_000;
        let future_expiry_ms = now_utc().timestamp_millis() + 3_600_000;

        db.tv_devices()
            .upsert_paired(
                "tv-expiring",
                Some("Bedroom TV"),
                "SmartTube TV",
                "scr-bedroom",
                "tok-old",
                near_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();

        let bind_body_1 = frame_chunk(
            r#"[[0,["c","SID-B1","",8]],[1,["S","GSID-B1"]],[2,["nowPlaying",{"videoId":"9bZkp7q19f0","currentTime":"12","duration":"252","state":"1"}]]]"#,
        );
        let bind_body_2 = frame_chunk(
            r#"[[0,["c","SID-B2","",8]],[1,["S","GSID-B2"]],[2,["nowPlaying",{"videoId":"9bZkp7q19f0","currentTime":"48","duration":"252","state":"1"}]]]"#,
        );
        let transport = ScriptedLoungeTransport::new(vec![
            // 1. First status(): proactive refresh -> availability -> bind (has nowPlaying) -> getNowPlaying (empty ack)
            Ok((
                200,
                format!(
                    r#"{{"screens":[{{"screenId":"scr-bedroom","loungeToken":"tok-fresh","expiration":{future_expiry_ms}}}]}}"#
                ),
            )),
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, bind_body_1)),
            Ok((200, String::new())),
            // 2. Second status() on cached session: availability -> getNowPlaying (empty ack) -> fresh rebind returns updated nowPlaying!
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, String::new())),
            Ok((200, bind_body_2)),
        ]);

        let service = RocheService::new(db.clone(), NoopFetcher, Config::default())
            .with_lounge_transport(transport.clone());

        let status1 = service.smarttube().status("tv-expiring").await.unwrap();
        assert!(status1.online);
        let pb1 = status1.playback.unwrap();
        assert_eq!(pb1.state, TvPlaybackStatus::Playing);
        assert_eq!(pb1.video_id.as_deref(), Some("9bZkp7q19f0"));
        assert!((pb1.current_time - 12.0).abs() < 1e-6);

        // Second status poll hits cached session -> empty getNowPlaying ack -> fresh bind -> live 48s playback!
        let status2 = service.smarttube().status("tv-expiring").await.unwrap();
        assert!(status2.online);
        let pb2 = status2.playback.unwrap();
        assert_eq!(pb2.state, TvPlaybackStatus::Playing);
        assert!((pb2.current_time - 48.0).abs() < 1e-6);

        let stored = db.tv_devices().get("tv-expiring").await.unwrap().unwrap();
        assert_eq!(stored.lounge_token, "tok-fresh");

        // Validation errors (including upper bound cap) without making transport calls
        assert!(matches!(
            service.smarttube().play("tv-expiring", None, None, None).await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service.smarttube().play("tv-expiring", Some("bad id with spaces"), None, None).await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service
                .smarttube()
                .play("tv-expiring", Some("9bZkp7q19f0"), None, Some(1_000_001.0))
                .await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service.smarttube().control("tv-expiring", TvControlAction::Seek, None, None).await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service
                .smarttube()
                .control("tv-expiring", TvControlAction::Seek, Some(-5.0), None)
                .await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service
                .smarttube()
                .control("tv-expiring", TvControlAction::Seek, Some(1_000_001.0), None)
                .await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service.smarttube().control("tv-expiring", TvControlAction::Volume, None, None).await,
            Err(AppError::BadRequest(_))
        ));
        assert!(matches!(
            service.smarttube().delete("missing-tv").await,
            Err(AppError::NotFound(_))
        ));

        let calls = transport.recorded_calls().await;
        assert_eq!(calls.len(), 7);
        assert!(calls[0].url.ends_with("/pairing/get_lounge_token_batch"));
        assert!(calls[1].url.ends_with("/pairing/get_screen_availability"));
        assert!(calls[1].form.contains(&("lounge_token".to_owned(), "tok-fresh".to_owned())));
        assert!(calls[3].form.contains(&("req0__sc".to_owned(), "getNowPlaying".to_owned())));
        assert!(calls[5].form.contains(&("req0__sc".to_owned(), "getNowPlaying".to_owned())));
        assert!(calls[6].form.contains(&("count".to_owned(), "0".to_owned())));
        // Stable client_id across rebinds prevents TV "Connected to Roche" toast spam.
        assert!(calls[2].url.contains("id=roche-tv-expiring"));
        assert!(calls[6].url.contains("id=roche-tv-expiring"));
        assert!(!calls[2].url.contains("loungeIdToken="));

        // Delete removes both DB row and session map entry
        service.smarttube().delete("tv-expiring").await.unwrap();
        assert!(!service.lounge_sessions.contains_key("tv-expiring"));
    }

    #[tokio::test]
    async fn test_mutating_commands_ignore_stale_bind_playback_and_handle_screen_disconnected() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let future_expiry_ms = now_utc().timestamp_millis() + 3_600_000;
        db.tv_devices()
            .upsert_paired(
                "tv-proto",
                Some("Living Room TV"),
                "SmartTube TV",
                "scr-proto",
                "tok-proto",
                future_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();

        let stale_bind = frame_chunk(
            r#"[[0,["c","SID-P1","",8]],[1,["S","GSID-P1"]],[2,["nowPlaying",{"videoId":"aaaaaaaaaaa","currentTime":"120","duration":"600","state":"1"}]]]"#,
        );
        let disconnected_bind = frame_chunk(
            r#"[[0,["c","SID-P2","",8]],[1,["S","GSID-P2"]],[2,["loungeScreenDisconnected",{}]]]"#,
        );
        let disconnected_cmd = frame_chunk(r#"[[3,["loungeScreenDisconnected",{}]]]"#);

        let transport = ScriptedLoungeTransport::new(vec![
            // 1. play() Video B: bind carries stale Video A state; setPlaylist ACK is empty -> playback must be None!
            Ok((200, stale_bind)),
            Ok((200, String::new())),
            // 2. control(pause) on cached session receives loungeScreenDisconnected -> BadGateway + clears session
            Ok((200, disconnected_cmd)),
            // 3. status() gets online availability but bind emits loungeScreenDisconnected -> online: false + no cached session
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, disconnected_bind.clone())),
            // 4. play() when bind emits loungeScreenDisconnected -> BadGateway immediately (no setPlaylist sent!)
            Ok((200, disconnected_bind)),
        ]);
        let service = RocheService::new(db, NoopFetcher, Config::default())
            .with_lounge_transport(transport.clone());

        let play_res =
            service.smarttube().play("tv-proto", Some("bbbbbbbbbbb"), None, None).await.unwrap();
        assert!(play_res.ok);
        assert_eq!(play_res.video_id, "bbbbbbbbbbb");
        assert!(
            play_res.playback.is_none(),
            "mutating command must not return pre-command Video A playback from bind"
        );

        let pause_err = service
            .smarttube()
            .control("tv-proto", TvControlAction::Pause, None, None)
            .await
            .unwrap_err();
        assert!(matches!(pause_err, AppError::BadGateway(msg) if msg.contains("disconnected")));
        assert!(service.lounge_sessions.lock_for("tv-proto").lock().await.is_none());

        let status = service.smarttube().status("tv-proto").await.unwrap();
        assert!(!status.online);
        assert!(status.playback.is_none());
        assert!(service.lounge_sessions.lock_for("tv-proto").lock().await.is_none());

        let play_disc_err = service
            .smarttube()
            .play("tv-proto", Some("ccccccccccc"), None, None)
            .await
            .unwrap_err();
        assert!(matches!(play_disc_err, AppError::BadGateway(msg) if msg.contains("disconnected")));
        assert_eq!(transport.recorded_calls().await.len(), 6);
    }

    #[tokio::test]
    async fn test_lock_device_cleans_up_not_found_and_observes_concurrent_delete() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let future_expiry_ms = now_utc().timestamp_millis() + 3_600_000;
        db.tv_devices()
            .upsert_paired(
                "tv-race",
                Some("Den TV"),
                "SmartTube TV",
                "scr-den",
                "tok-initial",
                future_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();

        let transport = ScriptedLoungeTransport::new(vec![]);
        let service = Arc::new(
            RocheService::new(db.clone(), NoopFetcher, Config::default())
                .with_lounge_transport(transport.clone()),
        );

        // Missing device returns 404 without leaking a lounge_sessions map entry.
        assert!(matches!(
            service.smarttube().status("tv-does-not-exist").await,
            Err(AppError::NotFound(_))
        ));
        assert!(matches!(
            service
                .smarttube()
                .control("tv-does-not-exist", TvControlAction::Play, None, None)
                .await,
            Err(AppError::NotFound(_))
        ));
        assert!(!service.lounge_sessions.contains_key("tv-does-not-exist"));

        // Hold the device lock, delete the DB row under the lock, and ensure a waiting status()
        // reloads post-lock, returns NotFound, makes zero transport calls, and cleans up the map.
        let lock = service.lounge_sessions.lock_for("tv-race");
        let guard = lock.lock_owned().await;

        let svc_waiter = Arc::clone(&service);
        let waiter = tokio::spawn(async move { svc_waiter.smarttube().status("tv-race").await });
        tokio::task::yield_now().await;

        assert!(db.tv_devices().delete("tv-race").await.unwrap());
        service.lounge_sessions.remove("tv-race");
        drop(guard);

        let err = waiter.await.unwrap();
        assert!(matches!(err, Err(AppError::NotFound(_))));
        assert!(transport.recorded_calls().await.is_empty());
        assert!(!service.lounge_sessions.contains_key("tv-race"));
    }

    #[tokio::test]
    async fn test_smarttube_play_falls_back_to_linked_youtube_and_group_progress() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let future_expiry_ms = now_utc().timestamp_millis() + 3_600_000;
        db.tv_devices()
            .upsert_paired(
                "tv-sim",
                Some("Living Room TV"),
                "SmartTube TV",
                "scr-sim",
                "tok-sim",
                future_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();

        let pod_feed = db
            .feeds()
            .create(
                crate::db::FeedType::Podcast,
                &url::Url::parse("https://pod-tv.example.com/feed.xml").unwrap(),
                Some("Pod TV"),
                None,
            )
            .await
            .unwrap();
        let pod_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Ep TV",
                url: &url::Url::parse("https://pod-tv.example.com/ep1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: crate::db::ContentType::Audio,
            })
            .await
            .unwrap();
        let yt_feed = db
            .feeds()
            .create(
                crate::db::FeedType::Youtube,
                &url::Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC9234567890123456789012",
                )
                .unwrap(),
                Some("YT TV"),
                None,
            )
            .await
            .unwrap();
        let yt_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Ep TV Video",
                url: &url::Url::parse("https://www.youtube.com/watch?v=9bZkp7q19f0").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: crate::db::ContentType::Video,
            })
            .await
            .unwrap();
        // Set video duration = 2000s and set progress = 0.25 on the YouTube sibling (Podcast has 0.0).
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('video-meta:yt-tv', ?, 'video', 'https://www.youtube.com/watch?v=9bZkp7q19f0', 2000)",
        )
        .bind(&yt_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        db.items()
            .update(&yt_item.id, None, None, Some(0.25), crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap();
        db.simulcast()
            .link_entries(
                &pod_item.id,
                &yt_item.id,
                roche_core::simulcast::EntryLinkOrigin::Manual,
                None,
            )
            .await
            .unwrap();

        let bind_body = frame_chunk(r#"[[0,["c","SID-SIM","",8]],[1,["S","GSID-SIM"]]]"#);
        let play_body = frame_chunk(
            r#"[[0,["nowPlaying",{"videoId":"9bZkp7q19f0","currentTime":"500","duration":"2000","state":"1"}]]]"#,
        );
        let play_body_newer = frame_chunk(
            r#"[[0,["nowPlaying",{"videoId":"9bZkp7q19f0","currentTime":"1000","duration":"2000","state":"1"}]]]"#,
        );
        let transport = ScriptedLoungeTransport::new(vec![
            Ok((200, bind_body)),
            Ok((200, play_body)),
            Ok((200, play_body_newer.clone())),
            Ok((200, play_body_newer)),
        ]);
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default())
            .with_lounge_transport(transport.clone());

        // 1. Casting with `item_id = pod_item.id` (no explicit video_id) resolves linked YouTube ID
        //    AND resumes at 0.25 * 2000s = 500s!
        let res = service.smarttube().play("tv-sim", None, Some(&pod_item.id), None).await.unwrap();
        assert_eq!(res.video_id, "9bZkp7q19f0");

        // 2. MAJOR-1: `yt_item` has older 0.10 progress (2000s) and linked `pod_item` has newer
        //    0.50 progress (1800s). Casting from `yt_item` (with or without explicit video_id) must
        //    NOT short-circuit on yt_item's older 0.10 progress — it resumes at 0.50 * 2000s = 1000s!
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:pod-tv', ?, 'audio', 'https://cdn.example.com/ep-tv.mp3', 1800)",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "UPDATE entry_state SET progress = 0.10, interaction_updated_at = '2026-12-01T10:00:00+00:00'
             WHERE entry_id = ?",
        )
        .bind(&yt_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "UPDATE entry_state SET progress = 0.50, interaction_updated_at = '2026-12-01T12:00:00+00:00'
             WHERE entry_id = ?",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();

        let res_item_only =
            service.smarttube().play("tv-sim", None, Some(&yt_item.id), None).await.unwrap();
        assert_eq!(res_item_only.video_id, "9bZkp7q19f0");

        let res_explicit_vid = service
            .smarttube()
            .play("tv-sim", Some("9bZkp7q19f0"), Some(&yt_item.id), None)
            .await
            .unwrap();
        assert_eq!(res_explicit_vid.video_id, "9bZkp7q19f0");

        let calls = transport.recorded_calls().await;
        assert!(calls[1].form.contains(&("req0_videoId".to_owned(), "9bZkp7q19f0".to_owned())));
        assert!(calls[1].form.contains(&("req0_currentTime".to_owned(), "500".to_owned())));
        assert!(calls[2].form.contains(&("req0_currentTime".to_owned(), "1000".to_owned())));
        assert!(calls[3].form.contains(&("req0_currentTime".to_owned(), "1000".to_owned())));
    }

    #[tokio::test]
    async fn test_status_enriches_playback_from_db_and_cached_oembed_with_volume() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct CountingOembedFetcher {
            calls: Arc<AtomicUsize>,
            body: String,
        }

        impl crate::ingest::FeedFetcher for CountingOembedFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl Future<Output = anyhow::Result<String>> {
                self.calls.fetch_add(1, Ordering::SeqCst);
                let body = self.body.clone();
                async move { Ok(body) }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let future_expiry_ms = now_utc().timestamp_millis() + 3_600_000;
        db.tv_devices()
            .upsert_paired(
                "tv-meta",
                Some("Living Room TV"),
                "SmartTube",
                "scr-meta",
                "tok-meta",
                future_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();

        let yt_feed = db
            .feeds()
            .create(
                crate::db::FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
                )
                .unwrap(),
                Some("Subscribed Channel"),
                None,
            )
            .await
            .unwrap();
        let db_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "In Library Video",
                url: &Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        let bind_db_vid = frame_chunk(
            r#"[[0,["c","SID-1","",8]],[1,["S","GSID-1"]],[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"30","duration":"210","state":"1"}]],[3,["onVolumeChanged",{"volume":"72"}]]]"#,
        );
        let cmd_ext_vid = frame_chunk(
            r#"[[4,["nowPlaying",{"videoId":"9bZkp7q19f0","currentTime":"15","duration":"180","state":"2"}]]]"#,
        );
        let transport = ScriptedLoungeTransport::new(vec![
            // Poll 1: DB video -> availability + bind + empty getNowPlaying
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, bind_db_vid)),
            Ok((200, String::new())),
            // Poll 2: External video (not in DB) -> availability + getNowPlaying
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, cmd_ext_vid.clone())),
            // Poll 3: Same external video -> oEmbed served from cache!
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, cmd_ext_vid)),
        ]);

        let oembed_calls = Arc::new(AtomicUsize::new(0));
        let fetcher = CountingOembedFetcher {
            calls: Arc::clone(&oembed_calls),
            body: r#"{"title":"External TV Talk","author_name":"External Creator"}"#.to_owned(),
        };
        let service =
            RocheService::new(db, fetcher, Config::default()).with_lounge_transport(transport);

        // 1. Video present in Roche DB -> resolved locally with zero oEmbed calls
        let s1 = service.smarttube().status("tv-meta").await.unwrap();
        assert!(s1.online);
        assert_eq!(s1.volume, Some(72));
        let pb1 = s1.playback.unwrap();
        assert_eq!(pb1.item_id.as_deref(), Some(db_item.id.as_str()));
        assert_eq!(pb1.title.as_deref(), Some("In Library Video"));
        assert_eq!(pb1.channel.as_deref(), Some("Subscribed Channel"));
        assert_eq!(oembed_calls.load(Ordering::SeqCst), 0);

        // 2. External video not in DB -> resolved via oEmbed once
        let s2 = service.smarttube().status("tv-meta").await.unwrap();
        let pb2 = s2.playback.unwrap();
        assert_eq!(pb2.state, TvPlaybackStatus::Paused);
        assert_eq!(pb2.item_id, None);
        assert_eq!(pb2.title.as_deref(), Some("External TV Talk"));
        assert_eq!(pb2.channel.as_deref(), Some("External Creator"));
        assert_eq!(oembed_calls.load(Ordering::SeqCst), 1);

        // 3. Repeated poll hits oEmbed cache (still 1 HTTP call total)
        let s3 = service.smarttube().status("tv-meta").await.unwrap();
        let pb3 = s3.playback.unwrap();
        assert_eq!(pb3.title.as_deref(), Some("External TV Talk"));
        assert_eq!(pb3.channel.as_deref(), Some("External Creator"));
        assert_eq!(oembed_calls.load(Ordering::SeqCst), 1);
    }

    #[tokio::test]
    async fn test_status_handles_statusless_now_playing_partial_db_404_cache_and_offline() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct ScriptedOembedFetcher {
            calls: Arc<AtomicUsize>,
            mode: Arc<Mutex<VecDeque<anyhow::Result<String>>>>,
        }

        impl crate::ingest::FeedFetcher for ScriptedOembedFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl Future<Output = anyhow::Result<String>> {
                self.calls.fetch_add(1, Ordering::SeqCst);
                let mode = Arc::clone(&self.mode);
                async move {
                    mode.lock()
                        .await
                        .pop_front()
                        .unwrap_or_else(|| Err(anyhow::anyhow!("unexpected oEmbed fetch")))
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let future_expiry_ms = now_utc().timestamp_millis() + 3_600_000;
        db.tv_devices()
            .upsert_paired(
                "tv-edge",
                Some("Bedroom TV"),
                "SmartTube",
                "scr-edge",
                "tok-edge",
                future_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();

        // Saved YouTube item without a feed (feed_title == None) -> partial DB match
        let saved_item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Saved Without Feed",
                url: &Url::parse("https://www.youtube.com/watch?v=abcdefghijk").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // Status-less nowPlaying (no `"state"` field) for saved item
        let bind_statusless = frame_chunk(
            r#"[[0,["c","SID-E1","",8]],[1,["S","GSID-E1"]],[2,["nowPlaying",{"videoId":"abcdefghijk","currentTime":"42","duration":"120"}]]]"#,
        );
        // External video whose oEmbed returns 404 (authoritative miss -> negative cached)
        let cmd_404 = frame_chunk(
            r#"[[3,["nowPlaying",{"videoId":"404VideoId1","currentTime":"5","duration":"60","state":"1"}]]]"#,
        );
        // Time-only frame with no videoId/state -> must NOT fabricate Idle
        let time_only = parse_lounge_bind_chunks(&frame_chunk(
            r#"[[5,["onStateChange",{"currentTime":"99"}]]]"#,
        ));
        assert!(bind_state_to_tv_playback(&time_only).is_none());

        let transport = ScriptedLoungeTransport::new(vec![
            // Poll 1: statusless saved item
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, bind_statusless)),
            Ok((200, String::new())),
            // Poll 2: 404 video (fetches oEmbed once -> 404)
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, cmd_404.clone())),
            // Poll 3: same 404 video (negative-cached -> 0 fetches)
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((200, cmd_404)),
        ]);

        let oembed_calls = Arc::new(AtomicUsize::new(0));
        let fetcher = ScriptedOembedFetcher {
            calls: Arc::clone(&oembed_calls),
            mode: Arc::new(Mutex::new(VecDeque::from([
                Ok(r#"{"title":"Oembed Title Ignored","author_name":"Backfilled Channel"}"#
                    .to_owned()),
                Err(anyhow::Error::new(HttpFetchError::HttpStatus {
                    status: reqwest::StatusCode::NOT_FOUND,
                })),
            ]))),
        };
        let service =
            RocheService::new(db, fetcher, Config::default()).with_lounge_transport(transport);

        // 1. Status-less nowPlaying defaults to Playing; keeps DB item_id/title & backfills channel
        let s1 = service.smarttube().status("tv-edge").await.unwrap();
        let pb1 = s1.playback.unwrap();
        assert_eq!(pb1.state, TvPlaybackStatus::Playing);
        assert_eq!(pb1.item_id.as_deref(), Some(saved_item.id.as_str()));
        assert_eq!(pb1.title.as_deref(), Some("Saved Without Feed"));
        assert_eq!(pb1.channel.as_deref(), Some("Backfilled Channel"));
        assert_eq!(oembed_calls.load(Ordering::SeqCst), 1);

        // 2 & 3. Authoritative 404 negative-cached across repeated polls
        let s2 = service.smarttube().status("tv-edge").await.unwrap();
        assert!(s2.playback.unwrap().title.is_none());
        assert_eq!(oembed_calls.load(Ordering::SeqCst), 2);
        let s3 = service.smarttube().status("tv-edge").await.unwrap();
        assert!(s3.playback.unwrap().title.is_none());
        assert_eq!(oembed_calls.load(Ordering::SeqCst), 2);

        // 4. Offline service skips oEmbed fetch completely and still returns raw playback
        let offline_db = Db::connect("sqlite::memory:").await.unwrap();
        offline_db
            .tv_devices()
            .upsert_paired(
                "tv-off",
                Some("Offline TV"),
                "SmartTube",
                "scr-off",
                "tok-off",
                future_expiry_ms,
                "2026-12-06T00:00:00Z",
            )
            .await
            .unwrap();
        let offline_cfg = Config::default();
        let offline_media = crate::media::MediaStore::new(&offline_cfg.storage.media_dir);
        let offline_transport = ScriptedLoungeTransport::new(vec![
            Ok((200, r#"{"screens":[{"status":"online"}]}"#.to_owned())),
            Ok((
                200,
                frame_chunk(
                    r#"[[0,["c","SID-O1","",8]],[1,["S","GSID-O1"]],[2,["nowPlaying",{"videoId":"offVideoId1","currentTime":"10","duration":"90","state":"1"}]]]"#,
                ),
            )),
            Ok((200, String::new())),
        ]);
        let offline_parts = crate::service::ServiceRuntimeParts {
            video_downloader: crate::service::DynVideoDownloader::online(
                offline_cfg.media.clone(),
                offline_media.clone(),
            ),
            media_store: offline_media,
            fetcher: crate::ingest::DynFeedFetcher::offline(),
            artist_enricher: crate::service::ArtistEnricher::disabled(),
            lounge_transport: DynLoungeTransport::new(offline_transport),
        };
        let offline_service = RocheService::with_parts(offline_db, offline_cfg, offline_parts);
        let s_off = offline_service.smarttube().status("tv-off").await.unwrap();
        let pb_off = s_off.playback.unwrap();
        assert_eq!(pb_off.video_id.as_deref(), Some("offVideoId1"));
        assert!(pb_off.title.is_none());
    }
}
