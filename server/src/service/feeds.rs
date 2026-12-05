use std::time::Duration;

use url::Url;

use super::{
    AppError, RocheService,
    refresh::{SourceRefreshRunner, map_poll_error, map_source_url_error, validate_poll_interval},
};
use crate::{
    content::HtmlSanitizer,
    db::Feed,
    domain::{FeedType, OpmlOutline},
    feeds::{FeedSource, OpmlDocument},
    ingest::{FeedFetcher, FeedIngester, PollOutcome},
    util::{
        media_urls::{
            canonical_youtube_watch_url, is_arxiv_host, is_youtube_feed_url, is_youtube_host,
        },
        url_guard::validate_public_url,
    },
};

#[derive(Debug, Clone)]
struct DiscoveredFeedTarget {
    feed_type: FeedType,
    feed_url: Url,
    channel_avatar_url: Option<String>,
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

    pub async fn create(
        &self,
        feed_type: FeedType,
        source: FeedSource,
        title: Option<&str>,
        description: Option<&str>,
        include_shorts: Option<bool>,
    ) -> Result<Feed, AppError> {
        let (initial_type, validated_url) = source
            .into_feed_url(feed_type)
            .map_err(|e| map_source_url_error(&e, "Invalid feed URL", "Invalid feed URL"))?;
        validate_public_url(&validated_url)
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid feed URL: {e}")))?;

        let target = self.discover_feed_url_if_needed(initial_type, validated_url).await?;

        let feed = self
            .service
            .db
            .feeds()
            .create_with_options(
                target.feed_type,
                &target.feed_url,
                title.map(str::trim).filter(|t| !t.is_empty()),
                description.map(str::trim).filter(|d| !d.is_empty()),
                self.service.config.feeds.default_poll_interval,
                include_shorts.unwrap_or(false),
                target.channel_avatar_url.as_deref(),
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
                    channel_avatar_url: None,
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
                        self.service.fetcher.fetch_feed(&candidate_url),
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
        let discovered = tokio::task::spawn_blocking(move || {
            HtmlSanitizer::discover_feed_metadata(&raw_html, &fetched_url)
        })
        .await
        .unwrap_or_default();

        if let Some(yt_feed_url) = discovered.candidates.into_iter().find(is_youtube_feed_url) {
            return Ok(DiscoveredFeedTarget {
                feed_type: FeedType::Youtube,
                feed_url: yt_feed_url,
                channel_avatar_url: discovered.youtube_channel_avatar_url,
            });
        }

        Err(AppError::bad_request(format!(
            "Could not resolve a YouTube channel feed from {validated_url}. Try pasting the channel's UC... channel ID or https://www.youtube.com/channel/UC... URL instead."
        )))
    }

    async fn probe_discovered_feed_candidates(
        &self,
        initial_type: FeedType,
        candidates: Vec<Url>,
        channel_avatar_url: Option<String>,
    ) -> Option<DiscoveredFeedTarget> {
        for cand in candidates {
            if is_youtube_feed_url(&cand) {
                return Some(DiscoveredFeedTarget {
                    feed_type: FeedType::Youtube,
                    feed_url: cand,
                    channel_avatar_url,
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
                let ok = tokio::task::spawn_blocking(move || {
                    FeedIngester::parse_feed_content(cand_parse_type, &cand_body).is_ok()
                })
                .await
                .unwrap_or(false);
                if ok {
                    return Some(DiscoveredFeedTarget {
                        feed_type: cand_parse_type,
                        feed_url: cand,
                        channel_avatar_url: None,
                    });
                }
            }
        }
        None
    }

    async fn discover_feed_url_inner(
        &self,
        initial_type: FeedType,
        validated_url: Url,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        if is_youtube_feed_url(&validated_url) || is_arxiv_host(validated_url.host_str()) {
            return Ok(DiscoveredFeedTarget {
                feed_type: initial_type,
                feed_url: validated_url,
                channel_avatar_url: None,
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
            let body_clone = raw_body.clone();
            let parsed_ok = tokio::task::spawn_blocking(move || {
                FeedIngester::parse_feed_content(probe_type, &body_clone).is_ok()
            })
            .await
            .unwrap_or(false);
            if parsed_ok {
                return Ok(DiscoveredFeedTarget {
                    feed_type: initial_type,
                    feed_url: validated_url,
                    channel_avatar_url: None,
                });
            }
            Some(raw_body)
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
                channel_avatar_url: None,
            });
        };

        let base_clone = validated_url.clone();
        let html_for_disc = raw_html.clone();
        let discovered = tokio::task::spawn_blocking(move || {
            HtmlSanitizer::discover_feed_metadata(&html_for_disc, &base_clone)
        })
        .await
        .unwrap_or_default();

        if let Some(target) = self
            .probe_discovered_feed_candidates(
                initial_type,
                discovered.candidates,
                discovered.youtube_channel_avatar_url,
            )
            .await
        {
            return Ok(target);
        }

        let lower_prefix =
            raw_html.trim_start().get(..256).unwrap_or(&raw_html).to_ascii_lowercase();
        if lower_prefix.contains("<!doctype html") || lower_prefix.contains("<html") {
            return Err(AppError::bad_request(format!(
                "No RSS or Atom feed found at {validated_url}"
            )));
        }

        Ok(DiscoveredFeedTarget {
            feed_type: initial_type,
            feed_url: validated_url,
            channel_avatar_url: None,
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn update(
        &self,
        id: &str,
        title: Option<&str>,
        poll_interval: Option<i64>,
        is_active: Option<bool>,
        feed_type: Option<FeedType>,
        url: Option<&str>,
        include_shorts: Option<bool>,
    ) -> Result<Feed, AppError> {
        let clean_title = match title {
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
        let existing =
            if feed_type.is_some() || url.is_some() { Some(self.get(id).await?) } else { None };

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

        let (validated_url, discovered_avatar) = if let Some(raw_url) = url {
            let trimmed_url = raw_url.trim();
            if trimmed_url.is_empty() {
                return Err(AppError::bad_request("Feed URL cannot be empty"));
            }
            let existing =
                existing.as_ref().ok_or_else(|| AppError::not_found("Feed not found"))?;
            if trimmed_url == existing.url.as_str() {
                (None, None)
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
                let (final_url, avatar) =
                    if effective_type == FeedType::Youtube && !is_youtube_feed_url(&parsed_url) {
                        let target =
                            self.discover_feed_url_if_needed(FeedType::Youtube, parsed_url).await?;
                        (target.feed_url, target.channel_avatar_url)
                    } else {
                        (parsed_url, None)
                    };
                let url_patch = if final_url.as_str() == existing.url.as_str() {
                    None
                } else {
                    Some(final_url)
                };
                (url_patch, avatar)
            }
        } else {
            (None, None)
        };

        if !repo
            .update_with_options(
                id,
                clean_title,
                poll_interval,
                is_active,
                feed_type,
                validated_url.as_ref(),
                include_shorts,
                discovered_avatar.as_deref(),
            )
            .await?
        {
            return Err(AppError::not_found("Feed not found"));
        }

        self.get(id).await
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
                    FeedIngester::ingest_items_concurrently(&ctx, &outcome.inserted).await;
                },
            )
            .await?;

        self.get(id).await
    }

    async fn poll_feed_background(svc: RocheService, feed: Feed) -> Option<PollOutcome> {
        let ctx = svc.media_ingest_context();
        FeedIngester::poll_xml_and_record_outcome(
            ctx.db,
            ctx.fetcher,
            &feed,
            "background_refresh",
            true,
        )
        .await
        .ok()
    }

    async fn ingest_feed_outcome(svc: RocheService, outcome: PollOutcome) {
        let ctx = svc.media_ingest_context();
        FeedIngester::ingest_items_concurrently(&ctx, &outcome.inserted).await;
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
            .map(|f| OpmlOutline { feed_type: f.feed_type, xml_url: f.url, title: f.title })
            .collect();
        Ok(OpmlDocument::to_xml(&outlines))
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
            .create(FeedType::Rss, source, Some("3Blue1Brown"), None, Some(true))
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
                None,
                None,
                None,
                None,
                Some("https://youtu.be/dQw4w9WgXcQ"),
                Some(false),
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
            .create(FeedType::Youtube, broken_source, None, None, None)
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
}
