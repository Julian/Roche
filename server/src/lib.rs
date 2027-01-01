mod api;
pub(crate) mod backup;
pub mod bench;
pub mod cli;
pub(crate) mod config;
mod content;
pub(crate) mod db;
pub(crate) use roche_core::{domain, feeds, ranking};
pub(crate) mod import_antennapod;
pub(crate) mod import_docs;
mod ingest;
mod media;
mod scheduler;
mod service;
pub(crate) mod tailscale;
mod tui_rank;
mod util;
mod web;
mod workers;

pub(crate) struct RocheServer;

/// Composes all outbound network-capable subsystems for a [`RocheServer`] process.
///
/// Wraps [`config::NetworkMode`] so online production runs wire live adapters while offline runs
/// wire fail-closed null objects with zero outbound network or subprocess activity.
#[derive(Debug, Clone, Copy)]
struct NetworkRuntime(config::NetworkMode);

impl NetworkRuntime {
    const fn is_online(self) -> bool {
        matches!(self.0, config::NetworkMode::Online)
    }

    fn build_http_parts(
        self,
    ) -> anyhow::Result<(
        ingest::DynFeedFetcher,
        service::enrich::ArtistEnricher,
        service::DynLoungeTransport,
    )> {
        if !self.is_online() {
            return Ok((
                ingest::DynFeedFetcher::offline(),
                service::enrich::ArtistEnricher::disabled(),
                service::DynLoungeTransport::offline(),
            ));
        }
        let shared_client = content::SafeHttpClient::new(std::time::Duration::from_secs(30))?;
        let fetcher = ingest::DynFeedFetcher::http(ingest::HttpFeedFetcher::with_client(
            shared_client.clone(),
        ));
        let artist_enricher = if cfg!(test) {
            service::enrich::ArtistEnricher::disabled()
        } else {
            service::enrich::ArtistEnricher::online_with_client(&shared_client)
        };
        let lounge_transport = service::DynLoungeTransport::online()?;
        Ok((fetcher, artist_enricher, lounge_transport))
    }

    fn build_video_downloader(
        self,
        cfg: &config::Config,
        media_store: media::MediaStore,
    ) -> media::ytdlp::DynVideoDownloader {
        if self.is_online() {
            media::ytdlp::DynVideoDownloader::online(cfg.media.clone(), media_store)
        } else {
            media::ytdlp::DynVideoDownloader::offline()
        }
    }

    fn spawn_poll_scheduler(
        self,
        db: &db::Db,
        roche_service: &service::RocheService,
        shutdown: tokio_util::sync::CancellationToken,
    ) -> Option<tokio::task::JoinHandle<()>> {
        if !self.is_online() {
            tracing::info!("Offline mode enabled; background feed and board polling disabled");
            return None;
        }
        let poll_scheduler = scheduler::PollScheduler::with_arc_fetcher(
            db.clone(),
            std::sync::Arc::new(roche_service.fetcher()),
        )
        .with_feed_poll_locks(roche_service.feed_poll_locks())
        .with_poll_semaphore(roche_service.poll_semaphore())
        .with_media(
            roche_service.media_store(),
            roche_service.video_downloader(),
            roche_service.download_semaphore(),
        )
        .with_auto_download_videos(roche_service.config().media.auto_download_videos);
        Some(tokio::spawn(async move {
            if let Err(e) = poll_scheduler.run_until_shutdown(shutdown).await {
                tracing::error!(error = %e, "PollScheduler terminated with error");
            }
        }))
    }

    async fn inspect_tailscale_node(self, cfg: &config::Config) -> Option<tailscale::NodeIdentity> {
        if !self.is_online() {
            return None;
        }
        tailscale::inspect_local_node(&cfg.tailscale).await
    }

    async fn expose_tailscale_node(
        self,
        cfg: &config::Config,
        listen_cfg: &config::ServerConfig,
        ts_identity: &mut Option<tailscale::NodeIdentity>,
    ) {
        if !self.is_online() {
            return;
        }
        if let Some(identity) = ts_identity.as_mut() {
            let exposure =
                tailscale::expose_over_tailscale(&cfg.tailscale, &listen_cfg.host, cfg.server.port)
                    .await;
            identity.service_name = exposure.service_name;
            identity.node_https_port = exposure.node_https_port;
            let urls = identity.candidate_urls();
            if !urls.is_empty() {
                tracing::info!(
                    tailscale_https_urls = ?urls,
                    "Exposed Roche peer over Tailscale HTTPS"
                );
            }
        }
    }

