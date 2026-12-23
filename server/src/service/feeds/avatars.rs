use std::{sync::Arc, time::Duration};

use tokio::{sync::Semaphore, task::JoinSet};
use url::Url;

use super::{FeedAvatarRefreshOutcome, FeedAvatarRefreshReport, FeedService};
use crate::{
    content::HttpFetchError,
    db::Feed,
    domain::FeedType,
    feeds::discover_feed_metadata,
    ingest::{
        FeedFetcher, FeedIngester, YoutubeHtmlFetchError, discover_feed_icon_detailed,
        is_offline_blocked,
    },
    service::AppError,
    util::{
        media_urls::extract_youtube_channel_id,
        url_guard::{sanitize_upstream_error, validate_public_url},
    },
};

const YOUTUBE_AVATAR_REFRESH_CONCURRENCY: usize = 4;
const YOUTUBE_AVATAR_REQUEST_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Debug, Clone)]
struct AvatarFetchTarget {
    idx: usize,
    feed: Feed,
    title: String,
    youtube_channel_id: Option<String>,
}

impl FeedService<'_> {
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

    pub(super) async fn fetch_youtube_channel_avatar_html(
        &self,
        url: &Url,
    ) -> Result<Option<String>, String> {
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
