use std::path::Path;
#[cfg(not(test))]
use std::time::Duration;

use serde::Serialize;
use tokio::io::AsyncReadExt as _;

use super::args::FeedCommand;
use crate::{
    config::{Config, NetworkMode},
    db::Feed,
    domain::{FeedType, NewEpisodesAction, PodcastFeedSettingsPatch, VolumeBoost},
    service::{
        AppError, FeedAvatarRefreshOutcome, FeedAvatarRefreshReport, FeedBackfillOptions,
        FeedService, RocheService,
    },
    util::terminal::sanitize_terminal_text,
};

const FULL_BACKFILL_MAX_PAGES: usize = 200;
#[cfg(not(test))]
const CLI_BACKFILL_INTER_PAGE_DELAY: Duration = Duration::from_millis(200);
#[cfg(not(test))]
const CLI_BACKFILL_INTER_FEED_DELAY: Duration = Duration::from_millis(500);

#[derive(Debug, Serialize)]
struct FeedAddOutcome {
    source: String,
    status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    feed: Option<Feed>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Debug, Serialize)]
struct FeedAddReport {
    added: usize,
    skipped_existing: usize,
    failed: usize,
    polled: usize,
    results: Vec<FeedAddOutcome>,
}

#[derive(Debug, Serialize)]
struct FeedRefreshReport {
    refreshed: usize,
    failed: usize,
    results: Vec<FeedRefreshItem>,
}

#[derive(Debug, Serialize)]
struct FeedRefreshItem {
    id: String,
    title: String,
    unread_count: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Debug, Serialize)]
struct FeedBackfillReport {
    backfilled: usize,
    failed: usize,
    total_inserted: usize,
    total_linked: usize,
    total_existing: usize,
    total_skipped_shorts: usize,
    results: Vec<FeedBackfillItem>,
}

#[derive(Debug, Serialize)]
pub(super) struct FeedBackfillItem {
    pub(super) id: String,
    pub(super) title: String,
    pub(super) pages_fetched: usize,
    pub(super) videos_seen: usize,
    pub(super) inserted: usize,
    pub(super) linked: usize,
    pub(super) existing: usize,
    pub(super) skipped_shorts: usize,
    pub(super) has_more: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) error: Option<String>,
}

fn ensure_feeds_action_allowed(
    network_mode: NetworkMode,
    action: &FeedCommand,
) -> anyhow::Result<()> {
    let required_action = match action {
        FeedCommand::Add { poll: true, .. } | FeedCommand::Update { poll: true, .. } => {
            Some("--poll")
        }
        FeedCommand::Refresh { .. } => Some("feeds refresh"),
        FeedCommand::Backfill { .. } => Some("feeds backfill"),
        FeedCommand::RefreshAvatars { .. } => Some("feeds refresh-avatars"),
        _ => None,
    };
    if let Some(label) = required_action {
        crate::ensure_online_cli_action(network_mode, label)?;
    }
    Ok(())
}

pub(super) async fn run_feeds_cmd(cfg: &Config, action: Option<FeedCommand>) -> anyhow::Result<()> {
    let action =
        action.unwrap_or(FeedCommand::List { feed_type: None, active_only: false, json: false });
    ensure_feeds_action_allowed(cfg.server.network_mode, &action)?;

    let service = crate::RocheServer::connect_service(cfg).await?;
    run_feeds_action_checked(&service, action).await
}

#[cfg(test)]
pub(super) async fn run_feeds_action_with_service(
    service: &RocheService,
    network_mode: NetworkMode,
    action: FeedCommand,
) -> anyhow::Result<()> {
    ensure_feeds_action_allowed(network_mode, &action)?;
    run_feeds_action_checked(service, action).await
}

