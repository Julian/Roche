mod avatars;
mod backfill;
mod discover;
mod import_export;
#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests;

use std::{collections::HashSet, sync::Arc};

use roche_core::UtcDateTime;
use serde::{Deserialize, Serialize};

use super::{
    AppError, RocheService,
    refresh::{SourceRefreshRunner, map_poll_error, map_source_url_error, validate_poll_interval},
};
use crate::{
    db::{CreateFeedParams, Feed, UpdateFeedParams},
    domain::{FeedType, PodcastFeedSettingsPatch},
    feeds::{
        FeedSource, clean_non_placeholder_title, is_placeholder_feed_title,
        is_url_placeholder_feed_title,
    },
    ingest::{FeedIngester, PollOutcome, PollXmlCacheOptions},
    util::{media_urls::is_youtube_feed_url, url_guard::validate_public_url},
};

pub const MAX_BACKFILL_PAGES_PER_CALL: usize = 50;

#[derive(Debug, Default, Clone)]
pub struct CreateFeedInput<'a> {
    pub feed_type: Option<FeedType>,
    pub title: Option<&'a str>,
    pub description: Option<&'a str>,
    pub include_shorts: Option<bool>,
    pub fetch_full_content: Option<bool>,
    pub show_in_inbox: Option<bool>,
    pub podcast_settings: Option<PodcastFeedSettingsPatch>,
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
    pub oldest_published_at: Option<UtcDateTime>,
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
            oldest_published_at: None,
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub oldest_published_at: Option<UtcDateTime>,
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
    pub(super) const fn not_found(feed_id: String, title: String) -> Self {
        Self { feed_id, title, status: "not_found", thumbnail_url: None, error: None }
    }

    pub(super) const fn failed(feed_id: String, title: String, error: String) -> Self {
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

pub struct FeedService<'a> {
    pub(super) service: &'a RocheService,
}

