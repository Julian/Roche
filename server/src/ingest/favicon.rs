use std::{collections::HashSet, time::Duration};

use moka::sync::Cache;
use roche_core::{
    feeds::{
        discover_feed_metadata, extract_html_favicon_urls, is_feed_proxy_host,
        resolve_and_validate_favicon_url, upgrade_http_default_port_to_https,
    },
    url_guard::{bracket_ipv6_host, parse_public_url},
};
use url::Url;

use super::FeedFetcher;
use crate::{
    content::HttpFetchError,
    domain::FeedType,
    util::{
        media_urls::extract_youtube_channel_id,
        url_guard::{sanitize_upstream_error, validate_public_url},
    },
};

const DEFAULT_FAVICON_COOLDOWN_TTL: Duration = Duration::from_hours(24);
const MAX_FAVICON_COOLDOWN_ENTRIES: u64 = 4_096;
const FAVICON_HOMEPAGE_FETCH_TIMEOUT: Duration = Duration::from_secs(5);
const FAVICON_PROBE_TIMEOUT: Duration = Duration::from_secs(3);
const FAVICON_DISCOVERY_TOTAL_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_FAVICON_PROBE_CANDIDATES: usize = 6;

/// Bounded in-memory negative cache preventing repeated homepage/favicon probes on every poll
/// cycle for feeds whose websites genuinely lack a working favicon or are edit-protected.
#[derive(Debug, Clone)]
pub struct FaviconDiscoveryCooldown {
    entries: Cache<String, ()>,
}

impl Default for FaviconDiscoveryCooldown {
    fn default() -> Self {
        Self::new()
    }
}

impl FaviconDiscoveryCooldown {
    #[must_use]
    pub fn new() -> Self {
        Self::with_ttl(DEFAULT_FAVICON_COOLDOWN_TTL)
    }

    fn with_ttl(ttl: Duration) -> Self {
        Self::with_capacity_and_ttl(MAX_FAVICON_COOLDOWN_ENTRIES, ttl)
    }

    fn with_capacity_and_ttl(max_capacity: u64, ttl: Duration) -> Self {
        Self { entries: Cache::builder().max_capacity(max_capacity).time_to_live(ttl).build() }
    }

    fn key(feed_id: &str, feed_url: &str, site_url: Option<&str>) -> String {
        let site = site_url.map_or("", str::trim);
        format!("{feed_id}\0{feed_url}\0{site}")
    }

    #[must_use]
    pub fn is_on_cooldown(&self, feed_id: &str, feed_url: &str, site_url: Option<&str>) -> bool {
        self.entries.get(&Self::key(feed_id, feed_url, site_url)).is_some()
    }

    pub fn record_miss(&self, feed_id: &str, feed_url: &str, site_url: Option<&str>) {
        self.entries.insert(Self::key(feed_id, feed_url, site_url), ());
    }

    pub fn clear(&self, feed_id: &str, feed_url: &str, site_url: Option<&str>) {
        self.entries.invalidate(&Self::key(feed_id, feed_url, site_url));
    }
}

/// Detailed result of bounded feed icon/avatar discovery.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct FaviconDiscoveryOutcome {
    pub icon_url: Option<String>,
    pub discovered_title: Option<String>,
    pub error: Option<String>,
}

/// Returns `true` when `err` (or any cause in its chain) is [`HttpFetchError::OfflineModeBlocked`].
#[must_use]
pub fn is_offline_blocked(err: &anyhow::Error) -> bool {
    err.chain().any(|c| {
        matches!(
            c.downcast_ref::<HttpFetchError>(),
            Some(HttpFetchError::OfflineModeBlocked { .. })
        )
    })
}

fn origin_root_url(url: &Url) -> Option<Url> {
    if validate_public_url(url).is_err() {
        return None;
    }
    let host = url.host_str()?;
    let port_suffix = url.port().map_or_else(String::new, |p| format!(":{p}"));
    let formatted_host = bracket_ipv6_host(host);
    Url::parse(&format!("{}://{formatted_host}{port_suffix}/", url.scheme())).ok()
}

