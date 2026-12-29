//! Melpomene multi-case suite & steady-state timing (`MEL_TIMING_FD`) protocol helpers.

use std::{
    collections::HashMap,
    fs::{self, OpenOptions},
    io::Write as _,
    path::{Path, PathBuf},
};

use anyhow::{Context, Result};
use serde::Serialize;

/// Parsed Melpomene environment configuration for a benchmark invocation.
#[derive(Debug, Clone, Default)]
pub struct MelpomeneEnv {
    pub suite_out: Option<PathBuf>,
    pub filter: Option<String>,
    pub calibration: HashMap<String, u64>,
    pub list_only: bool,
    pub smoke_only: bool,
    pub timing_fd: Option<u32>,
}

impl MelpomeneEnv {
    /// Reads Melpomene environment variables (`MEL_SUITE_*`, `MEL_TIMING_FD`).
    pub fn from_env() -> Result<Self> {
        let suite_out = non_empty_env("MEL_SUITE_OUT").map(PathBuf::from);
        let filter = non_empty_env("MEL_SUITE_FILTER");
        let list_only = non_empty_env("MEL_SUITE_LIST").as_deref() == Some("1");
        let smoke_only = non_empty_env("MEL_SUITE_SMOKE").as_deref() == Some("1");
        let timing_fd = non_empty_env("MEL_TIMING_FD")
            .and_then(|raw| raw.parse::<u32>().ok())
            .filter(|&fd| fd >= 3);

        let calibration = match non_empty_env("MEL_SUITE_CALIBRATION") {
            Some(path) => load_calibration_file(Path::new(&path))?,
            None => HashMap::new(),
        };

        Ok(Self { suite_out, filter, calibration, list_only, smoke_only, timing_fd })
    }

    /// Returns `true` when Melpomene is capturing stdout parity (`MEL_SUITE_OUT` or
    /// `MEL_TIMING_FD` is set), so stdout must remain strictly deterministic without timings.
    #[must_use]
    pub const fn is_mel_managed(&self) -> bool {
        self.suite_out.is_some() || self.timing_fd.is_some()
    }
}

fn non_empty_env(key: &str) -> Option<String> {
    std::env::var(key).ok().map(|v| v.trim().to_owned()).filter(|v| !v.is_empty())
}

/// Parses a `MEL_SUITE_CALIBRATION` JSON file mapping `case_id -> iters`.
pub fn load_calibration_file(path: &Path) -> Result<HashMap<String, u64>> {
    let raw = fs::read_to_string(path)
        .with_context(|| format!("Failed to read MEL_SUITE_CALIBRATION at {}", path.display()))?;
    parse_calibration_json(&raw)
}

/// Parses a calibration JSON object mapping `case_id -> positive integer iters`.
pub fn parse_calibration_json(raw: &str) -> Result<HashMap<String, u64>> {
    let parsed: serde_json::Value =
        serde_json::from_str(raw).context("MEL_SUITE_CALIBRATION must be valid JSON")?;
    let Some(obj) = parsed.as_object() else {
        anyhow::bail!("MEL_SUITE_CALIBRATION must be a JSON object");
    };
    let mut out = HashMap::with_capacity(obj.len());
    for (key, val) in obj {
        let iters = val
            .as_u64()
            .filter(|&n| n >= 1)
            .ok_or_else(|| anyhow::anyhow!("Invalid calibration iters for case '{key}': {val}"))?;
        out.insert(key.trim().to_owned(), iters);
    }
    Ok(out)
}

/// Matches `target` against Melpomene's filter syntax: comma-separated OR clauses, `+`-separated
/// AND terms within a positive clause, and leading `!` NOT exclusions, all case-insensitive.
#[must_use]
pub fn matches_filter(pattern: &str, target: &str) -> bool {
    let (pos, neg) = parse_filter_clauses(pattern);
    let target_low = target.to_ascii_lowercase();
    let pos_ok = pos.is_empty()
        || pos.iter().any(|clause| clause.iter().all(|term| target_low.contains(term.as_str())));
    let neg_ok = neg.iter().all(|term| !target_low.contains(term.as_str()));
    pos_ok && neg_ok
}

fn parse_filter_clauses(pattern: &str) -> (Vec<Vec<String>>, Vec<String>) {
    let mut pos = Vec::new();
    let mut neg = Vec::new();
    for raw_part in pattern.split(',') {
        let part = raw_part.trim();
        if part.is_empty() {
            continue;
        }
        if let Some(rest) = part.strip_prefix('!') {
            let term = rest.trim().to_ascii_lowercase();
            if !term.is_empty() {
                neg.push(term);
            }
        } else {
            let subs: Vec<String> = part
                .split('+')
                .map(|t| t.trim().to_ascii_lowercase())
                .filter(|t| !t.is_empty())
                .collect();
            if !subs.is_empty() {
                pos.push(subs);
            }
        }
    }
    (pos, neg)
}

/// Safe Unix `/dev/fd/<fd>` phase-timing emitter for `MEL_TIMING_FD` (`READY\n` / `DONE\n`).
///
/// Uses zero `unsafe` code by opening `/dev/fd/{fd}` directly with `std::fs::OpenOptions` in
/// append mode and holding the handle from `READY` through `DONE`.
#[derive(Debug, Default)]
pub struct TimingFd {
    fd: Option<u32>,
    #[cfg(unix)]
    file: Option<fs::File>,
    sent_ready: bool,
    sent_done: bool,
}

impl TimingFd {
    #[must_use]
    pub const fn new(fd: Option<u32>) -> Self {
        Self {
            fd,
            #[cfg(unix)]
            file: None,
            sent_ready: false,
            sent_done: false,
        }
    }

