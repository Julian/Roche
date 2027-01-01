mod args;
mod backup;
mod catalog;
mod db;
mod feeds;
mod format;
mod rank;
mod rebroadcast;
mod simulcast;
#[cfg(test)]
mod tests;

use std::path::PathBuf;

use clap::Parser;

use self::{
    args::{CliOverrides, Command, DeviceCommand, DrawCommand},
    backup::run_backup_cmd,
    catalog::{run_catalog_cmd, run_diary_cmd, run_lists_cmd, run_log_entry_cmd, run_show_cmd},
    db::run_db_cmd,
    feeds::run_feeds_cmd,
    rank::{run_draw_cmd, run_rank_cmd},
    rebroadcast::run_rebroadcast_cmd,
    simulcast::run_simulcast_cmd,
};
use crate::{
    config::Config, domain::ConsumptionStatus, service::CatalogService,
    util::terminal::sanitize_terminal_text,
};

#[derive(Parser, Debug, Clone, PartialEq)]
#[command(
    name = "roche",
    version,
    about = "Roche — Unified Feeds, Media Catalog & Ranking Tracker"
)]
pub struct Cli {
    /// Path to configuration file [env: `ROCHE_CONFIG`]
    #[arg(short, long, global = true, value_name = "FILE")]
    config: Option<PathBuf>,

    #[command(flatten)]
    pub(crate) overrides: CliOverrides,

    #[command(subcommand)]
    command: Option<Command>,
}

impl Cli {
    #[must_use]
    pub const fn is_server_daemon(&self) -> bool {
        matches!(self.command, None | Some(Command::Serve))
    }

    fn load_config(&self) -> anyhow::Result<Config> {
        Config::load_with_provider(self.config.as_deref(), &self.overrides)
    }