#[allow(clippy::too_many_lines)]
async fn run_feeds_action_checked(
    service: &RocheService,
    action: FeedCommand,
) -> anyhow::Result<()> {
    match action {
        FeedCommand::List { feed_type, active_only, json } => {
            run_feeds_list(service, feed_type.map(FeedType::from), active_only, json).await
        }
        FeedCommand::Add {
            sources,
            file,
            feed_type,
            title,
            description,
            include_shorts,
            fetch_full_content,
            hide_from_inbox,
            poll,
            json,
        } => {
            let collected = collect_feed_sources(sources, file.as_deref()).await?;
            run_feeds_add(
                service,
                collected,
                feed_type.map(FeedType::from),
                title.as_deref(),
                description.as_deref(),
                include_shorts,
                fetch_full_content,
                hide_from_inbox,
                poll,
                json,
            )
            .await
        }
        FeedCommand::Update {
            target,
            url,
            title,
            feed_type,
            poll_interval,
            active,
            pause,
            include_shorts,
            no_include_shorts,
            fetch_full_content,
            no_fetch_full_content,
            show_in_inbox,
            no_show_in_inbox,
            playback_speed,
            clear_playback_speed,
            auto_download,
            no_auto_download,
            skip_intro,
            skip_ending,
            skip_silence,
            volume_boost,
            new_episodes_action,
            include_filter,
            exclude_filter,
            min_duration,
            clear_min_duration,
            poll,
            json,
        } => {
            let is_active = active.then_some(true).or_else(|| pause.then_some(false));
            let shorts_patch =
                include_shorts.then_some(true).or_else(|| no_include_shorts.then_some(false));
            let full_content_patch = fetch_full_content
                .then_some(true)
                .or_else(|| no_fetch_full_content.then_some(false));
            let show_in_inbox_patch =
                show_in_inbox.then_some(true).or_else(|| no_show_in_inbox.then_some(false));
            let podcast_patch = PodcastFeedSettingsPatch {
                auto_download_episodes: auto_download
                    .then_some(true)
                    .or_else(|| no_auto_download.then_some(false)),
                custom_playback_speed: if clear_playback_speed {
                    Some(None)
                } else {
                    playback_speed.map(Some)
                },
                skip_intro_secs: skip_intro,
                skip_ending_secs: skip_ending,
                skip_silence: skip_silence.map(Option::<bool>::from),
                volume_boost: volume_boost.map(Option::<VolumeBoost>::from),
                new_episodes_action: new_episodes_action.map(NewEpisodesAction::from),
                include_filter,
                exclude_filter,
                min_duration_secs: if clear_min_duration || min_duration == Some(0) {
                    Some(None)
                } else {
                    min_duration.map(Some)
                },
            };
            let podcast_settings = (!podcast_patch.is_empty()).then_some(podcast_patch);
            run_feeds_update(
                service,
                &target,
                FeedUpdateParams {
                    url: url.as_deref(),
                    title: title.as_deref(),
                    feed_type: feed_type.map(FeedType::from),
                    poll_interval,
                    is_active,
                    include_shorts: shorts_patch,
                    fetch_full_content: full_content_patch,
                    show_in_inbox: show_in_inbox_patch,
                    podcast_settings,
                    poll,
                    json,
                },
            )
            .await
        }
        FeedCommand::Refresh { target, all, json } => {
            run_feeds_refresh(service, target.as_deref(), all, json).await
        }
        FeedCommand::Backfill { target, all, pages, full, archive, json } => {
            run_feeds_backfill(
                service,
                FeedBackfillCliParams {
                    target: target.as_deref(),
                    all,
                    pages,
                    full,
                    archive,
                    json,
                },
            )
            .await
        }
        FeedCommand::RefreshAvatars { target, force, json } => {
            run_feeds_refresh_avatars(service, target.as_deref(), force, json).await
        }
        FeedCommand::Remove { target } => run_feeds_remove(service, &target).await,
    }
}

struct FeedUpdateParams<'a> {
    url: Option<&'a str>,
    title: Option<&'a str>,
    feed_type: Option<FeedType>,
    poll_interval: Option<i64>,
    is_active: Option<bool>,
    include_shorts: Option<bool>,
    fetch_full_content: Option<bool>,
    show_in_inbox: Option<bool>,
    podcast_settings: Option<PodcastFeedSettingsPatch>,
    poll: bool,
    json: bool,
}

async fn collect_feed_sources(
    mut sources: Vec<String>,
    file: Option<&Path>,
) -> anyhow::Result<Vec<String>> {
    if let Some(path) = file {
        let raw = if path.as_os_str() == "-" {
            let mut buf = String::new();
            tokio::io::stdin().read_to_string(&mut buf).await?;
            buf
        } else {
            tokio::fs::read_to_string(path).await?
        };
        for line in raw.lines() {
            let trimmed = line.trim();
            if trimmed.is_empty() || trimmed.starts_with('#') {
                continue;
            }
            sources.push(trimmed.to_owned());
        }
    }
    let cleaned: Vec<String> =
        sources.into_iter().map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()).collect();
    if cleaned.is_empty() {
        anyhow::bail!(
            "Provide at least one feed URL, YouTube @handle, UC... channel ID, or --file <PATH>"
        );
    }
    Ok(cleaned)
}

