//! Zero-dependency, `#![forbid(unsafe_code)]` Melpomene Worker Protocol v1 adapter for Rust.
//!
//! Drop this file into your benchmark crate (`mod mel_suite;`) and compose cases directly:
//! ```ignore
//! mod mel_suite;
//! use mel_suite::{CaseOpts, RunOut, Suite};
//!
//! fn main() {
//!     let mut s = Suite::new();
//!     s.case("parse", CaseOpts::default(), || RunOut::parity("ok"));
//!     s.run_main();
//! }
//! ```
//!
//! For lazy fixture initialization (avoiding heavy setup on `--list` or filtered runs), fallible
//! cases, or untimed per-iteration / per-round setup, use [`run_with`] and [`Suite::case_timed`]:
//! ```ignore
//! mel_suite::run_with(|init, s| {
//!     if init.is_list() {
//!         s.case_meta("db[cold]", CaseOpts::default());
//!         return Ok(());
//!     }
//!     s.case_timed("db[cold]", CaseOpts::default(), |ctx| {
//!         ctx.measure_each_try(|_| reset_cache(), |_| query_db())
//!     });
//!     Ok::<(), String>(())
//! })
//! ```
//!
//! Hygiene note: Worker Protocol v1 frames JSONL on stdout. Route any diagnostic logs inside
//! benchmark cases to stderr (`eprintln!`) rather than stdout (`println!`).
#![forbid(unsafe_code)]
#![allow(dead_code)]

use std::collections::HashSet;
use std::convert::Infallible;
use std::fmt::{self, Display, Write as _};
use std::hint::black_box;
use std::io::{self, BufRead, Write};
use std::time::{Duration, Instant};

const PROTOCOL_VERSION: u64 = 1;
const MAX_DIAGNOSTICS_BYTES: usize = 16_384;
const MAX_JSON_DEPTH: usize = 64;

/// Execution phase requested by Melpomene in a `run` command.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    Warm,
    Calibrate,
    Measure,
    Smoke,
}

impl Phase {
    fn from_wire(raw: Option<&str>) -> Self {
        match raw {
            Some("warm") => Self::Warm,
            Some("calibrate") => Self::Calibrate,
            Some("smoke") => Self::Smoke,
            _ => Self::Measure,
        }
    }
}

/// Session mode requested by Melpomene in the `init` command.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitMode {
    Bench,
    List,
    Smoke,
}

impl InitMode {
    fn from_wire(raw: Option<&str>) -> Self {
        match raw {
            Some("list") => Self::List,
            Some("smoke") => Self::Smoke,
            _ => Self::Bench,
        }
    }
}

/// Context parsed from Melpomene's `init` command before case registration.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InitCtx {
    pub mode: InitMode,
    pub filter: Option<String>,
    pub jit: bool,
    pub seed: u32,
}

impl InitCtx {
    #[must_use]
    pub const fn is_list(&self) -> bool {
        matches!(self.mode, InitMode::List)
    }

    #[must_use]
    pub const fn is_smoke(&self) -> bool {
        matches!(self.mode, InitMode::Smoke)
    }

    /// Returns `true` when `id` matches the active Melpomene filter (or when no filter is set).
    #[must_use]
    #[allow(clippy::option_if_let_else)] // MSRV 1.66+: avoids Option::is_none_or (1.82)
    pub fn selected(&self, id: &str) -> bool {
        match self.filter.as_deref() {
            Some(pat) => matches_filter(pat, id),
            None => true,
        }
    }
}

/// Optional runtime hints advertised by the worker in its `init` reply.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct RuntimeOpts {
    pub jit: Option<bool>,
    pub jit_min_iters: Option<u64>,
    pub jit_loop_iters: Option<u64>,
    pub min_warm_iters: Option<u64>,
    pub min_warm_ms: Option<u64>,
}

impl RuntimeOpts {
    const fn is_empty(&self) -> bool {
        self.jit.is_none()
            && self.jit_min_iters.is_none()
            && self.jit_loop_iters.is_none()
            && self.min_warm_iters.is_none()
            && self.min_warm_ms.is_none()
    }
}

