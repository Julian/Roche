use std::{collections::HashMap, fmt::Write as _};

use anyhow::Result;
use roche_core::UtcDateTime;

use super::args::RebroadcastCommand;
use crate::{
    config::Config,
    db::FeedType,
    service::{
        ProposedRebroadcastAction, RebroadcastScanOptions, RebroadcastScanReport,
        rebroadcast_scan::RebroadcastEntrySummary, scan_rebroadcasts,
    },
    util::terminal::sanitize_terminal_text,
};

pub(super) async fn run_rebroadcast_cmd(cfg: &Config, action: RebroadcastCommand) -> Result<()> {
    match action {
        RebroadcastCommand::Scan {
            dry_run,
            feed,
            all_feeds,
            min_confidence,
            no_standalone,
            limit,
            json,
        } => {
            let db = crate::RocheServer::connect_db(cfg).await?;
            let report = scan_rebroadcasts(
                &db,
                RebroadcastScanOptions {
                    dry_run,
                    feed_id: feed,
                    all_feeds,
                    min_confidence,
                    include_standalone: !no_standalone,
                },
            )
            .await?;
            if json {
                println!("{}", serde_json::to_string_pretty(&report)?);
            } else {
                print!("{}", render_human_report(&report, limit));
            }
            Ok(())
        }
    }
}

fn format_date(ts: Option<UtcDateTime>) -> String {
    ts.map_or_else(|| "unknown-date".to_owned(), UtcDateTime::to_ymd_string)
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

fn format_duration_delta(delta_secs: Option<i64>) -> String {
    let Some(delta) = delta_secs else {
        return String::new();
    };
    let sign = if delta >= 0 { "+" } else { "-" };
    let abs = delta.unsigned_abs();
    let mins = abs / 60;
    let secs = abs % 60;
    if mins > 0 {
        format!(", delta={sign}{mins}m{secs:02}s")
    } else {
        format!(", delta={sign}{secs}s")
    }
}

fn format_original_status(orig: &RebroadcastEntrySummary) -> String {
    let mut parts: Vec<&str> = Vec::new();
    if orig.is_consumed {
        if orig.is_consumed_via_simulcast {
            parts.push("consumed-via-simulcast");
        } else {
            parts.push("consumed");
        }
    } else if orig.is_dismissed {
        parts.push("dismissed");
    } else {
        parts.push("unread");
    }
    if orig.linked_simulcast_count > 0 {
        parts.push("has-simulcast");
    }
    parts.join("+")
}

struct PerFeedSummaryRow<'a> {
    feed_id: &'a str,
    feed_title: &'a str,
    feed_type: FeedType,
    matches: usize,
    standalone: usize,
}

fn render_per_feed_summary(out: &mut String, report: &RebroadcastScanReport) {
    if report.feeds_scanned <= 1 || (report.matches.is_empty() && report.standalone.is_empty()) {
        return;
    }
    let mut by_feed_id: HashMap<&str, PerFeedSummaryRow<'_>> = HashMap::new();
    for m in &report.matches {
        by_feed_id
            .entry(m.feed_id.as_str())
            .or_insert_with(|| PerFeedSummaryRow {
                feed_id: m.feed_id.as_str(),
                feed_title: m.feed_title.as_str(),
                feed_type: m.feed_type,
                matches: 0,
                standalone: 0,
            })
            .matches += 1;
    }
    for s in &report.standalone {
        by_feed_id
            .entry(s.feed_id.as_str())
            .or_insert_with(|| PerFeedSummaryRow {
                feed_id: s.feed_id.as_str(),
                feed_title: s.feed_title.as_str(),
                feed_type: s.feed_type,
                matches: 0,
                standalone: 0,
            })
            .standalone += 1;
    }

    let mut title_counts: HashMap<&str, usize> = HashMap::new();
    for row in by_feed_id.values() {
        *title_counts.entry(row.feed_title).or_insert(0) += 1;
    }

    let mut ranked: Vec<PerFeedSummaryRow<'_>> = by_feed_id.into_values().collect();
    ranked.sort_by(|a, b| {
        b.matches
            .cmp(&a.matches)
            .then_with(|| b.standalone.cmp(&a.standalone))
            .then_with(|| a.feed_title.cmp(b.feed_title))
            .then_with(|| a.feed_type.as_str().cmp(b.feed_type.as_str()))
            .then_with(|| a.feed_id.cmp(b.feed_id))
    });

    let _ = writeln!(out, "\nPer-Feed Summary ({} feed(s)):", ranked.len());
    for row in ranked {
        let duplicate_title = title_counts.get(row.feed_title).copied().unwrap_or(0) > 1;
        let label = if duplicate_title {
            format!("{} [{}]", sanitize_terminal_text(row.feed_title), row.feed_type.as_str())
        } else {
            sanitize_terminal_text(row.feed_title)
        };
        let _ =
            writeln!(out, "  - {label}: {} match(es), {} standalone", row.matches, row.standalone);
    }
}

