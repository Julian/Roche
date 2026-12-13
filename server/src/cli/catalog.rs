use std::{
    fmt::Write as _,
    path::{Path, PathBuf},
};

use tokio::io::AsyncReadExt as _;

use super::{
    args::{CatalogCommand, MediaEntryArgs, RankArgs},
    rank::run_rank_cmd,
};
use crate::{
    config::Config,
    db::{CatalogBatchInput, Db, DiaryKindFilter},
    domain::ConsumptionStatus,
    service::{
        CatalogService, SongDedupGroupOutcome, SongDedupMemberSummary, SongDedupProgress,
        SongDeduplicationOptions, SongDeduplicationReport, SongMatchReason,
    },
    util::terminal::sanitize_terminal_text,
};

async fn read_input_to_string(file: &Path) -> anyhow::Result<String> {
    if file.as_os_str() == "-" {
        let mut buf = String::new();
        tokio::io::stdin().read_to_string(&mut buf).await?;
        Ok(buf)
    } else {
        Ok(tokio::fs::read_to_string(file).await?)
    }
}

pub(super) async fn run_catalog_cmd(cfg: &Config, action: CatalogCommand) -> anyhow::Result<()> {
    match action {
        CatalogCommand::Apply { file, ndjson, dry_run, json } => {
            let db = crate::RocheServer::connect_db(cfg).await?;
            run_catalog_apply_cmd(&db, &file, ndjson, dry_run, json).await
        }
        CatalogCommand::ImportDocs {
            file,
            base_dir,
            enrich,
            no_reflow,
            concurrency,
            dry_run,
            json,
        } => {
            let raw = read_input_to_string(&file).await?;
            let manifest: crate::import_docs::LocalDocsImportManifest = serde_json::from_str(&raw)?;
            let resolved_base_dir = resolve_import_docs_base_dir(&file, base_dir, &manifest);
            let opts = crate::import_docs::LocalDocsImportOptions {
                base_dir_override: resolved_base_dir,
                enrich,
                reflow_pdfs: !no_reflow,
                concurrency,
                dry_run,
            };
            let report = crate::RocheServer::import_local_documents(cfg, &manifest, &opts).await?;
            print_import_docs_report(&report, enrich, json)
        }
        CatalogCommand::DeduplicateSongs { dry_run, offline, limit, offset, json } => {
            let db = crate::RocheServer::connect_db(cfg).await?;
            let opts = SongDeduplicationOptions { dry_run, offline, limit, offset };
            let mut on_progress = |progress: SongDedupProgress| {
                if !json
                    && let Some(line) = format_song_dedup_progress_line(&progress, dry_run, offline)
                {
                    eprintln!("{line}");
                }
            };
            let report =
                CatalogService::new(&db).deduplicate_songs(&opts, &mut on_progress).await?;
            print_song_dedup_report(&report, json)
        }
    }
}

fn print_batch_counters(
    collections: usize,
    entries: usize,
    logs: usize,
    comparisons: usize,
    generators: usize,
) {
    println!("  Collections processed: {collections}");
    println!("  Entries processed:     {entries}");
    println!("  Consumption logs:      {logs}");
    println!("  Comparisons recorded:  {comparisons}");
    println!("  Generators updated:    {generators}");
}