fn resolve_favicon_homepage_url(
    feed_type: FeedType,
    feed_url: &Url,
    site_url: Option<&str>,
) -> Option<Url> {
    if feed_type == FeedType::Arxiv {
        if let Some(raw_site) = site_url.map(str::trim).filter(|s| !s.is_empty())
            && let Ok(parsed) = parse_public_url(raw_site)
            && let Some(host) = parsed.host_str()
            && !is_feed_proxy_host(host)
            && !host.eq_ignore_ascii_case("rss.arxiv.org")
            && !host.eq_ignore_ascii_case("export.arxiv.org")
            && !parsed.path().starts_with("/rss/")
        {
            return Some(parsed);
        }
        return Url::parse("https://arxiv.org/").ok();
    }

    if let Some(raw_site) = site_url.map(str::trim).filter(|s| !s.is_empty())
        && let Ok(parsed) = parse_public_url(raw_site)
        && let Some(host) = parsed.host_str()
        && !is_feed_proxy_host(host)
    {
        return Some(parsed);
    }

    if let Some(host) = feed_url.host_str()
        && !is_feed_proxy_host(host)
    {
        return origin_root_url(feed_url);
    }

    None
}

fn push_unique_candidate(
    out: &mut Vec<String>,
    seen: &mut HashSet<String>,
    raw: &str,
    limit: usize,
) {
    if out.len() >= limit {
        return;
    }
    let Some(validated) = resolve_and_validate_favicon_url(raw, None) else {
        return;
    };
    if seen.insert(validated.clone()) {
        out.push(validated);
    }
}

fn append_origin_fallback_candidates(
    out: &mut Vec<String>,
    seen: &mut HashSet<String>,
    homepage: &Url,
) {
    let Some(origin) = origin_root_url(homepage) else {
        return;
    };
    let origin_str = origin.as_str().trim_end_matches('/');
    push_unique_candidate(
        out,
        seen,
        &format!("{origin_str}/favicon.ico"),
        MAX_FAVICON_PROBE_CANDIDATES,
    );
    push_unique_candidate(
        out,
        seen,
        &format!("{origin_str}/apple-touch-icon.png"),
        MAX_FAVICON_PROBE_CANDIDATES,
    );
}

enum ProbeStepOutcome {
    Found(String),
    Miss,
    Error(anyhow::Error),
}

async fn probe_single_candidate_preferring_https<F: FeedFetcher>(
    fetcher: &F,
    candidate_url: &str,
) -> ProbeStepOutcome {
    let Ok(parsed) = Url::parse(candidate_url) else {
        return ProbeStepOutcome::Miss;
    };
    if validate_public_url(&parsed).is_err() {
        return ProbeStepOutcome::Miss;
    }

    let mut urls_to_try = Vec::with_capacity(2);
    if let Some(upgraded_str) = upgrade_http_default_port_to_https(candidate_url)
        && let Ok(upgraded) = Url::parse(&upgraded_str)
    {
        urls_to_try.push(upgraded);
    }
    urls_to_try.push(parsed);

    let mut last_err: Option<anyhow::Error> = None;
    let mut had_miss = false;
    for url in urls_to_try {
        match tokio::time::timeout(FAVICON_PROBE_TIMEOUT, fetcher.probe_favicon(&url)).await {
            Ok(Ok(true)) => return ProbeStepOutcome::Found(url.to_string()),
            Ok(Ok(false)) => had_miss = true,
            Ok(Err(err)) => {
                if is_offline_blocked(&err) {
                    return ProbeStepOutcome::Error(err);
                }
                last_err = Some(err);
            }
            Err(_) => {
                last_err = Some(anyhow::anyhow!("Timed out probing favicon URL"));
            }
        }
    }

    if had_miss {
        ProbeStepOutcome::Miss
    } else if let Some(err) = last_err {
        ProbeStepOutcome::Error(err)
    } else {
        ProbeStepOutcome::Miss
    }
}

