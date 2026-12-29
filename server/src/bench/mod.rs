//! Melpomene-compatible Rust benchmark suite (`roche-bench`) and deterministic Tier 0 fixture
//! generator for Roche Server & `roche-core`.

use std::{
    fs,
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result};
use clap::{Parser, Subcommand};

use crate::db::Db;

pub mod cases;
pub mod fixture;
pub mod protocol;

use cases::{SuiteRunOptions, list_cases, run_suite};
use fixture::{
    BenchScale, DEFAULT_SEED, ensure_cached_fixture, generate_fixture_at, inspect_fixture_handles,
};
use protocol::{MelpomeneEnv, SuiteOutput, format_human_table, write_suite_json_atomic};

const DEFAULT_CACHE_DIR: &str = ".cache/benchmarks";

#[derive(Debug, Parser)]
#[command(name = "roche-bench", about = "Melpomene-compatible benchmark suite for Roche Server")]
struct BenchCli {
    #[command(subcommand)]
    command: BenchCommand,
}

#[derive(Debug, Subcommand)]
enum BenchCommand {
    /// Generate a deterministic production-scale synthetic Server SQLite fixture database.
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
    /// Run the Tier 1 Rust benchmark suite (honors `MEL_SUITE_*` and `MEL_TIMING_FD`).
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
        /// Optional case filter (`comma` OR, `+` AND, `!` NOT; overridden by `MEL_SUITE_FILTER`).
        #[arg(long)]
        filter: Option<String>,
        /// Explicit iteration count per case (overridden by `MEL_SUITE_CALIBRATION` / `--smoke`).
        #[arg(long)]
        iters: Option<u64>,
        /// Run each matched case once (`iters = 1`) and verify parity.
        #[arg(long)]
        smoke: bool,
        /// List matched cases without running benchmark bodies.
        #[arg(long)]
        list: bool,
    },
}

