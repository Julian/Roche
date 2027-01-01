use std::{
    collections::HashSet,
    time::{Duration, Instant},
};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use url::Url;

use super::{FeedBackfillOptions, FeedBackfillResult, FeedService, MAX_BACKFILL_PAGES_PER_CALL};
use crate::{
    content::retry_with_delays,
    db::{BackfillVideoCandidate, Feed},
    domain::FeedType,
    feeds::{
        DEFAULT_YOUTUBE_CLIENT_VERSION, build_youtube_browse_continuation_url,
        build_youtube_browse_post_body, discover_feed_metadata, is_placeholder_feed_title,
        is_valid_youtube_api_key, is_valid_youtube_client_version,
        is_valid_youtube_continuation_token, parse_youtube_browse_continuation_with_options,
        parse_youtube_browse_html_with_options,
    },
    ingest::{FeedFetcher, YoutubeHtmlFetchError, fetch_youtube_html},
    service::AppError,
    util::{
        clock::now_utc,
        media_urls::{extract_youtube_channel_id, extract_youtube_playlist_id},
        url_guard::sanitize_upstream_error,
    },
};

#[cfg(test)]
pub(super) const MAX_YOUTUBE_CONTINUATION_BYTES: usize = crate::feeds::MAX_YOUTUBE_CONTINUATION_LEN;
const YOUTUBE_BACKFILL_REQUEST_TIMEOUT: Duration = Duration::from_secs(20);
const YOUTUBE_BACKFILL_CALL_DEADLINE: Duration = Duration::from_secs(120);
const YOUTUBE_FUTURE_CLOCK_SKEW: SignedDuration = SignedDuration::from_mins(5);
#[cfg(not(test))]
const YOUTUBE_BACKFILL_PAGE_DELAY: Duration = Duration::from_millis(200);
#[cfg(test)]
const YOUTUBE_BACKFILL_PAGE_DELAY: Duration = Duration::ZERO;
#[cfg(not(test))]
const YOUTUBE_HTML_RETRY_DELAYS: [Duration; 2] =
    [Duration::from_millis(250), Duration::from_millis(750)];
#[cfg(test)]
const YOUTUBE_HTML_RETRY_DELAYS: [Duration; 2] = [Duration::ZERO, Duration::ZERO];

fn min_valid_youtube_timestamp() -> Option<UtcDateTime> {
    UtcDateTime::from_ymd_hms(2005, 1, 1, 0, 0, 0)
}

fn sanitize_emitted_oldest_published_at(
    raw: Option<UtcDateTime>,
    batch_now: UtcDateTime,
) -> Option<UtcDateTime> {
    let truncated = raw?.trunc_secs();
    if let Some(min_ts) = min_valid_youtube_timestamp()
        && truncated < min_ts
    {
        return None;
    }
    if truncated > batch_now {
        return None;
    }
    Some(truncated)
}

fn clean_optional_client_version(raw: Option<String>) -> Option<String> {
    raw.map(|s| s.trim().to_owned()).filter(|s| is_valid_youtube_client_version(s))
}

fn validate_oldest_published_at(
    raw: Option<UtcDateTime>,
    has_continuation: bool,
    is_channel: bool,
    batch_now: UtcDateTime,
) -> Result<Option<UtcDateTime>, AppError> {
    let Some(ts) = raw else {
        return Ok(None);
    };
    if !has_continuation {
        return Err(AppError::bad_request(
            "oldest_published_at is only valid when providing a continuation token",
        ));
    }
    let truncated = ts.trunc_secs();
    if let Some(min_ts) = min_valid_youtube_timestamp()
        && truncated < min_ts
    {
        return Err(AppError::bad_request("oldest_published_at precedes YouTube launch (2005)"));
    }
    if let Some(max_ts) = batch_now.checked_add(YOUTUBE_FUTURE_CLOCK_SKEW)
        && truncated > max_ts
    {
        return Err(AppError::bad_request("oldest_published_at cannot be in the future"));
    }
    Ok(is_channel.then_some(truncated))
}

