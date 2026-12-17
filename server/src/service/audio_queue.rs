use std::collections::HashMap;

use roche_core::{
    domain::{AudioQueuePlacement, compute_remaining_duration_secs},
    math::{render_inline_math_html, strip_inline_math_delimiters},
    url_guard::{
        resolve_and_validate_favicon_url, resolve_favicon_candidates,
        upgrade_http_default_port_to_https,
    },
};
use serde::{Deserialize, Serialize};

use super::{AppError, RocheService};
use crate::db::Item;

/// Summary payload returned by all `/api/v1/audio-queue*` endpoints.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct AudioQueueResponse {
    pub items: Vec<Item>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub title_html: HashMap<String, String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub title_plain: HashMap<String, String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub favicon_candidates: HashMap<String, Vec<String>>,
    pub total_count: usize,
    pub total_duration_secs: i64,
    pub remaining_duration_secs: i64,
}

impl AudioQueueResponse {
    /// Resolves SSRF-safe, deduplicated favicon candidate URLs for web clients using
    /// `roche_core::url_guard::resolve_favicon_candidates`. When `https_only` is true (the web
    /// request arrived over HTTPS), upgrades default-port `http://` stored icon URLs to `https://`
    /// and drops non-default-port `http://` icons to avoid mixed-content blocks.
    #[must_use]
    pub fn resolve_web_favicon_candidates(
        stored_icon_url: Option<&str>,
        site_url: Option<&str>,
        feed_url: Option<&str>,
        item_url: Option<&str>,
        https_only: bool,
    ) -> Vec<String> {
        let upgraded_stored = if https_only {
            stored_icon_url.and_then(|raw| {
                let trimmed = raw.trim();
                if trimmed.is_empty() {
                    return None;
                }
                let base_hint = [site_url, feed_url, item_url]
                    .into_iter()
                    .flatten()
                    .map(str::trim)
                    .find(|s| !s.is_empty());
                let resolved = resolve_and_validate_favicon_url(trimmed, base_hint)?;
                if resolved.starts_with("https://") {
                    Some(resolved)
                } else {
                    upgrade_http_default_port_to_https(&resolved)
                }
            })
        } else {
            None
        };
        let effective_stored =
            if https_only { upgraded_stored.as_deref() } else { stored_icon_url };
        resolve_favicon_candidates(effective_stored, site_url, feed_url, item_url, https_only, true)
    }

    #[must_use]
    pub fn from_items(mut items: Vec<Item>, https_only: bool) -> Self {
        let mut total_duration_secs = 0_i64;
        let mut remaining_duration_secs = 0_i64;
        let mut title_html = HashMap::with_capacity(items.len());
        let mut title_plain = HashMap::with_capacity(items.len());
        let mut favicon_candidates = HashMap::with_capacity(items.len());
        for item in &mut items {
            title_html.insert(item.id.clone(), render_inline_math_html(&item.title));
            title_plain.insert(item.id.clone(), strip_inline_math_delimiters(&item.title));
            favicon_candidates.insert(
                item.id.clone(),
                Self::resolve_web_favicon_candidates(
                    item.feed_thumbnail_url.as_deref(),
                    item.feed_site_url.as_deref(),
                    item.feed_url.as_deref(),
                    Some(item.url.as_str()),
                    https_only,
                ),
            );
            if let Some(ft) = item.feed_title.as_mut() {
                *ft = strip_inline_math_delimiters(ft);
            }
            if let Some(author) = item.author.as_mut() {
                *author = strip_inline_math_delimiters(author);
            }
            if let Some(summary) = item.summary.as_mut() {
                *summary = strip_inline_math_delimiters(summary);
            }
            if let Some(dur) = item.duration.filter(|&d| d > 0) {
                total_duration_secs = total_duration_secs.saturating_add(dur);
                remaining_duration_secs = remaining_duration_secs
                    .saturating_add(compute_remaining_duration_secs(Some(dur), item.read_progress));
            }
        }
        let total_count = items.len();
        Self {
            items,
            title_html,
            title_plain,
            favicon_candidates,
            total_count,
            total_duration_secs,
            remaining_duration_secs,
        }
    }
}

pub struct AudioQueueService<'a> {
    pub(super) service: &'a RocheService,
}

impl AudioQueueService<'_> {
    pub async fn list(&self, https_only: bool) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().list_audio_queue().await?;
        Ok(AudioQueueResponse::from_items(items, https_only))
    }

    pub async fn add_item(
        &self,
        entry_id: &str,
        placement: AudioQueuePlacement,
        active_entry_id: Option<&str>,
        https_only: bool,
    ) -> Result<AudioQueueResponse, AppError> {
        let items = self
            .service
            .db
            .audio_queue()
            .add_to_audio_queue(entry_id, placement, active_entry_id)
            .await?;
        Ok(AudioQueueResponse::from_items(items, https_only))
    }

    pub async fn reorder(
        &self,
        entry_ids: &[String],
        https_only: bool,
    ) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().reorder_audio_queue(entry_ids).await?;
        Ok(AudioQueueResponse::from_items(items, https_only))
    }

    pub async fn remove_item(
        &self,
        entry_id: &str,
        https_only: bool,
    ) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().remove_from_audio_queue(entry_id).await?;
        Ok(AudioQueueResponse::from_items(items, https_only))
    }

    pub async fn clear(&self, https_only: bool) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().clear_audio_queue().await?;
        Ok(AudioQueueResponse::from_items(items, https_only))
    }
}