    async fn discover_servers(self, cfg: &config::Config) -> Vec<tailscale::DiscoveredServer> {
        if !self.is_online() {
            return Vec::new();
        }
        tailscale::discover_on_tailnet(&cfg.tailscale, cfg.server.port).await
    }

    async fn inspect_tailscale_canonical_url(self, cfg: &config::Config) -> Option<String> {
        if !self.is_online() {
            return None;
        }
        tailscale::resolve_live_canonical_url(&cfg.tailscale, &cfg.server.host, cfg.server.port)
            .await
    }

    fn ensure_online_cli_action(self, flag: &str) -> anyhow::Result<()> {
        if self.is_online() {
            Ok(())
        } else {
            anyhow::bail!("Cannot use {flag} while server.network_mode is offline")
        }
    }
}

pub(crate) fn ensure_online_cli_action(
    mode: config::NetworkMode,
    action: &str,
) -> anyhow::Result<()> {
    NetworkRuntime(mode).ensure_online_cli_action(action)
}

impl RocheServer {
    pub async fn run(cfg: config::Config) -> anyhow::Result<()> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        let db = db::Db::connect(&cfg.storage.database_path).await?;
        let (listen_cfg, mut ts_identity) = Self::resolve_listen_config(&cfg, runtime).await?;

        let addr = listen_cfg.listen_addr();
        let listener = tokio::net::TcpListener::bind(&addr).await?;

        runtime.expose_tailscale_node(&cfg, &listen_cfg, &mut ts_identity).await;
        let bootstrap_canonical_url =
            ts_identity.as_ref().and_then(tailscale::NodeIdentity::canonical_url);

        let roche_service = Self::build_service(db.clone(), &cfg, runtime, ts_identity)?;
        let worker_mgr = workers::WorkerManager::new(
            db.clone(),
            cfg.sync.op_log_prune_after,
            cfg.storage.media_dir.clone(),
        )
        .with_download_dir(cfg.media.download_dir.clone())
        .with_backup(cfg.backup.clone());
        Self::prepare_startup_media(&worker_mgr, &roche_service.video_downloader()).await;

        if cfg.tailscale.enabled && !cfg.tailscale.auto_auth_users.is_empty() {
            tracing::info!(
                allowed_users = cfg.tailscale.auto_auth_users.len(),
                "tailscale.auto_auth_users enabled; ensure this is a single-user host fronted exclusively by `tailscale serve`"
            );
        }

        Self::maybe_issue_bootstrap_code(
            &roche_service,
            bootstrap_canonical_url.as_deref(),
            cfg.auth.pairing_code_ttl,
        )
        .await;

        let shutdown = tokio_util::sync::CancellationToken::new();
        let scheduler_handle = runtime.spawn_poll_scheduler(&db, &roche_service, shutdown.clone());

        let worker_shutdown = shutdown.clone();
        let worker_handle = tokio::spawn(async move {
            if let Err(e) = worker_mgr.run_all_until_shutdown(worker_shutdown).await {
                tracing::error!(error = %e, "WorkerManager terminated with error");
            }
        });

        let bg_service = roche_service.clone();
        roche_service.spawn_ep_cache_warm_immediate();
        let app = api::ApiRoutes::router_with_service(roche_service);

        tracing::info!(addr = %addr, "Roche server listening");
        let signal_shutdown = shutdown.clone();
        let serve_res = axum::serve(
            listener,
            app.into_make_service_with_connect_info::<std::net::SocketAddr>(),
        )
        .with_graceful_shutdown(async move {
            Self::shutdown_signal().await;
            signal_shutdown.cancel();
        })
        .await;

