use std::{collections::HashMap, fmt, future::Future, pin::Pin, sync::Arc, time::Duration};

use roche_core::media_urls::{extract_youtube_video_id, is_valid_youtube_video_id};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{AppError, RocheService};
use crate::{
    content::{HttpFetchError, SafeHttpClient},
    db::{TvDeviceRow, TvDeviceSummary},
    util::clock::now_utc,
};

const LOUNGE_BASE_URL: &str = "https://www.youtube.com/api/lounge";
const LOUNGE_ORIGIN: &str = "https://www.youtube.com";
const DEFAULT_TV_NAME: &str = "Linked TV";
const MAX_TV_NAME_CHARS: usize = 120;
const MAX_LOUNGE_FIELD_LEN: usize = 2048;
const MAX_PLAYBACK_SECONDS: f64 = 1_000_000.0;
const PROACTIVE_TOKEN_REFRESH_MARGIN_MS: i64 = 60_000;

type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;
type DeviceSessionLock = Arc<tokio::sync::Mutex<Option<LoungeSession>>>;
type LoungeCommandSpec = (&'static str, Vec<(&'static str, String)>);

/// Transport abstraction for `YouTube` Lounge / `SmartTube` HTTP form-POST calls.
pub trait LoungeTransport: Send + Sync + 'static {
    fn post_form<'a>(
        &'a self,
        url: &'a str,
        form: &'a [(&'a str, &'a str)],
        extra_headers: &'a [(&'a str, &'a str)],
    ) -> BoxFuture<'a, Result<(u16, String), AppError>>;
}

/// Type-erased, cheaply cloneable [`LoungeTransport`] handle stored on [`RocheService`].
#[derive(Clone)]
pub struct DynLoungeTransport(Arc<dyn LoungeTransport>);

impl fmt::Debug for DynLoungeTransport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_tuple("DynLoungeTransport").field(&"<dyn LoungeTransport>").finish()
    }
}

impl DynLoungeTransport {
    #[must_use]
    pub fn new(transport: impl LoungeTransport) -> Self {
        Self(Arc::new(transport))
    }

    pub async fn post_form(
        &self,
        url: &str,
        form: &[(&str, &str)],
        extra_headers: &[(&str, &str)],
    ) -> Result<(u16, String), AppError> {
        self.0.post_form(url, form, extra_headers).await
    }
}

/// Live [`LoungeTransport`] backed by [`SafeHttpClient`].
#[derive(Debug, Clone)]
pub struct OnlineLoungeTransport {
    client: SafeHttpClient,
}

impl OnlineLoungeTransport {
    pub fn new() -> Result<Self, HttpFetchError> {
        Ok(Self { client: SafeHttpClient::new_no_redirect(Duration::from_secs(15))? })
    }
}

impl LoungeTransport for OnlineLoungeTransport {
    fn post_form<'a>(
        &'a self,
        url: &'a str,
        form: &'a [(&'a str, &'a str)],
        extra_headers: &'a [(&'a str, &'a str)],
    ) -> BoxFuture<'a, Result<(u16, String), AppError>> {
        Box::pin(async move {
            self.client.post_form_text_with_status(url, form, extra_headers).await.map_err(|err| {
                let safe =
                    crate::util::url_guard::sanitize_upstream_error(&anyhow::Error::from(err));
                tracing::warn!(error = %safe, "TV Lounge HTTP request failed");
                AppError::bad_gateway(format!("TV request failed: {safe}"))
            })
        })
    }
}

/// Fail-closed null-object [`LoungeTransport`] used when `server.network_mode = "offline"`.
#[derive(Debug, Default, Clone, Copy)]
pub struct OfflineLoungeTransport;

impl LoungeTransport for OfflineLoungeTransport {
    fn post_form<'a>(
        &'a self,
        _url: &'a str,
        _form: &'a [(&'a str, &'a str)],
        _extra_headers: &'a [(&'a str, &'a str)],
    ) -> BoxFuture<'a, Result<(u16, String), AppError>> {
        Box::pin(std::future::ready(Err(AppError::bad_gateway(
            "TV casting is unavailable in offline mode",
        ))))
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
#[derive(Debug, Clone, Default)]
pub struct LoungeSessionStore {
    devices: Arc<std::sync::Mutex<HashMap<String, DeviceSessionLock>>>,
}