async fn run_feeds_list(
    service: &RocheService,
    feed_type: Option<FeedType>,
    active_only: bool,
    json: bool,
) -> anyhow::Result<()> {
    let mut feeds = service.feeds().list().await?;
    if let Some(ft) = feed_type {
        feeds.retain(|f| f.feed_type == ft);
    }
    if active_only {
        feeds.retain(|f| f.is_active);
    }

    if json {
        println!("{}", serde_json::to_string_pretty(&feeds)?);
        return Ok(());
    }

    if feeds.is_empty() {
        println!("No subscribed feeds.");
        return Ok(());
    }

    for feed in &feeds {
        let title = sanitize_terminal_text(feed.title.as_deref().unwrap_or("(untitled)"));
        let url = sanitize_terminal_text(feed.url.as_str());
        let status = feed_status_label(feed);
        let flags = format_feed_flags_with_prefix(feed, "\t", false);
        println!(
            "{}\t[{}]\t{status}\tunread={}{flags}\t{title}\t{url}",
            feed.id,
            feed.feed_type.as_str(),
            feed.unread_count,
        );
    }
    Ok(())
}

struct FeedAddOptions<'a> {
    requested_type: FeedType,
    title: Option<&'a str>,
    description: Option<&'a str>,
    include_shorts: Option<bool>,
    fetch_full_content: Option<bool>,
    show_in_inbox: Option<bool>,
    json: bool,
}

async fn add_single_feed_source(
    service: &RocheService,
    raw: String,
    opts: &FeedAddOptions<'_>,
) -> FeedAddOutcome {
    let parsed = match FeedService::parse_source(&raw) {
        Ok(src) => src,
        Err(err) => {
            let msg = err.to_string();
            if !opts.json {
                eprintln!(
                    "Failed '{}': {}",
                    sanitize_terminal_text(&raw),
                    sanitize_terminal_text(&msg)
                );
            }
            return FeedAddOutcome { source: raw, status: "error", feed: None, error: Some(msg) };
        }
    };

    match service
        .feeds()
        .create(
            opts.requested_type,
            parsed,
            opts.title,
            opts.description,
            opts.include_shorts,
            opts.fetch_full_content,
            opts.show_in_inbox,
            None,
        )
        .await
    {
        Ok(feed) => {
            if !opts.json {
                let display =
                    sanitize_terminal_text(feed.title.as_deref().unwrap_or(feed.url.as_str()));
                let safe_url = sanitize_terminal_text(feed.url.as_str());
                let mut notes: Vec<&str> = Vec::new();
                if feed.feed_type == FeedType::Youtube && feed.include_shorts {
                    notes.push("shorts: on");
                }
                if feed.feed_type == FeedType::Rss && feed.fetch_full_content {
                    notes.push("full: on");
                }
                if !feed.show_in_inbox {
                    notes.push("inbox: off");
                }
                let option_note = if notes.is_empty() {
                    String::new()
                } else {
                    format!(" [{}]", notes.join(", "))
                };
                println!(
                    "Subscribed [{}]{option_note}: {display} ({safe_url}) [id={}]",
                    feed.feed_type.as_str(),
                    feed.id
                );
            }
            FeedAddOutcome { source: raw, status: "added", feed: Some(feed), error: None }
        }
        Err(AppError::Conflict(msg)) => {
            if !opts.json {
                println!(
                    "Skipped (already subscribed): {} ({})",
                    sanitize_terminal_text(&raw),
                    sanitize_terminal_text(&msg)
                );
            }
            FeedAddOutcome {
                source: raw,
                status: "already_subscribed",
                feed: None,
                error: Some(msg),
            }
        }
        Err(err) => {
            let msg = err.to_string();
            if !opts.json {
                eprintln!(
                    "Failed '{}': {}",
                    sanitize_terminal_text(&raw),
                    sanitize_terminal_text(&msg)
                );
            }
            FeedAddOutcome { source: raw, status: "error", feed: None, error: Some(msg) }
        }
    }
}