        shutdown.cancel();
        let _ = tokio::time::timeout(std::time::Duration::from_secs(15), async {
            let ((), _worker_res, drained) = tokio::join!(
                async {
                    if let Some(handle) = scheduler_handle {
                        let _ = handle.await;
                    }
                },
                worker_handle,
                bg_service.shutdown_background_tasks(std::time::Duration::from_secs(10)),
            );
            if !drained {
                tracing::warn!(
                    active = bg_service.background_task_count(),
                    "Timed out waiting for background service tasks during shutdown"
                );
            }
        })
        .await;
        if let Err(e) = db.run_pragma_optimize().await {
            tracing::warn!(error = %e, "PRAGMA optimize during shutdown failed");
        }
        serve_res?;
        Ok(())
    }

    fn build_service(
        db: db::Db,
        cfg: &config::Config,
        runtime: NetworkRuntime,
        ts_identity: Option<tailscale::NodeIdentity>,
    ) -> anyhow::Result<service::RocheService> {
        let (fetcher, artist_enricher, lounge_transport) = runtime.build_http_parts()?;
        let media_store = media::MediaStore::new(&cfg.storage.media_dir);
        let video_downloader = runtime.build_video_downloader(cfg, media_store.clone());
        let parts = service::ServiceRuntimeParts {
            media_store,
            fetcher,
            video_downloader,
            artist_enricher,
            lounge_transport,
        };
        Ok(service::RocheService::with_parts(db, cfg.clone(), parts)
            .with_node_identity(ts_identity))
    }

    /// Read-only inspection of the local Tailscale node to determine the bind address before
    /// binding `TcpListener` (never mutates `tailscale serve` prior to successful bind).
    async fn resolve_listen_config(
        cfg: &config::Config,
        runtime: NetworkRuntime,
    ) -> anyhow::Result<(config::ServerConfig, Option<tailscale::NodeIdentity>)> {
        let ts_identity = runtime.inspect_tailscale_node(cfg).await;
        let listen_host = if cfg.server.host.trim().eq_ignore_ascii_case("tailscale") {
            let ts_ip = ts_identity.as_ref().and_then(|id| id.ipv4.as_deref()).ok_or_else(|| {
                anyhow::anyhow!(
                    "`--host tailscale` requested, but no active Tailscale IPv4 address was found"
                )
            })?;
            ts_ip.to_string()
        } else {
            cfg.server.host.clone()
        };
        let listen_cfg = config::ServerConfig {
            host: listen_host,
            port: cfg.server.port,
            network_mode: cfg.server.network_mode,
        };
        Ok((listen_cfg, ts_identity))
    }

    async fn prepare_startup_media(
        worker_mgr: &workers::WorkerManager,
        video_downloader: &media::ytdlp::DynVideoDownloader,
    ) {
        if let Err(e) = worker_mgr.cleanup_startup_partials().await {
            tracing::warn!(error = %e, "Startup partial media cleanup failed");
        }
        match video_downloader.check_version().await {
            Ok(Some(ver)) => tracing::info!(ytdlp_version = %ver, "Detected yt-dlp binary"),
            Ok(None) => {}
            Err(e) => tracing::debug!(error = %e, "yt-dlp binary unavailable at startup"),
        }
    }

    async fn maybe_issue_bootstrap_code(
        roche_service: &service::RocheService,
        canonical_url: Option<&str>,
        pairing_code_ttl: u64,
    ) {
        let stderr_is_tty = std::io::IsTerminal::is_terminal(&std::io::stderr());
        Self::maybe_issue_bootstrap_code_with_tty(
            roche_service,
            canonical_url,
            pairing_code_ttl,
            stderr_is_tty,
        )
        .await;
    }

    async fn maybe_issue_bootstrap_code_with_tty(
        roche_service: &service::RocheService,
        canonical_url: Option<&str>,
        pairing_code_ttl: u64,
        stderr_is_tty: bool,
    ) {
        match roche_service.auth().count_devices().await {
            Ok(0) if !stderr_is_tty => {
                tracing::info!(
                    "No paired devices found; skipping bootstrap pairing code on non-interactive stderr (run `roche pair` to mint a code)"
                );
            }
            Ok(0) => match roche_service.auth().issue_pairing_code().await {
                Ok(code) => {
                    let ttl = format_pairing_ttl(pairing_code_ttl);
                    if let Some(url) = canonical_url {
                        eprintln!("Bootstrap pairing bundle (valid {ttl}): {url}#{code}");
                    } else {
                        eprintln!("Bootstrap pairing code (valid {ttl}): {code}");
                    }
                    tracing::info!(
                        ttl = %ttl,
                        "No paired devices found; generated bootstrap pairing code (valid {ttl}; run `roche pair` to mint a new code)"
                    );
                }
                Err(e) => {
                    tracing::error!(error = %e, "Failed to generate bootstrap device pairing code");
                }
            },
            Ok(_) => {
                tracing::info!(
                    "Paired devices exist; run `roche pair` to generate a new pairing code"
                );
            }
            Err(e) => {
                tracing::error!(
                    error = %e,
                    "Failed to count paired devices; skipping bootstrap pairing code generation"
                );
            }
        }
    }

    async fn shutdown_signal() {
        let ctrl_c = async {
            if let Err(e) = tokio::signal::ctrl_c().await {
                tracing::error!(error = %e, "Failed to listen for Ctrl+C signal");
            }
        };

        #[cfg(unix)]
        let terminate = async {
            match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
                Ok(mut sig) => {
                    sig.recv().await;
                }
                Err(e) => {
                    tracing::error!(error = %e, "Failed to listen for SIGTERM signal");
                    std::future::pending::<()>().await;
                }
            }
        };

        #[cfg(not(unix))]
        let terminate = std::future::pending::<()>();

        tokio::select! {
            () = ctrl_c => {}
            () = terminate => {}
        }

        tracing::info!("Shutdown signal received, stopping server");
    }

    pub(crate) async fn connect_db(cfg: &config::Config) -> anyhow::Result<db::Db> {
        db::Db::connect(&cfg.storage.database_path).await
    }

    pub(crate) async fn connect_service(
        cfg: &config::Config,
    ) -> anyhow::Result<service::RocheService> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        let db = Self::connect_db(cfg).await?;
        Self::build_service(db, cfg, runtime, None)
    }

    pub async fn issue_pairing_code(cfg: &config::Config) -> anyhow::Result<String> {
        let db = Self::connect_db(cfg).await?;
        Ok(service::create_pairing_code(db.auth(), cfg.auth.pairing_code_ttl).await?)
    }

    pub async fn list_devices(cfg: &config::Config) -> anyhow::Result<Vec<db::DeviceToken>> {
        let db = Self::connect_db(cfg).await?;
        Ok(db.auth().list_devices().await?)
    }

    pub async fn revoke_device(cfg: &config::Config, device_id: &str) -> anyhow::Result<bool> {
        let db = Self::connect_db(cfg).await?;
        Ok(db.auth().revoke_device(device_id).await?)
    }

    pub async fn import_opml_file(
        cfg: &config::Config,
        path: &std::path::Path,
        poll: bool,
    ) -> anyhow::Result<usize> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        if poll {
            runtime.ensure_online_cli_action("--poll")?;
        }
        let bytes = tokio::fs::read(path).await?;
        let opml_str = roche_core::http_body::decode_xml_or_text_owned(bytes, None);
        let service = Self::connect_service(cfg).await?;
        let outcome = service.feeds().import_opml_detailed(opml_str).await?;
        let count = outcome.feeds.len();
        if poll && !outcome.feeds.is_empty() {
            service
                .feeds()
                .poll_feeds_concurrently_with_auto_detect(
                    outcome.feeds,
                    outcome.auto_detect_podcast_feed_ids,
                )
                .await;
        }
        Ok(count)
    }

    pub async fn import_antennapod_file(
        cfg: &config::Config,
        path: &std::path::Path,
        dry_run: bool,
        poll: bool,
    ) -> anyhow::Result<feeds::AntennaPodImportReport> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        if poll && !dry_run {
            runtime.ensure_online_cli_action("--poll")?;
        }
        let db = Self::connect_db(cfg).await?;
        let report = import_antennapod::import_antennapod_db(&db, path, dry_run).await?;
        if poll && !dry_run && report.feeds_created > 0 {
            let service = Self::build_service(db, cfg, runtime, None)?;
            let active_podcasts: Vec<db::Feed> = service
                .feeds()
                .list()
                .await?
                .into_iter()
                .filter(|f| f.is_active && f.feed_type == domain::FeedType::Podcast)
                .collect();
            if !active_podcasts.is_empty() {
                service.feeds().poll_feeds_concurrently(active_podcasts).await;
            }
        }
        Ok(report)
    }

    pub async fn export_opml(cfg: &config::Config) -> anyhow::Result<String> {
        let db = Self::connect_db(cfg).await?;
        Ok(service::FeedService::export_opml_from_db(&db).await?)
    }

    pub async fn import_local_documents(
        cfg: &config::Config,
        manifest: &import_docs::LocalDocsImportManifest,
        opts: &import_docs::LocalDocsImportOptions,
    ) -> anyhow::Result<import_docs::LocalDocsImportReport> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        if opts.enrich {
            runtime.ensure_online_cli_action("--enrich")?;
        }
        let db = Self::connect_db(cfg).await?;
        let media_store = media::MediaStore::new(&cfg.storage.media_dir);
        import_docs::import_local_documents(&db, &media_store, manifest, opts).await
    }

    pub async fn discover_servers(
        cfg: &config::Config,
    ) -> anyhow::Result<Vec<tailscale::DiscoveredServer>> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        Ok(runtime.discover_servers(cfg).await)
    }

    pub async fn inspect_tailscale_canonical_url(cfg: &config::Config) -> Option<String> {
        let runtime = NetworkRuntime(cfg.server.network_mode);
        runtime.inspect_tailscale_canonical_url(cfg).await
    }
}