async fn probe_favicon_candidates_unbounded<F: FeedFetcher>(
    fetcher: &F,
    initial_candidates: &[String],
    fallback_homepage: Option<&Url>,
) -> FaviconDiscoveryOutcome {
    let mut candidates = Vec::with_capacity(MAX_FAVICON_PROBE_CANDIDATES);
    let mut seen = HashSet::with_capacity(MAX_FAVICON_PROBE_CANDIDATES);
    // Reserve at least one slot for `/favicon.ico` when a homepage origin is available so
    // pages declaring 6+ broken `<link rel="icon">` entries never crowd out `/favicon.ico`.
    let initial_limit = if fallback_homepage.is_some() {
        MAX_FAVICON_PROBE_CANDIDATES.saturating_sub(1)
    } else {
        MAX_FAVICON_PROBE_CANDIDATES
    };
    for raw in initial_candidates {
        push_unique_candidate(&mut candidates, &mut seen, raw, initial_limit);
    }
    if let Some(home) = fallback_homepage {
        append_origin_fallback_candidates(&mut candidates, &mut seen, home);
    }
    if candidates.is_empty() {
        return FaviconDiscoveryOutcome::default();
    }

    let mut last_error: Option<String> = None;
    let mut had_clean_miss = false;
    for cand in &candidates {
        match probe_single_candidate_preferring_https(fetcher, cand).await {
            ProbeStepOutcome::Found(verified) => {
                return FaviconDiscoveryOutcome {
                    icon_url: Some(verified),
                    discovered_title: None,
                    error: None,
                };
            }
            ProbeStepOutcome::Miss => {
                had_clean_miss = true;
            }
            ProbeStepOutcome::Error(err) => {
                let msg = sanitize_upstream_error(&err);
                if is_offline_blocked(&err) {
                    return FaviconDiscoveryOutcome {
                        icon_url: None,
                        discovered_title: None,
                        error: Some(msg),
                    };
                }
                last_error = Some(msg);
            }
        }
    }
    FaviconDiscoveryOutcome {
        icon_url: None,
        discovered_title: None,
        error: if had_clean_miss { None } else { last_error },
    }
}

/// Probes an ordered list of candidate favicon URLs (plus optional origin `/favicon.ico` and
/// `/apple-touch-icon.png` fallbacks) within a single shared `max_duration` deadline.
pub async fn probe_favicon_candidates_with_timeout<F: FeedFetcher>(
    fetcher: &F,
    initial_candidates: &[String],
    fallback_homepage: Option<&Url>,
    max_duration: Duration,
) -> FaviconDiscoveryOutcome {
    tokio::time::timeout(
        max_duration,
        probe_favicon_candidates_unbounded(fetcher, initial_candidates, fallback_homepage),
    )
    .await
    .unwrap_or_else(|_| FaviconDiscoveryOutcome {
        icon_url: None,
        discovered_title: None,
        error: Some("Timed out probing favicon candidates".to_owned()),
    })
}

