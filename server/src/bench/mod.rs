//! Melpomene Worker Protocol v1 Rust benchmark suite (`roche-bench`) and deterministic Tier 0
//! fixture generator for Roche Server & `roche-core`.

use std::{
    fs,
    path::{Path, PathBuf},
    rc::Rc,
    time::Duration,
};

use anyhow::{Context, Result};
use clap::{Parser, Subcommand};

use crate::db::Db;

pub mod cases;
pub mod fixture;
pub mod mel_suite;

use cases::{register_case_metas, register_cases};
use fixture::{
    BenchScale, DEFAULT_SEED, ensure_cached_fixture, generate_fixture_at, inspect_fixture_handles,
};
use tokio::runtime::Runtime;

const DEFAULT_CACHE_DIR: &str = ".cache/benchmarks";

#[derive(Debug, Parser)]
#[command(name = "roche-bench", about = "Melpomene benchmark suite for Roche Server")]
struct BenchCli {
    #[command(subcommand)]
    command: BenchCommand,
}

#[derive(Debug, Subcommand)]
enum BenchCommand {
    /// Generate a deterministic production-scale synthetic Server SQLite fixture database.
    #[command(args_override_self = true)]
    Generate {
        /// Target scale: small (2k), medium (25k), prod (110k), xl (250k), or integer >= 100.
        #[arg(long, default_value = "prod")]
        scale: BenchScale,
        /// Output SQLite database file path.
        #[arg(long)]
        out: PathBuf,
        /// Deterministic PRNG seed.
        #[arg(long, default_value_t = DEFAULT_SEED)]
        seed: u64,
        /// Force rebuild even when the target fixture already exists.
        #[arg(long)]
        rebuild: bool,
    },
    /// Run the Tier 1 Rust benchmark suite over Melpomene Worker Protocol v1 (JSONL stdin/stdout).
    #[command(args_override_self = true)]
    Run {
        /// Optional path to an existing SQLite database fixture (overrides `--cache-dir`).
        #[arg(long)]
        fixture: Option<PathBuf>,
        /// Target synthetic scale when using cached fixture generation.
        #[arg(long, default_value = "prod")]
        scale: BenchScale,
        /// Directory for cached synthetic fixtures.
        #[arg(long, default_value = DEFAULT_CACHE_DIR)]
        cache_dir: PathBuf,
        /// Deterministic PRNG seed.
        #[arg(long, default_value_t = DEFAULT_SEED)]
        seed: u64,
        /// Force rebuild of the cached fixture before benchmarking.
        #[arg(long)]
        rebuild: bool,
    },
}

/// CLI entrypoint for the `roche-bench` binary.
pub fn main() -> Result<()> {
    let cli = BenchCli::parse();
    let rt = Rc::new(
        tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .context("Failed to build Tokio runtime for roche-bench")?,
    );

    match cli.command {
        BenchCommand::Generate { scale, out, seed, rebuild } => {
            let handles = rt.block_on(generate_fixture_at(&out, scale, seed, rebuild))?;
            println!(
                "Generated server fixture {} (scale={}, entries={}, feeds={}, tags={}, logs={}, rebroadcasts={}, simulcasts={}, comparisons={})",
                out.display(),
                scale.label(),
                handles.total_entries,
                handles.feed_count,
                handles.tag_count,
                handles.consumption_log_count,
                handles.rebroadcast_count,
                handles.simulcast_count,
                handles.comparison_count,
            );
            Ok(())
        }
        BenchCommand::Run { fixture, scale, cache_dir, seed, rebuild } => {
            let mut db_session: Option<DbSession> = None;
            let worker_res = mel_suite::run_with(|init, suite| -> Result<()> {
                if init.is_list() {
                    register_case_metas(suite);
                    return Ok(());
                }
                let needs_db = cases::ALL_CASES
                    .iter()
                    .any(|meta| meta.kind.uses_db() && init.selected(meta.id));
                let db_handles = if needs_db {
                    let source_db_path = match &fixture {
                        Some(path) => path.clone(),
                        None => {
                            rt.block_on(ensure_cached_fixture(&cache_dir, scale, seed, rebuild))?
                        }
                    };
                    let (guard, scratch_db_path) = copy_sqlite_to_scratch(&source_db_path)?;
                    let db = Rc::new(rt.block_on(Db::connect(&scratch_db_path))?);
                    // Register RAII ownership before `inspect_fixture_handles` so any subsequent
                    // error or panic unwind always closes `Db` strictly before removing the temp dir.
                    db_session = Some(DbSession {
                        db: Some(Rc::clone(&db)),
                        _guard: guard,
                        rt: Rc::clone(&rt),
                    });
                    let handles = Rc::new(
                        rt.block_on(inspect_fixture_handles(&scratch_db_path, scale.entries()))?,
                    );
                    Some((db, handles))
                } else {
                    None
                };
                register_cases(init, suite, &rt, db_handles.as_ref(), scale.entries())
            });

            drop(db_session);
            worker_res.map_err(|err| anyhow::anyhow!("{err}"))
        }
    }
}

