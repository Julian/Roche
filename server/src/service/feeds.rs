use std::{sync::Arc, time::Duration};

use serde::{Deserialize, Serialize};
use tokio::{sync::Semaphore, task::JoinSet};
use url::Url;

use super::{
    AppError, RocheService,
    refresh::{SourceRefreshRunner, map_poll_error, map_source_url_error, validate_poll_interval},
};
use crate::{
    content::{HttpFetchError, retry_with_delays},
    db::{BackfillVideoCandidate, CreateFeedParams, Feed},
    domain::{FeedType, OpmlOutline, PodcastFeedSettingsPatch},
    feeds::{
        FeedSource, OpmlDocument, discover_feed_metadata, is_placeholder_feed_title,
        is_url_placeholder_feed_title, parse_youtube_browse_continuation,
        parse_youtube_browse_html,
    },
    ingest::{
        FeedFetcher, FeedIngester, PollOutcome, discover_feed_icon_detailed,
        discover_feed_icon_with_timeout, is_offline_blocked, probe_favicon_candidates_with_timeout,
    },
    util::{
        clock::now_utc,
        media_urls::{
            canonical_youtube_watch_url, extract_youtube_channel_id, extract_youtube_playlist_id,
            is_arxiv_host, is_youtube_feed_url, is_youtube_host,
        },
        url_guard::{sanitize_upstream_error, validate_public_url},
    },
};

pub const MAX_BACKFILL_PAGES_PER_CALL: usize = 50;
const MAX_YOUTUBE_CONTINUATION_BYTES: usize = 4096;
const MAX_DISCOVERY_HTML_BYTES: usize = 5 * 1024 * 1024;
const DEFAULT_INNERTUBE_CLIENT_VERSION: &str = "2.20260401.00.00";
const YOUTUBE_BACKFILL_REQUEST_TIMEOUT: Duration = Duration::from_secs(20);
const YOUTUBE_AVATAR_REFRESH_CONCURRENCY: usize = 4;
const YOUTUBE_AVATAR_REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
#[cfg(not(test))]
const CREATE_FAVICON_DISCOVERY_TIMEOUT: Duration = Duration::from_secs(3);
#[cfg(test)]
const CREATE_FAVICON_DISCOVERY_TIMEOUT: Duration = Duration::from_millis(50);
#[cfg(not(test))]
const YOUTUBE_BACKFILL_PAGE_DELAY: Duration = Duration::from_millis(200);
#[cfg(test)]
const YOUTUBE_BACKFILL_PAGE_DELAY: Duration = Duration::ZERO;
#[cfg(not(test))]
const YOUTUBE_HTML_RETRY_DELAYS: [Duration; 2] =
    [Duration::from_millis(250), Duration::from_millis(750)];
#[cfg(test)]
const YOUTUBE_HTML_RETRY_DELAYS: [Duration; 2] = [Duration::ZERO, Duration::ZERO];

enum YoutubeHtmlFetchError {
    Upstream(anyhow::Error),
    Timeout,
}

#[derive(Debug, Default, Clone, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "UpdateFeedRequest"))]
pub struct UpdateFeedInput {
    #[cfg_attr(test, ts(optional))]
    pub url: Option<String>,
    #[cfg_attr(test, ts(optional))]
    pub title: Option<String>,
    #[cfg_attr(test, ts(optional))]
    pub poll_interval: Option<i64>,
    #[cfg_attr(test, ts(optional))]
    pub is_active: Option<bool>,
    #[cfg_attr(test, ts(optional))]
    pub feed_type: Option<FeedType>,
    #[cfg_attr(test, ts(optional))]
    pub include_shorts: Option<bool>,
    #[cfg_attr(test, ts(optional))]
    pub fetch_full_content: Option<bool>,
    #[cfg_attr(test, ts(optional))]
    pub show_in_inbox: Option<bool>,
    #[serde(flatten)]
    pub podcast_settings: PodcastFeedSettingsPatch,
}

#[derive(Debug, Clone)]
pub struct FeedBackfillOptions {
    pub continuation: Option<String>,
    pub api_key: Option<String>,
    pub client_version: Option<String>,
    pub max_pages: usize,
    pub skip_known_pages: bool,
    pub archive_only: bool,
}

impl Default for FeedBackfillOptions {
    fn default() -> Self {
        Self {
            continuation: None,
            api_key: None,
            client_version: None,
            max_pages: 1,
            skip_known_pages: false,
            archive_only: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "FeedBackfillResponse"))]