async fn discover_youtube_channel_avatar_unbounded<F: FeedFetcher>(
    fetcher: &F,
    feed_url: &Url,
    allow_feed_fallback: bool,
) -> FaviconDiscoveryOutcome {
    const MAX_YOUTUBE_CHANNEL_HTML_BYTES: usize = 5 * 1024 * 1024;

    let Some(channel_id) = extract_youtube_channel_id(feed_url.as_str()) else {
        return FaviconDiscoveryOutcome::default();
    };
    let Ok(channel_url) = Url::parse(&format!("https://www.youtube.com/channel/{channel_id}"))
    else {
        return FaviconDiscoveryOutcome::default();
    };

    let raw_html = match fetcher.fetch_html(&channel_url).await {
        Ok(Some(html)) => html,
        Ok(None) if allow_feed_fallback => {
            match fetcher.fetch_text_bounded(&channel_url, MAX_YOUTUBE_CHANNEL_HTML_BYTES).await {
                Ok(html) => html,
                Err(err) => {
                    return FaviconDiscoveryOutcome {
                        icon_url: None,
                        discovered_title: None,
                        error: Some(sanitize_upstream_error(&err)),
                    };
                }
            }
        }
        Ok(None) => return FaviconDiscoveryOutcome::default(),
        Err(err) => {
            return FaviconDiscoveryOutcome {
                icon_url: None,
                discovered_title: None,
                error: Some(sanitize_upstream_error(&err)),
            };
        }
    };

    let base_url = channel_url.clone();
    let Ok(discovered) =
        tokio::task::spawn_blocking(move || discover_feed_metadata(&raw_html, &base_url)).await
    else {
        return FaviconDiscoveryOutcome {
            icon_url: None,
            discovered_title: None,
            error: Some("YouTube channel metadata parse task failed".to_owned()),
        };
    };

    let discovered_title = (discovered.youtube_channel_id.as_deref() == Some(channel_id.as_str()))
        .then_some(discovered.youtube_channel_title)
        .flatten();
    let icon_url = discovered
        .youtube_channel_avatar_url
        .as_deref()
        .and_then(|u| resolve_and_validate_favicon_url(u, None));

    FaviconDiscoveryOutcome { icon_url, discovered_title, error: None }
}

/// Discovers a verified icon/avatar URL for any feed type (`YouTube`, `RSS`, `Podcast`, `arXiv`)
/// within a single shared `max_duration` deadline.
pub async fn discover_feed_icon_with_timeout<F: FeedFetcher>(
    fetcher: &F,
    feed_type: FeedType,
    feed_url: &Url,
    site_url: Option<&str>,
    pre_discovered_icon_url: Option<&str>,
    max_duration: Duration,
) -> FaviconDiscoveryOutcome {
    discover_feed_icon_inner(
        fetcher,
        feed_type,
        feed_url,
        site_url,
        pre_discovered_icon_url,
        true,
        max_duration,
    )
    .await
}

/// Discovers a verified icon/avatar URL for any feed type (`YouTube`, `RSS`, `Podcast`, `arXiv`)
/// using bounded, SSRF-safe, non-fatal HTTP fetches and probes.
pub async fn discover_feed_icon_detailed<F: FeedFetcher>(
    fetcher: &F,
    feed_type: FeedType,
    feed_url: &Url,
    site_url: Option<&str>,
    pre_discovered_icon_url: Option<&str>,
) -> FaviconDiscoveryOutcome {
    discover_feed_icon_with_timeout(
        fetcher,
        feed_type,
        feed_url,
        site_url,
        pre_discovered_icon_url,
        FAVICON_DISCOVERY_TOTAL_TIMEOUT,
    )
    .await
}

pub(super) async fn discover_feed_icon_for_poll<F: FeedFetcher>(
    fetcher: &F,
    feed_type: FeedType,
    feed_url: &Url,
    site_url: Option<&str>,
) -> Option<String> {
    discover_feed_icon_inner(
        fetcher,
        feed_type,
        feed_url,
        site_url,
        None,
        false,
        FAVICON_DISCOVERY_TOTAL_TIMEOUT,
    )
    .await
    .icon_url
}

