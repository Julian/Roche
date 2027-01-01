#![expect(clippy::unwrap_used)]

use std::path::PathBuf;

use clap::Parser;

use super::{
    args::{
        BackupCommand, BackupRunArgs, CatalogCommand, CliFeedType, FeedCommand, MediaEntryArgs,
        RankArgs, RebroadcastCommand, SimulcastCommand,
    },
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

    let ap_cmd =
        Cli::try_parse_from(["roche", "import-antennapod", "backup.db", "--dry-run", "--poll"])
            .unwrap();
    assert_eq!(
        ap_cmd.command,
        Some(Command::ImportAntennapod {
            file: PathBuf::from("backup.db"),
            dry_run: true,
            poll: true,
        })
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
        Some(Command::Rank(RankArgs { max_k: 4, recent: Some(10), kind: None, .. }))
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

    let simulcast_cmd = Cli::try_parse_from([
        "roche",
        "simulcast",
        "scan",
        "--dry-run",
        "--feed",
        "aboutlogic",
        "--json",
    ])
    .unwrap();
    assert!(!simulcast_cmd.is_server_daemon());
    assert_eq!(
        simulcast_cmd.command,
        Some(Command::Simulcast {
            action: SimulcastCommand::Scan {
                dry_run: true,
                feed: Some("aboutlogic".to_owned()),
                json: true,
            },
        })
    );
}

#[test]
fn test_cli_parses_kind_filter_on_rank_and_show() {
    let rank_queue_kind =
        Cli::try_parse_from(["roche", "rank", "queue", "--want", "--kind", "movie"]).unwrap();
    assert!(matches!(
        rank_queue_kind.command,
        Some(Command::Rank(RankArgs { ref target, want: true, ref kind, .. }))
            if target == "queue" && kind.as_deref() == Some("movie")
    ));

    let show_queue_kind =
        Cli::try_parse_from(["roche", "show", "queue", "--want", "--kind", "book"]).unwrap();
    assert_eq!(
        show_queue_kind.command,
        Some(Command::Show {
            target: "queue".to_owned(),
            want: true,
            kind: Some("book".to_owned()),
        })
    );

    let unwant_one_arg = Cli::try_parse_from(["roche", "unwant", "Dune"]).unwrap();
    assert_eq!(
        unwant_one_arg.command,
        Some(Command::Unwant { first: "Dune".to_owned(), second: None })
    );

    let unwant_two_arg = Cli::try_parse_from(["roche", "unwant", "movies", "Dune"]).unwrap();
    assert_eq!(
        unwant_two_arg.command,
        Some(Command::Unwant { first: "movies".to_owned(), second: Some("Dune".to_owned()) })
    );
}

#[test]
fn test_cli_parses_rebroadcast_scan_command() {
    let rebroadcast_feed_cmd = Cli::try_parse_from([
        "roche",
        "rebroadcast",
        "scan",
        "--dry-run",
        "--feed",
        "99% Invisible",
        "--min-confidence",
        "0.75",
        "--no-standalone",
        "--limit",
        "25",
        "--json",
    ])
    .unwrap();
    assert!(!rebroadcast_feed_cmd.is_server_daemon());
    assert_eq!(
        rebroadcast_feed_cmd.command,
        Some(Command::Rebroadcast {
            action: RebroadcastCommand::Scan {
                dry_run: true,
                feed: Some("99% Invisible".to_owned()),
                all_feeds: false,
                min_confidence: Some(0.75),
                no_standalone: true,
                limit: Some(25),
                json: true,
            },
        })
    );

    let rebroadcast_all_cmd =
        Cli::try_parse_from(["roche", "rebroadcast", "scan", "--all-feeds", "--limit", "0"])
            .unwrap();
    assert_eq!(
        rebroadcast_all_cmd.command,
        Some(Command::Rebroadcast {
            action: RebroadcastCommand::Scan {
                dry_run: false,
                feed: None,
                all_feeds: true,
                min_confidence: None,
                no_standalone: false,
                limit: Some(0),
                json: false,
            },
        })
    );

    assert!(
        Cli::try_parse_from([
            "roche",
            "rebroadcast",
            "scan",
            "--feed",
            "99% Invisible",
            "--all-feeds",
        ])
        .is_err()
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
    let diary = db
        .catalog()
        .list_diary(crate::db::DiaryQuery { limit: 10, ..crate::db::DiaryQuery::default() })
        .await
        .unwrap();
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

#[test]
#[expect(clippy::too_many_lines)]
fn test_cli_parses_feeds_subcommands_and_aliases() {
    let default_list = Cli::try_parse_from(["roche", "feeds"]).unwrap();
    assert_eq!(default_list.command, Some(Command::Feeds { action: None }));

    let filtered_list = Cli::try_parse_from([
        "roche",
        "feed",
        "list",
        "--type",
        "youtube",
        "--active-only",
        "--json",
    ])
    .unwrap();
    assert_eq!(
        filtered_list.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::List {
                feed_type: Some(CliFeedType::Youtube),
                active_only: true,
                json: true,
            }),
        })
    );

    let add_cmd = Cli::try_parse_from([
        "roche",
        "feeds",
        "subscribe",
        "@3Blue1Brown",
        "UCYO_jab_esuFRV4b17AJtAw",
        "--include-shorts",
        "--poll",
    ])
    .unwrap();
    assert_eq!(
        add_cmd.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Add {
                sources: vec!["@3Blue1Brown".to_owned(), "UCYO_jab_esuFRV4b17AJtAw".to_owned()],
                file: None,
                feed_type: None,
                title: None,
                description: None,
                include_shorts: true,
                fetch_full_content: false,
                hide_from_inbox: false,
                poll: true,
                json: false,
            }),
        })
    );

    let update_cmd = Cli::try_parse_from([
        "roche",
        "feeds",
        "update",
        "3Blue1Brown",
        "--no-include-shorts",
        "--pause",
        "--poll-interval",
        "60",
    ])
    .unwrap();
    assert_eq!(
        update_cmd.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update {
                target: "3Blue1Brown".to_owned(),
                url: None,
                title: None,
                feed_type: None,
                poll_interval: Some(60),
                active: false,
                pause: true,
                include_shorts: false,
                no_include_shorts: true,
                fetch_full_content: false,
                no_fetch_full_content: false,
                show_in_inbox: false,
                no_show_in_inbox: false,
                playback_speed: None,
                clear_playback_speed: false,
                auto_download: false,
                no_auto_download: false,
                skip_intro: None,
                skip_ending: None,
                skip_silence: None,
                volume_boost: None,
                new_episodes_action: None,
                include_filter: None,
                exclude_filter: None,
                min_duration: None,
                clear_min_duration: false,
                poll: false,
                json: false,
            }),
        })
    );

    let refresh_all = Cli::try_parse_from(["roche", "feeds", "refresh", "--all"]).unwrap();
    assert_eq!(
        refresh_all.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Refresh { target: None, all: true, json: false }),
        })
    );

    let rm_cmd = Cli::try_parse_from(["roche", "feeds", "rm", "abc123"]).unwrap();
    assert_eq!(
        rm_cmd.command,
        Some(Command::Feeds { action: Some(FeedCommand::Remove { target: "abc123".to_owned() }) })
    );

    assert!(Cli::try_parse_from(["roche", "feeds", "update", "x", "--active", "--pause"]).is_err());
    assert!(
        Cli::try_parse_from([
            "roche",
            "feeds",
            "update",
            "x",
            "--include-shorts",
            "--no-include-shorts",
        ])
        .is_err()
    );
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_cli_feeds_add_file_update_refresh_and_remove_end_to_end() {
    use std::collections::HashMap;

    use crate::{
        config::NetworkMode, domain::FeedType, ingest::FeedFetcher, service::RocheService,
    };

    struct StaticFetcher(HashMap<String, String>);

    impl FeedFetcher for StaticFetcher {
        fn fetch_feed(&self, url: &url::Url) -> impl Future<Output = anyhow::Result<String>> {
            std::future::ready(
                self.0.get(url.as_str()).cloned().ok_or_else(|| anyhow::anyhow!("not found")),
            )
        }
    }

    let handle_url = "https://www.youtube.com/@3Blue1Brown";
    let feed_url_1 = "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw";
    let feed_url_2 = "https://www.youtube.com/feeds/videos.xml?channel_id=UCHnyfMqiRRG1u-2MsSQLbXA";
    let handle_html = r#"<!DOCTYPE html><html><head>
        <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/3b1b=s900">
        <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
    </head><body></body></html>"#;
    let atom_1 = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
            <title>3Blue1Brown</title>
            <entry>
                <yt:videoId>zqzk43bSdDI</yt:videoId>
                <title>Linear Algebra</title>
                <link rel="alternate" href="https://www.youtube.com/watch?v=zqzk43bSdDI"/>
                <author><name>3Blue1Brown</name></author>
                <published>2026-01-01T00:00:00Z</published>
            </entry>
        </feed>"#;
    let atom_2 = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
            <title>Veritasium</title>
        </feed>"#;

    let fetcher = StaticFetcher(HashMap::from([
        (handle_url.to_owned(), handle_html.to_owned()),
        (feed_url_1.to_owned(), atom_1.to_owned()),
        (feed_url_2.to_owned(), atom_2.to_owned()),
    ]));
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Add single YouTube @handle with --poll and --title
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::Add {
            sources: vec!["@3Blue1Brown".to_owned()],
            file: None,
            feed_type: None,
            title: Some("3Blue1Brown".to_owned()),
            description: None,
            include_shorts: false,
            fetch_full_content: false,
            hide_from_inbox: false,
            poll: true,
            json: true,
        },
    )
    .await
    .unwrap();

    let listed = service.feeds().list().await.unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].feed_type, FeedType::Youtube);
    assert_eq!(listed[0].url.as_str(), feed_url_1);
    assert!(!listed[0].include_shorts);
    assert_eq!(
        listed[0].thumbnail_url.as_deref(),
        Some("https://yt3.googleusercontent.com/ytc/3b1b=s900")
    );
    assert_eq!(listed[0].unread_count, 1);

    // 2. Bulk add via --file with comments, blank lines, one duplicate, and one new channel ID
    let tmp_path =
        std::env::temp_dir().join(format!("roche-cli-feeds-{}.txt", uuid::Uuid::new_v4()));
    tokio::fs::write(&tmp_path, "# YouTube channels\n\n@3Blue1Brown\nUCHnyfMqiRRG1u-2MsSQLbXA\n")
        .await
        .unwrap();
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::Add {
            sources: Vec::new(),
            file: Some(tmp_path.clone()),
            feed_type: None,
            title: None,
            description: None,
            include_shorts: true,
            fetch_full_content: false,
            hide_from_inbox: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    let _ = tokio::fs::remove_file(&tmp_path).await;

    let listed = service.feeds().list().await.unwrap();
    assert_eq!(listed.len(), 2);
    let veritasium = listed.iter().find(|f| f.url.as_str() == feed_url_2).unwrap();
    assert!(veritasium.include_shorts);

    // 3. Update by bare UC... channel ID to enable Shorts on 3Blue1Brown
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::Update {
            target: "UCYO_jab_esuFRV4b17AJtAw".to_owned(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: true,
            no_include_shorts: false,
            fetch_full_content: false,
            no_fetch_full_content: false,
            show_in_inbox: false,
            no_show_in_inbox: false,
            playback_speed: None,
            clear_playback_speed: false,
            auto_download: false,
            no_auto_download: false,
            skip_intro: None,
            skip_ending: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration: None,
            clear_min_duration: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    let updated_3b1b = service
        .feeds()
        .list()
        .await
        .unwrap()
        .into_iter()
        .find(|f| f.url.as_str() == feed_url_1)
        .unwrap();
    assert!(updated_3b1b.include_shorts);

    // 4. Reject --title with multiple sources and reject offline --poll
    let multi_title_err = feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::Add {
            sources: vec!["@a".to_owned(), "@b".to_owned()],
            file: None,
            feed_type: None,
            title: Some("Nope".to_owned()),
            description: None,
            include_shorts: false,
            fetch_full_content: false,
            hide_from_inbox: false,
            poll: false,
            json: false,
        },
    )
    .await
    .unwrap_err();
    assert!(multi_title_err.to_string().contains("--title"));

    let offline_poll_err = feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Refresh { target: None, all: true, json: false },
    )
    .await
    .unwrap_err();
    assert!(offline_poll_err.to_string().contains("offline"));

    // 5. Remove by title
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::Remove { target: "3Blue1Brown".to_owned() },
    )
    .await
    .unwrap();
    let remaining = service.feeds().list().await.unwrap();
    assert_eq!(remaining.len(), 1);
    assert_eq!(remaining[0].url.as_str(), feed_url_2);
}