#[allow(clippy::too_many_arguments, clippy::fn_params_excessive_bools)]
async fn run_feeds_add(
    service: &RocheService,
    sources: Vec<String>,
    feed_type: Option<FeedType>,
    title: Option<&str>,
    description: Option<&str>,
    include_shorts: bool,
    fetch_full_content: bool,
    hide_from_inbox: bool,
    poll: bool,
    json: bool,
) -> anyhow::Result<()> {
    if sources.len() > 1 && (title.is_some() || description.is_some()) {
        anyhow::bail!("--title and --description can only be used when adding a single feed");
    }

    let opts = FeedAddOptions {
        requested_type: feed_type.unwrap_or_default(),
        title,
        description,
        include_shorts: include_shorts.then_some(true),
        fetch_full_content: fetch_full_content.then_some(true),
        show_in_inbox: hide_from_inbox.then_some(false),
        json,
    };
    let mut added_feeds = Vec::new();
    let mut results = Vec::with_capacity(sources.len());
    let mut skipped_existing = 0usize;
    let mut failed = 0usize;

    for raw in sources {
        let outcome = add_single_feed_source(service, raw, &opts).await;
        match outcome.status {
            "added" => {
                if let Some(feed) = &outcome.feed {
                    added_feeds.push(feed.clone());
                }
            }
            "already_subscribed" => skipped_existing += 1,
            _ => failed += 1,
        }
        results.push(outcome);
    }

    let polled = if poll && !added_feeds.is_empty() {
        let count = added_feeds.len();
        service.feeds().poll_feeds_concurrently(added_feeds).await;
        if !json {
            println!("Polled {count} newly added feed(s).");
        }
        count
    } else {
        0
    };

    if json {
        let report = FeedAddReport {
            added: results.iter().filter(|r| r.status == "added").count(),
            skipped_existing,
            failed,
            polled,
            results,
        };
        println!("{}", serde_json::to_string_pretty(&report)?);
    }

    if failed > 0 {
        anyhow::bail!("{failed} feed subscription(s) failed");
    }
    Ok(())
}

async fn run_feeds_update(
    service: &RocheService,
    target: &str,
    params: FeedUpdateParams<'_>,
) -> anyhow::Result<()> {
    if params.url.is_none()
        && params.title.is_none()
        && params.feed_type.is_none()
        && params.poll_interval.is_none()
        && params.is_active.is_none()
        && params.include_shorts.is_none()
        && params.fetch_full_content.is_none()
        && params.show_in_inbox.is_none()
        && params.podcast_settings.is_none()
    {
        anyhow::bail!(
            "Specify at least one field to update (--url, --title, --type, --poll-interval, --active/--pause, --include-shorts/--no-include-shorts, --fetch-full-content/--no-fetch-full-content, --show-in-inbox/--no-show-in-inbox, or podcast settings flags)"
        );
    }

    let existing = resolve_feed_target(service, target).await?;
    let updated = service
        .feeds()
        .update(
            &existing.id,
            crate::service::UpdateFeedInput {
                url: params.url.map(str::to_owned),
                title: params.title.map(str::to_owned),
                poll_interval: params.poll_interval,
                is_active: params.is_active,
                feed_type: params.feed_type,
                include_shorts: params.include_shorts,
                fetch_full_content: params.fetch_full_content,
                show_in_inbox: params.show_in_inbox,
                podcast_settings: params.podcast_settings.unwrap_or_default(),
            },
            false,
        )
        .await?;

    if params.poll {
        if updated.is_active {
            service.feeds().refresh(&updated.id).await?;
            if !existing.fetch_full_content
                && updated.fetch_full_content
                && updated.feed_type == FeedType::Rss
            {
                service.feeds().backfill_full_content_for_feed(&updated.id).await;
            }
        } else if !params.json {
            eprintln!("Skipping --poll because feed '{}' is paused.", updated.id);
        }
    }

    if params.json {
        println!("{}", serde_json::to_string_pretty(&updated)?);
    } else {
        let display =
            sanitize_terminal_text(updated.title.as_deref().unwrap_or(updated.url.as_str()));
        let status = feed_status_label(&updated);
        let flags = format_feed_flags_with_prefix(&updated, ", ", true);
        println!(
            "Updated [{}] ({status}{flags}): {display} ({}) [id={}]",
            updated.feed_type.as_str(),
            sanitize_terminal_text(updated.url.as_str()),
            updated.id
        );
    }
    Ok(())
}

const fn feed_status_label(feed: &Feed) -> &'static str {
    if feed.is_active { "active" } else { "paused" }
}

