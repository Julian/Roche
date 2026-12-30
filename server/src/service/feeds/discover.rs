use std::time::Duration;

use url::Url;

use super::FeedService;
use crate::{
    domain::FeedType,
    feeds::{discover_feed_metadata, is_url_placeholder_feed_title, parse_feed_xml},
    ingest::{
        FeedFetcher, MAX_YOUTUBE_DISCOVERY_HTML_BYTES, discover_feed_icon_with_timeout,
        fetch_youtube_html, probe_favicon_candidates_with_timeout,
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

const ITUNES_LOOKUP_BASE_URL: &str = "https://itunes.apple.com/lookup";
const MAX_ITUNES_LOOKUP_BYTES: usize = 1024 * 1024;
const ITUNES_LOOKUP_TIMEOUT: Duration = Duration::from_secs(6);
const MAX_APPLE_PODCAST_ID_DIGITS: usize = 20;

#[derive(Debug, Clone, PartialEq, Eq)]
enum PodcastDirectoryUrl {
    Spotify,
    ApplePodcasts(String),
    OvercastItunes(String),
    OvercastShare,
    PocketCasts,
}

struct ItunesPodcastLookup {
    feed_url: Url,
    collection_name: Option<String>,
    artwork_url: Option<String>,
}

enum ItunesLookupOutcome {
    Found(ItunesPodcastLookup),
    SsrfBlocked(AppError),
    NotFound,
}

fn normalized_url_host(url: &Url) -> Option<String> {
    url.host_str().map(|h| h.trim().trim_end_matches('.').to_ascii_lowercase())
}

fn strip_prefix_ignore_ascii_case<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    s.get(..prefix.len())
        .filter(|head| head.eq_ignore_ascii_case(prefix))
        .map(|_| &s[prefix.len()..])
}

fn is_podcast_directory_host(host: &str) -> bool {
    matches!(
        host,
        "podcasts.apple.com"
            | "itunes.apple.com"
            | "overcast.fm"
            | "www.overcast.fm"
            | "pca.st"
            | "www.pca.st"
            | "pocketcasts.com"
            | "www.pocketcasts.com"
            | "play.pocketcasts.com"
            | "open.spotify.com"
            | "play.spotify.com"
            | "spotify.com"
            | "www.spotify.com"
    )
}

fn parse_valid_numeric_podcast_id(raw_digits: &str) -> Option<String> {
    if raw_digits.is_empty()
        || raw_digits.len() > MAX_APPLE_PODCAST_ID_DIGITS
        || !raw_digits.bytes().all(|b| b.is_ascii_digit())
        || raw_digits.bytes().all(|b| b == b'0')
    {
        return None;
    }
    Some(raw_digits.to_owned())
}

fn is_spotify_podcast_url(url: &Url, host: &str) -> bool {
    if !matches!(host, "open.spotify.com" | "play.spotify.com" | "spotify.com" | "www.spotify.com")
    {
        return false;
    }
    let segments: Vec<&str> = url.path().split('/').filter(|s| !s.is_empty()).collect();
    let mut idx = 0usize;
    while let Some(&seg) = segments.get(idx) {
        if seg.eq_ignore_ascii_case("embed")
            || strip_prefix_ignore_ascii_case(seg, "intl-").is_some()
        {
            idx += 1;
        } else {
            break;
        }
    }
    segments
        .get(idx)
        .is_some_and(|seg| seg.eq_ignore_ascii_case("show") || seg.eq_ignore_ascii_case("episode"))
        && segments.get(idx + 1).is_some_and(|id| !id.trim().is_empty())
}

fn extract_apple_podcasts_id(url: &Url, host: &str) -> Option<String> {
    if !matches!(host, "podcasts.apple.com" | "itunes.apple.com") {
        return None;
    }
    let segments: Vec<&str> = url.path().split('/').filter(|s| !s.is_empty()).collect();
    let has_podcast_segment = segments
        .iter()
        .any(|seg| seg.eq_ignore_ascii_case("podcast") || seg.eq_ignore_ascii_case("podcasts"));
    let has_mt2_query = url.query_pairs().any(|(k, v)| k == "mt" && v == "2");
    if !has_podcast_segment && !has_mt2_query {
        return None;
    }
    segments.into_iter().rev().find_map(|seg| {
        strip_prefix_ignore_ascii_case(seg, "id").and_then(parse_valid_numeric_podcast_id)
    })
}

fn extract_overcast_itunes_id(url: &Url, host: &str) -> Option<String> {
    if !matches!(host, "overcast.fm" | "www.overcast.fm") {
        return None;
    }
    let first_seg = url.path().split('/').find(|s| !s.is_empty())?;
    strip_prefix_ignore_ascii_case(first_seg, "itunes").and_then(parse_valid_numeric_podcast_id)
}

fn is_overcast_share_url(url: &Url, host: &str) -> bool {
    if !matches!(host, "overcast.fm" | "www.overcast.fm") {
        return false;
    }
    url.path()
        .split('/')
        .find(|s| !s.is_empty())
        .is_some_and(|seg| seg.starts_with('+') && seg.len() > 1)
}

fn is_pocket_casts_podcast_url(url: &Url, host: &str) -> bool {
    let mut segments = url.path().split('/').filter(|s| !s.is_empty());
    if matches!(host, "pca.st" | "www.pca.st") {
        return segments.next().is_some();
    }
    if matches!(host, "pocketcasts.com" | "www.pocketcasts.com" | "play.pocketcasts.com") {
        return segments.any(|seg| {
            seg.eq_ignore_ascii_case("podcast") || seg.eq_ignore_ascii_case("podcasts")
        });
    }
    false
}

fn classify_podcast_directory_url(url: &Url) -> Option<PodcastDirectoryUrl> {
    let host = normalized_url_host(url)?;
    if is_spotify_podcast_url(url, &host) {
        return Some(PodcastDirectoryUrl::Spotify);
    }
    if let Some(apple_id) = extract_apple_podcasts_id(url, &host) {
        return Some(PodcastDirectoryUrl::ApplePodcasts(apple_id));
    }
    if let Some(apple_id) = extract_overcast_itunes_id(url, &host) {
        return Some(PodcastDirectoryUrl::OvercastItunes(apple_id));
    }
    if is_overcast_share_url(url, &host) {
        return Some(PodcastDirectoryUrl::OvercastShare);
    }
    if is_pocket_casts_podcast_url(url, &host) {
        return Some(PodcastDirectoryUrl::PocketCasts);
    }
    None
}

fn extract_overcast_itunes_id_from_html(raw_html: &str, base_url: &Url) -> Option<String> {
    let doc = roche_core::html::dom::parse_html_document(raw_html);
    let mut found = None;
    roche_core::html::dom::walk_elements(&doc.nodes, &["script", "style", "template"], &mut |el| {
        if !matches!(el.tag.as_str(), "a" | "link") {
            return true;
        }
        let Some(raw_href) = el.attr("href").map(str::trim).filter(|s| !s.is_empty()) else {
            return true;
        };
        if let Ok(resolved) = base_url.join(raw_href)
            && let Some(host) = normalized_url_host(&resolved)
            && let Some(apple_id) = extract_overcast_itunes_id(&resolved, &host)
        {
            found = Some(apple_id);
            return false;
        }
        true
    });
    found
}

fn matches_expected_collection_id(val: &serde_json::Value, expected_apple_id: &str) -> bool {
    match val {
        serde_json::Value::Null => true,
        serde_json::Value::Number(n) => {
            n.as_u64().is_some_and(|id| id.to_string() == expected_apple_id)
        }
        serde_json::Value::String(s) => s.trim() == expected_apple_id,
        _ => false,
    }
}

fn parse_itunes_lookup_response(raw_json: &str, expected_apple_id: &str) -> ItunesLookupOutcome {
    let Ok(root) = serde_json::from_str::<serde_json::Value>(raw_json) else {
        return ItunesLookupOutcome::NotFound;
    };
    let Some(results) = root.get("results").and_then(serde_json::Value::as_array) else {
        return ItunesLookupOutcome::NotFound;
    };
    for item in results {
        if let Some(kind_val) = item.get("kind").filter(|v| !v.is_null())
            && !kind_val.as_str().is_some_and(|k| k.trim().eq_ignore_ascii_case("podcast"))
        {
            continue;
        }
        if let Some(wrapper_val) = item.get("wrapperType").filter(|v| !v.is_null())
            && !wrapper_val.as_str().is_some_and(|w| {
                let t = w.trim();
                t.eq_ignore_ascii_case("track") || t.eq_ignore_ascii_case("collection")
            })
        {
            continue;
        }
        if let Some(col_id) = item.get("collectionId")
            && !matches_expected_collection_id(col_id, expected_apple_id)
        {
            continue;
        }
        let Some(raw_feed_url) = item
            .get("feedUrl")
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        if raw_feed_url.len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
            return ItunesLookupOutcome::NotFound;
        }
        let parsed_url = match roche_core::url_guard::parse_public_url(raw_feed_url) {
            Ok(url) => url,
            Err(err) => {
                return ItunesLookupOutcome::SsrfBlocked(AppError::ssrf_blocked(format!(
                    "Apple Podcasts directory returned a disallowed feed URL: {err}"
                )));
            }
        };
        if parsed_url.as_str().len() > roche_core::url_guard::MAX_SYNC_URL_LEN
            || roche_core::feeds::is_subscribe_on_android_host(parsed_url.host_str())
        {
            return ItunesLookupOutcome::NotFound;
        }
        let collection_name = item
            .get("collectionName")
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, parsed_url.as_str()))
            .map(str::to_owned);
        let artwork_url = item
            .get("artworkUrl600")
            .or_else(|| item.get("artworkUrl100"))
            .and_then(serde_json::Value::as_str)
            .and_then(|u| roche_core::feeds::resolve_and_validate_favicon_url(u, None));
        return ItunesLookupOutcome::Found(ItunesPodcastLookup {
            feed_url: parsed_url,
            collection_name,
            artwork_url,
        });
    }
    ItunesLookupOutcome::NotFound
}