fn format_pairing_ttl(seconds: u64) -> String {
    if seconds >= 3600 && seconds.is_multiple_of(3600) {
        format!("{}h", seconds / 3600)
    } else if seconds >= 60 && seconds.is_multiple_of(60) {
        format!("{}m", seconds / 60)
    } else {
        format!("{seconds}s")
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    struct NoopFetcher;

    impl ingest::FeedFetcher for NoopFetcher {
        fn fetch_feed(
            &self,
            _url: &url::Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> {
            std::future::ready(Ok(String::new()))
        }
    }

    #[test]
    fn test_format_pairing_ttl() {
        assert_eq!(format_pairing_ttl(45), "45s");
        assert_eq!(format_pairing_ttl(60), "1m");
        assert_eq!(format_pairing_ttl(90), "90s");
        assert_eq!(format_pairing_ttl(300), "5m");
        assert_eq!(format_pairing_ttl(3600), "1h");
        assert_eq!(format_pairing_ttl(7200), "2h");
    }

    #[tokio::test]
    async fn test_maybe_issue_bootstrap_code_gates_on_tty() {
        let db = db::Db::connect("sqlite::memory:").await.unwrap();
        let mut cfg = config::Config::default();
        cfg.auth.pairing_code_ttl = 120;
        let ttl = cfg.auth.pairing_code_ttl;
        let svc = service::RocheService::new(db.clone(), NoopFetcher, cfg);

        RocheServer::maybe_issue_bootstrap_code_with_tty(
            &svc,
            Some("https://roche.tail9876.ts.net"),
            ttl,
            false,
        )
        .await;
        assert!(
            db.auth().active_pairing_code_hash().await.unwrap().is_none(),
            "non-TTY startup must not mint an unprintable pairing code"
        );

        RocheServer::maybe_issue_bootstrap_code_with_tty(
            &svc,
            Some("https://roche.tail9876.ts.net"),
            ttl,
            true,
        )
        .await;
        assert!(
            db.auth().active_pairing_code_hash().await.unwrap().is_some(),
            "TTY startup with zero devices should mint a bootstrap pairing code"
        );
    }

    #[tokio::test]
    async fn test_run_binds_listener_before_spawning_background_workers() {
        let occupied = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let occupied_port = occupied.local_addr().unwrap().port();

        let temp_dir =
            std::env::temp_dir().join(format!("roche-bind-order-{}", uuid::Uuid::new_v4()));
        tokio::fs::create_dir_all(&temp_dir).await.unwrap();
        let db_path = temp_dir.join("roche.db");
        let media_dir = temp_dir.join("media");

        let db = db::Db::connect(&db_path).await.unwrap();
        sqlx::query(
            "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, recorded_at)
             VALUES (
                 'item',
                 'pre-bind-stale',
                 strftime('%Y-%m-%dT%H:%M:%SZ', 'now', '-60 days'),
                 strftime('%Y-%m-%dT%H:%M:%SZ', 'now', '-60 days')
             )",
        )
        .execute(db.pool())
        .await
        .unwrap();
        drop(db);

        let mut cfg = config::Config::default();
        cfg.server.host = "127.0.0.1".to_string();
        cfg.server.port = occupied_port;
        cfg.storage.database_path = db_path.clone();
        cfg.media.download_dir = media_dir.join("downloads");
        cfg.storage.media_dir = media_dir;
        cfg.media.ytdlp_path = temp_dir.join("nonexistent-yt-dlp");
        cfg.tailscale.enabled = false;

        let run_res = RocheServer::run(cfg).await;
        assert!(run_res.is_err(), "expected TcpListener::bind failure on occupied port");
        drop(occupied);

        // Give any mistakenly spawned task a brief moment to run if it had been started.
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;

        let check_db = db::Db::connect(&db_path).await.unwrap();
        let stale_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM sync_tombstones WHERE natural_key = 'pre-bind-stale'",
        )
        .fetch_one(check_db.pool())
        .await
        .unwrap();
        assert_eq!(stale_count, 1, "worker must not prune sync_tombstones when bind fails");
        assert!(check_db.auth().active_pairing_code_hash().await.unwrap().is_none());

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn test_prepare_tailscale_clears_node_https_port_when_serve_fails() {
        use std::os::unix::fs::PermissionsExt;

        let temp_dir = std::env::temp_dir().join(format!("roche-ts-prep-{}", uuid::Uuid::new_v4()));
        tokio::fs::create_dir_all(&temp_dir).await.unwrap();
        let status_json = r#"{
          "BackendState": "Running",
          "MagicDNSSuffix": "tail9876.ts.net",
          "Self": {
            "HostName": "mac-mini",
            "DNSName": "mac-mini.tail9876.ts.net.",
            "TailscaleIPs": ["100.64.0.12"],
            "Online": true
          }
        }"#;
        let status_file = temp_dir.join("status.json");
        tokio::fs::write(&status_file, status_json).await.unwrap();

        let script_path = temp_dir.join("fake-tailscale.sh");
        let script = format!(
            "#!/bin/sh\n\
             if [ \"$1\" = \"status\" ]; then\n\
               cat \"{}\"\n\
               exit 0\n\
             fi\n\
             echo \"HTTPS not enabled\" >&2\n\
             exit 1\n",
            status_file.display()
        );
        tokio::fs::write(&script_path, script).await.unwrap();
        tokio::fs::set_permissions(&script_path, std::fs::Permissions::from_mode(0o700))
            .await
            .unwrap();

        let mut cfg = config::Config::default();
        cfg.tailscale.enabled = true;
        cfg.tailscale.tailscale_bin = script_path;
        cfg.tailscale.advertise_service = Some("svc:roche".to_string());

        let runtime = NetworkRuntime(cfg.server.network_mode);
        let (listen_cfg, mut ts_identity) =
            RocheServer::resolve_listen_config(&cfg, runtime).await.unwrap();
        runtime.expose_tailscale_node(&cfg, &listen_cfg, &mut ts_identity).await;
        let identity = ts_identity.unwrap();
        assert_eq!(identity.node_https_port, None);
        assert!(identity.node_https_url().is_none());
        assert_eq!(identity.candidate_urls(), Vec::<String>::new());
        assert!(identity.canonical_url().is_none());

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn test_run_does_not_delete_staging_dirs_or_expose_tailscale_when_bind_fails() {
        let occupied = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let occupied_port = occupied.local_addr().unwrap().port();

        let temp_dir =
            std::env::temp_dir().join(format!("roche-bind-safe-{}", uuid::Uuid::new_v4()));
        let media_dir = temp_dir.join("media");
        let downloads_dir = media_dir.join("downloads");
        let active_staging = downloads_dir.join(".tmp-live-download");
        tokio::fs::create_dir_all(&active_staging).await.unwrap();
        let sentinel = active_staging.join("video.mp4.part");
        tokio::fs::write(&sentinel, b"in-flight").await.unwrap();

        let mut cfg = config::Config::default();
        cfg.server.host = "127.0.0.1".to_string();
        cfg.server.port = occupied_port;
        cfg.storage.database_path = temp_dir.join("roche.db");
        cfg.storage.media_dir = media_dir;
        cfg.media.download_dir = downloads_dir;
        cfg.media.ytdlp_path = temp_dir.join("nonexistent-yt-dlp");
        cfg.tailscale.enabled = false;

        assert!(RocheServer::run(cfg).await.is_err());
        drop(occupied);

        assert!(
            sentinel.exists(),
            "startup media cleanup must NOT run when TcpListener::bind fails"
        );
        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn test_load_want_ranking_inputs_is_read_only_for_missing_queue() {
        let db = db::Db::connect("sqlite::memory:").await.unwrap();
        let svc = service::CatalogService::new(&db);

        // Missing want queue must return NotFound without creating a persistent `want:*` row
        assert!(svc.get_ranked_collection("nonexistent-queue", true).await.is_err());
        assert!(!svc.can_rank_collection("nonexistent-queue", true).await.unwrap());
        let exists: Option<String> = sqlx::query_scalar(
            "SELECT collection_id FROM collection_specs WHERE slug = 'want:nonexistent_queue'",
        )
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(exists.is_none(), "read-only GET ranking must not insert collection_specs rows");
    }

    #[tokio::test]
    async fn test_offline_runtime_wires_null_objects_and_skips_network_subsystems() {
        use ingest::FeedFetcher as _;

        let mut cfg = config::Config::default();
        cfg.server.network_mode = config::NetworkMode::Offline;
        cfg.tailscale.enabled = true;

        let runtime = NetworkRuntime(cfg.server.network_mode);
        let (listen_cfg, ts_identity) =
            RocheServer::resolve_listen_config(&cfg, runtime).await.unwrap();
        assert_eq!(listen_cfg.network_mode, config::NetworkMode::Offline);
        assert!(ts_identity.is_none());
        assert!(RocheServer::inspect_tailscale_canonical_url(&cfg).await.is_none());
        assert_eq!(RocheServer::discover_servers(&cfg).await.unwrap().len(), 0);

        let import_poll_err =
            RocheServer::import_opml_file(&cfg, std::path::Path::new("unused.opml"), true)
                .await
                .unwrap_err();
        assert!(import_poll_err.to_string().contains("--poll"));

        let manifest = import_docs::LocalDocsImportManifest::default();
        let enrich_opts = import_docs::LocalDocsImportOptions {
            enrich: true,
            ..import_docs::LocalDocsImportOptions::default()
        };
        let import_docs_err =
            RocheServer::import_local_documents(&cfg, &manifest, &enrich_opts).await.unwrap_err();
        assert!(import_docs_err.to_string().contains("--enrich"));

        let db = db::Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheServer::build_service(db.clone(), &cfg, runtime, None).unwrap();
        let shutdown = tokio_util::sync::CancellationToken::new();
        assert!(runtime.spawn_poll_scheduler(&db, &service, shutdown).is_none());
        assert_eq!(service.video_downloader().check_version().await.unwrap(), None);

        let url =
            url::Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890")
                .unwrap();
        let err = service.fetcher().fetch_feed(&url).await.unwrap_err();
        assert!(err.to_string().contains("offline mode"), "unexpected error: {err}");
        let html_err = service.fetcher().fetch_html(&url).await.unwrap_err();
        assert!(html_err.to_string().contains("offline mode"), "unexpected error: {html_err}");
        let pdf_err = service.fetcher().fetch_pdf(&url).await.unwrap_err();
        assert!(pdf_err.to_string().contains("offline mode"), "unexpected error: {pdf_err}");

        let dl_err = service
            .video_downloader()
            .download_for_item(&db.media(), "item-offline", &url)
            .await
            .unwrap_err();
        assert!(dl_err.to_string().contains("offline mode"), "unexpected error: {dl_err}");
    }
}