    #[expect(clippy::too_many_lines)]
    pub async fn run(self) -> anyhow::Result<()> {
        let cfg = self.load_config()?;
        match self.command {
            Some(Command::Serve) | None => Box::pin(crate::RocheServer::run(cfg)).await,
            Some(Command::Pair) => {
                let code = crate::RocheServer::issue_pairing_code(&cfg).await?;
                println!("{code}");
                if let Some(url) = crate::RocheServer::inspect_tailscale_canonical_url(&cfg).await {
                    eprintln!("Tailscale one-step pairing bundle: {url}#{code}");
                }
                Ok(())
            }
            Some(Command::Discover) => {
                let servers = crate::RocheServer::discover_servers(&cfg).await?;
                if servers.is_empty() {
                    println!("No Roche servers discovered on Tailnet.");
                } else {
                    for s in servers {
                        let canonical =
                            sanitize_terminal_text(s.canonical_url.as_deref().unwrap_or(&s.url));
                        let probed = sanitize_terminal_text(&s.url);
                        let ver = sanitize_terminal_text(s.version.as_deref().unwrap_or("unknown"));
                        println!("{canonical}\t(probed={probed}, version={ver})");
                    }
                }
                Ok(())
            }
            Some(Command::Devices { action }) => match action {
                DeviceCommand::List => {
                    let devices = crate::RocheServer::list_devices(&cfg).await?;
                    if devices.is_empty() {
                        println!("No paired devices.");
                    } else {
                        for d in devices {
                            let safe_name = sanitize_terminal_text(&d.device_name);
                            let last = d.last_used_at.map_or_else(
                                || "never".to_string(),
                                roche_core::UtcDateTime::to_rfc3339,
                            );
                            println!(
                                "{}\t{safe_name}\tcreated={}\tlast_used={last}",
                                d.id,
                                d.created_at.to_rfc3339()
                            );
                        }
                    }
                    Ok(())
                }
                DeviceCommand::Revoke { id } => {
                    if crate::RocheServer::revoke_device(&cfg, &id).await? {
                        println!("Revoked device {id}");
                    } else {
                        anyhow::bail!("Device {id} not found");
                    }
                    Ok(())
                }
            },
            Some(Command::Feeds { action }) => run_feeds_cmd(&cfg, action).await,
            Some(Command::Import { file, poll }) => {
                let imported =
                    Box::pin(crate::RocheServer::import_opml_file(&cfg, &file, poll)).await?;
                println!("Imported {imported} feeds from {}", file.display());
                Ok(())
            }
            Some(Command::ImportAntennapod { file, dry_run, poll }) => {
                let report =
                    crate::RocheServer::import_antennapod_file(&cfg, &file, dry_run, poll).await?;
                let prefix = if report.dry_run { "[dry-run] " } else { "" };
                println!(
                    "{prefix}AntennaPod import from {}:",
                    crate::util::terminal::sanitize_terminal_text(&file.display().to_string()),
                );
                println!(
                    "  Feeds: {} created, {} matched ({} updated), {} skipped",
                    report.feeds_created,
                    report.feeds_matched,
                    report.feeds_updated,
                    report.feeds_skipped,
                );
                println!(
                    "  Episodes: {} created, {} updated, {} skipped ({} finished logged, {} favorites, {} chapters)",
                    report.episodes_created,
                    report.episodes_updated,
                    report.episodes_skipped,
                    report.finished_logged,
                    report.favorites_added,
                    report.chapters_imported,
                );
                println!("  Up Next queue: {} restored", report.queue_items_restored);
                if report.warning_count > 0 {
                    if report.warning_count == report.warnings.len() {
                        println!("  Warnings ({}):", report.warning_count);
                    } else {
                        println!(
                            "  Warnings ({} total, showing first {}):",
                            report.warning_count,
                            report.warnings.len(),
                        );
                    }
                    for warning in &report.warnings {
                        println!(
                            "    - {}",
                            crate::util::terminal::sanitize_terminal_text(warning),
                        );
                    }
                }
                if report.dry_run {
                    println!(
                        "  Dry run only — no changes were written. Re-run without --dry-run to import."
                    );
                    if poll {
                        println!("  Note: --poll is skipped during --dry-run.");
                    }
                }
                Ok(())
            }
            Some(Command::Export { output }) => {
                let xml = crate::RocheServer::export_opml(&cfg).await?;
                if let Some(path) = output {
                    tokio::fs::write(&path, xml).await?;
                    println!("Exported feeds to {}", path.display());
                } else {
                    print!("{xml}");
                }
                Ok(())
            }
            Some(Command::Backup { args, action }) => run_backup_cmd(&cfg, &args, action).await,
            Some(Command::Db { action }) => run_db_cmd(&cfg, action).await,
            Some(Command::Lists { want, all }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_lists_cmd(&db, want || all, all).await
            }
            Some(Command::Show { target, want, kind }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_show_cmd(&db, &target, want, kind.as_deref()).await
            }
            Some(Command::Diary { year, status, kind, limit }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_diary_cmd(&db, year, status.as_deref(), kind.as_deref(), limit).await
            }
            Some(Command::Consumed { args, rank }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_log_entry_cmd(&db, &args, ConsumptionStatus::Consumed, rank).await
            }
            Some(Command::Started { args }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_log_entry_cmd(&db, &args, ConsumptionStatus::Started, false).await
            }
            Some(Command::Abandoned { args }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_log_entry_cmd(&db, &args, ConsumptionStatus::Abandoned, false).await
            }
            Some(Command::Want { args, queue }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                let catalog = CatalogService::new(&db);
                let input = args.to_upsert_input()?;
                let (want_col, entry) = catalog
                    .want_resolved_or_upsert(&input, args.notes.as_deref(), queue.as_deref())
                    .await?;
                println!(
                    "Added '{}' ({}) to {}",
                    sanitize_terminal_text(&entry.title),
                    entry.kind.as_str(),
                    sanitize_terminal_text(&want_col.title)
                );
                Ok(())
            }
            Some(Command::Unwant { first, second }) => {
                let (target, query) = match second {
                    Some(q) => (first, q),
                    None => ("queue".to_owned(), first),
                };
                let db = crate::RocheServer::connect_db(&cfg).await?;
                let entry = db.catalog().unwant_entry(&target, &query).await?;
                println!(
                    "Removed '{}' ({}) from Queue",
                    sanitize_terminal_text(&entry.title),
                    entry.kind.as_str(),
                );
                Ok(())
            }
            Some(Command::Rank(rank_args)) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_rank_cmd(&db, &rank_args).await
            }
            Some(Command::Draw { action }) => {
                let db = crate::RocheServer::connect_db(&cfg).await?;
                run_draw_cmd(&db, action.unwrap_or(DrawCommand::Status { collection: None })).await
            }
            Some(Command::Catalog { action }) => run_catalog_cmd(&cfg, action).await,
            Some(Command::Simulcast { action }) => run_simulcast_cmd(&cfg, action).await,
            Some(Command::Rebroadcast { action }) => run_rebroadcast_cmd(&cfg, action).await,
        }
    }
}