impl LoungeSessionStore {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    fn lock_for(&self, device_id: &str) -> DeviceSessionLock {
        let mut map = self.devices.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        Arc::clone(
            map.entry(device_id.to_owned())
                .or_insert_with(|| Arc::new(tokio::sync::Mutex::new(None))),
        )
    }

    fn remove_entry(&self, device_id: &str) {
        let mut map = self.devices.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        map.remove(device_id);
    }

    fn remove_entry_if_unshared(&self, device_id: &str, expected: &DeviceSessionLock) {
        let mut map = self.devices.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        // Caller holds `expected` and an `OwnedMutexGuard` for it, so strong_count == 3 means
        // only this map entry plus the caller hold references to this mutex.
        let should_remove = map
            .get(device_id)
            .is_some_and(|entry| Arc::ptr_eq(entry, expected) && Arc::strong_count(entry) == 3);
        if should_remove {
            map.remove(device_id);
        }
    }
}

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
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "TvStatusResponse"))]
pub struct TvDeviceStatus {
    pub device_id: String,
    pub online: bool,
    pub playback: Option<TvPlaybackState>,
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

#[derive(Clone, PartialEq, Eq)]
pub struct ParsedScreen {
    pub screen_id: String,
    pub lounge_token: String,
    pub name: Option<String>,
    pub expiration: i64,
}

impl fmt::Debug for ParsedScreen {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ParsedScreen")
            .field("screen_id", &self.screen_id)
            .field("lounge_token", &"[REDACTED]")
            .field("name", &self.name)
            .field("expiration", &self.expiration)
            .finish()
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct RefreshedScreenToken {
    pub screen_id: String,
    pub lounge_token: String,
    pub expiration: i64,
}

impl fmt::Debug for RefreshedScreenToken {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RefreshedScreenToken")
            .field("screen_id", &self.screen_id)
            .field("lounge_token", &"[REDACTED]")
            .field("expiration", &self.expiration)
            .finish()
    }
}

#[derive(Debug, Default, Clone, PartialEq)]
pub struct ParsedLoungeChunks {
    pub sid: Option<String>,
    pub gsessionid: Option<String>,
    pub playback: Option<TvPlaybackState>,
}

enum AvailabilityProbe {
    Online,
    Offline,
    TokenExpired,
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
        let fallback_name = screen
            .name
            .as_deref()
            .and_then(sanitize_tv_name)
            .unwrap_or_else(|| DEFAULT_TV_NAME.to_owned());
        let new_id = Uuid::new_v4().to_string();
        let now = now_utc().to_rfc3339();
        let row = self
            .service
            .db
            .tv_devices()
            .upsert_paired(
                &new_id,
                clean_custom_name.as_deref(),
                &fallback_name,
                &screen.screen_id,
                &screen.lounge_token,
                screen.expiration,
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
        self.service.lounge_sessions.remove_entry(id);
        drop(session_guard);
        if !deleted {
            return Err(AppError::not_found("TV device not found"));
        }
        Ok(())
    }

    pub async fn status(&self, id: &str) -> Result<TvDeviceStatus, AppError> {
        let (mut device, mut session_guard) = self.lock_device(id).await?;
        device = self.refresh_token_if_expiring_locked(device, &mut session_guard).await?;

        let is_online = match self.probe_availability(&device.lounge_token).await? {
            AvailabilityProbe::Online => true,
            AvailabilityProbe::Offline => false,
            AvailabilityProbe::TokenExpired => {
                device = self.refresh_token_locked(&device, &mut session_guard).await?;
                matches!(
                    self.probe_availability(&device.lounge_token).await?,
                    AvailabilityProbe::Online
                )
            }
        };

        if !is_online {
            *session_guard = None;
            return Ok(TvDeviceStatus { device_id: device.id, online: false, playback: None });
        }

        let had_cached_session = session_guard.is_some();
        let (device, mut playback) =
            self.bind_and_send_locked(device, &mut session_guard, "getNowPlaying", &[]).await?;
        let device_id = device.id.clone();
        if playback.is_none() && had_cached_session {
            playback = self.rebind_for_playback_locked(device, &mut session_guard).await?;
        }
        drop(session_guard);
        Ok(TvDeviceStatus { device_id, online: true, playback })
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
        let (_, playback) =
            self.bind_and_send_locked(device, &mut session_guard, "setPlaylist", &params).await?;
        drop(session_guard);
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
        let _ = self.bind_and_send_locked(device, &mut session_guard, "addVideo", &params).await?;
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
        let (_, playback) =
            self.bind_and_send_locked(device, &mut session_guard, sc, &params).await?;
        drop(session_guard);
        Ok(TvControlResult { ok: true, playback })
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
            .update_token(&device.id, &refreshed.lounge_token, refreshed.expiration, &now)
            .await?;

        Ok(TvDeviceRow {
            id: device.id.clone(),
            name: device.name.clone(),
            screen_id: device.screen_id.clone(),
            lounge_token: refreshed.lounge_token,
            token_expires_at: refreshed.expiration,
            created_at: device.created_at.clone(),
            updated_at: now,
        })
    }