pub(super) async fn run_catalog_apply_cmd(
    db: &Db,
    file: &Path,
    ndjson: bool,
    dry_run_flag: bool,
    json: bool,
) -> anyhow::Result<()> {
    let catalog = db.catalog();
    if ndjson {
        let mut on_batch = |batch_num: usize, _: &crate::db::CatalogBatchResult| {
            if !json && batch_num.is_multiple_of(10) {
                eprintln!("Processed {batch_num} catalog batches...");
            }
        };
        let result = if file.as_os_str() == "-" {
            let reader = tokio::io::BufReader::new(tokio::io::stdin());
            catalog.apply_batch_ndjson(reader, dry_run_flag, &mut on_batch).await?
        } else {
            let opened = tokio::fs::File::open(file).await?;
            let reader = tokio::io::BufReader::new(opened);
            catalog.apply_batch_ndjson(reader, dry_run_flag, &mut on_batch).await?
        };
        if json {
            println!("{}", serde_json::to_string(&result)?);
        } else {
            let suffix = if result.dry_run { " (dry run — rolled back)" } else { "" };
            println!("Applied {} catalog batch(es){suffix}:", result.batches_processed);
            print_batch_counters(
                result.collections_processed,
                result.entries_processed,
                result.logs_recorded,
                result.comparisons_recorded,
                result.generators_updated,
            );
        }
        return Ok(());
    }

    let raw = read_input_to_string(file).await?;
    let mut batch: CatalogBatchInput = serde_json::from_str(&raw)?;
    if dry_run_flag {
        batch.dry_run = true;
    }
    let result = catalog.apply_batch(&batch).await?;
    if json {
        println!("{}", serde_json::to_string(&result)?);
    } else {
        let suffix = if result.dry_run { " (dry run — rolled back)" } else { "" };
        println!("Applied catalog batch{suffix}:");
        print_batch_counters(
            result.collections_processed,
            result.entries_processed,
            result.logs_recorded,
            result.comparisons_recorded,
            result.generators_updated,
        );
    }
    Ok(())
}

fn resolve_import_docs_base_dir(
    file: &Path,
    base_dir: Option<PathBuf>,
    manifest: &crate::import_docs::LocalDocsImportManifest,
) -> Option<PathBuf> {
    base_dir.or_else(|| {
        if file.as_os_str() == "-" {
            return None;
        }
        let manifest_dir = file.parent().filter(|p| !p.as_os_str().is_empty());
        match manifest.base_dir.as_deref() {
            Some(base) if !base.as_os_str().is_empty() && base.is_relative() => {
                Some(manifest_dir.map_or_else(|| base.to_path_buf(), |dir| dir.join(base)))
            }
            Some(base) if !base.as_os_str().is_empty() => None,
            _ => manifest_dir.map(PathBuf::from),
        }
    })
}

fn print_import_docs_report(
    report: &crate::import_docs::LocalDocsImportReport,
    enrich: bool,
    json: bool,
) -> anyhow::Result<()> {
    if json {
        println!("{}", serde_json::to_string_pretty(report)?);
    } else {
        let suffix = if report.dry_run { " (dry run — rolled back)" } else { "" };
        println!("Imported local documents{suffix}:");
        println!("  Collections processed: {}", report.collections_processed);
        println!(
            "  Documents total:       {} ({} created, {} updated)",
            report.documents_total, report.entries_created, report.entries_updated
        );
        println!(
            "  PDFs stored/reused:    {} stored, {} reused",
            report.pdf_media_stored, report.pdf_media_reused
        );
        println!("  Reader HTML populated: {}", report.reflowed_html_count);
        let id_label = if enrich { "Identifiers verified:" } else { "Identifiers detected:" };
        println!(
            "  {id_label:<22} {} DOI, {} arXiv",
            report.dois_detected, report.arxiv_ids_detected
        );
        println!("  Added to Want to Read: {}", report.added_to_want_to_read);
    }
    Ok(())
}

