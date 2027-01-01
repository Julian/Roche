mod document;
mod itunes;
mod media_art;
pub mod musicbrainz;
mod spotify;
mod wikipedia;

use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
    time::{Duration, Instant},
};

use moka::{
    ops::compute::{CompResult, Op},
    sync::Cache,
};
use roche_core::discography::normalize_album_match_key;
use serde_json::Value;
use url::Url;

pub use self::document::{
    HtmlEnrichPolicy, SavedItemBackgroundEnrichSpec, classify_snapshot_error_for_entry,
    enrich_document_detail_with_fetcher, enrich_saved_item_in_background,
    extract_cached_pdf_reader_html, has_cached_pdf_for_item,
};
use self::document::{
    can_refresh_document_metadata, extract_paper_reader_html, should_auto_enrich_document,
};
pub use self::itunes::{
    AlbumTrack, DiscographyAlbum, extract_album_tracks, extract_artist_discography,
    infer_album_release_type,
};
#[cfg(test)]
pub use self::{
    itunes::{
        extract_metadata_album_tracks, parse_itunes_album_search_match,
        parse_itunes_artist_discography, parse_itunes_lookup_album, parse_itunes_lookup_tracks,
    },
    spotify::{
        extract_spotify_artist_uri_from_album_html, parse_spotify_embed_album,
        parse_spotify_embed_tracks,
    },
    wikipedia::{
        WikipediaSearchHit, encode_wiki_path_segment, parse_wikipedia_artist_summary_json,
        score_artist_wikipedia_hit_for_artist, select_best_artist_wikipedia_slug,
    },
};
use super::{AppError, RocheService};
use crate::{
    content::{SafeHttpClient, TextFetcher},
    db::{CatalogEntry, EntryDetailView, EntryIdentifier},
    domain::EntryKind,
    util::url_guard::sanitize_public_http_href,
};

const MAX_SUMMARY_CHARS: usize = 600;
const MAX_ENRICH_ATTEMPT_CACHE: usize = 4_096;
pub const MAX_CONCURRENT_ENRICH_TASKS: usize = 8;
const ON_DEMAND_ENRICH_COOLDOWN: Duration = Duration::from_secs(60);
const ON_DEMAND_PERMIT_WAIT: Duration = Duration::from_secs(2);
const LAZY_PDF_REFLOW_COOLDOWN: Duration = Duration::from_secs(300);
const RANKING_ENRICH_FAST_WAIT: Duration = Duration::from_millis(1_500);

/// Bounded cooldown tracker for background and on-demand enrichment attempts.
///
/// Backed by a `moka` cache configured with [`LAZY_PDF_REFLOW_COOLDOWN`] as its entry TTL
/// ceiling; callers must pass a `ttl` no greater than [`LAZY_PDF_REFLOW_COOLDOWN`].
#[derive(Debug)]
pub struct EnrichAttemptCache {
    entries: Cache<String, Instant>,
}

impl Default for EnrichAttemptCache {
    fn default() -> Self {
        Self {
            entries: Cache::builder()
                .max_capacity(MAX_ENRICH_ATTEMPT_CACHE as u64)
                .time_to_live(LAZY_PDF_REFLOW_COOLDOWN)
                .build(),
        }
    }
}

impl EnrichAttemptCache {
    #[must_use]
    pub fn has_recent_attempt(&self, key: &str, now: Instant, ttl: Duration) -> bool {
        self.entries.get(key).is_some_and(|prev| now.saturating_duration_since(prev) < ttl)
    }

    pub fn should_attempt_and_mark(&self, key: String, now: Instant, ttl: Duration) -> bool {
        let comp = self.entries.entry(key).and_compute_with(|maybe_entry| {
            if maybe_entry.as_ref().is_some_and(|e| now.saturating_duration_since(*e.value()) < ttl)
            {
                Op::Nop
            } else {
                Op::Put(now)
            }
        });
        matches!(comp, CompResult::Inserted(_) | CompResult::ReplacedWith(_))
    }

    pub fn invalidate(&self, key: &str) {
        self.entries.invalidate(key);
    }
}

/// Instance-scoped background artist & album enrichment coordinator held on [`RocheService`].
#[derive(Debug)]
pub struct ArtistEnricher {
    http_client: Option<SafeHttpClient>,
    doc_http_client: Option<SafeHttpClient>,
    attempt_cache: EnrichAttemptCache,
    semaphore: Arc<tokio::sync::Semaphore>,
}

impl ArtistEnricher {
    /// Constructs an online enricher sharing `base_client`'s underlying connection pool with
    /// dedicated per-request timeouts for artist/album metadata and document enrichment.
    #[must_use]
    pub fn online_with_client(base_client: &SafeHttpClient) -> Self {
        Self {
            http_client: Some(base_client.with_timeout(Duration::from_millis(4_000))),
            doc_http_client: Some(base_client.with_timeout(Duration::from_secs(12))),
            attempt_cache: EnrichAttemptCache::default(),
            semaphore: Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_ENRICH_TASKS)),
        }
    }

    /// Constructs a null-object enricher with no HTTP clients so enrichment never touches the network.
    #[must_use]
    pub fn disabled() -> Self {
        Self {
            http_client: None,
            doc_http_client: None,
            attempt_cache: EnrichAttemptCache::default(),
            semaphore: Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_ENRICH_TASKS)),
        }
    }

    #[must_use]
    pub const fn active_http_client(&self) -> Option<&SafeHttpClient> {
        self.http_client.as_ref()
    }

    #[must_use]
    pub const fn active_doc_http_client(&self) -> Option<&SafeHttpClient> {
        self.doc_http_client.as_ref()
    }

    pub fn clear_attempt_key(&self, key: &str) {
        self.attempt_cache.invalidate(key);
    }

    #[must_use]
    pub fn has_recent_attempt(&self, key: &str, now: Instant, ttl: Duration) -> bool {
        self.attempt_cache.has_recent_attempt(key, now, ttl)
    }

    /// Reserves a bounded concurrency permit and records `attempt_key` in the TTL cache
    /// only after acquiring a permit, so back-pressured requests remain retryable once slots free.
    pub fn try_reserve_slot(
        &self,
        attempt_key: String,
        now: Instant,
        ttl: Duration,
    ) -> Option<tokio::sync::OwnedSemaphorePermit> {
        let permit = Arc::clone(&self.semaphore).try_acquire_owned().ok()?;
        let should_attempt = self.attempt_cache.should_attempt_and_mark(attempt_key, now, ttl);
        should_attempt.then_some(permit)
    }

    /// Awaits a concurrency permit for up to `max_wait` and records `attempt_key` in the TTL
    /// cache only after acquiring the permit. Avoids silently dropping burst on-demand requests
    /// (such as a 5-card ranking cluster) when slots free up quickly.
    pub async fn reserve_slot_bounded(
        &self,
        attempt_key: String,
        now: Instant,
        ttl: Duration,
        max_wait: Duration,
    ) -> Option<tokio::sync::OwnedSemaphorePermit> {
        if !ttl.is_zero() && self.attempt_cache.has_recent_attempt(&attempt_key, now, ttl) {
            return None;
        }
        let permit = tokio::time::timeout(max_wait, Arc::clone(&self.semaphore).acquire_owned())
            .await
            .ok()?
            .ok()?;
        let should_attempt =
            self.attempt_cache.should_attempt_and_mark(attempt_key, Instant::now(), ttl);
        should_attempt.then_some(permit)
    }

    #[cfg(test)]
    #[must_use]
    pub fn available_permits(&self) -> usize {
        self.semaphore.available_permits()
    }
}

pub struct EnrichService<'a> {
    pub(super) service: &'a RocheService,
}

impl EnrichService<'_> {
    /// Returns `true` when on-demand auto-enrichment should run on page open (`Artist`, `Album`,
    /// `Book`, `Movie`, `Tv`, `Game`, or a `Paper` with a placeholder title / missing bibliographic
    /// metadata).
    #[must_use]
    pub fn needs_enrichment(&self, detail: &EntryDetailView) -> bool {
        let enricher = &self.service.artist_enricher;
        let now = Instant::now();
        match detail.entry.kind {
            EntryKind::Artist
                if enricher.active_http_client().is_some() && should_attempt_enrichment(detail) =>
            {
                let key = format!("on-demand|artist|{}", detail.entry.id);
                !enricher.has_recent_attempt(&key, now, ON_DEMAND_ENRICH_COOLDOWN)
            }
            EntryKind::Album
                if enricher.active_http_client().is_some()
                    && should_attempt_album_enrichment(detail) =>
            {
                let key = format!("on-demand|album|{}", detail.entry.id);
                !enricher.has_recent_attempt(&key, now, ON_DEMAND_ENRICH_COOLDOWN)
            }
            EntryKind::Book => {
                let needs_media_art = enricher.active_http_client().is_some()
                    && should_attempt_media_art_enrichment(detail)
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|media_art|{}", detail.entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    );
                let missing_summary =
                    detail.entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
                let needs_doc = enricher.active_doc_http_client().is_some()
                    && book_should_auto_run_document_enrichment(detail)
                    && (missing_summary || detail.entry.creators.is_empty())
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|document|{}", detail.entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    );
                needs_media_art || needs_doc
            }
            EntryKind::Movie | EntryKind::Tv | EntryKind::Game
                if enricher.active_http_client().is_some()
                    && should_attempt_media_art_enrichment(detail) =>
            {
                let key = format!("on-demand|media_art|{}", detail.entry.id);
                !enricher.has_recent_attempt(&key, now, ON_DEMAND_ENRICH_COOLDOWN)
            }
            EntryKind::Paper
                if enricher.active_doc_http_client().is_some()
                    && should_auto_enrich_document(detail) =>
            {
                let key = format!("on-demand|document|{}", detail.entry.id);
                !enricher.has_recent_attempt(&key, now, ON_DEMAND_ENRICH_COOLDOWN)
            }
            _ => false,
        }
    }

    /// Returns `true` when the entry supports an explicit user-triggered "Refresh Metadata" action.
    #[must_use]
    pub fn can_manual_refresh(detail: &EntryDetailView) -> bool {
        match detail.entry.kind {
            EntryKind::Artist => has_artist_enrichment_source(detail),
            EntryKind::Album => has_album_enrichment_source(detail),
            EntryKind::Paper | EntryKind::Article => can_refresh_document_metadata(detail),
            EntryKind::Book => {
                can_refresh_document_metadata(detail) || has_media_art_enrichment_source(detail)
            }
            EntryKind::Movie | EntryKind::Tv | EntryKind::Game => {
                has_media_art_enrichment_source(detail)
            }
            _ => false,
        }
    }

    /// Triggers bounded on-demand metadata enrichment for an `Artist`, `Album`, `Book`, `Movie`,
    /// `Tv`, `Game`, `Paper`, or `Article` and returns the refreshed [`EntryDetailView`].
    pub async fn enrich_entry_now(&self, id: &str) -> Result<EntryDetailView, AppError> {
        self.enrich_entry_with_options(id, false).await
    }

    /// Triggers an explicit user-initiated metadata refresh (bypassing the 60s auto-enrichment
    /// cooldown and allowing blank/placeholder fields to be populated even on previously edited
    /// entries).
    pub async fn refresh_entry_metadata_now(&self, id: &str) -> Result<EntryDetailView, AppError> {
        self.enrich_entry_with_options(id, true).await
    }

    /// Returns `true` when an entry dealt into a ranking session lacks visual or identifying
    /// metadata (artwork, artist summary, book/movie/tv/game cover, or paper/article metadata)
    /// and is eligible for bounded on-demand enrichment.
    #[must_use]
    #[allow(clippy::too_many_lines)]
    pub fn needs_ranking_enrichment(&self, entry: &CatalogEntry) -> bool {
        let enricher = &self.service.artist_enricher;
        let now = Instant::now();
        let missing_thumb = !has_usable_artwork_url(entry.thumbnail_url.as_deref());
        let missing_summary = entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
        let is_user_edited =
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&entry.metadata)).is_some();
        match entry.kind {
            EntryKind::Artist => {
                let clean_title = entry.title.trim();
                enricher.active_http_client().is_some()
                    && !clean_title.is_empty()
                    && !clean_title.eq_ignore_ascii_case("various artists")
                    && (missing_thumb || missing_summary)
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|artist|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    )
            }
            EntryKind::Album => {
                enricher.active_http_client().is_some()
                    && album_entry_has_enrichment_source(entry)
                    && missing_thumb
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|album|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    )
            }
            EntryKind::Movie | EntryKind::Tv | EntryKind::Game => {
                enricher.active_http_client().is_some()
                    && is_auto_media_art_eligible(entry)
                    && missing_thumb
                    && (!entry.title.trim().is_empty()
                        || wikipedia::existing_wikipedia_slug(entry).is_some())
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|media_art|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    )
            }
            EntryKind::Book => {
                let has_media_source = !entry.title.trim().is_empty()
                    || entry
                        .identifier("isbn")
                        .is_some_and(|s| roche_core::document_meta::normalize_isbn(s).is_some())
                    || wikipedia::existing_wikipedia_slug(entry).is_some();
                let needs_art = enricher.active_http_client().is_some()
                    && is_auto_media_art_eligible(entry)
                    && has_media_source
                    && missing_thumb
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|media_art|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    );
                let title_placeholder = roche_core::document_meta::is_placeholder_entry_title(
                    &entry.title,
                    entry.url.as_deref(),
                );
                let needs_doc = enricher.active_doc_http_client().is_some()
                    && is_auto_media_art_eligible(entry)
                    && (entry.identifier("doi").is_some() || entry.identifier("arxiv").is_some())
                    && (title_placeholder || missing_summary || entry.creators.is_empty())
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|document|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    );
                needs_art || needs_doc
            }
            EntryKind::Paper => {
                let title_placeholder = roche_core::document_meta::is_placeholder_entry_title(
                    &entry.title,
                    entry.url.as_deref(),
                );
                enricher.active_doc_http_client().is_some()
                    && !is_user_edited
                    && (entry.url.as_deref().map(str::trim).is_some_and(|u| !u.is_empty())
                        || entry.identifier("doi").is_some()
                        || entry.identifier("arxiv").is_some())
                    && (title_placeholder || missing_summary || entry.creators.is_empty())
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|document|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    )
            }
            EntryKind::Article => {
                let title_placeholder = roche_core::document_meta::is_placeholder_entry_title(
                    &entry.title,
                    entry.url.as_deref(),
                );
                enricher.active_doc_http_client().is_some()
                    && !is_user_edited
                    && entry.url.as_deref().and_then(sanitize_public_http_href).is_some()
                    && (title_placeholder || (missing_thumb && missing_summary))
                    && !enricher.has_recent_attempt(
                        &format!("on-demand|document|{}", entry.id),
                        now,
                        ON_DEMAND_ENRICH_COOLDOWN,
                    )
            }
            _ => false,
        }
    }

    /// Concurrently enriches any ranking cluster (or focus) entries missing visual/identifying
    /// metadata, waiting up to [`RANKING_ENRICH_FAST_WAIT`] for fast responses while letting
    /// slower tasks finish persisting in the background (never cancelling in-flight DB writes).
    ///
    /// Returns the IDs of entries whose background enrichment is still in flight after the fast
    /// wait so callers (e.g. the Web ranking UI) can progressively hydrate them without blocking.
    pub async fn enrich_ranking_entries_bounded(
        &self,
        entries: &mut [CatalogEntry],
        focus_entry: Option<&mut CatalogEntry>,
    ) -> Vec<String> {
        let mut needy_ids: Vec<String> = Vec::new();
        for entry in entries.iter() {
            if self.needs_ranking_enrichment(entry) && !needy_ids.contains(&entry.id) {
                needy_ids.push(entry.id.clone());
            }
        }
        if let Some(ref focus) = focus_entry
            && self.needs_ranking_enrichment(focus)
            && !needy_ids.contains(&focus.id)
        {
            needy_ids.push(focus.id.clone());
        }
        if needy_ids.is_empty() {
            return Vec::new();
        }

        let completed =
            Arc::new(tokio::sync::Mutex::new(std::collections::HashSet::<String>::new()));
        let mut handles = Vec::with_capacity(needy_ids.len());
        for id in &needy_ids {
            let service = self.service.clone();
            let entry_id = id.clone();
            let done_set = Arc::clone(&completed);
            let handle = tokio::spawn(async move {
                let _ = service.enrich().enrich_entry_now(&entry_id).await;
                done_set.lock().await.insert(entry_id);
            });
            handles.push(handle);
        }

        let _ =
            tokio::time::timeout(RANKING_ENRICH_FAST_WAIT, futures_util::future::join_all(handles))
                .await;

        let Ok(mut refreshed) = self.service.db().catalog().load_entries_by_ids(&needy_ids).await
        else {
            return Vec::new();
        };
        for entry in entries.iter_mut() {
            if let Some(updated) = refreshed.get(&entry.id) {
                *entry = updated.clone();
            }
        }
        if let Some(focus) = focus_entry
            && let Some(updated) = refreshed.remove(&focus.id)
        {
            *focus = updated;
        }

        let done_ids = completed.lock().await;
        needy_ids.into_iter().filter(|id| !done_ids.contains(id)).collect()
    }

    /// Lazily resolves reader HTML + `MathML` for a paper (trying official arXiv HTML5 first when
    /// an arXiv ID is present — even without a local PDF — and falling back to local cached PDF
    /// reflow), persisting it when `entry_content` is empty or (if `upgrade_abstract_only` is
    /// `true`) holds only a legacy abstract stub.
    ///
    /// Bounded by the enricher concurrency semaphore and a per-entry cooldown cache (including
    /// negative/empty results) so repeated opens cannot stampede.
    pub async fn ensure_paper_reader_html(
        &self,
        entry_id: &str,
        arxiv_id: Option<&str>,
        strip_title: Option<&str>,
        upgrade_abstract_only: bool,
    ) -> Option<String> {
        let is_offline = self.service.fetcher.is_offline();
        if is_offline && !has_cached_pdf_for_item(self.service, entry_id).await {
            return None;
        }
        let enricher = &self.service.artist_enricher;
        let attempt_key = format!("pdf-reflow|{entry_id}");
        let _permit =
            enricher.try_reserve_slot(attempt_key, Instant::now(), LAZY_PDF_REFLOW_COOLDOWN)?;
        let active_fetcher = (!is_offline).then_some(&self.service.fetcher);
        let extracted = tokio::time::timeout(
            Duration::from_secs(15),
            extract_paper_reader_html(
                self.service,
                entry_id,
                arxiv_id,
                strip_title,
                active_fetcher,
            ),
        )
        .await
        .ok()
        .flatten()?;
        let _ = self
            .service
            .db
            .items()
            .save_paper_reader_html(entry_id, &extracted, upgrade_abstract_only)
            .await;
        Some(extracted)
    }

    async fn enrich_entry_with_options(
        &self,
        id: &str,
        force_refresh: bool,
    ) -> Result<EntryDetailView, AppError> {
        let mut detail = self
            .service
            .db()
            .catalog()
            .get_entry_detail(id)
            .await?
            .ok_or_else(|| AppError::not_found("Entry not found"))?;

        let enricher = &self.service.artist_enricher;
        let client_opt = enricher.active_http_client();

        match detail.entry.kind {
            EntryKind::Artist
                if has_artist_enrichment_source(&detail)
                    && (force_refresh || should_attempt_enrichment(&detail)) =>
            {
                if let Some(client) = client_opt {
                    let attempt_key = format!("on-demand|artist|{}", detail.entry.id);
                    let ttl =
                        if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
                    if let Some(_permit) = enricher
                        .reserve_slot_bounded(
                            attempt_key,
                            Instant::now(),
                            ttl,
                            ON_DEMAND_PERMIT_WAIT,
                        )
                        .await
                    {
                        let artist_id = detail.entry.id.clone();
                        let timed = tokio::time::timeout(
                            Duration::from_secs(10),
                            enrich_artist_detail_with_fetcher(
                                self.service,
                                &mut detail,
                                client,
                                force_refresh,
                            ),
                        )
                        .await;
                        if timed.is_err()
                            && let Ok(Some(refreshed)) =
                                self.service.db().catalog().get_entry_detail(&artist_id).await
                        {
                            detail = refreshed;
                        }
                    }
                }
            }
            EntryKind::Album
                if has_album_enrichment_source(&detail)
                    && (force_refresh || should_attempt_album_enrichment(&detail)) =>
            {
                self.run_album_enrichment(&mut detail, force_refresh).await;
            }
            EntryKind::Paper | EntryKind::Article => {
                let is_user_edited = roche_core::crdt::extract_entry_edited_hlc_from_value(Some(
                    &detail.entry.metadata,
                ))
                .is_some();
                if force_refresh || !is_user_edited {
                    self.run_document_enrichment(&mut detail, force_refresh).await;
                }
            }
            EntryKind::Book => {
                self.run_book_enrichment(&mut detail, force_refresh).await;
            }
            EntryKind::Movie | EntryKind::Tv | EntryKind::Game
                if has_media_art_enrichment_source(&detail)
                    && (force_refresh || should_attempt_media_art_enrichment(&detail)) =>
            {
                self.run_media_art_enrichment(&mut detail, force_refresh).await;
            }
            _ => {}
        }

        Ok(detail)
    }

    async fn run_book_enrichment(&self, detail: &mut EntryDetailView, force_refresh: bool) {
        if force_refresh {
            if has_media_art_enrichment_source(detail) {
                self.run_media_art_enrichment(detail, true).await;
            }
            if can_refresh_document_metadata(detail) {
                self.run_document_enrichment(detail, true).await;
            }
            return;
        }

        let ran_doc_enrich = book_should_auto_run_document_enrichment(detail)
            && self.run_document_enrichment(detail, false).await;
        let still_missing_summary =
            detail.entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
        let should_run_media_art = has_media_art_enrichment_source(detail)
            && (should_attempt_media_art_enrichment(detail)
                || (ran_doc_enrich
                    && still_missing_summary
                    && is_auto_media_art_eligible(&detail.entry)));
        if should_run_media_art {
            self.run_media_art_enrichment(detail, false).await;
        }
    }

    async fn run_document_enrichment(
        &self,
        detail: &mut EntryDetailView,
        force_refresh: bool,
    ) -> bool {
        let enricher = &self.service.artist_enricher;
        if force_refresh {
            enricher.clear_attempt_key(&format!("pdf-reflow|{}", detail.entry.id));
        }
        let doc_client_opt = enricher.active_doc_http_client();
        let attempt_key = format!("on-demand|document|{}", detail.entry.id);
        let ttl = if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
        let Some(_permit) = enricher
            .reserve_slot_bounded(attempt_key, Instant::now(), ttl, ON_DEMAND_PERMIT_WAIT)
            .await
        else {
            return false;
        };
        let _ = tokio::time::timeout(
            Duration::from_secs(20),
            enrich_document_detail_with_fetcher(
                self.service,
                detail,
                doc_client_opt,
                force_refresh,
            ),
        )
        .await;
        true
    }

    async fn run_album_enrichment(&self, detail: &mut EntryDetailView, force_refresh: bool) {
        let enricher = &self.service.artist_enricher;
        let Some(client) = enricher.active_http_client() else {
            return;
        };
        let attempt_key = format!("on-demand|album|{}", detail.entry.id);
        let ttl = if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
        if let Some(_permit) = enricher
            .reserve_slot_bounded(attempt_key, Instant::now(), ttl, ON_DEMAND_PERMIT_WAIT)
            .await
        {
            let album_id = detail.entry.id.clone();
            let timed = tokio::time::timeout(
                Duration::from_secs(10),
                enrich_album_detail_with_fetcher(self.service, detail, client, force_refresh),
            )
            .await;
            if timed.is_err()
                && let Ok(Some(refreshed)) =
                    self.service.db().catalog().get_entry_detail(&album_id).await
            {
                *detail = refreshed;
            }
        }
    }

    async fn run_media_art_enrichment(&self, detail: &mut EntryDetailView, force_refresh: bool) {
        let enricher = &self.service.artist_enricher;
        let Some(client) = enricher.active_http_client() else {
            return;
        };
        let attempt_key = format!("on-demand|media_art|{}", detail.entry.id);
        let ttl = if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
        if let Some(_permit) = enricher
            .reserve_slot_bounded(attempt_key, Instant::now(), ttl, ON_DEMAND_PERMIT_WAIT)
            .await
        {
            let _ = tokio::time::timeout(
                Duration::from_secs(10),
                enrich_media_art_detail_with_fetcher(self.service, detail, client, force_refresh),
            )
            .await;
        }
    }
}