    async fn probe_availability(&self, lounge_token: &str) -> Result<AvailabilityProbe, AppError> {
        let url = format!("{LOUNGE_BASE_URL}/pairing/get_screen_availability");
        let (status, body) = self
            .service
            .lounge_transport
            .post_form(&url, &[("lounge_token", lounge_token)], &[("Origin", LOUNGE_ORIGIN)])
            .await?;
        if matches!(status, 400 | 401 | 410) {
            return Ok(AvailabilityProbe::TokenExpired);
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV availability check failed with HTTP {status}"
            )));
        }
        if parse_availability_response(&body)? {
            Ok(AvailabilityProbe::Online)
        } else {
            Ok(AvailabilityProbe::Offline)
        }
    }

    async fn lock_device(
        &self,
        id: &str,
    ) -> Result<(TvDeviceRow, tokio::sync::OwnedMutexGuard<Option<LoungeSession>>), AppError> {
        let device_lock = self.service.lounge_sessions.lock_for(id);
        let guard = Arc::clone(&device_lock).lock_owned().await;
        match self.get_device(id).await {
            Ok(device) => Ok((device, guard)),
            Err(err) => {
                if matches!(err, AppError::NotFound(_)) {
                    self.service.lounge_sessions.remove_entry_if_unshared(id, &device_lock);
                }
                drop(guard);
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

    async fn bind_session(
        &self,
        device: &TvDeviceRow,
    ) -> Result<Result<(LoungeSession, Option<TvPlaybackState>), u16>, AppError> {
        let client_id = Uuid::new_v4().to_string();
        let bind_url = build_bind_url(&client_id, &device.lounge_token, None);
        let headers =
            [("Origin", LOUNGE_ORIGIN), ("X-YouTube-LoungeId-Token", device.lounge_token.as_str())];
        let (status, body) =
            self.service.lounge_transport.post_form(&bind_url, &[("count", "0")], &headers).await?;

        if matches!(status, 400 | 401 | 410) {
            return Ok(Err(status));
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV session bind failed with HTTP {status}"
            )));
        }

        let parsed = parse_lounge_chunks(&body);
        let (Some(sid), Some(gsessionid)) = (parsed.sid, parsed.gsessionid) else {
            return Err(AppError::bad_gateway(
                "TV session bind response did not contain session IDs",
            ));
        };
        let session = LoungeSession { sid, gsessionid, rid: 2, ofs: 0, client_id };
        Ok(Ok((session, parsed.playback)))
    }

    async fn rebind_for_playback_locked(
        &self,
        mut device: TvDeviceRow,
        session_guard: &mut Option<LoungeSession>,
    ) -> Result<Option<TvPlaybackState>, AppError> {
        for attempt in 0..2 {
            match self.bind_session(&device).await? {
                Ok((session, playback)) => {
                    *session_guard = Some(session);
                    return Ok(playback);
                }
                Err(_) if attempt == 0 => {
                    device = self.refresh_token_locked(&device, session_guard).await?;
                }
                Err(status) => {
                    *session_guard = None;
                    return Err(AppError::bad_gateway(format!(
                        "TV session bind failed with HTTP {status}"
                    )));
                }
            }
        }
        Ok(None)
    }

    async fn send_command_on_session(
        &self,
        device: &TvDeviceRow,
        session: &LoungeSession,
        sc: &str,
        params: &[(&str, String)],
    ) -> Result<Result<ParsedLoungeChunks, u16>, AppError> {
        let cmd_url = build_bind_url(&session.client_id, &device.lounge_token, Some(session));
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
            return Ok(Err(status));
        }
        if !(200..300).contains(&status) {
            return Err(AppError::bad_gateway(format!(
                "TV command '{sc}' failed with HTTP {status}"
            )));
        }

        Ok(Ok(parse_lounge_chunks(&body)))
    }

    async fn bind_and_send_locked(
        &self,
        mut device: TvDeviceRow,
        session_guard: &mut Option<LoungeSession>,
        sc: &str,
        params: &[(&str, String)],
    ) -> Result<(TvDeviceRow, Option<TvPlaybackState>), AppError> {
        device = self.refresh_token_if_expiring_locked(device, session_guard).await?;

        for attempt in 0..2 {
            let (mut session, bind_playback) = if let Some(cached) = session_guard.clone() {
                (cached, None)
            } else {
                match self.bind_session(&device).await? {
                    Ok(bound) => bound,
                    Err(_) if attempt == 0 => {
                        device = self.refresh_token_locked(&device, session_guard).await?;
                        continue;
                    }
                    Err(status) => {
                        *session_guard = None;
                        return Err(AppError::bad_gateway(format!(
                            "TV session bind failed with HTTP {status}"
                        )));
                    }
                }
            };

            match self.send_command_on_session(&device, &session, sc, params).await? {
                Ok(parsed) => {
                    session.rid = session.rid.saturating_add(1);
                    session.ofs = session.ofs.saturating_add(1);
                    if let Some(new_sid) = parsed.sid {
                        session.sid = new_sid;
                    }
                    if let Some(new_gsid) = parsed.gsessionid {
                        session.gsessionid = new_gsid;
                    }
                    *session_guard = Some(session);
                    return Ok((device, parsed.playback.or(bind_playback)));
                }
                Err(_) if attempt == 0 => {
                    device = self.refresh_token_locked(&device, session_guard).await?;
                }
                Err(status) => {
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
                (None, Some(id)) => self
                    .service
                    .items()
                    .get(id)
                    .await
                    .ok()
                    .and_then(|detail| compute_item_resume_seconds(&detail.item)),
                (None, None) => None,
            };
            return Ok((raw_vid.to_owned(), resolved_start));
        }

        let Some(raw_item_id) = clean_item_id else {
            return Err(AppError::bad_request("Either video_id or item_id is required"));
        };

        let detail = self.service.items().get(raw_item_id).await?;
        let extracted_vid = extract_youtube_video_id(&detail.item.url)
            .ok_or_else(|| AppError::bad_request("Item URL is not a supported YouTube video"))?;
        let resolved_start = start_seconds.or_else(|| compute_item_resume_seconds(&detail.item));

        Ok((extracted_vid, resolved_start))
    }
}

