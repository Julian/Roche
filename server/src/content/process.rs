use std::{
    ffi::OsStr,
    process::{ExitStatus, Stdio},
    time::Duration,
};

use thiserror::Error;
use tokio::{
    io::{AsyncRead, AsyncReadExt as _},
    process::Command,
};

/// Bounded output collected from an external subprocess via [`run_bounded_command_output`].
#[derive(Debug)]
pub struct BoundedCommandOutput {
    pub status: ExitStatus,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
    pub stdout_truncated: bool,
    #[cfg(test)]
    pub stderr_truncated: bool,
}

#[derive(Debug, Error)]
pub enum BoundedCommandError {
    #[error("command timed out")]
    TimedOut,
    #[error("failed to spawn command: {0}")]
    Spawn(std::io::Error),
    #[error("failed to read command output: {0}")]
    Io(std::io::Error),
}

async fn read_stream_capped<R: AsyncRead + Unpin>(
    mut reader: R,
    max_bytes: usize,
) -> std::io::Result<(Vec<u8>, bool)> {
    let mut buf = Vec::new();
    let limit = u64::try_from(max_bytes).unwrap_or(u64::MAX);
    (&mut reader).take(limit).read_to_end(&mut buf).await?;

    // Drain any excess bytes into a small discard buffer so the child never blocks on a full pipe.
    let mut truncated = false;
    let mut discard = [0u8; 4096];
    loop {
        let n = reader.read(&mut discard).await?;
        if n == 0 {
            break;
        }
        truncated = true;
    }
    Ok((buf, truncated))
}

/// Spawns an external CLI tool with null stdin, capped stdout/stderr memory budgets, `kill_on_drop`,
/// and an explicit timeout that kills and reaps the child if exceeded.
///
/// Passing `0` for `max_stdout_bytes` or `max_stderr_bytes` redirects that stream to `Stdio::null()`.
/// Any bytes produced beyond a non-zero cap are drained and discarded without growing memory.
pub async fn run_bounded_command_output<P, I, S>(
    program: P,
    args: I,
    max_stdout_bytes: usize,
    max_stderr_bytes: usize,
    timeout: Duration,
) -> Result<BoundedCommandOutput, BoundedCommandError>
where
    P: AsRef<OsStr>,
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(if max_stdout_bytes == 0 { Stdio::null() } else { Stdio::piped() })
        .stderr(if max_stderr_bytes == 0 { Stdio::null() } else { Stdio::piped() })
        .kill_on_drop(true);
    let mut child = cmd.spawn().map_err(BoundedCommandError::Spawn)?;
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();

    let collect_fut = async {
        let stdout_fut = async {
            match stdout {
                Some(pipe) => read_stream_capped(pipe, max_stdout_bytes).await,
                None => Ok((Vec::new(), false)),
            }
        };
        let stderr_fut = async {
            match stderr {
                Some(pipe) => read_stream_capped(pipe, max_stderr_bytes).await,
                None => Ok((Vec::new(), false)),
            }
        };
        let ((stdout_buf, stdout_truncated), (stderr_buf, stderr_truncated), status) =
            tokio::try_join!(stdout_fut, stderr_fut, child.wait())
                .map_err(BoundedCommandError::Io)?;
        #[cfg(not(test))]
        let _ = stderr_truncated;
        Ok(BoundedCommandOutput {
            status,
            stdout: stdout_buf,
            stderr: stderr_buf,
            stdout_truncated,
            #[cfg(test)]
            stderr_truncated,
        })
    };

    if let Ok(result) = tokio::time::timeout(timeout, collect_fut).await {
        result
    } else {
        let _ = child.kill().await;
        let _ = child.wait().await;
        Err(BoundedCommandError::TimedOut)
    }
}

