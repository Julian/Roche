use anyhow::Result;

use super::args::DbCommand;
use crate::config::Config;

pub(super) async fn run_db_cmd(cfg: &Config, action: DbCommand) -> Result<()> {
    match action {
        DbCommand::Stats { top } => {
            let stats =
                crate::db::collect_storage_stats_read_only(&cfg.storage.database_path, top).await?;
            let total_bytes = stats.page_count.saturating_mul(stats.page_size);
            let freelist_bytes = stats.freelist_count.saturating_mul(stats.page_size);
            let auto_vacuum_label = match stats.auto_vacuum {
                0 => "NONE (0)",
                1 => "FULL (1)",
                2 => "INCREMENTAL (2)",
                other => {
                    println!("auto_vacuum: {other}");
                    "OTHER"
                }
            };
            println!(
                "Database: {} ({:.2} MiB, {} pages x {} B)",
                cfg.storage.database_path.display(),
                bytes_to_mib(total_bytes),
                stats.page_count,
                stats.page_size
            );
            println!(
                "Journal: {} | auto_vacuum: {} | freelist: {} pages ({:.2} MiB)",
                stats.journal_mode,
                auto_vacuum_label,
                stats.freelist_count,
                bytes_to_mib(freelist_bytes)
            );
            if !stats.top_objects.is_empty() {
                println!("\nTop objects by allocated size:");
                println!("{:<44} {:>10} {:>8} {:>10}", "name", "MiB", "pages", "unused MiB");
                for obj in &stats.top_objects {
                    println!(
                        "{:<44} {:>10.2} {:>8} {:>10.2}",
                        obj.name,
                        bytes_to_mib(obj.bytes),
                        obj.pages,
                        bytes_to_mib(obj.unused_bytes)
                    );
                }
            }
            Ok(())
        }
        DbCommand::Compact => {
            let pre_stats =
                crate::db::collect_storage_stats_read_only(&cfg.storage.database_path, 1)
                    .await
                    .ok();
            let db = crate::db::Db::connect_without_auto_vacuum(&cfg.storage.database_path).await?;
            let report = db.compact().await?;
            let before_bytes = pre_stats
                .as_ref()
                .map_or(report.before_bytes, |s| s.page_count.saturating_mul(s.page_size));
            let before_freelist =
                pre_stats.as_ref().map_or(report.before_freelist_pages, |s| s.freelist_count);
            let saved = before_bytes.saturating_sub(report.after_bytes);
            println!(
                "Compacted {}: {:.2} MiB -> {:.2} MiB (reclaimed {:.2} MiB; freelist {} -> {} pages; fts_rebuilt={})",
                cfg.storage.database_path.display(),
                bytes_to_mib(before_bytes),
                bytes_to_mib(report.after_bytes),
                bytes_to_mib(saved),
                before_freelist,
                report.after_freelist_pages,
                report.fts_rebuilt
            );
            Ok(())
        }
        DbCommand::RepairPodcastCollisions { dry_run } => {
            let report = if dry_run {
                crate::db::dry_run_podcast_collisions_read_only(&cfg.storage.database_path).await?
            } else {
                let db = crate::RocheServer::connect_db(cfg).await?;
                db.repair_podcast_collisions(false).await?
            };
            let verb = if report.dry_run { "Would repair" } else { "Repaired" };
            println!(
                "{verb} {} podcast episode collision(s): removed {} trapped feed_guid(s), {} url identifier(s), and {} cross-feed link(s).",
                report.affected_entries,
                report.removed_feed_guids,
                report.removed_url_identifiers,
                report.detached_cross_feed_links
            );
            if !report.dry_run && report.affected_entries > 0 {
                println!(
                    "Re-poll affected podcast feeds (or re-import your AntennaPod backup) to restore the freed episodes."
                );
            }
            Ok(())
        }
    }
}

#[allow(clippy::cast_precision_loss)]
fn bytes_to_mib(bytes: i64) -> f64 {
    (bytes as f64) / 1_048_576.0
}