fn compute_item_resume_seconds(item: &crate::db::Item) -> Option<f64> {
    let progress = item.read_progress;
    let duration = item.duration?;
    if progress > 0.02 && progress < 0.98 && duration > 0 {
        #[allow(clippy::cast_precision_loss)]
        let seconds = progress * (duration as f64);
        (seconds.is_finite() && seconds > 0.0 && seconds <= MAX_PLAYBACK_SECONDS).then_some(seconds)
    } else {
        None
    }
}

fn validate_playback_seconds(field_name: &str, seconds: f64) -> Result<(), AppError> {
    if !(0.0..=MAX_PLAYBACK_SECONDS).contains(&seconds) {
        return Err(AppError::bad_request(format!(
            "{field_name} must be a finite number between 0 and {MAX_PLAYBACK_SECONDS:.0}"
        )));
    }
    Ok(())
}

fn validate_lounge_field(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_LOUNGE_FIELD_LEN
        || trimmed.bytes().any(|b| b < 0x20 || b == 0x7f)
    {
        return None;
    }
    Some(trimmed.to_owned())
}

fn sanitize_tv_name(raw: &str) -> Option<String> {
    let cleaned: String = raw
        .chars()
        .filter(|ch| !ch.is_control())
        .collect::<String>()
        .trim()
        .chars()
        .take(MAX_TV_NAME_CHARS)
        .collect();
    (!cleaned.is_empty()).then_some(cleaned)
}