/// Optional per-case hints advertised in the `init` reply.
#[derive(Default, Clone)]
pub struct CaseOpts {
    pub group: Option<String>,
    pub cold: bool,
    pub iters: Option<u64>,
    pub min_iters: Option<u64>,
    pub max_iters: Option<u64>,
    pub warmup_iters: Option<u64>,
    pub max_warmup_ms: Option<u64>,
    pub rounds: Option<u64>,
    pub target_ms: Option<u64>,
    /// Single-line pre-serialized JSON object string for static per-case `extra_info`.
    pub extra_info_json: Option<String>,
    /// Single-line pre-serialized JSON object string for static per-case `diagnostics`.
    pub diagnostics_json: Option<String>,
}

/// Per-iteration / per-run parity and telemetry payload returned by a case.
#[derive(Default, Clone)]
pub struct RunOut {
    pub parity: Option<String>,
    /// Optional single-line pre-serialized JSON object string for `extra_info`.
    pub extra_info_json: Option<String>,
    /// Optional single-line pre-serialized JSON object string for non-gating `diagnostics`.
    pub diagnostics_json: Option<String>,
}

impl RunOut {
    #[must_use]
    pub fn parity(s: impl Into<String>) -> Self {
        Self { parity: Some(s.into()), extra_info_json: None, diagnostics_json: None }
    }

    #[must_use]
    pub fn with_diagnostics_json(mut self, json_obj: impl Into<String>) -> Self {
        self.diagnostics_json = Some(json_obj.into());
        self
    }

    #[must_use]
    pub fn with_extra_info_json(mut self, json_obj: impl Into<String>) -> Self {
        self.extra_info_json = Some(json_obj.into());
        self
    }
}

/// Explicitly timed case result returned by [`Suite::case_timed`].
#[derive(Default, Clone)]
pub struct TimedOut {
    pub total_ns: u64,
    pub out: RunOut,
}

impl TimedOut {
    #[must_use]
    pub const fn new(total_ns: u64, out: RunOut) -> Self {
        Self { total_ns, out }
    }
}

/// Per-command context passed to [`Suite::case_timed`] callbacks.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RunCtx<'a> {
    pub id: &'a str,
    pub iters: u64,
    pub phase: Phase,
    pub round: Option<u64>,
}

impl RunCtx<'_> {
    /// Times `self.iters` contiguous calls to `work` with `black_box`.
    pub fn measure<F>(&self, mut work: F) -> TimedOut
    where
        F: FnMut(u64) -> RunOut,
    {
        match self.measure_try::<Infallible, _>(|i| Ok(work(i))) {
            Ok(res) => res,
            Err(never) => match never {},
        }
    }

    /// Times `self.iters` contiguous fallible calls to `work` with `black_box`.
    ///
    /// # Errors
    /// Propagates the first error returned by `work`.
    pub fn measure_try<E, F>(&self, mut work: F) -> Result<TimedOut, E>
    where
        F: FnMut(u64) -> Result<RunOut, E>,
    {
        let mut last = RunOut::default();
        let t0 = Instant::now();
        for iter_idx in 0..self.iters {
            last = black_box(work(black_box(iter_idx))?);
        }
        Ok(TimedOut::new(duration_to_u64_ns(t0.elapsed()), last))
    }

    /// Runs untimed `prep(iter_idx)` before each iteration, times only `work(&mut state)`, and
    /// drops `state` strictly outside the timer.
    pub fn measure_each<S, Prep, Work>(&self, mut prep: Prep, mut work: Work) -> TimedOut
    where
        Prep: FnMut(u64) -> S,
        Work: FnMut(&mut S) -> RunOut,
    {
        match self.measure_each_try::<S, Infallible, _, _>(|i| Ok(prep(i)), |s| Ok(work(s))) {
            Ok(res) => res,
            Err(never) => match never {},
        }
    }

    /// Runs untimed fallible `prep(iter_idx)` before each iteration, times only `work(&mut state)`,
    /// and drops both `state` and any prior `RunOut` strictly outside the timer.
    ///
    /// # Errors
    /// Propagates the first error returned by `prep` or `work`.
    pub fn measure_each_try<S, E, Prep, Work>(
        &self,
        mut prep: Prep,
        mut work: Work,
    ) -> Result<TimedOut, E>
    where
        Prep: FnMut(u64) -> Result<S, E>,
        Work: FnMut(&mut S) -> Result<RunOut, E>,
    {
        let mut total_ns: u64 = 0;
        let mut last = RunOut::default();
        for iter_idx in 0..self.iters {
            let mut state = black_box(prep(black_box(iter_idx))?);
            let t0 = Instant::now();
            let out = black_box(work(black_box(&mut state))?);
            total_ns = total_ns.saturating_add(duration_to_u64_ns(t0.elapsed()));
            last = out;
            drop(black_box(state));
        }
        Ok(TimedOut::new(total_ns, last))
    }
}