fn format_feed_flags_with_prefix(feed: &Feed, sep: &str, include_full_off: bool) -> String {
    let mut parts: Vec<String> = Vec::new();
    if !feed.show_in_inbox {
        parts.push("inbox=off".to_owned());
    }
    match feed.feed_type {
        FeedType::Youtube => {
            parts.push(if feed.include_shorts {
                "shorts=on".to_owned()
            } else {
                "shorts=off".to_owned()
            });
        }
        FeedType::Rss => {
            if feed.fetch_full_content {
                parts.push("full=on".to_owned());
            } else if include_full_off {
                parts.push("full=off".to_owned());
            }
        }
        FeedType::Podcast => {
            let summary = format_podcast_settings_summary(&feed.podcast_settings);
            if !summary.is_empty() {
                parts.push(summary);
            }
        }
        FeedType::Arxiv => {}
    }
    if parts.is_empty() { String::new() } else { format!("{sep}{}", parts.join(sep)) }
}

pub(super) fn format_podcast_settings_summary(
    settings: &roche_core::domain::PodcastFeedSettings,
) -> String {
    let mut parts: Vec<String> = Vec::new();
    if let Some(speed) = settings.custom_playback_speed {
        parts.push(format!("speed={speed}x"));
    }
    if settings.auto_download_episodes {
        parts.push("auto_dl=on".to_owned());
    }
    if settings.skip_intro_secs > 0 || settings.skip_ending_secs > 0 {
        parts.push(format!("skip={}s/{}s", settings.skip_intro_secs, settings.skip_ending_secs));
    }
    if let Some(silence) = settings.skip_silence {
        parts.push(if silence { "silence=on".to_owned() } else { "silence=off".to_owned() });
    }
    if let Some(boost) = settings.volume_boost {
        parts.push(format!("boost={}", boost.as_str()));
    }
    if settings.new_episodes_action != NewEpisodesAction::Inbox {
        parts.push(format!("new={}", settings.new_episodes_action.as_str()));
    }
    if let Some(min_secs) = settings.min_duration_secs {
        parts.push(format!("min={min_secs}s"));
    }
    if !settings.include_filter.is_empty() || !settings.exclude_filter.is_empty() {
        parts.push("filtered".to_owned());
    }
    parts.join(", ")
}

async fn run_feeds_refresh(
    service: &RocheService,
    target: Option<&str>,
    all: bool,
    json: bool,
) -> anyhow::Result<()> {
    let feeds_to_refresh = match (target, all) {
        (Some(query), false) => vec![resolve_feed_target(service, query).await?],
        (None, true) => service.feeds().list().await?.into_iter().filter(|f| f.is_active).collect(),
        _ => anyhow::bail!("Provide a feed target or pass --all to refresh all active feeds"),
    };

    if feeds_to_refresh.is_empty() {
        if json {
            let empty = FeedRefreshReport { refreshed: 0, failed: 0, results: Vec::new() };
            println!("{}", serde_json::to_string_pretty(&empty)?);
        } else {
            println!("No active feeds to refresh.");
        }
        return Ok(());
    }

    let mut results = Vec::with_capacity(feeds_to_refresh.len());
    let mut refreshed = 0usize;
    let mut failed = 0usize;

    for feed in feeds_to_refresh {
        let title = feed.title.clone().unwrap_or_else(|| feed.url.to_string());
        match service.feeds().refresh(&feed.id).await {
            Ok(updated) => {
                refreshed += 1;
                let refreshed_title =
                    updated.title.clone().unwrap_or_else(|| updated.url.to_string());
                if !json {
                    let safe_title = sanitize_terminal_text(&refreshed_title);
                    println!("Refreshed '{safe_title}': {} unread", updated.unread_count);
                }
                results.push(FeedRefreshItem {
                    id: updated.id,
                    title: refreshed_title,
                    unread_count: updated.unread_count,
                    error: None,
                });
            }
            Err(err) => {
                failed += 1;
                let msg = err.to_string();
                if !json {
                    eprintln!(
                        "Refresh failed '{}': {}",
                        sanitize_terminal_text(&title),
                        sanitize_terminal_text(&msg)
                    );
                }
                results.push(FeedRefreshItem {
                    id: feed.id,
                    title,
                    unread_count: feed.unread_count,
                    error: Some(msg),
                });
            }
        }
    }

    if json {
        let report = FeedRefreshReport { refreshed, failed, results };
        println!("{}", serde_json::to_string_pretty(&report)?);
    }

    if failed > 0 {
        anyhow::bail!("{failed} feed refresh(es) failed");
    }
    Ok(())
}