/// Strips whitespace and hyphens and validates a 9..=16 ASCII digit `SmartTube` pairing code.
pub fn normalize_pairing_code(raw: &str) -> Result<String, AppError> {
    let cleaned: String =
        raw.chars().filter(|ch| !ch.is_ascii_whitespace() && *ch != '-').collect();
    if !(9..=16).contains(&cleaned.len()) || !cleaned.bytes().all(|b| b.is_ascii_digit()) {
        return Err(AppError::bad_request("TV code must contain 9 to 16 digits"));
    }
    Ok(cleaned)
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

fn build_bind_url(client_id: &str, lounge_token: &str, session: Option<&LoungeSession>) -> String {
    let mut query = url::form_urlencoded::Serializer::new(String::new());
    query.append_pair("device", "REMOTE_CONTROL");
    query.append_pair("id", client_id);
    query.append_pair("name", "Roche");
    query.append_pair("mdx-version", "3");
    query.append_pair("loungeIdToken", lounge_token);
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

fn format_lounge_seconds(seconds: f64) -> String {
    let clamped = if seconds.is_finite() && seconds > 0.0 { seconds } else { 0.0 };
    let rounded = clamped.round();
    if (clamped - rounded).abs() < 1e-6 {
        format!("{rounded:.0}")
    } else {
        let formatted = format!("{clamped:.2}");
        formatted.trim_end_matches('0').trim_end_matches('.').to_owned()
    }
}

fn parse_json_i64(val: &serde_json::Value) -> Option<i64> {
    match val {
        serde_json::Value::Number(n) => n.as_i64(),
        serde_json::Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

fn parse_json_f64(val: &serde_json::Value) -> Option<f64> {
    let parsed = match val {
        serde_json::Value::Number(n) => n.as_f64(),
        serde_json::Value::String(s) => s.trim().parse::<f64>().ok(),
        _ => None,
    };
    parsed.filter(|n| n.is_finite())
}

/// Parses `POST /api/lounge/pairing/get_screen` JSON response.
pub fn parse_screen_response(body: &str) -> Result<ParsedScreen, AppError> {
    let root: serde_json::Value = serde_json::from_str(body)
        .map_err(|_| AppError::bad_gateway("Invalid JSON in TV linking response"))?;
    let Some(screen) = root.get("screen").and_then(serde_json::Value::as_object) else {
        return Err(AppError::bad_request("Invalid or expired TV code"));
    };
    let screen_id = screen
        .get("screenId")
        .and_then(serde_json::Value::as_str)
        .and_then(validate_lounge_field)
        .ok_or_else(|| {
            AppError::bad_gateway("TV linking response missing valid screen.screenId")
        })?;
    let lounge_token = screen
        .get("loungeToken")
        .and_then(serde_json::Value::as_str)
        .and_then(validate_lounge_field)
        .ok_or_else(|| {
            AppError::bad_gateway("TV linking response missing valid screen.loungeToken")
        })?;
    let name = screen.get("name").and_then(serde_json::Value::as_str).and_then(sanitize_tv_name);
    let expiration = screen.get("expiration").and_then(parse_json_i64).unwrap_or(0).max(0);

    Ok(ParsedScreen { screen_id, lounge_token, name, expiration })
}

/// Parses `POST /api/lounge/pairing/get_lounge_token_batch` JSON response.
pub fn parse_token_batch_response(body: &str) -> Result<Vec<RefreshedScreenToken>, AppError> {
    let root: serde_json::Value = serde_json::from_str(body)
        .map_err(|_| AppError::bad_gateway("Invalid JSON in TV token refresh response"))?;
    let screens = root
        .get("screens")
        .and_then(serde_json::Value::as_array)
        .ok_or_else(|| AppError::bad_gateway("TV token refresh response missing screens array"))?;

    let mut out = Vec::with_capacity(screens.len());
    for entry in screens {
        let Some(obj) = entry.as_object() else {
            continue;
        };
        let Some(screen_id) =
            obj.get("screenId").and_then(serde_json::Value::as_str).and_then(validate_lounge_field)
        else {
            continue;
        };
        let Some(lounge_token) = obj
            .get("loungeToken")
            .and_then(serde_json::Value::as_str)
            .and_then(validate_lounge_field)
        else {
            continue;
        };
        let expiration = obj.get("expiration").and_then(parse_json_i64).unwrap_or(0).max(0);
        out.push(RefreshedScreenToken { screen_id, lounge_token, expiration });
    }
    Ok(out)
}

/// Parses `POST /api/lounge/pairing/get_screen_availability` JSON response.
pub fn parse_availability_response(body: &str) -> Result<bool, AppError> {
    let root: serde_json::Value = serde_json::from_str(body)
        .map_err(|_| AppError::bad_gateway("Invalid JSON in TV availability response"))?;
    if let Some(screens) = root.get("screens").and_then(serde_json::Value::as_array) {
        return Ok(screens.iter().any(|screen| {
            screen
                .get("status")
                .and_then(serde_json::Value::as_str)
                .is_some_and(|s| s.trim().eq_ignore_ascii_case("online"))
        }));
    }
    Ok(root
        .get("status")
        .and_then(serde_json::Value::as_str)
        .is_some_and(|s| s.trim().eq_ignore_ascii_case("online")))
}

/// Parses `YouTube` Lounge's length-prefixed `BrowserChannel` chunk stream (`<len>\n<json>\n...`),
/// extracting `sid`, `gsessionid`, and the latest [`TvPlaybackState`] from `nowPlaying` /
/// `onStateChange` events.
#[must_use]
pub fn parse_lounge_chunks(body: &str) -> ParsedLoungeChunks {
    let mut out = ParsedLoungeChunks::default();
    let mut rest = body;

    while !rest.is_empty() {
        rest = rest.trim_start_matches(|c: char| c.is_ascii_whitespace());
        if rest.is_empty() {
            break;
        }

        if let Some(nl) = rest.find('\n') {
            let line = rest[..nl].trim_end_matches('\r').trim();
            if !line.is_empty()
                && line.bytes().all(|b| b.is_ascii_digit())
                && let Ok(expected_len) = line.parse::<usize>()
            {
                let after_len = &rest[nl + 1..];
                if let Some((val, consumed)) = parse_prefixed_chunk(after_len, expected_len) {
                    apply_lounge_chunk_value(&val, &mut out);
                    rest = &after_len[consumed..];
                    continue;
                }
                if let Some(next_nl) = after_len.find('\n') {
                    rest = &after_len[next_nl + 1..];
                    continue;
                }
                break;
            }
        }

        if let Some((val, consumed)) = parse_next_json_value(rest) {
            apply_lounge_chunk_value(&val, &mut out);
            rest = &rest[consumed..];
        } else if let Some(nl) = rest.find('\n') {
            rest = &rest[nl + 1..];
        } else {
            break;
        }
    }

    out
}

fn parse_prefixed_chunk(input: &str, expected_len: usize) -> Option<(serde_json::Value, usize)> {
    if expected_len > 0
        && expected_len <= input.len()
        && input.is_char_boundary(expected_len)
        && let Ok(val) = serde_json::from_str::<serde_json::Value>(&input[..expected_len])
    {
        return Some((val, expected_len));
    }

    if expected_len > 0 {
        let char_end = input.char_indices().nth(expected_len).map_or(input.len(), |(idx, _)| idx);
        if char_end > 0
            && char_end != expected_len
            && let Ok(val) = serde_json::from_str::<serde_json::Value>(&input[..char_end])
        {
            return Some((val, char_end));
        }
    }

    parse_next_json_value(input)
}

fn parse_next_json_value(input: &str) -> Option<(serde_json::Value, usize)> {
    let mut stream = serde_json::Deserializer::from_str(input).into_iter::<serde_json::Value>();
    if let Some(Ok(val)) = stream.next() {
        let consumed = stream.byte_offset();
        if consumed > 0 {
            return Some((val, consumed));
        }
    }
    None
}

fn apply_lounge_chunk_value(value: &serde_json::Value, out: &mut ParsedLoungeChunks) {
    let Some(outer) = value.as_array() else {
        return;
    };
    for envelope in outer {
        let Some(envelope_arr) = envelope.as_array() else {
            continue;
        };
        let payload = if envelope_arr.first().is_some_and(serde_json::Value::is_string) {
            envelope_arr
        } else if let Some(inner) = envelope_arr.get(1).and_then(serde_json::Value::as_array) {
            inner
        } else {
            continue;
        };
        let Some(event_name) = payload.first().and_then(serde_json::Value::as_str) else {
            continue;
        };
        match event_name {
            "c" => {
                if let Some(sid) = payload
                    .get(1)
                    .and_then(serde_json::Value::as_str)
                    .and_then(validate_lounge_field)
                {
                    out.sid = Some(sid);
                }
            }
            "S" => {
                if let Some(gsid) = payload
                    .get(1)
                    .and_then(serde_json::Value::as_str)
                    .and_then(validate_lounge_field)
                {
                    out.gsessionid = Some(gsid);
                }
            }
            "nowPlaying" | "onStateChange" => {
                if let Some(obj) = payload.get(1).and_then(serde_json::Value::as_object) {
                    let prev = out.playback.as_ref();
                    out.playback = Some(parse_playback_object(event_name, obj, prev));
                }
            }
            _ => {}
        }
    }
}

fn map_lounge_state(raw: Option<&serde_json::Value>) -> TvPlaybackStatus {
    match raw {
        Some(serde_json::Value::String(s)) => match s.trim() {
            "1" => TvPlaybackStatus::Playing,
            "2" => TvPlaybackStatus::Paused,
            "3" => TvPlaybackStatus::Buffering,
            _ => TvPlaybackStatus::Idle,
        },
        Some(serde_json::Value::Number(n)) => match n.as_i64() {
            Some(1) => TvPlaybackStatus::Playing,
            Some(2) => TvPlaybackStatus::Paused,
            Some(3) => TvPlaybackStatus::Buffering,
            _ => TvPlaybackStatus::Idle,
        },
        _ => TvPlaybackStatus::Idle,
    }
}

fn parse_playback_object(
    event_name: &str,
    obj: &serde_json::Map<String, serde_json::Value>,
    prev: Option<&TvPlaybackState>,
) -> TvPlaybackState {
    let state = map_lounge_state(obj.get("state"));
    let explicit_video_id = obj
        .get("videoId")
        .and_then(serde_json::Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let explicit_current_time = obj.get("currentTime").and_then(parse_json_f64).map(|v| v.max(0.0));
    let explicit_duration = obj.get("duration").and_then(parse_json_f64).map(|v| v.max(0.0));

    let preserve_prev = event_name == "onStateChange" && state != TvPlaybackStatus::Idle;
    let video_id = explicit_video_id
        .or_else(|| if preserve_prev { prev.and_then(|p| p.video_id.clone()) } else { None });
    let current_time = explicit_current_time
        .unwrap_or_else(|| if preserve_prev { prev.map_or(0.0, |p| p.current_time) } else { 0.0 });
    let duration = explicit_duration
        .unwrap_or_else(|| if preserve_prev { prev.map_or(0.0, |p| p.duration) } else { 0.0 });

    TvPlaybackState { state, video_id, current_time, duration }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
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
        assert_eq!(screen.name.as_deref(), Some("Living Room"));
        assert_eq!(screen.expiration, 1_750_000_000_000);
        assert!(!format!("{screen:?}").contains("tok-secret"));

        assert!(matches!(parse_screen_response("{}"), Err(AppError::BadRequest(_))));

        // Reject control characters and oversized fields
        assert!(matches!(
            parse_screen_response(r#"{"screen":{"screenId":"scr\r\n1","loungeToken":"tok-1"}}"#),
            Err(AppError::BadGateway(_))
        ));
        let oversized = "a".repeat(MAX_LOUNGE_FIELD_LEN + 1);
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

        assert!(parse_availability_response(r#"{"screens":[{"status":"online"}]}"#).unwrap());
        assert!(!parse_availability_response(r#"{"screens":[{"status":"offline"}]}"#).unwrap());
        assert!(!parse_availability_response(r#"{"screens":[]}"#).unwrap());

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
        let parsed = parse_lounge_chunks(&stream);
        assert_eq!(parsed.sid.as_deref(), Some("SID-ABC"));
        assert_eq!(parsed.gsessionid.as_deref(), Some("GSID-XYZ"));
        let pb = parsed.playback.unwrap();
        assert_eq!(pb.state, TvPlaybackStatus::Buffering);
        assert_eq!(pb.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert!((pb.current_time - 55.0).abs() < 1e-6);
        assert!((pb.duration - 213.0).abs() < 1e-6);

        let idle = parse_lounge_chunks(&frame_chunk(r#"[[0,["nowPlaying",{}]]]"#));
        let idle_pb = idle.playback.unwrap();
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
        let parsed_pretty = parse_lounge_chunks(&crlf_stream);
        assert_eq!(parsed_pretty.sid.as_deref(), Some("SID-PRETTY"));
        assert_eq!(parsed_pretty.gsessionid.as_deref(), Some("GSID-PRETTY"));

        // 2. Multi-byte UTF-8 / emoji payload framed by Unicode char count instead of byte count
        let emoji_json = r#"[[0,["nowPlaying",{"videoId":"dQw4w9WgXcQ","title":"🎵 日本語 🎬","currentTime":"18","duration":"120","state":"1"}]]]"#;
        let char_framed = format!("{}\n{emoji_json}\n", emoji_json.chars().count());
        let parsed_emoji = parse_lounge_chunks(&char_framed);
        let emoji_pb = parsed_emoji.playback.unwrap();
        assert_eq!(emoji_pb.state, TvPlaybackStatus::Playing);
        assert_eq!(emoji_pb.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert!((emoji_pb.current_time - 18.0).abs() < 1e-6);

        // 3. Truncated trailing chunk after valid chunk must not panic and preserves earlier data
        let truncated = format!(
            "{}500\n[[2,[\"nowPlaying\",{{\"videoId\":\"cut-off",
            frame_chunk(r#"[[0,["c","SID-OK","",8]],[1,["S","GSID-OK"]]]"#)
        );
        let parsed_trunc = parse_lounge_chunks(&truncated);
        assert_eq!(parsed_trunc.sid.as_deref(), Some("SID-OK"));
        assert_eq!(parsed_trunc.gsessionid.as_deref(), Some("GSID-OK"));

        // 4. Control chars in SID / GSID are rejected
        let bad_ids = parse_lounge_chunks(&frame_chunk(
            r#"[[0,["c","SID\r\nBAD","",8]],[1,["S","GSID\u0000BAD"]]]"#,
        ));
        assert!(bad_ids.sid.is_none());
        assert!(bad_ids.gsessionid.is_none());
    }

    #[tokio::test]
    async fn test_offline_lounge_transport_returns_bad_gateway() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default())
            .with_lounge_transport(OfflineLoungeTransport);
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
        assert_eq!(dev.screen_id, "scr-living");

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
        assert!(calls[7].url.contains("loungeIdToken=tok-2"));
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
        assert_eq!(status1.device_id, "tv-expiring");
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

        // Delete removes both DB row and session map entry
        service.smarttube().delete("tv-expiring").await.unwrap();
        assert!(!service.lounge_sessions.devices.lock().unwrap().contains_key("tv-expiring"));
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
        assert!(!service.lounge_sessions.devices.lock().unwrap().contains_key("tv-does-not-exist"));

        // Hold the device lock, delete the DB row under the lock, and ensure a waiting status()
        // reloads post-lock, returns NotFound, makes zero transport calls, and cleans up the map.
        let lock = service.lounge_sessions.lock_for("tv-race");
        let guard = lock.lock_owned().await;

        let svc_waiter = Arc::clone(&service);
        let waiter = tokio::spawn(async move { svc_waiter.smarttube().status("tv-race").await });
        tokio::task::yield_now().await;

        assert!(db.tv_devices().delete("tv-race").await.unwrap());
        service.lounge_sessions.remove_entry("tv-race");
        drop(guard);

        let err = waiter.await.unwrap();
        assert!(matches!(err, Err(AppError::NotFound(_))));
        assert!(transport.recorded_calls().await.is_empty());
        assert!(!service.lounge_sessions.devices.lock().unwrap().contains_key("tv-race"));
    }
}