type CaseFn = Box<dyn FnMut(&RunCtx<'_>) -> Result<TimedOut, String>>;

struct CaseEntry {
    id: String,
    group: String,
    skipped: Option<String>,
    opts: CaseOpts,
    func: Option<CaseFn>,
}

/// Composable Worker Protocol v1 benchmark suite builder.
#[derive(Default)]
pub struct Suite {
    runtime: RuntimeOpts,
    cases: Vec<CaseEntry>,
    seen: HashSet<String>,
}

impl Suite {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Configures optional runtime hints reported in the `init` reply.
    #[allow(clippy::missing_const_for_fn)]
    pub fn set_runtime(&mut self, runtime: RuntimeOpts) -> &mut Self {
        self.runtime = runtime;
        self
    }

    /// Registers an infallible synchronous benchmark case.
    pub fn case<F>(&mut self, id: impl Into<String>, opts: CaseOpts, mut func: F)
    where
        F: FnMut() -> RunOut + 'static,
    {
        self.case_timed::<Infallible, _>(id, opts, move |ctx| Ok(ctx.measure(|_| func())));
    }

    /// Registers a fallible synchronous benchmark case. Errors are reported cleanly via JSONL.
    pub fn case_try<E, F>(&mut self, id: impl Into<String>, opts: CaseOpts, mut func: F)
    where
        E: Display,
        F: FnMut() -> Result<RunOut, E> + 'static,
    {
        self.case_timed(id, opts, move |ctx| ctx.measure_try(|_| func()));
    }

    /// Registers a case with explicit per-round / per-iteration timing control via [`RunCtx`].
    pub fn case_timed<E, F>(&mut self, id: impl Into<String>, opts: CaseOpts, mut func: F)
    where
        E: Display,
        F: FnMut(&RunCtx<'_>) -> Result<TimedOut, E> + 'static,
    {
        let boxed: CaseFn = Box::new(move |ctx| func(ctx).map_err(|err| err.to_string()));
        self.push_entry(id.into(), opts, None, Some(boxed));
    }

    /// Registers metadata for a case without a runnable body (for fast `init.is_list()` discovery).
    pub fn case_meta(&mut self, id: impl Into<String>, opts: CaseOpts) {
        self.push_entry(id.into(), opts, None, None);
    }

    /// Registers a skipped case with an explanatory reason.
    pub fn skip(&mut self, id: impl Into<String>, reason: impl Into<String>, opts: CaseOpts) {
        let reason_str = reason.into();
        let reason_final = if reason_str.is_empty() { "skipped".to_owned() } else { reason_str };
        self.push_entry(id.into(), opts, Some(reason_final), None);
    }

    fn push_entry(
        &mut self,
        id: String,
        opts: CaseOpts,
        skipped: Option<String>,
        func: Option<CaseFn>,
    ) {
        assert!(!id.trim().is_empty(), "suite case id must be non-blank");
        assert!(self.seen.insert(id.clone()), "{}", format_args!("duplicate suite case id: {id}"));
        let group = opts.group.clone().unwrap_or_else(|| default_group(&id));
        self.cases.push(CaseEntry { id, group, skipped, opts, func });
    }

    /// Runs the Worker Protocol v1 loop, returning a descriptive error instead of panicking.
    ///
    /// # Errors
    /// Returns an error if stdin/stdout I/O fails, a request violates Worker Protocol v1, or a
    /// benchmark case fails.
    pub fn run_main_result(self) -> Result<(), String> {
        drive_worker(|_| Ok(self))
    }

    /// Runs the Worker Protocol v1 loop, exiting with status 1 on protocol or case errors.
    pub fn run_main(self) {
        if let Err(err) = self.run_main_result() {
            eprintln!("mel_suite error: {err}");
            std::process::exit(1);
        }
    }
}

/// Runs a Worker Protocol v1 session with lazy registration after reading Melpomene's `init`
/// request (`mode`, `filter`, `jit`, `seed`), so `--list` and filtered runs skip expensive setup.
///
/// # Errors
/// Returns an error if `setup` fails, stdin/stdout I/O fails, a request violates Worker Protocol
/// v1, or a benchmark case fails.
pub fn run_with<E, F>(setup: F) -> Result<(), String>
where
    E: Display,
    F: FnOnce(&InitCtx, &mut Suite) -> Result<(), E>,
{
    drive_worker(|init| {
        let mut suite = Suite::new();
        setup(init, &mut suite).map_err(|err| err.to_string())?;
        Ok(suite)
    })
}

/// Matches `target` against Melpomene's case-insensitive filter syntax (comma-separated OR
/// clauses, `+`-separated AND terms within a clause, leading `!` NOT exclusions).
#[must_use]
pub fn matches_filter(pattern: &str, target: &str) -> bool {
    let mut pos: Vec<Vec<String>> = Vec::new();
    let mut neg: Vec<String> = Vec::new();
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
    let target_low = target.to_ascii_lowercase();
    let pos_ok = pos.is_empty()
        || pos.iter().any(|clause| clause.iter().all(|term| target_low.contains(term.as_str())));
    let neg_ok = neg.iter().all(|term| !target_low.contains(term.as_str()));
    pos_ok && neg_ok
}

fn drive_worker<F>(on_init: F) -> Result<(), String>
where
    F: FnOnce(&InitCtx) -> Result<Suite, String>,
{
    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut out = io::BufWriter::new(stdout.lock());
    let mut timing_fd = TimingFd::from_env();
    let mut suite: Option<Suite> = None;
    let mut on_init = Some(on_init);

    for raw_line in stdin.lock().lines() {
        let line = raw_line.map_err(|err| format!("stdin read error: {err}"))?;
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if !validate_json_object(trimmed) {
            let err = "malformed JSON request".to_owned();
            let _ = write_error_reply(&mut out, &err);
            return Err(err);
        }
        match extract_json_str(trimmed, "cmd").as_deref() {
            Some("init") => {
                let init_ctx = parse_init_ctx(trimmed);
                let init_res = on_init
                    .take()
                    .ok_or_else(|| "duplicate init command".to_owned())
                    .and_then(|init_fn| init_fn(&init_ctx))
                    .and_then(|built| format_init_reply(&built).map(|reply| (built, reply)));
                match init_res {
                    Ok((built, reply)) => {
                        write_reply(&mut out, &reply)?;
                        suite = Some(built);
                    }
                    Err(err) => {
                        let _ = write_error_reply(&mut out, &err);
                        return Err(err);
                    }
                }
            }
            Some("run") => {
                let Some(active_suite) = suite.as_mut() else {
                    let err = "received 'run' before 'init'".to_owned();
                    let _ = write_error_reply(&mut out, &err);
                    return Err(err);
                };
                match handle_run(trimmed, active_suite, &mut timing_fd) {
                    Ok(reply) => write_reply(&mut out, &reply)?,
                    Err(err) => {
                        let _ = write_error_reply(&mut out, &err);
                        return Err(err);
                    }
                }
            }
            Some("quit") => {
                timing_fd.emit_done();
                return Ok(());
            }
            other => {
                let err = format!("unknown worker command: {other:?}");
                let _ = write_error_reply(&mut out, &err);
                return Err(err);
            }
        }
    }
    timing_fd.emit_done();
    Ok(())
}

fn parse_init_ctx(line: &str) -> InitCtx {
    let mode = InitMode::from_wire(extract_json_str(line, "mode").as_deref());
    let filter = extract_json_str(line, "filter").filter(|s| !s.trim().is_empty());
    let jit = extract_json_bool(line, "jit").unwrap_or(false);
    let seed: u32 = extract_json_u64(line, "seed")
        .and_then(|v| std::convert::TryFrom::try_from(v).ok())
        .unwrap_or(1);
    InitCtx { mode, filter, jit, seed }
}

fn format_init_reply(suite: &Suite) -> Result<String, String> {
    let mut buf = format!("{{\"protocol\":{PROTOCOL_VERSION},\"cases\":[");
    for (idx, entry) in suite.cases.iter().enumerate() {
        if idx > 0 {
            buf.push(',');
        }
        buf.push_str("{\"id\":");
        push_json_str(&mut buf, &entry.id);
        buf.push_str(",\"group\":");
        push_json_str(&mut buf, &entry.group);
        if let Some(ref reason) = entry.skipped {
            buf.push_str(",\"skipped\":");
            push_json_str(&mut buf, reason);
        }
        append_case_opts_json(&mut buf, &entry.opts)?;
        buf.push('}');
    }
    buf.push(']');
    #[cfg(unix)]
    buf.push_str(",\"capabilities\":[\"timing_fd\"]");
    if !suite.runtime.is_empty() {
        append_runtime_opts_json(&mut buf, suite.runtime);
    }
    buf.push_str("}\n");
    Ok(buf)
}

fn append_case_opts_json(buf: &mut String, opts: &CaseOpts) -> Result<(), String> {
    if opts.cold {
        buf.push_str(",\"cold\":true");
    }
    push_opt_u64(buf, "iters", opts.iters);
    push_opt_u64(buf, "min_iters", opts.min_iters);
    push_opt_u64(buf, "max_iters", opts.max_iters);
    push_opt_u64(buf, "warmup_iters", opts.warmup_iters);
    push_opt_u64(buf, "max_warmup_ms", opts.max_warmup_ms);
    push_opt_u64(buf, "rounds", opts.rounds);
    push_opt_u64(buf, "target_ms", opts.target_ms);
    if let Some(ref ei) = opts.extra_info_json {
        let clean = validate_raw_json_obj("extra_info", ei, None)?;
        buf.push_str(",\"extra_info\":");
        buf.push_str(clean);
    }
    if let Some(ref diag) = opts.diagnostics_json {
        let clean = validate_raw_json_obj("diagnostics", diag, Some(MAX_DIAGNOSTICS_BYTES))?;
        buf.push_str(",\"diagnostics\":");
        buf.push_str(clean);
    }
    Ok(())
}

fn append_runtime_opts_json(buf: &mut String, rt: RuntimeOpts) {
    buf.push_str(",\"runtime\":{");
    let mut first = true;
    push_obj_opt_bool(buf, &mut first, "jit", rt.jit);
    push_obj_opt_u64(buf, &mut first, "jit_min_iters", rt.jit_min_iters);
    push_obj_opt_u64(buf, &mut first, "jit_loop_iters", rt.jit_loop_iters);
    push_obj_opt_u64(buf, &mut first, "min_warm_iters", rt.min_warm_iters);
    push_obj_opt_u64(buf, &mut first, "min_warm_ms", rt.min_warm_ms);
    buf.push('}');
}

fn handle_run(line: &str, suite: &mut Suite, timing_fd: &mut TimingFd) -> Result<String, String> {
    let idx_u64 = extract_json_u64(line, "idx").ok_or_else(|| "missing idx".to_owned())?;
    let idx: usize = std::convert::TryFrom::try_from(idx_u64)
        .map_err(|_| format!("case idx out of range: {idx_u64}"))?;
    let iters = extract_json_u64(line, "iters").ok_or_else(|| "missing iters".to_owned())?;
    if iters < 1 {
        return Err(format!("invalid iters: {iters}"));
    }
    let phase = Phase::from_wire(extract_json_str(line, "phase").as_deref());
    let round = extract_json_u64(line, "round");

    let entry = suite.cases.get_mut(idx).ok_or_else(|| format!("case idx out of range: {idx}"))?;
    let case_id = entry.id.as_str();
    let func = entry
        .func
        .as_mut()
        .ok_or_else(|| format!("cannot run skipped or metadata-only case '{case_id}'"))?;

    if phase == Phase::Measure {
        timing_fd.emit_ready();
    }
    let ctx = RunCtx { id: case_id, iters, phase, round };
    let timed = func(&ctx)?;
    format_run_reply(iters, &timed, entry.opts.extra_info_json.as_deref())
}

fn format_run_reply(
    iters: u64,
    timed: &TimedOut,
    default_extra_info: Option<&str>,
) -> Result<String, String> {
    let mut buf = format!("{{\"iters\":{iters},\"total_ns\":{}", timed.total_ns);
    if let Some(ref parity) = timed.out.parity {
        buf.push_str(",\"parity\":");
        push_json_str(&mut buf, parity);
    }
    if let Some(ei) = timed.out.extra_info_json.as_deref().or(default_extra_info) {
        let clean = validate_raw_json_obj("extra_info", ei, None)?;
        buf.push_str(",\"extra_info\":");
        buf.push_str(clean);
    }
    if let Some(ref diag) = timed.out.diagnostics_json {
        let clean = validate_raw_json_obj("diagnostics", diag, Some(MAX_DIAGNOSTICS_BYTES))?;
        buf.push_str(",\"diagnostics\":");
        buf.push_str(clean);
    }
    buf.push_str("}\n");
    Ok(buf)
}

fn write_reply(out: &mut impl Write, payload: &str) -> Result<(), String> {
    out.write_all(payload.as_bytes())
        .and_then(|()| out.flush())
        .map_err(|err| format!("stdout write error: {err}"))
}

fn write_error_reply(out: &mut impl Write, message: &str) -> Result<(), String> {
    let mut buf = String::from("{\"ok\":false,\"error\":");
    push_json_str(&mut buf, message);
    buf.push_str("}\n");
    write_reply(out, &buf)
}

fn duration_to_u64_ns(dur: Duration) -> u64 {
    std::convert::TryFrom::try_from(dur.as_nanos()).unwrap_or(u64::MAX)
}

fn default_group(id: &str) -> String {
    let mut best = id.len();
    for sep in &["[", "::"] {
        if let Some(pos) = id.find(sep).filter(|&p| p > 0 && p < best) {
            best = pos;
        }
    }
    id[..best].to_owned()
}

fn validate_raw_json_obj<'a>(
    field: &str,
    raw: &'a str,
    max_bytes: Option<usize>,
) -> Result<&'a str, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(format!("{field} JSON must be non-empty"));
    }
    if trimmed.contains('\n') || trimmed.contains('\r') {
        return Err(format!("{field} JSON must be single-line (no newlines)"));
    }
    if !validate_json_object(trimmed) {
        return Err(format!("{field} must be a valid JSON object"));
    }
    if let Some(limit) = max_bytes.filter(|&limit| trimmed.len() > limit) {
        return Err(format!(
            "{field} JSON exceeds maximum size of {limit} bytes (got {})",
            trimmed.len()
        ));
    }
    Ok(trimmed)
}