pub struct FeedBackfillResult {
    pub feed_id: String,
    pub pages_fetched: usize,
    pub videos_seen: usize,
    pub inserted: usize,
    #[serde(default)]
    pub linked: usize,
    pub existing: usize,
    pub skipped_shorts: usize,
    pub continuation: Option<String>,
    pub api_key: Option<String>,
    pub client_version: Option<String>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct FeedAvatarRefreshOutcome {
    pub feed_id: String,
    pub title: String,
    pub status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thumbnail_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl FeedAvatarRefreshOutcome {
    const fn not_found(feed_id: String, title: String) -> Self {
        Self { feed_id, title, status: "not_found", thumbnail_url: None, error: None }
    }

    const fn failed(feed_id: String, title: String, error: String) -> Self {
        Self { feed_id, title, status: "failed", thumbnail_url: None, error: Some(error) }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct FeedAvatarRefreshReport {
    pub updated: usize,
    pub already_set: usize,
    pub skipped_non_channel: usize,
    pub not_found: usize,
    pub failed: usize,
    pub results: Vec<FeedAvatarRefreshOutcome>,
}

fn is_valid_innertube_api_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= 256
        && key.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

fn clean_optional_client_version(raw: Option<String>) -> Option<String> {
    raw.map(|s| s.trim().to_owned()).filter(|s| {
        !s.is_empty()
            && s.len() <= 64
            && s.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
    })
}

#[derive(Debug, Clone)]
struct AvatarFetchTarget {
    idx: usize,
    feed: Feed,
    title: String,
    youtube_channel_id: Option<String>,
}

#[derive(Debug, Clone)]
struct DiscoveredFeedTarget {
    feed_type: FeedType,
    feed_url: Url,
    site_url: Option<String>,
    discovered_title: Option<String>,
    icon_url: Option<String>,
}

pub struct FeedService<'a> {
    pub(super) service: &'a RocheService,
}

impl FeedService<'_> {
    pub async fn list(&self) -> Result<Vec<Feed>, AppError> {
        Ok(self.service.db.feeds().list().await?)
    }

    pub async fn get(&self, id: &str) -> Result<Feed, AppError> {
        self.service.db.feeds().get(id).await?.ok_or_else(|| AppError::not_found("Feed not found"))
    }

    pub fn parse_source(raw: &str) -> Result<FeedSource, AppError> {
        FeedSource::parse(raw)
            .map_err(|err| map_source_url_error(&err, "Invalid feed URL", "Invalid feed URL"))
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn create(
        &self,
        feed_type: FeedType,
        source: FeedSource,
        title: Option<&str>,
        description: Option<&str>,
        include_shorts: Option<bool>,
        fetch_full_content: Option<bool>,
        show_in_inbox: Option<bool>,
        podcast_settings: Option<PodcastFeedSettingsPatch>,
    ) -> Result<Feed, AppError> {
        let validated_podcast_settings = podcast_settings
            .map(PodcastFeedSettingsPatch::validate_and_normalize)
            .transpose()
            .map_err(|e| AppError::bad_request(e.to_string()))?;

        let (initial_type, validated_url) = source
            .into_feed_url(feed_type)
            .map_err(|e| map_source_url_error(&e, "Invalid feed URL", "Invalid feed URL"))?;
        validate_public_url(&validated_url)
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid feed URL: {e}")))?;

        let target = self.discover_feed_url_if_needed(initial_type, validated_url).await?;

        let effective_title = title
            .map(str::trim)
            .filter(|t| {
                !t.is_empty() && !is_url_placeholder_feed_title(t, target.feed_url.as_str())
            })
            .or(target.discovered_title.as_deref());
        let feed = self
            .service
            .db
            .feeds()
            .create_with_params(
                target.feed_type,
                &target.feed_url,
                CreateFeedParams {
                    site_url: target.site_url.as_deref(),
                    title: effective_title,
                    description: description.map(str::trim).filter(|d| !d.is_empty()),
                    poll_interval: self.service.config.feeds.default_poll_interval,
                    include_shorts: include_shorts.unwrap_or(false),
                    fetch_full_content: target.feed_type == FeedType::Rss
                        && fetch_full_content.unwrap_or(false),
                    show_in_inbox,
                    thumbnail_url: target.icon_url.as_deref(),
                    podcast_settings: validated_podcast_settings.as_ref(),
                },
            )
            .await?;

        Ok(feed)
    }

    async fn discover_feed_url_if_needed(
        &self,
        initial_type: FeedType,
        validated_url: Url,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        let needs_youtube_discovery = (initial_type == FeedType::Youtube
            || is_youtube_host(validated_url.host_str()))
            && !is_youtube_feed_url(&validated_url);
        let fallback_url = validated_url.clone();
        tokio::time::timeout(
            Duration::from_secs(15),
            self.discover_feed_url_inner(initial_type, validated_url),
        )
        .await
        .unwrap_or_else(|_| {
            if needs_youtube_discovery {
                Err(AppError::bad_request(format!(
                    "Timed out resolving YouTube channel from {fallback_url}. Try pasting the channel's UC... channel ID or https://www.youtube.com/channel/UC... URL instead."
                )))
            } else {
                tracing::warn!(url = %fallback_url, "Feed discovery timed out after 15s; using submitted URL");
                Ok(DiscoveredFeedTarget {
                    feed_type: initial_type,
                    feed_url: fallback_url,
                    site_url: None,
                    discovered_title: None,
                    icon_url: None,
                })
            }
        })
    }

    async fn fetch_youtube_page_html(&self, url: &Url) -> Option<(Url, String)> {
        let mut urls_to_try = Vec::with_capacity(2);
        if let Some(watch_url) = canonical_youtube_watch_url(url)
            && watch_url != *url
        {
            urls_to_try.push(watch_url);
        }
        urls_to_try.push(url.clone());

        for candidate_url in urls_to_try {
            match tokio::time::timeout(
                Duration::from_secs(8),
                self.service.fetcher.fetch_html(&candidate_url),
            )
            .await
            {
                Ok(Ok(Some(html))) => return Some((candidate_url, html)),
                Ok(Ok(None)) => {
                    if let Ok(Ok(body)) = tokio::time::timeout(
                        Duration::from_secs(8),
                        self.service
                            .fetcher
                            .fetch_text_bounded(&candidate_url, MAX_DISCOVERY_HTML_BYTES),
                    )
                    .await
                    {
                        return Some((candidate_url, body));
                    }
                }
                Ok(Err(_)) | Err(_) => {}
            }
        }
        None
    }

    async fn discover_youtube_feed_url(
        &self,
        validated_url: &Url,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        let Some((fetched_url, raw_html)) = self.fetch_youtube_page_html(validated_url).await
        else {
            return Err(AppError::bad_request(format!(
                "Could not fetch YouTube page {validated_url} to resolve its channel feed. Try pasting the channel's UC... channel ID or https://www.youtube.com/channel/UC... URL instead."
            )));
        };
        let discovered =
            tokio::task::spawn_blocking(move || discover_feed_metadata(&raw_html, &fetched_url))
                .await
                .unwrap_or_default();

        if let Some(yt_feed_url) = discovered.candidates.into_iter().find(is_youtube_feed_url) {
            let site_url = extract_youtube_channel_id(yt_feed_url.as_str())
                .map(|cid| format!("https://www.youtube.com/channel/{cid}"));
            return Ok(DiscoveredFeedTarget {
                feed_type: FeedType::Youtube,
                feed_url: yt_feed_url,
                site_url,
                discovered_title: discovered.youtube_channel_title,
                icon_url: discovered.youtube_channel_avatar_url,
            });
        }

        Err(AppError::bad_request(format!(
            "Could not resolve a YouTube channel feed from {validated_url}. Try pasting the channel's UC... channel ID or https://www.youtube.com/channel/UC... URL instead."
        )))
    }

    async fn probe_discovered_feed_candidates(
        &self,
        initial_type: FeedType,
        page_url: &Url,
        candidates: Vec<Url>,
        discovered_title: Option<String>,
        channel_avatar_url: Option<String>,
        html_favicons: &[String],
    ) -> Option<DiscoveredFeedTarget> {
        let page_is_public_site =
            page_url.host_str().is_some_and(|h| !roche_core::feeds::is_feed_proxy_host(h));
        for cand in candidates {
            if is_youtube_feed_url(&cand) {
                let site_url = extract_youtube_channel_id(cand.as_str())
                    .map(|cid| format!("https://www.youtube.com/channel/{cid}"));
                return Some(DiscoveredFeedTarget {
                    feed_type: FeedType::Youtube,
                    feed_url: cand,
                    site_url,
                    discovered_title,
                    icon_url: channel_avatar_url,
                });
            }
            if let Ok(Ok(cand_body)) =
                tokio::time::timeout(Duration::from_secs(6), self.service.fetcher.fetch_feed(&cand))
                    .await
            {
                let cand_parse_type = match initial_type {
                    FeedType::Podcast => FeedType::Podcast,
                    _ => FeedType::Rss,
                };
                let cand_clone = cand.clone();
                let parsed = tokio::task::spawn_blocking(move || {
                    FeedIngester::parse_feed_content_for_url(
                        cand_parse_type,
                        &cand_body,
                        Some(&cand_clone),
                        false,
                    )
                })
                .await
                .ok()
                .and_then(Result::ok);
                if let Some(batch) = parsed {
                    let site_url = batch
                        .site_url
                        .or_else(|| page_is_public_site.then(|| page_url.as_str().to_owned()));
                    let batch_title = batch.title.map(|t| t.trim().to_owned()).filter(|t| {
                        !t.is_empty() && !is_url_placeholder_feed_title(t, cand.as_str())
                    });
                    let icon_url = match batch.feed_thumbnail_url {
                        Some(icon) => Some(icon),
                        None => {
                            probe_favicon_candidates_with_timeout(
                                &self.service.fetcher,
                                html_favicons,
                                page_is_public_site.then_some(page_url),
                                CREATE_FAVICON_DISCOVERY_TIMEOUT,
                            )
                            .await
                            .icon_url
                        }
                    };
                    return Some(DiscoveredFeedTarget {
                        feed_type: cand_parse_type,
                        feed_url: cand,
                        site_url,
                        discovered_title: batch_title,
                        icon_url,
                    });
                }
            }
        }
        None
    }

    #[allow(clippy::too_many_lines)]
    async fn discover_feed_url_inner(
        &self,
        initial_type: FeedType,
        validated_url: Url,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        if is_youtube_feed_url(&validated_url) {
            let site_url = extract_youtube_channel_id(validated_url.as_str())
                .map(|cid| format!("https://www.youtube.com/channel/{cid}"));
            let icon_outcome = discover_feed_icon_with_timeout(
                &self.service.fetcher,
                FeedType::Youtube,
                &validated_url,
                site_url.as_deref(),
                None,
                CREATE_FAVICON_DISCOVERY_TIMEOUT,
            )
            .await;
            return Ok(DiscoveredFeedTarget {
                feed_type: initial_type,
                feed_url: validated_url,
                site_url,
                discovered_title: icon_outcome.discovered_title,
                icon_url: icon_outcome.icon_url,
            });
        }

        if is_arxiv_host(validated_url.host_str()) {
            let site_url = Some("https://arxiv.org/".to_owned());
            let icon_url = discover_feed_icon_with_timeout(
                &self.service.fetcher,
                FeedType::Arxiv,
                &validated_url,
                site_url.as_deref(),
                None,
                CREATE_FAVICON_DISCOVERY_TIMEOUT,
            )
            .await
            .icon_url;
            return Ok(DiscoveredFeedTarget {
                feed_type: initial_type,
                feed_url: validated_url,
                site_url,
                discovered_title: None,
                icon_url,
            });
        }

        if initial_type == FeedType::Youtube || is_youtube_host(validated_url.host_str()) {
            return self.discover_youtube_feed_url(&validated_url).await;
        }

        let probe_type = match initial_type {
            FeedType::Youtube => FeedType::Rss,
            other => other,
        };

        let mut html_candidate = if let Ok(Ok(raw_body)) = tokio::time::timeout(
            Duration::from_secs(8),
            self.service.fetcher.fetch_feed(&validated_url),
        )
        .await
        {
            let url_clone = validated_url.clone();
            let (parsed_batch, raw_body) = tokio::task::spawn_blocking(move || {
                let parsed = FeedIngester::parse_feed_content_for_url(
                    probe_type,
                    &raw_body,
                    Some(&url_clone),
                    false,
                )
                .ok();
                (parsed, raw_body)
            })
            .await
            .map_or((None, None), |(parsed, body)| (parsed, Some(body)));
            if let Some(batch) = parsed_batch {
                let site_url = batch.site_url;
                let discovered_title = batch.title.map(|t| t.trim().to_owned()).filter(|t| {
                    !t.is_empty() && !is_url_placeholder_feed_title(t, validated_url.as_str())
                });
                let icon_url = match batch.feed_thumbnail_url {
                    Some(icon) => Some(icon),
                    None => {
                        discover_feed_icon_with_timeout(
                            &self.service.fetcher,
                            initial_type,
                            &validated_url,
                            site_url.as_deref(),
                            None,
                            CREATE_FAVICON_DISCOVERY_TIMEOUT,
                        )
                        .await
                        .icon_url
                    }
                };
                return Ok(DiscoveredFeedTarget {
                    feed_type: initial_type,
                    feed_url: validated_url,
                    site_url,
                    discovered_title,
                    icon_url,
                });
            }
            raw_body
        } else {
            None
        };

        if html_candidate.is_none()
            && let Ok(Ok(Some(fetched_html))) = tokio::time::timeout(
                Duration::from_secs(8),
                self.service.fetcher.fetch_html(&validated_url),
            )
            .await
        {
            html_candidate = Some(fetched_html);
        }

        let Some(raw_html) = html_candidate else {
            return Ok(DiscoveredFeedTarget {
                feed_type: initial_type,
                feed_url: validated_url,
                site_url: None,
                discovered_title: None,
                icon_url: None,
            });
        };

        let base_clone = validated_url.clone();
        let (discovered, looks_like_html) = tokio::task::spawn_blocking(move || {
            let trimmed = raw_html.trim_start();
            let prefix_end = trimmed.floor_char_boundary(256.min(trimmed.len()));
            let lower_prefix = trimmed[..prefix_end].to_ascii_lowercase();
            let looks_like_html =
                lower_prefix.contains("<!doctype html") || lower_prefix.contains("<html");
            let discovered = if raw_html.len() <= MAX_DISCOVERY_HTML_BYTES {
                discover_feed_metadata(&raw_html, &base_clone)
            } else {
                roche_core::feeds::DiscoveredFeedMetadata::default()
            };
            (discovered, looks_like_html)
        })
        .await
        .unwrap_or_default();

        if let Some(target) = self
            .probe_discovered_feed_candidates(
                initial_type,
                &validated_url,
                discovered.candidates,
                discovered.youtube_channel_title,
                discovered.youtube_channel_avatar_url,
                &discovered.site_favicon_urls,
            )
            .await
        {
            return Ok(target);
        }

        if looks_like_html {
            return Err(AppError::bad_request(format!(
                "No RSS or Atom feed found at {validated_url}"
            )));
        }

        Ok(DiscoveredFeedTarget {
            feed_type: initial_type,
            feed_url: validated_url,
            site_url: None,
            discovered_title: None,
            icon_url: None,
        })
    }

    #[allow(clippy::too_many_lines)]
    pub async fn update(
        &self,
        id: &str,
        input: UpdateFeedInput,
        background: bool,
    ) -> Result<Feed, AppError> {
        let UpdateFeedInput {
            url,
            title,
            poll_interval,
            is_active,
            feed_type,
            include_shorts,
            fetch_full_content,
            show_in_inbox,
            podcast_settings,
        } = input;
        let podcast_settings = (!podcast_settings.is_empty()).then_some(podcast_settings);
        let validated_podcast_settings = podcast_settings
            .map(PodcastFeedSettingsPatch::validate_and_normalize)
            .transpose()
            .map_err(|e| AppError::bad_request(e.to_string()))?;

        let clean_title = match title.as_deref() {
            Some(t) => {
                let trimmed = t.trim();
                if trimmed.is_empty() {
                    return Err(AppError::bad_request("Feed title cannot be empty"));
                }
                Some(trimmed)
            }
            None => None,
        };

        if let Some(interval) = poll_interval {
            validate_poll_interval(&self.service.config.feeds, interval)?;
        }

        let repo = self.service.db.feeds();
        let needs_existing = feed_type.is_some()
            || url.is_some()
            || (background && (include_shorts.is_some() || fetch_full_content.is_some()));
        let existing = if needs_existing { Some(self.get(id).await?) } else { None };

        if let Some(target_type) = feed_type
            && let Some(ref existing) = existing
            && existing.feed_type != target_type
        {
            let valid_toggle = matches!(
                (existing.feed_type, target_type),
                (FeedType::Rss, FeedType::Podcast) | (FeedType::Podcast, FeedType::Rss)
            );
            if !valid_toggle {
                return Err(AppError::bad_request(
                    "Only RSS and Podcast feed types can be toggled between each other",
                ));
            }
        }

        let (validated_url, discovered_title, discovered_avatar) = if let Some(raw_url) =
            url.as_deref()
        {
            let trimmed_url = raw_url.trim();
            if trimmed_url.is_empty() {
                return Err(AppError::bad_request("Feed URL cannot be empty"));
            }
            let existing =
                existing.as_ref().ok_or_else(|| AppError::not_found("Feed not found"))?;
            if trimmed_url == existing.url.as_str() {
                (None, None, None)
            } else {
                let effective_type = feed_type.unwrap_or(existing.feed_type);
                let source = Self::parse_source(trimmed_url)?;
                let (resolved_type, parsed_url) =
                    source.into_feed_url(effective_type).map_err(|e| {
                        map_source_url_error(&e, "Invalid feed URL", "Invalid feed URL")
                    })?;
                validate_public_url(&parsed_url)
                    .map_err(|e| AppError::ssrf_blocked(format!("Invalid feed URL: {e}")))?;
                if resolved_type != effective_type {
                    return Err(AppError::bad_request(format!(
                        "Feed URL resolves to a {resolved_type:?} feed, which does not match this {effective_type:?} feed"
                    )));
                }
                let (final_url, disc_title, avatar) =
                    if effective_type == FeedType::Youtube && !is_youtube_feed_url(&parsed_url) {
                        let target =
                            self.discover_feed_url_if_needed(FeedType::Youtube, parsed_url).await?;
                        (target.feed_url, target.discovered_title, target.icon_url)
                    } else {
                        (parsed_url, None, None)
                    };
                let has_explicit_non_placeholder_title = clean_title.is_some_and(|t| {
                    !is_url_placeholder_feed_title(t, existing.url.as_str())
                        && !is_url_placeholder_feed_title(t, final_url.as_str())
                });
                let fill_title = (!has_explicit_non_placeholder_title
                    && is_placeholder_feed_title(existing.title.as_deref(), existing.url.as_str()))
                .then_some(disc_title)
                .flatten();
                let url_patch = if final_url.as_str() == existing.url.as_str() {
                    None
                } else {
                    Some(final_url)
                };
                (url_patch, fill_title, avatar)
            }
        } else {
            (None, None, None)
        };

        let effective_title = discovered_title.as_deref().or(clean_title);
        if !repo
            .update_with_options(
                id,
                effective_title,
                poll_interval,
                is_active,
                feed_type,
                validated_url.as_ref(),
                include_shorts,
                fetch_full_content,
                show_in_inbox,
                discovered_avatar.as_deref(),
                validated_podcast_settings.as_ref(),
            )
            .await?
        {
            return Err(AppError::not_found("Feed not found"));
        }

        let updated = self.get(id).await?;
        if background && updated.is_active {
            let should_refresh = existing.as_ref().is_some_and(|prev| {
                prev.url != updated.url || (!prev.include_shorts && updated.include_shorts)
            });
            let enabled_full_content = updated.feed_type == FeedType::Rss
                && existing
                    .as_ref()
                    .is_some_and(|prev| !prev.fetch_full_content && updated.fetch_full_content);
            if should_refresh {
                let _ = self.refresh_in_background(&updated.id).await;
            }
            if enabled_full_content {
                self.spawn_backfill_full_content_for_feed(&updated.id);
            }
        }

        Ok(updated)
    }

    pub async fn archive(&self, id: &str) -> Result<Feed, AppError> {
        if !self.service.db.feeds().archive(id).await? {
            return Err(AppError::not_found("Feed not found"));
        }
        self.get(id).await
    }

    pub async fn unarchive(&self, id: &str) -> Result<Feed, AppError> {
        if !self.service.db.feeds().unarchive(id).await? {
            return Err(AppError::not_found("Feed not found"));
        }
        self.get(id).await
    }

    pub async fn delete(&self, id: &str) -> Result<(), AppError> {
        let repo = self.service.db.feeds();
        let media_list = self.service.db.media().list_exclusively_owned_by_feed(id).await?;

        if !repo.delete(id).await? {
            return Err(AppError::not_found("Feed not found"));
        }

        self.service.media().remove_media_files_and_rows(media_list).await?;
        Ok(())
    }

    pub async fn refresh(&self, id: &str) -> Result<Feed, AppError> {
        let ctx = self.service.media_ingest_context();
        SourceRefreshRunner::new(self.service)
            .run_foreground(
                id,
                || async {
                    let feed = self.get(id).await?;
                    FeedIngester::poll_xml_and_record_outcome(
                        ctx.db,
                        ctx.fetcher,
                        &feed,
                        "manual_refresh",
                        true,
                    )
                    .await
                    .map_err(|err| map_poll_error(err, "feed"))
                },
                |outcome| async move {
                    FeedIngester::ingest_items_concurrently_for_feed(
                        &ctx,
                        &outcome.inserted,
                        outcome.fetch_full_content,
                    )
                    .await;
                },
            )
            .await?;

        self.get(id).await
    }

    async fn poll_feed_background(svc: RocheService, feed: Feed) -> Option<PollOutcome> {
        let ctx = svc.media_ingest_context();
        FeedIngester::poll_xml_and_record_outcome_with_cooldown(
            ctx.db,
            ctx.fetcher,
            &feed,
            "background_refresh",
            true,
            Some(&svc.favicon_cooldown),
        )
        .await
        .ok()
    }

    async fn ingest_feed_outcome(svc: RocheService, outcome: PollOutcome) {
        let ctx = svc.media_ingest_context();
        FeedIngester::ingest_items_concurrently_for_feed(
            &ctx,
            &outcome.inserted,
            outcome.fetch_full_content,
        )
        .await;
    }

    /// Spawns a tracked, deduplicated, semaphore-throttled background job to fetch full article
    /// HTML for recent unread articles in `feed_id` (used when `fetch_full_content` is newly
    /// enabled on an existing RSS feed).
    fn spawn_backfill_full_content_for_feed(&self, feed_id: &str) {
        let lock_key = format!("full-content-backfill:{feed_id}");
        let Some(lock_guard) = self.service.feed_poll_locks.try_acquire(&lock_key) else {
            return;
        };
        let svc = self.service.clone();
        let fid = feed_id.to_owned();
        let refresh_guard = super::ActiveRefreshGuard::acquire(&self.service.active_refreshes);
        self.service.spawn_background(async move {
            let _guard = refresh_guard;
            let _lock = lock_guard;
            let Ok(_permit) = svc.poll_semaphore.acquire().await else {
                return;
            };
            svc.feeds().backfill_full_content_for_feed(&fid).await;
        });
    }

    pub async fn backfill_full_content_for_feed(&self, feed_id: &str) {
        let Ok(feed) = self.get(feed_id).await else {
            return;
        };
        if !feed.is_active || feed.feed_type != FeedType::Rss || !feed.fetch_full_content {
            return;
        }
        let Ok(targets) = self
            .service
            .db
            .items()
            .list_unread_articles_for_full_content_backfill(
                feed_id,
                crate::ingest::MAX_FULL_ARTICLE_FETCHES_PER_POLL,
            )
            .await
        else {
            return;
        };
        if targets.is_empty() {
            return;
        }
        let ctx = self.service.media_ingest_context();
        FeedIngester::backfill_full_articles_concurrently(&ctx, &targets).await;
    }

    /// Spawns a tracked, deduplicated background refresh for a single feed.
    ///
    /// Acquires `feed_poll_locks.try_acquire` and `ActiveRefreshGuard` synchronously before
    /// returning so duplicate refreshes never pile up and `is_refreshing()` is immediately `true`
    /// before the HTTP response leaves the handler.
    pub async fn refresh_in_background(&self, id: &str) -> Result<Feed, AppError> {
        let feed = self.get(id).await?;
        SourceRefreshRunner::new(self.service).spawn_background_single(
            &feed.id,
            feed.clone(),
            Self::poll_feed_background,
            Self::ingest_feed_outcome,
        );
        Ok(feed)
    }

    pub async fn refresh_all_in_background(&self) -> Result<usize, AppError> {
        let active_feeds: Vec<Feed> =
            self.list().await?.into_iter().filter(|f| f.is_active).collect();
        Ok(SourceRefreshRunner::new(self.service).spawn_background_batch(
            active_feeds,
            |f| f.id.clone(),
            Self::poll_feed_background,
            Self::ingest_feed_outcome,
        ))
    }

    pub async fn import_opml(&self, opml_str: String) -> Result<Vec<Feed>, AppError> {
        let outlines = tokio::task::spawn_blocking(move || OpmlDocument::parse(&opml_str))
            .await
            .map_err(|e| anyhow::anyhow!("OPML parse task failed: {e}"))?;
        let default_interval = self.service.config.feeds.default_poll_interval;
        Ok(self.service.db.feeds().import_outlines(outlines, default_interval).await?)
    }

    pub async fn import_antennapod_db(
        &self,
        path: &std::path::Path,
        dry_run: bool,
    ) -> Result<roche_core::feeds::AntennaPodImportReport, AppError> {
        crate::import_antennapod::import_antennapod_db(&self.service.db, path, dry_run)
            .await
            .map_err(|err| match err {
                crate::import_antennapod::ImportAntennaPodError::InvalidBackup(msg) => {
                    AppError::bad_request(msg)
                }
                crate::import_antennapod::ImportAntennaPodError::Database(e) => {
                    AppError::Database(e)
                }
                crate::import_antennapod::ImportAntennaPodError::Catalog(e) => AppError::from(e),
                crate::import_antennapod::ImportAntennaPodError::Join(msg) => {
                    AppError::Internal(anyhow::anyhow!(msg))
                }
            })
    }

    pub async fn poll_feeds_concurrently(&self, feeds: Vec<Feed>) {
        SourceRefreshRunner::new(self.service)
            .run_concurrent_batch(
                feeds,
                None,
                |f| f.id.clone(),
                Self::poll_feed_background,
                Self::ingest_feed_outcome,
            )
            .await;
    }

    pub async fn export_opml(&self) -> Result<String, AppError> {
        let feeds = self.list().await?;
        let outlines: Vec<OpmlOutline> = feeds
            .into_iter()
            .map(|f| OpmlOutline {
                feed_type: f.feed_type,
                xml_url: f.url,
                html_url: f.site_url,
                title: f.title,
                show_in_inbox: f.show_in_inbox,
            })
            .collect();
        Ok(OpmlDocument::to_xml(&outlines))
    }

    /// Lazily backfills older videos for a `YouTube` channel or playlist feed by browsing its
    /// `/channel/{id}/videos` or `/playlist?list={id}` page and `InnerTube` continuation API.
    #[allow(clippy::too_many_lines)]
    pub async fn backfill_youtube(
        &self,
        feed_id: &str,
        opts: FeedBackfillOptions,
    ) -> Result<FeedBackfillResult, AppError> {
        let feed = self.get(feed_id).await?;
        if feed.feed_type != FeedType::Youtube {
            return Err(AppError::bad_request(
                "History backfill is only supported for YouTube channel and playlist feeds",
            ));
        }

        let (target_url, is_channel) = Self::resolve_youtube_backfill_target(&feed)?;

        let mut current_continuation =
            opts.continuation.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
        if let Some(ref token) = current_continuation
            && token.len() > MAX_YOUTUBE_CONTINUATION_BYTES
        {
            return Err(AppError::bad_request(
                "YouTube continuation token exceeds maximum allowed length",
            ));
        }
        let mut api_key = opts.api_key.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
        if let Some(ref key) = api_key
            && !is_valid_innertube_api_key(key)
        {
            return Err(AppError::bad_request("Invalid YouTube InnerTube api_key"));
        }
        if current_continuation.is_some() && api_key.is_none() {
            return Err(AppError::bad_request(
                "A valid YouTube InnerTube api_key is required when providing a continuation token",
            ));
        }
        let mut client_version = clean_optional_client_version(opts.client_version);
        let max_pages = opts.max_pages.clamp(1, MAX_BACKFILL_PAGES_PER_CALL);

        let _poll_guard = self.service.feed_poll_locks.acquire(&feed.id).await;

        let mut pages_fetched = 0usize;
        let mut videos_seen = 0usize;
        let mut inserted = 0usize;
        let mut linked = 0usize;
        let mut existing = 0usize;
        let mut skipped_shorts = 0usize;
        let mut resolved_channel_title: Option<String> = None;

        while pages_fetched < max_pages {
            if pages_fetched > 0 && !YOUTUBE_BACKFILL_PAGE_DELAY.is_zero() {
                tokio::time::sleep(YOUTUBE_BACKFILL_PAGE_DELAY).await;
            }

            let now = now_utc();
            let page = if let Some(ref token) = current_continuation {
                let key = api_key.as_deref().ok_or_else(|| {
                    AppError::bad_request(
                        "A valid YouTube InnerTube api_key is required for continuation requests",
                    )
                })?;
                let effective_ver =
                    client_version.as_deref().unwrap_or(DEFAULT_INNERTUBE_CLIENT_VERSION);
                let json_body =
                    self.post_youtube_browse_continuation(key, effective_ver, token).await?;
                tokio::task::spawn_blocking(move || {
                    parse_youtube_browse_continuation(&json_body, now)
                })
                .await
                .map_err(|e| anyhow::anyhow!("YouTube continuation parse task failed: {e}"))?
                .map_err(|e| {
                    AppError::bad_gateway(format!(
                        "Failed to parse YouTube browse continuation response: {e}"
                    ))
                })?
            } else {
                let html = self.fetch_youtube_browse_html(&target_url).await?;
                let should_extract_avatar = is_channel
                    && feed.thumbnail_url.as_deref().map(str::trim).is_none_or(str::is_empty);
                let avatar_base_url = target_url.clone();
                let (parsed_page, discovered_avatar) = tokio::task::spawn_blocking(move || {
                    let avatar = should_extract_avatar
                        .then(|| {
                            discover_feed_metadata(&html, &avatar_base_url)
                                .youtube_channel_avatar_url
                        })
                        .flatten();
                    (parse_youtube_browse_html(&html, now), avatar)
                })
                .await
                .map_err(|e| anyhow::anyhow!("YouTube HTML parse task failed: {e}"))?;
                let parsed = parsed_page.map_err(|e| {
                    AppError::bad_gateway(format!("Failed to parse YouTube browse page: {e}"))
                })?;
                if let Some(avatar_url) = discovered_avatar
                    && let Err(err) = self
                        .service
                        .db
                        .feeds()
                        .set_thumbnail_url(&feed.id, &avatar_url, false)
                        .await
                {
                    tracing::warn!(
                        feed_id = %feed.id,
                        error = %err,
                        "Failed to persist YouTube channel avatar during backfill"
                    );
                }
                parsed
            };

            if let Some(parsed_key) = page.api_key.filter(|k| is_valid_innertube_api_key(k)) {
                api_key = Some(parsed_key);
            }
            if let Some(parsed_ver) = clean_optional_client_version(page.client_version) {
                client_version = Some(parsed_ver);
            }

            let next_continuation = page
                .continuation
                .filter(|next| Some(next.as_str()) != current_continuation.as_deref());

            videos_seen = videos_seen.saturating_add(page.items.len());

            if let Some(title) =
                page.channel_title.as_deref().map(str::trim).filter(|s| {
                    !s.is_empty() && !is_placeholder_feed_title(Some(s), feed.url.as_str())
                })
            {
                if resolved_channel_title.is_none()
                    && let Err(err) =
                        self.service.db.feeds().set_title_if_placeholder(&feed.id, title).await
                {
                    tracing::warn!(
                        feed_id = %feed.id,
                        error = %err,
                        "Failed to persist YouTube channel title during backfill"
                    );
                }
                resolved_channel_title = Some(title.to_owned());
            }
            let channel_author_fallback = if is_channel {
                resolved_channel_title.as_deref().or_else(|| {
                    feed.title
                        .as_deref()
                        .filter(|t| !is_placeholder_feed_title(Some(t), feed.url.as_str()))
                })
            } else {
                None
            };

            let mut candidates = Vec::with_capacity(page.items.len());
            for item in page.items {
                if !feed.include_shorts && item.is_short {
                    skipped_shorts = skipped_shorts.saturating_add(1);
                    continue;
                }
                let author = item.author.or_else(|| channel_author_fallback.map(ToOwned::to_owned));
                candidates.push(BackfillVideoCandidate {
                    title: item.title,
                    watch_url: item.watch_url,
                    author,
                    thumbnail_url: item.thumbnail_url,
                    duration_secs: item.duration_secs,
                    published_at: item.published_at,
                });
            }

            let counts = self
                .service
                .db
                .feeds()
                .record_youtube_backfill_batch(&feed.id, &candidates, opts.archive_only)
                .await?;
            let page_added = counts.inserted.saturating_add(counts.linked);
            inserted = inserted.saturating_add(counts.inserted);
            linked = linked.saturating_add(counts.linked);
            existing = existing.saturating_add(counts.existing);
            pages_fetched = pages_fetched.saturating_add(1);
            current_continuation = next_continuation;

            if current_continuation.is_none() || api_key.is_none() {
                break;
            }
            if opts.skip_known_pages && page_added > 0 {
                break;
            }
        }

        let has_more = current_continuation.is_some() && api_key.is_some();
        Ok(FeedBackfillResult {
            feed_id: feed.id,
            pages_fetched,
            videos_seen,
            inserted,
            linked,
            existing,
            skipped_shorts,
            continuation: current_continuation,
            api_key,
            client_version,
            has_more,
        })
    }

    fn resolve_youtube_backfill_target(feed: &Feed) -> Result<(Url, bool), AppError> {
        if let Some(channel_id) = extract_youtube_channel_id(feed.url.as_str()) {
            let url = Url::parse(&format!("https://www.youtube.com/channel/{channel_id}/videos"))
                .map_err(|e| AppError::bad_request(format!("Invalid channel URL: {e}")))?;
            return Ok((url, true));
        }
        if let Some(playlist_id) = extract_youtube_playlist_id(feed.url.as_str()) {
            let url = Url::parse(&format!("https://www.youtube.com/playlist?list={playlist_id}"))
                .map_err(|e| AppError::bad_request(format!("Invalid playlist URL: {e}")))?;
            return Ok((url, false));
        }
        Err(AppError::bad_request(
            "YouTube feed URL does not contain a valid channel_id or playlist_id",
        ))
    }

    async fn fetch_youtube_html_with_retry(
        &self,
        url: &Url,
        request_timeout: Duration,
    ) -> Result<String, YoutubeHtmlFetchError> {
        retry_with_delays(
            &YOUTUBE_HTML_RETRY_DELAYS,
            || async {
                match tokio::time::timeout(request_timeout, self.service.fetcher.fetch_html(url))
                    .await
                {
                    Ok(Ok(Some(html))) => Ok(html),
                    Ok(Ok(None)) => {
                        match tokio::time::timeout(
                            request_timeout,
                            self.service.fetcher.fetch_text_bounded(url, MAX_DISCOVERY_HTML_BYTES),
                        )
                        .await
                        {
                            Ok(Ok(html)) => Ok(html),
                            Ok(Err(err)) => Err((YoutubeHtmlFetchError::Upstream(err), false)),
                            Err(_) => Err((YoutubeHtmlFetchError::Timeout, false)),
                        }
                    }
                    Ok(Err(err)) => {
                        let retryable = err.chain().any(|c| {
                            c.downcast_ref::<HttpFetchError>()
                                .is_some_and(HttpFetchError::is_retryable)
                        });
                        Err((YoutubeHtmlFetchError::Upstream(err), retryable))
                    }
                    Err(_) => Err((YoutubeHtmlFetchError::Timeout, true)),
                }
            },
            |(_, retryable)| *retryable,
        )
        .await
        .map_err(|(err, _)| err)
    }

    async fn fetch_youtube_browse_html(&self, url: &Url) -> Result<String, AppError> {
        self.fetch_youtube_html_with_retry(url, YOUTUBE_BACKFILL_REQUEST_TIMEOUT).await.map_err(
            |err| match err {
                YoutubeHtmlFetchError::Upstream(err) => {
                    AppError::bad_gateway(sanitize_upstream_error(&err))
                }
                YoutubeHtmlFetchError::Timeout => {
                    AppError::bad_gateway("Timed out fetching YouTube browse page")
                }
            },
        )
    }

    async fn post_youtube_browse_continuation(
        &self,
        api_key: &str,
        client_version: &str,
        token: &str,
    ) -> Result<String, AppError> {
        if !is_valid_innertube_api_key(api_key) {
            return Err(AppError::bad_request("Invalid YouTube InnerTube api_key"));
        }
        let browse_url =
            Url::parse(&format!("https://www.youtube.com/youtubei/v1/browse?key={api_key}"))
                .map_err(|e| AppError::bad_request(format!("Invalid YouTube browse URL: {e}")))?;
        let payload = serde_json::json!({
            "context": {
                "client": {
                    "clientName": "WEB",
                    "clientVersion": client_version,
                    "hl": "en",
                    "gl": "US"
                }
            },
            "continuation": token,
        });
        let body_str = payload.to_string();

        match tokio::time::timeout(
            YOUTUBE_BACKFILL_REQUEST_TIMEOUT,
            self.service.fetcher.post_json(&browse_url, &body_str),
        )
        .await
        {
            Ok(Ok(Some(resp))) => Ok(resp),
            Ok(Ok(None)) => {
                Err(AppError::bad_gateway("YouTube continuation endpoint returned no response"))
            }
            Ok(Err(err)) => Err(AppError::bad_gateway(sanitize_upstream_error(&err))),
            Err(_) => Err(AppError::bad_gateway("Timed out fetching YouTube continuation page")),
        }
    }

    /// Fetches and stores icons and channel avatars for one or all subscribed feeds
    /// (`RSS`, `Podcast`, `arXiv`, and `YouTube` channels), invoking
    /// `on_progress(completed, total, &outcome)` as each network fetch finishes.
    pub async fn refresh_avatars<F>(
        &self,
        feed_id: Option<&str>,
        force: bool,
        mut on_progress: F,
    ) -> Result<FeedAvatarRefreshReport, AppError>
    where
        F: FnMut(usize, usize, &FeedAvatarRefreshOutcome),
    {
        let feeds = match feed_id {
            Some(id) => vec![self.get(id).await?],
            None => self.list().await?,
        };

        let mut report = FeedAvatarRefreshReport::default();
        let (mut indexed_results, to_fetch) =
            Self::partition_avatar_refresh_targets(feeds, force, &mut report);

        let total_fetches = to_fetch.len();
        let semaphore = Arc::new(Semaphore::new(YOUTUBE_AVATAR_REFRESH_CONCURRENCY));
        let mut join_set = JoinSet::new();

        for target in to_fetch {
            let sem = Arc::clone(&semaphore);
            let svc = self.service.clone();
            join_set.spawn(async move {
                let Ok(_permit) = sem.acquire_owned().await else {
                    return (
                        target.idx,
                        FeedAvatarRefreshOutcome {
                            feed_id: target.feed.id,
                            title: target.title,
                            status: "failed",
                            thumbnail_url: None,
                            error: Some("Avatar refresh semaphore closed".to_owned()),
                        },
                    );
                };
                let outcome = match target.youtube_channel_id {
                    Some(channel_id) => {
                        svc.feeds()
                            .refresh_single_youtube_channel_avatar(
                                target.feed,
                                target.title,
                                &channel_id,
                                force,
                            )
                            .await
                    }
                    None => {
                        svc.feeds()
                            .refresh_single_non_youtube_feed_icon(target.feed, target.title, force)
                            .await
                    }
                };
                (target.idx, outcome)
            });
        }

        let mut completed = 0usize;
        while let Some(joined) = join_set.join_next().await {
            completed += 1;
            let (idx, outcome) = match joined {
                Ok(res) => res,
                Err(err) => (
                    usize::MAX,
                    FeedAvatarRefreshOutcome {
                        feed_id: String::new(),
                        title: String::from("(task panicked)"),
                        status: "failed",
                        thumbnail_url: None,
                        error: Some(format!("Avatar refresh task failed: {err}")),
                    },
                ),
            };
            match outcome.status {
                "updated" => report.updated += 1,
                "already_set" => report.already_set += 1,
                "not_found" => report.not_found += 1,
                _ => report.failed += 1,
            }
            on_progress(completed, total_fetches, &outcome);
            indexed_results.push((idx, outcome));
        }

        indexed_results.sort_by_key(|(idx, _)| *idx);
        report.results = indexed_results.into_iter().map(|(_, outcome)| outcome).collect();
        Ok(report)
    }

    fn partition_avatar_refresh_targets(
        feeds: Vec<Feed>,
        force: bool,
        report: &mut FeedAvatarRefreshReport,
    ) -> (Vec<(usize, FeedAvatarRefreshOutcome)>, Vec<AvatarFetchTarget>) {
        let mut indexed_results = Vec::with_capacity(feeds.len());
        let mut to_fetch = Vec::new();
        for (idx, feed) in feeds.into_iter().enumerate() {
            let title = feed.title.clone().unwrap_or_else(|| feed.url.to_string());
            let youtube_channel_id = if feed.feed_type == FeedType::Youtube {
                let Some(channel_id) = extract_youtube_channel_id(feed.url.as_str()) else {
                    report.skipped_non_channel += 1;
                    indexed_results.push((
                        idx,
                        FeedAvatarRefreshOutcome {
                            feed_id: feed.id,
                            title,
                            status: "skipped_non_channel",
                            thumbnail_url: feed.thumbnail_url,
                            error: None,
                        },
                    ));
                    continue;
                };
                Some(channel_id)
            } else {
                None
            };
            let existing_thumb = feed
                .thumbnail_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            if !force && existing_thumb.is_some() {
                report.already_set += 1;
                indexed_results.push((
                    idx,
                    FeedAvatarRefreshOutcome {
                        feed_id: feed.id,
                        title,
                        status: "already_set",
                        thumbnail_url: existing_thumb,
                        error: None,
                    },
                ));
                continue;
            }
            to_fetch.push(AvatarFetchTarget { idx, feed, title, youtube_channel_id });
        }
        (indexed_results, to_fetch)
    }

    async fn refresh_single_non_youtube_feed_icon(
        &self,
        feed: Feed,
        title: String,
        force: bool,
    ) -> FeedAvatarRefreshOutcome {
        let mut xml_site_url: Option<String> = None;
        let mut xml_icon_url: Option<String> = None;
        let mut xml_fetch_error: Option<String> = None;

        match tokio::time::timeout(
            YOUTUBE_AVATAR_REQUEST_TIMEOUT,
            self.service.fetcher.fetch_feed(&feed.url),
        )
        .await
        {
            Ok(Ok(raw_xml)) => {
                let feed_type = feed.feed_type;
                let feed_url = feed.url.clone();
                if let Ok(Ok(batch)) = tokio::task::spawn_blocking(move || {
                    FeedIngester::parse_feed_content_for_url(
                        feed_type,
                        &raw_xml,
                        Some(&feed_url),
                        false,
                    )
                })
                .await
                {
                    xml_site_url = batch.site_url;
                    xml_icon_url = batch.feed_thumbnail_url;
                }
            }
            Ok(Err(err)) => {
                let msg = sanitize_upstream_error(&err);
                if is_offline_blocked(&err) {
                    return FeedAvatarRefreshOutcome::failed(feed.id, title, msg);
                }
                xml_fetch_error = Some(msg);
            }
            Err(_) => {
                xml_fetch_error = Some("Timed out fetching feed XML".to_owned());
            }
        }

        if let Some(ref site) = xml_site_url
            && feed.site_url.as_deref().map(str::trim).is_none_or(str::is_empty)
        {
            let _ = self.service.db.feeds().set_site_url_if_missing(&feed.id, site).await;
        }

        let effective_site_url = xml_site_url.as_deref().or(feed.site_url.as_deref());
        let icon_url = if let Some(icon) = xml_icon_url {
            icon
        } else {
            let outcome = discover_feed_icon_detailed(
                &self.service.fetcher,
                feed.feed_type,
                &feed.url,
                effective_site_url,
                None,
            )
            .await;
            if let Some(icon) = outcome.icon_url {
                icon
            } else if let Some(err) = outcome.error.or(xml_fetch_error) {
                return FeedAvatarRefreshOutcome::failed(feed.id, title, err);
            } else {
                return FeedAvatarRefreshOutcome::not_found(feed.id, title);
            }
        };

        let Some(clean_icon) = roche_core::feeds::resolve_and_validate_favicon_url(&icon_url, None)
        else {
            return FeedAvatarRefreshOutcome::failed(
                feed.id,
                title,
                "Discovered icon URL is not a valid public URL".to_owned(),
            );
        };

        match self.service.db.feeds().set_thumbnail_url(&feed.id, &clean_icon, force).await {
            Ok(true) => {
                self.service.favicon_cooldown.clear(
                    &feed.id,
                    feed.url.as_str(),
                    effective_site_url,
                );
                FeedAvatarRefreshOutcome {
                    feed_id: feed.id,
                    title,
                    status: "updated",
                    thumbnail_url: Some(clean_icon),
                    error: None,
                }
            }
            Ok(false) => FeedAvatarRefreshOutcome {
                feed_id: feed.id,
                title,
                status: "already_set",
                thumbnail_url: feed.thumbnail_url,
                error: None,
            },
            Err(err) => FeedAvatarRefreshOutcome::failed(feed.id, title, err.to_string()),
        }
    }

    async fn refresh_single_youtube_channel_avatar(
        &self,
        feed: Feed,
        title: String,
        channel_id: &str,
        force: bool,
    ) -> FeedAvatarRefreshOutcome {
        let feed_id = feed.id;
        let feed_url = feed.url;
        let existing_site_url = feed.site_url;
        let existing_thumb = feed.thumbnail_url;
        let channel_url = match Url::parse(&format!("https://www.youtube.com/channel/{channel_id}"))
        {
            Ok(url) => url,
            Err(err) => {
                return FeedAvatarRefreshOutcome::failed(
                    feed_id,
                    title,
                    format!("Invalid channel URL: {err}"),
                );
            }
        };

        if existing_site_url.as_deref().map(str::trim).is_none_or(str::is_empty) {
            let _ = self
                .service
                .db
                .feeds()
                .set_site_url_if_missing(&feed_id, channel_url.as_str())
                .await;
        }

        let raw_html = match self.fetch_youtube_channel_avatar_html(&channel_url).await {
            Ok(Some(html)) => html,
            Ok(None) => return FeedAvatarRefreshOutcome::not_found(feed_id, title),
            Err(err_msg) => return FeedAvatarRefreshOutcome::failed(feed_id, title, err_msg),
        };

        let base_url = channel_url.clone();
        let discovered =
            match tokio::task::spawn_blocking(move || discover_feed_metadata(&raw_html, &base_url))
                .await
            {
                Ok(meta) => meta,
                Err(err) => {
                    return FeedAvatarRefreshOutcome::failed(
                        feed_id,
                        title,
                        format!("Avatar HTML parse task failed: {err}"),
                    );
                }
            };

        let verified_title = (discovered.youtube_channel_id.as_deref() == Some(channel_id))
            .then_some(discovered.youtube_channel_title.as_deref())
            .flatten();
        let display_title =
            self.maybe_heal_youtube_channel_title(&feed_id, title, verified_title).await;

        let Some(avatar_url) = discovered.youtube_channel_avatar_url else {
            return FeedAvatarRefreshOutcome::not_found(feed_id, display_title);
        };

        if let Err(err) = Url::parse(&avatar_url)
            .map_err(|e| format!("Invalid avatar URL: {e}"))
            .and_then(|u| validate_public_url(&u).map_err(|e| e.to_string()))
        {
            return FeedAvatarRefreshOutcome::failed(feed_id, display_title, err);
        }

        match self.service.db.feeds().set_thumbnail_url(&feed_id, &avatar_url, force).await {
            Ok(true) => {
                self.service.favicon_cooldown.clear(
                    &feed_id,
                    feed_url.as_str(),
                    Some(channel_url.as_str()),
                );
                FeedAvatarRefreshOutcome {
                    feed_id,
                    title: display_title,
                    status: "updated",
                    thumbnail_url: Some(avatar_url),
                    error: None,
                }
            }
            Ok(false) => FeedAvatarRefreshOutcome {
                feed_id,
                title: display_title,
                status: "already_set",
                thumbnail_url: existing_thumb,
                error: None,
            },
            Err(err) => FeedAvatarRefreshOutcome::failed(feed_id, display_title, err.to_string()),
        }
    }

    async fn maybe_heal_youtube_channel_title(
        &self,
        feed_id: &str,
        fallback_title: String,
        discovered_title: Option<&str>,
    ) -> String {
        let Some(candidate) = discovered_title else {
            return fallback_title;
        };
        match self.service.db.feeds().set_title_if_placeholder(feed_id, candidate).await {
            Ok(Some(healed)) => healed,
            Ok(None) => fallback_title,
            Err(err) => {
                tracing::warn!(
                    feed_id = %feed_id,
                    error = %err,
                    "Failed to persist YouTube channel title during avatar refresh"
                );
                fallback_title
            }
        }
    }

    async fn fetch_youtube_channel_avatar_html(&self, url: &Url) -> Result<Option<String>, String> {
        match self.fetch_youtube_html_with_retry(url, YOUTUBE_AVATAR_REQUEST_TIMEOUT).await {
            Ok(html) => Ok(Some(html)),
            Err(YoutubeHtmlFetchError::Upstream(err)) => {
                Self::classify_youtube_avatar_fetch_error(&err)
            }
            Err(YoutubeHtmlFetchError::Timeout) => {
                Err("Timed out fetching YouTube channel page".to_owned())
            }
        }
    }

    fn classify_youtube_avatar_fetch_error(err: &anyhow::Error) -> Result<Option<String>, String> {
        for cause in err.chain() {
            if let Some(HttpFetchError::HttpStatus { status }) =
                cause.downcast_ref::<HttpFetchError>()
                && matches!(*status, reqwest::StatusCode::NOT_FOUND | reqwest::StatusCode::GONE)
            {
                return Ok(None);
            }
        }
        Err(sanitize_upstream_error(err))
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::collections::HashMap;

    use super::*;
    use crate::{config::Config, db::Db};

    struct MapFeedFetcher(HashMap<String, String>);

    impl FeedFetcher for MapFeedFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let res = self
                .0
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
            std::future::ready(res)
        }
    }

    #[tokio::test]
    async fn test_discover_feed_url_does_not_bypass_or_misclassify_spoofed_youtube_url() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spoofed_page = "https://evil.example/page?q=youtube.com/feeds/videos.xml";
        let spoofed_cand = "https://evil.example/feed?q=youtube.com/feeds/videos.xml";
        let plain_html =
            "<!DOCTYPE html><html><head><title>Not a feed</title></head><body>Hi</body></html>";
        let html_with_spoofed_rss = format!(
            "<!DOCTYPE html><html><head><link rel=\"alternate\" type=\"application/rss+xml\" href=\"{spoofed_cand}\"></head><body>Hi</body></html>"
        );
        let valid_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel><title>Evil Blog</title><link>https://evil.example/</link>
            <item><title>Post</title><link>https://evil.example/post</link></item></channel></rss>"#;

        // Case 1: Initial URL containing "youtube.com/feeds/videos.xml" in query must NOT bypass discovery
        let fetcher_plain =
            MapFeedFetcher(HashMap::from([(spoofed_page.to_owned(), plain_html.to_owned())]));
        let svc_plain = RocheService::new(db.clone(), fetcher_plain, Config::default());
        let err = svc_plain
            .feeds()
            .discover_feed_url_if_needed(FeedType::Rss, Url::parse(spoofed_page).unwrap())
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)));

        // Case 2: Discovered candidate containing "youtube.com/feeds/videos.xml" in query must NOT
        // be misclassified as FeedType::Youtube; it is parsed as normal RSS instead.
        let fetcher_rss = MapFeedFetcher(HashMap::from([
            (spoofed_page.to_owned(), html_with_spoofed_rss),
            (spoofed_cand.to_owned(), valid_rss.to_owned()),
        ]));
        let svc_rss = RocheService::new(db, fetcher_rss, Config::default());
        let discovered = svc_rss
            .feeds()
            .discover_feed_url_if_needed(FeedType::Rss, Url::parse(spoofed_page).unwrap())
            .await
            .unwrap();
        assert_eq!(discovered.feed_type, FeedType::Rss);
        assert_eq!(discovered.feed_url.as_str(), spoofed_cand);
    }

    #[tokio::test]
    async fn test_youtube_channel_discovery_create_update_metadata_and_no_raw_html_fallback() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let handle_url = "https://www.youtube.com/@3Blue1Brown";
        let video_url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";
        let broken_handle_url = "https://www.youtube.com/@nonexistent_chan";
        let handle_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/3b1b=s900">
            <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
        </head><body></body></html>"#;
        let video_html = r#"<!DOCTYPE html><html><head>
            <script>var ytInitialPlayerResponse = {"videoDetails":{"channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script>
        </head><body></body></html>"#;

        let fetcher = MapFeedFetcher(HashMap::from([
            (handle_url.to_owned(), handle_html.to_owned()),
            (video_url.to_owned(), video_html.to_owned()),
        ]));
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        // 1. Bare @handle discovery succeeds, stores canonical feed URL, channel URL, youtube identifier, avatar, and include_shorts
        let source = FeedService::parse_source("@3Blue1Brown").unwrap();
        let created = svc
            .feeds()
            .create(FeedType::Rss, source, Some("3Blue1Brown"), None, Some(true), None, None, None)
            .await
            .unwrap();
        assert_eq!(created.feed_type, FeedType::Youtube);
        assert_eq!(
            created.url.as_str(),
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
        );
        assert_eq!(
            created.thumbnail_url.as_deref(),
            Some("https://yt3.googleusercontent.com/ytc/3b1b=s900")
        );
        assert!(created.include_shorts);

        let entry_detail = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
        assert_eq!(
            entry_detail.entry.url.as_deref(),
            Some("https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw")
        );
        assert_eq!(
            entry_detail.entry.thumbnail_url.as_deref(),
            Some("https://yt3.googleusercontent.com/ytc/3b1b=s900")
        );
        assert_eq!(entry_detail.entry.identifier("youtube"), Some("UCYO_jab_esuFRV4b17AJtAw"));

        // 2. Updating a YouTube feed URL with a video link resolves to the video's channel feed
        //    and clears the previous channel's stale avatar when the new target has none.
        let updated = svc
            .feeds()
            .update(
                &created.id,
                UpdateFeedInput {
                    url: Some("https://youtu.be/dQw4w9WgXcQ".to_owned()),
                    include_shorts: Some(false),
                    ..UpdateFeedInput::default()
                },
                false,
            )
            .await
            .unwrap();
        assert_eq!(
            updated.url.as_str(),
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw"
        );
        assert_eq!(updated.thumbnail_url, None);
        assert!(!updated.include_shorts);
        let updated_detail = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
        assert_eq!(updated_detail.entry.thumbnail_url, None);
        assert_eq!(
            updated_detail.entry.url.as_deref(),
            Some("https://www.youtube.com/channel/UCuAXFkgsw1L7xaCfnd5JJOw")
        );
        assert_eq!(updated_detail.entry.identifier("youtube"), Some("UCuAXFkgsw1L7xaCfnd5JJOw"));

        // 3. Discovery failure on a YouTube handle page MUST return BadRequest, never store raw HTML page URL
        let broken_source = FeedService::parse_source(broken_handle_url).unwrap();
        let err = svc
            .feeds()
            .create(FeedType::Youtube, broken_source, None, None, None, None, None, None)
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)));
        assert_eq!(db.feeds().list().await.unwrap().len(), 1);
    }

    #[tokio::test]
    async fn test_youtube_fetch_html_err_skips_fetch_feed_and_canonicalizes_mobile_shorts_live() {
        use std::sync::{
            Arc, Mutex,
            atomic::{AtomicUsize, Ordering},
        };

        struct RecordingHtmlFetcher {
            html_urls: Arc<Mutex<Vec<String>>>,
            feed_calls: Arc<AtomicUsize>,
            fail_html: bool,
        }

        impl FeedFetcher for RecordingHtmlFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                self.feed_calls.fetch_add(1, Ordering::SeqCst);
                std::future::ready(Ok(String::new()))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                self.html_urls.lock().unwrap().push(url.as_str().to_owned());
                if self.fail_html {
                    std::future::ready(Err(anyhow::anyhow!("upstream 404")))
                } else {
                    std::future::ready(Ok(Some(
                        r#"<html><head><script>var p={"videoDetails":{"channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script></head></html>"#
                            .to_owned(),
                    )))
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();

        // 1. fetch_html returning Err must NOT fall back to fetch_feed
        let err_feed_calls = Arc::new(AtomicUsize::new(0));
        let err_html_urls = Arc::new(Mutex::new(Vec::new()));
        let svc_err = RocheService::new(
            db.clone(),
            RecordingHtmlFetcher {
                html_urls: Arc::clone(&err_html_urls),
                feed_calls: Arc::clone(&err_feed_calls),
                fail_html: true,
            },
            Config::default(),
        );
        let res = svc_err
            .feeds()
            .fetch_youtube_page_html(&Url::parse("https://www.youtube.com/@missing").unwrap())
            .await;
        assert!(res.is_none());
        assert_eq!(err_feed_calls.load(Ordering::SeqCst), 0);

        // 2. Mobile, Shorts, and Live watch URLs canonicalize to www.youtube.com/watch?v=... first
        for raw in [
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ",
        ] {
            let html_urls = Arc::new(Mutex::new(Vec::new()));
            let feed_calls = Arc::new(AtomicUsize::new(0));
            let svc = RocheService::new(
                db.clone(),
                RecordingHtmlFetcher {
                    html_urls: Arc::clone(&html_urls),
                    feed_calls: Arc::clone(&feed_calls),
                    fail_html: false,
                },
                Config::default(),
            );
            let fetched = svc.feeds().fetch_youtube_page_html(&Url::parse(raw).unwrap()).await;
            assert!(fetched.is_some(), "expected fetch for {raw}");
            assert_eq!(
                html_urls.lock().unwrap().as_slice(),
                &["https://www.youtube.com/watch?v=dQw4w9WgXcQ".to_owned()],
                "expected canonical watch URL first for {raw}"
            );
            assert_eq!(feed_calls.load(Ordering::SeqCst), 0);
        }
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_youtube_backfill_preserves_atom_state_skips_known_pages_and_handles_playlists() {
        use std::sync::{Arc, Mutex};

        use chrono::{TimeZone as _, Utc};

        use crate::db::{InboxState, ItemFilter, ItemStatusFilter, PollBatch, PollItemCandidate};

        struct BackfillMockFetcher {
            html_pages: HashMap<String, String>,
            post_responses: HashMap<String, String>,
            posted_bodies: Arc<Mutex<Vec<(String, String)>>>,
        }

        impl FeedFetcher for BackfillMockFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed: {url}")))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let res = self
                    .html_pages
                    .get(url.as_str())
                    .cloned()
                    .map(Some)
                    .ok_or_else(|| anyhow::anyhow!("unexpected html url: {url}"));
                std::future::ready(res)
            }

            fn post_json(
                &self,
                url: &Url,
                json_body: &str,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                self.posted_bodies
                    .lock()
                    .unwrap()
                    .push((url.as_str().to_owned(), json_body.to_owned()));
                let parsed: serde_json::Value = serde_json::from_str(json_body).unwrap();
                let token = parsed["continuation"].as_str().unwrap_or_default();
                let res = self
                    .post_responses
                    .get(token)
                    .cloned()
                    .map(Some)
                    .ok_or_else(|| anyhow::anyhow!("unexpected continuation token: {token}"));
                std::future::ready(res)
            }
        }

        let channel_id = "UCYO_jab_esuFRV4b17AJtAw";
        let playlist_id = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab";
        let channel_browse_url = format!("https://www.youtube.com/channel/{channel_id}/videos");
        let playlist_browse_url = format!("https://www.youtube.com/playlist?list={playlist_id}");

        let channel_page_1 = r#"<!DOCTYPE html><html><head><script>
            ytcfg.set({"INNERTUBE_API_KEY":"AIzaTestBackfillKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
        </script></head><body><script>
            var ytInitialData = {
              "metadata": { "channelMetadataRenderer": { "title": "3Blue1Brown" } },
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "selected": true,
                      "content": {
                        "richGridRenderer": {
                          "contents": [
                            { "richItemRenderer": { "content": {
                              "lockupViewModel": {
                                "contentId": "existingVid1",
                                "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                                "metadata": { "lockupMetadataViewModel": {
                                  "title": { "content": "Existing Video Title" },
                                  "metadata": { "contentMetadataViewModel": {
                                    "metadataRows": [{ "metadataParts": [
                                      { "text": { "content": "500K views" } },
                                      { "text": { "content": "2 weeks ago" } }
                                    ] }]
                                  } }
                                } },
                                "contentImage": { "thumbnailViewModel": {
                                  "image": { "sources": [{ "url": "https://i.ytimg.com/vi/existingVid1/hqdefault.jpg" }] },
                                  "overlays": [{ "thumbnailBottomOverlayViewModel": {
                                    "badges": [{ "thumbnailBadgeViewModel": { "text": "12:34" } }]
                                  } }]
                                } }
                              }
                            } } },
                            { "richItemRenderer": { "content": {
                              "lockupViewModel": {
                                "contentId": "shortClip001",
                                "contentType": "LOCKUP_CONTENT_TYPE_SHORT",
                                "metadata": { "lockupMetadataViewModel": {
                                  "title": { "content": "A Filtered Short" }
                                } }
                              }
                            } } },
                            { "continuationItemRenderer": { "continuationEndpoint": {
                              "continuationCommand": { "token": "CONT_PAGE_2" }
                            } } }
                          ]
                        }
                      }
                    }
                  }]
                }
              }
            };
        </script></body></html>"#;

        let channel_page_2 = r#"{
          "onResponseReceivedActions": [{
            "appendContinuationItemsAction": {
              "continuationItems": [
                { "richItemRenderer": { "content": {
                  "lockupViewModel": {
                    "contentId": "olderVid0002",
                    "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                    "metadata": { "lockupMetadataViewModel": {
                      "title": { "content": "Older Lecture 2" },
                      "metadata": { "contentMetadataViewModel": {
                        "metadataRows": [{ "metadataParts": [
                          { "text": { "content": "1M views" } },
                          { "text": { "content": "3 months ago" } }
                        ] }]
                      } }
                    } },
                    "contentImage": { "thumbnailViewModel": {
                      "image": { "sources": [{ "url": "https://i.ytimg.com/vi/olderVid0002/maxresdefault.jpg" }] },
                      "overlays": [{ "thumbnailBottomOverlayViewModel": {
                        "badges": [{ "thumbnailBadgeViewModel": { "text": "25:10" } }]
                      } }]
                    } }
                  }
                } } },
                { "continuationItemRenderer": { "continuationEndpoint": {
                  "continuationCommand": { "token": "CONT_PAGE_3" }
                } } }
              ]
            }
          }]
        }"#;

        let channel_page_3 = r#"{
          "onResponseReceivedActions": [{
            "appendContinuationItemsAction": {
              "continuationItems": [
                { "richItemRenderer": { "content": {
                  "videoRenderer": {
                    "videoId": "oldestVid003",
                    "title": { "simpleText": "Oldest Lecture 3" },
                    "lengthText": { "simpleText": "1:00:05" },
                    "publishedTimeText": { "simpleText": "2 years ago" }
                  }
                } } }
              ]
            }
          }]
        }"#;

        let playlist_page_1 = r#"<html><head><script>
            ytcfg.set({"INNERTUBE_API_KEY":"AIzaPlaylistKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
        </script></head><body><script>
            var ytInitialData = {
              "metadata": { "playlistMetadataRenderer": { "title": "Linear Algebra Series" } },
              "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
                "selected": true,
                "content": { "sectionListRenderer": { "contents": [{ "itemSectionRenderer": {
                  "contents": [{ "playlistVideoListRenderer": { "contents": [
                    { "playlistVideoRenderer": {
                      "videoId": "existingVid1",
                      "title": { "runs": [{ "text": "Existing Video Title" }] },
                      "shortBylineText": { "runs": [{ "text": "3Blue1Brown" }] },
                      "lengthSeconds": "754"
                    } },
                    { "playlistVideoRenderer": {
                      "videoId": "playlistOnly1",
                      "title": { "runs": [{ "text": "Playlist Exclusive Video" }] },
                      "shortBylineText": { "runs": [{ "text": "Guest Creator" }] },
                      "lengthSeconds": "320"
                    } }
                  ] } }]
                } }] } }
              } }] } }
            };
        </script></body></html>"#;

        let posted_bodies = Arc::new(Mutex::new(Vec::new()));
        let fetcher = BackfillMockFetcher {
            html_pages: HashMap::from([
                (channel_browse_url, channel_page_1.to_owned()),
                (playlist_browse_url, playlist_page_1.to_owned()),
            ]),
            post_responses: HashMap::from([
                ("CONT_PAGE_2".to_owned(), channel_page_2.to_owned()),
                ("CONT_PAGE_3".to_owned(), channel_page_3.to_owned()),
            ]),
            posted_bodies: Arc::clone(&posted_bodies),
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        // Create channel feed + seed existing Atom video (no duration yet, exact timestamp, dismissed + read_at)
        let channel_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"
                ))
                .unwrap(),
                Some("3Blue1Brown"),
                None,
            )
            .await
            .unwrap();
        let exact_atom_ts = Utc.with_ymd_and_hms(2026, 3, 28, 15, 42, 11).unwrap();
        let inserted_atom = db
            .feeds()
            .record_poll_batch(
                &channel_feed.id,
                &PollBatch {
                    title: Some("3Blue1Brown".to_owned()),
                    description: None,
                    language: None,
                    site_url: None,
                    feed_thumbnail_url: None,
                    items: vec![PollItemCandidate {
                        title: "Existing Video Title".to_owned(),
                        url: Url::parse("https://www.youtube.com/watch?v=existingVid1").unwrap(),
                        guid: None,
                        creators: vec!["3Blue1Brown".to_owned()],
                        published_at: Some(exact_atom_ts),
                        summary: "Original Atom description".to_owned(),
                        content_html: None,
                        thumbnail_url: None,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                        podcast_meta: None,
                        content_type: crate::domain::ContentType::Video,
                    }],
                },
            )
            .await
            .unwrap();
        let existing_item_id = inserted_atom[0].0.clone();
        svc.items().finish_reader_item(&existing_item_id, None).await.unwrap();
        let before_item = db.items().get(&existing_item_id).await.unwrap().unwrap();
        assert_eq!(before_item.inbox_state, InboxState::Dismissed);
        assert!(before_item.read_at.is_some());
        assert_eq!(before_item.duration, None);

        // 1. Backfill with skip_known_pages = true, max_pages = 3:
        //    Page 1 has only existingVid1 (+ filtered short), so it auto-advances to Page 2,
        //    inserts olderVid0002, and STOPS before Page 3!
        let res1 = svc
            .feeds()
            .backfill_youtube(
                &channel_feed.id,
                FeedBackfillOptions {
                    max_pages: 3,
                    skip_known_pages: true,
                    archive_only: false,
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(res1.pages_fetched, 2);
        assert_eq!(res1.videos_seen, 3);
        assert_eq!(res1.inserted, 1);
        assert_eq!(res1.existing, 1);
        assert_eq!(res1.skipped_shorts, 1);
        assert_eq!(res1.continuation.as_deref(), Some("CONT_PAGE_3"));
        assert_eq!(res1.api_key.as_deref(), Some("AIzaTestBackfillKey"));
        assert!(res1.has_more);

        // Existing Atom video preserved exact published_at, inbox_state=dismissed, read_at, AND got duration backfilled!
        let after_item = db.items().get(&existing_item_id).await.unwrap().unwrap();
        assert_eq!(after_item.published_at, Some(exact_atom_ts));
        assert_eq!(after_item.inbox_state, InboxState::Dismissed);
        assert_eq!(after_item.read_at, before_item.read_at);
        assert_eq!(after_item.duration, Some(12 * 60 + 34));

        // 2. Continue to Page 3 with archive_only = true -> inserts oldestVid003 as Dismissed and ends history.
        let res2 = svc
            .feeds()
            .backfill_youtube(
                &channel_feed.id,
                FeedBackfillOptions {
                    continuation: res1.continuation.clone(),
                    api_key: res1.api_key.clone(),
                    client_version: res1.client_version.clone(),
                    max_pages: 3,
                    skip_known_pages: true,
                    archive_only: true,
                },
            )
            .await
            .unwrap();
        assert_eq!(res2.pages_fetched, 1);
        assert_eq!(res2.inserted, 1);
        assert!(!res2.has_more);
        assert_eq!(res2.continuation, None);

        let all_channel_items = svc
            .items()
            .list_page(&ItemFilter {
                feed_id: Some(channel_feed.id.clone()),
                status: Some(ItemStatusFilter::All),
                per_page: Some(20),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        assert_eq!(all_channel_items.items.len(), 3);
        let older2 = all_channel_items
            .items
            .iter()
            .find(|i| i.url.as_str().ends_with("olderVid0002"))
            .unwrap();
        assert_eq!(older2.inbox_state, InboxState::Unread);
        assert_eq!(older2.duration, Some(25 * 60 + 10));
        assert_eq!(older2.author.as_deref(), Some("3Blue1Brown"));

        let oldest3 = all_channel_items
            .items
            .iter()
            .find(|i| i.url.as_str().ends_with("oldestVid003"))
            .unwrap();
        assert_eq!(oldest3.inbox_state, InboxState::Dismissed);
        assert_eq!(oldest3.duration, Some(3_605));

        // 3. Playlist backfill attaches existingVid1 to playlist without altering its state and inserts playlistOnly1
        let playlist_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"
                ))
                .unwrap(),
                Some("Linear Algebra Series"),
                None,
            )
            .await
            .unwrap();
        let pl_res = svc
            .feeds()
            .backfill_youtube(&playlist_feed.id, FeedBackfillOptions::default())
            .await
            .unwrap();
        assert_eq!(pl_res.inserted, 1);
        assert_eq!(pl_res.linked, 1);
        assert_eq!(pl_res.existing, 0);
        assert!(!pl_res.has_more);

        let pl_items = svc
            .items()
            .list_page(&ItemFilter {
                feed_id: Some(playlist_feed.id.clone()),
                status: Some(ItemStatusFilter::All),
                per_page: Some(20),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        assert_eq!(pl_items.items.len(), 2);
        let pl_only =
            pl_items.items.iter().find(|i| i.url.as_str().ends_with("playlistOnly1")).unwrap();
        assert_eq!(pl_only.author.as_deref(), Some("Guest Creator"));
        assert_eq!(pl_only.duration, Some(320));

        // 4. Reject non-YouTube feed and reject continuation without api_key
        let rss_feed = db
            .feeds()
            .create(FeedType::Rss, &Url::parse("https://example.com/rss.xml").unwrap(), None, None)
            .await
            .unwrap();
        let non_yt_err = svc
            .feeds()
            .backfill_youtube(&rss_feed.id, FeedBackfillOptions::default())
            .await
            .unwrap_err();
        assert!(matches!(non_yt_err, AppError::BadRequest(_)));

        let missing_key_err = svc
            .feeds()
            .backfill_youtube(
                &channel_feed.id,
                FeedBackfillOptions {
                    continuation: Some("CONT_PAGE_2".to_owned()),
                    api_key: None,
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap_err();
        assert!(matches!(missing_key_err, AppError::BadRequest(_)));

        let bad_key_err = svc
            .feeds()
            .backfill_youtube(
                &channel_feed.id,
                FeedBackfillOptions {
                    continuation: Some("CONT_PAGE_2".to_owned()),
                    api_key: Some("bad&key=1".to_owned()),
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap_err();
        assert!(matches!(bad_key_err, AppError::BadRequest(_)));
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_youtube_backfill_linked_skip_known_pages_channel_title_retention_and_token_cap() {
        use crate::db::{ItemFilter, ItemStatusFilter, PollBatch, PollItemCandidate};

        struct MultiPageFetcher {
            html_pages: HashMap<String, String>,
            post_responses: HashMap<String, String>,
        }

        impl FeedFetcher for MultiPageFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed: {url}")))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let res = self
                    .html_pages
                    .get(url.as_str())
                    .cloned()
                    .map(Some)
                    .ok_or_else(|| anyhow::anyhow!("unexpected html url: {url}"));
                std::future::ready(res)
            }

            fn post_json(
                &self,
                _url: &Url,
                json_body: &str,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let parsed: serde_json::Value = serde_json::from_str(json_body).unwrap();
                let token = parsed["continuation"].as_str().unwrap_or_default();
                let res = self
                    .post_responses
                    .get(token)
                    .cloned()
                    .map(Some)
                    .ok_or_else(|| anyhow::anyhow!("unexpected continuation token: {token}"));
                std::future::ready(res)
            }
        }

        let channel_id = "UCUntitledChan0000000001";
        let playlist_id = "PLCrossFeedLinkTest00001";
        let channel_browse_url = format!("https://www.youtube.com/channel/{channel_id}/videos");
        let playlist_browse_url = format!("https://www.youtube.com/playlist?list={playlist_id}");

        // Channel page 1 has only an already-known video; page 2 has an older video with no explicit author.
        // Because feed.title is None, page 2 must inherit "Resolved Channel Name" from page 1!
        let channel_page_1 = r#"<html><head><script>
            ytcfg.set({"INNERTUBE_API_KEY":"AIzaRetainTitleKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
        </script></head><body><script>
            var ytInitialData = {
              "metadata": { "channelMetadataRenderer": { "title": "Resolved Channel Name" } },
              "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
                "selected": true,
                "content": { "richGridRenderer": { "contents": [
                  { "richItemRenderer": { "content": { "videoRenderer": {
                    "videoId": "sharedVid01",
                    "title": { "simpleText": "Shared Video 1" }
                  } } } },
                  { "continuationItemRenderer": { "continuationEndpoint": {
                    "continuationCommand": { "token": "CHAN_CONT_2" }
                  } } }
                ] } }
              } }] } }
            };
        </script></body></html>"#;

        let channel_page_2 = r#"{
          "onResponseReceivedActions": [{
            "appendContinuationItemsAction": {
              "continuationItems": [
                { "richItemRenderer": { "content": { "videoRenderer": {
                  "videoId": "chanOlder02",
                  "title": { "simpleText": "Channel Older Video 2" }
                } } } }
              ]
            }
          }]
        }"#;

        // Playlist page 1 has ONLY `sharedVid01` (already in DB via channel feed, NOT yet in playlist) + continuation.
        let playlist_page_1 = r#"<html><head><script>
            ytcfg.set({"INNERTUBE_API_KEY":"AIzaPlaylistLinkKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
        </script></head><body><script>
            var ytInitialData = {
              "metadata": { "playlistMetadataRenderer": { "title": "Cross-Feed Playlist" } },
              "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
                "selected": true,
                "content": { "sectionListRenderer": { "contents": [{ "itemSectionRenderer": {
                  "contents": [{ "playlistVideoListRenderer": { "contents": [
                    { "playlistVideoRenderer": {
                      "videoId": "sharedVid01",
                      "title": { "simpleText": "Shared Video 1" }
                    } },
                    { "continuationItemRenderer": { "continuationEndpoint": {
                      "continuationCommand": { "token": "PL_CONT_2" }
                    } } }
                  ] } }]
                } }] } }
              } }] } }
            };
        </script></body></html>"#;

        let playlist_page_2 = r#"{
          "onResponseReceivedActions": [{
            "appendContinuationItemsAction": {
              "continuationItems": [
                { "playlistVideoRenderer": {
                  "videoId": "plPage2Vid1",
                  "title": { "simpleText": "Playlist Page 2 Video" }
                } }
              ]
            }
          }]
        }"#;

        let fetcher = MultiPageFetcher {
            html_pages: HashMap::from([
                (channel_browse_url, channel_page_1.to_owned()),
                (playlist_browse_url, playlist_page_1.to_owned()),
            ]),
            post_responses: HashMap::from([
                ("CHAN_CONT_2".to_owned(), channel_page_2.to_owned()),
                ("PL_CONT_2".to_owned(), playlist_page_2.to_owned()),
            ]),
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        // Create untitled channel feed (`title: None`) and seed `sharedVid01`
        let untitled_channel = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"
                ))
                .unwrap(),
                None,
                None,
            )
            .await
            .unwrap();
        db.feeds()
            .record_poll_batch(
                &untitled_channel.id,
                &PollBatch {
                    title: None,
                    description: None,
                    language: None,
                    site_url: None,
                    feed_thumbnail_url: None,
                    items: vec![PollItemCandidate {
                        title: "Shared Video 1".to_owned(),
                        url: Url::parse("https://www.youtube.com/watch?v=sharedVid01").unwrap(),
                        guid: None,
                        creators: vec!["Resolved Channel Name".to_owned()],
                        published_at: None,
                        summary: String::new(),
                        content_html: None,
                        thumbnail_url: None,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                        podcast_meta: None,
                        content_type: crate::domain::ContentType::Video,
                    }],
                },
            )
            .await
            .unwrap();

        // 1. Channel backfill skips known page 1 -> page 2 inherits `Resolved Channel Name` even though feed.title is None!
        let chan_res = svc
            .feeds()
            .backfill_youtube(
                &untitled_channel.id,
                FeedBackfillOptions {
                    max_pages: 3,
                    skip_known_pages: true,
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(chan_res.pages_fetched, 2);
        assert_eq!(chan_res.inserted, 1);
        assert_eq!(chan_res.linked, 0);
        assert_eq!(chan_res.existing, 1);

        let chan_items = svc
            .items()
            .list_page(&ItemFilter {
                feed_id: Some(untitled_channel.id.clone()),
                status: Some(ItemStatusFilter::All),
                per_page: Some(20),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        let older =
            chan_items.items.iter().find(|i| i.url.as_str().ends_with("chanOlder02")).unwrap();
        assert_eq!(older.author.as_deref(), Some("Resolved Channel Name"));

        // 2. Playlist backfill with skip_known_pages=true stops on page 1 when linking `sharedVid01`!
        let playlist_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"
                ))
                .unwrap(),
                Some("Cross-Feed Playlist"),
                None,
            )
            .await
            .unwrap();

        let pl_first = svc
            .feeds()
            .backfill_youtube(
                &playlist_feed.id,
                FeedBackfillOptions {
                    max_pages: 3,
                    skip_known_pages: true,
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(pl_first.pages_fetched, 1);
        assert_eq!(pl_first.inserted, 0);
        assert_eq!(pl_first.linked, 1);
        assert_eq!(pl_first.existing, 0);
        assert_eq!(pl_first.continuation.as_deref(), Some("PL_CONT_2"));
        assert!(pl_first.has_more);

        // Re-running from page 1 now sees `sharedVid01` as existing in playlist and auto-advances to page 2!
        let pl_second = svc
            .feeds()
            .backfill_youtube(
                &playlist_feed.id,
                FeedBackfillOptions {
                    max_pages: 3,
                    skip_known_pages: true,
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(pl_second.pages_fetched, 2);
        assert_eq!(pl_second.inserted, 1);
        assert_eq!(pl_second.linked, 0);
        assert_eq!(pl_second.existing, 1);
        assert!(!pl_second.has_more);

        // 3. Oversized continuation token (> 4096 bytes) returns BadRequest
        let oversized_err = svc
            .feeds()
            .backfill_youtube(
                &untitled_channel.id,
                FeedBackfillOptions {
                    continuation: Some("A".repeat(MAX_YOUTUBE_CONTINUATION_BYTES + 1)),
                    api_key: Some("AIzaRetainTitleKey".to_owned()),
                    ..FeedBackfillOptions::default()
                },
            )
            .await
            .unwrap_err();
        assert!(matches!(oversized_err, AppError::BadRequest(_)));
    }

    #[tokio::test]
    async fn test_youtube_backfill_auto_fills_missing_channel_avatar_from_page_1() {
        let cid = "UCAutoFillAvatarTest0001";
        let pl_id = "PLAutoFillAvatarSkip0001";
        let channel_browse_url = format!("https://www.youtube.com/channel/{cid}/videos");
        let playlist_browse_url = format!("https://www.youtube.com/playlist?list={pl_id}");
        let avatar_url = "https://yt3.googleusercontent.com/ytc/backfill-avatar=s900";

        let channel_html = format!(
            r#"<!DOCTYPE html><html><head>
                <meta property="og:image" content="{avatar_url}">
                <script>ytcfg.set({{"INNERTUBE_API_KEY":"AIzaAvatarKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"}});</script>
            </head><body><script>
                var ytInitialData = {{
                  "metadata": {{ "channelMetadataRenderer": {{ "title": "Avatar Chan" }} }},
                  "contents": {{ "twoColumnBrowseResultsRenderer": {{ "tabs": [{{ "tabRenderer": {{
                    "selected": true,
                    "content": {{ "richGridRenderer": {{ "contents": [
                      {{ "richItemRenderer": {{ "content": {{ "videoRenderer": {{
                        "videoId": "avatarVid01",
                        "title": {{ "simpleText": "Avatar Video 1" }}
                      }} }} }} }}
                    ] }} }}
                  }} }}] }} }}
                }};
            </script></body></html>"#
        );
        let playlist_html = format!(
            r#"<!DOCTYPE html><html><head>
                <meta property="og:image" content="{avatar_url}">
                <script>ytcfg.set({{"INNERTUBE_API_KEY":"AIzaPlaylistKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"}});</script>
            </head><body><script>
                var ytInitialData = {{
                  "metadata": {{ "playlistMetadataRenderer": {{ "title": "Playlist" }} }},
                  "contents": {{ "twoColumnBrowseResultsRenderer": {{ "tabs": [{{ "tabRenderer": {{
                    "selected": true,
                    "content": {{ "sectionListRenderer": {{ "contents": [{{ "itemSectionRenderer": {{
                      "contents": [{{ "playlistVideoListRenderer": {{ "contents": [
                        {{ "playlistVideoRenderer": {{
                          "videoId": "avatarPlVid",
                          "title": {{ "simpleText": "Playlist Vid" }}
                        }} }}
                      ] }} }}]
                    }} }}] }} }}
                  }} }}] }} }}
                }};
            </script></body></html>"#
        );

        let fetcher = MapFeedFetcher(HashMap::from([
            (channel_browse_url, channel_html),
            (playlist_browse_url, playlist_html),
        ]));
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        let channel_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}"))
                    .unwrap(),
                Some("Avatar Chan"),
                None,
            )
            .await
            .unwrap();
        assert_eq!(channel_feed.thumbnail_url, None);

        let playlist_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?playlist_id={pl_id}"
                ))
                .unwrap(),
                Some("Playlist"),
                None,
            )
            .await
            .unwrap();

        let _ = svc
            .feeds()
            .backfill_youtube(&channel_feed.id, FeedBackfillOptions::default())
            .await
            .unwrap();
        let updated_channel = db.feeds().get(&channel_feed.id).await.unwrap().unwrap();
        assert_eq!(updated_channel.thumbnail_url.as_deref(), Some(avatar_url));

        // Playlists must NOT steal og:image as a channel avatar
        let _ = svc
            .feeds()
            .backfill_youtube(&playlist_feed.id, FeedBackfillOptions::default())
            .await
            .unwrap();
        let updated_playlist = db.feeds().get(&playlist_feed.id).await.unwrap().unwrap();
        assert_eq!(updated_playlist.thumbnail_url, None);
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_refresh_youtube_avatars_skips_existing_and_playlists_and_supports_force() {
        let cid_missing = "UCMissingAvatarChan00001";
        let cid_existing = "UCExistingAvatarChan0002";
        let cid_no_og = "UCTerminatedChan00000003";
        let pl_id = "PLAvatarSkipPlaylist0004";

        let avatar_new = "https://yt3.googleusercontent.com/ytc/new-avatar=s900";
        let avatar_old = "https://yt3.googleusercontent.com/ytc/old-avatar=s900";
        let avatar_forced = "https://yt3.googleusercontent.com/ytc/forced-avatar=s900";

        let rss_icon = "https://example.com/blog-icon.png";
        let rss_xml = format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
                <title>Example RSS</title>
                <link>https://example.com/</link>
                <image><url>{rss_icon}</url><title>Example RSS</title><link>https://example.com/</link></image>
            </channel></rss>"#
        );

        let fetcher = MapFeedFetcher(HashMap::from([
            (
                format!("https://www.youtube.com/channel/{cid_missing}"),
                format!(
                    r#"<!DOCTYPE html><html><head><meta property="og:image" content="{avatar_new}"></head><body></body></html>"#
                ),
            ),
            (
                format!("https://www.youtube.com/channel/{cid_existing}"),
                format!(
                    r#"<!DOCTYPE html><html><head><meta property="og:image" content="{avatar_forced}"></head><body></body></html>"#
                ),
            ),
            (
                format!("https://www.youtube.com/channel/{cid_no_og}"),
                "<!DOCTYPE html><html><head><title>YouTube</title></head><body>Terminated</body></html>"
                    .to_owned(),
            ),
            ("https://example.com/rss.xml".to_owned(), rss_xml),
        ]));

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        let feed_missing = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?channel_id={cid_missing}"
                ))
                .unwrap(),
                Some("Missing Avatar"),
                None,
            )
            .await
            .unwrap();
        let feed_existing = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?channel_id={cid_existing}"
                ))
                .unwrap(),
                CreateFeedParams {
                    title: Some("Existing Avatar"),
                    poll_interval: 30,
                    thumbnail_url: Some(avatar_old),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let feed_no_og = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?channel_id={cid_no_og}"
                ))
                .unwrap(),
                Some("No OG Channel"),
                None,
            )
            .await
            .unwrap();
        let _feed_playlist = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!(
                    "https://www.youtube.com/feeds/videos.xml?playlist_id={pl_id}"
                ))
                .unwrap(),
                Some("Some Playlist"),
                None,
            )
            .await
            .unwrap();
        let feed_rss = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://example.com/rss.xml").unwrap(),
                Some("RSS"),
                None,
            )
            .await
            .unwrap();

        // 1. Targeting an RSS feed succeeds and persists its XML icon + site_url
        let rss_report =
            svc.feeds().refresh_avatars(Some(&feed_rss.id), false, |_, _, _| {}).await.unwrap();
        assert_eq!(rss_report.updated, 1);
        assert_eq!(rss_report.failed, 0);
        let refreshed_rss = db.feeds().get(&feed_rss.id).await.unwrap().unwrap();
        assert_eq!(refreshed_rss.thumbnail_url.as_deref(), Some(rss_icon));
        assert_eq!(refreshed_rss.site_url.as_deref(), Some("https://example.com/"));

        // 2. Bulk refresh without --force updates missing YouTube channel, skips already-set (both YouTube & RSS) & playlist, marks missing og:image as not_found
        let report = svc.feeds().refresh_avatars(None, false, |_, _, _| {}).await.unwrap();
        assert_eq!(report.updated, 1);
        assert_eq!(report.already_set, 2);
        assert_eq!(report.skipped_non_channel, 1);
        assert_eq!(report.not_found, 1);
        assert_eq!(report.failed, 0);
        assert_eq!(report.results.len(), 5);

        assert_eq!(
            db.feeds().get(&feed_missing.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some(avatar_new)
        );
        assert_eq!(
            db.feeds().get(&feed_existing.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some(avatar_old)
        );
        assert_eq!(db.feeds().get(&feed_no_og.id).await.unwrap().unwrap().thumbnail_url, None);

        // 3. Targeted refresh with force=true overwrites existing avatar
        let forced =
            svc.feeds().refresh_avatars(Some(&feed_existing.id), true, |_, _, _| {}).await.unwrap();
        assert_eq!(forced.updated, 1);
        assert_eq!(forced.already_set, 0);
        assert_eq!(forced.failed, 0);
        assert_eq!(
            db.feeds().get(&feed_existing.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some(avatar_forced)
        );

        // 4. Re-running with force=true when avatar is unchanged reports already_set (no HLC churn)
        let unchanged =
            svc.feeds().refresh_avatars(Some(&feed_existing.id), true, |_, _, _| {}).await.unwrap();
        assert_eq!(unchanged.updated, 0);
        assert_eq!(unchanged.already_set, 1);
        assert_eq!(unchanged.failed, 0);
    }

    #[tokio::test]
    async fn test_youtube_create_backfill_and_avatar_refresh_populate_and_heal_channel_titles() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let cid_handle = "UCYO_jab_esuFRV4b17AJtAw";
        let cid_backfill = "UCuAXFkgsw1L7xaCfnd5JJOw";
        let cid_avatar = "UC9-y-6csu5WGm29I7JiwpnA";

        let handle_html = format!(
            r#"<!DOCTYPE html><html><head>
                <meta property="og:title" content="3Blue1Brown">
                <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/3b1b=s900">
                <link rel="canonical" href="https://www.youtube.com/channel/{cid_handle}">
            </head><body></body></html>"#
        );
        let backfill_html = format!(
            r#"<!DOCTYPE html><html><head></head><body><script>
                var ytInitialData = {{
                    "metadata": {{"channelMetadataRenderer": {{"title": "Rick Astley", "externalId": "{cid_backfill}"}}}},
                    "contents": {{"twoColumnBrowseResultsRenderer": {{"tabs": [{{"tabRenderer": {{"selected": true, "content": {{"richGridRenderer": {{"contents": []}}}}}}}}]}}}}
                }};
            </script></body></html>"#
        );
        let avatar_html = format!(
            r#"<!DOCTYPE html><html><head>
                <meta property="og:title" content="Computerphile - YouTube">
                <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/comp=s900">
                <link rel="canonical" href="https://www.youtube.com/channel/{cid_avatar}">
            </head><body></body></html>"#
        );

        let fetcher = MapFeedFetcher(HashMap::from([
            ("https://www.youtube.com/@3Blue1Brown".to_owned(), handle_html),
            (format!("https://www.youtube.com/channel/{cid_backfill}/videos"), backfill_html),
            (format!("https://www.youtube.com/channel/{cid_avatar}"), avatar_html),
        ]));
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        // 1. Subscribing via @handle without an explicit title immediately sets the discovered channel title
        let source = FeedService::parse_source("@3Blue1Brown").unwrap();
        let created = svc
            .feeds()
            .create(FeedType::Rss, source, None, None, None, None, None, None)
            .await
            .unwrap();
        assert_eq!(created.title.as_deref(), Some("3Blue1Brown"));

        // 2. Backfilling a YouTube feed whose feed_title was poisoned with its URL heals its title
        let bf_url = Url::parse(&format!(
            "https://www.youtube.com/feeds/videos.xml?channel_id={cid_backfill}"
        ))
        .unwrap();
        let bf_feed = db.feeds().create(FeedType::Youtube, &bf_url, None, None).await.unwrap();
        sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
            .bind(bf_url.as_str())
            .bind(&bf_feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        let _ = svc
            .feeds()
            .backfill_youtube(&bf_feed.id, FeedBackfillOptions::default())
            .await
            .unwrap();
        assert_eq!(
            db.feeds().get(&bf_feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("Rick Astley")
        );

        // 3. Avatar refresh also heals a placeholder title when fetching the channel page
        let av_url = Url::parse(&format!(
            "https://www.youtube.com/feeds/videos.xml?channel_id={cid_avatar}"
        ))
        .unwrap();
        let av_feed = db.feeds().create(FeedType::Youtube, &av_url, None, None).await.unwrap();
        let report =
            svc.feeds().refresh_avatars(Some(&av_feed.id), false, |_, _, _| {}).await.unwrap();
        assert_eq!(report.updated, 1);
        assert_eq!(report.results[0].title, "Computerphile");
        assert_eq!(
            db.feeds().get(&av_feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("Computerphile")
        );
    }

    #[tokio::test]
    async fn test_youtube_create_placeholder_title_and_consent_page_guard() {
        let cid_handle = "UCYO_jab_esuFRV4b17AJtAw";
        let cid_consent = "UC2C_jShtL725hvbm1arSV9w";
        let consent_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Before you continue to YouTube">
            <title>Before you continue to YouTube</title>
        </head><body></body></html>"#;
        let fetcher = MapFeedFetcher(HashMap::from([
            (
                "https://www.youtube.com/@3Blue1Brown".to_owned(),
                format!(
                    r#"<!DOCTYPE html><html><head>
                        <meta property="og:title" content="3Blue1Brown">
                        <link rel="canonical" href="https://www.youtube.com/channel/{cid_handle}">
                    </head><body></body></html>"#
                ),
            ),
            (format!("https://www.youtube.com/channel/{cid_consent}"), consent_html.to_owned()),
        ]));
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        let url_title = format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid_handle}");
        let created_with_url_title = svc
            .feeds()
            .create(
                FeedType::Rss,
                FeedService::parse_source("@3Blue1Brown").unwrap(),
                Some(&url_title),
                None,
                None,
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert_eq!(created_with_url_title.title.as_deref(), Some("3Blue1Brown"));

        let consent_url = Url::parse(&format!(
            "https://www.youtube.com/feeds/videos.xml?channel_id={cid_consent}"
        ))
        .unwrap();
        let consent_feed =
            db.feeds().create(FeedType::Youtube, &consent_url, None, None).await.unwrap();
        let consent_report =
            svc.feeds().refresh_avatars(Some(&consent_feed.id), false, |_, _, _| {}).await.unwrap();
        assert_eq!(consent_report.not_found, 1);
        assert_eq!(db.feeds().get(&consent_feed.id).await.unwrap().unwrap().title, None);
    }

    #[tokio::test]
    async fn test_youtube_html_fetch_retries_wrapped_retryable_http_errors_only() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct WrappedErrorFetcher {
            attempts: Arc<AtomicUsize>,
            status: reqwest::StatusCode,
            succeed_after: usize,
        }

        impl FeedFetcher for WrappedErrorFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("unexpected feed fallback")))
            }

            fn fetch_html(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let n = self.attempts.fetch_add(1, Ordering::SeqCst);
                let status = self.status;
                let succeed_after = self.succeed_after;
                std::future::ready(if n < succeed_after {
                    Err(anyhow::Error::from(HttpFetchError::HttpStatus { status })
                        .context("wrapped upstream fetch failure"))
                } else {
                    Ok(Some("<html><body>ok</body></html>".to_owned()))
                })
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let browse_url = Url::parse("https://www.youtube.com/channel/UC123/videos").unwrap();
        let avatar_url = Url::parse("https://www.youtube.com/channel/UC123").unwrap();

        // 1. Wrapped retryable HTTP 429 is retried by fetch_youtube_browse_html
        let browse_attempts = Arc::new(AtomicUsize::new(0));
        let browse_svc = RocheService::new(
            db.clone(),
            WrappedErrorFetcher {
                attempts: Arc::clone(&browse_attempts),
                status: reqwest::StatusCode::TOO_MANY_REQUESTS,
                succeed_after: 2,
            },
            Config::default(),
        );
        let html = browse_svc.feeds().fetch_youtube_browse_html(&browse_url).await.unwrap();
        assert_eq!(html, "<html><body>ok</body></html>");
        assert_eq!(browse_attempts.load(Ordering::SeqCst), 3);

        // 2. Wrapped retryable HTTP 503 is retried by fetch_youtube_channel_avatar_html
        let avatar_attempts = Arc::new(AtomicUsize::new(0));
        let avatar_svc = RocheService::new(
            db.clone(),
            WrappedErrorFetcher {
                attempts: Arc::clone(&avatar_attempts),
                status: reqwest::StatusCode::SERVICE_UNAVAILABLE,
                succeed_after: 1,
            },
            Config::default(),
        );
        let avatar_html =
            avatar_svc.feeds().fetch_youtube_channel_avatar_html(&avatar_url).await.unwrap();
        assert_eq!(avatar_html.as_deref(), Some("<html><body>ok</body></html>"));
        assert_eq!(avatar_attempts.load(Ordering::SeqCst), 2);

        // 3. Wrapped non-retryable HTTP 400 is not retried
        let bad_req_attempts = Arc::new(AtomicUsize::new(0));
        let bad_req_svc = RocheService::new(
            db,
            WrappedErrorFetcher {
                attempts: Arc::clone(&bad_req_attempts),
                status: reqwest::StatusCode::BAD_REQUEST,
                succeed_after: 1,
            },
            Config::default(),
        );
        let err = bad_req_svc.feeds().fetch_youtube_browse_html(&browse_url).await;
        assert!(matches!(err, Err(AppError::BadGateway(_))));
        assert_eq!(bad_req_attempts.load(Ordering::SeqCst), 1);
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_feed_create_opml_and_refresh_avatars_cover_all_feed_types() {
        struct RichFeedFetcher {
            feeds: HashMap<String, String>,
            html: HashMap<String, String>,
            valid_icons: std::collections::HashSet<String>,
        }

        impl FeedFetcher for RichFeedFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let res = self
                    .feeds
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("missing feed {url}"));
                std::future::ready(res)
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                std::future::ready(Ok(self.html.get(url.as_str()).cloned()))
            }

            fn probe_favicon(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<bool>> + Send {
                std::future::ready(Ok(self.valid_icons.contains(url.as_str())))
            }
        }

        let blog_html = r#"<!doctype html><html><head>
            <title>Essays Blog</title>
            <link rel="alternate" type="application/rss+xml" href="/feed.xml">
            <link rel="apple-touch-icon" sizes="180x180" href="/apple-touch-icon.png">
        </head><body>Hello</body></html>"#;
        let blog_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
                <title>Essays Blog</title>
                <link>https://essays.example.com/</link>
            </channel></rss>"#;
        let pod_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
                <title>Deep Pod</title>
                <link>https://deeppod.example.com/</link>
                <itunes:image href="https://cdn.deeppod.example.com/cover.jpg"/>
            </channel></rss>"#;
        let arxiv_html = r#"<!doctype html><html><head>
            <link rel="icon" href="/static/browse/0.3.4/images/icons/favicon-32x32.png" sizes="32x32">
        </head></html>"#;

        let fetcher = RichFeedFetcher {
            feeds: HashMap::from([
                ("https://essays.example.com/".to_owned(), blog_html.to_owned()),
                ("https://essays.example.com/feed.xml".to_owned(), blog_xml.to_owned()),
                ("https://feeds.simplecast.com/deeppod".to_owned(), pod_xml.to_owned()),
            ]),
            html: HashMap::from([
                ("https://essays.example.com/".to_owned(), blog_html.to_owned()),
                ("https://arxiv.org/".to_owned(), arxiv_html.to_owned()),
            ]),
            valid_icons: std::collections::HashSet::from([
                "https://essays.example.com/apple-touch-icon.png".to_owned(),
                "https://arxiv.org/static/browse/0.3.4/images/icons/favicon-32x32.png".to_owned(),
            ]),
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), fetcher, Config::default());

        // 1. Subscribing via blog HTML page discovers feed URL, site_url, title, and verified favicon
        let created_blog = svc
            .feeds()
            .create(
                FeedType::Rss,
                FeedService::parse_source("https://essays.example.com/").unwrap(),
                None,
                None,
                None,
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert_eq!(created_blog.url.as_str(), "https://essays.example.com/feed.xml");
        assert_eq!(created_blog.site_url.as_deref(), Some("https://essays.example.com/"));
        assert_eq!(created_blog.title.as_deref(), Some("Essays Blog"));
        assert_eq!(
            created_blog.thumbnail_url.as_deref(),
            Some("https://essays.example.com/apple-touch-icon.png")
        );

        // 2. OPML export emits htmlUrl and import_opml round-trips it into site_url
        let opml_xml = svc.feeds().export_opml().await.unwrap();
        assert!(opml_xml.contains(r#"htmlUrl="https://essays.example.com/""#));
        let db2 = Db::connect("sqlite::memory:").await.unwrap();
        let svc2 =
            RocheService::new(db2.clone(), crate::ingest::OfflineFeedFetcher, Config::default());
        let imported = svc2.feeds().import_opml(opml_xml).await.unwrap();
        assert_eq!(imported.len(), 1);
        assert_eq!(imported[0].site_url.as_deref(), Some("https://essays.example.com/"));

        // 3. Existing Podcast & arXiv feeds with missing icons heal via refresh_avatars
        let pod_feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.simplecast.com/deeppod").unwrap(),
                Some("Deep Pod"),
                None,
            )
            .await
            .unwrap();
        let arxiv_feed = db
            .feeds()
            .create(
                FeedType::Arxiv,
                &Url::parse("https://rss.arxiv.org/rss/cs.PL").unwrap(),
                Some("arXiv cs.PL"),
                None,
            )
            .await
            .unwrap();

        let report = svc.feeds().refresh_avatars(None, false, |_, _, _| {}).await.unwrap();
        assert_eq!(report.updated, 2);
        assert_eq!(report.already_set, 1);
        assert_eq!(report.failed, 0);

        let refreshed_pod = db.feeds().get(&pod_feed.id).await.unwrap().unwrap();
        assert_eq!(refreshed_pod.site_url.as_deref(), Some("https://deeppod.example.com/"));
        assert_eq!(
            refreshed_pod.thumbnail_url.as_deref(),
            Some("https://cdn.deeppod.example.com/cover.jpg")
        );
        let refreshed_arxiv = db.feeds().get(&arxiv_feed.id).await.unwrap().unwrap();
        assert_eq!(
            refreshed_arxiv.thumbnail_url.as_deref(),
            Some("https://arxiv.org/static/browse/0.3.4/images/icons/favicon-32x32.png")
        );
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines, clippy::items_after_statements)]
    async fn test_slow_favicon_never_aborts_rss_discovery_and_refresh_avatars_surfaces_errors() {
        struct SlowFaviconFetcher;

        impl FeedFetcher for SlowFaviconFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let s = url.as_str().to_owned();
                async move {
                    if s == "https://slowicon.example.com/" {
                        Ok(r#"<!doctype html><html><head>
                            <link rel="alternate" type="application/rss+xml" href="/feed.xml">
                            <link rel="icon" href="/slow.png">
                        </head></html>"#
                            .to_owned())
                    } else if s == "https://slowicon.example.com/feed.xml" {
                        Ok(r#"<?xml version="1.0"?><rss version="2.0"><channel>
                            <title>Slow Icon Blog</title>
                            <link>https://slowicon.example.com/</link>
                        </channel></rss>"#
                            .to_owned())
                    } else {
                        Err(anyhow::anyhow!("upstream HTTP 500"))
                    }
                }
            }

            async fn probe_favicon(&self, _url: &Url) -> anyhow::Result<bool> {
                tokio::time::sleep(Duration::from_secs(30)).await;
                Ok(true)
            }
        }

        // 1. A 30s stalled favicon probe is bounded to 3s and NEVER blows discover_feed_url_if_needed's
        //    15s timeout or discards the discovered RSS feed_url/site_url/title.
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db.clone(), SlowFaviconFetcher, Config::default());
        let created = svc
            .feeds()
            .create(
                FeedType::Rss,
                FeedService::parse_source("https://slowicon.example.com/").unwrap(),
                None,
                None,
                None,
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert_eq!(created.url.as_str(), "https://slowicon.example.com/feed.xml");
        assert_eq!(created.site_url.as_deref(), Some("https://slowicon.example.com/"));
        assert_eq!(created.title.as_deref(), Some("Slow Icon Blog"));
        assert_eq!(created.thumbnail_url, None);

        // 2. refresh_avatars surfaces OfflineModeBlocked immediately as failed (not not_found)
        let offline_svc =
            RocheService::new(db.clone(), crate::ingest::OfflineFeedFetcher, Config::default());
        let offline_report = offline_svc
            .feeds()
            .refresh_avatars(Some(&created.id), false, |_, _, _| {})
            .await
            .unwrap();
        assert_eq!(offline_report.failed, 1);
        assert_eq!(offline_report.not_found, 0);
        assert_eq!(offline_report.results[0].status, "failed");

        // 3. refresh_avatars surfaces upstream fetch_feed error when homepage has no icon
        struct FailingFeedFetcher;
        impl FeedFetcher for FailingFeedFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("upstream HTTP 500")))
            }
        }
        let broken_svc = RocheService::new(db.clone(), FailingFeedFetcher, Config::default());
        let broken_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://broken-upstream.example.com/rss.xml").unwrap(),
                Some("Broken RSS"),
                None,
            )
            .await
            .unwrap();
        let broken_report = broken_svc
            .feeds()
            .refresh_avatars(Some(&broken_feed.id), false, |_, _, _| {})
            .await
            .unwrap();
        assert_eq!(broken_report.failed, 1);
        assert_eq!(broken_report.not_found, 0);

        // 4. YouTube refresh_avatars backfills missing site_url and preserves None on edited_hlc Ok(false)
        let cid = "UCEditedYtSiteBackfill01";
        let yt_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}"))
                    .unwrap(),
                Some("Edited YT"),
                None,
            )
            .await
            .unwrap();
        sqlx::query(
            r#"UPDATE entries SET metadata_json = '{"edited_hlc":"001800000000500-0001-peer"}' WHERE id = ?"#,
        )
        .bind(&yt_feed.id)
        .execute(db.pool())
        .await
        .unwrap();
        let yt_fetcher = MapFeedFetcher(HashMap::from([(
            format!("https://www.youtube.com/channel/{cid}"),
            r#"<!doctype html><html><head><meta property="og:image" content="https://yt3.googleusercontent.com/ytc/blocked=s900"></head></html>"#
                .to_owned(),
        )]));
        let yt_svc = RocheService::new(db.clone(), yt_fetcher, Config::default());
        let yt_report =
            yt_svc.feeds().refresh_avatars(Some(&yt_feed.id), false, |_, _, _| {}).await.unwrap();
        assert_eq!(yt_report.already_set, 1);
        assert_eq!(yt_report.results[0].thumbnail_url, None);
        assert_eq!(
            db.feeds().get(&yt_feed.id).await.unwrap().unwrap().site_url.as_deref(),
            Some(format!("https://www.youtube.com/channel/{cid}").as_str())
        );
    }
}