const MAX_ARTIST_CHILD_ALBUM_FALLBACK_FETCHES: usize = 12;
const ARTIST_CHILD_FALLBACK_BUDGET: Duration = Duration::from_secs(5);

#[allow(clippy::too_many_lines)]
pub async fn enrich_artist_detail_with_fetcher<M>(
    service: &RocheService,
    detail: &mut EntryDetailView,
    fetcher: &M,
    force_refresh: bool,
) where
    M: TextFetcher,
{
    if !has_artist_enrichment_source(detail)
        || (!force_refresh && !should_attempt_enrichment(detail))
    {
        return;
    }

    let missing_wiki = detail.entry.identifier("wikipedia").is_none();
    let missing_spotify = detail.entry.identifier("spotify").is_none();
    let missing_thumb = !has_usable_artwork_url(detail.entry.thumbnail_url.as_deref());
    let missing_summary = detail.entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
    let missing_subtitle = detail
        .entry
        .metadata
        .get("subtitle")
        .and_then(Value::as_str)
        .map(str::trim)
        .is_none_or(str::is_empty);
    let fetch_discog = force_refresh || artist_needs_discography_refresh(&detail.entry);

    let spotify_fut = async {
        if missing_spotify {
            spotify::resolve_spotify_artist_from_children(
                &detail.entry.title,
                &detail.children,
                fetcher,
            )
            .await
        } else {
            None
        }
    };
    let entry_id = detail.entry.id.clone();
    let wiki_fut = async {
        if missing_wiki || missing_thumb || missing_summary || (force_refresh && missing_subtitle) {
            let (wiki_slug, wiki_summary) =
                wikipedia::resolve_wikipedia_artist_bundle(detail, fetcher).await;
            let wiki_thumb = wiki_summary
                .as_ref()
                .and_then(|s| s.thumbnail_url.as_deref())
                .filter(|_| missing_thumb || force_refresh);
            let wiki_extract = wiki_summary
                .as_ref()
                .and_then(|s| s.extract.as_deref())
                .filter(|_| missing_summary);
            let wiki_idents: Vec<EntryIdentifier> = wiki_slug
                .as_ref()
                .map(|slug| EntryIdentifier { scheme: "wikipedia".to_owned(), value: slug.clone() })
                .into_iter()
                .collect();
            let persisted =
                (wiki_thumb.is_some() || wiki_extract.is_some() || !wiki_idents.is_empty())
                    && service
                        .db()
                        .catalog()
                        .apply_artist_enrichment(
                            &entry_id,
                            wiki_thumb,
                            wiki_extract,
                            &wiki_idents,
                            force_refresh,
                        )
                        .await
                        .unwrap_or(false);
            (wiki_slug, wiki_summary, persisted)
        } else {
            (None, None, false)
        }
    };
    let discog_fut = async {
        if fetch_discog {
            itunes::resolve_itunes_artist_discography(&detail.entry.title, fetcher).await
        } else {
            None
        }
    };

    let (spotify_uri, (_wiki_slug, wiki_summary, wiki_persisted), discog_opt) =
        tokio::join!(spotify_fut, wiki_fut, discog_fut);
    let discog_fetched = discog_opt.is_some();
    let discog_bundle = discog_opt.unwrap_or_default();
    let discog = discog_bundle.albums;

    let mut spotify_identifiers = Vec::new();
    if let Some(uri) = spotify_uri {
        spotify_identifiers.push(EntryIdentifier { scheme: "spotify".to_owned(), value: uri });
    }
    let new_subtitle =
        wiki_summary.as_ref().and_then(|s| s.description.clone()).filter(|_| missing_subtitle);
    let missing_genres =
        detail.entry.metadata.get("genres").and_then(Value::as_array).is_none_or(Vec::is_empty);
    let new_genre = discog_bundle.primary_genre.filter(|_| missing_genres);

    let mut meta_patch = serde_json::Map::new();
    if !discog.is_empty() {
        meta_patch
            .insert("discography".to_owned(), Value::Array(itunes::serialize_discography(&discog)));
        meta_patch.insert(
            "discography_version".to_owned(),
            Value::from(itunes::CURRENT_DISCOGRAPHY_VERSION),
        );
    } else if discog_fetched && detail.entry.metadata.get("discography").is_some() {
        meta_patch.insert(
            "discography_version".to_owned(),
            Value::from(itunes::CURRENT_DISCOGRAPHY_VERSION),
        );
    }
    if let Some(subtitle) = new_subtitle {
        meta_patch.insert("subtitle".to_owned(), Value::from(subtitle));
    }
    if let Some(genre) = new_genre {
        meta_patch.insert("genres".to_owned(), Value::Array(vec![Value::String(genre)]));
    }

    let spotify_persisted = !spotify_identifiers.is_empty()
        && service
            .db()
            .catalog()
            .apply_artist_enrichment(&entry_id, None, None, &spotify_identifiers, force_refresh)
            .await
            .unwrap_or(false);
    let meta_persisted = !meta_patch.is_empty()
        && service
            .db()
            .catalog()
            .replace_entry_metadata_keys(&entry_id, &meta_patch)
            .await
            .unwrap_or(false);

    let effective_discog =
        if discog.is_empty() { itunes::extract_artist_discography(&detail.entry) } else { discog };
    let discog_updated =
        backfill_artist_child_album_artwork(service, detail, &effective_discog, fetcher).await;
    let updated_any = wiki_persisted || spotify_persisted || meta_persisted || discog_updated;

    if updated_any
        && let Ok(Some(refreshed)) = service.db().catalog().get_entry_detail(&entry_id).await
    {
        *detail = refreshed;
    }
}

async fn backfill_artist_child_album_artwork<M: TextFetcher>(
    service: &RocheService,
    detail: &EntryDetailView,
    discography: &[DiscographyAlbum],
    fetcher: &M,
) -> bool {
    let mut discog_by_typed_key: HashMap<(String, String), &DiscographyAlbum> = HashMap::new();
    let mut discog_non_single_by_key: HashMap<String, &DiscographyAlbum> = HashMap::new();
    for album in discography {
        if album.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none() {
            continue;
        }
        let key = normalize_album_match_key(&album.title);
        if key.is_empty() {
            continue;
        }
        discog_by_typed_key.entry((key.clone(), album.release_type.clone())).or_insert(album);
        if album.release_type != "single" {
            discog_non_single_by_key.entry(key).or_insert(album);
        }
    }

    let mut updated_any = false;
    let mut fallback_fetches = 0usize;
    let fallback_deadline = Instant::now() + ARTIST_CHILD_FALLBACK_BUDGET;
    let artist_title = detail.entry.title.trim();

    for child in &detail.children {
        if !album_entry_needs_artwork_backfill(child) {
            continue;
        }
        let match_key = normalize_album_match_key(&child.title);
        let child_rt = infer_album_release_type(child);
        let matched = if match_key.is_empty() {
            None
        } else {
            discog_by_typed_key.get(&(match_key.clone(), child_rt.clone())).copied().or_else(|| {
                (child_rt != "single")
                    .then(|| discog_non_single_by_key.get(&match_key).copied())
                    .flatten()
            })
        };
        if let Some(matched) = matched
            && let Some(thumb) =
                matched.thumbnail_url.as_deref().and_then(sanitize_public_http_href)
        {
            let new_am_id = matched
                .apple_music_id
                .as_ref()
                .filter(|_| child.identifier("apple_music").is_none())
                .cloned();
            if persist_album_artwork_backfill(service, child, thumb.to_owned(), new_am_id).await {
                updated_any = true;
            }
            continue;
        }

        if fallback_fetches >= MAX_ARTIST_CHILD_ALBUM_FALLBACK_FETCHES {
            continue;
        }
        let Some(remaining) = fallback_deadline.checked_duration_since(Instant::now()) else {
            break;
        };
        let mut candidate = child.clone();
        if candidate.creators.is_empty() && !artist_title.is_empty() {
            candidate.creators.push(artist_title.to_owned());
        }
        if !album_entry_has_enrichment_source(&candidate) {
            continue;
        }
        fallback_fetches += 1;
        let Ok(outcome) = tokio::time::timeout(
            remaining,
            fetch_album_enrichment_sources(&candidate, fetcher, false, true),
        )
        .await
        else {
            break;
        };
        if let Some(thumb) = outcome.thumb
            && persist_album_artwork_backfill(service, child, thumb, outcome.discovered_am_id).await
        {
            updated_any = true;
        }
    }

    updated_any
}

