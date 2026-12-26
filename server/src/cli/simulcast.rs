use anyhow::Result;
use roche_core::simulcast_match::FeedMatchReason;

use super::args::SimulcastCommand;
use crate::{
    config::Config,
    service::{SimulcastScanOptions, SimulcastScanReport, scan_simulcasts},
    util::terminal::sanitize_terminal_text,
};

pub(super) async fn run_simulcast_cmd(cfg: &Config, action: SimulcastCommand) -> Result<()> {
    match action {
        SimulcastCommand::Scan { dry_run, feed, json } => {
            let db = crate::RocheServer::connect_db(cfg).await?;
            let report =
                scan_simulcasts(&db, SimulcastScanOptions { dry_run, feed_id: feed }).await?;
            if json {
                println!("{}", serde_json::to_string_pretty(&report)?);
            } else {
                print_human_report(&report);
            }
            Ok(())
        }
    }
}

const fn format_reason(reason: FeedMatchReason) -> &'static str {
    match reason {
        FeedMatchReason::SiteUrlYoutubeMatch => "site_url_youtube_match",
        FeedMatchReason::ExactNormalizedTitle => "exact_normalized_title",
        FeedMatchReason::ObservedCrossLinks => "observed_cross_links",
        FeedMatchReason::SharedDomainAndTitle => "shared_domain_and_title",
        FeedMatchReason::PartialTitleOverlap => "partial_title_overlap",
    }
}

fn format_duration(duration_secs: Option<i64>) -> String {
    let Some(secs) = duration_secs.filter(|&d| d > 0) else {
        return "-".to_owned();
    };
    let hours = secs / 3600;
    let mins = (secs % 3600) / 60;
    let rem = secs % 60;
    if hours > 0 { format!("{hours}h{mins:02}m{rem:02}s") } else { format!("{mins}m{rem:02}s") }
}

fn print_human_report(report: &SimulcastScanReport) {
    let prefix = if report.dry_run { "[dry-run] " } else { "" };
    println!(
        "{prefix}Simulcast scan: {} feed(s) scanned | {} feed link(s) proposed ({} created) | {} suggestion(s) | {} entry link(s) proposed ({} created)",
        report.feeds_scanned,
        report.proposed_feed_links.len(),
        report.feed_links_created,
        report.suggested_feed_links.len(),
        report.proposed_entry_links.len(),
        report.entry_links_created,
    );

    if !report.proposed_feed_links.is_empty() {
        println!("\nAuto Feed Links ({}):", report.proposed_feed_links.len());
        for link in &report.proposed_feed_links {
            println!(
                "  - [{}] {} <-> [{}] {}  (reason={}, conf={:.2}, xlinks={})",
                link.feed_a_type.as_str(),
                sanitize_terminal_text(&link.feed_a_title),
                link.feed_b_type.as_str(),
                sanitize_terminal_text(&link.feed_b_title),
                format_reason(link.reason),
                link.confidence,
                link.observed_cross_links,
            );
        }
    }

    if !report.suggested_feed_links.is_empty() {
        println!("\nSuggested Feed Links ({}):", report.suggested_feed_links.len());
        for suggestion in &report.suggested_feed_links {
            println!(
                "  - [{}] {} <-> [{}] {}  (reason={}, conf={:.2}, xlinks={})",
                suggestion.feed_a_type.as_str(),
                sanitize_terminal_text(&suggestion.feed_a_title),
                suggestion.feed_b_type.as_str(),
                sanitize_terminal_text(&suggestion.feed_b_title),
                format_reason(suggestion.reason),
                suggestion.confidence,
                suggestion.observed_cross_links,
            );
        }
    }

    if !report.proposed_entry_links.is_empty() {
        println!("\nEntry Links ({}):", report.proposed_entry_links.len());
        for entry in &report.proposed_entry_links {
            println!(
                "  - [{} conf={:.2} {}]\n      A ({} | {}): {}\n      B ({} | {}): {}",
                entry.origin.as_str(),
                entry.confidence,
                sanitize_terminal_text(&entry.reason),
                sanitize_terminal_text(&entry.entry_a_feed_title),
                format_duration(entry.entry_a_duration),
                sanitize_terminal_text(&entry.entry_a_title),
                sanitize_terminal_text(&entry.entry_b_feed_title),
                format_duration(entry.entry_b_duration),
                sanitize_terminal_text(&entry.entry_b_title),
            );
        }
    }

    if report.dry_run {
        println!("\nDry run only — no changes were written. Re-run without --dry-run to apply.");
    }
}