/// CLI entrypoint for the `roche-bench` binary.
pub async fn main() -> Result<()> {
    let cli = BenchCli::parse();
    match cli.command {
        BenchCommand::Generate { scale, out, seed, rebuild } => {
            let handles = generate_fixture_at(&out, scale, seed, rebuild).await?;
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
        }
        BenchCommand::Run {
            fixture,
            scale,
            cache_dir,
            seed,
            rebuild,
            filter,
            iters,
            smoke,
            list,
        } => {
            let env = MelpomeneEnv::from_env()?;
            let list_only = env.list_only || list;
            let opts = SuiteRunOptions { filter, explicit_iters: iters, smoke, list_only };

            let output = if list_only {
                let effective_filter = env.filter.as_deref().or(opts.filter.as_deref());
                list_cases(effective_filter)?
            } else {
                let source_db_path = match fixture {
                    Some(path) => path,
                    None => ensure_cached_fixture(&cache_dir, scale, seed, rebuild).await?,
                };
                run_against_immutable_fixture(&source_db_path, scale.entries(), &env, &opts).await?
            };

            if let Some(out_path) = &env.suite_out {
                write_suite_json_atomic(out_path, &output)?;
                // Keep stdout strictly deterministic for Melpomene stdout parity checks.
                println!("cases={}", output.cases.len());
            } else if env.is_mel_managed() {
                // Steady-state single-command mode (e.g. `mel diagnose --scale`):
                // emit strictly deterministic parity to stdout and human timings to stderr.
                for c in &output.cases {
                    println!("{}={}", c.id, c.parity.as_deref().unwrap_or("ok"));
                }
                eprint!("{}", format_human_table(&output));
            } else {
                print!("{}", format_human_table(&output));
                println!("\n{}", serde_json::to_string_pretty(&output)?);
            }
        }
    }
    Ok(())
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

async fn close_db_before_scratch_cleanup(db: Db) {
    db.close().await;
}

async fn run_against_immutable_fixture(
    source_db_path: &Path,
    scale_entries: usize,
    env: &MelpomeneEnv,
    opts: &SuiteRunOptions,
) -> Result<SuiteOutput> {
    let (scratch_guard, scratch_db_path) = copy_sqlite_to_scratch(source_db_path)?;
    let db = Db::connect(&scratch_db_path).await?;
    let suite_res = async {
        let handles = inspect_fixture_handles(&scratch_db_path, scale_entries).await?;
        run_suite(&db, &handles, env, opts).await
    }
    .await;
    close_db_before_scratch_cleanup(db).await;
    drop(scratch_guard);
    suite_res
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::collections::HashSet;

    use tempfile::TempDir;

    use super::{
        cases::{ALL_CASES, SuiteRunOptions, list_cases},
        copy_sqlite_to_scratch,
        fixture::{BenchScale, DEFAULT_SEED, ensure_cached_fixture, inspect_fixture_handles},
        protocol::{MelpomeneEnv, matches_filter, parse_calibration_json, write_suite_json_atomic},
        run_against_immutable_fixture,
    };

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
    fn calibration_parser_validates_positive_integers() {
        let parsed =
            parse_calibration_json(r#"{"inbox[unread_all]": 15, "core[html_parse]": 40}"#).unwrap();
        assert_eq!(parsed.get("inbox[unread_all]"), Some(&15));
        assert_eq!(parsed.get("core[html_parse]"), Some(&40));
        assert!(parse_calibration_json(r#"{"inbox[unread_all]": 0}"#).is_err());
        assert!(parse_calibration_json("[]").is_err());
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

    #[test]
    fn list_cases_filters_without_opening_database() {
        let all = list_cases(None).unwrap();
        assert_eq!(all.cases.len(), ALL_CASES.len());

        let filtered = list_cases(Some("inbox+articles")).unwrap();
        assert_eq!(filtered.cases.len(), 1);
        assert_eq!(filtered.cases[0].id, "inbox[unread_articles]");

        assert!(list_cases(Some("nonexistent_bench_case")).is_err());
    }

    #[tokio::test]
    async fn small_fixture_generation_and_smoke_suite_are_deterministic_and_immutable() {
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

        let handles = inspect_fixture_handles(&db_path, BenchScale::SMALL.entries()).await.unwrap();
        assert!(handles.total_entries >= 2_000);
        assert!(handles.feed_count >= 20);
        assert_eq!(handles.tag_count, 7);
        assert!(handles.consumption_log_count >= 2_000);
        assert!(handles.rebroadcast_count > 0);
        assert!(handles.simulcast_count > 0);
        assert!(handles.comparison_count >= 25);

        let env = MelpomeneEnv::default();
        let opts =
            SuiteRunOptions { filter: None, explicit_iters: None, smoke: true, list_only: false };
        let run1 =
            run_against_immutable_fixture(&db_path, BenchScale::SMALL.entries(), &env, &opts)
                .await
                .unwrap();
        let run2 =
            run_against_immutable_fixture(&db_path, BenchScale::SMALL.entries(), &env, &opts)
                .await
                .unwrap();

        assert_eq!(run1.cases.len(), ALL_CASES.len());
        let mut ids = HashSet::new();
        for (c1, c2) in run1.cases.iter().zip(run2.cases.iter()) {
            assert!(ids.insert(c1.id.as_str()), "duplicate id {}", c1.id);
            assert_eq!(c1.iters, Some(1));
            assert!(c1.total_ns.is_some());
            assert!(c1.parity.as_ref().is_some_and(|p| !p.is_empty()));
            assert_eq!(c1.parity, c2.parity, "parity drift on {}", c1.id);
            assert_eq!(c1.extra_info, c2.extra_info, "extra_info drift on {}", c1.id);
        }

        // Cached fixture DB must remain byte-for-byte immutable with zero -wal/-shm sidecars.
        let after_bytes = std::fs::read(&db_path).unwrap();
        assert_eq!(before_bytes, after_bytes, "cached fixture DB was mutated during benchmark run");
        assert!(!super::append_sqlite_suffix(&db_path, "-wal").exists());
        assert!(!super::append_sqlite_suffix(&db_path, "-shm").exists());

        // Filtered warm case after a cold cache-invalidating case must stay deterministic.
        let filtered_opts = SuiteRunOptions {
            filter: Some("inbox[count_unread_cold],feeds[list_warm]".to_owned()),
            explicit_iters: Some(2),
            smoke: false,
            list_only: false,
        };
        let filtered_run = run_against_immutable_fixture(
            &db_path,
            BenchScale::SMALL.entries(),
            &env,
            &filtered_opts,
        )
        .await
        .unwrap();
        assert_eq!(filtered_run.cases.len(), 2);

        // Scratch guard cleans up its directory on drop.
        let scratch_dir_path = {
            let (guard, scratch_db) = copy_sqlite_to_scratch(&db_path).unwrap();
            assert!(scratch_db.is_file());
            guard.path().to_path_buf()
        };
        assert!(!scratch_dir_path.exists(), "TempDirGuard did not clean up scratch dir on drop");

        let suite_out = tmp.path().join("mel_suite_out.json");
        write_suite_json_atomic(&suite_out, &run1).unwrap();
        let parsed: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(&suite_out).unwrap()).unwrap();
        let arr = parsed.get("cases").and_then(serde_json::Value::as_array).unwrap();
        assert_eq!(arr.len(), ALL_CASES.len());
    }
}