fn format_song_dedup_progress_line(
    progress: &SongDedupProgress,
    dry_run: bool,
    offline: bool,
) -> Option<String> {
    if progress.groups_done == 0 {
        let mode_suffix = match (dry_run, offline) {
            (true, true) => " (dry run, offline)",
            (true, false) => " (dry run)",
            (false, true) => " (offline)",
            (false, false) => "",
        };
        let offset_note = if progress.offset > 0 {
            format!(" (offset {})", progress.offset)
        } else {
            String::new()
        };
        let ellipsis = if progress.groups_total > 0 { "..." } else { "" };
        let line = if progress.groups_total < progress.groups_found || progress.offset > 0 {
            if progress.groups_total > 0 {
                format!(
                    "Scanned {} songs -> processing {} of {} candidate duplicate group(s){offset_note}{mode_suffix}{ellipsis}",
                    progress.songs_scanned, progress.groups_total, progress.groups_found
                )
            } else {
                format!(
                    "Scanned {} songs -> 0 of {} candidate duplicate group(s){offset_note}{mode_suffix}",
                    progress.songs_scanned, progress.groups_found
                )
            }
        } else {
            format!(
                "Scanned {} songs -> {} candidate duplicate group(s){mode_suffix}{ellipsis}",
                progress.songs_scanned, progress.groups_total
            )
        };
        return Some(line);
    }

    let label = progress.current_label.as_deref()?;
    let outcome_suffix = match &progress.outcome {
        Some(SongDedupGroupOutcome::Merged {
            reasons,
            groups_merged,
            duplicates_folded,
            unresolved_remaining,
        }) => {
            let verb = if dry_run { "would merge" } else { "merged" };
            let reason_str = reasons.iter().map(|r| r.as_str()).collect::<Vec<_>>().join(" + ");
            let action = if *groups_merged > 1 {
                format!("{verb} {groups_merged} groups")
            } else {
                verb.to_owned()
            };
            let rem = if *unresolved_remaining > 0 {
                format!("; {unresolved_remaining} unresolved")
            } else {
                String::new()
            };
            format!(" -> {action} ({reason_str}, {duplicates_folded} folded{rem})")
        }
        Some(SongDedupGroupOutcome::DistinctVersions) => " -> distinct versions".to_owned(),
        Some(SongDedupGroupOutcome::AlreadyMerged) => {
            if dry_run { " -> already planned" } else { " -> already merged" }.to_owned()
        }
        Some(SongDedupGroupOutcome::Unresolved) => " -> unresolved".to_owned(),
        None => String::new(),
    };
    Some(format!(
        "  [{}/{}] {}{outcome_suffix}",
        progress.groups_done,
        progress.groups_total,
        sanitize_terminal_text(label)
    ))
}

fn format_song_dedup_member(member: &SongDedupMemberSummary) -> String {
    let artists = if member.artists.is_empty() {
        String::new()
    } else {
        format!("{} — ", sanitize_terminal_text(&member.artists.join(", ")))
    };
    let year = member.release_year.map_or_else(String::new, |y| format!(" ({y})"));
    let duration = member.duration_ms.map_or_else(String::new, |ms| {
        let total_secs = ms / 1000;
        format!(" [{}:{:02}]", total_secs / 60, total_secs % 60)
    });
    let spotify = if member.spotify_uris.is_empty() {
        String::new()
    } else {
        format!(" ({})", sanitize_terminal_text(&member.spotify_uris.join(", ")))
    };
    format!("{artists}{}{year}{duration}{spotify}", sanitize_terminal_text(&member.title))
}

fn append_merged_groups(out: &mut String, report: &SongDeduplicationReport) {
    if report.merged_groups.is_empty() {
        return;
    }
    let _ = writeln!(out);
    for group in &report.merged_groups {
        let proof = match (&group.canonical_mbid, group.shared_isrcs.first()) {
            (Some(mbid), _) => format!("{} mbid={mbid}", group.match_reason.as_str()),
            (None, Some(isrc)) => format!("{} isrc={isrc}", group.match_reason.as_str()),
            (None, None) => match group.survivor.duration_ms {
                Some(ms) if group.match_reason == SongMatchReason::ExactTitleDuration => {
                    format!("{} {ms}ms", group.match_reason.as_str())
                }
                _ => group.match_reason.as_str().to_owned(),
            },
        };
        let _ = writeln!(out, "[{}]", sanitize_terminal_text(&proof));
        let _ = writeln!(out, "  Keep:  {}", format_song_dedup_member(&group.survivor));
        for dup in &group.duplicates {
            let _ = writeln!(out, "  Merge: {}", format_song_dedup_member(dup));
        }
        if let Some(ref sp_uri) = group.preferred_spotify_uri {
            let most_played =
                if group.survivor.spotify_uris.first().is_some_and(|first| first != sp_uri) {
                    " (most played)"
                } else {
                    ""
                };
            let _ = writeln!(out, "  Play:  {}{most_played}", sanitize_terminal_text(sp_uri));
        }
    }
}

