mod document;
mod itunes;
pub mod musicbrainz;
mod spotify;
mod wikipedia;

use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use serde_json::Value;
use url::Url;

pub use self::document::{
    HtmlEnrichPolicy, SavedItemBackgroundEnrichSpec, can_refresh_document_metadata,
    enrich_document_detail_with_fetcher, enrich_saved_item_in_background,
    extract_paper_reader_html, should_auto_enrich_document,
};
pub use self::itunes::{
    AlbumTrack, DiscographyAlbum, extract_album_tracks, extract_artist_discography,
    normalize_album_match_key,
};
#[cfg(test)]
pub use self::{
    itunes::{
        parse_itunes_album_search_match, parse_itunes_artist_discography,
        parse_itunes_lookup_album, parse_itunes_lookup_tracks,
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
pub use crate::content::TextFetcher as ArtistMetadataFetcher;
use crate::{
    content::http::SafeHttpClient,
    db::{CatalogEntry, EntryDetailView, EntryIdentifier, UpdateEntryInput, UpsertEntryInput},
    domain::EntryKind,
    util::url_guard::sanitize_public_http_href,
};

const MAX_SUMMARY_CHARS: usize = 600;
const MAX_ENRICH_ATTEMPT_CACHE: usize = 4_096;
pub const MAX_CONCURRENT_ENRICH_TASKS: usize = 4;
const ON_DEMAND_ENRICH_COOLDOWN: Duration = Duration::from_secs(60);
const LAZY_PDF_REFLOW_COOLDOWN: Duration = Duration::from_secs(300);

#[derive(Debug)]
pub struct EnrichAttemptCache {
    entries: crate::util::cache::BoundedLruCache<String, Instant>,
}

impl Default for EnrichAttemptCache {
    fn default() -> Self {
        Self { entries: crate::util::cache::BoundedLruCache::new(MAX_ENRICH_ATTEMPT_CACHE) }
    }
}

impl EnrichAttemptCache {
    #[must_use]
    pub fn has_recent_attempt(&self, key: &str, now: Instant, ttl: Duration) -> bool {
        self.entries
            .peek_at(key, now)
            .is_some_and(|&prev| now.saturating_duration_since(prev) < ttl)
    }

    pub fn should_attempt_and_mark(&mut self, key: String, now: Instant, ttl: Duration) -> bool {
        if self.has_recent_attempt(&key, now, ttl) {
            return false;
        }
        if self.entries.len() >= MAX_ENRICH_ATTEMPT_CACHE {
            self.entries.retain(|_, &ts| now.saturating_duration_since(ts) < ttl);
        }
        self.entries.insert_at(key, now, now);
        true
    }
}

/// Instance-scoped background artist & album enrichment coordinator held on [`RocheService`].
#[derive(Debug)]
pub struct ArtistEnricher {
    http_client: Option<SafeHttpClient>,
    doc_http_client: Option<SafeHttpClient>,
    attempt_cache: Mutex<EnrichAttemptCache>,
    semaphore: Arc<tokio::sync::Semaphore>,
}

impl ArtistEnricher {
    /// Constructs an online enricher backed by live [`SafeHttpClient`] instances.
    #[must_use]
    pub fn online() -> Self {
        Self {
            http_client: SafeHttpClient::new(Duration::from_millis(2_500)).ok(),
            doc_http_client: SafeHttpClient::new(Duration::from_secs(12)).ok(),
            attempt_cache: Mutex::new(EnrichAttemptCache::default()),
            semaphore: Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_ENRICH_TASKS)),
        }
    }

    /// Constructs a null-object enricher with no HTTP clients so enrichment never touches the network.
    #[must_use]
    pub fn disabled() -> Self {
        Self {
            http_client: None,
            doc_http_client: None,
            attempt_cache: Mutex::new(EnrichAttemptCache::default()),
            semaphore: Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_ENRICH_TASKS)),
        }
    }

    #[must_use]
    pub fn default_for_runtime() -> Self {
        if cfg!(test) { Self::disabled() } else { Self::online() }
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
        if let Ok(mut guard) = self.attempt_cache.lock() {
            guard.entries.remove(key);
        }
    }

    #[must_use]
    pub fn has_recent_attempt(&self, key: &str, now: Instant, ttl: Duration) -> bool {
        self.attempt_cache.lock().is_ok_and(|guard| guard.has_recent_attempt(key, now, ttl))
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
        let should_attempt = {
            let Ok(mut guard) = self.attempt_cache.lock() else {
                return None;
            };
            guard.should_attempt_and_mark(attempt_key, now, ttl)
        };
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
    /// or a `Paper` with a placeholder title / missing bibliographic metadata).
    #[must_use]
    pub fn needs_enrichment(&self, detail: &EntryDetailView) -> bool {
        let enricher = &self.service.artist_enricher;
        let key = match detail.entry.kind {
            EntryKind::Artist
                if enricher.active_http_client().is_some() && should_attempt_enrichment(detail) =>
            {
                format!("on-demand|artist|{}", detail.entry.id)
            }
            EntryKind::Album
                if enricher.active_http_client().is_some()
                    && should_attempt_album_enrichment(detail) =>
            {
                format!("on-demand|album|{}", detail.entry.id)
            }
            EntryKind::Paper
                if enricher.active_doc_http_client().is_some()
                    && should_auto_enrich_document(detail) =>
            {
                format!("on-demand|document|{}", detail.entry.id)
            }
            _ => return false,
        };
        !enricher.has_recent_attempt(&key, Instant::now(), ON_DEMAND_ENRICH_COOLDOWN)
    }

    /// Returns `true` when the entry supports an explicit user-triggered "Refresh Metadata" action.
    #[must_use]
    pub fn can_manual_refresh(detail: &EntryDetailView) -> bool {
        match detail.entry.kind {
            EntryKind::Artist => should_attempt_enrichment(detail),
            EntryKind::Album => has_album_enrichment_source(detail),
            EntryKind::Paper | EntryKind::Article | EntryKind::Book => {
                can_refresh_document_metadata(detail)
            }
            _ => false,
        }
    }

    /// Triggers bounded on-demand metadata enrichment for an `Artist`, `Album`, `Paper`, `Article`,
    /// or `Book` and returns the refreshed [`EntryDetailView`].
    pub async fn enrich_entry_now(&self, id: &str) -> Result<EntryDetailView, AppError> {
        self.enrich_entry_with_options(id, false).await
    }

    /// Triggers an explicit user-initiated metadata refresh (bypassing the 60s auto-enrichment
    /// cooldown and allowing blank/placeholder fields to be populated even on previously edited
    /// entries).
    pub async fn refresh_entry_metadata_now(&self, id: &str) -> Result<EntryDetailView, AppError> {
        self.enrich_entry_with_options(id, true).await
    }

    /// Lazily extracts reflowed HTML + `MathML` for a paper with a cached local PDF (preferring
    /// official arXiv HTML5 when an arXiv ID is present), persisting it if `entry_content` has no
    /// body HTML yet.
    ///
    /// Bounded by the enricher concurrency semaphore and a per-entry cooldown cache (including
    /// negative/empty results for image-only scanned PDFs) so repeated opens cannot stampede.
    pub async fn ensure_paper_reader_html(
        &self,
        entry_id: &str,
        arxiv_id: Option<&str>,
        strip_title: Option<&str>,
    ) -> Option<String> {
        let enricher = &self.service.artist_enricher;
        let attempt_key = format!("pdf-reflow|{entry_id}");
        let _permit =
            enricher.try_reserve_slot(attempt_key, Instant::now(), LAZY_PDF_REFLOW_COOLDOWN)?;
        let client_opt = enricher.active_doc_http_client();
        let extracted = tokio::time::timeout(
            Duration::from_secs(15),
            extract_paper_reader_html(self.service, entry_id, arxiv_id, strip_title, client_opt),
        )
        .await
        .ok()
        .flatten()?;
        let _ = self
            .service
            .db
            .items()
            .save_extracted_content_html_if_empty(entry_id, &extracted)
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
            .catalog()
            .get_entry_detail(id)
            .await?
            .ok_or_else(|| AppError::not_found("Entry not found"))?;

        let enricher = &self.service.artist_enricher;
        let client_opt = enricher.active_http_client();

        match detail.entry.kind {
            EntryKind::Artist if should_attempt_enrichment(&detail) => {
                if let Some(client) = client_opt {
                    let attempt_key = format!("on-demand|artist|{}", detail.entry.id);
                    let ttl =
                        if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
                    if let Some(_permit) =
                        enricher.try_reserve_slot(attempt_key, Instant::now(), ttl)
                    {
                        let artist_id = detail.entry.id.clone();
                        let timed = tokio::time::timeout(
                            Duration::from_secs(10),
                            enrich_artist_detail_with_fetcher(self.service, &mut detail, client),
                        )
                        .await;
                        if timed.is_err()
                            && let Ok(Some(refreshed)) =
                                self.service.catalog().get_entry_detail(&artist_id).await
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
                if let Some(client) = client_opt {
                    let attempt_key = format!("on-demand|album|{}", detail.entry.id);
                    let ttl =
                        if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
                    if let Some(_permit) =
                        enricher.try_reserve_slot(attempt_key, Instant::now(), ttl)
                    {
                        let _ = tokio::time::timeout(
                            Duration::from_secs(6),
                            enrich_album_detail_with_fetcher(
                                self.service,
                                &mut detail,
                                client,
                                force_refresh,
                            ),
                        )
                        .await;
                    }
                }
            }
            EntryKind::Paper | EntryKind::Article | EntryKind::Book => {
                if force_refresh {
                    enricher.clear_attempt_key(&format!("pdf-reflow|{}", detail.entry.id));
                }
                let doc_client_opt = enricher.active_doc_http_client();
                let attempt_key = format!("on-demand|document|{}", detail.entry.id);
                let ttl = if force_refresh { Duration::ZERO } else { ON_DEMAND_ENRICH_COOLDOWN };
                if let Some(_permit) = enricher.try_reserve_slot(attempt_key, Instant::now(), ttl) {
                    let _ = tokio::time::timeout(
                        Duration::from_secs(20),
                        enrich_document_detail_with_fetcher(
                            self.service,
                            &mut detail,
                            doc_client_opt,
                            force_refresh,
                        ),
                    )
                    .await;
                }
            }
            _ => {}
        }

        Ok(detail)
    }
}

const MAX_ARTIST_CHILD_ALBUM_FALLBACK_FETCHES: usize = 12;
const ARTIST_CHILD_FALLBACK_BUDGET: Duration = Duration::from_secs(5);

#[allow(clippy::too_many_lines)]
pub async fn enrich_artist_detail_with_fetcher<M>(
    service: &RocheService,
    detail: &mut EntryDetailView,
    fetcher: &M,
) where
    M: ArtistMetadataFetcher,
{
    if !should_attempt_enrichment(detail) {
        return;
    }

    let missing_wiki = detail.entry.identifier("wikipedia").is_none();
    let missing_spotify = detail.entry.identifier("spotify").is_none();
    let missing_thumb =
        detail.entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none();
    let missing_summary = detail.entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
    let missing_discog = detail.entry.metadata.get("discography").is_none();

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
    let wiki_fut = async {
        if missing_wiki || missing_thumb || missing_summary {
            wikipedia::resolve_wikipedia_artist_bundle(detail, fetcher).await
        } else {
            (None, None)
        }
    };
    let discog_fut = async {
        if missing_discog {
            itunes::resolve_itunes_artist_discography(&detail.entry.title, fetcher).await
        } else {
            Vec::new()
        }
    };

    let (spotify_uri, (wiki_slug, wiki_summary), discog) =
        tokio::join!(spotify_fut, wiki_fut, discog_fut);

    let mut new_identifiers = Vec::new();
    if let Some(slug) = wiki_slug {
        new_identifiers.push(EntryIdentifier { scheme: "wikipedia".to_owned(), value: slug });
    }
    if let Some(uri) = spotify_uri {
        new_identifiers.push(EntryIdentifier { scheme: "spotify".to_owned(), value: uri });
    }
    let new_thumb =
        wiki_summary.as_ref().and_then(|s| s.thumbnail_url.clone()).filter(|_| missing_thumb);
    let new_extract = wiki_summary.and_then(|s| s.extract).filter(|_| missing_summary);
    let new_metadata = if discog.is_empty() {
        None
    } else {
        let mut merged = match &detail.entry.metadata {
            Value::Object(map) => map.clone(),
            _ => serde_json::Map::new(),
        };
        merged
            .insert("discography".to_owned(), Value::Array(itunes::serialize_discography(&discog)));
        Some(Value::Object(merged))
    };

    let entry_id = detail.entry.id.clone();
    let mut updated_any = false;
    if !new_identifiers.is_empty()
        || new_thumb.is_some()
        || new_extract.is_some()
        || new_metadata.is_some()
    {
        let input = UpsertEntryInput {
            id: Some(entry_id.clone()),
            kind: Some(EntryKind::Artist),
            title: detail.entry.title.clone(),
            summary: new_extract,
            thumbnail_url: new_thumb,
            metadata: new_metadata,
            identifiers: new_identifiers,
            ..UpsertEntryInput::default()
        };
        if service.catalog().upsert_entry(&input).await.is_ok() {
            updated_any = true;
        }
    }

    let effective_discog =
        if discog.is_empty() { itunes::extract_artist_discography(&detail.entry) } else { discog };
    if backfill_artist_child_album_artwork(service, detail, &effective_discog, fetcher).await {
        updated_any = true;
    }

    if updated_any && let Ok(Some(refreshed)) = service.catalog().get_entry_detail(&entry_id).await
    {
        *detail = refreshed;
    }
}

async fn backfill_artist_child_album_artwork<M: ArtistMetadataFetcher>(
    service: &RocheService,
    detail: &EntryDetailView,
    discography: &[DiscographyAlbum],
    fetcher: &M,
) -> bool {
    let discog_by_key: HashMap<String, &DiscographyAlbum> = discography
        .iter()
        .filter(|a| a.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_some())
        .map(|a| (normalize_album_match_key(&a.title), a))
        .collect();

    let mut updated_any = false;
    let mut fallback_fetches = 0usize;
    let fallback_deadline = Instant::now() + ARTIST_CHILD_FALLBACK_BUDGET;
    let artist_title = detail.entry.title.trim();

    for child in &detail.children {
        if !album_entry_needs_artwork_backfill(child) {
            continue;
        }
        let match_key = normalize_album_match_key(&child.title);
        if !match_key.is_empty()
            && let Some(matched) = discog_by_key.get(&match_key)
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
            continue;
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
            continue;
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
    let mut updated = false;
    if album.thumbnail_url.is_none() || !new_identifiers.is_empty() {
        let input = UpsertEntryInput {
            id: Some(album.id.clone()),
            kind: Some(EntryKind::Album),
            title: album.title.clone(),
            thumbnail_url: album.thumbnail_url.is_none().then(|| new_thumb.clone()),
            identifiers: new_identifiers,
            ..UpsertEntryInput::default()
        };
        if service.catalog().upsert_entry(&input).await.is_ok() {
            updated = true;
        }
    }
    if album.thumbnail_url.is_some() {
        let patch = UpdateEntryInput {
            thumbnail_url: Some(Some(new_thumb)),
            ..UpdateEntryInput::default()
        };
        if service.catalog().update_entry(&album.id, &patch).await.is_ok() {
            updated = true;
        }
    }
    updated
}

struct AlbumEnrichmentOutcome {
    tracks: Vec<AlbumTrack>,
    thumb: Option<String>,
    discovered_am_id: Option<String>,
}

async fn fetch_album_enrichment_sources<M: ArtistMetadataFetcher>(
    entry: &CatalogEntry,
    fetcher: &M,
    need_tracks: bool,
    need_thumb: bool,
) -> AlbumEnrichmentOutcome {
    let mut tracks = Vec::new();
    let mut thumb: Option<String> = None;
    let mut discovered_am_id: Option<String> = None;

    if let Some(sp_id) = spotify::extract_spotify_album_id(entry)
        && let Ok(url) = Url::parse(&format!("https://open.spotify.com/embed/album/{sp_id}"))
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

    let mut tried_am_id: Option<String> = None;
    if ((need_tracks && tracks.is_empty()) || (need_thumb && thumb.is_none()))
        && let Some(am_id) = itunes::extract_apple_music_album_id(entry)
    {
        tried_am_id = Some(am_id.clone());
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

    if ((need_tracks && tracks.is_empty()) || (need_thumb && thumb.is_none()))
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
            let already_tried = tried_am_id.as_deref() == Some(am_id.as_str());
            if !already_tried
                && ((need_tracks && tracks.is_empty()) || (need_thumb && thumb.is_none()))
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
    M: ArtistMetadataFetcher,
{
    if !has_album_enrichment_source(detail) {
        return;
    }

    let missing_thumb =
        detail.entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none();
    let missing_tracks = itunes::extract_album_tracks(detail).is_empty();
    let need_thumb = missing_thumb || force_refresh;
    let need_tracks = missing_tracks;

    if !need_thumb && !need_tracks {
        return;
    }

    let outcome =
        fetch_album_enrichment_sources(&detail.entry, fetcher, need_tracks, need_thumb).await;

    let persist_tracks = need_tracks && !outcome.tracks.is_empty();
    let persist_thumb =
        outcome.thumb.filter(|u| detail.entry.thumbnail_url.as_deref() != Some(u.as_str()));
    let new_identifiers: Vec<EntryIdentifier> = outcome
        .discovered_am_id
        .into_iter()
        .map(|value| EntryIdentifier { scheme: "apple_music".to_owned(), value })
        .collect();

    if !persist_tracks && persist_thumb.is_none() && new_identifiers.is_empty() {
        return;
    }

    let new_metadata = persist_tracks.then(|| {
        let mut merged_meta = match &detail.entry.metadata {
            Value::Object(map) => map.clone(),
            _ => serde_json::Map::new(),
        };
        merged_meta
            .insert("tracks".to_owned(), Value::Array(serialize_album_tracks(&outcome.tracks)));
        Value::Object(merged_meta)
    });

    let entry_id = detail.entry.id.clone();
    let mut updated_any = false;
    let needs_upsert = new_metadata.is_some()
        || !new_identifiers.is_empty()
        || (persist_thumb.is_some() && detail.entry.thumbnail_url.is_none());
    if needs_upsert {
        let input = UpsertEntryInput {
            id: Some(entry_id.clone()),
            kind: Some(EntryKind::Album),
            title: detail.entry.title.clone(),
            thumbnail_url: detail
                .entry
                .thumbnail_url
                .is_none()
                .then(|| persist_thumb.clone())
                .flatten(),
            metadata: new_metadata,
            identifiers: new_identifiers,
            ..UpsertEntryInput::default()
        };
        if service.catalog().upsert_entry(&input).await.is_ok() {
            updated_any = true;
        }
    }

    if let Some(new_thumb) = persist_thumb
        && detail.entry.thumbnail_url.is_some()
    {
        let patch = UpdateEntryInput {
            thumbnail_url: Some(Some(new_thumb)),
            ..UpdateEntryInput::default()
        };
        if service.catalog().update_entry(&entry_id, &patch).await.is_ok() {
            updated_any = true;
        }
    }

    if updated_any && let Ok(Some(refreshed)) = service.catalog().get_entry_detail(&entry_id).await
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
        && (spotify::extract_spotify_album_id(entry).is_some()
            || itunes::extract_apple_music_album_id(entry).is_some()
            || itunes::has_searchable_album_identity(entry))
}

fn album_entry_needs_artwork_backfill(entry: &CatalogEntry) -> bool {
    entry.kind == EntryKind::Album
        && !entry.title.trim().is_empty()
        && entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none()
}

fn should_attempt_enrichment(detail: &EntryDetailView) -> bool {
    let entry = &detail.entry;
    if entry.kind != EntryKind::Artist {
        return false;
    }
    let clean_title = entry.title.trim();
    if clean_title.is_empty() || clean_title.eq_ignore_ascii_case("various artists") {
        return false;
    }
    let missing_wiki = entry.identifier("wikipedia").is_none();
    let missing_spotify = entry.identifier("spotify").is_none()
        && detail.children.iter().any(|c| spotify::child_spotify_web_url(c).is_some());
    let missing_thumb =
        entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none();
    let missing_summary = entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
    let missing_discog = entry.metadata.get("discography").is_none();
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
    let missing_thumb =
        detail.entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none();
    let missing_tracks = itunes::extract_album_tracks(detail).is_empty();
    missing_thumb || missing_tracks
}

pub(super) fn normalize_artist_tokens(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_space = true;
    for ch in raw.chars().flat_map(char::to_lowercase) {
        if ch.is_alphanumeric() {
            out.push(ch);
            prev_space = false;
        } else if !prev_space && !matches!(ch, '\'' | '\u{2019}') {
            out.push(' ');
            prev_space = true;
        }
    }
    out.trim().to_owned()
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

/// Decodes standard XML/HTML character and numeric entity references using `quick_xml`,
/// preserving unknown or malformed `&...` sequences verbatim without panicking on multibyte UTF-8.
#[cfg(test)]
#[must_use]
pub fn decode_html_entities(raw: &str) -> String {
    if !raw.contains('&') {
        return raw.to_owned();
    }
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(amp_idx) = rest.find('&') {
        out.push_str(&rest[..amp_idx]);
        let after_amp = &rest[amp_idx + 1..];
        if let Some(semi_idx) = after_amp.find(';').filter(|&i| i <= 12) {
            let candidate = &rest[amp_idx..=amp_idx + 1 + semi_idx];
            if let Ok(decoded) = quick_xml::escape::unescape_with(candidate, |ent| {
                quick_xml::escape::resolve_xml_entity(ent)
                    .or_else(|| (ent == "nbsp").then_some(" "))
            }) {
                out.push_str(&decoded);
                rest = &after_amp[semi_idx + 1..];
                continue;
            }
        }
        out.push('&');
        rest = after_amp;
    }
    out.push_str(rest);
    out
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::{collections::HashMap, future::Future, pin::Pin};

    use super::*;
    use crate::{config::Config, db::Db};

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

    impl ArtistMetadataFetcher for MapTextFetcher {
        fn fetch_text<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Option<String>> + Send + 'a>> {
            let found = self.responses.get(url.as_str()).cloned();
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

        let default_test_enricher = ArtistEnricher::default_for_runtime();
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

        let mut detail = service.catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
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

        let mut detail = service.catalog().get_entry_detail(&album.id).await.unwrap().unwrap();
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
        let mut detail = service.catalog().get_entry_detail(&localized.id).await.unwrap().unwrap();
        assert!(should_attempt_album_enrichment(&detail));
        enrich_album_detail_with_fetcher(&service, &mut detail, &fetcher, false).await;
        assert_eq!(
            detail.entry.thumbnail_url.as_deref(),
            Some("https://i.scdn.co/image/legacy-640")
        );

        // Legacy iTunes URL with `/id...` segment extracts numeric Apple Music ID.
        let legacy_am = service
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
                "https://itunes.apple.com/search?term=Miles+Davis&entity=album&attribute=artistTerm&limit=50",
                discog_json,
            ),
            ("https://open.spotify.com/embed/album/1weenld61qoidwYuZ1GESA", spotify_embed),
        ]);

        let mut detail = service.catalog().get_entry_detail(&artist.id).await.unwrap().unwrap();
        assert!(should_attempt_enrichment(&detail));
        enrich_artist_detail_with_fetcher(&service, &mut detail, &fetcher).await;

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
}
