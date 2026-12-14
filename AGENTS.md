# Roche Agent Guidelines

## Local Verification Before Saying Work Is Done

Never declare a change ready, hand it back to the user as complete, or cut a release tag until every check for every modified stack has passed on the **final** edited tree.

The git `pre-commit` hooks (`.pre-commit-config.yaml`) intentionally stay fast for Android and **do not run Gradle**. Any edit under `android/` — even a one-line change or test addition — requires running Gradle explicitly.

### Required checks by touched area

- **Android (`android/`)**
  ```
  ./android/gradlew -p android preflight
  ```
  `preflight` formats with ktfmt (`spotlessApply`) and runs `detekt`, `:app:lintDebug`, `:app:testDebugUnitTest`, `:app:compileDebugAndroidTestKotlin`, `:baselineprofile:compileNonMinifiedReleaseKotlin`, `:releasesmoke:compileReleaseKotlin`, and `:app:assembleRelease` — matching CI's `checks` job.
  - On macOS, `./android/gradlew` needs access to the JDK and Gradle caches outside the workspace sandbox. If a sandboxed run fails with `Unable to locate a Java Runtime`, retry outside the sandbox — **never** skip Android verification because of sandbox restrictions.
  - If you change Compose UI, navigation, or `androidTest/`, also run `./android/gradlew -p android :app:pixel10ProApi37DebugAndroidTest` (or `connectedDebugAndroidTest`) when an emulator/device is available, or explicitly state that instrumented tests were not run locally.

- **Rust (`core/`, `core-ffi/`, `server/`, `Cargo.toml`, `Cargo.lock`, `.sqlx/`, `deny.toml`)**
  ```
  cargo fmt --all -- --check
  SQLX_OFFLINE=true cargo clippy --workspace --all-targets -- -D warnings
  SQLX_OFFLINE=true cargo test --workspace --locked
  ```
  - When touching `Cargo.toml`, `Cargo.lock`, or `deny.toml`, also run `cargo deny check` and `cargo machete`.
  - When changing SQLx compile-time checked queries, regenerate `.sqlx/` offline metadata so `SQLX_OFFLINE=true` builds cleanly.
  - When touching web/server integration or before a release, ensure `web/dist` is built and verify `SQLX_OFFLINE=true cargo build --release --locked -p roche-server`.

- **Web (`web/`, `web-a11y/`)**
  ```
  pnpm --dir web check && pnpm --dir web test && pnpm --dir web build
  ```
  - Note: Rust embeds `web/dist`, so build `web` before running Rust server builds/tests when web assets changed.
  - When changing web UI routes, markup, contrast, or styles, also run `web-a11y` against a built `roche-server` binary (`ROCHE_SERVER_BIN=... pnpm --dir web-a11y test`).

- **Workflows & repo hygiene (`.github/workflows/`, YAML/TOML/XML)**
  - Run `prek run --all-files` (or on touched files). CI enforces `zizmor --persona=pedantic` on `.github/workflows/`.

## Repo Conventions & Common Pitfalls

- **No `.sh` wrapper scripts**: Keep build, lint, and test orchestration in Gradle (`android/build.gradle.kts`), Cargo, pnpm, and `.pre-commit-config.yaml`.
- **Strict Kotlin checks**: `detekt` runs with `allRules = true` (`android/config/detekt/detekt.yml`), and Kotlin compiles with `-Werror` (including tests). Split new tests into focused test classes/helpers rather than pushing existing test files past `LargeClass` (600) or `LongMethod` (60).
- **Local PDF & sync URL schemes**:
  - Android local-only PDFs use `LOCAL_PDF_SCHEME = "localpdf://"` (`android/app/src/main/kotlin/com/grayvines/roche/core/UrlUtils.kt`), not `local-pdf://`.
  - `isSyncableItemUrl` (`UrlSecurity.kt`) mirrors `is_valid_sync_item_url` (`server/src/service/sync.rs`): it rejects non-HTTP(S) schemes and credentialed URLs (`user:pass@`), while `isSyncablePublicUrl` additionally blocks private/loopback/tailnet hosts for feeds and boards.