fn append_unresolved_groups(out: &mut String, report: &SongDeduplicationReport) {
    if report.unresolved_groups.is_empty() {
        return;
    }
    let _ = writeln!(out);
    let skipped_header = if report.offline {
        "without stored canonical MusicBrainz/ISRC confirmation"
    } else {
        "without canonical MusicBrainz/ISRC or exact title+duration confirmation"
    };
    let _ = writeln!(
        out,
        "Skipped {} candidate group(s) {skipped_header}:",
        report.unresolved_groups.len()
    );
    for group in report.unresolved_groups.iter().take(20) {
        let names: Vec<String> = group.members.iter().map(format_song_dedup_member).collect();
        let _ = writeln!(out, "  - {}", names.join(" | "));
    }
    if report.unresolved_groups.len() > 20 {
        let _ = writeln!(
            out,
            "  ... and {} more (use --json to inspect all)",
            report.unresolved_groups.len() - 20
        );
    }
}

fn format_song_dedup_report(report: &SongDeduplicationReport) -> String {
    let suffix = match (report.dry_run, report.offline) {
        (true, true) => " (dry run, offline — no changes written)",
        (true, false) => " (dry run — no changes written)",
        (false, true) => " (offline)",
        (false, false) => "",
    };
    let offset_note =
        if report.offset > 0 { format!(" (offset {})", report.offset) } else { String::new() };
    let groups_label = if report.dry_run { "Groups to merge:" } else { "Groups merged:" };
    let folded_label =
        if report.dry_run { "Duplicate songs to fold:" } else { "Duplicate songs folded:" };
    let id_label =
        if report.dry_run { "Canonical IDs to persist:" } else { "Canonical IDs persisted:" };
    let meta_label =
        if report.dry_run { "Song metadata to backfill:" } else { "Song metadata backfilled:" };

    let mut out = String::new();
    let _ = writeln!(out, "Deduplicated catalog songs{suffix}:");
    let _ = writeln!(out, "  {:<29}{}", "Songs scanned:", report.songs_scanned);
    let _ = writeln!(
        out,
        "  {:<29}{} / {}{offset_note}",
        "Candidate groups processed:",
        report.candidate_groups_processed,
        report.candidate_groups_found
    );
    let _ = writeln!(out, "  {groups_label:<29}{}", report.groups_merged);
    let _ = writeln!(out, "  {folded_label:<29}{}", report.duplicates_folded);
    let _ = writeln!(out, "  {id_label:<29}{}", report.identifiers_persisted);
    if report.metadata_updated > 0 {
        let _ = writeln!(out, "  {meta_label:<29}{}", report.metadata_updated);
    }
    let _ = writeln!(
        out,
        "  {:<29}{}",
        "Unresolved candidate groups:", report.unresolved_candidate_groups
    );
    if report.lookup_errors > 0 {
        let _ = writeln!(
            out,
            "  Warning: {} upstream Deezer/MusicBrainz lookup(s) failed after retries; re-run later to retry affected groups.",
            report.lookup_errors
        );
    }

    append_merged_groups(&mut out, report);
    append_unresolved_groups(&mut out, report);
    out
}

fn print_song_dedup_report(report: &SongDeduplicationReport, json: bool) -> anyhow::Result<()> {
    if json {
        println!("{}", serde_json::to_string_pretty(report)?);
    } else {
        print!("{}", format_song_dedup_report(report));
    }
    Ok(())
}

