use std::{ffi::OsStr, process::Stdio, time::Duration};

use tokio::{io::AsyncReadExt as _, process::Command};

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
}