#[derive(Debug, Clone)]
pub(super) struct DiscoveredFeedTarget {
    pub(super) feed_type: FeedType,
    pub(super) feed_url: Url,
    pub(super) site_url: Option<String>,
    pub(super) discovered_title: Option<String>,
    pub(super) icon_url: Option<String>,
}

const fn resolve_discovered_batch_type(
    base_type: FeedType,
    batch_resolved_type: FeedType,
    allow_podcast_auto_detect: bool,
) -> FeedType {
    if matches!(batch_resolved_type, FeedType::Arxiv | FeedType::Youtube) {
        batch_resolved_type
    } else if matches!(base_type, FeedType::Podcast)
        || (allow_podcast_auto_detect && matches!(batch_resolved_type, FeedType::Podcast))
    {
        FeedType::Podcast
    } else {
        base_type
    }
}

fn build_discovered_batch_meta(
    batch: roche_core::feeds::ParsedFeedBatch,
    feed_url: &Url,
    base_type: FeedType,
    allow_podcast_auto_detect: bool,
    fallback_site_url: Option<String>,
) -> (FeedType, Option<String>, Option<String>, Option<String>) {
    let resolved_type = resolve_discovered_batch_type(
        base_type,
        batch.resolved_feed_type,
        allow_podcast_auto_detect,
    );
    let site_url = batch
        .site_url
        .map(String::from)
        .or_else(|| (resolved_type == FeedType::Arxiv).then(|| "https://arxiv.org/".to_owned()))
        .or(fallback_site_url);
    let discovered_title = batch
        .title
        .map(|t| t.trim().to_owned())
        .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, feed_url.as_str()));
    (resolved_type, site_url, discovered_title, batch.feed_thumbnail_url)
}

