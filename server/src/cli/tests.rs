#![allow(clippy::unwrap_used)]

use std::path::PathBuf;

use clap::Parser;

use super::{
    backup::run_backup_cmd,
    catalog::{run_catalog_apply_cmd, run_log_entry_cmd},
    *,
};
use crate::{config::Config, db::Db, domain::ConsumptionStatus};

#[test]
fn test_cli_parses_host_and_interface_aliases_at_root_and_subcommand() {
    let root_host = Cli::try_parse_from(["roche", "--host", "0.0.0.0"]).unwrap();
    assert_eq!(root_host.overrides.host.as_deref(), Some("0.0.0.0"));
    assert_eq!(root_host.command, None);
    assert!(root_host.is_server_daemon());

    let serve_interface =
        Cli::try_parse_from(["roche", "serve", "--interface", "100.64.0.1", "-p", "9090"]).unwrap();
    assert_eq!(serve_interface.overrides.host.as_deref(), Some("100.64.0.1"));
    assert_eq!(serve_interface.overrides.port, Some(9090));
    assert_eq!(serve_interface.command, Some(Command::Serve));
    assert!(serve_interface.is_server_daemon());

    let bind_short =
        Cli::try_parse_from(["roche", "-H", "127.0.0.1", "--data-dir", "/srv/roche", "serve"])
            .unwrap();
    assert_eq!(bind_short.overrides.host.as_deref(), Some("127.0.0.1"));
    assert_eq!(bind_short.overrides.data_dir, Some(PathBuf::from("/srv/roche")));
    assert_eq!(bind_short.command, Some(Command::Serve));

    let bind_alias = Cli::try_parse_from(["roche", "--bind", "::"]).unwrap();
    assert_eq!(bind_alias.overrides.host.as_deref(), Some("::"));

    let import_cmd = Cli::try_parse_from(["roche", "import", "feeds.opml", "--poll"]).unwrap();
    assert_eq!(
        import_cmd.command,
        Some(Command::Import { file: PathBuf::from("feeds.opml"), poll: true })
    );

    let export_cmd = Cli::try_parse_from(["roche", "export", "-o", "backup.opml"]).unwrap();
    assert_eq!(
        export_cmd.command,
        Some(Command::Export { output: Some(PathBuf::from("backup.opml")) })
    );
}

#[test]
fn test_cli_parses_media_catalog_ranking_and_draw_commands() {
    let consumed = Cli::try_parse_from([
        "roche",
        "consumed",
        "album",
        "In The Wee Small Hours",
        "--creator",
        "Frank Sinatra",
        "--year",
        "1955",
        "--id",
        "spotify=3GmwKB1tgPZgXeRJZSm9WX",
        "--notes",
        "Late-night perfection",
        "--rank",
    ])
    .unwrap();
    assert!(!consumed.is_server_daemon());
    assert!(matches!(consumed.command, Some(Command::Consumed { rank: true, .. })));

    let rank_cmd = Cli::try_parse_from([
        "roche", "rank", "albums", "--max-k", "4", "--recent", "10", "--by", "Sinatra",
    ])
    .unwrap();
    assert!(matches!(
        rank_cmd.command,
        Some(Command::Rank(RankArgs { max_k: 4, recent: Some(10), .. }))
    ));

    let draw_finish = Cli::try_parse_from([
        "roche",
        "draw",
        "finish",
        "canon_queue",
        "--notes",
        "Superb",
        "--no-rank",
    ])
    .unwrap();
    assert_eq!(
        draw_finish.command,
        Some(Command::Draw {
            action: Some(DrawCommand::Finish {
                collection: Some("canon_queue".to_owned()),
                notes: Some("Superb".to_owned()),
                no_rank: true,
            }),
        })
    );

    let catalog_cmd = Cli::try_parse_from([
        "roche",
        "catalog",
        "apply",
        "/tmp/batch.json",
        "--dry-run",
        "--json",
    ])
    .unwrap();
    assert_eq!(
        catalog_cmd.command,
        Some(Command::Catalog {
            action: CatalogCommand::Apply {
                file: PathBuf::from("/tmp/batch.json"),
                ndjson: false,
                dry_run: true,
                json: true,
            },
        })
    );

    let catalog_ndjson_cmd =
        Cli::try_parse_from(["roche", "catalog", "apply", "--ndjson", "--dry-run"]).unwrap();
    assert_eq!(
        catalog_ndjson_cmd.command,
        Some(Command::Catalog {
            action: CatalogCommand::Apply {
                file: PathBuf::from("-"),
                ndjson: true,
                dry_run: true,
                json: false,
            },
        })
    );
}