#[allow(clippy::struct_excessive_bools)]
struct FeedBackfillCliParams<'a> {
    target: Option<&'a str>,
    all: bool,
    pages: usize,
    full: bool,
    archive: bool,
    json: bool,
}

#[allow(clippy::too_many_lines)]
pub(super) async fn backfill_single_feed_cli(
    service: &RocheService,
    feed: &Feed,
    page_limit: usize,
    full: bool,
    archive: bool,
    json: bool,
) -> FeedBackfillItem {
    let title = feed.title.clone().unwrap_or_else(|| feed.url.to_string());
    let safe_title = sanitize_terminal_text(&title);

    let mut seen_tokens: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut continuation: Option<String> = None;
    let mut api_key: Option<String> = None;
    let mut client_version: Option<String> = None;
    let mut oldest_published_at: Option<roche_core::UtcDateTime> = None;
    let mut pages_fetched = 0usize;
    let mut videos_seen = 0usize;
    let mut inserted = 0usize;
    let mut linked = 0usize;
    let mut existing = 0usize;
    let mut skipped_shorts = 0usize;
    let mut has_more = false;
    let mut feed_error: Option<String> = None;

    while pages_fetched < page_limit {
        #[cfg(not(test))]
        if pages_fetched > 0 {
            tokio::time::sleep(CLI_BACKFILL_INTER_PAGE_DELAY).await;
        }

        if let Some(ref tok) = continuation
            && !seen_tokens.insert(tok.clone())
        {
            has_more = false;
            break;
        }

        let opts = FeedBackfillOptions {
            continuation: continuation.clone(),
            api_key: api_key.clone(),
            client_version: client_version.clone(),
            oldest_published_at,
            max_pages: 1,
            skip_known_pages: false,
            archive_only: archive,
        };

        match service.feeds().backfill_youtube(&feed.id, opts).await {
            Ok(page) => {
                pages_fetched = pages_fetched.saturating_add(page.pages_fetched);
                videos_seen = videos_seen.saturating_add(page.videos_seen);
                inserted = inserted.saturating_add(page.inserted);
                linked = linked.saturating_add(page.linked);
                existing = existing.saturating_add(page.existing);
                skipped_shorts = skipped_shorts.saturating_add(page.skipped_shorts);
                continuation = page.continuation;
                api_key = page.api_key;
                client_version = page.client_version;
                oldest_published_at = page.oldest_published_at;
                has_more = page.has_more;

                if !json && (full || page_limit > 1) {
                    let linked_note = format_linked_note(page.linked);
                    eprintln!(
                        "  [{safe_title}] page {pages_fetched}: +{} new{linked_note}, {} existing (seen {})",
                        page.inserted, page.existing, page.videos_seen
                    );
                }

                if !has_more {
                    break;
                }
            }
            Err(err) => {
                feed_error = Some(err.to_string());
                break;
            }
        }
    }

    FeedBackfillItem {
        id: feed.id.clone(),
        title,
        pages_fetched,
        videos_seen,
        inserted,
        linked,
        existing,
        skipped_shorts,
        has_more,
        error: feed_error,
    }
}

