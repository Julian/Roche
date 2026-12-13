mod document;
mod itunes;
pub mod musicbrainz;
mod spotify;
mod wikipedia;

use std::{
    collections::HashMap,
    sync::Arc,
    time::{Duration, Instant},
};

use moka::{
    ops::compute::{CompResult, Op},
    sync::Cache,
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
    infer_album_release_type, normalize_album_match_key,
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
use crate::{
    content::{SafeHttpClient, TextFetcher},
    db::{CatalogEntry, EntryDetailView, EntryIdentifier, UpdateEntryInput, UpsertEntryInput},
    domain::EntryKind,
    util::url_guard::sanitize_public_http_href,
};

const MAX_SUMMARY_CHARS: usize = 600;
const MAX_ENRICH_ATTEMPT_CACHE: usize = 4_096;
pub const MAX_CONCURRENT_ENRICH_TASKS: usize = 4;
const ON_DEMAND_ENRICH_COOLDOWN: Duration = Duration::from_secs(60);
const LAZY_PDF_REFLOW_COOLDOWN: Duration = Duration::from_secs(300);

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
            http_client: Some(base_client.with_timeout(Duration::from_millis(2_500))),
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

    #[cfg(test)]
    #[must_use]
    pub fn default_for_runtime() -> Self {
        Self::disabled()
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
            EntryKind::Artist => has_artist_enrichment_source(detail),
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
                    if let Some(_permit) =
                        enricher.try_reserve_slot(attempt_key, Instant::now(), ttl)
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
    let missing_thumb =
        detail.entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none();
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
    let wiki_fut = async {
        if missing_wiki || missing_thumb || missing_summary || (force_refresh && missing_subtitle) {
            wikipedia::resolve_wikipedia_artist_bundle(detail, fetcher).await
        } else {
            (None, None)
        }
    };
    let discog_fut = async {
        if fetch_discog {
            itunes::resolve_itunes_artist_discography(&detail.entry.title, fetcher).await
        } else {
            None
        }
    };

    let (spotify_uri, (wiki_slug, wiki_summary), discog_opt) =
        tokio::join!(spotify_fut, wiki_fut, discog_fut);
    let discog_fetched = discog_opt.is_some();
    let discog_bundle = discog_opt.unwrap_or_default();
    let discog = discog_bundle.albums;

    let mut new_identifiers = Vec::new();
    if let Some(slug) = wiki_slug {
        new_identifiers.push(EntryIdentifier { scheme: "wikipedia".to_owned(), value: slug });
    }
    if let Some(uri) = spotify_uri {
        new_identifiers.push(EntryIdentifier { scheme: "spotify".to_owned(), value: uri });
    }
    let new_thumb =
        wiki_summary.as_ref().and_then(|s| s.thumbnail_url.clone()).filter(|_| missing_thumb);
    let new_subtitle =
        wiki_summary.as_ref().and_then(|s| s.description.clone()).filter(|_| missing_subtitle);
    let new_extract = wiki_summary.and_then(|s| s.extract).filter(|_| missing_summary);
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

    let entry_id = detail.entry.id.clone();
    let mut updated_any = false;
    if !new_identifiers.is_empty() || new_thumb.is_some() || new_extract.is_some() {
        let input = UpsertEntryInput {
            id: Some(entry_id.clone()),
            kind: Some(EntryKind::Artist),
            title: detail.entry.title.clone(),
            summary: new_extract,
            thumbnail_url: new_thumb,
            identifiers: new_identifiers,
            ..UpsertEntryInput::default()
        };
        if service.db().catalog().upsert_entry(&input).await.is_ok() {
            updated_any = true;
        }
    }
    if !meta_patch.is_empty()
        && service
            .db()
            .catalog()
            .replace_entry_metadata_keys(&entry_id, &meta_patch)
            .await
            .unwrap_or(false)
    {
        updated_any = true;
    }

    let effective_discog =
        if discog.is_empty() { itunes::extract_artist_discography(&detail.entry) } else { discog };
    if backfill_artist_child_album_artwork(service, detail, &effective_discog, fetcher).await {
        updated_any = true;
    }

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
        if service.db().catalog().upsert_entry(&input).await.is_ok() {
            updated = true;
        }
    }
    if album.thumbnail_url.is_some() {
        let patch = UpdateEntryInput {
            thumbnail_url: Some(Some(new_thumb)),
            ..UpdateEntryInput::default()
        };
        if service.db().catalog().update_entry(&album.id, &patch).await.is_ok() {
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

async fn fetch_album_enrichment_sources<M: TextFetcher>(
    entry: &crate::db::CatalogEntry,
    fetcher: &M,
    need_tracks: bool,
    need_thumb: bool,
) -> AlbumEnrichmentOutcome {
    let mut tracks: Vec<AlbumTrack> = Vec::new();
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
    M: TextFetcher,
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
        if service.db().catalog().upsert_entry(&input).await.is_ok() {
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
        if service.db().catalog().update_entry(&entry_id, &patch).await.is_ok() {
            updated_any = true;
        }
    }

    if updated_any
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
        && (spotify::extract_spotify_album_id(entry).is_some()
            || itunes::extract_apple_music_album_id(entry).is_some()
            || itunes::has_searchable_album_identity(entry))
}

fn album_entry_needs_artwork_backfill(entry: &CatalogEntry) -> bool {
    entry.kind == EntryKind::Album
        && !entry.title.trim().is_empty()
        && entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none()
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
    let missing_thumb =
        entry.thumbnail_url.as_deref().and_then(sanitize_public_http_href).is_none();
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
}