/// RAII owner ensuring `Db::close()` executes on `rt` strictly before `TempDirGuard` removes the
/// scratch directory (on normal exit, error return, and panic unwind).
struct DbSession {
    db: Option<Rc<Db>>,
    _guard: TempDirGuard,
    rt: Rc<Runtime>,
}

impl Drop for DbSession {
    fn drop(&mut self) {
        if let Some(db_rc) = self.db.take() {
            match Rc::try_unwrap(db_rc) {
                Ok(db) => self.rt.block_on(db.close()),
                Err(shared) => {
                    let refs = Rc::strong_count(&shared);
                    debug_assert_eq!(refs, 1, "stray Rc<Db> references ({refs}) during drop");
                    eprintln!(
                        "roche-bench warning: DbSession dropped with {refs} live Rc<Db> references"
                    );
                }
            }
        }
    }
}

/// RAII guard that recursively deletes a per-run benchmark scratch directory on both normal exit
/// and error unwinding.
struct TempDirGuard {
    path: PathBuf,
}

impl TempDirGuard {
    fn create(prefix: &str) -> Result<Self> {
        let dir = tempfile::Builder::new()
            .prefix(prefix)
            .tempdir()
            .context("Failed to create temporary benchmark scratch directory")?;
        Ok(Self { path: dir.keep() })
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        for attempt in 0..5 {
            if fs::remove_dir_all(&self.path).is_ok() || !self.path.exists() {
                return;
            }
            if attempt < 4 {
                std::thread::sleep(Duration::from_millis(5));
            }
        }
    }
}

fn append_sqlite_suffix(base: &Path, suffix: &str) -> PathBuf {
    let mut os = base.as_os_str().to_os_string();
    os.push(suffix);
    PathBuf::from(os)
}

fn make_scratch_file_writable(path: &Path) -> Result<()> {
    let mut perms = fs::metadata(path)
        .with_context(|| format!("Failed to read metadata for scratch file {}", path.display()))?
        .permissions();
    if perms.readonly() {
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt as _;
            perms.set_mode(perms.mode() | 0o600);
        }
        #[cfg(not(unix))]
        {
            #[allow(clippy::permissions_set_readonly_false)]
            perms.set_readonly(false);
        }
        fs::set_permissions(path, perms)
            .with_context(|| format!("Failed to make scratch file writable {}", path.display()))?;
    }
    Ok(())
}

