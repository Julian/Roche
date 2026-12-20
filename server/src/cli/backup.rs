use std::{collections::HashMap, path::Path};

use super::{
    args::{BackupCommand, BackupRunArgs},
    format::format_bytes,
};
use crate::{config::Config, util::terminal::sanitize_terminal_text};

pub(super) async fn run_backup_cmd(
    cfg: &Config,
    args: &BackupRunArgs,
    action: Option<BackupCommand>,
) -> anyhow::Result<()> {
    let policy = crate::backup::RetentionPolicy::from_config(&cfg.backup);
    if action.is_some()
        && (args.output.is_some() || args.no_compress || args.no_prune || args.include_media)
    {
        anyhow::bail!(
            "`--output`, `--no-compress`, `--no-prune`, and `--include-media` only apply when creating a backup (not with subcommands)"
        );
    }
    match action {
        None => run_backup_create(cfg, args).await?,
        Some(BackupCommand::List { dir }) => {
            let target_dir = dir.as_deref().or(args.dir.as_deref()).unwrap_or(&cfg.backup.dir);
            run_backup_list(target_dir, policy).await?;
        }
        Some(BackupCommand::Prune { dir, dry_run }) => {
            let target_dir = dir.as_deref().or(args.dir.as_deref()).unwrap_or(&cfg.backup.dir);
            run_backup_prune(target_dir, policy, dry_run).await?;
        }
        Some(BackupCommand::Verify { file }) => {
            if args.dir.is_some() {
                anyhow::bail!("`--dir` cannot be combined with `roche backup verify`");
            }
            let verified = crate::backup::verify_backup_file(&file).await?;
            let kind = if verified.compressed { "zstd" } else { "sqlite" };
            println!(
                "Verified {} ({kind}, {} archive -> {} db, {} entries)",
                sanitize_terminal_text(&verified.path.display().to_string()),
                format_bytes(verified.archive_bytes),
                format_bytes(verified.database_bytes),
                verified.entry_count
            );
        }
        Some(BackupCommand::Restore { file, force }) => {
            if args.dir.is_some() {
                anyhow::bail!("`--dir` cannot be combined with `roche backup restore`");
            }
            let restored =
                crate::backup::restore_backup_file(&file, &cfg.storage.database_path, force)
                    .await?;
            println!(
                "Restored {} -> {} ({}, {} entries)",
                sanitize_terminal_text(&restored.source_path.display().to_string()),
                sanitize_terminal_text(&restored.target_path.display().to_string()),
                format_bytes(restored.database_bytes),
                restored.entry_count
            );
            if !restored.removed_sidecars.is_empty() {
                println!(
                    "Removed {} stale SQLite sidecar file(s).",
                    restored.removed_sidecars.len()
                );
            }
        }
    }
    Ok(())
}

async fn run_backup_create(cfg: &Config, args: &BackupRunArgs) -> anyhow::Result<()> {
    if args.output.is_some() && args.dir.is_some() {
        anyhow::bail!("`--output` and `--dir` cannot be combined");
    }
    if args.output.is_some() && args.include_media {
        anyhow::bail!(
            "`--include-media` cannot be combined with `--output`; use `--dir <DIR>` so database snapshots and `media/` stay together"
        );
    }

    let mut opts = crate::backup::BackupOptions::from_config(cfg);
    if let Some(ref dir) = args.dir {
        crate::backup::validate_backup_dir(
            dir,
            &cfg.storage.database_path,
            &cfg.storage.media_dir,
        )?;
        opts.backup_dir.clone_from(dir);
    }
    if let Some(ref output) = args.output {
        opts.explicit_output = Some(output.clone());
        opts.prune = false;
        // Never silently mirror media to config's `backup.dir` during an explicit `-o` backup.
        opts.include_media = false;
    }
    opts.compress = resolve_backup_compression(cfg, args);
    if args.no_prune {
        opts.prune = false;
    }
    if args.include_media {
        opts.include_media = true;
    }

    let outcome = crate::backup::create_backup_from_path(&cfg.storage.database_path, &opts).await?;
    let path_text = sanitize_terminal_text(&outcome.path.display().to_string());
    if outcome.compressed {
        println!(
            "Created backup {path_text} ({} compressed from {}, zstd)",
            format_bytes(outcome.final_bytes),
            format_bytes(outcome.uncompressed_bytes)
        );
    } else {
        println!("Created backup {path_text} ({})", format_bytes(outcome.final_bytes));
    }
    if !outcome.pruned.is_empty() {
        println!("Pruned {} old backup(s).", outcome.pruned.len());
    }
    if let Some(media) = outcome.media {
        println!(
            "Mirrored media to {}: {} copied, {} unchanged, {} removed ({} total)",
            sanitize_terminal_text(&media.dest_dir.display().to_string()),
            media.copied_files,
            media.skipped_files,
            media.removed_files,
            format_bytes(media.total_bytes)
        );
    }
    Ok(())
}

async fn run_backup_list(
    target_dir: &Path,
    policy: crate::backup::RetentionPolicy,
) -> anyhow::Result<()> {
    let entries = crate::backup::list_backups(target_dir).await?;
    if entries.is_empty() {
        println!(
            "No managed backups found in {}.",
            sanitize_terminal_text(&target_dir.display().to_string())
        );
        return Ok(());
    }
    let plan = crate::backup::plan_retention(&entries, policy);
    let tiers_by_name: HashMap<&str, &[crate::backup::RetentionTier]> =
        plan.keep.iter().map(|r| (r.entry.file_name.as_str(), r.tiers.as_slice())).collect();
    for entry in &entries {
        let tier_label = tiers_by_name.get(entry.file_name.as_str()).map_or_else(
            || "prunable".to_owned(),
            |tiers| tiers.iter().map(|t| t.as_str()).collect::<Vec<_>>().join("+"),
        );
        println!(
            "{}  {:>10}  [{:<20}]  {}",
            entry.timestamp.format_utc("%Y-%m-%d %H:%M:%SZ"),
            format_bytes(entry.size_bytes),
            tier_label,
            sanitize_terminal_text(&entry.file_name)
        );
    }
    Ok(())
}

async fn run_backup_prune(
    target_dir: &Path,
    policy: crate::backup::RetentionPolicy,
    dry_run: bool,
) -> anyhow::Result<()> {
    let plan = crate::backup::prune_backups(target_dir, policy, dry_run).await?;
    if plan.prune.is_empty() {
        println!(
            "No backups to prune in {} (keeping {}).",
            sanitize_terminal_text(&target_dir.display().to_string()),
            plan.keep.len()
        );
    } else {
        let verb = if dry_run { "Would prune" } else { "Pruned" };
        for item in &plan.prune {
            println!(
                "{verb} {} ({})",
                sanitize_terminal_text(&item.file_name),
                format_bytes(item.size_bytes)
            );
        }
        println!("Retained {} backup(s).", plan.keep.len());
    }
    Ok(())
}

fn resolve_backup_compression(cfg: &Config, args: &BackupRunArgs) -> bool {
    if args.no_compress {
        return false;
    }
    if let Some(ext) = args.output.as_deref().and_then(|p| p.extension()) {
        if ext.eq_ignore_ascii_case("zst") {
            return true;
        }
        if ext.eq_ignore_ascii_case("db")
            || ext.eq_ignore_ascii_case("sqlite")
            || ext.eq_ignore_ascii_case("sqlite3")
        {
            return false;
        }
    }
    cfg.backup.compress
}