/// Spawns an external CLI tool with null stdin/stderr and piped stdout, reading at most
/// `max_bytes` within `timeout`.
///
/// Sets `kill_on_drop(true)` and explicitly kills and reaps the child if stdout exceeds
/// `max_bytes` (returning the truncated prefix) or if `timeout` elapses (returning `None`).
/// Returns `None` if spawning fails, the process exits non-zero (without truncation), or stdout is
/// empty.
pub(super) async fn run_bounded_command_stdout<I, S>(
    program: &str,
    args: I,
    max_bytes: usize,
    timeout: Duration,
) -> Option<Vec<u8>>
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    let mut child = cmd.spawn().ok()?;
    let stdout = child.stdout.take()?;
    let read_fut = async {
        let mut buf = Vec::new();
        let limit = u64::try_from(max_bytes).unwrap_or(u64::MAX);
        let mut reader = stdout.take(limit.saturating_add(1));
        reader.read_to_end(&mut buf).await.ok()?;
        if buf.len() > max_bytes {
            drop(reader);
            let _ = child.kill().await;
            let _ = child.wait().await;
            buf.truncate(max_bytes);
            return Some(buf);
        }
        let status = child.wait().await.ok()?;
        status.success().then_some(buf)
    };
    let Ok(Some(buf)) = tokio::time::timeout(timeout, read_fut).await else {
        let _ = child.kill().await;
        let _ = child.wait().await;
        return None;
    };
    (!buf.is_empty()).then_some(buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn run_bounded_command_stdout_returns_none_for_missing_binary() {
        let out = run_bounded_command_stdout(
            "roche-nonexistent-binary-for-test-9999",
            ["--version"],
            1024,
            Duration::from_secs(1),
        )
        .await;
        assert!(out.is_none());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn run_bounded_command_stdout_handles_success_truncation_timeout_and_failure() {
        let ok = run_bounded_command_stdout(
            "/bin/sh",
            ["-c", "printf 'hello world'"],
            1024,
            Duration::from_secs(2),
        )
        .await;
        assert_eq!(ok.as_deref(), Some(b"hello world".as_slice()));

        let truncated = run_bounded_command_stdout(
            "/bin/sh",
            ["-c", "printf '0123456789abcdef'"],
            8,
            Duration::from_secs(2),
        )
        .await;
        assert_eq!(truncated.as_deref(), Some(b"01234567".as_slice()));

        let empty =
            run_bounded_command_stdout("/bin/sh", ["-c", "true"], 1024, Duration::from_secs(2))
                .await;
        assert!(empty.is_none());

        let failed = run_bounded_command_stdout(
            "/bin/sh",
            ["-c", "printf 'partial'; exit 1"],
            1024,
            Duration::from_secs(2),
        )
        .await;
        assert!(failed.is_none());

        let timed_out = run_bounded_command_stdout(
            "/bin/sh",
            ["-c", "sleep 5"],
            1024,
            Duration::from_millis(50),
        )
        .await;
        assert!(timed_out.is_none());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn run_bounded_command_output_caps_streams_without_blocking_and_reports_errors() {
        let ok = run_bounded_command_output(
            "/bin/sh",
            ["-c", "printf '0123456789abcdef'; printf 'err0123456789' >&2"],
            8,
            4,
            Duration::from_secs(2),
        )
        .await
        .expect("bounded command should succeed");
        assert!(ok.status.success());
        assert_eq!(ok.stdout, b"01234567");
        assert!(ok.stdout_truncated);
        assert_eq!(ok.stderr, b"err0");
        assert!(ok.stderr_truncated);

        let null_stdout = run_bounded_command_output(
            "/bin/sh",
            ["-c", "printf 'ignored'; printf 'stderr-msg' >&2; exit 2"],
            0,
            64,
            Duration::from_secs(2),
        )
        .await
        .expect("non-zero exit still returns output");
        assert!(!null_stdout.status.success());
        assert_eq!(null_stdout.stdout, b"");
        assert!(!null_stdout.stdout_truncated);
        assert_eq!(null_stdout.stderr, b"stderr-msg");
        assert!(!null_stdout.stderr_truncated);

        let missing = run_bounded_command_output(
            "roche-nonexistent-binary-for-test-9999",
            ["--version"],
            1024,
            1024,
            Duration::from_secs(1),
        )
        .await;
        assert!(matches!(missing, Err(BoundedCommandError::Spawn(_))));

        let timed_out = run_bounded_command_output(
            "/bin/sh",
            ["-c", "sleep 5"],
            1024,
            1024,
            Duration::from_millis(50),
        )
        .await;
        assert!(matches!(timed_out, Err(BoundedCommandError::TimedOut)));
    }
}