impl FeedService<'_> {
    /// Lazily backfills older videos for a `YouTube` channel or playlist feed by browsing its
    /// `/channel/{id}/videos` or `/playlist?list={id}` page and `InnerTube` continuation API.
    #[expect(clippy::too_many_lines)]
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
            && !is_valid_youtube_continuation_token(token)
        {
            return Err(AppError::bad_request(
                "YouTube continuation token is invalid or exceeds maximum allowed length",
            ));
        }
        let mut api_key = opts.api_key.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
        if let Some(ref key) = api_key
            && !is_valid_youtube_api_key(key)
        {
            return Err(AppError::bad_request("Invalid YouTube InnerTube api_key"));
        }
        if current_continuation.is_some() && api_key.is_none() {
            return Err(AppError::bad_request(
                "A valid YouTube InnerTube api_key is required when providing a continuation token",
            ));
        }
        let batch_now = now_utc();
        let mut client_version = clean_optional_client_version(opts.client_version);
        let mut oldest_published_at = validate_oldest_published_at(
            opts.oldest_published_at,
            current_continuation.is_some(),
            is_channel,
            batch_now,
        )?;
        let max_pages = opts.max_pages.clamp(1, MAX_BACKFILL_PAGES_PER_CALL);

        let _poll_guard = self.service.feed_poll_locks.acquire(&feed.id).await;

        let call_started = Instant::now();
        let is_playlist = !is_channel;
        let mut seen_tokens: HashSet<String> = HashSet::new();
        let mut pages_fetched = 0usize;
        let mut videos_seen = 0usize;
        let mut inserted = 0usize;
        let mut linked = 0usize;
        let mut existing = 0usize;
        let mut skipped_shorts = 0usize;
        let mut resolved_channel_title: Option<String> = None;

        while pages_fetched < max_pages {
            if pages_fetched > 0 && call_started.elapsed() >= YOUTUBE_BACKFILL_CALL_DEADLINE {
                break;
            }
            if pages_fetched > 0 && !YOUTUBE_BACKFILL_PAGE_DELAY.is_zero() {
                tokio::time::sleep(YOUTUBE_BACKFILL_PAGE_DELAY).await;
            }

            let page = if let Some(ref token) = current_continuation {
                if !seen_tokens.insert(token.clone()) {
                    current_continuation = None;
                    break;
                }
                let key = api_key.as_deref().ok_or_else(|| {
                    AppError::bad_request(
                        "A valid YouTube InnerTube api_key is required for continuation requests",
                    )
                })?;
                let effective_ver =
                    client_version.as_deref().unwrap_or(DEFAULT_YOUTUBE_CLIENT_VERSION);
                let json_body =
                    self.post_youtube_browse_continuation(key, effective_ver, token).await?;
                tokio::task::spawn_blocking(move || {
                    parse_youtube_browse_continuation_with_options(
                        &json_body,
                        batch_now,
                        is_playlist,
                        None,
                    )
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
                    (
                        parse_youtube_browse_html_with_options(&html, batch_now, is_playlist, None),
                        avatar,
                    )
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

            if let Some(parsed_key) = page.api_key.filter(|k| is_valid_youtube_api_key(k)) {
                api_key = Some(parsed_key);
            }
            if let Some(parsed_ver) = clean_optional_client_version(page.client_version) {
                client_version = Some(parsed_ver);
            }

            let next_continuation = page.continuation.filter(|next| {
                Some(next.as_str()) != current_continuation.as_deref()
                    && !seen_tokens.contains(next)
            });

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
                .record_youtube_backfill_batch(
                    &feed.id,
                    &candidates,
                    opts.archive_only,
                    is_channel,
                    oldest_published_at,
                )
                .await?;
            oldest_published_at = if is_channel {
                sanitize_emitted_oldest_published_at(counts.oldest_published_at, batch_now)
            } else {
                None
            };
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
            continuation: if has_more { current_continuation } else { None },
            api_key,
            client_version,
            oldest_published_at: if has_more && is_channel {
                sanitize_emitted_oldest_published_at(oldest_published_at, batch_now)
            } else {
                None
            },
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

    pub(super) async fn fetch_youtube_html_with_retry(
        &self,
        url: &Url,
        request_timeout: Duration,
    ) -> Result<String, YoutubeHtmlFetchError> {
        retry_with_delays(
            &YOUTUBE_HTML_RETRY_DELAYS,
            || async {
                fetch_youtube_html(&self.service.fetcher, url, Some(request_timeout), true)
                    .await
                    .map(Option::unwrap_or_default)
            },
            |(_, retryable)| *retryable,
        )
        .await
        .map_err(|(err, _)| err)
    }

    pub(super) async fn fetch_youtube_browse_html(&self, url: &Url) -> Result<String, AppError> {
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
        let browse_url_str = build_youtube_browse_continuation_url(api_key)
            .ok_or_else(|| AppError::bad_request("Invalid YouTube InnerTube api_key"))?;
        let browse_url = Url::parse(&browse_url_str)
            .map_err(|e| AppError::bad_request(format!("Invalid YouTube browse URL: {e}")))?;
        let body_str = build_youtube_browse_post_body(token, Some(client_version))
            .ok_or_else(|| AppError::bad_request("Invalid YouTube continuation token"))?;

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
}