#[test]
fn test_cli_parses_catalog_import_docs_command() {
    let import_docs_cmd = Cli::try_parse_from([
        "roche",
        "catalog",
        "import-docs",
        "/tmp/docs.json",
        "--base-dir",
        "/tmp/corpus",
        "--enrich",
        "--no-reflow",
        "-j",
        "6",
        "--dry-run",
        "--json",
    ])
    .unwrap();
    assert_eq!(
        import_docs_cmd.command,
        Some(Command::Catalog {
            action: CatalogCommand::ImportDocs {
                file: PathBuf::from("/tmp/docs.json"),
                base_dir: Some(PathBuf::from("/tmp/corpus")),
                enrich: true,
                no_reflow: true,
                concurrency: 6,
                dry_run: true,
                json: true,
            },
        })
    );
}

#[test]
fn test_cli_parses_backup_commands() {
    let backup_default = Cli::try_parse_from(["roche", "backup"]).unwrap();
    assert_eq!(
        backup_default.command,
        Some(Command::Backup { args: BackupRunArgs::default(), action: None })
    );

    let backup_custom = Cli::try_parse_from([
        "roche",
        "backup",
        "-o",
        "/tmp/snap.db",
        "--no-compress",
        "--include-media",
    ])
    .unwrap();
    assert_eq!(
        backup_custom.command,
        Some(Command::Backup {
            args: BackupRunArgs {
                output: Some(PathBuf::from("/tmp/snap.db")),
                dir: None,
                no_compress: true,
                no_prune: false,
                include_media: true,
            },
            action: None,
        })
    );

    let backup_list = Cli::try_parse_from(["roche", "backup", "list"]).unwrap();
    assert_eq!(
        backup_list.command,
        Some(Command::Backup {
            args: BackupRunArgs::default(),
            action: Some(BackupCommand::List { dir: None }),
        })
    );

    let backup_prune = Cli::try_parse_from(["roche", "backup", "prune", "--dry-run"]).unwrap();
    assert_eq!(
        backup_prune.command,
        Some(Command::Backup {
            args: BackupRunArgs::default(),
            action: Some(BackupCommand::Prune { dir: None, dry_run: true }),
        })
    );

    let backup_verify =
        Cli::try_parse_from(["roche", "backup", "verify", "/tmp/snap.db.zst"]).unwrap();
    assert_eq!(
        backup_verify.command,
        Some(Command::Backup {
            args: BackupRunArgs::default(),
            action: Some(BackupCommand::Verify { file: PathBuf::from("/tmp/snap.db.zst") }),
        })
    );

    let backup_restore =
        Cli::try_parse_from(["roche", "backup", "restore", "/tmp/snap.db.zst", "--force"]).unwrap();
    assert_eq!(
        backup_restore.command,
        Some(Command::Backup {
            args: BackupRunArgs::default(),
            action: Some(BackupCommand::Restore {
                file: PathBuf::from("/tmp/snap.db.zst"),
                force: true,
            }),
        })
    );
}

