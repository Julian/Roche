use std::path::{Path, PathBuf};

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
        CatalogService, SongDedupMemberSummary, SongDedupProgress, SongDeduplicationOptions,
        SongDeduplicationReport, SongMatchReason,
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
                if json {
                    return;
                }
                if progress.groups_done == 0 {
                    eprintln!(
                        "Scanned {} songs -> {} candidate duplicate group(s)...",
                        progress.songs_scanned, progress.groups_total
                    );
                } else if let Some(label) = progress.current_label {
                    eprintln!(
                        "  [{}/{}] {}",
                        progress.groups_done,
                        progress.groups_total,
                        sanitize_terminal_text(&label)
                    );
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
    let catalog = CatalogService::new(db);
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

fn print_song_dedup_report(report: &SongDeduplicationReport, json: bool) -> anyhow::Result<()> {
    if json {
        println!("{}", serde_json::to_string_pretty(report)?);
        return Ok(());
    }
    let suffix = match (report.dry_run, report.offline) {
        (true, true) => " (dry run, offline — no changes written)",
        (true, false) => " (dry run — no changes written)",
        (false, true) => " (offline)",
        (false, false) => "",
    };
    let id_label = if report.dry_run {
        "Canonical IDs to persist:   "
    } else {
        "Canonical IDs persisted:    "
    };
    let offset_note =
        if report.offset > 0 { format!(" (offset {})", report.offset) } else { String::new() };
    println!("Deduplicated catalog songs{suffix}:");
    println!("  Songs scanned:              {}", report.songs_scanned);
    println!(
        "  Candidate groups processed: {} / {}{offset_note}",
        report.candidate_groups_processed, report.candidate_groups_found
    );
    println!("  Canonical groups merged:    {}", report.groups_merged);
    println!("  Duplicate songs folded:     {}", report.duplicates_folded);
    println!("  {id_label}{}", report.identifiers_persisted);
    println!("  Unresolved candidate groups: {}", report.unresolved_candidate_groups);
    if report.lookup_errors > 0 {
        println!(
            "  Warning: {} upstream Deezer/MusicBrainz lookup(s) failed after retries; re-run later to retry affected groups.",
            report.lookup_errors
        );
    }

    if !report.merged_groups.is_empty() {
        println!();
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
            println!("[{}]", sanitize_terminal_text(&proof));
            println!("  Keep:  {}", format_song_dedup_member(&group.survivor));
            for dup in &group.duplicates {
                println!("  Merge: {}", format_song_dedup_member(dup));
            }
            if let Some(ref sp_uri) = group.preferred_spotify_uri {
                println!("  Play:  {}", sanitize_terminal_text(sp_uri));
            }
        }
    }

    if !report.unresolved_groups.is_empty() {
        println!();
        println!(
            "Skipped {} candidate group(s) without canonical MusicBrainz/ISRC or exact title+duration confirmation:",
            report.unresolved_groups.len()
        );
        for group in report.unresolved_groups.iter().take(20) {
            let names: Vec<String> = group.members.iter().map(format_song_dedup_member).collect();
            println!("  - {}", names.join(" | "));
        }
        if report.unresolved_groups.len() > 20 {
            println!(
                "  ... and {} more (use --json to inspect all)",
                report.unresolved_groups.len() - 20
            );
        }
    }
    Ok(())
}

pub(super) async fn run_lists_cmd(
    db: &Db,
    include_want: bool,
    include_system: bool,
) -> anyhow::Result<()> {
    let collections =
        CatalogService::new(db).list_collections(include_want, include_system).await?;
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
    let entries =
        CatalogService::new(db).list_diary_with_kind(year, status, kind_filter, limit).await?;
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