pub(super) async fn run_lists_cmd(
    db: &Db,
    include_want: bool,
    include_system: bool,
) -> anyhow::Result<()> {
    let collections = db.catalog().list_collections(include_want, include_system).await?;
    if collections.is_empty() {
        println!("No collections found.");
        return Ok(());
    }
    for col in collections {
        let slug = col.slug.as_deref().unwrap_or(col.id.as_str());
        let kind_label = if col.is_dynamic() { "dynamic" } else { "manual" };
        println!(
            "{:<22} {:<24} items={:<4} comparisons={:<4} ({kind_label})",
            sanitize_terminal_text(slug),
            sanitize_terminal_text(&col.title),
            col.member_count,
            col.comparison_count,
        );
    }
    Ok(())
}

pub(super) async fn run_show_cmd(db: &Db, target: &str, want: bool) -> anyhow::Result<()> {
    let view = CatalogService::new(db).get_ranked_collection(target, want).await?;
    if view.rows.is_empty() {
        println!("{} is empty.", sanitize_terminal_text(&view.collection.title));
        return Ok(());
    }
    for row in &view.rows {
        let tier_prefix = row.tier.map_or_else(String::new, |t| format!("[{t}] "));
        let creators = if row.entry.creators.is_empty() {
            String::new()
        } else {
            format!("{} — ", sanitize_terminal_text(&row.entry.creators.join(", ")))
        };
        let year = row.entry.release_year.map_or_else(String::new, |y| format!(" ({y})"));
        println!(
            "{:3}. {tier_prefix}{creators}{}{year}  score={:+.2} sd={:.2}",
            row.rank,
            sanitize_terminal_text(&row.entry.title),
            row.score.mean,
            row.score.variance.sqrt()
        );
    }
    Ok(())
}

pub(super) async fn run_diary_cmd(
    db: &Db,
    year: Option<i32>,
    status_raw: Option<&str>,
    kind_raw: Option<&str>,
    limit: usize,
) -> anyhow::Result<()> {
    let status = match status_raw.map(str::trim).filter(|s| !s.is_empty()) {
        Some("consumed") => Some(ConsumptionStatus::Consumed),
        Some("started") => Some(ConsumptionStatus::Started),
        Some("abandoned") => Some(ConsumptionStatus::Abandoned),
        Some(other) => {
            anyhow::bail!("Unknown status '{other}'; expected consumed, started, or abandoned")
        }
        None => None,
    };
    let kind_filter = DiaryKindFilter::parse_optional(kind_raw)?;
    let entries = db
        .catalog()
        .list_diary(crate::db::DiaryQuery { year, status, kind_filter, limit, offset: 0 })
        .await?;
    if entries.is_empty() {
        println!("No diary entries found.");
        return Ok(());
    }
    let mut current_month = String::new();
    for item in entries {
        let month_label = item.ts.format("%B %Y").to_string();
        if month_label != current_month {
            if !current_month.is_empty() {
                println!();
            }
            println!("=== {month_label} ===");
            current_month = month_label;
        }
        let date_str = item.ts.format("%Y-%m-%d").to_string();
        let creators = if item.entry.creators.is_empty() {
            String::new()
        } else {
            format!("{} — ", sanitize_terminal_text(&item.entry.creators.join(", ")))
        };
        let notes_suffix = item
            .notes
            .as_deref()
            .map_or_else(String::new, |n| format!("  \"{}\"", sanitize_terminal_text(n)));
        println!(
            "  {date_str}  [{:<9}]  {:<10} {creators}{}{notes_suffix}",
            item.status.as_str(),
            item.entry.kind.as_str(),
            sanitize_terminal_text(&item.entry.title)
        );
    }
    Ok(())
}