#[test]
fn test_cli_parses_feeds_backfill_command_and_conflicts() {
    let single = Cli::try_parse_from(["roche", "feeds", "backfill", "3Blue1Brown"]).unwrap();
    assert_eq!(
        single.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Backfill {
                target: Some("3Blue1Brown".to_owned()),
                all: false,
                pages: 1,
                full: false,
                archive: false,
                json: false,
            }),
        })
    );

    let full_archive = Cli::try_parse_from([
        "roche",
        "feeds",
        "backfill",
        "--all",
        "--full",
        "--archive",
        "--json",
    ])
    .unwrap();
    assert_eq!(
        full_archive.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Backfill {
                target: None,
                all: true,
                pages: 1,
                full: true,
                archive: true,
                json: true,
            }),
        })
    );

    let paged =
        Cli::try_parse_from(["roche", "feeds", "backfill", "3Blue1Brown", "--pages", "5"]).unwrap();
    assert_eq!(
        paged.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Backfill {
                target: Some("3Blue1Brown".to_owned()),
                all: false,
                pages: 5,
                full: false,
                archive: false,
                json: false,
            }),
        })
    );

    assert!(Cli::try_parse_from(["roche", "feeds", "backfill", "x", "--all"]).is_err());
    assert!(
        Cli::try_parse_from(["roche", "feeds", "backfill", "x", "--full", "--pages", "3"]).is_err()
    );
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_cli_feeds_backfill_full_archive_all_and_offline_guard() {
    use std::collections::HashMap;

    use crate::{
        config::NetworkMode,
        db::{InboxState, ItemFilter, ItemStatusFilter},
        domain::FeedType,
        ingest::FeedFetcher,
        service::RocheService,
    };

    struct CliBackfillFetcher {
        html: HashMap<String, String>,
        cont: HashMap<String, String>,
    }

    impl FeedFetcher for CliBackfillFetcher {
        fn fetch_feed(&self, url: &url::Url) -> impl Future<Output = anyhow::Result<String>> {
            std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed: {url}")))
        }

        fn fetch_html(
            &self,
            url: &url::Url,
        ) -> impl Future<Output = anyhow::Result<Option<String>>> {
            std::future::ready(Ok(self.html.get(url.as_str()).cloned()))
        }

        fn post_json(
            &self,
            _url: &url::Url,
            json_body: &str,
        ) -> impl Future<Output = anyhow::Result<Option<String>>> {
            let parsed: serde_json::Value = serde_json::from_str(json_body).unwrap();
            let tok = parsed["continuation"].as_str().unwrap_or_default();
            std::future::ready(Ok(self.cont.get(tok).cloned()))
        }
    }

    let cid = "UCYO_jab_esuFRV4b17AJtAw";
    let browse_url = format!("https://www.youtube.com/channel/{cid}/videos");
    let page_1 = r#"<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"AIzaCliKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});</script></head><body><script>
        var ytInitialData = {
          "metadata": { "channelMetadataRenderer": { "title": "3Blue1Brown" } },
          "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
            "selected": true,
            "content": { "richGridRenderer": { "contents": [
              { "richItemRenderer": { "content": { "videoRenderer": {
                "videoId": "cliVid00001",
                "title": { "simpleText": "CLI Video 1" },
                "lengthText": { "simpleText": "10:00" }
              } } } },
              { "continuationItemRenderer": { "continuationEndpoint": {
                "continuationCommand": { "token": "CLI_PAGE_2" }
              } } }
            ] } }
          } }] } }
        };</script></body></html>"#;
    let page_2 = r#"{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[
        {"richItemRenderer":{"content":{"videoRenderer":{
            "videoId":"cliVid00002",
            "title":{"simpleText":"CLI Video 2"},
            "lengthText":{"simpleText":"20:00"}
        }}}}
    ]}}]}"#;

    let fetcher = CliBackfillFetcher {
        html: HashMap::from([(browse_url, page_1.to_owned())]),
        cont: HashMap::from([("CLI_PAGE_2".to_owned(), page_2.to_owned())]),
    };
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), fetcher, Config::default());

    let yt_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &url::Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}"))
                .unwrap(),
            Some("3Blue1Brown"),
            None,
        )
        .await
        .unwrap();
    // Non-YouTube feed should be skipped cleanly by `--all`
    let _rss_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &url::Url::parse("https://example.com/rss.xml").unwrap(),
            Some("Example RSS"),
            None,
        )
        .await
        .unwrap();

    // Offline mode must reject backfill
    let offline_err = feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Backfill {
            target: None,
            all: true,
            pages: 1,
            full: false,
            archive: false,
            json: true,
        },
    )
    .await
    .unwrap_err();
    assert!(offline_err.to_string().contains("offline"));

    // `--all --full --archive` paginates both pages and inserts as Dismissed
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::Backfill {
            target: None,
            all: true,
            pages: 1,
            full: true,
            archive: true,
            json: true,
        },
    )
    .await
    .unwrap();

    let items = service
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(yt_feed.id),
            status: Some(ItemStatusFilter::All),
            per_page: Some(20),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(items.items.len(), 2);
    assert!(items.items.iter().all(|i| i.inbox_state == InboxState::Dismissed));

    // Multi-token continuation cycle (P1 -> CYC_A -> CYC_B -> CYC_A) must stop cleanly with has_more = false
    let cyc_cid = "UCCycleCliTestChan000001";
    let cyc_browse = format!("https://www.youtube.com/channel/{cyc_cid}/videos");
    let cyc_p1 = r#"<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"AIzaCliCyc","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});</script></head><body><script>var ytInitialData={"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"cliCycVid01","title":{"simpleText":"Cyc 1"}}}}},{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"CLI_CYC_A"}}}}]}}}}]}}};</script></body></html>"#;
    let cyc_a = r#"{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"cliCycVid02","title":{"simpleText":"Cyc 2"}}}}},{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"CLI_CYC_B"}}}}]}}]}"#;
    let cyc_b = r#"{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"CLI_CYC_A"}}}}]}}]}"#;
    let cyc_fetcher = CliBackfillFetcher {
        html: HashMap::from([(cyc_browse, cyc_p1.to_owned())]),
        cont: HashMap::from([
            ("CLI_CYC_A".to_owned(), cyc_a.to_owned()),
            ("CLI_CYC_B".to_owned(), cyc_b.to_owned()),
        ]),
    };
    let cyc_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &url::Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cyc_cid}"
            ))
            .unwrap(),
            Some("Cycle Chan"),
            None,
        )
        .await
        .unwrap();
    let cyc_service = RocheService::new(db.clone(), cyc_fetcher, Config::default());
    let cyc_item =
        feeds::backfill_single_feed_cli(&cyc_service, &cyc_feed, 10, true, false, true).await;
    assert_eq!(cyc_item.error, None);
    assert_eq!(cyc_item.pages_fetched, 3);
    assert_eq!(cyc_item.inserted, 2);
    assert!(!cyc_item.has_more);
}

