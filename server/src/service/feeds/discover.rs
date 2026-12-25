use std::time::Duration;

use url::Url;

use super::FeedService;
use crate::{
    domain::FeedType,
    feeds::{discover_feed_metadata, is_url_placeholder_feed_title},
    ingest::{
        FeedFetcher, FeedIngester, MAX_YOUTUBE_DISCOVERY_HTML_BYTES,
        discover_feed_icon_with_timeout, fetch_youtube_html, probe_favicon_candidates_with_timeout,
    },
    service::AppError,
    util::media_urls::{
        canonical_youtube_watch_url, extract_youtube_channel_id, is_arxiv_host,
        is_youtube_feed_url, is_youtube_host,
    },
};

#[cfg(not(test))]
const CREATE_FAVICON_DISCOVERY_TIMEOUT: Duration = Duration::from_secs(3);
#[cfg(test)]
const CREATE_FAVICON_DISCOVERY_TIMEOUT: Duration = Duration::from_millis(50);

#[derive(Debug, Clone)]
pub(super) struct DiscoveredFeedTarget {
    pub(super) feed_type: FeedType,
    pub(super) feed_url: Url,
    pub(super) site_url: Option<String>,
    pub(super) discovered_title: Option<String>,
    pub(super) icon_url: Option<String>,
}

impl FeedService<'_> {
    pub(super) async fn discover_feed_url_if_needed(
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

    pub(super) async fn fetch_youtube_page_html(&self, url: &Url) -> Option<(Url, String)> {
        let mut urls_to_try = Vec::with_capacity(2);
        if let Some(watch_url) = canonical_youtube_watch_url(url)
            && watch_url != *url
        {
            urls_to_try.push(watch_url);
        }
        urls_to_try.push(url.clone());

        for candidate_url in urls_to_try {
            if let Ok(Some(html)) = fetch_youtube_html(
                &self.service.fetcher,
                &candidate_url,
                Some(Duration::from_secs(8)),
                true,
            )
            .await
            {
                return Some((candidate_url, html));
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
                .map(|cid| format!("https://www.youtube.com/channel/{cid}"))
                .or_else(|| {
                    crate::util::media_urls::extract_youtube_playlist_id(validated_url.as_str())
                        .map(|pid| format!("https://www.youtube.com/playlist?list={pid}"))
                });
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
            let discovered = if raw_html.len() <= MAX_YOUTUBE_DISCOVERY_HTML_BYTES {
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
}
