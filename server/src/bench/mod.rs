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
            #[expect(clippy::permissions_set_readonly_false)]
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
#[expect(clippy::unwrap_used)]
mod tests {
    use std::{
        collections::HashSet,
        fmt::Write as _,
        path::{Path, PathBuf},
        rc::Rc,
    };

    use clap::Parser as _;
    use mel_suite::{InitCtx, InitMode, Suite};
    use tempfile::TempDir;

    use super::{
        BenchCli, BenchCommand,
        cases::{
            ALL_CASES, CaseKind, CoreBenchCorpus, execute_case_once, invalidate_read_caches,
            register_case_metas, register_cases,
        },
        copy_sqlite_to_scratch,
        fixture::{BenchScale, DEFAULT_SEED, ensure_cached_fixture, inspect_fixture_handles},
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
        fn collect_init_case_ids(suite: Suite, init_line: &str) -> Vec<String> {
            let input = format!("{init_line}\n{{\"cmd\":\"quit\"}}\n");
            let mut output = Vec::new();
            suite.run_io(input.as_bytes(), &mut output).unwrap();
            let reply_str = String::from_utf8(output).unwrap();
            let lines: Vec<&str> = reply_str.lines().collect();
            assert_eq!(lines.len(), 1, "expected single init reply line, got: {reply_str}");
            let reply: serde_json::Value = serde_json::from_str(lines[0]).unwrap();
            assert_eq!(reply["protocol"], 1);
            reply["cases"]
                .as_array()
                .unwrap()
                .iter()
                .map(|case| case["id"].as_str().unwrap().to_owned())
                .collect()
        }

        let mut meta_suite = Suite::new();
        register_case_metas(&mut meta_suite);
        let list_ids = collect_init_case_ids(meta_suite, r#"{"cmd":"init","mode":"list"}"#);
        let expected_all: Vec<&str> = ALL_CASES.iter().map(|meta| meta.id).collect();
        assert_eq!(list_ids.len(), 17);
        assert_eq!(list_ids, expected_all);

        let rt = Rc::new(tokio::runtime::Builder::new_current_thread().build().unwrap());
        let init =
            InitCtx { mode: InitMode::Bench, filter: Some("core".to_owned()), jit: false, seed: 1 };
        let mut core_suite = Suite::new();
        register_cases(&init, &mut core_suite, &rt, None, BenchScale::SMALL.entries()).unwrap();
        let core_ids =
            collect_init_case_ids(core_suite, r#"{"cmd":"init","mode":"bench","filter":"core"}"#);
        assert_eq!(core_ids, ["core[html_parse]", "core[math_runs]", "core[dearrow_parse]"]);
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

        let run_io_case_ids = [
            "inbox[unread_all]",
            "inbox[batch_dismiss_summary]",
            "inbox[count_unread_cold]",
            "inbox[count_unread_warm]",
            "feeds[list_cold]",
            "tags[list_cold]",
            "core[html_parse]",
        ];
        let expected_run_io: Vec<ExpectedRunIo> = ALL_CASES
            .iter()
            .zip(&run1)
            .filter(|(meta, _)| run_io_case_ids.contains(&meta.id))
            .map(|(meta, (_, out))| ExpectedRunIo {
                id: meta.id,
                parity: out.parity.clone(),
                result_count: out.result_count,
                uses_db: meta.kind.uses_db(),
                expects_explain: meta.kind.uses_db()
                    && !meta.kind.is_sync()
                    && meta.kind != CaseKind::HomeConcurrentBootstrap,
            })
            .collect();
        assert_eq!(expected_run_io.len(), run_io_case_ids.len());
        let db_path_for_io = db_path.clone();
        tokio::task::spawn_blocking(move || {
            verify_suite_run_io_end_to_end(&db_path_for_io, &expected_run_io);
            verify_warm_case_epoch_reuse(&db_path_for_io);
        })
        .await
        .unwrap();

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

    struct ExpectedRunIo {
        id: &'static str,
        parity: String,
        result_count: usize,
        uses_db: bool,
        expects_explain: bool,
    }

    fn assert_init_diagnostics(init_cases: &[serde_json::Value], expected: &[ExpectedRunIo]) {
        for (init_case, exp) in init_cases.iter().zip(expected) {
            if exp.expects_explain {
                let plan = init_case["diagnostics"]["explain"].as_str().unwrap_or("");
                assert!(
                    !plan.is_empty(),
                    "expected non-empty diagnostics.explain for {}, got: {init_case}",
                    exp.id
                );
            } else {
                assert!(
                    init_case.get("diagnostics").is_none(),
                    "unexpected diagnostics for case {}: {init_case}",
                    exp.id
                );
            }
        }
    }

    fn verify_warm_case_epoch_reuse(source_db_path: &Path) {
        let (guard, scratch_db) = copy_sqlite_to_scratch(source_db_path).unwrap();
        let rt =
            Rc::new(tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap());
        let db = Rc::new(rt.block_on(Db::connect(&scratch_db)).unwrap());
        let handles = Rc::new(
            rt.block_on(inspect_fixture_handles(&scratch_db, BenchScale::SMALL.entries())).unwrap(),
        );

        let filter = "inbox[count_unread_warm],feeds[list_cold]";
        let init =
            InitCtx { mode: InitMode::Bench, filter: Some(filter.to_owned()), jit: false, seed: 1 };
        let mut suite = Suite::new();
        let db_handles = (Rc::clone(&db), Rc::clone(&handles));
        register_cases(&init, &mut suite, &rt, Some(&db_handles), BenchScale::SMALL.entries())
            .unwrap();
        drop(db_handles);

        // Two consecutive warm rounds (0: count_unread_warm) must prime once on round 1
        // (1 miss + 2 hits) and perform ZERO extra priming on round 2 (0 misses + 2 hits).
        // Then an intervening cold case (1: feeds[list_cold]) invalidates read caches, so
        // round 3 of count_unread_warm must re-prime once (1 miss + 2 hits).
        let input = format!(
            "{{\"cmd\":\"init\",\"mode\":\"bench\",\"filter\":\"{filter}\"}}\n\
             {{\"cmd\":\"run\",\"idx\":0,\"iters\":2,\"phase\":\"measure\"}}\n\
             {{\"cmd\":\"run\",\"idx\":0,\"iters\":2,\"phase\":\"measure\"}}\n\
             {{\"cmd\":\"run\",\"idx\":1,\"iters\":1,\"phase\":\"measure\"}}\n\
             {{\"cmd\":\"run\",\"idx\":0,\"iters\":2,\"phase\":\"measure\"}}\n\
             {{\"cmd\":\"quit\"}}\n"
        );
        let mut output = Vec::new();
        suite.run_io(input.as_bytes(), &mut output).unwrap();
        let reply_str = std::str::from_utf8(&output).unwrap();
        let lines: Vec<&str> = reply_str.lines().collect();
        assert_eq!(lines.len(), 5, "expected init + 4 run replies, got:\n{reply_str}");
        for line in &lines[1..] {
            let reply: serde_json::Value = serde_json::from_str(line).unwrap();
            assert!(reply.get("error").is_none(), "unexpected run error: {reply}");
            assert!(reply["total_ns"].is_u64(), "expected total_ns in reply: {reply}");
        }
        // Total across the 3 warm rounds (6 timed iters + 2 primes): 6 hits, 2 misses.
        assert_eq!(
            db.read_caches().unread_count.stats(),
            (6, 2),
            "expected consecutive warm round to skip redundant priming (6 hits, 2 misses)"
        );

        let db = Rc::try_unwrap(db).ok().unwrap();
        rt.block_on(db.close());
        drop(guard);
    }

    fn verify_suite_run_io_end_to_end(source_db_path: &Path, expected: &[ExpectedRunIo]) {
        let (guard, scratch_db) = copy_sqlite_to_scratch(source_db_path).unwrap();
        let rt =
            Rc::new(tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap());
        let db = Rc::new(rt.block_on(Db::connect(&scratch_db)).unwrap());
        let handles = Rc::new(
            rt.block_on(inspect_fixture_handles(&scratch_db, BenchScale::SMALL.entries())).unwrap(),
        );

        let filter = expected.iter().map(|c| c.id).collect::<Vec<_>>().join(",");
        let init =
            InitCtx { mode: InitMode::Bench, filter: Some(filter.clone()), jit: false, seed: 1 };
        let mut suite = Suite::new();
        let db_handles = (Rc::clone(&db), Rc::clone(&handles));
        register_cases(&init, &mut suite, &rt, Some(&db_handles), BenchScale::SMALL.entries())
            .unwrap();
        drop(db_handles);

        let mut input =
            format!("{{\"cmd\":\"init\",\"mode\":\"bench\",\"filter\":\"{filter}\"}}\n");
        for idx in 0..expected.len() {
            writeln!(input, "{{\"cmd\":\"run\",\"idx\":{idx},\"iters\":2,\"phase\":\"measure\"}}")
                .unwrap();
        }
        // Re-run warm case after intervening cold cases to exercise re-priming and repeat parity.
        let warm_idx = expected
            .iter()
            .position(|c| c.id == "inbox[count_unread_warm]")
            .expect("warm case must be present");
        writeln!(input, "{{\"cmd\":\"run\",\"idx\":{warm_idx},\"iters\":2,\"phase\":\"measure\"}}")
            .unwrap();
        input.push_str("{\"cmd\":\"quit\"}\n");

        let mut output = Vec::new();
        suite.run_io(input.as_bytes(), &mut output).unwrap();
        let reply_str = String::from_utf8(output).unwrap();
        let lines: Vec<&str> = reply_str.lines().collect();
        assert_eq!(
            lines.len(),
            1 + expected.len() + 1,
            "expected init + {} run reply lines + 1 warm repeat, got:\n{reply_str}",
            expected.len()
        );

        let init_reply: serde_json::Value = serde_json::from_str(lines[0]).unwrap();
        assert_eq!(init_reply["protocol"], 1);
        let init_cases = init_reply["cases"].as_array().unwrap();
        let emitted_ids: Vec<&str> =
            init_cases.iter().map(|case| case["id"].as_str().unwrap()).collect();
        let expected_ids: Vec<&str> = expected.iter().map(|c| c.id).collect();
        assert_eq!(emitted_ids, expected_ids);
        assert_init_diagnostics(init_cases, expected);

        for (line, exp) in lines[1..=expected.len()].iter().zip(expected) {
            let reply: serde_json::Value = serde_json::from_str(line).unwrap();
            assert_eq!(reply["iters"], 2, "unexpected iters for {}", exp.id);
            assert!(
                reply["total_ns"].is_u64(),
                "expected integer total_ns for {}, got: {reply}",
                exp.id
            );
            assert_eq!(
                reply["parity"].as_str(),
                Some(exp.parity.as_str()),
                "parity mismatch for {}",
                exp.id
            );
            let extra = &reply["extra_info"];
            assert!(extra.get("explain").is_none(), "explain must never live in extra_info");
            assert_eq!(
                extra["scale"],
                BenchScale::SMALL.entries(),
                "scale mismatch for {}",
                exp.id
            );
            assert_eq!(
                extra["result_count"], exp.result_count,
                "result_count mismatch for {}",
                exp.id
            );
            if exp.uses_db {
                assert_eq!(
                    extra["total_entries"], handles.total_entries,
                    "total_entries mismatch for {}",
                    exp.id
                );
                assert_eq!(
                    extra["feed_count"], handles.feed_count,
                    "feed_count mismatch for {}",
                    exp.id
                );
            } else {
                assert!(
                    extra.get("total_entries").is_none(),
                    "unexpected total_entries for {}",
                    exp.id
                );
                assert!(extra.get("feed_count").is_none(), "unexpected feed_count for {}", exp.id);
            }
        }
        let warm_repeat: serde_json::Value =
            serde_json::from_str(lines[1 + expected.len()]).unwrap();
        assert_eq!(warm_repeat["parity"].as_str(), Some(expected[warm_idx].parity.as_str()));

        let db = Rc::try_unwrap(db).ok().unwrap();
        rt.block_on(db.close());
        drop(guard);
    }
}