#[test]
fn test_cli_parses_feeds_refresh_avatars_command() {
    let all_default = Cli::try_parse_from(["roche", "feeds", "refresh-avatars"]).unwrap();
    assert_eq!(
        all_default.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::RefreshAvatars { target: None, force: false, json: false }),
        })
    );

    let targeted = Cli::try_parse_from([
        "roche",
        "feeds",
        "refresh-avatars",
        "3Blue1Brown",
        "--force",
        "--json",
    ])
    .unwrap();
    assert_eq!(
        targeted.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::RefreshAvatars {
                target: Some("3Blue1Brown".to_owned()),
                force: true,
                json: true,
            }),
        })
    );
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_cli_feeds_refresh_avatars_end_to_end_and_offline_guard() {
    use std::collections::HashMap;

    use crate::{
        config::NetworkMode, domain::FeedType, ingest::FeedFetcher, service::RocheService,
    };

    struct AvatarMockFetcher(HashMap<String, String>);

    impl FeedFetcher for AvatarMockFetcher {
        fn fetch_feed(&self, url: &url::Url) -> impl Future<Output = anyhow::Result<String>> {
            std::future::ready(
                self.0
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("unexpected {url}")),
            )
        }
    }

    let cid_1 = "UCYO_jab_esuFRV4b17AJtAw";
    let cid_2 = "UCTerminatedChanTest0002";
    let cid_3 = "UCFailingChanTest0000003";
    let avatar_1 = "https://yt3.googleusercontent.com/ytc/cli-3b1b=s900";
    let avatar_1_new = "https://yt3.googleusercontent.com/ytc/cli-3b1b-v2=s900";

    let fetcher = AvatarMockFetcher(HashMap::from([
        (
            format!("https://www.youtube.com/channel/{cid_1}"),
            format!(
                r#"<!DOCTYPE html><html><head><meta property="og:image" content="{avatar_1}"></head><body></body></html>"#
            ),
        ),
        (
            format!("https://www.youtube.com/channel/{cid_2}"),
            "<!DOCTYPE html><html><head><title>Deleted</title></head><body></body></html>"
                .to_owned(),
        ),
    ]));

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), fetcher, Config::default());

    let feed_1 = db
        .feeds()
        .create(
            FeedType::Youtube,
            &url::Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cid_1}"
            ))
            .unwrap(),
            Some("3Blue1Brown"),
            None,
        )
        .await
        .unwrap();
    let _feed_2 = db
        .feeds()
        .create(
            FeedType::Youtube,
            &url::Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cid_2}"
            ))
            .unwrap(),
            Some("Terminated Channel"),
            None,
        )
        .await
        .unwrap();

    // 1. Offline mode must reject refresh-avatars
    let offline_err = feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::RefreshAvatars { target: None, force: false, json: false },
    )
    .await
    .unwrap_err();
    assert!(offline_err.to_string().contains("offline"));

    // 2. Online bulk run updates feed_1 and succeeds (exit Ok) even though feed_2 is not_found
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Online,
        FeedCommand::RefreshAvatars { target: None, force: false, json: true },
    )
    .await
    .unwrap();
    assert_eq!(
        db.feeds().get(&feed_1.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_1)
    );

    // 3. Targeted `--force` updates existing avatar with fresh mock response
    let force_fetcher = AvatarMockFetcher(HashMap::from([(
        format!("https://www.youtube.com/channel/{cid_1}"),
        format!(
            r#"<!DOCTYPE html><html><head><meta property="og:image" content="{avatar_1_new}"></head><body></body></html>"#
        ),
    )]));
    let force_service = RocheService::new(db.clone(), force_fetcher, Config::default());
    feeds::run_feeds_action_with_service(
        &force_service,
        NetworkMode::Online,
        FeedCommand::RefreshAvatars {
            target: Some("3Blue1Brown".to_owned()),
            force: true,
            json: false,
        },
    )
    .await
    .unwrap();
    assert_eq!(
        db.feeds().get(&feed_1.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_1_new)
    );

    // 4. Upstream fetch failure causes non-zero exit (Err)
    let _feed_3 = db
        .feeds()
        .create(
            FeedType::Youtube,
            &url::Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cid_3}"
            ))
            .unwrap(),
            Some("Failing Channel"),
            None,
        )
        .await
        .unwrap();
    let fail_err = feeds::run_feeds_action_with_service(
        &force_service,
        NetworkMode::Online,
        FeedCommand::RefreshAvatars {
            target: Some("Failing Channel".to_owned()),
            force: false,
            json: true,
        },
    )
    .await
    .unwrap_err();
    assert!(fail_err.to_string().contains("failed"));
}