async fn persist_album_artwork_backfill(
    service: &RocheService,
    album: &CatalogEntry,
    new_thumb: String,
    discovered_am_id: Option<String>,
) -> bool {
    if album.thumbnail_url.as_deref() == Some(new_thumb.as_str()) {
        return false;
    }
    let new_identifiers: Vec<EntryIdentifier> = discovered_am_id
        .into_iter()
        .map(|value| EntryIdentifier { scheme: "apple_music".to_owned(), value })
        .collect();
    service
        .db()
        .catalog()
        .apply_artwork_enrichment(&album.id, Some(&new_thumb), &new_identifiers, false)
        .await
        .unwrap_or(false)
}

struct AlbumEnrichmentOutcome {
    tracks: Vec<AlbumTrack>,
    thumb: Option<String>,
    discovered_am_id: Option<String>,
}

async fn fetch_album_enrichment_sources<M: TextFetcher>(
    entry: &crate::db::CatalogEntry,
    fetcher: &M,
    need_tracks: bool,
    need_thumb: bool,
) -> AlbumEnrichmentOutcome {
    let mut tracks: Vec<AlbumTrack> = Vec::new();
    let mut thumb: Option<String> = None;
    let mut discovered_am_id: Option<String> = None;

    let still_needs_data = |tracks: &[AlbumTrack], thumb: Option<&str>| {
        (need_tracks && tracks.is_empty()) || (need_thumb && thumb.is_none())
    };

    for sp_id in spotify::extract_spotify_album_ids(entry) {
        if !still_needs_data(&tracks, thumb.as_deref()) {
            break;
        }
        if let Ok(url) = Url::parse(&format!("https://open.spotify.com/embed/album/{sp_id}"))
            && let Some(html) = fetcher.fetch_text(&url, spotify::MAX_SPOTIFY_HTML_BYTES).await
        {
            let parsed = spotify::parse_spotify_embed_album(&html);
            if need_tracks && tracks.is_empty() {
                tracks = parsed.tracks;
            }
            if need_thumb && thumb.is_none() {
                thumb = parsed.thumbnail_url;
            }
        }
    }

    let mut tried_am_ids: HashSet<String> = HashSet::new();
    for am_id in itunes::extract_apple_music_album_ids(entry) {
        if !still_needs_data(&tracks, thumb.as_deref()) {
            break;
        }
        tried_am_ids.insert(am_id.clone());
        if let Ok(url) =
            Url::parse(&format!("https://itunes.apple.com/lookup?id={am_id}&entity=song"))
            && let Some(json_str) = fetcher.fetch_text(&url, itunes::MAX_ITUNES_JSON_BYTES).await
        {
            let parsed = itunes::parse_itunes_lookup_album(&json_str);
            if need_tracks && tracks.is_empty() {
                tracks = parsed.tracks;
            }
            if need_thumb && thumb.is_none() {
                thumb = parsed.thumbnail_url;
            }
        }
    }

    if still_needs_data(&tracks, thumb.as_deref())
        && itunes::has_searchable_album_identity(entry)
        && let Some(matched) = itunes::resolve_itunes_album_match(
            &entry.title,
            &entry.creators,
            entry.release_year,
            fetcher,
        )
        .await
    {
        if need_thumb && thumb.is_none() {
            thumb = matched.thumbnail_url;
        }
        if let Some(am_id) = matched.apple_music_id {
            if entry.identifier("apple_music").is_none() {
                discovered_am_id = Some(am_id.clone());
            }
            let already_tried = tried_am_ids.contains(&am_id);
            if !already_tried
                && still_needs_data(&tracks, thumb.as_deref())
                && let Ok(url) =
                    Url::parse(&format!("https://itunes.apple.com/lookup?id={am_id}&entity=song"))
                && let Some(json_str) =
                    fetcher.fetch_text(&url, itunes::MAX_ITUNES_JSON_BYTES).await
            {
                let parsed = itunes::parse_itunes_lookup_album(&json_str);
                if need_tracks && tracks.is_empty() {
                    tracks = parsed.tracks;
                }
                if need_thumb && thumb.is_none() {
                    thumb = parsed.thumbnail_url;
                }
            }
        }
    }

    AlbumEnrichmentOutcome { tracks, thumb, discovered_am_id }
}

pub async fn enrich_album_detail_with_fetcher<M>(
    service: &RocheService,
    detail: &mut EntryDetailView,
    fetcher: &M,
    force_refresh: bool,
) where
    M: TextFetcher,
{
    if !has_album_enrichment_source(detail) {
        return;
    }

    let is_manually_edited =
        roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
            .is_some();
    let missing_thumb = !has_usable_artwork_url(detail.entry.thumbnail_url.as_deref());
    let missing_tracks = itunes::extract_metadata_album_tracks(&detail.entry).is_empty();
    let need_thumb = missing_thumb || (force_refresh && !is_manually_edited);
    let need_tracks = missing_tracks || force_refresh;

    if !need_thumb && !need_tracks {
        return;
    }

    let outcome =
        fetch_album_enrichment_sources(&detail.entry, fetcher, need_tracks, need_thumb).await;

    let persist_tracks = need_tracks && !outcome.tracks.is_empty();
    let persist_thumb = if need_thumb {
        outcome.thumb.filter(|u| detail.entry.thumbnail_url.as_deref() != Some(u.as_str()))
    } else {
        None
    };
    let new_identifiers: Vec<EntryIdentifier> = outcome
        .discovered_am_id
        .into_iter()
        .map(|value| EntryIdentifier { scheme: "apple_music".to_owned(), value })
        .collect();

    if !persist_tracks && persist_thumb.is_none() && new_identifiers.is_empty() {
        tracing::debug!(
            entry_id = %detail.entry.id,
            title = %detail.entry.title,
            need_tracks,
            need_thumb,
            "album enrichment found no new tracks or artwork"
        );
        return;
    }

    let entry_id = detail.entry.id.clone();
    let mut updated_any = false;
    if persist_tracks {
        let mut meta_patch = serde_json::Map::new();
        meta_patch
            .insert("tracks".to_owned(), Value::Array(serialize_album_tracks(&outcome.tracks)));
        match service.db().catalog().replace_entry_metadata_keys(&entry_id, &meta_patch).await {
            Ok(true) => updated_any = true,
            Ok(false) => {}
            Err(err) => {
                tracing::warn!(
                    entry_id = %entry_id,
                    error = %err,
                    "failed to persist enriched album tracks"
                );
            }
        }
    }

    if persist_thumb.is_some() || !new_identifiers.is_empty() {
        match service
            .db()
            .catalog()
            .apply_artwork_enrichment(
                &entry_id,
                persist_thumb.as_deref(),
                &new_identifiers,
                force_refresh,
            )
            .await
        {
            Ok(true) => updated_any = true,
            Ok(false) => {}
            Err(err) => {
                tracing::warn!(
                    entry_id = %entry_id,
                    error = %err,
                    "failed to persist enriched album artwork or identifiers"
                );
            }
        }
    }

    if updated_any
        && let Ok(Some(refreshed)) = service.db().catalog().get_entry_detail(&entry_id).await
    {
        *detail = refreshed;
    }
}

pub async fn enrich_media_art_detail_with_fetcher<M>(
    service: &RocheService,
    detail: &mut EntryDetailView,
    fetcher: &M,
    force_refresh: bool,
) where
    M: TextFetcher,
{
    if !has_media_art_enrichment_source(detail) {
        return;
    }
    let is_manually_edited =
        roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
            .is_some();
    if !force_refresh && (is_manually_edited || detail.entry.has_media_art_attempt_stamp()) {
        return;
    }

    let missing_thumb = !has_usable_artwork_url(detail.entry.thumbnail_url.as_deref());
    let missing_summary = detail.entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
    let allow_thumb_write = missing_thumb || (force_refresh && !is_manually_edited);
    let need_thumb = allow_thumb_write;
    let need_summary = missing_summary;
    if !need_thumb && !need_summary {
        return;
    }

    let outcome =
        media_art::resolve_media_art_bundle(detail, fetcher, need_thumb, need_summary).await;

    let persist_thumb = outcome
        .thumbnail_url
        .filter(|u| allow_thumb_write && detail.entry.thumbnail_url.as_deref() != Some(u.as_str()));
    let persist_summary = outcome.summary.filter(|s| missing_summary && !s.trim().is_empty());

    let mut new_identifiers = Vec::new();
    if let Some(slug) = outcome.wikipedia_slug
        && detail.entry.identifier("wikipedia").is_none()
    {
        new_identifiers.push(EntryIdentifier { scheme: "wikipedia".to_owned(), value: slug });
    }
    if let Some(ol_key) = outcome.openlibrary_key
        && detail.entry.identifier("openlibrary").is_none()
    {
        new_identifiers.push(EntryIdentifier { scheme: "openlibrary".to_owned(), value: ol_key });
    }

    let attempted_at =
        outcome.completed_attempt.then(|| crate::util::clock::now_utc().to_rfc3339_secs());
    let entry_id = detail.entry.id.clone();
    if service
        .db()
        .catalog()
        .apply_media_art_enrichment(
            &entry_id,
            persist_thumb.as_deref(),
            persist_summary.as_deref(),
            &new_identifiers,
            attempted_at.as_deref(),
            force_refresh,
        )
        .await
        .unwrap_or(false)
        && let Ok(Some(refreshed)) = service.db().catalog().get_entry_detail(&entry_id).await
    {
        *detail = refreshed;
    }
}

fn serialize_album_tracks(tracks: &[AlbumTrack]) -> Vec<Value> {
    tracks
        .iter()
        .map(|t| {
            let mut obj = serde_json::Map::new();
            obj.insert("number".to_owned(), Value::from(t.number));
            obj.insert("disc".to_owned(), Value::from(t.disc));
            obj.insert("title".to_owned(), Value::from(t.title.clone()));
            if let Some(ms) = t.duration_ms {
                obj.insert("duration_ms".to_owned(), Value::from(ms));
            }
            if !t.artists.is_empty() {
                obj.insert("artists".to_owned(), Value::from(t.artists.clone()));
            }
            if let Some(uri) = &t.spotify_uri {
                obj.insert("spotify_uri".to_owned(), Value::from(uri.clone()));
            }
            Value::Object(obj)
        })
        .collect()
}

fn album_entry_has_enrichment_source(entry: &CatalogEntry) -> bool {
    entry.kind == EntryKind::Album
        && (!spotify::extract_spotify_album_ids(entry).is_empty()
            || !itunes::extract_apple_music_album_ids(entry).is_empty()
            || itunes::has_searchable_album_identity(entry))
}

fn has_usable_artwork_url(url: Option<&str>) -> bool {
    url.is_some_and(crate::db::CatalogRepo::is_usable_media_art_url)
}

fn album_entry_needs_artwork_backfill(entry: &CatalogEntry) -> bool {
    entry.kind == EntryKind::Album
        && !entry.title.trim().is_empty()
        && !has_usable_artwork_url(entry.thumbnail_url.as_deref())
}

fn has_artist_enrichment_source(detail: &EntryDetailView) -> bool {
    let entry = &detail.entry;
    if entry.kind != EntryKind::Artist {
        return false;
    }
    let clean_title = entry.title.trim();
    !clean_title.is_empty() && !clean_title.eq_ignore_ascii_case("various artists")
}

fn artist_needs_discography_refresh(entry: &CatalogEntry) -> bool {
    entry.metadata.get("discography").is_none()
        || entry.metadata.get("discography_version").and_then(Value::as_u64).unwrap_or(0)
            < itunes::CURRENT_DISCOGRAPHY_VERSION
}

fn should_attempt_enrichment(detail: &EntryDetailView) -> bool {
    if !has_artist_enrichment_source(detail) {
        return false;
    }
    let entry = &detail.entry;
    let missing_wiki = entry.identifier("wikipedia").is_none();
    let missing_spotify = entry.identifier("spotify").is_none()
        && detail.children.iter().any(|c| spotify::child_spotify_web_url(c).is_some());
    let missing_thumb = !has_usable_artwork_url(entry.thumbnail_url.as_deref());
    let missing_summary = entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
    let missing_discog = artist_needs_discography_refresh(entry);
    let missing_child_album_thumbs = detail.children.iter().any(album_entry_needs_artwork_backfill);
    missing_wiki
        || missing_spotify
        || missing_thumb
        || missing_summary
        || missing_discog
        || missing_child_album_thumbs
}

fn has_album_enrichment_source(detail: &EntryDetailView) -> bool {
    album_entry_has_enrichment_source(&detail.entry)
}

fn should_attempt_album_enrichment(detail: &EntryDetailView) -> bool {
    if !has_album_enrichment_source(detail) {
        return false;
    }
    let missing_thumb = !has_usable_artwork_url(detail.entry.thumbnail_url.as_deref());
    let missing_tracks = itunes::extract_metadata_album_tracks(&detail.entry).is_empty();
    missing_thumb || missing_tracks
}

fn is_auto_media_art_eligible(entry: &CatalogEntry) -> bool {
    roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&entry.metadata)).is_none()
        && !entry.has_media_art_attempt_stamp()
}

fn book_should_auto_run_document_enrichment(detail: &EntryDetailView) -> bool {
    detail.entry.kind == EntryKind::Book
        && is_auto_media_art_eligible(&detail.entry)
        && (detail.entry.identifier("doi").is_some() || detail.entry.identifier("arxiv").is_some())
}

fn has_media_art_enrichment_source(detail: &EntryDetailView) -> bool {
    let entry = &detail.entry;
    if !matches!(entry.kind, EntryKind::Book | EntryKind::Movie | EntryKind::Tv | EntryKind::Game) {
        return false;
    }
    !entry.title.trim().is_empty()
        || entry
            .identifier("isbn")
            .is_some_and(|s| roche_core::document_meta::normalize_isbn(s).is_some())
        || wikipedia::existing_wikipedia_slug(entry).is_some()
}

fn should_attempt_media_art_enrichment(detail: &EntryDetailView) -> bool {
    if !has_media_art_enrichment_source(detail) || !is_auto_media_art_eligible(&detail.entry) {
        return false;
    }
    !has_usable_artwork_url(detail.entry.thumbnail_url.as_deref())
}

pub(super) fn strip_leading_the(s: &str) -> &str {
    s.strip_prefix("the ").unwrap_or(s)
}