/// Copies an immutable source SQLite fixture (and optional `-wal`/`-shm` sidecars) into a fresh
/// per-run temp directory so benchmark runs never mutate `.cache/benchmarks/*.db` or `--fixture`.
fn copy_sqlite_to_scratch(source_db: &Path) -> Result<(TempDirGuard, PathBuf)> {
    anyhow::ensure!(
        source_db.is_file(),
        "Benchmark fixture database not found: {}",
        source_db.display()
    );
    let guard = TempDirGuard::create("roche-server-bench-run-")?;
    let scratch_db = guard.path().join("bench.db");
    fs::copy(source_db, &scratch_db).with_context(|| {
        format!("Failed to copy fixture {} to {}", source_db.display(), scratch_db.display())
    })?;
    make_scratch_file_writable(&scratch_db)?;

    for suffix in ["-wal", "-shm"] {
        let src_sidecar = append_sqlite_suffix(source_db, suffix);
        if src_sidecar.is_file() {
            let dst_sidecar = append_sqlite_suffix(&scratch_db, suffix);
            fs::copy(&src_sidecar, &dst_sidecar).with_context(|| {
                format!(
                    "Failed to copy fixture sidecar {} to {}",
                    src_sidecar.display(),
                    dst_sidecar.display()
                )
            })?;
            make_scratch_file_writable(&dst_sidecar)?;
        }
    }

    Ok((guard, scratch_db))
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::{collections::HashSet, path::PathBuf, rc::Rc};

    use clap::Parser as _;
    use tempfile::TempDir;

    use super::{
        BenchCli, BenchCommand,
        cases::{
            ALL_CASES, CoreBenchCorpus, execute_case_once, invalidate_read_caches,
            register_case_metas, register_cases,
        },
        copy_sqlite_to_scratch,
        fixture::{BenchScale, DEFAULT_SEED, ensure_cached_fixture, inspect_fixture_handles},
        mel_suite::{InitCtx, InitMode, Suite, matches_filter},
    };
    use crate::db::Db;

    #[test]
    fn cli_parser_allows_last_wins_override_for_scale_and_cache_dir() {
        let cli = BenchCli::try_parse_from([
            "roche-bench",
            "run",
            "--scale",
            "110000",
            "--cache-dir",
            "/tmp/first",
            "--scale",
            "small",
            "--cache-dir",
            "/tmp/second",
        ])
        .unwrap();
        match cli.command {
            BenchCommand::Run { scale, cache_dir, .. } => {
                assert_eq!(scale, BenchScale::SMALL);
                assert_eq!(cache_dir, PathBuf::from("/tmp/second"));
            }
            BenchCommand::Generate { .. } => panic!("expected Run subcommand"),
        }
    }

    #[test]
    fn lazy_list_and_core_filter_registration_skip_database() {
        let mut meta_suite = Suite::new();
        register_case_metas(&mut meta_suite);

        let rt = Rc::new(tokio::runtime::Builder::new_current_thread().build().unwrap());
        let init =
            InitCtx { mode: InitMode::Bench, filter: Some("core".to_owned()), jit: false, seed: 1 };
        let mut core_suite = Suite::new();
        register_cases(&init, &mut core_suite, &rt, None, BenchScale::SMALL.entries()).unwrap();
    }

    #[test]
    fn melpomene_filter_supports_or_and_not_case_insensitively() {
        assert!(matches_filter("", "inbox[unread_all]"));
        assert!(matches_filter("INBOX", "inbox[unread_all]"));
        assert!(matches_filter("inbox+unread,!articles", "inbox[unread_all]"));
        assert!(!matches_filter("inbox+unread,!articles", "inbox[unread_articles]"));
        assert!(matches_filter("feeds+warm,tags+warm", "tags[list_warm]"));
        assert!(!matches_filter("feeds+warm,tags+warm", "tags[list_cold]"));
        assert!(!matches_filter("!core", "core[html_parse]"));
        assert!(matches_filter("!core", "ranking[ep_solve]"));
    }

    #[test]
    fn scale_parser_accepts_named_and_numeric_values() {
        assert_eq!("small".parse::<BenchScale>().unwrap(), BenchScale::SMALL);
        assert_eq!("medium".parse::<BenchScale>().unwrap(), BenchScale::MEDIUM);
        assert_eq!("prod".parse::<BenchScale>().unwrap(), BenchScale::PROD);
        assert_eq!("xl".parse::<BenchScale>().unwrap(), BenchScale::XL);
        assert_eq!("5000".parse::<BenchScale>().unwrap().entries(), 5_000);
        assert!("50".parse::<BenchScale>().is_err());
        assert!("invalid".parse::<BenchScale>().is_err());
    }

    #[tokio::test]
    async fn small_fixture_generation_and_cases_are_deterministic_and_immutable() {
        let tmp = TempDir::new().unwrap();
        let cache_dir = tmp.path().join("cache");
        let db_path = ensure_cached_fixture(&cache_dir, BenchScale::SMALL, DEFAULT_SEED, false)
            .await
            .unwrap();
        assert!(db_path.exists());

        // Cached reuse succeeds without rebuilding.
        let reused = ensure_cached_fixture(&cache_dir, BenchScale::SMALL, DEFAULT_SEED, false)
            .await
            .unwrap();
        assert_eq!(db_path, reused);

        let before_bytes = std::fs::read(&db_path).unwrap();

        let (guard1, scratch1) = copy_sqlite_to_scratch(&db_path).unwrap();
        let db1 = Db::connect(&scratch1).await.unwrap();
        let handles1 =
            inspect_fixture_handles(&scratch1, BenchScale::SMALL.entries()).await.unwrap();
        assert!(handles1.total_entries >= 2_000);
        assert!(handles1.feed_count >= 20);
        assert_eq!(handles1.tag_count, 7);
        assert!(handles1.consumption_log_count >= 2_000);
        assert!(handles1.rebroadcast_count > 0);
        assert!(handles1.simulcast_count > 0);
        assert!(handles1.comparison_count >= 25);

        let corpus = CoreBenchCorpus::build().unwrap();
        let mut run1 = Vec::with_capacity(ALL_CASES.len());
        let mut ids = HashSet::new();
        for meta in ALL_CASES {
            assert!(ids.insert(meta.id), "duplicate id {}", meta.id);
            if meta.kind.needs_cold_cache_invalidation() {
                invalidate_read_caches(&db1).await.unwrap();
            }
            let out =
                execute_case_once(Some(&db1), Some(&handles1), &corpus, meta.kind).await.unwrap();
            assert!(!out.parity.is_empty(), "empty parity on {}", meta.id);
            run1.push((meta.id, out));
        }
        db1.close().await;
        drop(guard1);

        let (guard2, scratch2) = copy_sqlite_to_scratch(&db_path).unwrap();
        let db2 = Db::connect(&scratch2).await.unwrap();
        let handles2 =
            inspect_fixture_handles(&scratch2, BenchScale::SMALL.entries()).await.unwrap();
        for (meta, (_, first)) in ALL_CASES.iter().zip(&run1) {
            if meta.kind.needs_cold_cache_invalidation() {
                invalidate_read_caches(&db2).await.unwrap();
            }
            let second =
                execute_case_once(Some(&db2), Some(&handles2), &corpus, meta.kind).await.unwrap();
            assert_eq!(first.parity, second.parity, "parity drift on {}", meta.id);
            assert_eq!(
                first.result_count, second.result_count,
                "result_count drift on {}",
                meta.id
            );
        }
        db2.close().await;
        drop(guard2);

        // Cached fixture DB must remain byte-for-byte immutable with zero -wal/-shm sidecars.
        let after_bytes = std::fs::read(&db_path).unwrap();
        assert_eq!(before_bytes, after_bytes, "cached fixture DB was mutated during benchmark run");
        assert!(!super::append_sqlite_suffix(&db_path, "-wal").exists());
        assert!(!super::append_sqlite_suffix(&db_path, "-shm").exists());

        // Scratch guard cleans up its directory on drop.
        let scratch_dir_path = {
            let (guard, scratch_db) = copy_sqlite_to_scratch(&db_path).unwrap();
            assert!(scratch_db.is_file());
            guard.path().to_path_buf()
        };
        assert!(!scratch_dir_path.exists(), "TempDirGuard did not clean up scratch dir on drop");
    }
}