#[allow(clippy::too_many_lines)]
async fn run_feeds_backfill(
    service: &RocheService,
    params: FeedBackfillCliParams<'_>,
) -> anyhow::Result<()> {
    let FeedBackfillCliParams { target, all, pages, full, archive, json } = params;
    if !full && pages == 0 {
        anyhow::bail!("--pages must be at least 1");
    }
    let page_limit = if full { FULL_BACKFILL_MAX_PAGES } else { pages };

    let feeds_to_backfill: Vec<Feed> = match (target, all) {
        (Some(query), false) => vec![resolve_feed_target(service, query).await?],
        (None, true) => service
            .feeds()
            .list()
            .await?
            .into_iter()
            .filter(|f| f.is_active && f.feed_type == FeedType::Youtube)
            .collect(),
        _ => anyhow::bail!(
            "Provide a YouTube feed target or pass --all to backfill all active YouTube feeds"
        ),
    };

    if feeds_to_backfill.is_empty() {
        if json {
            let empty = FeedBackfillReport {
                backfilled: 0,
                failed: 0,
                total_inserted: 0,
                total_linked: 0,
                total_existing: 0,
                total_skipped_shorts: 0,
                results: Vec::new(),
            };
            println!("{}", serde_json::to_string_pretty(&empty)?);
        } else {
            println!("No active YouTube feeds to backfill.");
        }
        return Ok(());
    }

    let mut results = Vec::with_capacity(feeds_to_backfill.len());
    let mut backfilled = 0usize;
    let mut failed = 0usize;
    let mut total_inserted = 0usize;
    let mut total_linked = 0usize;
    let mut total_existing = 0usize;
    let mut total_skipped_shorts = 0usize;

    for (feed_idx, feed) in feeds_to_backfill.into_iter().enumerate() {
        #[cfg(not(test))]
        if feed_idx > 0 {
            tokio::time::sleep(CLI_BACKFILL_INTER_FEED_DELAY).await;
        }
        #[cfg(test)]
        let _ = feed_idx;

        let item = backfill_single_feed_cli(service, &feed, page_limit, full, archive, json).await;
        let safe_title = sanitize_terminal_text(&item.title);
        total_inserted = total_inserted.saturating_add(item.inserted);
        total_linked = total_linked.saturating_add(item.linked);
        total_existing = total_existing.saturating_add(item.existing);
        total_skipped_shorts = total_skipped_shorts.saturating_add(item.skipped_shorts);

        if let Some(ref err_msg) = item.error {
            failed += 1;
            if !json {
                eprintln!(
                    "Backfill failed '{safe_title}' after {} page(s): {}",
                    item.pages_fetched,
                    sanitize_terminal_text(err_msg)
                );
            }
        } else {
            backfilled += 1;
            if !json {
                println!(
                    "{}",
                    format_backfill_summary_line(
                        &safe_title,
                        archive,
                        item.pages_fetched,
                        item.inserted,
                        item.linked,
                        item.existing,
                        item.skipped_shorts,
                        item.has_more,
                    )
                );
            }
        }
        results.push(item);
    }

    if json {
        let report = FeedBackfillReport {
            backfilled,
            failed,
            total_inserted,
            total_linked,
            total_existing,
            total_skipped_shorts,
            results,
        };
        println!("{}", serde_json::to_string_pretty(&report)?);
    }

    if failed > 0 {
        anyhow::bail!("{failed} feed backfill(s) failed");
    }
    Ok(())
}

async fn run_feeds_refresh_avatars(
    service: &RocheService,
    target: Option<&str>,
    force: bool,
    json: bool,
) -> anyhow::Result<()> {
    let feed_id = match target {
        Some(query) => Some(resolve_feed_target(service, query).await?.id),
        None => None,
    };

    let report = service
        .feeds()
        .refresh_avatars(feed_id.as_deref(), force, |done, total, outcome| {
            if !json {
                print_avatar_refresh_progress(done, total, outcome);
            }
        })
        .await?;

    if json {
        println!("{}", serde_json::to_string_pretty(&report)?);
    } else if report.results.is_empty() {
        println!("No feeds found.");
    } else {
        println!("{}", format_avatar_refresh_summary(&report));
    }

    if report.failed > 0 {
        anyhow::bail!("{} feed icon refresh(es) failed", report.failed);
    }
    Ok(())
}

fn print_avatar_refresh_progress(done: usize, total: usize, outcome: &FeedAvatarRefreshOutcome) {
    let safe_title = sanitize_terminal_text(&outcome.title);
    match outcome.status {
        "updated" => eprintln!("  [{done}/{total}] Updated icon: {safe_title}"),
        "already_set" => eprintln!("  [{done}/{total}] Unchanged icon: {safe_title}"),
        "not_found" => eprintln!("  [{done}/{total}] No icon found: {safe_title}"),
        _ => {
            let err_msg =
                sanitize_terminal_text(outcome.error.as_deref().unwrap_or("unknown error"));
            eprintln!("  [{done}/{total}] Failed '{safe_title}': {err_msg}");
        }
    }
}

fn format_avatar_refresh_summary(report: &FeedAvatarRefreshReport) -> String {
    let mut details = vec![
        format!("{} already set", report.already_set),
        format!("{} not found", report.not_found),
        format!("{} failed", report.failed),
    ];
    if report.skipped_non_channel > 0 {
        details.push(format!("{} non-channel skipped", report.skipped_non_channel));
    }
    format!("Updated {} feed icon(s) ({})", report.updated, details.join(", "))
}