#[test]
fn test_cli_parses_feed_fetch_full_content_flags_and_conflicts() {
    let add_cmd = Cli::try_parse_from([
        "roche",
        "feeds",
        "add",
        "https://example.com/rss.xml",
        "--fetch-full-content",
    ])
    .unwrap();
    assert!(matches!(
        add_cmd.command,
        Some(Command::Feeds { action: Some(FeedCommand::Add { fetch_full_content: true, .. }) })
    ));

    let upd_on =
        Cli::try_parse_from(["roche", "feeds", "update", "Example", "--fetch-full-content"])
            .unwrap();
    assert!(matches!(
        upd_on.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update {
                fetch_full_content: true,
                no_fetch_full_content: false,
                ..
            }),
        })
    ));

    let upd_off =
        Cli::try_parse_from(["roche", "feeds", "update", "Example", "--no-fetch-full-content"])
            .unwrap();
    assert!(matches!(
        upd_off.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update {
                fetch_full_content: false,
                no_fetch_full_content: true,
                ..
            }),
        })
    ));

    assert!(
        Cli::try_parse_from([
            "roche",
            "feeds",
            "update",
            "Example",
            "--fetch-full-content",
            "--no-fetch-full-content",
        ])
        .is_err()
    );
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_cli_feeds_add_and_update_persist_fetch_full_content() {
    use std::future::Future;

    use crate::{config::NetworkMode, ingest::FeedFetcher, service::RocheService};

    struct NoopFetcher;
    impl FeedFetcher for NoopFetcher {
        fn fetch_feed(&self, url: &url::Url) -> impl Future<Output = anyhow::Result<String>> {
            std::future::ready(Err(anyhow::anyhow!("unexpected network call: {url}")))
        }
    }

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Add {
            sources: vec!["https://example.com/summary.xml".to_owned()],
            file: None,
            feed_type: Some(CliFeedType::Rss),
            title: Some("Summary Feed".to_owned()),
            description: None,
            include_shorts: false,
            fetch_full_content: true,
            hide_from_inbox: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();

    let feed = db.feeds().list().await.unwrap().into_iter().next().unwrap();
    assert!(feed.fetch_full_content);

    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Update {
            target: feed.id.clone(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: false,
            no_include_shorts: false,
            fetch_full_content: false,
            no_fetch_full_content: true,
            show_in_inbox: false,
            no_show_in_inbox: false,
            playback_speed: None,
            clear_playback_speed: false,
            auto_download: false,
            no_auto_download: false,
            skip_intro: None,
            skip_ending: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration: None,
            clear_min_duration: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().fetch_full_content);

    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Update {
            target: feed.id.clone(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: false,
            no_include_shorts: false,
            fetch_full_content: true,
            no_fetch_full_content: false,
            show_in_inbox: false,
            no_show_in_inbox: false,
            playback_speed: None,
            clear_playback_speed: false,
            auto_download: false,
            no_auto_download: false,
            skip_intro: None,
            skip_ending: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration: None,
            clear_min_duration: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    assert!(db.feeds().get(&feed.id).await.unwrap().unwrap().fetch_full_content);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_cli_feeds_update_podcast_settings_flags_and_clear() {
    use crate::{
        cli::args::{CliNewEpisodesAction, CliSkipSilence, CliVolumeBoost},
        config::NetworkMode,
        domain::{FeedType, NewEpisodesAction, VolumeBoost},
        ingest::OfflineFeedFetcher,
        service::RocheService,
    };

    // 1. Parse all podcast settings flags and verify conflict guards
    let parsed = Cli::try_parse_from([
        "roche",
        "feeds",
        "update",
        "pod-id",
        "--playback-speed",
        "1.5",
        "--auto-download",
        "--skip-intro",
        "15",
        "--skip-ending",
        "30",
        "--skip-silence",
        "on",
        "--volume-boost",
        "medium-boost",
        "--new-episodes-action",
        "queue_top",
        "--include-filter",
        "systems",
        "--exclude-filter",
        "trailer",
        "--min-duration",
        "600",
    ])
    .unwrap();
    assert_eq!(
        parsed.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update {
                target: "pod-id".to_owned(),
                url: None,
                title: None,
                feed_type: None,
                poll_interval: None,
                active: false,
                pause: false,
                include_shorts: false,
                no_include_shorts: false,
                fetch_full_content: false,
                no_fetch_full_content: false,
                show_in_inbox: false,
                no_show_in_inbox: false,
                playback_speed: Some(1.5),
                clear_playback_speed: false,
                auto_download: true,
                no_auto_download: false,
                skip_intro: Some(15),
                skip_ending: Some(30),
                skip_silence: Some(CliSkipSilence::On),
                volume_boost: Some(CliVolumeBoost::MediumBoost),
                new_episodes_action: Some(CliNewEpisodesAction::QueueTop),
                include_filter: Some("systems".to_owned()),
                exclude_filter: Some("trailer".to_owned()),
                min_duration: Some(600),
                clear_min_duration: false,
                poll: false,
                json: false,
            }),
        })
    );

    assert!(
        Cli::try_parse_from([
            "roche",
            "feeds",
            "update",
            "x",
            "--playback-speed",
            "1.5",
            "--clear-playback-speed",
        ])
        .is_err()
    );
    assert!(
        Cli::try_parse_from([
            "roche",
            "feeds",
            "update",
            "x",
            "--auto-download",
            "--no-auto-download",
        ])
        .is_err()
    );
    assert!(
        Cli::try_parse_from([
            "roche",
            "feeds",
            "update",
            "x",
            "--min-duration",
            "60",
            "--clear-min-duration",
        ])
        .is_err()
    );

    // 2. End-to-end execution: set then clear nullable podcast settings
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &url::Url::parse("https://pod.example.com/rss.xml").unwrap(),
            Some("Pod CLI"),
            None,
        )
        .await
        .unwrap();
    let service = RocheService::new(db.clone(), OfflineFeedFetcher, Config::default());

    let Some(Command::Feeds { action: Some(set_action) }) = parsed.command else {
        panic!("expected feeds update command");
    };
    let FeedCommand::Update {
        playback_speed,
        auto_download,
        skip_intro,
        skip_ending,
        skip_silence,
        volume_boost,
        new_episodes_action,
        include_filter,
        exclude_filter,
        min_duration,
        ..
    } = set_action
    else {
        panic!("expected update variant");
    };
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Update {
            target: feed.id.clone(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: false,
            no_include_shorts: false,
            fetch_full_content: false,
            no_fetch_full_content: false,
            show_in_inbox: false,
            no_show_in_inbox: false,
            playback_speed,
            clear_playback_speed: false,
            auto_download,
            no_auto_download: false,
            skip_intro,
            skip_ending,
            skip_silence,
            volume_boost,
            new_episodes_action,
            include_filter,
            exclude_filter,
            min_duration,
            clear_min_duration: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();

    let after_set = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert!(after_set.podcast_settings.auto_download_episodes);
    assert_eq!(after_set.podcast_settings.custom_playback_speed, Some(1.5));
    assert_eq!(after_set.podcast_settings.skip_intro_secs, 15);
    assert_eq!(after_set.podcast_settings.skip_ending_secs, 30);
    assert_eq!(after_set.podcast_settings.skip_silence, Some(true));
    assert_eq!(after_set.podcast_settings.volume_boost, Some(VolumeBoost::MediumBoost));
    assert_eq!(after_set.podcast_settings.new_episodes_action, NewEpisodesAction::QueueTop);
    assert_eq!(after_set.podcast_settings.include_filter, "systems");
    assert_eq!(after_set.podcast_settings.exclude_filter, "trailer");
    assert_eq!(after_set.podcast_settings.min_duration_secs, Some(600));
    assert_eq!(
        feeds::format_podcast_settings_summary(&after_set.podcast_settings),
        "speed=1.5x, auto_dl=on, skip=15s/30s, silence=on, boost=medium_boost, new=queue_top, min=600s, filtered"
    );

    // Clear nullable fields & disable auto_download
    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Update {
            target: feed.id.clone(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: false,
            no_include_shorts: false,
            fetch_full_content: false,
            no_fetch_full_content: false,
            show_in_inbox: false,
            no_show_in_inbox: false,
            playback_speed: None,
            clear_playback_speed: true,
            auto_download: false,
            no_auto_download: true,
            skip_intro: None,
            skip_ending: None,
            skip_silence: Some(CliSkipSilence::Inherit),
            volume_boost: Some(CliVolumeBoost::Default),
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration: None,
            clear_min_duration: true,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();

    let after_clear = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert!(!after_clear.podcast_settings.auto_download_episodes);
    assert_eq!(after_clear.podcast_settings.custom_playback_speed, None);
    assert_eq!(after_clear.podcast_settings.skip_silence, None);
    assert_eq!(after_clear.podcast_settings.volume_boost, None);
    assert_eq!(after_clear.podcast_settings.min_duration_secs, None);
    assert_eq!(after_clear.podcast_settings.skip_intro_secs, 15);

    // --volume-boost preset and default alias parse and persist cleanly
    let parsed_boost = Cli::try_parse_from([
        "roche",
        "feeds",
        "update",
        &feed.id,
        "--volume-boost",
        "light-reduction",
    ])
    .unwrap();
    let Some(Command::Feeds { action: Some(boost_cmd) }) = parsed_boost.command else {
        panic!("expected Feeds Update command");
    };
    feeds::run_feeds_action_with_service(&service, NetworkMode::Offline, boost_cmd).await.unwrap();
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().podcast_settings.volume_boost,
        Some(VolumeBoost::LightReduction)
    );

    // --skip-silence default alias, --volume-boost default, and --min-duration 0 clear cleanly
    let parsed_alias = Cli::try_parse_from([
        "roche",
        "feeds",
        "update",
        &feed.id,
        "--skip-silence",
        "default",
        "--volume-boost",
        "default",
        "--min-duration",
        "0",
    ])
    .unwrap();
    let Some(Command::Feeds { action: Some(alias_cmd) }) = parsed_alias.command else {
        panic!("expected Feeds Update command");
    };
    feeds::run_feeds_action_with_service(&service, NetworkMode::Offline, alias_cmd).await.unwrap();
    let after_zero = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_zero.podcast_settings.skip_silence, None);
    assert_eq!(after_zero.podcast_settings.volume_boost, None);
    assert_eq!(after_zero.podcast_settings.min_duration_secs, None);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_cli_feeds_add_and_update_persist_show_in_inbox() {
    use crate::{config::NetworkMode, ingest::OfflineFeedFetcher, service::RocheService};

    // 1. Parse flags & aliases and verify conflicts
    let add_hidden = Cli::try_parse_from([
        "roche",
        "feeds",
        "add",
        "https://muted-cli.example.com/rss.xml",
        "--hide-from-inbox",
    ])
    .unwrap();
    assert!(matches!(
        add_hidden.command,
        Some(Command::Feeds { action: Some(FeedCommand::Add { hide_from_inbox: true, .. }) })
    ));

    let add_alias = Cli::try_parse_from([
        "roche",
        "feeds",
        "add",
        "https://muted-cli.example.com/rss.xml",
        "--no-show-in-inbox",
    ])
    .unwrap();
    assert!(matches!(
        add_alias.command,
        Some(Command::Feeds { action: Some(FeedCommand::Add { hide_from_inbox: true, .. }) })
    ));

    let upd_on =
        Cli::try_parse_from(["roche", "feeds", "update", "Example", "--show-in-inbox"]).unwrap();
    assert!(matches!(
        upd_on.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update { show_in_inbox: true, no_show_in_inbox: false, .. }),
        })
    ));

    let upd_off =
        Cli::try_parse_from(["roche", "feeds", "update", "Example", "--no-show-in-inbox"]).unwrap();
    assert!(matches!(
        upd_off.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update { show_in_inbox: false, no_show_in_inbox: true, .. }),
        })
    ));

    let upd_off_alias =
        Cli::try_parse_from(["roche", "feeds", "update", "Example", "--hide-from-inbox"]).unwrap();
    assert!(matches!(
        upd_off_alias.command,
        Some(Command::Feeds {
            action: Some(FeedCommand::Update { show_in_inbox: false, no_show_in_inbox: true, .. }),
        })
    ));

    assert!(
        Cli::try_parse_from([
            "roche",
            "feeds",
            "update",
            "Example",
            "--show-in-inbox",
            "--no-show-in-inbox",
        ])
        .is_err()
    );

    // 2. End-to-end execution
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), OfflineFeedFetcher, Config::default());

    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Add {
            sources: vec!["https://muted-cli.example.com/rss.xml".to_owned()],
            file: None,
            feed_type: Some(CliFeedType::Rss),
            title: Some("Muted CLI Feed".to_owned()),
            description: None,
            include_shorts: false,
            fetch_full_content: false,
            hide_from_inbox: true,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    let feed = db.feeds().list().await.unwrap().into_iter().next().unwrap();
    assert!(!feed.show_in_inbox);

    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Update {
            target: feed.id.clone(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: false,
            no_include_shorts: false,
            fetch_full_content: false,
            no_fetch_full_content: false,
            show_in_inbox: true,
            no_show_in_inbox: false,
            playback_speed: None,
            clear_playback_speed: false,
            auto_download: false,
            no_auto_download: false,
            skip_intro: None,
            skip_ending: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration: None,
            clear_min_duration: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    assert!(db.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    feeds::run_feeds_action_with_service(
        &service,
        NetworkMode::Offline,
        FeedCommand::Update {
            target: feed.id.clone(),
            url: None,
            title: None,
            feed_type: None,
            poll_interval: None,
            active: false,
            pause: false,
            include_shorts: false,
            no_include_shorts: false,
            fetch_full_content: false,
            no_fetch_full_content: false,
            show_in_inbox: false,
            no_show_in_inbox: true,
            playback_speed: None,
            clear_playback_speed: false,
            auto_download: false,
            no_auto_download: false,
            skip_intro: None,
            skip_ending: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration: None,
            clear_min_duration: false,
            poll: false,
            json: true,
        },
    )
    .await
    .unwrap();
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);
}