    pub fn emit_ready(&mut self) {
        if self.sent_ready {
            return;
        }
        if let Some(fd) = self.fd
            && self.write_signal(fd, b"READY\n")
        {
            self.sent_ready = true;
        }
    }

    pub fn emit_done(&mut self) {
        if !self.sent_ready || self.sent_done {
            return;
        }
        if let Some(fd) = self.fd {
            let _ = self.write_signal(fd, b"DONE\n");
            self.sent_done = true;
        }
        #[cfg(unix)]
        {
            self.file = None;
        }
    }

    #[cfg(unix)]
    fn write_signal(&mut self, fd: u32, payload: &[u8]) -> bool {
        if self.file.is_none() {
            let path = format!("/dev/fd/{fd}");
            let Ok(opened) = OpenOptions::new().append(true).open(&path) else {
                return false;
            };
            self.file = Some(opened);
        }
        let Some(file) = self.file.as_mut() else {
            return false;
        };
        if file.write_all(payload).is_ok() && file.flush().is_ok() {
            true
        } else {
            self.file = None;
            false
        }
    }

    #[cfg(not(unix))]
    #[allow(clippy::unused_self)]
    const fn write_signal(&mut self, _fd: u32, _payload: &[u8]) -> bool {
        false
    }
}

impl Drop for TimingFd {
    fn drop(&mut self) {
        self.emit_done();
        #[cfg(unix)]
        {
            self.file = None;
        }
    }
}

/// Single benchmark case sample matching Melpomene's `MEL_SUITE_OUT` schema.
#[derive(Debug, Clone, Serialize)]
pub struct SuiteCaseResult {
    pub id: String,
    pub group: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_ns: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub iters: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parity: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub extra_info: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub skipped: Option<String>,
}

impl SuiteCaseResult {
    #[must_use]
    pub const fn active(
        id: String,
        group: String,
        total_ns: u64,
        iters: u64,
        parity: Option<String>,
        extra_info: Option<serde_json::Value>,
    ) -> Self {
        Self {
            id,
            group,
            total_ns: Some(total_ns),
            iters: Some(iters),
            parity,
            extra_info,
            skipped: None,
        }
    }

    #[must_use]
    pub const fn listed(id: String, group: String) -> Self {
        Self {
            id,
            group,
            total_ns: Some(0),
            iters: Some(1),
            parity: None,
            extra_info: None,
            skipped: None,
        }
    }
}

/// Top-level `MEL_SUITE_OUT` JSON envelope.
#[derive(Debug, Clone, Serialize)]
pub struct SuiteOutput {
    pub cases: Vec<SuiteCaseResult>,
}

/// Atomically writes `output` as JSON to `dest` via a sibling temp file + rename.
pub fn write_suite_json_atomic(dest: &Path, output: &SuiteOutput) -> Result<()> {
    if let Some(parent) = dest.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)
            .with_context(|| format!("Failed to create parent directory {}", parent.display()))?;
    }
    let json = serde_json::to_string_pretty(output)?;
    let file_name = dest.file_name().and_then(std::ffi::OsStr::to_str).unwrap_or("suite.json");
    let tmp = dest.with_file_name(format!(".{file_name}.{}.tmp", std::process::id()));
    let write_res = fs::write(&tmp, json.as_bytes());
    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err).with_context(|| format!("Failed to write {}", tmp.display()));
    }
    if let Err(err) = fs::rename(&tmp, dest) {
        let _ = fs::remove_file(&tmp);
        return Err(err)
            .with_context(|| format!("Failed to rename {} to {}", tmp.display(), dest.display()));
    }
    Ok(())
}

/// Formats a human-readable table of benchmark timings for developer terminal output.
#[must_use]
pub fn format_human_table(output: &SuiteOutput) -> String {
    use std::fmt::Write as _;

    let mut out = String::new();
    let _ = writeln!(out, "{:<34} {:>12} {:>8}  PARITY", "CASE", "MS / ITER", "ITERS");
    let _ = writeln!(out, "{}", "-".repeat(78));
    for c in &output.cases {
        if let Some(reason) = &c.skipped {
            let _ = writeln!(out, "{:<34} {:>12} {:>8}  SKIPPED ({reason})", c.id, "-", 0);
            continue;
        }
        let iters = c.iters.unwrap_or(1).max(1);
        let total_ns = c.total_ns.unwrap_or(0);
        #[allow(clippy::cast_precision_loss)]
        let ms_per_iter = (total_ns as f64) / (iters as f64) / 1_000_000.0;
        let parity = c.parity.as_deref().unwrap_or("-");
        let _ = writeln!(out, "{:<34} {:>12.3} {:>8}  {parity}", c.id, ms_per_iter, iters);
    }
    out
}

/// Deterministic 64-bit FNV-1a hasher for compact cross-run parity digests.
#[derive(Debug, Clone, Copy)]
pub struct Fnv1a64(u64);

impl Default for Fnv1a64 {
    fn default() -> Self {
        Self(0xcbf2_9ce4_8422_2325)
    }
}

impl Fnv1a64 {
    pub fn update_bytes(&mut self, bytes: &[u8]) {
        for &b in bytes {
            self.0 ^= u64::from(b);
            self.0 = self.0.wrapping_mul(0x0100_0000_01b3);
        }
    }

    pub fn update_str(&mut self, s: &str) {
        self.update_bytes(s.as_bytes());
        self.update_bytes(&[0xff]);
    }

    pub fn update_u64(&mut self, v: u64) {
        self.update_bytes(&v.to_le_bytes());
    }

    pub fn update_i64(&mut self, v: i64) {
        self.update_bytes(&v.to_le_bytes());
    }

    #[must_use]
    pub fn finish_hex(self) -> String {
        format!("{:016x}", self.0)
    }
}