pub(super) fn truncate_summary(raw: &str) -> String {
    if raw.chars().count() <= MAX_SUMMARY_CHARS {
        return raw.to_owned();
    }
    let collected: String = raw.chars().take(MAX_SUMMARY_CHARS).collect();
    if let Some((sentence_prefix, _)) = collected.rsplit_once(". ") {
        format!("{sentence_prefix}.")
    } else {
        format!("{}…", collected.trim_end())
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::{collections::HashMap, future::Future, pin::Pin};

    use super::*;
    use crate::{
        config::Config,
        db::{Db, UpdateEntryInput, UpsertEntryInput},
    };

    struct NoopFetcher;

    impl crate::ingest::FeedFetcher for NoopFetcher {
        fn fetch_feed(&self, _url: &Url) -> impl Future<Output = anyhow::Result<String>> {
            std::future::ready(Ok(String::new()))
        }
    }

    struct MapTextFetcher {
        responses: HashMap<String, String>,
    }

    impl MapTextFetcher {
        fn new<const N: usize>(pairs: [(&str, &str); N]) -> Self {
            Self {
                responses: pairs.into_iter().map(|(k, v)| (k.to_owned(), v.to_owned())).collect(),
            }
        }
    }

    impl TextFetcher for MapTextFetcher {
        fn fetch_text_classified<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, crate::content::TextFetchError>> + Send + 'a>>
        {
            let found = self
                .responses
                .get(url.as_str())
                .cloned()
                .ok_or(crate::content::TextFetchError::NotFound);
            Box::pin(async move { found })
        }
    }

    #[test]
    fn test_artist_enricher_instances_have_isolated_state_and_ttl() {
        let enricher_a = ArtistEnricher::disabled();
        let enricher_b = ArtistEnricher::disabled();
        let now = Instant::now();
        let ttl = Duration::from_secs(60);

        let permit_a = enricher_a.try_reserve_slot("artist-1|sp=false".to_owned(), now, ttl);
        assert!(permit_a.is_some());
        drop(permit_a);

        assert!(enricher_a.try_reserve_slot("artist-1|sp=false".to_owned(), now, ttl).is_none());
        assert!(enricher_b.try_reserve_slot("artist-1|sp=false".to_owned(), now, ttl).is_some());
        assert_eq!(enricher_a.available_permits(), MAX_CONCURRENT_ENRICH_TASKS);
        assert_eq!(enricher_b.available_permits(), MAX_CONCURRENT_ENRICH_TASKS);
        assert!(enricher_a.active_http_client().is_none());
        assert!(enricher_a.active_doc_http_client().is_none());

        let default_test_enricher = ArtistEnricher::disabled();
        assert!(default_test_enricher.active_http_client().is_none());
        assert!(default_test_enricher.active_doc_http_client().is_none());
    }

    #[test]
    fn test_parse_spotify_embed_album_extracts_largest_artwork_and_tracks() {
        let html = r#"<html><body><script id="__NEXT_DATA__" type="application/json">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "visualIdentity":{"image":[
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/med","maxWidth":300,"maxHeight":300},
                    {"url":"http://127.0.0.1/private.jpg","maxWidth":2000,"maxHeight":2000},
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/large","maxWidth":640,"maxHeight":640},
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/small","maxWidth":64,"maxHeight":64}
                ]},
                "trackList":[
                    {"title":"So What","subtitle":"Miles Davis","duration":562000,"uri":"spotify:track:4vLYewWIvqHfKtJDk8c8tq"}
                ]
            }}}}}
        }</script></body></html>"#;

        let parsed = parse_spotify_embed_album(html);
        assert_eq!(
            parsed.thumbnail_url.as_deref(),
            Some("https://image-cdn-fa.spotifycdn.com/image/large")
        );
        assert_eq!(parsed.tracks.len(), 1);
        assert_eq!(parsed.tracks[0].title, "So What");

        let legacy_cover_art_html = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "coverArt":{"sources":[
                    {"url":"https://i.scdn.co/image/small","width":64,"height":64},
                    {"url":"https://i.scdn.co/image/hi","width":640,"height":640}
                ]}
            }}}}}
        }</script>"#;
        let legacy = parse_spotify_embed_album(legacy_cover_art_html);
        assert_eq!(legacy.thumbnail_url.as_deref(), Some("https://i.scdn.co/image/hi"));
    }

    #[test]
    fn test_parse_itunes_lookup_and_search_extract_upgraded_artwork() {
        let lookup_json = r#"{"resultCount":2,"results":[
            {"wrapperType":"collection","collectionId":268443092,"collectionName":"Kind of Blue","artworkUrl100":"https://is1-ssl.mzstatic.com/image/thumb/100x100bb.jpg"},
            {"wrapperType":"track","kind":"song","trackNumber":1,"discNumber":1,"trackName":"So What","trackTimeMillis":562000,"artistName":"Miles Davis"}
        ]}"#;
        let lookup = parse_itunes_lookup_album(lookup_json);
        assert_eq!(
            lookup.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/image/thumb/600x600bb.jpg")
        );
        assert_eq!(lookup.tracks.len(), 1);

        let search_json = r#"{"resultCount":3,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":111,"collectionName":"Homogenic (Karaoke)","artistName":"Björk","releaseDate":"1997-09-22T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/karaoke/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":222,"collectionName":"Homogenic (Deluxe Edition)","artistName":"Björk","releaseDate":"2007-01-01T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/deluxe/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":333,"collectionName":"Homogenic","artistName":"Björk","releaseDate":"1997-09-22T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/orig/100x100bb.jpg"}
        ]}"#;
        let matched = parse_itunes_album_search_match(
            search_json,
            "Homogenic",
            &["Bjork".to_owned()],
            Some(1997),
        )
        .expect("should match diacritic-folded artist and closest year");
        assert_eq!(matched.apple_music_id.as_deref(), Some("333"));
        assert_eq!(
            matched.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/orig/600x600bb.jpg")
        );

        let wrong_artist = parse_itunes_album_search_match(
            search_json,
            "Homogenic",
            &["Radiohead".to_owned()],
            Some(1997),
        );
        assert!(wrong_artist.is_none());
    }

    #[tokio::test]
    async fn test_enrich_album_backfills_artwork_even_when_tracks_exist_and_supports_force_refresh()
    {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                release_year: Some(1959),
                metadata: Some(serde_json::json!({
                    "tracks": [{"number": 1, "disc": 1, "title": "So What", "duration_ms": 562_000}]
                })),
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:album:1weenld61qoidwYuZ1GESA".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        assert!(should_attempt_album_enrichment(&detail));
        assert!(EnrichService::can_manual_refresh(&detail));

        let embed_html_v1 = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "visualIdentity":{"image":[
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/v1-640","maxWidth":640,"maxHeight":640}
                ]}
            }}}}}
        }</script>"#;
        let fetcher_v1 = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA",
            embed_html_v1,
        )]);

        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher_v1, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://image-cdn-fa.spotifycdn.com/image/v1-640")
        );
        assert_eq!(extract_album_tracks(&detail).len(), 1);
        assert!(!should_attempt_album_enrichment(&detail));
        assert!(EnrichService::can_manual_refresh(&detail));

        let embed_html_v2 = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "visualIdentity":{"image":[
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/v2-640","maxWidth":640,"maxHeight":640}
                ]}
            }}}}}
        }</script>"#;
        let fetcher_v2 = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA",
            embed_html_v2,
        )]);

        // Non-forced auto-enrichment leaves existing valid artwork untouched.
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher_v2, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://image-cdn-fa.spotifycdn.com/image/v1-640")
        );

        // Forced manual refresh replaces stale/broken artwork.
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher_v2, true).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://image-cdn-fa.spotifycdn.com/image/v2-640")
        );
    }

    #[tokio::test]
    async fn test_enrich_album_without_streaming_ids_falls_back_to_itunes_search() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "In Rainbows".to_owned(),
                creators: vec!["Radiohead".to_owned()],
                release_year: Some(2007),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        assert!(should_attempt_album_enrichment(&detail));

        let search_json = r#"{"resultCount":1,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":1109714933,"collectionName":"In Rainbows","artistName":"Radiohead","releaseDate":"2007-10-10T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/inrainbows/100x100bb.jpg"}
        ]}"#;
        let lookup_json = r#"{"resultCount":2,"results":[
            {"wrapperType":"collection","collectionId":1109714933,"collectionName":"In Rainbows","artworkUrl100":"https://is1-ssl.mzstatic.com/inrainbows/100x100bb.jpg"},
            {"wrapperType":"track","kind":"song","trackNumber":1,"discNumber":1,"trackName":"15 Step","trackTimeMillis":237000,"artistName":"Radiohead"}
        ]}"#;
        let fetcher = MapTextFetcher::new([
            (
                "https://itunes.apple.com/search?term=Radiohead+In+Rainbows&entity=album&limit=15",
                search_json,
            ),
            ("https://itunes.apple.com/lookup?id=1109714933&entity=song", lookup_json),
        ]);

        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/inrainbows/600x600bb.jpg")
        );
        assert_eq!(detail.entry.identifier("apple_music"), Some("1109714933"));
        let tracks = extract_album_tracks(&detail);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].title, "15 Step");
    }

    #[tokio::test]
    async fn test_album_enrichment_url_variants_invalid_thumb_and_various_artists_guard() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        // Localized Spotify URL + invalid existing thumbnail gets auto-repaired without force_refresh.
        let localized = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Localized Album".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                url: Some(
                    "HTTPS://open.spotify.com/intl-en/album/1weenld61qoidwYuZ1GESA?si=abc"
                        .to_owned(),
                ),
                thumbnail_url: Some("javascript:alert(1)".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert_eq!(
            spotify::extract_spotify_album_id(&localized).as_deref(),
            Some("1weenld61qoidwYuZ1GESA")
        );

        let embed_html = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "images":[{"url":"https://i.scdn.co/image/legacy-640","width":640,"height":640}],
                "trackList":[{"title":"So What","duration":562000}]
            }}}}}
        }</script>"#;
        let fetcher = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA",
            embed_html,
        )]);
        let mut detail =
            service.db().catalog().get_entry_detail(&localized.id).await.unwrap().unwrap();
        assert!(should_attempt_album_enrichment(&detail));
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://i.scdn.co/image/legacy-640")
        );

        // Legacy iTunes URL with `/id...` segment extracts numeric Apple Music ID.
        let legacy_am = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                url: Some("https://itunes.apple.com/us/album/kind-of-blue/id268443092".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert_eq!(itunes::extract_apple_music_album_id(&legacy_am).as_deref(), Some("268443092"));

        // Non-ASCII UTF-8 Spotify identifier crossing byte offset 7/8 must not panic.
        let utf8_ident = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Homogenic".to_owned(),
                creators: vec!["Björk".to_owned()],
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "日本語テストアルバム".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert_eq!(spotify::extract_spotify_album_id(&utf8_ident), None);

        // "Various Artists" album without streaming IDs is rejected by iTunes search guard.
        let compilation = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Greatest Hits".to_owned(),
                creators: vec!["Various Artists".to_owned()],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(!itunes::has_searchable_album_identity(&compilation));
    }

    #[tokio::test]
    async fn test_enrich_artist_backfills_child_album_artwork_from_discography_and_fallback() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let artist = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: "Miles Davis".to_owned(),
                summary: Some("American trumpeter.".to_owned()),
                thumbnail_url: Some("https://upload.wikimedia.org/miles.jpg".to_owned()),
                identifiers: vec![EntryIdentifier {
                    scheme: "wikipedia".to_owned(),
                    value: "Miles_Davis".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let discog_album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                parent_collection_id: Some(artist.id.clone()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let spotify_only_album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Rare Bootleg".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                parent_collection_id: Some(artist.id.clone()),
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:album:1weenld61qoidwYuZ1GESA".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let discog_json = r#"{"resultCount":1,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":268443092,"collectionName":"Kind of Blue","artistName":"Miles Davis","releaseDate":"1959-08-17T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/kob/100x100bb.jpg"}
        ]}"#;
        let spotify_embed = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "visualIdentity":{"image":[
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/bootleg-640","maxWidth":640,"maxHeight":640}
                ]}
            }}}}}
        }</script>"#;
        let fetcher = MapTextFetcher::new([
            (
                "https://itunes.apple.com/search?term=Miles+Davis&entity=album&attribute=artistTerm&limit=200",
                discog_json,
            ),
            ("https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA", spotify_embed),
        ]);

        let mut detail =
            service.db().catalog().get_entry_detail(&artist.id).await.unwrap().unwrap();
        assert!(should_attempt_enrichment(&detail));
        enrich_artist_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;

        let child_kob = detail.children.iter().find(|c| c.id == discog_album.id).unwrap();
        assert_eq!(
            child_kob.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/kob/600x600bb.jpg")
        );
        assert_eq!(child_kob.identifier("apple_music"), Some("268443092"));

        let child_rare = detail.children.iter().find(|c| c.id == spotify_only_album.id).unwrap();
        assert_eq!(
            child_rare.thumbnail_url.as_deref(),
            Some("https://image-cdn-fa.spotifycdn.com/image/bootleg-640")
        );
    }

    #[tokio::test]
    async fn test_artist_extract_album_tracks_empty_and_typed_discography_upgrade_and_refresh() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let artist = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: "Matt Corby".to_owned(),
                summary: Some("Australian singer-songwriter.".to_owned()),
                thumbnail_url: Some("https://upload.wikimedia.org/matt.jpg".to_owned()),
                metadata: Some(serde_json::json!({
                    "discography": [
                        {"title": "Telluric", "release_year": 2016}
                    ]
                })),
                identifiers: vec![EntryIdentifier {
                    scheme: "wikipedia".to_owned(),
                    value: "Matt_Corby".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let _song = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Brother".to_owned(),
                creators: vec!["Matt Corby".to_owned()],
                parent_collection_id: Some(artist.id.clone()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail =
            service.db().catalog().get_entry_detail(&artist.id).await.unwrap().unwrap();
        assert!(
            extract_album_tracks(&detail).is_empty(),
            "artist entries must never return album tracks even when Song children exist"
        );
        assert!(
            should_attempt_enrichment(&detail),
            "legacy discography without discography_version=2 should trigger upgrade"
        );
        assert!(EnrichService::can_manual_refresh(&detail));

        let discog_v2 = r#"{"resultCount":5,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":101,"collectionName":"Everything's Fine","artistName":"Matt Corby","releaseDate":"2023-03-24T07:00:00Z","primaryGenreName":"Alternative","trackCount":11,"artworkUrl100":"https://is1-ssl.mzstatic.com/ef/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":102,"collectionName":"Into the Flame - EP","artistName":"Matt Corby","releaseDate":"2011-11-11T07:00:00Z","primaryGenreName":"Alternative","trackCount":5,"artworkUrl100":"https://is1-ssl.mzstatic.com/itf/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":103,"collectionName":"Brother - Single","artistName":"Matt Corby","releaseDate":"2011-10-01T07:00:00Z","primaryGenreName":"Alternative","trackCount":1,"artworkUrl100":"https://is1-ssl.mzstatic.com/bro/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":104,"collectionName":"Telluric (Live)","artistName":"Matt Corby","releaseDate":"2016-06-01T07:00:00Z","primaryGenreName":"Alternative","trackCount":9,"artworkUrl100":"https://is1-ssl.mzstatic.com/tl/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":105,"collectionName":"Telluric (Deluxe Edition)","artistName":"Matt Corby","releaseDate":"2017-01-01T07:00:00Z","primaryGenreName":"Alternative","trackCount":14,"artworkUrl100":"https://is1-ssl.mzstatic.com/td/100x100bb.jpg"}
        ]}"#;
        let fetcher_v2 = MapTextFetcher::new([(
            "https://itunes.apple.com/search?term=Matt+Corby&entity=album&attribute=artistTerm&limit=200",
            discog_v2,
        )]);

        enrich_artist_detail_with_fetcher(&service, &mut detail, &fetcher_v2, false).await;
        let discog = extract_artist_discography(&detail.entry);
        assert_eq!(discog.len(), 5);
        assert_eq!(discog[0].title, "Everything's Fine");
        assert_eq!(discog[0].release_type, "album");
        assert_eq!(discog[0].release_year, Some(2023));
        assert_eq!(discog[1].title, "Telluric");
        assert_eq!(discog[1].release_type, "album");
        assert_eq!(discog[2].title, "Telluric (Live)");
        assert_eq!(discog[2].release_type, "live");
        assert_eq!(discog[3].title, "Into the Flame");
        assert_eq!(discog[3].release_type, "ep");
        assert_eq!(discog[4].title, "Brother");
        assert_eq!(discog[4].release_type, "single");
        assert_eq!(detail.entry.metadata.get("genres"), Some(&serde_json::json!(["Alternative"])));
        assert!(!should_attempt_enrichment(&detail));
        assert!(EnrichService::can_manual_refresh(&detail));

        // Manual force_refresh picks up a brand-new 2025 release even when up-to-date.
        let discog_v3 = r#"{"resultCount":1,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":201,"collectionName":"New Horizon","artistName":"Matt Corby","releaseDate":"2025-05-01T07:00:00Z","primaryGenreName":"Alternative","trackCount":10}
        ]}"#;
        let fetcher_v3 = MapTextFetcher::new([(
            "https://itunes.apple.com/search?term=Matt+Corby&entity=album&attribute=artistTerm&limit=200",
            discog_v3,
        )]);
        enrich_artist_detail_with_fetcher(&service, &mut detail, &fetcher_v3, true).await;
        let updated = extract_artist_discography(&detail.entry);
        assert_eq!(updated.len(), 1);
        assert_eq!(updated[0].title, "New Horizon");
        assert_eq!(updated[0].release_year, Some(2025));
    }

    #[test]
    fn test_classify_and_clean_release_title_and_discography_dedup_edge_cases() {
        // Stacked bracket + dash editions loop to a fixpoint; ordinal anniversaries strip cleanly.
        assert_eq!(
            itunes::classify_and_clean_release_title(
                "Kind of Blue (Legacy Edition) - 2019 Remaster"
            ),
            ("Kind of Blue".to_owned(), "album".to_owned())
        );
        assert_eq!(
            itunes::classify_and_clean_release_title("Abbey Road - 50th Anniversary Edition"),
            ("Abbey Road".to_owned(), "album".to_owned())
        );
        assert_eq!(
            itunes::classify_and_clean_release_title("Into the Flame (Deluxe Edition) - EP"),
            ("Into the Flame".to_owned(), "ep".to_owned())
        );
        // Word-boundary guard prevents false-positive "live" classification.
        assert_eq!(
            itunes::classify_and_clean_release_title("Groove (Lively Mix)"),
            ("Groove (Lively Mix)".to_owned(), "album".to_owned())
        );
        assert_eq!(
            itunes::classify_and_clean_release_title("Unplugged in New York (Live)"),
            ("Unplugged in New York (Live)".to_owned(), "live".to_owned())
        );
        // Bare type words are not stripped into empty titles.
        assert_eq!(
            itunes::classify_and_clean_release_title("EP"),
            ("EP".to_owned(), "album".to_owned())
        );

        // Same-title Album + EP stay separate (no Frankenstein collapse), and earlier edition wins title.
        let json = r#"{"resultCount":4,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":100,"collectionName":"Resolution","artistName":"Matt Corby","releaseDate":"2015-05-01T07:00:00Z","trackCount":12,"artworkUrl100":"https://is1-ssl.mzstatic.com/alb/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":200,"collectionName":"Resolution - EP","artistName":"Matt Corby","releaseDate":"2013-07-12T07:00:00Z","trackCount":4,"artworkUrl100":"https://is1-ssl.mzstatic.com/ep/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":301,"collectionName":"Elan (Deluxe Edition)","artistName":"Matt Corby","releaseDate":"2020-01-01T07:00:00Z","trackCount":14},
            {"wrapperType":"collection","collectionType":"Album","collectionId":300,"collectionName":"Élan","artistName":"Matt Corby","releaseDate":"2018-01-01T07:00:00Z","trackCount":10}
        ]}"#;
        let parsed = parse_itunes_artist_discography(json, "Matt Corby");
        assert_eq!(parsed.len(), 3);
        assert_eq!(parsed[0].title, "Élan");
        assert_eq!(parsed[0].release_year, Some(2018));
        assert_eq!(parsed[0].apple_music_id.as_deref(), Some("300"));
        assert_eq!(parsed[1].title, "Resolution");
        assert_eq!(parsed[1].release_type, "album");
        assert_eq!(parsed[1].apple_music_id.as_deref(), Some("100"));
        assert_eq!(parsed[2].title, "Resolution");
        assert_eq!(parsed[2].release_type, "ep");
        assert_eq!(parsed[2].apple_music_id.as_deref(), Some("200"));

        // Prolific recent singles must NEVER evict older studio albums under MAX_DISCOGRAPHY_ALBUMS.
        let mut items = vec![serde_json::json!({
            "wrapperType": "collection",
            "collectionType": "Album",
            "collectionId": 9999,
            "collectionName": "Classic Studio Album",
            "artistName": "Prolific Artist",
            "releaseDate": "1998-01-01T07:00:00Z",
            "trackCount": 12
        })];
        for i in 1..=70 {
            items.push(serde_json::json!({
                "wrapperType": "collection",
                "collectionType": "Album",
                "collectionId": 10_000 + i,
                "collectionName": format!("Streaming Single {i} - Single"),
                "artistName": "Prolific Artist",
                "releaseDate": "2025-01-01T07:00:00Z",
                "trackCount": 1
            }));
        }
        let bulk_json =
            serde_json::json!({ "resultCount": items.len(), "results": items }).to_string();
        let bulk = parse_itunes_artist_discography(&bulk_json, "Prolific Artist");
        assert_eq!(bulk.len(), 60);
        assert!(
            bulk.iter().any(|a| a.title == "Classic Studio Album" && a.release_type == "album"),
            "older studio album must survive truncation ahead of recent singles"
        );

        // parse_itunes_album_search_match prefers the Studio Album over an earlier/first-listed
        // Single, while still matching a stripped EP title against "Into the Flame - EP".
        let single_vs_album_json = r#"{"resultCount":3,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":901,"collectionName":"Telluric - Single","artistName":"Matt Corby","releaseDate":"2015-10-01T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/single/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":902,"collectionName":"Telluric","artistName":"Matt Corby","releaseDate":"2016-03-11T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/album/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":903,"collectionName":"Into the Flame - EP","artistName":"Matt Corby","releaseDate":"2011-11-11T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/ep/100x100bb.jpg"}
        ]}"#;
        let matched_album = parse_itunes_album_search_match(
            single_vs_album_json,
            "Telluric",
            &["Matt Corby".to_owned()],
            None,
        )
        .expect("should match studio album");
        assert_eq!(matched_album.apple_music_id.as_deref(), Some("902"));
        assert_eq!(matched_album.release_type, "album");

        let matched_ep = parse_itunes_album_search_match(
            single_vs_album_json,
            "Into the Flame",
            &["Matt Corby".to_owned()],
            Some(2011),
        )
        .expect("stripped EP title should match iTunes EP");
        assert_eq!(matched_ep.apple_music_id.as_deref(), Some("903"));
        assert_eq!(matched_ep.release_type, "ep");
    }

    #[tokio::test]
    async fn test_transient_itunes_failure_preserves_legacy_version_and_single_art_never_overwrites_album()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let artist = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: "Matt Corby".to_owned(),
                summary: Some("Bio.".to_owned()),
                thumbnail_url: Some("https://upload.wikimedia.org/matt.jpg".to_owned()),
                metadata: Some(serde_json::json!({
                    "discography": [{"title": "Telluric", "release_year": 2016}]
                })),
                identifiers: vec![EntryIdentifier {
                    scheme: "wikipedia".to_owned(),
                    value: "Matt_Corby".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let studio_album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Telluric".to_owned(),
                creators: vec!["Matt Corby".to_owned()],
                parent_collection_id: Some(artist.id.clone()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        // 1. Transient iTunes fetch failure (empty MapTextFetcher) must NOT stamp discography_version=2.
        let mut detail =
            service.db().catalog().get_entry_detail(&artist.id).await.unwrap().unwrap();
        let failing_fetcher = MapTextFetcher::new([]);
        enrich_artist_detail_with_fetcher(&service, &mut detail, &failing_fetcher, false).await;
        assert!(
            detail.entry.metadata.get("discography_version").is_none(),
            "transient fetch failure must not permanently mark legacy discography as v2"
        );
        assert!(should_attempt_enrichment(&detail));

        // 2. When iTunes returns both a Studio Album and a same-titled Single, backfill must pick
        //    the Studio Album's artwork/ID rather than letting the later Single overwrite it.
        let discog_json = r#"{"resultCount":2,"results":[
            {"wrapperType":"collection","collectionType":"Album","collectionId":501,"collectionName":"Telluric","artistName":"Matt Corby","releaseDate":"2016-03-11T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/album-art/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"Album","collectionId":502,"collectionName":"Telluric - Single","artistName":"Matt Corby","releaseDate":"2016-01-10T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/single-art/100x100bb.jpg"}
        ]}"#;
        let ok_fetcher = MapTextFetcher::new([(
            "https://itunes.apple.com/search?term=Matt+Corby&entity=album&attribute=artistTerm&limit=200",
            discog_json,
        )]);
        enrich_artist_detail_with_fetcher(&service, &mut detail, &ok_fetcher, false).await;
        let child_album = detail.children.iter().find(|c| c.id == studio_album.id).unwrap();
        assert_eq!(
            child_album.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/album-art/600x600bb.jpg")
        );
        assert_eq!(child_album.identifier("apple_music"), Some("501"));
    }

    #[tokio::test]
    async fn test_replace_entry_metadata_keys_preserves_unrelated_follows_merge_and_skips_noop() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let canonical = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: "Radiohead".to_owned(),
                metadata: Some(
                    serde_json::json!({"custom_note": "keep", "discography_version": 1}),
                ),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let dup = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: "Radiohead Duplicate".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().merge_entries(&dup.id, &canonical.id).await.unwrap();

        let seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
            .bind(&canonical.id)
            .fetch_one(db.pool())
            .await
            .unwrap();

        // Updating via merged duplicate ID follows merged_into_id, overwrites target key,
        // preserves unrelated keys, and advances sync_seq.
        let mut patch = serde_json::Map::new();
        patch.insert("discography_version".to_owned(), Value::from(2));
        let changed = db.catalog().replace_entry_metadata_keys(&dup.id, &patch).await.unwrap();
        assert!(changed);

        let updated = db.catalog().get_entry_detail(&canonical.id).await.unwrap().unwrap();
        assert_eq!(updated.entry.metadata.get("custom_note"), Some(&Value::from("keep")));
        assert_eq!(updated.entry.metadata.get("discography_version"), Some(&Value::from(2)));
        let seq_after: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
            .bind(&canonical.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert!(seq_after > seq_before);

        // Identical second call is a no-op and must not bump sync_seq.
        let changed_again =
            db.catalog().replace_entry_metadata_keys(&canonical.id, &patch).await.unwrap();
        assert!(!changed_again);
        let seq_final: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
            .bind(&canonical.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_eq!(seq_final, seq_after);
    }

    struct RetryableErrorFetcher;

    impl TextFetcher for RetryableErrorFetcher {
        fn fetch_text_classified<'a>(
            &'a self,
            _url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, crate::content::TextFetchError>> + Send + 'a>>
        {
            Box::pin(async { Err(crate::content::TextFetchError::Retryable) })
        }
    }

    #[tokio::test]
    async fn test_enrich_media_art_book_persists_cover_summary_identifiers_and_attempt_stamp() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let book = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                creators: vec!["Frank Herbert".to_owned()],
                release_year: Some(1965),
                identifiers: vec![EntryIdentifier {
                    scheme: "isbn".to_owned(),
                    value: "978-0-441-17271-9".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&book.id).await.unwrap().unwrap();
        assert!(should_attempt_media_art_enrichment(&detail));
        assert!(EnrichService::can_manual_refresh(&detail));

        let (_, ol_isbn_url) =
            media_art::build_openlibrary_isbn_search_url("978-0-441-17271-9").unwrap();
        let wiki_search_url = media_art::build_wikipedia_media_search_url(
            EntryKind::Book,
            "Dune",
            &["Frank Herbert".to_owned()],
            Some(1965),
        )
        .unwrap();
        let ol_json = r#"{"docs":[
            {"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":1965,"cover_i":8231990,"key":"/works/OL893415W","isbn":["9780441172719"]}
        ]}"#;
        let wiki_search_json = r#"{"query":{"search":[
            {"title":"Dune (2021 film)","snippet":"Dune is a 2021 science fiction film directed by Denis Villeneuve."},
            {"title":"Dune (novel)","snippet":"Dune is a 1965 epic science fiction novel by American author Frank Herbert."}
        ]}}"#;
        let wiki_summary_json = r#"{
            "type":"standard",
            "description":"1965 science fiction novel by Frank Herbert",
            "extract":"Dune is a 1965 epic science fiction novel by American author Frank Herbert.",
            "thumbnail":{"source":"https://upload.wikimedia.org/thumb/220px-DuneBook.jpg","width":220}
        }"#;

        let fetcher = MapTextFetcher::new([
            (ol_isbn_url.as_str(), ol_json),
            (wiki_search_url.as_str(), wiki_search_json),
            ("https://en.wikipedia.org/api/rest_v1/page/summary/Dune_(novel)", wiki_summary_json),
        ]);

        enrich_media_art_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;

        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false")
        );
        assert_eq!(
            detail.entry.summary.as_deref(),
            Some("Dune is a 1965 epic science fiction novel by American author Frank Herbert.")
        );
        assert_eq!(detail.entry.identifier("openlibrary"), Some("OL893415W"));
        assert_eq!(detail.entry.identifier("wikipedia"), Some("Dune_(novel)"));
        assert!(detail.entry.has_media_art_attempt_stamp());
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .is_none(),
            "auto-enrichment must not stamp edited_hlc"
        );
        assert!(!should_attempt_media_art_enrichment(&detail));
    }

    #[tokio::test]
    async fn test_enrich_media_art_movie_itunes_fallback_attempt_stamp_and_force_refresh() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let movie = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Inception".to_owned(),
                creators: vec!["Christopher Nolan".to_owned()],
                release_year: Some(2010),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&movie.id).await.unwrap().unwrap();
        assert!(should_attempt_media_art_enrichment(&detail));
        assert!(EnrichService::can_manual_refresh(&detail));

        // 1. Transient Retryable error must NOT stamp media_art_attempted_at.
        enrich_media_art_detail_with_fetcher(&service, &mut detail, &RetryableErrorFetcher, false)
            .await;
        assert!(!detail.entry.has_media_art_attempt_stamp());
        assert!(should_attempt_media_art_enrichment(&detail));

        // 2. Genuine no-match stamps media_art_attempted_at and prevents repeated auto-enrichment.
        let empty_fetcher = MapTextFetcher::new([]);
        enrich_media_art_detail_with_fetcher(&service, &mut detail, &empty_fetcher, false).await;
        assert!(detail.entry.thumbnail_url.is_none());
        assert!(detail.entry.has_media_art_attempt_stamp());
        assert!(!should_attempt_media_art_enrichment(&detail));

        let wiki_search_url = media_art::build_wikipedia_media_search_url(
            EntryKind::Movie,
            "Inception",
            &["Christopher Nolan".to_owned()],
            Some(2010),
        )
        .unwrap();
        let itunes_url =
            media_art::build_itunes_media_search_url(EntryKind::Movie, "Inception").unwrap();
        let wiki_search_json = r#"{"query":{"search":[
            {"title":"Inception","snippet":"Inception is a 2010 science fiction action film written and directed by Christopher Nolan."}
        ]}}"#;
        // Wikipedia summary has no usable poster (placeholder SVG), so iTunes supplies the cover
        // while Wikipedia still supplies the summary and slug!
        let wiki_summary_no_art = r#"{
            "type":"standard",
            "description":"2010 science fiction action film by Christopher Nolan",
            "extract":"Inception is a 2010 science fiction action film written and directed by Christopher Nolan.",
            "thumbnail":{"source":"https://upload.wikimedia.org/wikipedia/commons/4/4a/Commons-logo.svg","width":220}
        }"#;
        let itunes_json = r#"{"resultCount":1,"results":[
            {"wrapperType":"track","kind":"feature-movie","trackName":"Inception","artistName":"Christopher Nolan","releaseDate":"2010-07-16T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/inception/100x100bb.jpg"}
        ]}"#;
        let rich_fetcher = MapTextFetcher::new([
            (wiki_search_url.as_str(), wiki_search_json),
            ("https://en.wikipedia.org/api/rest_v1/page/summary/Inception", wiki_summary_no_art),
            (itunes_url.as_str(), itunes_json),
        ]);

        // 3. Auto-enrichment stays suppressed because media_art_attempted_at is already stamped.
        enrich_media_art_detail_with_fetcher(&service, &mut detail, &rich_fetcher, false).await;
        assert!(detail.entry.thumbnail_url.is_none());

        // 4. force_refresh = true bypasses attempt stamp and populates cover, summary, and wiki ID.
        enrich_media_art_detail_with_fetcher(&service, &mut detail, &rich_fetcher, true).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/inception/600x600bb.jpg")
        );
        assert_eq!(
            detail.entry.summary.as_deref(),
            Some(
                "Inception is a 2010 science fiction action film written and directed by Christopher Nolan."
            )
        );
        assert_eq!(detail.entry.identifier("wikipedia"), Some("Inception"));
    }

    fn test_online_enrich_service(db: Db) -> RocheService {
        let online_client = SafeHttpClient::new(Duration::from_secs(2)).unwrap();
        let config = Config::default();
        let media_store = crate::media::MediaStore::new(&config.storage.media_dir);
        let video_downloader =
            crate::service::DynVideoDownloader::online(config.media.clone(), media_store.clone());
        RocheService::with_parts(
            db,
            config,
            crate::service::ServiceRuntimeParts {
                media_store,
                fetcher: crate::ingest::DynFeedFetcher::new(NoopFetcher),
                video_downloader,
                artist_enricher: ArtistEnricher::online_with_client(&online_client),
                lounge_transport: crate::service::smarttube::DynLoungeTransport::offline(),
            },
        )
    }

    #[tokio::test]
    async fn test_enrich_media_art_respects_edited_hlc_and_needs_enrichment_guards() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let disabled_service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        let game = disabled_service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Game),
                title: "Hades".to_owned(),
                creators: vec!["Supergiant Games".to_owned()],
                release_year: Some(2020),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let online_service = test_online_enrich_service(db.clone());

        let mut detail = db.catalog().get_entry_detail(&game.id).await.unwrap().unwrap();
        assert!(!disabled_service.enrich().needs_enrichment(&detail));
        assert!(online_service.enrich().needs_enrichment(&detail));
        assert!(EnrichService::can_manual_refresh(&detail));

        // Manually editing the entry stamps edited_hlc -> auto-enrichment must skip it!
        detail = db
            .catalog()
            .update_entry(
                &game.id,
                &UpdateEntryInput {
                    thumbnail_url: crate::util::Patch::Set(
                        "https://custom.example/user-hades.jpg".to_owned(),
                    ),
                    ..UpdateEntryInput::default()
                },
            )
            .await
            .unwrap();
        assert!(!should_attempt_media_art_enrichment(&detail));
        assert!(!online_service.enrich().needs_enrichment(&detail));

        let wiki_search_url = media_art::build_wikipedia_media_search_url(
            EntryKind::Game,
            "Hades",
            &["Supergiant Games".to_owned()],
            Some(2020),
        )
        .unwrap();
        let wiki_search_json = r#"{"query":{"search":[
            {"title":"Hades","snippet":"Hades is the ancient Greek god of the dead."},
            {"title":"Hades (video game)","snippet":"Hades is a 2020 roguelike action role-playing video game developed by Supergiant Games."}
        ]}}"#;
        let wiki_summary_json = r#"{
            "type":"standard",
            "description":"2020 roguelike video game",
            "extract":"Hades is a 2020 roguelike video game developed and published by Supergiant Games.",
            "originalimage":{"source":"https://upload.wikimedia.org/orig/Hades_cover.jpg","width":300}
        }"#;
        let fetcher = MapTextFetcher::new([
            (wiki_search_url.as_str(), wiki_search_json),
            (
                "https://en.wikipedia.org/api/rest_v1/page/summary/Hades_(video_game)",
                wiki_summary_json,
            ),
        ]);

        // Auto-enrichment must not touch the manually edited entry.
        enrich_media_art_detail_with_fetcher(&disabled_service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://custom.example/user-hades.jpg")
        );
        assert!(detail.entry.summary.is_none());

        // Manual force_refresh preserves the user's edited thumbnail while populating missing
        // summary & wiki ID, AND advances `edited_hlc` to the new transaction HLC!
        let prev_edited_hlc =
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .unwrap()
                .to_owned();
        enrich_media_art_detail_with_fetcher(&disabled_service, &mut detail, &fetcher, true).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://custom.example/user-hades.jpg")
        );
        assert_eq!(
            detail.entry.summary.as_deref(),
            Some(
                "Hades is a 2020 roguelike video game developed and published by Supergiant Games."
            )
        );
        assert_eq!(detail.entry.identifier("wikipedia"), Some("Hades_(video_game)"));
        let next_edited_hlc =
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .unwrap()
                .to_owned();
        assert!(
            next_edited_hlc > prev_edited_hlc,
            "filling summary on an already-edited entry must advance edited_hlc for peer sync"
        );
    }

    #[tokio::test]
    async fn test_enrich_media_art_book_wiki_fallback_and_force_refresh_replace() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        // Book without ISBN: OpenLibrary title search returns no cover, Wikipedia fallback supplies cover + summary.
        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "The Left Hand of Darkness".to_owned(),
                creators: vec!["Ursula K. Le Guin".to_owned()],
                release_year: Some(1969),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut book_detail = db.catalog().get_entry_detail(&book.id).await.unwrap().unwrap();
        let ol_title_url = media_art::build_openlibrary_title_search_url(
            "The Left Hand of Darkness",
            Some("Ursula K. Le Guin"),
        )
        .unwrap();
        let wiki_book_search = media_art::build_wikipedia_media_search_url(
            EntryKind::Book,
            "The Left Hand of Darkness",
            &["Ursula K. Le Guin".to_owned()],
            Some(1969),
        )
        .unwrap();
        let book_fetcher_v1 = MapTextFetcher::new([
            (
                ol_title_url.as_str(),
                r#"{"docs":[{"title":"The Left Hand of Darkness","author_name":["Ursula K. Le Guin"],"first_publish_year":1969,"key":"/works/OL59863W"}]}"#,
            ),
            (
                wiki_book_search.as_str(),
                r#"{"query":{"search":[{"title":"The Left Hand of Darkness","snippet":"The Left Hand of Darkness is a science fiction novel by U.S. writer Ursula K. Le Guin, published in 1969."}]}}"#,
            ),
            (
                "https://en.wikipedia.org/api/rest_v1/page/summary/The_Left_Hand_of_Darkness",
                r#"{"type":"standard","description":"1969 novel by Ursula K. Le Guin","extract":"The Left Hand of Darkness is a science fiction novel by Ursula K. Le Guin.","originalimage":{"source":"https://upload.wikimedia.org/orig/LHoD_v1.jpg","width":310}}"#,
            ),
        ]);
        enrich_media_art_detail_with_fetcher(&service, &mut book_detail, &book_fetcher_v1, false)
            .await;
        assert_eq!(
            book_detail.entry.thumbnail_url.as_deref(),
            Some("https://upload.wikimedia.org/orig/LHoD_v1.jpg")
        );
        assert_eq!(book_detail.entry.identifier("openlibrary"), Some("OL59863W"));
        assert_eq!(book_detail.entry.identifier("wikipedia"), Some("The_Left_Hand_of_Darkness"));

        // Non-edited Book with existing cover: double force_refresh replaces cover v1 -> v2 -> v3
        // while keeping `edited_hlc` absent!
        let book_fetcher_v2 = MapTextFetcher::new([(
            ol_title_url.as_str(),
            r#"{"docs":[{"title":"The Left Hand of Darkness","author_name":["Ursula K. Le Guin"],"first_publish_year":1969,"cover_i":987654,"key":"/works/OL59863W"}]}"#,
        )]);
        enrich_media_art_detail_with_fetcher(&service, &mut book_detail, &book_fetcher_v2, true)
            .await;
        assert_eq!(
            book_detail.entry.thumbnail_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/987654-L.jpg?default=false")
        );
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(
                &book_detail.entry.metadata
            ))
            .is_none(),
            "force_refresh on unedited entry must NEVER stamp edited_hlc"
        );

        let book_fetcher_v3 = MapTextFetcher::new([(
            ol_title_url.as_str(),
            r#"{"docs":[{"title":"The Left Hand of Darkness","author_name":["Ursula K. Le Guin"],"first_publish_year":1969,"cover_i":555111,"key":"/works/OL59863W"}]}"#,
        )]);
        enrich_media_art_detail_with_fetcher(&service, &mut book_detail, &book_fetcher_v3, true)
            .await;
        assert_eq!(
            book_detail.entry.thumbnail_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/555111-L.jpg?default=false")
        );
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(
                &book_detail.entry.metadata
            ))
            .is_none()
        );
    }

    #[tokio::test]
    async fn test_enrich_media_art_tv_edited_missing_thumb_refresh() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        // TV entry manually edited (edited_hlc set) with missing thumbnail:
        // auto-enrichment skips, force_refresh populates missing cover + summary!
        let tv = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Tv),
                title: "The Last of Us".to_owned(),
                release_year: Some(2023),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut tv_detail = db
            .catalog()
            .update_entry(
                &tv.id,
                &UpdateEntryInput {
                    release_year: crate::util::Patch::Set(2023),
                    ..UpdateEntryInput::default()
                },
            )
            .await
            .unwrap();
        assert!(!should_attempt_media_art_enrichment(&tv_detail));

        let tv_search_url = media_art::build_wikipedia_media_search_url(
            EntryKind::Tv,
            "The Last of Us",
            &[],
            Some(2023),
        )
        .unwrap();
        let tv_fetcher = MapTextFetcher::new([
            (
                tv_search_url.as_str(),
                r#"{"query":{"search":[
                    {"title":"The Last of Us","snippet":"The Last of Us is a 2013 action-adventure video game developed by Naughty Dog."},
                    {"title":"The Last of Us (TV series)","snippet":"The Last of Us is an American post-apocalyptic drama television series created by Craig Mazin."}
                ]}}"#,
            ),
            (
                "https://en.wikipedia.org/api/rest_v1/page/summary/The_Last_of_Us_(TV_series)",
                r#"{"type":"standard","description":"American drama television series","extract":"The Last of Us is an American post-apocalyptic drama television series.","originalimage":{"source":"https://upload.wikimedia.org/orig/TLOU_TV.jpg","width":350}}"#,
            ),
        ]);

        enrich_media_art_detail_with_fetcher(&service, &mut tv_detail, &tv_fetcher, false).await;
        assert!(tv_detail.entry.thumbnail_url.is_none());

        enrich_media_art_detail_with_fetcher(&service, &mut tv_detail, &tv_fetcher, true).await;
        assert_eq!(
            tv_detail.entry.thumbnail_url.as_deref(),
            Some("https://upload.wikimedia.org/orig/TLOU_TV.jpg")
        );
        assert_eq!(tv_detail.entry.identifier("wikipedia"), Some("The_Last_of_Us_(TV_series)"));
        assert!(tv_detail.entry.summary.as_deref().unwrap().contains("television series"));
    }

    struct PartialRetryableFetcher {
        ok_responses: HashMap<String, String>,
        retryable_urls: Vec<String>,
    }

    impl TextFetcher for PartialRetryableFetcher {
        fn fetch_text_classified<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, crate::content::TextFetchError>> + Send + 'a>>
        {
            let key = url.as_str();
            let res = if self.retryable_urls.iter().any(|u| u == key) {
                Err(crate::content::TextFetchError::Retryable)
            } else {
                self.ok_responses.get(key).cloned().ok_or(crate::content::TextFetchError::NotFound)
            };
            Box::pin(async move { res })
        }
    }

    #[tokio::test]
    async fn test_partial_retryable_outage_does_not_stamp_media_art_attempted_at() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        let movie = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Blade Runner".to_owned(),
                release_year: Some(1982),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut detail = db.catalog().get_entry_detail(&movie.id).await.unwrap().unwrap();
        let itunes_url =
            media_art::build_itunes_media_search_url(EntryKind::Movie, "Blade Runner").unwrap();

        // Wikipedia returns NotFound while iTunes fails with Retryable -> must NOT stamp attempt!
        let fetcher = PartialRetryableFetcher {
            ok_responses: HashMap::new(),
            retryable_urls: vec![itunes_url.to_string()],
        };
        enrich_media_art_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert!(!detail.entry.has_media_art_attempt_stamp());
        assert!(should_attempt_media_art_enrichment(&detail));
    }

    #[tokio::test]
    async fn test_unusable_artwork_repair_book_url_vs_doi_gating_and_wiki_slug_hygiene() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        // Favicon/SVG/HTTP artwork URLs are treated as unusable so auto-enrichment repairs them
        // without stamping edited_hlc!
        for bad_thumb in [
            "https://example.com/favicon.ico",
            "https://example.com/apple-touch-icon.png",
            "https://example.com/logo.svg",
            "http://example.com/cover.jpg",
        ] {
            assert!(!has_usable_artwork_url(Some(bad_thumb)));
        }
        assert!(has_usable_artwork_url(Some(
            "https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false"
        )));

        // Book with only a URL skips auto document scraping; Book with DOI enables it.
        let url_book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                url: Some("https://bookstore.example/dune".to_owned()),
                thumbnail_url: Some("https://bookstore.example/favicon.ico".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut url_detail = db.catalog().get_entry_detail(&url_book.id).await.unwrap().unwrap();
        assert!(!book_should_auto_run_document_enrichment(&url_detail));
        assert!(should_attempt_media_art_enrichment(&url_detail));
        assert!(EnrichService::can_manual_refresh(&url_detail));

        // Repairing the favicon thumbnail via auto-enrichment replaces it without stamping edited_hlc!
        let ol_dune_url = media_art::build_openlibrary_title_search_url("Dune", None).unwrap();
        let repair_fetcher = MapTextFetcher::new([(
            ol_dune_url.as_str(),
            r#"{"docs":[{"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":1965,"cover_i":8231990,"key":"/works/OL893415W"}]}"#,
        )]);
        enrich_media_art_detail_with_fetcher(&service, &mut url_detail, &repair_fetcher, false)
            .await;
        assert_eq!(
            url_detail.entry.thumbnail_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false")
        );
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&url_detail.entry.metadata))
                .is_none(),
            "repairing unusable favicon must not stamp edited_hlc"
        );

        let doi_book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Deep Learning".to_owned(),
                identifiers: vec![EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.1000/test-book".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let doi_detail = db.catalog().get_entry_detail(&doi_book.id).await.unwrap().unwrap();
        assert!(book_should_auto_run_document_enrichment(&doi_detail));

        // existing_wikipedia_slug preserves `#Alive` & `Who_Framed_Roger_Rabbit?`, strips fragment
        // on real Wikipedia URLs, and rejects non-Wikipedia URLs!
        let mut entry = doi_detail.entry;
        entry.identifiers =
            vec![EntryIdentifier { scheme: "wikipedia".to_owned(), value: "#Alive".to_owned() }];
        assert_eq!(wikipedia::existing_wikipedia_slug(&entry).as_deref(), Some("#Alive"));
        entry.identifiers = vec![EntryIdentifier {
            scheme: "wikipedia".to_owned(),
            value: "Who_Framed_Roger_Rabbit?".to_owned(),
        }];
        assert_eq!(
            wikipedia::existing_wikipedia_slug(&entry).as_deref(),
            Some("Who_Framed_Roger_Rabbit?")
        );
        entry.identifiers = vec![EntryIdentifier {
            scheme: "wikipedia".to_owned(),
            value: "https://en.wikipedia.org/wiki/Who_Framed_Roger_Rabbit%3F?oldid=1#Plot"
                .to_owned(),
        }];
        assert_eq!(
            wikipedia::existing_wikipedia_slug(&entry).as_deref(),
            Some("Who_Framed_Roger_Rabbit?")
        );
        entry.identifiers = vec![EntryIdentifier {
            scheme: "wikipedia".to_owned(),
            value: "https://evil.example/wiki/Dune".to_owned(),
        }];
        assert_eq!(wikipedia::existing_wikipedia_slug(&entry), None);
        drop(service);
    }

    #[tokio::test]
    async fn test_book_skips_wikipedia_when_summary_present_and_openlibrary_returns_cover() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct CountingFetcher {
            responses: HashMap<String, String>,
            wiki_calls: AtomicUsize,
        }

        impl TextFetcher for CountingFetcher {
            fn fetch_text_classified<'a>(
                &'a self,
                url: &'a Url,
                _max_bytes: usize,
            ) -> Pin<
                Box<
                    dyn Future<Output = Result<String, crate::content::TextFetchError>> + Send + 'a,
                >,
            > {
                if url.host_str().is_some_and(|h| h.ends_with("wikipedia.org")) {
                    self.wiki_calls.fetch_add(1, Ordering::SeqCst);
                }
                let res = self
                    .responses
                    .get(url.as_str())
                    .cloned()
                    .ok_or(crate::content::TextFetchError::NotFound);
                Box::pin(async move { res })
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());
        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                creators: vec!["Frank Herbert".to_owned()],
                summary: Some("Already has a summary.".to_owned()),
                identifiers: vec![
                    EntryIdentifier {
                        scheme: "isbn".to_owned(),
                        value: "9780441172719".to_owned(),
                    },
                    EntryIdentifier {
                        scheme: "wikipedia".to_owned(),
                        value: "Dune_(novel)".to_owned(),
                    },
                ],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut detail = db.catalog().get_entry_detail(&book.id).await.unwrap().unwrap();
        let (_, ol_url) = media_art::build_openlibrary_isbn_search_url("9780441172719").unwrap();
        let fetcher = CountingFetcher {
            responses: HashMap::from([(
                ol_url.to_string(),
                r#"{"docs":[{"title":"Dune","cover_i":8231990,"key":"/works/OL893415W","isbn":["9780441172719"]}]}"#
                    .to_owned(),
            )]),
            wiki_calls: AtomicUsize::new(0),
        };

        enrich_media_art_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false")
        );
        assert_eq!(
            fetcher.wiki_calls.load(Ordering::SeqCst),
            0,
            "must not waste a Wikipedia fetch when summary is present and OpenLibrary found a cover"
        );
    }

    #[tokio::test]
    async fn test_apply_media_art_enrichment_merges_rejects_unusable_preserves_meta_and_skips_noop()
    {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        let canonical = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Deep Learning".to_owned(),
                metadata: Some(serde_json::json!({"custom_note": "keep"})),
                identifiers: vec![EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.1000/dl-book".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let dup = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Deep Learning Duplicate".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().merge_entries(&dup.id, &canonical.id).await.unwrap();

        // Protected system collection ID is rejected safely.
        assert!(
            !db.catalog()
                .apply_media_art_enrichment(
                    roche_core::identity::WANT_TO_READ_COLLECTION_ID,
                    Some("https://covers.openlibrary.org/b/id/1-L.jpg?default=false"),
                    Some("Ignored"),
                    &[],
                    Some("2026-12-22T00:00:00Z"),
                    true,
                )
                .await
                .unwrap()
        );

        // Unusable thumbnail URLs are rejected while valid summary, identifiers, and stamp apply
        // via merged duplicate ID and preserve unrelated metadata.
        let mutated = db
            .catalog()
            .apply_media_art_enrichment(
                &dup.id,
                Some("http://insecure.example/favicon.ico"),
                Some("A foundational deep learning textbook."),
                &[EntryIdentifier { scheme: "openlibrary".to_owned(), value: "OL123W".to_owned() }],
                Some("2026-12-22T00:00:00Z"),
                false,
            )
            .await
            .unwrap();
        assert!(mutated);

        let updated = db.catalog().get_entry_detail(&canonical.id).await.unwrap().unwrap();
        assert!(updated.entry.thumbnail_url.is_none(), "unusable URL must be ignored");
        assert_eq!(
            updated.entry.summary.as_deref(),
            Some("A foundational deep learning textbook.")
        );
        assert_eq!(updated.entry.identifier("openlibrary"), Some("OL123W"));
        assert_eq!(updated.entry.metadata.get("custom_note"), Some(&Value::from("keep")));
        assert!(updated.entry.has_media_art_attempt_stamp());
        // Already-attempted DOI book must not auto-run document enrichment.
        assert!(!book_should_auto_run_document_enrichment(&updated));

        // Now attach a usable cover and record sync_seq; repeated no-op force_refresh must NOT
        // bump sync_seq or overwrite the existing attempt stamp!
        assert!(
            db.catalog()
                .apply_media_art_enrichment(
                    &canonical.id,
                    Some("https://covers.openlibrary.org/b/id/999-L.jpg?default=false"),
                    None,
                    &[],
                    Some("2026-12-22T00:01:00Z"),
                    true,
                )
                .await
                .unwrap()
        );
        let seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
            .bind(&canonical.id)
            .fetch_one(db.pool())
            .await
            .unwrap();

        let noop_changed = db
            .catalog()
            .apply_media_art_enrichment(
                &canonical.id,
                Some("https://covers.openlibrary.org/b/id/999-L.jpg?default=false"),
                Some("Ignored because summary already exists"),
                &[EntryIdentifier { scheme: "openlibrary".to_owned(), value: "OL123W".to_owned() }],
                Some("2026-12-22T00:02:00Z"),
                true,
            )
            .await
            .unwrap();
        assert!(!noop_changed, "identical force_refresh must be a no-op");
        let seq_after: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
            .bind(&canonical.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_eq!(seq_after, seq_before, "no-op force_refresh must not bump sync_seq");
    }

    #[tokio::test]
    async fn test_needs_enrichment_for_doi_book_with_cover_and_missing_summary_or_creators() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let online_service = test_online_enrich_service(db.clone());

        let doi_book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Deep Learning".to_owned(),
                thumbnail_url: Some(
                    "https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false".to_owned(),
                ),
                identifiers: vec![EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.1000/dl-book".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let detail = db.catalog().get_entry_detail(&doi_book.id).await.unwrap().unwrap();
        assert!(!should_attempt_media_art_enrichment(&detail));
        assert!(
            online_service.enrich().needs_enrichment(&detail),
            "DOI book with existing cover but missing summary/creators must trigger auto-enrichment"
        );

        // Once media_art_attempted_at is stamped, needs_enrichment becomes false.
        db.catalog()
            .apply_media_art_enrichment(
                &doi_book.id,
                None,
                None,
                &[],
                Some("2026-12-22T00:00:00Z"),
                false,
            )
            .await
            .unwrap();
        let attempted = db.catalog().get_entry_detail(&doi_book.id).await.unwrap().unwrap();
        assert!(!online_service.enrich().needs_enrichment(&attempted));

        // Manually edited (edited_hlc set) arXiv book also skips auto-enrichment.
        let arxiv_book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Attention Book".to_owned(),
                thumbnail_url: Some("https://covers.openlibrary.org/b/id/42-L.jpg".to_owned()),
                identifiers: vec![EntryIdentifier {
                    scheme: "arxiv".to_owned(),
                    value: "1706.03762".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let edited = db
            .catalog()
            .update_entry(
                &arxiv_book.id,
                &UpdateEntryInput {
                    title: Some("Attention Book (Edited)".to_owned()),
                    ..UpdateEntryInput::default()
                },
            )
            .await
            .unwrap();
        assert!(!online_service.enrich().needs_enrichment(&edited));
    }

    #[tokio::test]
    async fn test_automatic_album_cover_repair_never_stamps_edited_hlc() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        let album = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                thumbnail_url: Some("https://example.com/favicon.ico".to_owned()),
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:album:1weenld61qoidwYuZ1GESA".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = db.catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        let embed_html = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "visualIdentity":{"image":[
                    {"url":"https://image-cdn-fa.spotifycdn.com/image/kob-640","maxWidth":640,"maxHeight":640}
                ]}
            }}}}}
        }</script>"#;
        let fetcher = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA",
            embed_html,
        )]);

        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://image-cdn-fa.spotifycdn.com/image/kob-640")
        );
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .is_none(),
            "automatic album cover repair must NOT stamp edited_hlc"
        );

        // Artist-child backfill path also replaces an unusable HTTP thumbnail without stamping edited_hlc.
        let child_album = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Bitches Brew".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                thumbnail_url: Some("http://insecure.example/old.jpg".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(
            persist_album_artwork_backfill(
                &service,
                &child_album,
                "https://is1-ssl.mzstatic.com/bb/600x600bb.jpg".to_owned(),
                Some("123456".to_owned()),
            )
            .await
        );
        let repaired = db.catalog().get_entry_detail(&child_album.id).await.unwrap().unwrap();
        assert_eq!(
            repaired.entry.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/bb/600x600bb.jpg")
        );
        assert_eq!(repaired.entry.identifier("apple_music"), Some("123456"));
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&repaired.entry.metadata))
                .is_none(),
            "persist_album_artwork_backfill must NOT stamp edited_hlc"
        );
    }

    #[test]
    fn test_is_usable_media_art_url_rejects_favicon_proxies_touch_icons_and_unsafe_hosts() {
        for bad in [
            "http://covers.openlibrary.org/b/id/1-L.jpg",
            "https://user:pass@covers.openlibrary.org/b/id/1-L.jpg",
            "https://127.0.0.1/cover.jpg",
            "https://roche.local/cover.jpg",
            "https://example.com/favicon.ico",
            "https://example.com/favicon-32x32.png",
            "https://example.com/apple-touch-icon-180x180.png",
            "https://example.com/safari-pinned-tab.png",
            "https://example.com/mstile-150x150.png",
            "https://example.com/logo.svg",
            "https://icons.duckduckgo.com/ip3/example.com.ico",
            "https://icons.duckduckgo.com/ip3/example.com",
            "https://www.google.com/s2/favicons?domain=example.com&sz=128",
            "https://t2.gstatic.com/faviconV2?client=SOCIAL&url=https://example.com",
        ] {
            assert!(
                !crate::db::CatalogRepo::is_usable_media_art_url(bad),
                "expected URL to be rejected as unusable artwork: {bad}"
            );
        }
        for good in [
            "https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false",
            "https://upload.wikimedia.org/wikipedia/en/d/de/Dune-Frank_Herbert.jpg",
            "https://is1-ssl.mzstatic.com/image/thumb/600x600bb.jpg",
            "https://image-cdn-fa.spotifycdn.com/image/ab67616d0000b2731234",
        ] {
            assert!(
                crate::db::CatalogRepo::is_usable_media_art_url(good),
                "expected URL to be accepted as usable artwork: {good}"
            );
        }
    }

    #[tokio::test]
    async fn test_media_art_write_policy_fill_missing_only_on_user_edited_album_and_skip_on_book() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());

        // 1. User-edited coverless album: FillMissingOnly fills cover + apple_music ID and advances
        //    edited_hlc, while refusing to overwrite an existing usable cover.
        let album = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "In Rainbows".to_owned(),
                creators: vec!["Radiohead".to_owned()],
                release_year: Some(2007),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut detail = db
            .catalog()
            .update_entry(
                &album.id,
                &UpdateEntryInput {
                    release_year: crate::util::Patch::Set(2007),
                    ..UpdateEntryInput::default()
                },
            )
            .await
            .unwrap();
        let prev_hlc =
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .unwrap()
                .to_owned();

        let fetcher = MapTextFetcher::new([
            (
                "https://itunes.apple.com/search?term=Radiohead+In+Rainbows&entity=album&limit=15",
                r#"{"resultCount":1,"results":[{"wrapperType":"collection","collectionType":"Album","collectionId":1109714933,"collectionName":"In Rainbows","artistName":"Radiohead","releaseDate":"2007-10-10T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/inrainbows/100x100bb.jpg"}]}"#,
            ),
            (
                "https://itunes.apple.com/lookup?id=1109714933&entity=song",
                r#"{"resultCount":1,"results":[{"wrapperType":"collection","collectionId":1109714933,"collectionName":"In Rainbows","artworkUrl100":"https://is1-ssl.mzstatic.com/inrainbows/100x100bb.jpg"}]}"#,
            ),
        ]);
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/inrainbows/600x600bb.jpg")
        );
        assert_eq!(detail.entry.identifier("apple_music"), Some("1109714933"));
        let next_hlc =
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .unwrap()
                .to_owned();
        assert!(next_hlc > prev_hlc, "edited_hlc must advance on edited album cover fill");

        assert!(
            !db.catalog()
                .apply_artwork_enrichment(
                    &album.id,
                    Some("https://other.example/overwrite.jpg"),
                    &[],
                    false,
                )
                .await
                .unwrap()
        );
        assert_eq!(
            db.catalog()
                .get_entry_detail(&album.id)
                .await
                .unwrap()
                .unwrap()
                .entry
                .thumbnail_url
                .as_deref(),
            Some("https://is1-ssl.mzstatic.com/inrainbows/600x600bb.jpg")
        );
    }

    #[tokio::test]
    async fn test_auto_skip_user_edited_policy_skips_edited_book() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog()
            .update_entry(
                &book.id,
                &UpdateEntryInput {
                    release_year: crate::util::Patch::Set(1965),
                    ..UpdateEntryInput::default()
                },
            )
            .await
            .unwrap();
        assert!(
            !db.catalog()
                .apply_media_art_enrichment(
                    &book.id,
                    Some("https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false"),
                    Some("Summary"),
                    &[EntryIdentifier {
                        scheme: "openlibrary".to_owned(),
                        value: "OL893415W".to_owned()
                    }],
                    Some("2026-12-22T00:00:00Z"),
                    false,
                )
                .await
                .unwrap()
        );
        let skipped = db.catalog().get_entry_detail(&book.id).await.unwrap().unwrap();
        assert!(skipped.entry.thumbnail_url.is_none());
        assert!(skipped.entry.identifier("openlibrary").is_none());
    }

    #[tokio::test]
    async fn test_needs_ranking_enrichment_detects_missing_artist_and_album_artwork() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let disabled = RocheService::new(db.clone(), NoopFetcher, Config::default());
        let online = test_online_enrich_service(db.clone());

        let bare_artist = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: "Miles Davis".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(!disabled.enrich().needs_ranking_enrichment(&bare_artist));
        assert!(online.enrich().needs_ranking_enrichment(&bare_artist));

        let complete_artist = CatalogEntry {
            thumbnail_url: Some("https://upload.wikimedia.org/miles.jpg".to_owned()),
            summary: Some("American jazz trumpeter.".to_owned()),
            ..bare_artist.clone()
        };
        assert!(!online.enrich().needs_ranking_enrichment(&complete_artist));

        let bare_album = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(online.enrich().needs_ranking_enrichment(&bare_album));

        let complete_album = CatalogEntry {
            thumbnail_url: Some("https://is1-ssl.mzstatic.com/kob.jpg".to_owned()),
            release_year: None,
            ..bare_album
        };
        assert!(
            !online.enrich().needs_ranking_enrichment(&complete_album),
            "album with usable artwork and no release_year must not loop enrichment"
        );

        let bare_paper = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Paper),
                title: "https://arxiv.org/abs/2301.00001".to_owned(),
                url: Some("https://arxiv.org/abs/2301.00001".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(online.enrich().needs_ranking_enrichment(&bare_paper));

        let bare_article = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "https://example.com/essay".to_owned(),
                url: Some("https://example.com/essay".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(online.enrich().needs_ranking_enrichment(&bare_article));

        let summarized_article = CatalogEntry {
            title: "A Real Essay Title".to_owned(),
            summary: Some("A real summary.".to_owned()),
            ..bare_article
        };
        assert!(!online.enrich().needs_ranking_enrichment(&summarized_article));
    }

    async fn seed_brothers_album_fixture(
        service: &RocheService,
    ) -> (CatalogEntry, CatalogEntry, CatalogEntry, CatalogEntry) {
        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Brothers".to_owned(),
                creators: vec!["The Black Keys".to_owned()],
                release_year: Some(2010),
                thumbnail_url: Some(
                    "https://image-cdn-ak.spotifycdn.com/image/ab67616d0000b2738f5567f5c20e8d5882c37afa"
                        .to_owned(),
                ),
                metadata: Some(serde_json::json!({ "genres": ["rock", "blues"] })),
                identifiers: vec![
                    EntryIdentifier {
                        scheme: "spotify".to_owned(),
                        value: "spotify:album:0gVxPZ2tcMgyzLxyw8k1z7".to_owned(),
                    },
                    EntryIdentifier {
                        scheme: "spotify".to_owned(),
                        value: "spotify:album:7qE6RXYyz5kj5Tll7mJU0v".to_owned(),
                    },
                ],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let child_black_mud = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Black Mud".to_owned(),
                creators: vec!["The Black Keys".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                metadata: Some(serde_json::json!({
                    "duration_ms": 129_440,
                    "preferred_spotify_uri": "spotify:track:2y42MmBCfEhqIkFAJs0V8Z"
                })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let child_everlasting = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Everlasting Light - Remaster".to_owned(),
                creators: vec!["The Black Keys".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                metadata: Some(serde_json::json!({})),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let child_next_girl = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "next girl".to_owned(),
                creators: vec!["The Black Keys".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                metadata: Some(serde_json::json!({
                    "duration_ms": 198_213,
                    "preferred_spotify_uri": "spotify:track:2UE4m8egf0aREmOi47sDOk"
                })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        (album, child_black_mud, child_everlasting, child_next_girl)
    }

    #[tokio::test]
    async fn test_enrich_album_with_child_songs_populates_ordered_tracks_and_links_song_ids() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());
        let (album, child_black_mud, child_everlasting, child_next_girl) =
            seed_brothers_album_fixture(&service).await;

        let mut detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 0);
        assert!(
            should_attempt_album_enrichment(&detail),
            "album with child Song rows but no metadata.tracks must still qualify for enrichment"
        );
        // Before enrichment, extract_album_tracks falls back to child Song entries and reads preferred_spotify_uri.
        let fallback_tracks = extract_album_tracks(&detail);
        assert_eq!(fallback_tracks.len(), 3);
        assert_eq!(
            fallback_tracks[0].spotify_uri.as_deref(),
            Some("spotify:track:2y42MmBCfEhqIkFAJs0V8Z")
        );

        // First Spotify album ID returns 404 (not in map); second succeeds with true album order.
        let second_embed_html = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "trackList":[
                    {"title":"Everlasting Light","subtitle":"The Black Keys","duration":203773,"uri":"spotify:track:6dU5RxthbuaN31bRbEDlNw"},
                    {"title":"Next Girl","subtitle":"The Black Keys","duration":198213},
                    {"title":"Tighten Up","subtitle":"The Black Keys","duration":211080,"uri":"spotify:track:2MVwrvjmcdt4MsYYLCYMt8"},
                    {"title":"Black Mud","subtitle":"The Black Keys","uri":"spotify:track:2y42MmBCfEhqIkFAJs0V8Z"}
                ]
            }}}}}
        }</script>"#;
        let fetcher = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/7qE6RXYyz5kj5Tll7mJU0v",
            second_embed_html,
        )]);

        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;

        assert_eq!(detail.entry.metadata["genres"], serde_json::json!(["rock", "blues"]));
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 4);
        assert!(!should_attempt_album_enrichment(&detail));

        let tracks = extract_album_tracks(&detail);
        assert_eq!(
            tracks.iter().map(|t| (t.number, t.title.as_str())).collect::<Vec<_>>(),
            vec![(1, "Everlasting Light"), (2, "Next Girl"), (3, "Tighten Up"), (4, "Black Mud")]
        );
        // Matched child songs preserve clickable entry_id and backfill missing duration/URI.
        assert_eq!(tracks[0].entry_id.as_deref(), Some(child_everlasting.id.as_str()));
        assert_eq!(tracks[1].entry_id.as_deref(), Some(child_next_girl.id.as_str()));
        assert_eq!(tracks[1].spotify_uri.as_deref(), Some("spotify:track:2UE4m8egf0aREmOi47sDOk"));
        assert_eq!(tracks[2].entry_id, None);
        assert_eq!(tracks[3].entry_id.as_deref(), Some(child_black_mud.id.as_str()));
        assert_eq!(tracks[3].duration_ms, Some(129_440));
    }

    #[tokio::test]
    async fn test_force_refresh_album_replaces_empty_or_stale_tracks_and_preserves_on_failure() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "In Rainbows".to_owned(),
                creators: vec!["Radiohead".to_owned()],
                thumbnail_url: Some(
                    "https://is1-ssl.mzstatic.com/inrainbows/600x600bb.jpg".to_owned(),
                ),
                metadata: Some(serde_json::json!({ "tracks": [], "genres": ["Alternative"] })),
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:album:5vkqYmiPBYLaalcmjujWxK".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        assert!(should_attempt_album_enrichment(&detail));

        let embed_v1 = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "trackList":[{"title":"15 Step","subtitle":"Radiohead","duration":237000}]
            }}}}}
        }</script>"#;
        let fetcher_v1 = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/5vkqYmiPBYLaalcmjujWxK",
            embed_v1,
        )]);
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher_v1, false).await;
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 1);
        assert_eq!(detail.entry.metadata["genres"], serde_json::json!(["Alternative"]));

        // Non-forced enrichment does not overwrite existing non-empty tracks.
        let embed_v2 = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "trackList":[
                    {"name":"15 Step","artists":[{"name":"Radiohead"}],"duration_ms":237000},
                    {"name":"Bodysnatchers","artists":["Radiohead"],"duration_ms":242000}
                ]
            }}}}}
        }</script>"#;
        let fetcher_v2 = MapTextFetcher::new([(
            "https://open.spotify.com/embed/album/5vkqYmiPBYLaalcmjujWxK",
            embed_v2,
        )]);
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher_v2, false).await;
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 1);

        // Forced manual refresh replaces stale tracks with the updated list.
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher_v2, true).await;
        let refreshed = extract_metadata_album_tracks(&detail.entry);
        assert_eq!(refreshed.len(), 2);
        assert_eq!(refreshed[1].title, "Bodysnatchers");
        assert_eq!(refreshed[1].artists, vec!["Radiohead".to_owned()]);

        // Forced refresh when upstream fails must preserve existing tracks.
        let empty_fetcher = MapTextFetcher::new([]);
        enrich_album_detail_with_fetcher(&service, &mut detail, &empty_fetcher, true).await;
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 2);
    }

    #[tokio::test]
    async fn test_apple_music_geo_and_id_prefix_identifiers_and_child_song_numbering_order() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                url: Some(
                    "https://geo.music.apple.com/us/album/_/268443092?mt=1&app=music".to_owned(),
                ),
                identifiers: vec![EntryIdentifier {
                    scheme: "apple_music".to_owned(),
                    value: "https://music.apple.com/us/album/kind-of-blue/id999999".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        // Both the `/id...` identifier and the `geo.music.apple.com` URL ID must be extracted.
        assert_eq!(
            itunes::extract_apple_music_album_ids(&album),
            vec!["999999".to_owned(), "268443092".to_owned()]
        );

        let _song_b = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Freddie Freeloader".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                metadata: Some(serde_json::json!({ "disc_number": 1, "track_number": 2 })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let _song_a = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "So What".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                metadata: Some(serde_json::json!({ "disc_number": 1, "track_number": 1 })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        let child_ordered = extract_album_tracks(&detail);
        assert_eq!(
            child_ordered.iter().map(|t| (t.number, t.title.as_str())).collect::<Vec<_>>(),
            vec![(1, "So What"), (2, "Freddie Freeloader")]
        );

        // First Apple Music ID (999999) misses; second (268443092 from geo.music.apple.com URL) hits.
        let lookup_json = r#"{"resultCount":2,"results":[
            {"wrapperType":"collection","collectionId":268443092,"collectionName":"Kind of Blue","artworkUrl100":"https://is1-ssl.mzstatic.com/kob/100x100bb.jpg"},
            {"wrapperType":"track","kind":"song","trackNumber":1,"discNumber":1,"trackName":"So What","trackTimeMillis":562000,"artistName":"Miles Davis"}
        ]}"#;
        let fetcher = MapTextFetcher::new([(
            "https://itunes.apple.com/lookup?id=268443092&entity=song",
            lookup_json,
        )]);
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 1);
        assert_eq!(extract_metadata_album_tracks(&detail.entry)[0].title, "So What");
    }

    #[tokio::test]
    async fn test_album_track_matching_prevents_uri_remaster_and_multidisc_stealing() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Double Album".to_owned(),
                creators: vec!["Test Band".to_owned()],
                metadata: Some(serde_json::json!({
                    "tracks": [
                        {"disc": 1, "number": 1, "title": "Intro"},
                        {"disc": 1, "number": 2, "title": "Dreams - 2019 Remaster"},
                        {"disc": 1, "number": 3, "title": "Dreams"},
                        {"disc": 2, "number": 1, "title": "Intro", "spotify_uri": "spotify:track:2222222222222222222222"}
                    ]
                })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let child_disc2_intro = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Intro".to_owned(),
                creators: vec!["Test Band".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:track:2222222222222222222222".to_owned(),
                }],
                metadata: Some(serde_json::json!({
                    "disc_number": 2,
                    "track_number": 1,
                    "duration_ms": 95_000
                })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let child_dreams_exact = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Dreams".to_owned(),
                creators: vec!["Test Band".to_owned()],
                parent_collection_id: Some(album.id.clone()),
                metadata: Some(serde_json::json!({ "duration_ms": 257_000 })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        let tracks = extract_album_tracks(&detail);
        assert_eq!(tracks.len(), 4);
        // Track 1 (Disc 1 Intro, no URI) must NOT steal Disc 2 Intro whose URI matches Track 4.
        assert_eq!(tracks[0].entry_id, None);
        assert_eq!(tracks[3].entry_id.as_deref(), Some(child_disc2_intro.id.as_str()));
        assert_eq!(tracks[3].duration_ms, Some(95_000));
        // Track 2 ("Dreams - 2019 Remaster") must NOT steal exact title child "Dreams" from Track 3.
        assert_eq!(tracks[1].entry_id, None);
        assert_eq!(tracks[2].entry_id.as_deref(), Some(child_dreams_exact.id.as_str()));
        assert_eq!(tracks[2].duration_ms, Some(257_000));
    }

    #[tokio::test]
    async fn test_child_song_fallback_numbering_stale_uri_and_parser_edge_cases() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, NoopFetcher, Config::default());

        let album = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Edge Cases".to_owned(),
                creators: vec!["Test Band".to_owned()],
                identifiers: vec![
                    EntryIdentifier {
                        scheme: "apple_music".to_owned(),
                        value: "日本語".to_owned(),
                    },
                    EntryIdentifier {
                        scheme: "apple_music".to_owned(),
                        value: "a日本語".to_owned(),
                    },
                    EntryIdentifier {
                        scheme: "apple_music".to_owned(),
                        value: "https://music.apple.com/us/artist/test-band/44984".to_owned(),
                    },
                    EntryIdentifier {
                        scheme: "apple_music".to_owned(),
                        value: "https://music.apple.com/us/album/edge-cases/Id268443092".to_owned(),
                    },
                ],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        // Non-album Apple Music artist URL must be rejected; mixed-case `/Id...` album URL accepted.
        assert_eq!(itunes::extract_apple_music_album_ids(&album), vec!["268443092".to_owned()]);

        // Partially numbered disc 1 ([3, null, null]) + unnumbered disc 2 ([null, null]).
        for (title, meta, idents) in [
            (
                "Track Three",
                serde_json::json!({
                    "disc_number": 1,
                    "track_number": 3,
                    "preferred_spotify_uri": "spotify:track:9999999999999999999999"
                }),
                vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:track:1111111111111111111111".to_owned(),
                }],
            ),
            ("Alpha Unnumbered", serde_json::json!({ "disc_number": 1 }), vec![]),
            ("Beta Unnumbered", serde_json::json!({ "disc_number": 1 }), vec![]),
            ("Disc Two First", serde_json::json!({ "disc_number": 2 }), vec![]),
            ("Disc Two Second", serde_json::json!({ "disc_number": 2 }), vec![]),
        ] {
            service
                .db()
                .catalog()
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Song),
                    title: title.to_owned(),
                    creators: vec!["Test Band".to_owned()],
                    parent_collection_id: Some(album.id.clone()),
                    metadata: Some(meta),
                    identifiers: idents,
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
        }

        let detail = service.db().catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
        let tracks = extract_album_tracks(&detail);
        assert_eq!(
            tracks.iter().map(|t| (t.disc, t.number, t.title.as_str())).collect::<Vec<_>>(),
            vec![
                (1, 3, "Track Three"),
                (1, 4, "Alpha Unnumbered"),
                (1, 5, "Beta Unnumbered"),
                (2, 1, "Disc Two First"),
                (2, 2, "Disc Two Second"),
            ]
        );
        // Attached spotify identifier must win over stale unattached preferred_spotify_uri.
        assert_eq!(tracks[0].spotify_uri.as_deref(), Some("spotify:track:1111111111111111111111"));

        // Spotify track parser: empty title falls back to name, duration 0 falls back to
        // duration_ms, skipped blank item leaves no number gap, malformed URI rejected.
        let embed = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "trackList":[
                    {"title":"   ","name":""},
                    {"title":"","name":"Fallback Name","duration":0,"duration_ms":180000,"uri":"spotify:track:bad/uri"},
                    {"title":"Second Valid","duration":200000,"uri":"spotify:track:4vLYewWIvqHfKtJDk8c8tq"}
                ]
            }}}}}
        }</script>"#;
        let parsed = spotify::parse_spotify_embed_tracks(embed);
        assert_eq!(parsed.len(), 2);
        assert_eq!((parsed[0].number, parsed[0].title.as_str()), (1, "Fallback Name"));
        assert_eq!(parsed[0].duration_ms, Some(180_000));
        assert_eq!(parsed[0].spotify_uri, None);
        assert_eq!((parsed[1].number, parsed[1].title.as_str()), (2, "Second Valid"));
        assert_eq!(parsed[1].spotify_uri.as_deref(), Some("spotify:track:4vLYewWIvqHfKtJDk8c8tq"));
    }

    #[tokio::test]
    async fn test_force_refresh_user_edited_album_updates_tracks_without_chasing_artwork() {
        struct RecordingFetcher {
            responses: HashMap<String, String>,
            requested: std::sync::Mutex<Vec<String>>,
        }
        impl TextFetcher for RecordingFetcher {
            fn fetch_text_classified<'a>(
                &'a self,
                url: &'a Url,
                _max_bytes: usize,
            ) -> Pin<
                Box<
                    dyn Future<Output = Result<String, crate::content::TextFetchError>> + Send + 'a,
                >,
            > {
                self.requested.lock().unwrap().push(url.as_str().to_owned());
                let res = self
                    .responses
                    .get(url.as_str())
                    .cloned()
                    .ok_or(crate::content::TextFetchError::NotFound);
                Box::pin(async move { res })
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), NoopFetcher, Config::default());
        let album = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Kind of Blue".to_owned(),
                creators: vec!["Miles Davis".to_owned()],
                thumbnail_url: Some("https://cdn.example.com/custom-cover.jpg".to_owned()),
                identifiers: vec![EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:album:1weenld61qoidwYuZ1GESA".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let mut detail = db
            .catalog()
            .update_entry(
                &album.id,
                &UpdateEntryInput {
                    release_year: crate::util::Patch::Set(1959),
                    ..UpdateEntryInput::default()
                },
            )
            .await
            .unwrap();
        let orig_edited_hlc =
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
                .unwrap()
                .to_owned();

        // Spotify embed returns tracks WITHOUT artwork; iTunes fallback should NOT be called
        // because user-edited album already has a usable cover (`need_thumb == false`).
        let embed_no_art = r#"<script id="__NEXT_DATA__">{
            "props":{"pageProps":{"state":{"data":{"entity":{
                "trackList":[{"title":"So What","subtitle":"Miles Davis","duration":562000}]
            }}}}}
        }</script>"#;
        let fetcher = RecordingFetcher {
            responses: HashMap::from([(
                "https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA".to_owned(),
                embed_no_art.to_owned(),
            )]),
            requested: std::sync::Mutex::new(Vec::new()),
        };

        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, true).await;
        assert_eq!(extract_metadata_album_tracks(&detail.entry).len(), 1);
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://cdn.example.com/custom-cover.jpg")
        );
        assert_eq!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata)),
            Some(orig_edited_hlc.as_str())
        );
        assert_eq!(
            *fetcher.requested.lock().unwrap(),
            vec!["https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA".to_owned()],
            "must not issue fallback iTunes requests chasing a thumbnail on a user-edited album"
        );
    }
}