#[allow(clippy::too_many_lines)]
fn render_human_report(report: &RebroadcastScanReport, limit: Option<usize>) -> String {
    let mut out = String::new();
    let auto_dismiss_count = report
        .matches
        .iter()
        .filter(|m| m.proposed_action == ProposedRebroadcastAction::AutoDismiss)
        .count();
    let updated_count = report
        .matches
        .iter()
        .filter(|m| m.proposed_action == ProposedRebroadcastAction::SurfaceUpdatedRebroadcast)
        .count();
    let prefer_latest_count = report
        .matches
        .iter()
        .filter(|m| m.proposed_action == ProposedRebroadcastAction::PreferLatestEdition)
        .count();
    let multi: Vec<_> = report.chains.iter().filter(|c| c.editions.len() >= 3).collect();

    let mode_tag = if report.dry_run { "[dry-run] " } else { "" };
    let _ = writeln!(
        out,
        "{mode_tag}Rebroadcast scan (min_conf={:.2}): {} feed(s) / {} entries scanned | {} match(es) across {} feed(s) ({} edition chain(s), {} with 3+ editions) | {} standalone cue(s)",
        report.min_confidence,
        report.feeds_scanned,
        report.entries_scanned,
        report.matches.len(),
        report.feeds_with_findings,
        report.chains.len(),
        multi.len(),
        report.standalone.len(),
    );
    if !report.dry_run {
        let _ = writeln!(
            out,
            "  Applied: {} link(s) created, {} updated, {} standalone cue(s), {} Up Next swapped, {} pruned",
            report.links_created,
            report.links_updated,
            report.cues_created,
            report.queue_swapped,
            report.queue_pruned,
        );
    }
    if !report.matches.is_empty() {
        let _ = writeln!(
            out,
            "  Proposed actions: auto_dismiss={auto_dismiss_count}, surface_updated={updated_count}, prefer_latest={prefer_latest_count}"
        );
    }

    render_per_feed_summary(&mut out, report);

    if limit == Some(0) {
        if !report.matches.is_empty() || !multi.is_empty() || !report.standalone.is_empty() {
            let _ = writeln!(out, "\nItem listings omitted (--limit 0).");
        }
        if report.dry_run {
            let _ = writeln!(out, "\nRead-only dry run — no database changes were made.");
        }
        return out;
    }

    if !report.matches.is_empty() {
        let shown = limit.map_or(report.matches.len(), |cap| cap.min(report.matches.len()));
        if shown < report.matches.len() {
            let _ = writeln!(
                out,
                "\nMatched Rebroadcasts (showing {shown} of {}):",
                report.matches.len()
            );
        } else {
            let _ = writeln!(out, "\nMatched Rebroadcasts ({}):", report.matches.len());
        }
        for m in report.matches.iter().take(shown) {
            let update_tag = if m.has_updates {
                format!(" UPDATED({})", sanitize_terminal_text(&m.update_reasons.join(", ")))
            } else {
                String::new()
            };
            let air_hint =
                m.original_air_hint.map_or_default(|h| format!(" air_hint={}", h.format_short()));
            let _ = writeln!(
                out,
                "  - [{} conf={:.2} action={} {}d{}{}{}]\n      Feed: {} ({})\n      NEW  ({} | {}): {}\n      ORIG ({} | {} | {}): {}",
                m.tier.as_str(),
                m.confidence,
                m.proposed_action.as_str(),
                m.days_apart,
                format_duration_delta(m.duration_delta_secs),
                air_hint,
                update_tag,
                sanitize_terminal_text(&m.feed_title),
                sanitize_terminal_text(&m.reasons.join("+")),
                format_date(m.rebroadcast.published_at),
                format_duration(m.rebroadcast.duration),
                sanitize_terminal_text(&m.rebroadcast.title),
                format_date(m.original.published_at),
                format_duration(m.original.duration),
                format_original_status(&m.original),
                sanitize_terminal_text(&m.original.title),
            );
        }
    }

    if !multi.is_empty() {
        let shown_chains = limit.map_or(multi.len(), |cap| cap.min(multi.len()));
        if shown_chains < multi.len() {
            let _ = writeln!(
                out,
                "\nMulti-Edition Chains (3+ releases, showing {shown_chains} of {}):",
                multi.len()
            );
        } else {
            let _ = writeln!(out, "\nMulti-Edition Chains (3+ releases, {}):", multi.len());
        }
        for chain in multi.into_iter().take(shown_chains) {
            let updated_flag = if chain.has_updates { " [has_updates]" } else { "" };
            let _ = writeln!(
                out,
                "  - {} ({} editions{updated_flag}, canonical_latest={}):",
                sanitize_terminal_text(&chain.feed_title),
                chain.editions.len(),
                sanitize_terminal_text(&chain.canonical_latest_id),
            );
            for (idx, ed) in chain.editions.iter().enumerate() {
                let marker = if ed.id == chain.canonical_latest_id { " [LATEST]" } else { "" };
                let _ = writeln!(
                    out,
                    "      {}. ({} | {}){} {}",
                    idx + 1,
                    format_date(ed.published_at),
                    format_duration(ed.duration),
                    marker,
                    sanitize_terminal_text(&ed.title),
                );
            }
        }
    }

    if !report.standalone.is_empty() {
        let shown_solo =
            limit.map_or(report.standalone.len(), |cap| cap.min(report.standalone.len()));
        if shown_solo < report.standalone.len() {
            let _ = writeln!(
                out,
                "\nStandalone Rebroadcast Cues (original not in DB, showing {shown_solo} of {}):",
                report.standalone.len()
            );
        } else {
            let _ = writeln!(
                out,
                "\nStandalone Rebroadcast Cues (original not in DB, {}):",
                report.standalone.len()
            );
        }
        for s in report.standalone.iter().take(shown_solo) {
            let air_hint =
                s.original_air_hint.map_or_default(|h| format!(" air_hint={}", h.format_short()));
            let update_tag = if s.has_updates {
                format!(" UPDATED({})", sanitize_terminal_text(&s.update_reasons.join(", ")))
            } else {
                String::new()
            };
            let _ = writeln!(
                out,
                "  - [{} | {} | {}]{}{}\n      {}  (cues={})",
                sanitize_terminal_text(&s.feed_title),
                format_date(s.entry.published_at),
                format_duration(s.entry.duration),
                air_hint,
                update_tag,
                sanitize_terminal_text(&s.entry.title),
                sanitize_terminal_text(&s.cues.join(", ")),
            );
        }
    }

    if report.dry_run {
        let _ = writeln!(out, "\nRead-only dry run — no database changes were made.");
    }
    out
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use roche_core::rebroadcast_match::RebroadcastTier;

    use super::*;
    use crate::service::rebroadcast_scan::{
        DiscoveredRebroadcastMatchView, RebroadcastEditionChainView, StandaloneRebroadcastView,
    };

    fn entry_summary(id: &str, title: &str, ts: &str) -> RebroadcastEntrySummary {
        RebroadcastEntrySummary {
            id: id.to_owned(),
            title: title.to_owned(),
            published_at: Some(UtcDateTime::parse_rfc3339(ts).unwrap()),
            duration: Some(1_800),
            inbox_state: None,
            is_consumed: false,
            is_consumed_via_simulcast: false,
            is_dismissed: false,
            linked_simulcast_count: 0,
        }
    }

    fn sample_report() -> RebroadcastScanReport {
        let pod_orig = entry_summary("p1", "Quantum Mechanics", "2022-01-10T12:00:00Z");
        let pod_mid = entry_summary("p2", "Encore: Quantum Mechanics", "2024-01-10T12:00:00Z");
        let pod_new =
            entry_summary("p3\u{1b}[31m", "Classic: Quantum Mechanics", "2026-01-10T12:00:00Z");
        let yt_solo = entry_summary("y1", "From the Vault: Ancient Stars", "2026-02-01T12:00:00Z");

        RebroadcastScanReport {
            dry_run: true,
            min_confidence: 0.80,
            feeds_scanned: 2,
            entries_scanned: 10,
            feeds_with_findings: 2,
            links_created: 0,
            links_updated: 0,
            cues_created: 0,
            queue_swapped: 0,
            queue_pruned: 0,
            matches: vec![DiscoveredRebroadcastMatchView {
                feed_id: "feed-pod".to_owned(),
                feed_title: "Curious Minds".to_owned(),
                feed_type: FeedType::Podcast,
                rebroadcast: pod_new.clone(),
                original: pod_orig.clone(),
                root_original_id: pod_orig.id.clone(),
                canonical_latest_id: pod_new.id.clone(),
                tier: RebroadcastTier::TitleAndStructure,
                confidence: 0.96,
                reasons: vec!["exact_core_title".to_owned(), "rebroadcast_cue".to_owned()],
                has_updates: false,
                update_reasons: Vec::new(),
                days_apart: 1_461,
                duration_delta_secs: Some(0),
                original_air_hint: None,
                proposed_action: ProposedRebroadcastAction::PreferLatestEdition,
            }],
            chains: vec![RebroadcastEditionChainView {
                feed_id: "feed-pod".to_owned(),
                feed_title: "Curious Minds".to_owned(),
                root_original_id: pod_orig.id.clone(),
                canonical_latest_id: pod_new.id.clone(),
                has_updates: false,
                editions: vec![pod_orig, pod_mid, pod_new],
            }],
            standalone: vec![StandaloneRebroadcastView {
                feed_id: "feed-yt".to_owned(),
                feed_title: "Curious Minds".to_owned(),
                feed_type: FeedType::Youtube,
                entry: yt_solo,
                cues: vec!["title_prefix:From the Vault".to_owned()],
                has_updates: false,
                update_reasons: Vec::new(),
                original_air_hint: None,
            }],
        }
    }

    #[test]
    fn format_date_handles_normal_none_and_negative_bce_years() {
        assert_eq!(format_date(None), "unknown-date");
        assert_eq!(
            format_date(Some(UtcDateTime::parse_rfc3339("2025-07-04T15:30:00Z").unwrap())),
            "2025-07-04"
        );
        // Pre-epoch / BCE timestamp must not lose its day via `[..10]` byte slicing.
        let bce = UtcDateTime::from_unix_secs(-62_167_219_200).unwrap();
        let formatted = format_date(Some(bce));
        assert_eq!(formatted, bce.to_ymd_string());
        assert!(formatted.ends_with("-01-01"), "unexpected BCE format: {formatted}");
    }

    #[test]
    fn render_human_report_disambiguates_duplicate_feed_titles_and_sanitizes_ids() {
        let report = sample_report();
        let rendered = render_human_report(&report, None);

        assert!(rendered.contains("Per-Feed Summary (2 feed(s)):"));
        assert!(rendered.contains("Curious Minds [podcast]: 1 match(es), 0 standalone"));
        assert!(rendered.contains("Curious Minds [youtube]: 0 match(es), 1 standalone"));
        assert!(rendered.contains("Multi-Edition Chains (3+ releases, 1):"));
        assert!(!rendered.contains("showing 1 of 1"));
        assert!(!rendered.contains('\u{1b}'));
        assert!(rendered.contains("canonical_latest=p3"));
    }

    #[test]
    fn render_human_report_limit_zero_omits_empty_item_sections() {
        let report = sample_report();
        let rendered = render_human_report(&report, Some(0));

        assert!(rendered.contains("Per-Feed Summary (2 feed(s)):"));
        assert!(rendered.contains("Item listings omitted (--limit 0)."));
        assert!(!rendered.contains("Matched Rebroadcasts ("));
        assert!(!rendered.contains("Multi-Edition Chains ("));
        assert!(!rendered.contains("Standalone Rebroadcast Cues ("));
    }
}
