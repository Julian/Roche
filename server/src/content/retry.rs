use std::{future::Future, time::Duration};

/// Executes `op`, retrying up to `max_retries` times whenever `should_retry(&err)` returns `true`.
///
/// Before each retry attempt `retry_index` (`0..max_retries`), `on_retry(retry_index, &err)` is
/// awaited to perform caller-defined backoff, delay, or host-level pacing.
pub async fn retry_async<T, E, Op, OpFut, ShouldRetry, OnRetry, OnRetryFut>(
    max_retries: usize,
    mut op: Op,
    mut should_retry: ShouldRetry,
    mut on_retry: OnRetry,
) -> Result<T, E>
where
    Op: FnMut() -> OpFut,
    OpFut: Future<Output = Result<T, E>>,
    ShouldRetry: FnMut(&E) -> bool,
    OnRetry: FnMut(usize, &E) -> OnRetryFut,
    OnRetryFut: Future<Output = ()>,
{
    let mut attempt = 0usize;
    loop {
        let retry_fut = match op().await {
            Ok(val) => return Ok(val),
            Err(err) if attempt < max_retries && should_retry(&err) => on_retry(attempt, &err),
            Err(err) => return Err(err),
        };
        retry_fut.await;
        attempt += 1;
    }
}

/// Convenience wrapper around [`retry_async`] that sleeps for `delays[retry_index]` between
/// retryable failures, skipping `tokio::time::sleep` when a delay is [`Duration::ZERO`].
pub async fn retry_with_delays<T, E, Op, OpFut, ShouldRetry>(
    delays: &[Duration],
    op: Op,
    should_retry: ShouldRetry,
) -> Result<T, E>
where
    Op: FnMut() -> OpFut,
    OpFut: Future<Output = Result<T, E>>,
    ShouldRetry: FnMut(&E) -> bool,
{
    retry_async(delays.len(), op, should_retry, |retry_index, _| {
        let delay = delays[retry_index];
        async move {
            if !delay.is_zero() {
                tokio::time::sleep(delay).await;
            }
        }
    })
    .await
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use super::{retry_async, retry_with_delays};

    #[derive(Debug, Clone, PartialEq, Eq)]
    struct TestError {
        label: &'static str,
        retryable: bool,
    }

    impl TestError {
        const fn retryable(label: &'static str) -> Self {
            Self { label, retryable: true }
        }

        const fn fatal(label: &'static str) -> Self {
            Self { label, retryable: false }
        }

        const fn is_retryable(&self) -> bool {
            self.retryable
        }
    }

    #[tokio::test]
    async fn test_retry_async_succeeds_on_first_try() {
        let mut attempts = 0usize;
        let mut should_retry_calls = 0usize;
        let mut retry_events: Vec<(usize, &'static str)> = Vec::new();

        let res: Result<&str, TestError> = retry_async(
            3,
            || {
                attempts += 1;
                std::future::ready(Ok("first"))
            },
            |err: &TestError| {
                should_retry_calls += 1;
                err.is_retryable()
            },
            |retry_index, err: &TestError| {
                retry_events.push((retry_index, err.label));
                std::future::ready(())
            },
        )
        .await;

        assert_eq!(res, Ok("first"));
        assert_eq!(attempts, 1);
        assert_eq!(should_retry_calls, 0);
        assert_eq!(retry_events, Vec::<(usize, &str)>::new());
    }

    #[tokio::test]
    async fn test_retry_async_retries_retryable_errors_up_to_budget() {
        let mut attempts = 0usize;
        let mut retry_events: Vec<(usize, &'static str)> = Vec::new();

        let res = retry_async(
            2,
            || {
                attempts += 1;
                let out = match attempts {
                    1 => Err(TestError::retryable("e1")),
                    2 => Err(TestError::retryable("e2")),
                    _ => Ok("recovered"),
                };
                std::future::ready(out)
            },
            TestError::is_retryable,
            |retry_index, err| {
                retry_events.push((retry_index, err.label));
                std::future::ready(())
            },
        )
        .await;

        assert_eq!(res, Ok("recovered"));
        assert_eq!(attempts, 3);
        assert_eq!(retry_events, vec![(0, "e1"), (1, "e2")]);
    }

    #[tokio::test]
    async fn test_retry_async_stops_immediately_on_non_retryable_error() {
        let mut attempts = 0usize;
        let mut retry_events: Vec<(usize, &'static str)> = Vec::new();

        let res: Result<&str, TestError> = retry_async(
            3,
            || {
                attempts += 1;
                std::future::ready(Err(TestError::fatal("bad-request")))
            },
            TestError::is_retryable,
            |retry_index, err| {
                retry_events.push((retry_index, err.label));
                std::future::ready(())
            },
        )
        .await;

        assert_eq!(res, Err(TestError::fatal("bad-request")));
        assert_eq!(attempts, 1);
        assert_eq!(retry_events, Vec::<(usize, &str)>::new());

        // Also stops immediately when a retryable error is followed by a non-retryable one.
        let mut mixed_attempts = 0usize;
        let mut mixed_events: Vec<(usize, &'static str)> = Vec::new();
        let mixed_res: Result<&str, TestError> = retry_async(
            3,
            || {
                mixed_attempts += 1;
                let err = if mixed_attempts == 1 {
                    TestError::retryable("transient")
                } else {
                    TestError::fatal("not-found")
                };
                std::future::ready(Err(err))
            },
            TestError::is_retryable,
            |retry_index, err| {
                mixed_events.push((retry_index, err.label));
                std::future::ready(())
            },
        )
        .await;

        assert_eq!(mixed_res, Err(TestError::fatal("not-found")));
        assert_eq!(mixed_attempts, 2);
        assert_eq!(mixed_events, vec![(0, "transient")]);
    }

    #[tokio::test]
    async fn test_retry_async_returns_final_error_after_exhausting_budget() {
        let mut attempts = 0usize;
        let mut retry_events: Vec<(usize, &'static str)> = Vec::new();

        let res: Result<&str, TestError> = retry_async(
            2,
            || {
                attempts += 1;
                let label = match attempts {
                    1 => "e1",
                    2 => "e2",
                    _ => "e3",
                };
                std::future::ready(Err(TestError::retryable(label)))
            },
            TestError::is_retryable,
            |retry_index, err| {
                retry_events.push((retry_index, err.label));
                std::future::ready(())
            },
        )
        .await;

        assert_eq!(res, Err(TestError::retryable("e3")));
        assert_eq!(attempts, 3);
        assert_eq!(retry_events, vec![(0, "e1"), (1, "e2")]);

        // Zero retry budget executes once without invoking should_retry or on_retry.
        let mut zero_attempts = 0usize;
        let mut zero_should_retry = 0usize;
        let mut zero_on_retry = 0usize;
        let zero_res: Result<&str, TestError> = retry_async(
            0,
            || {
                zero_attempts += 1;
                std::future::ready(Err(TestError::retryable("only")))
            },
            |err| {
                zero_should_retry += 1;
                err.is_retryable()
            },
            |_, _| {
                zero_on_retry += 1;
                std::future::ready(())
            },
        )
        .await;

        assert_eq!(zero_res, Err(TestError::retryable("only")));
        assert_eq!(zero_attempts, 1);
        assert_eq!(zero_should_retry, 0);
        assert_eq!(zero_on_retry, 0);
    }

    #[tokio::test]
    async fn test_retry_with_delays_zero_delay_and_budget() {
        let started = tokio::time::Instant::now();
        let handle = tokio::spawn(async {
            let mut attempts = 0usize;
            let res = retry_with_delays(
                &[Duration::ZERO, Duration::ZERO],
                || {
                    attempts += 1;
                    std::future::ready(if attempts < 3 {
                        Err(TestError::retryable("flaky"))
                    } else {
                        Ok("recovered-zero-delay")
                    })
                },
                TestError::is_retryable,
            )
            .await;
            (res, attempts)
        });

        let (res, attempts) = handle.await.expect("retry_with_delays task should not panic");
        assert!(started.elapsed() < Duration::from_secs(1));
        assert_eq!(res, Ok("recovered-zero-delay"));
        assert_eq!(attempts, 3);

        // Exhausting a delay slice returns the final error after delays.len() + 1 attempts.
        let mut exhausted_attempts = 0usize;
        let exhausted: Result<&str, TestError> = retry_with_delays(
            &[Duration::ZERO, Duration::ZERO],
            || {
                exhausted_attempts += 1;
                let label = match exhausted_attempts {
                    1 => "a1",
                    2 => "a2",
                    _ => "a3",
                };
                std::future::ready(Err(TestError::retryable(label)))
            },
            TestError::is_retryable,
        )
        .await;
        assert_eq!(exhausted, Err(TestError::retryable("a3")));
        assert_eq!(exhausted_attempts, 3);

        // Empty delay slice runs once and returns the error immediately.
        let mut empty_attempts = 0usize;
        let empty_res: Result<&str, TestError> = retry_with_delays(
            &[],
            || {
                empty_attempts += 1;
                std::future::ready(Err(TestError::retryable("single")))
            },
            TestError::is_retryable,
        )
        .await;
        assert_eq!(empty_res, Err(TestError::retryable("single")));
        assert_eq!(empty_attempts, 1);
    }

    #[tokio::test]
    async fn test_retry_with_delays_sleeps_for_nonzero_delays() {
        let mut attempts = 0usize;
        let res = retry_with_delays(
            &[Duration::from_millis(1), Duration::from_millis(1)],
            || {
                attempts += 1;
                std::future::ready(if attempts < 3 {
                    Err(TestError::retryable("slow"))
                } else {
                    Ok("recovered-after-sleep")
                })
            },
            TestError::is_retryable,
        )
        .await;
        assert_eq!(res, Ok("recovered-after-sleep"));
        assert_eq!(attempts, 3);
    }
}