impl FeedService<'_> {
    pub(super) async fn discover_feed_url_if_needed(
        &self,
        initial_type: FeedType,
        validated_url: Url,
        allow_podcast_auto_detect: bool,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        let needs_youtube_discovery = (initial_type == FeedType::Youtube
            || is_youtube_host(validated_url.host_str()))
            && !is_youtube_feed_url(&validated_url);
        let directory_kind = classify_podcast_directory_url(&validated_url);
        let fallback_url = validated_url.clone();
        tokio::time::timeout(
            Duration::from_secs(15),
            Box::pin(self.discover_feed_url_inner(
                initial_type,
                validated_url,
                allow_podcast_auto_detect,
            )),
        )
        .await
        .unwrap_or_else(|_| {
            if needs_youtube_discovery {
                Err(AppError::bad_request(format!(
                    "Timed out resolving YouTube channel from {fallback_url}. Try pasting the channel's UC... channel ID or https://www.youtube.com/channel/UC... URL instead."
                )))
            } else if directory_kind.is_some() {
                Err(AppError::bad_request(format!(
                    "Timed out resolving podcast RSS feed from {fallback_url}. Try pasting the podcast's RSS feed URL directly instead."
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

    #[allow(clippy::too_many_arguments)]
    async fn probe_discovered_feed_candidates(
        &self,
        initial_type: FeedType,
        allow_podcast_auto_detect: bool,
        page_url: &Url,
        allow_page_as_site_url: bool,
        candidates: Vec<Url>,
        discovered_title: Option<String>,
        channel_avatar_url: Option<String>,
        html_favicons: &[String],
    ) -> Option<DiscoveredFeedTarget> {
        let page_is_public_site = allow_page_as_site_url
            && page_url.host_str().is_some_and(|h| !roche_core::feeds::is_feed_proxy_host(h));
        let favicons_for_probe = if allow_page_as_site_url { html_favicons } else { &[] };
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
                let cand_inferred_podcast = allow_podcast_auto_detect
                    && roche_core::classify::infer_feed_type_str(cand.as_str())
                        == FeedType::Podcast;
                let cand_parse_type = if initial_type == FeedType::Podcast || cand_inferred_podcast
                {
                    FeedType::Podcast
                } else {
                    FeedType::Rss
                };
                let cand_clone = cand.clone();
                let parsed = tokio::task::spawn_blocking(move || {
                    parse_feed_xml(&cand_body, Some(&cand_clone), cand_parse_type)
                })
                .await
                .ok()
                .and_then(Result::ok);
                if let Some(batch) = parsed {
                    let (resolved_type, site_url, batch_title, feed_thumb) =
                        build_discovered_batch_meta(
                            batch,
                            &cand,
                            cand_parse_type,
                            allow_podcast_auto_detect,
                            page_is_public_site.then(|| page_url.as_str().to_owned()),
                        );
                    let icon_url = match feed_thumb {
                        Some(icon) => Some(icon),
                        None => {
                            probe_favicon_candidates_with_timeout(
                                &self.service.fetcher,
                                favicons_for_probe,
                                page_is_public_site.then_some(page_url),
                                CREATE_FAVICON_DISCOVERY_TIMEOUT,
                            )
                            .await
                            .icon_url
                        }
                    };
                    return Some(DiscoveredFeedTarget {
                        feed_type: resolved_type,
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

    async fn lookup_apple_podcast_by_id(&self, apple_id: &str) -> ItunesLookupOutcome {
        let Ok(mut lookup_url) = Url::parse(ITUNES_LOOKUP_BASE_URL) else {
            return ItunesLookupOutcome::NotFound;
        };
        lookup_url.query_pairs_mut().append_pair("id", apple_id).append_pair("entity", "podcast");
        let Ok(Ok(raw_json)) = tokio::time::timeout(
            ITUNES_LOOKUP_TIMEOUT,
            self.service.fetcher.fetch_json_no_retry(&lookup_url, MAX_ITUNES_LOOKUP_BYTES),
        )
        .await
        else {
            return ItunesLookupOutcome::NotFound;
        };
        parse_itunes_lookup_response(&raw_json, apple_id)
    }

    async fn resolve_discovered_itunes_lookup(
        &self,
        lookup: ItunesPodcastLookup,
        initial_type: FeedType,
        allow_podcast_auto_detect: bool,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        let effective_type =
            if allow_podcast_auto_detect { FeedType::Podcast } else { initial_type };
        let mut target = self
            .discover_direct_or_html_feed_url(
                effective_type,
                lookup.feed_url,
                allow_podcast_auto_detect,
                true,
            )
            .await?;
        if target.discovered_title.is_none() {
            target.discovered_title = lookup.collection_name;
        }
        if target.icon_url.is_none() {
            target.icon_url = lookup.artwork_url;
        }
        Ok(target)
    }

    async fn fetch_directory_html_page(&self, validated_url: &Url) -> Option<String> {
        match tokio::time::timeout(
            Duration::from_secs(8),
            self.service.fetcher.fetch_html(validated_url),
        )
        .await
        {
            Ok(Ok(Some(html))) => Some(html),
            Ok(Ok(None)) => {
                // Only fall back to bounded text fetch when `fetch_html` returns `Ok(None)`
                // (e.g., unit-test stubs that implement `fetch_feed`/`fetch_text_bounded` only),
                // NEVER on upstream HTTP errors, timeouts, SSRF blocks, or offline errors.
                tokio::time::timeout(
                    Duration::from_secs(8),
                    self.service
                        .fetcher
                        .fetch_text_bounded(validated_url, MAX_YOUTUBE_DISCOVERY_HTML_BYTES),
                )
                .await
                .ok()
                .and_then(Result::ok)
            }
            _ => None,
        }
    }

    async fn discover_directory_html_page(
        &self,
        initial_type: FeedType,
        validated_url: &Url,
        allow_podcast_auto_detect: bool,
        extract_overcast_itunes_fallback: bool,
    ) -> (Option<DiscoveredFeedTarget>, Option<String>) {
        let effective_type =
            if allow_podcast_auto_detect { FeedType::Podcast } else { initial_type };
        let Some(raw_html) = self.fetch_directory_html_page(validated_url).await else {
            return (None, None);
        };
        let base_clone = validated_url.clone();
        let page_host = normalized_url_host(validated_url);
        let (discovered, overcast_itunes_id) = tokio::task::spawn_blocking(move || {
            if raw_html.len() > MAX_YOUTUBE_DISCOVERY_HTML_BYTES {
                return (roche_core::feeds::DiscoveredFeedMetadata::default(), None);
            }
            let meta = discover_feed_metadata(&raw_html, &base_clone);
            let itunes_id = extract_overcast_itunes_fallback
                .then(|| extract_overcast_itunes_id_from_html(&raw_html, &base_clone))
                .flatten();
            (meta, itunes_id)
        })
        .await
        .unwrap_or_default();

        // Filter out candidates pointing back at the directory host (or any known podcast
        // directory host) so fallback probes like `/feed.xml` or `/rss` on `pca.st` /
        // `pocketcasts.com` / `overcast.fm` are never probed or hijacked by a directory blog.
        let filtered_candidates: Vec<Url> = discovered
            .candidates
            .into_iter()
            .filter(|cand| {
                normalized_url_host(cand).is_some_and(|h| {
                    !is_podcast_directory_host(&h) && page_host.as_deref() != Some(h.as_str())
                })
            })
            .collect();

        let target = self
            .probe_discovered_feed_candidates(
                effective_type,
                allow_podcast_auto_detect,
                validated_url,
                false,
                filtered_candidates,
                None,
                None,
                &discovered.site_favicon_urls,
            )
            .await;
        (target, overcast_itunes_id)
    }

    async fn discover_podcast_directory_url(
        &self,
        directory: PodcastDirectoryUrl,
        initial_type: FeedType,
        validated_url: &Url,
        allow_podcast_auto_detect: bool,
    ) -> Result<DiscoveredFeedTarget, AppError> {
        match directory {
            PodcastDirectoryUrl::Spotify => Err(AppError::bad_request(
                "Spotify does not expose public RSS feed URLs for podcasts. Please paste the podcast's RSS feed URL or an Apple Podcasts link instead.",
            )),
            PodcastDirectoryUrl::ApplePodcasts(apple_id) => {
                match self.lookup_apple_podcast_by_id(&apple_id).await {
                    ItunesLookupOutcome::Found(lookup) => {
                        self.resolve_discovered_itunes_lookup(
                            lookup,
                            initial_type,
                            allow_podcast_auto_detect,
                        )
                        .await
                    }
                    ItunesLookupOutcome::SsrfBlocked(err) => Err(err),
                    ItunesLookupOutcome::NotFound => Err(AppError::bad_request(format!(
                        "Could not resolve a public RSS feed URL for Apple Podcasts show id{apple_id}. The show may not publish a public RSS feed."
                    ))),
                }
            }
            PodcastDirectoryUrl::OvercastItunes(apple_id) => {
                match self.lookup_apple_podcast_by_id(&apple_id).await {
                    ItunesLookupOutcome::Found(lookup) => {
                        return self
                            .resolve_discovered_itunes_lookup(
                                lookup,
                                initial_type,
                                allow_podcast_auto_detect,
                            )
                            .await;
                    }
                    ItunesLookupOutcome::SsrfBlocked(err) => return Err(err),
                    ItunesLookupOutcome::NotFound => {}
                }
                let (target, _) = self
                    .discover_directory_html_page(
                        initial_type,
                        validated_url,
                        allow_podcast_auto_detect,
                        false,
                    )
                    .await;
                if let Some(target) = target {
                    return Ok(target);
                }
                Err(AppError::bad_request(format!(
                    "Could not resolve a public RSS feed URL from Overcast page {validated_url}. Try pasting the podcast's RSS feed URL directly instead."
                )))
            }
            PodcastDirectoryUrl::OvercastShare => {
                let (target, linked_apple_id) = self
                    .discover_directory_html_page(
                        initial_type,
                        validated_url,
                        allow_podcast_auto_detect,
                        true,
                    )
                    .await;
                if let Some(target) = target {
                    return Ok(target);
                }
                if let Some(apple_id) = linked_apple_id {
                    match self.lookup_apple_podcast_by_id(&apple_id).await {
                        ItunesLookupOutcome::Found(lookup) => {
                            return self
                                .resolve_discovered_itunes_lookup(
                                    lookup,
                                    initial_type,
                                    allow_podcast_auto_detect,
                                )
                                .await;
                        }
                        ItunesLookupOutcome::SsrfBlocked(err) => return Err(err),
                        ItunesLookupOutcome::NotFound => {}
                    }
                }
                Err(AppError::bad_request(format!(
                    "Could not resolve a public RSS feed URL from Overcast page {validated_url}. Try pasting the podcast's RSS feed URL directly instead."
                )))
            }
            PodcastDirectoryUrl::PocketCasts => {
                let (target, _) = self
                    .discover_directory_html_page(
                        initial_type,
                        validated_url,
                        allow_podcast_auto_detect,
                        false,
                    )
                    .await;
                if let Some(target) = target {
                    return Ok(target);
                }
                Err(AppError::bad_request(format!(
                    "Could not find a public RSS feed URL on Pocket Casts page {validated_url}. Try pasting the podcast's RSS feed URL or an Apple Podcasts link instead."
                )))
            }
        }
    }

    #[allow(clippy::too_many_lines)]
    async fn discover_feed_url_inner(
        &self,
        initial_type: FeedType,
        validated_url: Url,
        allow_podcast_auto_detect: bool,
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

        if let Some(directory) = classify_podcast_directory_url(&validated_url) {
            return self
                .discover_podcast_directory_url(
                    directory,
                    initial_type,
                    &validated_url,
                    allow_podcast_auto_detect,
                )
                .await;
        }

        self.discover_direct_or_html_feed_url(
            initial_type,
            validated_url,
            allow_podcast_auto_detect,
            true,
        )
        .await
    }

    #[allow(clippy::too_many_lines)]
    async fn discover_direct_or_html_feed_url(
        &self,
        initial_type: FeedType,
        validated_url: Url,
        allow_podcast_auto_detect: bool,
        allow_page_as_site_url: bool,
    ) -> Result<DiscoveredFeedTarget, AppError> {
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
                let parsed = parse_feed_xml(&raw_body, Some(&url_clone), probe_type).ok();
                (parsed, raw_body)
            })
            .await
            .map_or((None, None), |(parsed, body)| (parsed, Some(body)));
            if let Some(batch) = parsed_batch {
                let (resolved_type, site_url, discovered_title, feed_thumb) =
                    build_discovered_batch_meta(
                        batch,
                        &validated_url,
                        initial_type,
                        allow_podcast_auto_detect,
                        None,
                    );
                let icon_url = match feed_thumb {
                    Some(icon) => Some(icon),
                    None => {
                        discover_feed_icon_with_timeout(
                            &self.service.fetcher,
                            resolved_type,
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
                    feed_type: resolved_type,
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
                allow_podcast_auto_detect,
                &validated_url,
                allow_page_as_site_url,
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
                "No RSS, Atom, or JSON feed found at {validated_url}"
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