async fn run_feeds_remove(service: &RocheService, target: &str) -> anyhow::Result<()> {
    let feed = resolve_feed_target(service, target).await?;
    service.feeds().delete(&feed.id).await?;
    let display = sanitize_terminal_text(feed.title.as_deref().unwrap_or(feed.url.as_str()));
    println!("Removed feed '{display}' [id={}]", feed.id);
    Ok(())
}

async fn resolve_feed_target(service: &RocheService, raw: &str) -> anyhow::Result<Feed> {
    let query = raw.trim();
    if query.is_empty() {
        anyhow::bail!("Feed target cannot be empty");
    }
    let feeds = service.feeds().list().await?;

    if let Some(exact_id) = feeds.iter().find(|f| f.id == query) {
        return Ok(exact_id.clone());
    }
    if let Some(exact_url) = feeds.iter().find(|f| f.url.as_str().eq_ignore_ascii_case(query)) {
        return Ok(exact_url.clone());
    }
    if let Ok(source) = FeedService::parse_source(query)
        && let Ok((_, canonical_url)) = source.into_feed_url(FeedType::Rss)
        && let Some(by_canonical) =
            feeds.iter().find(|f| f.url.as_str().eq_ignore_ascii_case(canonical_url.as_str()))
    {
        return Ok(by_canonical.clone());
    }

    let query_lower = query.to_ascii_lowercase();
    let prefix_matches: Vec<&Feed> =
        feeds.iter().filter(|f| f.id.to_ascii_lowercase().starts_with(&query_lower)).collect();
    if prefix_matches.len() == 1 {
        return Ok(prefix_matches[0].clone());
    }
    if prefix_matches.len() > 1 {
        anyhow::bail!("Feed ID prefix '{}' matches multiple feeds", sanitize_terminal_text(query));
    }

    let exact_title: Vec<&Feed> = feeds
        .iter()
        .filter(|f| f.title.as_deref().is_some_and(|t| t.trim().eq_ignore_ascii_case(query)))
        .collect();
    if exact_title.len() == 1 {
        return Ok(exact_title[0].clone());
    }
    if exact_title.len() > 1 {
        anyhow::bail!(
            "Feed title '{}' is ambiguous ({} matches); specify the feed UUID",
            sanitize_terminal_text(query),
            exact_title.len()
        );
    }

    let contains_title: Vec<&Feed> = feeds
        .iter()
        .filter(|f| {
            f.title.as_deref().is_some_and(|t| t.to_ascii_lowercase().contains(&query_lower))
        })
        .collect();
    if contains_title.len() == 1 {
        return Ok(contains_title[0].clone());
    }
    if contains_title.len() > 1 {
        anyhow::bail!(
            "Feed query '{}' matched {} feeds; specify a more exact title or UUID",
            sanitize_terminal_text(query),
            contains_title.len()
        );
    }

    anyhow::bail!("Feed '{}' not found", sanitize_terminal_text(query))
}

fn format_linked_note(linked: usize) -> String {
    if linked > 0 { format!(" (+{linked} linked)") } else { String::new() }
}

#[allow(clippy::too_many_arguments)]
fn format_backfill_summary_line(
    safe_title: &str,
    archive: bool,
    pages_fetched: usize,
    inserted: usize,
    linked: usize,
    existing: usize,
    skipped_shorts: usize,
    has_more: bool,
) -> String {
    let more_note = if has_more { " (more available)" } else { " (end of history)" };
    let archive_note = if archive { " [archived]" } else { "" };
    let linked_note = format_linked_note(linked);
    format!(
        "Backfilled '{safe_title}'{archive_note}: {pages_fetched} page(s), +{inserted} new{linked_note}, {existing} existing, {skipped_shorts} short(s) skipped{more_note}"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_format_backfill_summary_line_includes_linked_when_nonzero() {
        let with_linked = format_backfill_summary_line("My Playlist", false, 1, 2, 5, 3, 0, true);
        assert_eq!(
            with_linked,
            "Backfilled 'My Playlist': 1 page(s), +2 new (+5 linked), 3 existing, 0 short(s) skipped (more available)"
        );

        let without_linked = format_backfill_summary_line("My Channel", true, 2, 4, 0, 1, 1, false);
        assert_eq!(
            without_linked,
            "Backfilled 'My Channel' [archived]: 2 page(s), +4 new, 1 existing, 1 short(s) skipped (end of history)"
        );
    }
}