fn push_opt_u64(buf: &mut String, key: &str, val: Option<u64>) {
    if let Some(v) = val {
        let _ = write!(buf, ",\"{key}\":{v}");
    }
}

fn push_obj_opt_bool(buf: &mut String, first: &mut bool, key: &str, val: Option<bool>) {
    if let Some(v) = val {
        if !*first {
            buf.push(',');
        }
        let _ = write!(buf, "\"{key}\":{v}");
        *first = false;
    }
}

fn push_obj_opt_u64(buf: &mut String, first: &mut bool, key: &str, val: Option<u64>) {
    if let Some(v) = val {
        if !*first {
            buf.push(',');
        }
        let _ = write!(buf, "\"{key}\":{v}");
        *first = false;
    }
}

fn push_json_str(buf: &mut String, s: &str) {
    buf.push('"');
    for ch in s.chars() {
        match ch {
            '"' => buf.push_str("\\\""),
            '\\' => buf.push_str("\\\\"),
            '\n' => buf.push_str("\\n"),
            '\r' => buf.push_str("\\r"),
            '\t' => buf.push_str("\\t"),
            c if u32::from(c) < 0x20 => {
                let _ = write!(buf, "\\u{:04x}", u32::from(c));
            }
            c => buf.push(c),
        }
    }
    buf.push('"');
}