#[tokio::test]
async fn test_cli_backup_rejects_conflicting_flags_and_overlapping_dir() {
    let cfg = Config::default();

    // Create-only flag with subcommand must error
    let sub_conflict = BackupRunArgs { include_media: true, ..BackupRunArgs::default() };
    assert!(
        run_backup_cmd(&cfg, &sub_conflict, Some(BackupCommand::List { dir: None })).await.is_err()
    );

    // `--output` combined with `--include-media` or `--dir` must error
    let out_media = BackupRunArgs {
        output: Some(PathBuf::from("/tmp/snap.db.zst")),
        include_media: true,
        ..BackupRunArgs::default()
    };
    assert!(run_backup_cmd(&cfg, &out_media, None).await.is_err());

    let out_dir = BackupRunArgs {
        output: Some(PathBuf::from("/tmp/snap.db.zst")),
        dir: Some(PathBuf::from("/tmp/backups")),
        ..BackupRunArgs::default()
    };
    assert!(run_backup_cmd(&cfg, &out_dir, None).await.is_err());

    // `--dir` overlapping `storage.media_dir` must error before touching disk
    let overlap_dir =
        BackupRunArgs { dir: Some(cfg.storage.media_dir.clone()), ..BackupRunArgs::default() };
    assert!(run_backup_cmd(&cfg, &overlap_dir, None).await.is_err());
}

#[tokio::test]
async fn test_cli_consumed_rank_on_first_item_does_not_bail() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let args = MediaEntryArgs {
        kind: "movie".to_owned(),
        title: "Stalker".to_owned(),
        year: Some(1979),
        creators: vec!["Andrei Tarkovsky".to_owned()],
        url: None,
        identifiers: vec!["imdb:tt0079944".to_owned()],
        notes: Some("First logged film".to_owned()),
    };
    // Previously bailed with "Need at least 2 items in 'Movies' to rank (found 1)."
    run_log_entry_cmd(&db, &args, ConsumptionStatus::Consumed, true).await.unwrap();
    let diary = db.catalog().list_diary(None, None, 10).await.unwrap();
    assert_eq!(diary.len(), 1);
    assert_eq!(diary[0].entry.title, "Stalker");
}

#[tokio::test]
async fn test_cli_catalog_apply_ndjson_routes_through_service_and_supports_dry_run() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let tmp_path =
        std::env::temp_dir().join(format!("roche-cli-ndjson-{}.ndjson", uuid::Uuid::new_v4()));
    let payload = concat!(
        r#"{"entries":[{"kind":"book","title":"Dune","release_year":1965}]}"#,
        "\n",
        r#"{"entries":[{"kind":"book","title":"Hyperion","release_year":1989}]}"#,
        "\n"
    );
    tokio::fs::write(&tmp_path, payload).await.unwrap();

    // Dry run rolls back cleanly.
    run_catalog_apply_cmd(&db, &tmp_path, true, true, true).await.unwrap();
    assert_eq!(db.catalog().search_entries(Some("Dune"), None, 10).await.unwrap().len(), 0);

    // Live apply commits both batches via CatalogService::apply_batch_ndjson.
    run_catalog_apply_cmd(&db, &tmp_path, true, false, true).await.unwrap();
    assert_eq!(db.catalog().search_entries(Some("Dune"), None, 10).await.unwrap().len(), 1);
    assert_eq!(db.catalog().search_entries(Some("Hyperion"), None, 10).await.unwrap().len(), 1);

    let _ = tokio::fs::remove_file(&tmp_path).await;
}

#[test]
fn test_cli_parses_catalog_deduplicate_songs_command() {
    let dedup_cmd = Cli::try_parse_from([
        "roche",
        "catalog",
        "deduplicate-songs",
        "--dry-run",
        "--offline",
        "--limit",
        "25",
        "--offset",
        "50",
        "--json",
    ])
    .unwrap();
    assert!(!dedup_cmd.is_server_daemon());
    assert_eq!(
        dedup_cmd.command,
        Some(Command::Catalog {
            action: CatalogCommand::DeduplicateSongs {
                dry_run: true,
                offline: true,
                limit: Some(25),
                offset: 50,
                json: true,
            },
        })
    );
}
