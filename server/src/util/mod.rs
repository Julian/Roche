pub mod cache_guard;
pub mod clock;
pub mod fs_perms;
pub mod hash;
pub mod keyed_locks;
pub mod patch;
pub use cache_guard::{
    CooldownPolicy, HostCooldownCircuit, StaleCacheOutcome, StaleLookup, StaleTtlPolicy,
    StaleWhileErrorCache, StaleWhileErrorEntry, await_within_deadline, remaining_fetch_budget,
};
pub use clock::MonotonicTestClock;
pub use patch::Patch;
pub use roche_core::{
    identity_norm::{
        extract_spotify_entity_id, extract_spotify_web_entity_id, is_spotify_host,
        is_spotify_web_url, is_valid_spotify_id,
    },
    media_urls,
};
pub mod rate_limit;
pub mod terminal;
pub mod url_guard;

pub const fn default_true() -> bool {
    true
}