struct TimingFd {
    fd: Option<u32>,
    #[cfg(unix)]
    file: Option<std::fs::File>,
    sent_ready: bool,
    sent_done: bool,
}

impl TimingFd {
    fn from_env() -> Self {
        let fd = std::env::var("MEL_TIMING_FD")
            .ok()
            .and_then(|raw| raw.trim().parse::<u32>().ok())
            .filter(|&v| v >= 3);
        Self {
            fd,
            #[cfg(unix)]
            file: None,
            sent_ready: false,
            sent_done: false,
        }
    }

    fn emit_ready(&mut self) {
        if self.sent_ready {
            return;
        }
        let Some(fd) = self.fd else {
            return;
        };
        if self.write_signal(fd, b"READY\n") {
            self.sent_ready = true;
        } else {
            self.fd = None;
        }
    }

    fn emit_done(&mut self) {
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
            let Ok(opened) = std::fs::OpenOptions::new().append(true).open(path) else {
                self.fd = None;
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
            self.fd = None;
            false
        }
    }

    #[cfg(not(unix))]
    #[allow(clippy::unused_self, clippy::missing_const_for_fn)]
    fn write_signal(&mut self, _fd: u32, _payload: &[u8]) -> bool {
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

fn parse_hex4(s: &str, start: usize) -> Option<u16> {
    let slice = s.get(start..start.checked_add(4)?)?;
    if !slice.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    u16::from_str_radix(slice, 16).ok()
}

fn parse_json_string_at(s: &str, start: usize) -> Option<(String, usize)> {
    let b = s.as_bytes();
    if b.get(start) != Some(&b'"') {
        return None;
    }
    let mut out = String::new();
    let mut pos = start + 1;
    while pos < b.len() {
        let byte = b[pos];
        if byte == b'"' {
            return Some((out, pos + 1));
        }
        if byte == b'\\' {
            pos += 1;
            let esc = *b.get(pos)?;
            pos += 1;
            match esc {
                b'"' => out.push('"'),
                b'\\' => out.push('\\'),
                b'/' => out.push('/'),
                b'b' => out.push('\u{0008}'),
                b'f' => out.push('\u{000c}'),
                b'n' => out.push('\n'),
                b'r' => out.push('\r'),
                b't' => out.push('\t'),
                b'u' => {
                    let code = parse_hex4(s, pos)?;
                    pos += 4;
                    if (0xD800..=0xDBFF).contains(&code) {
                        if b.get(pos) == Some(&b'\\') && b.get(pos + 1) == Some(&b'u') {
                            let lo = parse_hex4(s, pos + 2)?;
                            if (0xDC00..=0xDFFF).contains(&lo) {
                                pos += 6;
                                let cp = 0x10000
                                    + (u32::from(code - 0xD800) << 10)
                                    + u32::from(lo - 0xDC00);
                                out.push(char::from_u32(cp)?);
                                continue;
                            }
                        }
                        out.push('\u{FFFD}');
                    } else if (0xDC00..=0xDFFF).contains(&code) {
                        out.push('\u{FFFD}');
                    } else {
                        out.push(char::from_u32(u32::from(code))?);
                    }
                }
                _ => return None,
            }
        } else if byte < 0x20 {
            return None;
        } else {
            let ch = s[pos..].chars().next()?;
            out.push(ch);
            pos += ch.len_utf8();
        }
    }
    None
}

const fn skip_ws(s: &str, mut i: usize) -> usize {
    let b = s.as_bytes();
    while i < b.len() && matches!(b[i], b' ' | b'\t' | b'\r' | b'\n') {
        i += 1;
    }
    i
}

fn is_json_delim(s: &str, idx: usize) -> bool {
    match s.as_bytes().get(idx) {
        None => true,
        Some(&b) => matches!(b, b',' | b'}' | b']' | b' ' | b'\t' | b'\r' | b'\n'),
    }
}

fn skip_json_number(s: &str, start: usize) -> Option<usize> {
    let b = s.as_bytes();
    let mut i = start;
    if b.get(i) == Some(&b'-') {
        i += 1;
    }
    match *b.get(i)? {
        b'0' => i += 1,
        b'1'..=b'9' => {
            i += 1;
            while i < b.len() && b[i].is_ascii_digit() {
                i += 1;
            }
        }
        _ => return None,
    }
    if b.get(i) == Some(&b'.') {
        i += 1;
        let frac_start = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == frac_start {
            return None;
        }
    }
    if matches!(b.get(i), Some(&b'e' | &b'E')) {
        i += 1;
        if matches!(b.get(i), Some(&b'+' | &b'-')) {
            i += 1;
        }
        let exp_start = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == exp_start {
            return None;
        }
    }
    is_json_delim(s, i).then_some(i)
}

fn skip_json_object(s: &str, start: usize, depth: usize) -> Option<usize> {
    let b = s.as_bytes();
    let mut i = skip_ws(s, start + 1);
    if b.get(i) == Some(&b'}') {
        return Some(i + 1);
    }
    loop {
        let (_, after_key) = parse_json_string_at(s, i)?;
        let colon = skip_ws(s, after_key);
        if b.get(colon) != Some(&b':') {
            return None;
        }
        let after_val = skip_json_value(s, colon + 1, depth + 1)?;
        i = skip_ws(s, after_val);
        match *b.get(i)? {
            b',' => i = skip_ws(s, i + 1),
            b'}' => return Some(i + 1),
            _ => return None,
        }
    }
}

fn skip_json_array(s: &str, start: usize, depth: usize) -> Option<usize> {
    let b = s.as_bytes();
    let mut i = skip_ws(s, start + 1);
    if b.get(i) == Some(&b']') {
        return Some(i + 1);
    }
    loop {
        let after_val = skip_json_value(s, i, depth + 1)?;
        i = skip_ws(s, after_val);
        match *b.get(i)? {
            b',' => i = skip_ws(s, i + 1),
            b']' => return Some(i + 1),
            _ => return None,
        }
    }
}

fn skip_json_value(s: &str, start: usize, depth: usize) -> Option<usize> {
    if depth > MAX_JSON_DEPTH {
        return None;
    }
    let i = skip_ws(s, start);
    let b = s.as_bytes();
    match *b.get(i)? {
        b'"' => parse_json_string_at(s, i).map(|(_, next)| next),
        b'{' => skip_json_object(s, i, depth),
        b'[' => skip_json_array(s, i, depth),
        b't' => (s[i..].starts_with("true") && is_json_delim(s, i + 4)).then_some(i + 4),
        b'f' => (s[i..].starts_with("false") && is_json_delim(s, i + 5)).then_some(i + 5),
        b'n' => (s[i..].starts_with("null") && is_json_delim(s, i + 4)).then_some(i + 4),
        b'-' | b'0'..=b'9' => skip_json_number(s, i),
        _ => None,
    }
}

#[allow(clippy::option_if_let_else)] // MSRV 1.66+: avoids Option::is_some_and (1.70)
fn validate_json_object(s: &str) -> bool {
    let i = skip_ws(s, 0);
    if s.as_bytes().get(i) != Some(&b'{') {
        return false;
    }
    match skip_json_object(s, i, 0) {
        Some(end) => skip_ws(s, end) == s.len(),
        None => false,
    }
}

/// Top-level JSON object scanner that respects string literals and nested `{}`/`[]`.
fn find_json_field<'a>(line: &'a str, target_key: &str) -> Option<&'a str> {
    let mut i = skip_ws(line, 0);
    if line.as_bytes().get(i) != Some(&b'{') {
        return None;
    }
    i = skip_ws(line, i + 1);
    if line.as_bytes().get(i) == Some(&b'}') {
        return None;
    }
    while i < line.len() {
        let (key, after_key) = parse_json_string_at(line, i)?;
        let colon = skip_ws(line, after_key);
        if line.as_bytes().get(colon) != Some(&b':') {
            return None;
        }
        let val_start = skip_ws(line, colon + 1);
        if key == target_key {
            return Some(&line[val_start..]);
        }
        let after_val = skip_json_value(line, val_start, 1)?;
        i = skip_ws(line, after_val);
        if line.as_bytes().get(i) == Some(&b',') {
            i = skip_ws(line, i + 1);
        } else {
            return None;
        }
    }
    None
}

fn extract_json_str(line: &str, key: &str) -> Option<String> {
    let val = find_json_field(line, key)?;
    parse_json_string_at(val, 0).map(|(s, _)| s)
}

fn extract_json_u64(line: &str, key: &str) -> Option<u64> {
    let val = find_json_field(line, key)?;
    let end = val.bytes().take_while(u8::is_ascii_digit).count();
    if end == 0 || !is_json_delim(val, end) || (end > 1 && val.as_bytes()[0] == b'0') {
        return None;
    }
    val[..end].parse().ok()
}

fn extract_json_bool(line: &str, key: &str) -> Option<bool> {
    let val = find_json_field(line, key)?;
    if val.starts_with("true") && is_json_delim(val, 4) {
        Some(true)
    } else if val.starts_with("false") && is_json_delim(val, 5) {
        Some(false)
    } else {
        None
    }
}

impl fmt::Debug for CaseOpts {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CaseOpts")
            .field("group", &self.group)
            .field("cold", &self.cold)
            .field("iters", &self.iters)
            .finish_non_exhaustive()
    }
}