async fn discover_feed_icon_inner<F: FeedFetcher>(
    fetcher: &F,
    feed_type: FeedType,
    feed_url: &Url,
    site_url: Option<&str>,
    pre_discovered_icon_url: Option<&str>,
    allow_youtube_feed_fallback: bool,
    max_duration: Duration,
) -> FaviconDiscoveryOutcome {
    let discover_all = async {
        if feed_type == FeedType::Youtube {
            return discover_youtube_channel_avatar_unbounded(
                fetcher,
                feed_url,
                allow_youtube_feed_fallback,
            )
            .await;
        }

        let homepage_url = resolve_favicon_homepage_url(feed_type, feed_url, site_url);
        let mut initial_candidates = Vec::with_capacity(MAX_FAVICON_PROBE_CANDIDATES);
        if let Some(pre) = pre_discovered_icon_url.map(str::trim).filter(|s| !s.is_empty()) {
            initial_candidates.push(pre.to_owned());
        }

        let mut html_fetch_error: Option<String> = None;
        let mut fetched_html_ok = false;
        if let Some(ref home) = homepage_url {
            match tokio::time::timeout(
                FAVICON_HOMEPAGE_FETCH_TIMEOUT.min(max_duration),
                fetcher.fetch_html(home),
            )
            .await
            {
                Ok(Ok(Some(raw_html))) if !raw_html.trim().is_empty() => {
                    fetched_html_ok = true;
                    let home_str = home.as_str().to_owned();
                    if let Ok(html_icons) = tokio::task::spawn_blocking(move || {
                        extract_html_favicon_urls(&raw_html, &home_str)
                    })
                    .await
                    {
                        initial_candidates.extend(html_icons);
                    }
                }
                Ok(Ok(_)) => {}
                Ok(Err(err)) => {
                    let msg = sanitize_upstream_error(&err);
                    if is_offline_blocked(&err) {
                        return FaviconDiscoveryOutcome {
                            icon_url: None,
                            discovered_title: None,
                            error: Some(msg),
                        };
                    }
                    html_fetch_error = Some(msg);
                }
                Err(_) => {
                    html_fetch_error = Some("Timed out fetching feed homepage".to_owned());
                }
            }
        }

        let mut outcome =
            probe_favicon_candidates_unbounded(fetcher, &initial_candidates, homepage_url.as_ref())
                .await;
        if outcome.icon_url.is_none()
            && outcome.error.is_none()
            && !fetched_html_ok
            && html_fetch_error.is_some()
            && initial_candidates.is_empty()
        {
            outcome.error = html_fetch_error;
        }
        outcome
    };

    tokio::time::timeout(max_duration, discover_all).await.unwrap_or_else(|_| {
        FaviconDiscoveryOutcome {
            icon_url: None,
            discovered_title: None,
            error: Some("Timed out discovering feed icon".to_owned()),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cooldown_tracks_clears_expires_and_bounds_capacity() {
        let cooldown = FaviconDiscoveryCooldown::with_ttl(Duration::from_secs(60));
        assert!(!cooldown.is_on_cooldown("f1", "https://a.example.com/rss", None));

        cooldown.record_miss("f1", "https://a.example.com/rss", Some(" https://a.example.com "));
        assert!(cooldown.is_on_cooldown(
            "f1",
            "https://a.example.com/rss",
            Some("https://a.example.com")
        ));
        assert!(!cooldown.is_on_cooldown("f1", "https://a.example.com/rss", None));

        cooldown.clear("f1", "https://a.example.com/rss", Some("https://a.example.com"));
        assert!(!cooldown.is_on_cooldown(
            "f1",
            "https://a.example.com/rss",
            Some("https://a.example.com")
        ));

        let zero_ttl = FaviconDiscoveryCooldown::with_ttl(Duration::ZERO);
        zero_ttl.record_miss("f0", "https://zero.example.com/rss", None);
        zero_ttl.entries.run_pending_tasks();
        assert!(!zero_ttl.is_on_cooldown("f0", "https://zero.example.com/rss", None));

        let short_ttl = FaviconDiscoveryCooldown::with_ttl(Duration::from_millis(25));
        short_ttl.record_miss("f2", "https://b.example.com/rss", None);
        std::thread::sleep(Duration::from_millis(60));
        short_ttl.entries.run_pending_tasks();
        assert!(!short_ttl.is_on_cooldown("f2", "https://b.example.com/rss", None));

        let bounded = FaviconDiscoveryCooldown::with_capacity_and_ttl(4, Duration::from_secs(60));
        for idx in 0..16 {
            bounded.record_miss(&format!("f-{idx}"), "https://c.example.com/rss", None);
        }
        bounded.entries.run_pending_tasks();
        assert!(bounded.entries.entry_count() <= 4);
    }
}