impl FeedService<'_> {
    pub async fn list(&self) -> Result<Vec<Feed>, AppError> {
        Ok(self.service.db.feeds().list().await?)
    }

    pub async fn list_shared(&self) -> Result<Arc<Vec<Feed>>, AppError> {
        Ok(self.service.db.feeds().list_shared().await?)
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
        source: FeedSource,
        input: CreateFeedInput<'_>,
    ) -> Result<Feed, AppError> {
        let CreateFeedInput {
            feed_type,
            title,
            description,
            include_shorts,
            fetch_full_content,
            show_in_inbox,
            podcast_settings,
        } = input;
        let validated_podcast_settings = podcast_settings
            .map(PodcastFeedSettingsPatch::validate_and_normalize)
            .transpose()
            .map_err(|e| AppError::bad_request(e.to_string()))?;

        let allow_podcast_auto_detect = feed_type.is_none();
        let (initial_type, validated_url) = source
            .resolve_feed_url(feed_type)
            .map_err(|e| map_source_url_error(&e, "Invalid feed URL", "Invalid feed URL"))?;
        validate_public_url(&validated_url)
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid feed URL: {e}")))?;

        let submitted_url = validated_url.clone();
        let target = self
            .discover_feed_url_if_needed(initial_type, validated_url, allow_podcast_auto_detect)
            .await?;

        let clean_override =
            clean_non_placeholder_title(title, target.feed_url.as_str(), submitted_url.as_str());
        let override_is_placeholder = clean_override.as_deref().is_some_and(|ov| {
            is_placeholder_feed_title(Some(ov), target.feed_url.as_str())
                || is_placeholder_feed_title(Some(ov), submitted_url.as_str())
        });
        let (effective_title, has_explicit_title_override) =
            match (clean_override.as_deref(), target.discovered_title.as_deref()) {
                (Some(_), Some(disc)) if override_is_placeholder => (Some(disc), false),
                (Some(ov), _) => (Some(ov), !override_is_placeholder),
                (None, disc) => (disc, false),
            };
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
                    include_shorts,
                    fetch_full_content,
                    show_in_inbox,
                    thumbnail_url: target.icon_url.as_deref(),
                    podcast_settings: validated_podcast_settings.as_ref(),
                    explicit_feed_type: feed_type,
                    prefer_existing_title_on_reactivate: !has_explicit_title_override,
                },
            )
            .await?;

        Ok(feed)
    }

    #[expect(clippy::too_many_lines)]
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
                        let target = self
                            .discover_feed_url_if_needed(FeedType::Youtube, parsed_url, false)
                            .await?;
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
                UpdateFeedParams {
                    title: effective_title,
                    poll_interval,
                    is_active,
                    feed_type,
                    url: validated_url.as_ref(),
                    include_shorts,
                    fetch_full_content,
                    show_in_inbox,
                    thumbnail_url: discovered_avatar.as_deref(),
                    podcast_settings: validated_podcast_settings.as_ref(),
                    skip_user_title_edit_tracking: discovered_title.is_some(),
                },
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
                self.refresh_after_update_in_background(&updated.id);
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
                        PollXmlCacheOptions::None,
                    )
                    .await
                    .map_err(|err| map_poll_error(err, "feed"))
                },
                |outcome| Self::ingest_feed_outcome(self.service.clone(), outcome),
            )
            .await?;

        self.get(id).await
    }

    async fn poll_feed_background(svc: RocheService, feed: Feed) -> Option<PollOutcome> {
        Self::poll_feed_background_with_auto_detect(svc, feed, false).await
    }

    async fn poll_feed_background_with_auto_detect(
        svc: RocheService,
        feed: Feed,
        allow_podcast_auto_detect: bool,
    ) -> Option<PollOutcome> {
        let ctx = svc.media_ingest_context();
        FeedIngester::poll_xml_and_record_outcome_with_podcast_auto_detect(
            ctx.db,
            ctx.fetcher,
            &feed,
            "background_refresh",
            true,
            PollXmlCacheOptions::FaviconCooldown(&svc.favicon_cooldown),
            allow_podcast_auto_detect,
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
        if !outcome.inserted.is_empty() {
            let inserted_ids: Vec<String> =
                outcome.inserted.iter().map(|(eid, _)| eid.clone()).collect();
            crate::service::auto_link_after_feed_poll(ctx.db, &outcome.feed_id, &inserted_ids)
                .await;
            crate::service::auto_detect_rebroadcasts_after_feed_poll(
                ctx.db,
                &outcome.feed_id,
                &inserted_ids,
            )
            .await;
        }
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

    /// Spawns a tracked background refresh after a URL or polling-affecting setting change,
    /// coalescing a follow-up refresh if an older poll for this feed is currently in flight.
    pub fn refresh_after_update_in_background(&self, id: &str) {
        let feed_id = id.to_owned();
        SourceRefreshRunner::new(self.service).spawn_background_single_or_queue_followup(
            id,
            move |svc| async move { svc.feeds().get(&feed_id).await.ok().filter(|f| f.is_active) },
            Self::poll_feed_background,
            Self::ingest_feed_outcome,
        );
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

    pub fn refresh_feeds_in_background_with_auto_detect(
        &self,
        feeds: Vec<Feed>,
        auto_detect_podcast_feed_ids: HashSet<String>,
    ) -> usize {
        let active_feeds: Vec<Feed> = feeds.into_iter().filter(|f| f.is_active).collect();
        let auto_detect = Arc::new(auto_detect_podcast_feed_ids);
        SourceRefreshRunner::new(self.service).spawn_background_batch(
            active_feeds,
            |f| f.id.clone(),
            move |svc, feed| {
                let allow = auto_detect.contains(&feed.id);
                Self::poll_feed_background_with_auto_detect(svc, feed, allow)
            },
            Self::ingest_feed_outcome,
        )
    }

    pub async fn poll_feeds_concurrently(&self, feeds: Vec<Feed>) {
        self.poll_feeds_concurrently_with_auto_detect(feeds, HashSet::new()).await;
    }

    pub async fn poll_feeds_concurrently_with_auto_detect(
        &self,
        feeds: Vec<Feed>,
        auto_detect_podcast_feed_ids: HashSet<String>,
    ) {
        let auto_detect = Arc::new(auto_detect_podcast_feed_ids);
        SourceRefreshRunner::new(self.service)
            .run_concurrent_batch(
                feeds,
                None,
                |f| f.id.clone(),
                move |svc, feed| {
                    let allow = auto_detect.contains(&feed.id);
                    Self::poll_feed_background_with_auto_detect(svc, feed, allow)
                },
                Self::ingest_feed_outcome,
            )
            .await;
    }
}
