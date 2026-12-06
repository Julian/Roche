use std::path::Path;

use serde::Serialize;
use tokio::io::AsyncReadExt as _;

use super::args::FeedCommand;
use crate::{
    config::{Config, NetworkMode},
    db::Feed,
    domain::FeedType,
    service::{AppError, FeedService, RocheService},
    util::terminal::sanitize_terminal_text,
};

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

pub(super) async fn run_feeds_cmd(cfg: &Config, action: Option<FeedCommand>) -> anyhow::Result<()> {
    let action =
        action.unwrap_or(FeedCommand::List { feed_type: None, active_only: false, json: false });

    match &action {
        FeedCommand::Add { poll: true, .. } | FeedCommand::Update { poll: true, .. } => {
            crate::ensure_online_cli_action(cfg.server.network_mode, "--poll")?;
        }
        FeedCommand::Refresh { .. } => {
            crate::ensure_online_cli_action(cfg.server.network_mode, "feeds refresh")?;
        }
        _ => {}
    }

    let service = crate::RocheServer::connect_service(cfg).await?;
    run_feeds_action_with_service(&service, cfg.server.network_mode, action).await
}

pub(super) async fn run_feeds_action_with_service(
    service: &RocheService,
    network_mode: NetworkMode,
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
            poll,
            json,
        } => {
            if poll {
                crate::ensure_online_cli_action(network_mode, "--poll")?;
            }
            let collected = collect_feed_sources(sources, file.as_deref()).await?;
            run_feeds_add(
                service,
                collected,
                feed_type.map(FeedType::from),
                title.as_deref(),
                description.as_deref(),
                include_shorts,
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
            poll,
            json,
        } => {
            if poll {
                crate::ensure_online_cli_action(network_mode, "--poll")?;
            }
            let is_active = if active {
                Some(true)
            } else if pause {
                Some(false)
            } else {
                None
            };
            let shorts_patch = if include_shorts {
                Some(true)
            } else if no_include_shorts {
                Some(false)
            } else {
                None
            };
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
                    poll,
                    json,
                },
            )
            .await
        }
        FeedCommand::Refresh { target, all, json } => {
            crate::ensure_online_cli_action(network_mode, "feeds refresh")?;
            run_feeds_refresh(service, target.as_deref(), all, json).await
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
        let status = if feed.is_active { "active" } else { "paused" };
        let shorts = if feed.feed_type == FeedType::Youtube {
            if feed.include_shorts { "\tshorts=on" } else { "\tshorts=off" }
        } else {
            ""
        };
        println!(
            "{}\t[{}]\t{status}\tunread={}{shorts}\t{title}\t{url}",
            feed.id,
            feed_type_label(feed.feed_type),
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
        .create(opts.requested_type, parsed, opts.title, opts.description, opts.include_shorts)
        .await
    {
        Ok(feed) => {
            if !opts.json {
                let display =
                    sanitize_terminal_text(feed.title.as_deref().unwrap_or(feed.url.as_str()));
                let safe_url = sanitize_terminal_text(feed.url.as_str());
                let shorts_note = if feed.feed_type == FeedType::Youtube && feed.include_shorts {
                    " [shorts: on]"
                } else {
                    ""
                };
                println!(
                    "Subscribed [{}]{shorts_note}: {display} ({safe_url}) [id={}]",
                    feed_type_label(feed.feed_type),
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

#[allow(clippy::too_many_arguments)]
async fn run_feeds_add(
    service: &RocheService,
    sources: Vec<String>,
    feed_type: Option<FeedType>,
    title: Option<&str>,
    description: Option<&str>,
    include_shorts: bool,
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
    {
        anyhow::bail!(
            "Specify at least one field to update (--url, --title, --type, --poll-interval, --active/--pause, or --include-shorts/--no-include-shorts)"
        );
    }

    let existing = resolve_feed_target(service, target).await?;
    let updated = service
        .feeds()
        .update(
            &existing.id,
            params.title,
            params.poll_interval,
            params.is_active,
            params.feed_type,
            params.url,
            params.include_shorts,
        )
        .await?;

    if params.poll {
        if updated.is_active {
            service.feeds().refresh(&updated.id).await?;
        } else if !params.json {
            eprintln!("Skipping --poll because feed '{}' is paused.", updated.id);
        }
    }

    if params.json {
        println!("{}", serde_json::to_string_pretty(&updated)?);
    } else {
        let display =
            sanitize_terminal_text(updated.title.as_deref().unwrap_or(updated.url.as_str()));
        let status = if updated.is_active { "active" } else { "paused" };
        let shorts = if updated.feed_type == FeedType::Youtube {
            if updated.include_shorts { ", shorts=on" } else { ", shorts=off" }
        } else {
            ""
        };
        println!(
            "Updated [{}] ({status}{shorts}): {display} ({}) [id={}]",
            feed_type_label(updated.feed_type),
            sanitize_terminal_text(updated.url.as_str()),
            updated.id
        );
    }
    Ok(())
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

const fn feed_type_label(ft: FeedType) -> &'static str {
    match ft {
        FeedType::Rss => "rss",
        FeedType::Podcast => "podcast",
        FeedType::Youtube => "youtube",
        FeedType::Arxiv => "arxiv",
    }
}