pub(super) async fn run_log_entry_cmd(
    db: &Db,
    args: &MediaEntryArgs,
    status: ConsumptionStatus,
    rank_after: bool,
) -> anyhow::Result<()> {
    let catalog = CatalogService::new(db);
    let input = args.to_upsert_input()?;
    let logged = catalog
        .log_entry_resolved_or_upsert(None, Some(&input), status, args.notes.as_deref(), None)
        .await?;
    println!(
        "Logged {} '{}' ({})",
        logged.status.as_str(),
        sanitize_terminal_text(&logged.entry.title),
        logged.entry.kind.as_str()
    );

    if rank_after && status == ConsumptionStatus::Consumed {
        if let Some(list_slug) = catalog.rank_target_after_consumption(&logged.entry).await? {
            let focus_args = RankArgs {
                target: list_slug,
                want: false,
                max_k: 5,
                max_iters: 25,
                focus: Some(logged.entry.id.clone()),
                recent: None,
                by: None,
                from: None,
            };
            run_rank_cmd(db, &focus_args).await?;
        } else if logged.entry.kind.default_list_slug().is_some() {
            println!(
                "Ranked #1 in {} (log at least 2 items to compare).",
                logged.entry.kind.display_label()
            );
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;
    use crate::{
        db::{EntryIdentifier, UpsertEntryInput},
        domain::EntryKind,
    };

    async fn seed_report_fixture() -> SongDeduplicationReport {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let insert = |title: &str, year: i32, duration_ms: u64, sp: &str| {
            let title = title.to_owned();
            let sp = sp.to_owned();
            let db = &db;
            async move {
                db.catalog()
                    .upsert_entry(&UpsertEntryInput {
                        kind: Some(EntryKind::Song),
                        title,
                        creators: vec!["Fleetwood Mac".to_owned()],
                        release_year: Some(year),
                        identifiers: vec![EntryIdentifier {
                            scheme: "spotify".to_owned(),
                            value: sp,
                        }],
                        metadata: Some(json!({ "duration_ms": duration_ms })),
                        ..Default::default()
                    })
                    .await
                    .expect("insert song")
                    .id
            }
        };

        // Group 1: duplicate has more plays -> Play line gets "(most played)"
        let s1 = insert("Dreams", 1977, 257_000, "spotify:track:orig").await;
        let s2 = insert("Dreams - Remaster", 2004, 257_200, "spotify:track:dup_hot").await;
        for sec in 1..=2 {
            let ts = chrono::DateTime::from_timestamp(1_700_000_000 + sec, 0);
            db.catalog()
                .log_consumption(&s2, ConsumptionStatus::Consumed, None, ts)
                .await
                .expect("log play");
        }
        // Group 2: survivor's own URI is preferred -> no "(most played)"
        let s3 = insert("Landslide", 1975, 199_000, "spotify:track:same").await;
        let s4 = insert("Landslide - Remaster", 2004, 199_200, "spotify:track:other").await;
        // Group 3: unresolved pair
        insert("Gold Dust Woman", 1977, 291_000, "spotify:track:u1").await;
        insert("Gold Dust Woman", 1977, 291_500, "spotify:track:u2").await;

        for (val, eid) in [
            ("USWB10400046", &s1),
            ("us-wb1-04-00046", &s2),
            ("USWB10400047", &s3),
            ("us-wb1-04-00047", &s4),
        ] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }

        CatalogService::new(&db)
            .deduplicate_songs(
                &SongDeduplicationOptions { dry_run: true, offline: true, ..Default::default() },
                &mut |_| {},
            )
            .await
            .expect("dedup fixture")
    }

    #[test]
    fn progress_line_formats_initial_banners_for_normal_zero_batched_and_modes() {
        let normal = SongDedupProgress {
            songs_scanned: 24,
            groups_found: 12,
            offset: 0,
            groups_total: 12,
            groups_done: 0,
            current_label: None,
            outcome: None,
        };
        assert_eq!(
            format_song_dedup_progress_line(&normal, false, false).as_deref(),
            Some("Scanned 24 songs -> 12 candidate duplicate group(s)...")
        );
        assert_eq!(
            format_song_dedup_progress_line(&normal, true, true).as_deref(),
            Some("Scanned 24 songs -> 12 candidate duplicate group(s) (dry run, offline)...")
        );

        let zero = SongDedupProgress {
            songs_scanned: 24,
            groups_found: 0,
            offset: 0,
            groups_total: 0,
            groups_done: 0,
            current_label: None,
            outcome: None,
        };
        assert_eq!(
            format_song_dedup_progress_line(&zero, false, false).as_deref(),
            Some("Scanned 24 songs -> 0 candidate duplicate group(s)")
        );

        let batched = SongDedupProgress {
            songs_scanned: 5000,
            groups_found: 500,
            offset: 50,
            groups_total: 25,
            groups_done: 0,
            current_label: None,
            outcome: None,
        };
        assert_eq!(
            format_song_dedup_progress_line(&batched, true, false).as_deref(),
            Some(
                "Scanned 5000 songs -> processing 25 of 500 candidate duplicate group(s) (offset 50) (dry run)..."
            )
        );

        let past_end = SongDedupProgress {
            songs_scanned: 500,
            groups_found: 500,
            offset: 500,
            groups_total: 0,
            groups_done: 0,
            current_label: None,
            outcome: None,
        };
        assert_eq!(
            format_song_dedup_progress_line(&past_end, false, false).as_deref(),
            Some("Scanned 500 songs -> 0 of 500 candidate duplicate group(s) (offset 500)")
        );
        assert_eq!(
            format_song_dedup_progress_line(&past_end, false, true).as_deref(),
            Some(
                "Scanned 500 songs -> 0 of 500 candidate duplicate group(s) (offset 500) (offline)"
            )
        );
    }

    fn mk_progress(
        done: usize,
        label: Option<&str>,
        outcome: Option<SongDedupGroupOutcome>,
    ) -> SongDedupProgress {
        SongDedupProgress {
            songs_scanned: 100,
            groups_found: 12,
            offset: 0,
            groups_total: 12,
            groups_done: done,
            current_label: label.map(ToOwned::to_owned),
            outcome,
        }
    }

    #[test]
    fn progress_line_formats_single_partial_and_multi_sub_merge_outcomes() {
        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(
                    1,
                    Some("18YOMAN — Eye Catcher"),
                    Some(SongDedupGroupOutcome::Merged {
                        reasons: vec![SongMatchReason::Isrc],
                        groups_merged: 1,
                        duplicates_folded: 1,
                        unresolved_remaining: 0,
                    }),
                ),
                false,
                false,
            )
            .as_deref(),
            Some("  [1/12] 18YOMAN — Eye Catcher -> merged (isrc, 1 folded)")
        );

        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(
                    2,
                    Some("Foo — Bar"),
                    Some(SongDedupGroupOutcome::Merged {
                        reasons: vec![SongMatchReason::Isrc],
                        groups_merged: 1,
                        duplicates_folded: 1,
                        unresolved_remaining: 2,
                    }),
                ),
                true,
                false,
            )
            .as_deref(),
            Some("  [2/12] Foo — Bar -> would merge (isrc, 1 folded; 2 unresolved)")
        );

        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(
                    3,
                    Some("Baz — Qux"),
                    Some(SongDedupGroupOutcome::Merged {
                        reasons: vec![
                            SongMatchReason::MusicbrainzRecording,
                            SongMatchReason::ExactTitleDuration,
                        ],
                        groups_merged: 2,
                        duplicates_folded: 2,
                        unresolved_remaining: 0,
                    }),
                ),
                false,
                false,
            )
            .as_deref(),
            Some(
                "  [3/12] Baz — Qux -> merged 2 groups (musicbrainz_recording + exact_title_duration, 2 folded)"
            )
        );
    }

    #[test]
    fn progress_line_formats_non_merge_outcomes_and_sanitizes_control_chars() {
        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(
                    4,
                    Some("M83 — Midnight City"),
                    Some(SongDedupGroupOutcome::DistinctVersions),
                ),
                false,
                false,
            )
            .as_deref(),
            Some("  [4/12] M83 — Midnight City -> distinct versions")
        );

        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(5, Some("Cross — Fold"), Some(SongDedupGroupOutcome::AlreadyMerged)),
                true,
                false,
            )
            .as_deref(),
            Some("  [5/12] Cross — Fold -> already planned")
        );
        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(5, Some("Cross — Fold"), Some(SongDedupGroupOutcome::AlreadyMerged)),
                false,
                false,
            )
            .as_deref(),
            Some("  [5/12] Cross — Fold -> already merged")
        );

        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(6, Some("Mystery — Track"), Some(SongDedupGroupOutcome::Unresolved)),
                false,
                false,
            )
            .as_deref(),
            Some("  [6/12] Mystery — Track -> unresolved")
        );

        let dirty = format_song_dedup_progress_line(
            &mk_progress(
                7,
                Some("Bad\x1b[31m — Title\nInjected"),
                Some(SongDedupGroupOutcome::Unresolved),
            ),
            false,
            false,
        )
        .expect("formatted");
        assert!(!dirty.contains('\x1b'));
        assert!(!dirty.contains('\n'));
        assert_eq!(
            format_song_dedup_progress_line(
                &mk_progress(8, None, Some(SongDedupGroupOutcome::Unresolved)),
                false,
                false,
            ),
            None
        );
    }

    #[tokio::test]
    async fn report_formatting_aligns_counters_switches_tense_and_annotates_most_played() {
        let mut dry = seed_report_fixture().await;
        dry.dry_run = true;
        dry.offline = false;
        dry.identifiers_persisted = 4;
        dry.metadata_updated = 5;
        let dry_text = format_song_dedup_report(&dry);
        let dry_lines: Vec<&str> = dry_text.lines().collect();
        assert_eq!(dry_lines[0], "Deduplicated catalog songs (dry run — no changes written):");
        assert_eq!(dry_lines[1], "  Songs scanned:               6");
        assert_eq!(dry_lines[2], "  Candidate groups processed:  3 / 3");
        assert_eq!(dry_lines[3], "  Groups to merge:             2");
        assert_eq!(dry_lines[4], "  Duplicate songs to fold:     2");
        assert_eq!(dry_lines[5], "  Canonical IDs to persist:    4");
        assert_eq!(dry_lines[6], "  Song metadata to backfill:   5");
        assert_eq!(dry_lines[7], "  Unresolved candidate groups: 1");
        // Verify every counter value starts at column 31
        for line in &dry_lines[1..=7] {
            assert!(line.as_bytes()[31].is_ascii_digit(), "misaligned line: {line:?}");
            assert_eq!(line.as_bytes()[30], b' ', "missing space separator: {line:?}");
        }
        assert!(dry_text.contains("  Play:  spotify:track:dup_hot (most played)\n"));
        assert!(dry_text.contains("  Play:  spotify:track:same\n"));
        assert!(!dry_text.contains("spotify:track:same (most played)"));
        assert!(dry_text.contains(
            "Skipped 1 candidate group(s) without canonical MusicBrainz/ISRC or exact title+duration confirmation:"
        ));

        let mut live_offline = dry;
        live_offline.dry_run = false;
        live_offline.offline = true;
        live_offline.metadata_updated = 0;
        let live_text = format_song_dedup_report(&live_offline);
        assert!(live_text.contains("Deduplicated catalog songs (offline):\n"));
        assert!(live_text.contains("  Groups merged:               2\n"));
        assert!(live_text.contains("  Duplicate songs folded:      2\n"));
        assert!(live_text.contains("  Canonical IDs persisted:     4\n"));
        assert!(!live_text.contains("Song metadata"));
        assert!(live_text.contains(
            "Skipped 1 candidate group(s) without stored canonical MusicBrainz/ISRC confirmation:"
        ));
    }
}
