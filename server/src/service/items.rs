use std::time::Duration;

use roche_core::found_in::FoundInSource;
use serde::Serialize;
use url::Url;

use super::{
    ActiveRefreshGuard, AppError, ArticleSnapshotError, RocheService,
    enrich::{
        HtmlEnrichPolicy, SavedItemBackgroundEnrichSpec, classify_snapshot_error_for_entry,
        enrich_saved_item_in_background, extract_cached_pdf_reader_html, has_cached_pdf_for_item,
    },
};
use crate::{
    content::{
        classify_url, document::fetch_arxiv_html5_snapshot, extract_reflowed_pdf_html,
        is_valid_pdf_bytes, resolve_pdf_url,
    },
    db::{
        ArchiveBatchOutcome, ConsumptionLogView, Item, ItemFilter, ItemPage, ItemUrlLookupMatch,
        ManualItemInput, Media, SaveManualItemOutcome, Tag, UndoInlineQueueOutcome,
    },
    domain::{
        ArchiveBatchOptions, ArchiveBatchScope, ContentType, EntryKind, ItemStatus,
        MAX_BATCH_DISMISS_OLDER_THAN_DAYS, ProgressSource, ReadAtPatch,
    },
    ingest::FeedFetcher,
    util::{
        clock::now_utc,
        media_urls::{extract_arxiv_id, is_valid_arxiv_id, youtube_thumbnail_url},
        url_guard::{parse_public_url, sanitize_upstream_error, validate_public_url},
    },
};

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct ItemDetail {
    #[serde(flatten)]
    pub item: Item,
    pub tags: Vec<Tag>,
    pub media: Vec<Media>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable, type = "ItemMetadata | null"))]
    pub metadata: Option<serde_json::Value>,
}

pub(super) fn select_saved_item_html_enrich_policy(
    item_url: &Url,
    content_type: ContentType,
    arxiv_id: Option<&str>,
    needs_full_snapshot: bool,
    allow_metadata_only: bool,
) -> HtmlEnrichPolicy {
    let is_youtube_video = content_type == ContentType::Video
        && crate::util::media_urls::extract_youtube_video_id(item_url).is_some();
    if arxiv_id.is_some() {
        HtmlEnrichPolicy::Skip
    } else if needs_full_snapshot {
        HtmlEnrichPolicy::FullSnapshot
    } else if is_youtube_video {
        HtmlEnrichPolicy::VideoMetadata
    } else if allow_metadata_only
        && !matches!(content_type, ContentType::Pdf | ContentType::Epub | ContentType::Audio)
    {
        HtmlEnrichPolicy::MetadataOnly
    } else {
        HtmlEnrichPolicy::Skip
    }
}

#[derive(Debug, Clone)]
pub struct SaveItemOutcome {
    pub detail: ItemDetail,
    pub was_newly_inserted: bool,
}

#[derive(Debug, Clone)]
pub struct ItemUrlLookup {
    pub queueable: bool,
    pub canonical_url: Option<String>,
    pub matched: Option<ItemUrlLookupMatch>,
}

pub struct ItemService<'a> {
    pub(super) service: &'a RocheService,
}

impl ItemService<'_> {
    pub async fn list_page(&self, filter: &ItemFilter) -> Result<ItemPage, AppError> {
        Ok(self.service.db.items().list_filtered_page(filter).await?)
    }

    pub async fn get(&self, id: &str) -> Result<ItemDetail, AppError> {
        let item = self
            .service
            .db
            .items()
            .get(id)
            .await?
            .ok_or_else(|| AppError::not_found("Item not found"))?;
        let tags = self.service.db.tags().list_for_item(id).await?;
        let media = self.service.db.media().list_for_item(id).await?;
        let metadata = self.service.db.items().get_metadata(id).await?;
        Ok(ItemDetail { item, tags, media, metadata })
    }

    pub async fn lookup_by_url(&self, raw_url: &str) -> Result<ItemUrlLookup, AppError> {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() || !roche_core::url_guard::is_syncable_public_url(trimmed) {
            return Ok(ItemUrlLookup { queueable: false, canonical_url: None, matched: None });
        }
        let Ok(parsed) = parse_public_url(trimmed) else {
            return Ok(ItemUrlLookup { queueable: false, canonical_url: None, matched: None });
        };
        let canonical_parsed =
            roche_core::media_urls::canonical_youtube_watch_url(&parsed).unwrap_or(parsed);
        let canonical_url = roche_core::identity::canonicalize_sync_url(canonical_parsed.as_str());
        let url_match_key =
            roche_core::identity::canonicalize_url_match_key(canonical_parsed.as_str());
        let arxiv_id = extract_arxiv_id(canonical_parsed.as_str());
        let matched = self
            .service
            .db
            .items()
            .lookup_by_canonical_url(
                &canonical_url,
                trimmed,
                url_match_key.as_deref(),
                arxiv_id.as_deref(),
            )
            .await?;
        Ok(ItemUrlLookup { queueable: true, canonical_url: Some(canonical_url), matched })
    }

    pub async fn attach_found_in(
        &self,
        id: &str,
        found_in: &FoundInSource,
        add_to_queue: bool,
    ) -> Result<(ItemDetail, bool, Vec<FoundInSource>), AppError> {
        if found_in.normalized().is_none() {
            return Err(AppError::bad_request(
                "Invalid found_in provenance: requires a non-blank title and an entry_id or valid public HTTP(S) URL",
            ));
        }
        let Some(outcome) =
            self.service.db.items().attach_found_in(id, found_in, add_to_queue).await?
        else {
            return Err(AppError::not_found("Item not found"));
        };
        let canon_id = outcome.item.id.clone();
        let tags = self.service.db.tags().list_for_item(&canon_id).await?;
        let media = self.service.db.media().list_for_item(&canon_id).await?;
        let metadata = self.service.db.items().get_metadata(&canon_id).await?;
        Ok((
            ItemDetail { item: outcome.item, tags, media, metadata },
            outcome.in_queue,
            outcome.found_in,
        ))
    }

    /// Convenience wrapper for tests calling [`Self::fetch_full_content_with_options`] with default
    /// flags.
    #[cfg(test)]
    pub async fn fetch_full_content(&self, id: &str) -> Result<ItemDetail, AppError> {
        self.fetch_full_content_with_options(id, false, false).await
    }

    async fn resolve_effective_arxiv_id(
        &self,
        detail: &ItemDetail,
        parsed: Option<&Url>,
    ) -> Option<String> {
        if let Some(aid) =
            parsed.and_then(|u| extract_arxiv_id(u.as_str())).filter(|aid| is_valid_arxiv_id(aid))
        {
            return Some(aid);
        }
        if matches!(detail.item.content_type, ContentType::Paper | ContentType::Pdf)
            || detail.item.entry_kind == EntryKind::Paper
        {
            return self
                .service
                .db
                .catalog()
                .get_entry_detail(&detail.item.id)
                .await
                .ok()
                .flatten()
                .and_then(|d| {
                    d.entry
                        .identifier("arxiv")
                        .and_then(extract_arxiv_id)
                        .filter(|aid| is_valid_arxiv_id(aid))
                });
        }
        None
    }

    /// Fetches and extracts full article content for `id`, resetting teaser scroll progress
    /// (and, when `undo_auto_finish` is `true`, reversing a recent un-noted teaser auto-finish so
    /// the user can read and finish the real article). State changes only run after full-article
    /// extraction succeeds.
    pub async fn fetch_full_content_with_options(
        &self,
        id: &str,
        undo_auto_finish: bool,
        requeue_non_feed: bool,
    ) -> Result<ItemDetail, AppError> {
        let detail = self.get(id).await?;
        let parsed = parse_public_url(detail.item.url.as_str()).ok();

        if let Some(aid) = self.resolve_effective_arxiv_id(&detail, parsed.as_ref()).await {
            let has_local_pdf = has_cached_pdf_for_item(self.service, &detail.item.id).await;
            let (paper_html, doc_meta) = self
                .fetch_arxiv_paper_reader_html(&detail.item, parsed.as_ref(), &aid, has_local_pdf)
                .await?;
            self.service
                .db
                .items()
                .save_fetched_article_content(&detail.item.id, &paper_html, &doc_meta, None)
                .await?;
            self.service
                .artist_enricher
                .clear_attempt_key(&format!("pdf-reflow|{}", detail.item.id));
            self.reset_teaser_progress_after_full_fetch(
                &detail.item.id,
                undo_auto_finish,
                requeue_non_feed,
            )
            .await?;
            return self.get(id).await;
        }

        match detail.item.content_type {
            ContentType::Article | ContentType::Paper => {}
            ContentType::Video | ContentType::Audio | ContentType::Pdf | ContentType::Epub => {
                return Err(AppError::bad_request(
                    "Full article extraction is only supported for web articles",
                ));
            }
        }

        let parsed = parse_public_url(detail.item.url.as_str())
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid article URL: {e}")))?;

        match classify_url(&parsed) {
            ContentType::Pdf => {
                return Err(AppError::bad_request(
                    "This link points to a PDF rather than a web article",
                ));
            }
            ContentType::Epub => {
                return Err(AppError::bad_request(
                    "This link points to an EPUB rather than a web article",
                ));
            }
            _ => {}
        }

        let snap = match self.service.fetch_and_extract_article_snapshot(&parsed).await {
            Ok(snap) => snap,
            Err(err) => {
                if let Some(fetch_err) = classify_snapshot_error_for_entry(&err, now_utc()) {
                    let _ = self
                        .service
                        .db
                        .items()
                        .record_fetch_error(&detail.item.id, &fetch_err)
                        .await;
                }
                return Err(Self::map_article_snapshot_error(err));
            }
        };

        let doc_meta = roche_core::document_meta::ExtractedDocumentMetadata {
            title: snap.title,
            authors: snap.authors,
            published_at: snap.published_at,
            release_year: snap.release_year,
            summary: snap.summary,
            doi: snap.doi,
            arxiv_id: None,
            isbn: snap.isbn,
        };
        self.service
            .db
            .items()
            .save_fetched_article_content(
                &detail.item.id,
                &snap.content_html,
                &doc_meta,
                snap.thumbnail_url.as_deref(),
            )
            .await?;
        self.reset_teaser_progress_after_full_fetch(
            &detail.item.id,
            undo_auto_finish,
            requeue_non_feed,
        )
        .await?;

        self.get(id).await
    }

    async fn fetch_arxiv_paper_reader_html(
        &self,
        item: &Item,
        parsed_url: Option<&Url>,
        arxiv_id: &str,
        has_local_pdf: bool,
    ) -> Result<(String, roche_core::document_meta::ExtractedDocumentMetadata), AppError> {
        let empty_meta = roche_core::document_meta::ExtractedDocumentMetadata::default();
        if self.service.fetcher.is_offline() {
            if has_local_pdf
                && let Some(cached_reflow) =
                    extract_cached_pdf_reader_html(self.service, &item.id, Some(&item.title)).await
                && !cached_reflow.trim().is_empty()
            {
                return Ok((cached_reflow, empty_meta));
            }
            return Err(AppError::bad_gateway(
                "Offline mode is enabled; cannot fetch paper from arXiv",
            ));
        }

        if let Some(snap) = fetch_arxiv_html5_snapshot(arxiv_id, &self.service.fetcher).await
            && !snap.content_html.trim().is_empty()
        {
            let doc_meta = roche_core::document_meta::ExtractedDocumentMetadata {
                title: snap.title,
                authors: snap.authors,
                published_at: snap.published_at,
                release_year: snap.release_year,
                summary: snap.summary,
                doi: snap.doi,
                arxiv_id: Some(arxiv_id.to_owned()),
                isbn: snap.isbn,
            };
            return Ok((snap.content_html, doc_meta));
        }

        if has_local_pdf {
            if let Some(cached_reflow) =
                extract_cached_pdf_reader_html(self.service, &item.id, Some(&item.title)).await
                && !cached_reflow.trim().is_empty()
            {
                return Ok((cached_reflow, empty_meta));
            }
            return Err(AppError::bad_gateway(
                "Official arXiv HTML and PDF reflow are not available for this paper",
            ));
        }

        let pdf_url = parsed_url
            .and_then(resolve_pdf_url)
            .or_else(|| Url::parse(&format!("https://arxiv.org/pdf/{arxiv_id}.pdf")).ok())
            .ok_or_else(|| AppError::bad_gateway("Could not resolve arXiv PDF URL"))?;
        validate_public_url(&pdf_url)
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid PDF URL: {e}")))?;

        let bytes = {
            let _permit = self.service.download_semaphore.acquire().await.ok();
            tokio::time::timeout(Duration::from_secs(12), self.service.fetcher.fetch_pdf(&pdf_url))
                .await
                .ok()
                .and_then(Result::ok)
                .flatten()
        };
        if let Some(bytes) = bytes
            && is_valid_pdf_bytes(&bytes)
        {
            let saved_path = self
                .service
                .media_store
                .store_pdf_with_db(&self.service.db, &item.id, &bytes, false)
                .await
                .ok()
                .map(|(_, path)| path);
            if let Some(reflowed) =
                extract_reflowed_pdf_html(saved_path.as_deref(), Some(bytes), Some(&item.title))
                    .await
                && !reflowed.trim().is_empty()
            {
                return Ok((reflowed, empty_meta));
            }
        }
        Err(AppError::bad_gateway(
            "Official arXiv HTML and PDF reflow are not available for this paper",
        ))
    }

    fn map_article_snapshot_error(err: ArticleSnapshotError) -> AppError {
        match err {
            ArticleSnapshotError::Pdf => {
                AppError::bad_request("This link points to a PDF rather than a web article")
            }
            ArticleSnapshotError::Binary => AppError::bad_request(
                "This link points to a binary file or PDF rather than a web article",
            ),
            ArticleSnapshotError::Unextractable => AppError::bad_gateway(
                "Could not extract readable article content from the original page",
            ),
            ArticleSnapshotError::Timeout => {
                AppError::bad_gateway("Timed out fetching original article")
            }
            ArticleSnapshotError::BotChallenge { provider, .. } => {
                let safe_msg =
                    roche_core::fetch_error::format_bot_challenge_message(provider.as_deref());
                AppError::bad_gateway(format!("Failed to fetch original article: {safe_msg}"))
            }
            ArticleSnapshotError::FetchFailed(e) => {
                let safe_msg = sanitize_upstream_error(&e);
                AppError::bad_gateway(format!("Failed to fetch original article: {safe_msg}"))
            }
        }
    }

    async fn reset_teaser_progress_after_full_fetch(
        &self,
        item_id: &str,
        undo_auto_finish: bool,
        requeue_non_feed: bool,
    ) -> Result<(), AppError> {
        if undo_auto_finish
            && self
                .service
                .db
                .items()
                .undo_recent_auto_finish_for_reader_item(
                    item_id,
                    requeue_non_feed,
                    jiff::SignedDuration::from_mins(15),
                )
                .await?
        {
            return Ok(());
        }
        if let Some(latest) = self.service.db.items().get(item_id).await?
            && !latest.is_finished
            && latest.status == ItemStatus::Unread
            && latest.read_progress > 0.0
        {
            self.service
                .db
                .items()
                .update_with_source(
                    item_id,
                    None,
                    None,
                    Some(0.0),
                    ReadAtPatch::Unchanged,
                    Some(ProgressSource::Reader),
                )
                .await?;
        }
        Ok(())
    }

    pub async fn save(
        &self,
        url: &Url,
        title: Option<&str>,
        tags: &[String],
        found_in: Option<&FoundInSource>,
    ) -> Result<SaveItemOutcome, AppError> {
        validate_public_url(url)
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid item URL: {e}")))?;

        let raw_url_str = url.as_str();
        let canonical_url =
            roche_core::media_urls::canonical_youtube_watch_url(url).unwrap_or_else(|| url.clone());
        let arxiv_id = extract_arxiv_id(canonical_url.as_str());
        let content_type =
            if arxiv_id.is_some() { ContentType::Paper } else { classify_url(&canonical_url) };
        let explicit_title = title.map(str::trim).filter(|t| !t.is_empty());
        let has_explicit_title = explicit_title.is_some_and(|t| {
            !roche_core::document_meta::is_placeholder_entry_title(t, Some(canonical_url.as_str()))
                && !roche_core::document_meta::is_placeholder_entry_title(t, Some(raw_url_str))
        });
        let initial_title = explicit_title.unwrap_or_else(|| canonical_url.as_str());
        let yt_thumb_fallback = youtube_thumbnail_url(&canonical_url);
        let audio_url = (content_type == ContentType::Audio).then(|| canonical_url.as_str());

        let SaveManualItemOutcome { item, was_newly_inserted, .. } = self
            .service
            .db
            .items()
            .save_manual_input_with_outcome(&ManualItemInput {
                url: &canonical_url,
                title: initial_title,
                summary: None,
                content_html: None,
                thumbnail_url: yt_thumb_fallback.as_deref(),
                audio_url,
                duration: None,
                content_type,
                tags,
                found_in,
            })
            .await?;

        let service_clone = self.service.clone();
        let item_id = item.id.clone();
        let item_url = canonical_url;
        let refresh_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);

        self.service.spawn_background(async move {
            let _guard = refresh_guard;
            Self::enrich_and_ingest_saved_item(
                &service_clone,
                &item_id,
                &item_url,
                content_type,
                arxiv_id.as_deref(),
                has_explicit_title,
            )
            .await;
        });

        let detail = self.get(&item.id).await?;
        Ok(SaveItemOutcome { detail, was_newly_inserted })
    }

    pub async fn undo_inline_queue(
        &self,
        id: &str,
        was_newly_inserted: bool,
    ) -> Result<UndoInlineQueueOutcome, AppError> {
        let Some(outcome) =
            self.service.db.items().undo_inline_queue(id, was_newly_inserted).await?
        else {
            return Err(AppError::not_found("Item not found"));
        };
        if outcome.deleted_entry
            && let Ok(media_list) =
                self.service.db.media().list_for_item(&outcome.resolved_id).await
            && !media_list.is_empty()
        {
            let _ = super::media::unlink_and_delete_media_rows(
                &self.service.db,
                &self.service.media_store,
                media_list,
            )
            .await;
        }
        Ok(outcome)
    }

    async fn enrich_and_ingest_saved_item(
        service: &RocheService,
        item_id: &str,
        item_url: &Url,
        content_type: ContentType,
        arxiv_id: Option<&str>,
        has_explicit_title: bool,
    ) {
        let html_policy = select_saved_item_html_enrich_policy(
            item_url,
            content_type,
            arxiv_id,
            content_type == ContentType::Article,
            !has_explicit_title,
        );

        enrich_saved_item_in_background(
            service,
            SavedItemBackgroundEnrichSpec {
                item_id,
                item_url,
                content_type,
                arxiv_id,
                html_policy,
                lookup_doi_via_enricher: true,
                run_media_ingest: true,
            },
        )
        .await;
    }

    #[cfg(test)]
    pub async fn update_with_source(
        &self,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        progress_source: Option<ProgressSource>,
    ) -> Result<ItemDetail, AppError> {
        self.update_with_source_and_epub_position(
            id,
            status,
            is_favorite,
            read_progress,
            progress_source,
            None,
        )
        .await
    }

    pub async fn update_with_source_and_epub_position(
        &self,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        progress_source: Option<ProgressSource>,
        epub_position: Option<&roche_core::crdt::EpubReadingPosition>,
    ) -> Result<ItemDetail, AppError> {
        if let Some(p) = read_progress
            && (!p.is_finite() || !(0.0..=1.0).contains(&p))
        {
            return Err(AppError::bad_request("read_progress must be between 0.0 and 1.0"));
        }
        let validated_pos = match epub_position {
            Some(pos) => {
                if !pos.chapter_progress.is_finite() || !(0.0..=1.0).contains(&pos.chapter_progress)
                {
                    return Err(AppError::bad_request(
                        "epub_position.chapter_progress must be between 0.0 and 1.0",
                    ));
                }
                Some(pos.sanitized().ok_or_else(|| {
                    AppError::bad_request(
                        "epub_position must have a valid spine_index and finite chapter_progress in 0.0..=1.0",
                    )
                })?)
            }
            None => None,
        };
        if !self
            .service
            .db
            .items()
            .update_with_source_and_epub_position(
                id,
                status,
                is_favorite,
                read_progress,
                ReadAtPatch::Unchanged,
                progress_source,
                validated_pos.as_ref(),
            )
            .await?
        {
            return Err(AppError::not_found("Item not found"));
        }
        self.get(id).await
    }

    /// Atomically archives/completes a reader item (`read_progress = 1.0`, `read_at = now`)
    /// and logs a `'consumed'` diary entry in a single transaction.
    pub async fn finish_reader_item(
        &self,
        id: &str,
        notes: Option<&str>,
    ) -> Result<ConsumptionLogView, AppError> {
        let Some(logged) = self.service.db.items().finish_reader_item(id, notes).await? else {
            return Err(AppError::not_found("Item not found"));
        };
        Ok(logged)
    }

    /// Atomically unfinishes a reader item with explicit control over whether non-feed items are
    /// re-added to `Want to Read` (`requeue_non_feed = false` preserves Queue state for promoted
    /// board stories).
    pub async fn unfinish_reader_item_with_options(
        &self,
        id: &str,
        requeue_non_feed: bool,
    ) -> Result<(), AppError> {
        if !self.service.db.items().unfinish_reader_item_with_options(id, requeue_non_feed).await? {
            return Err(AppError::not_found("Item not found"));
        }
        Ok(())
    }

    /// Strictly dismisses an item without logging `'consumed'` (deleting any existing `'consumed'`
    /// logs if the item was previously Finished).
    pub async fn dismiss(&self, id: &str) -> Result<ItemDetail, AppError> {
        if !self.service.db.items().dismiss(id).await? {
            return Err(AppError::not_found("Item not found"));
        }
        self.get(id).await
    }

    pub async fn archive_batch(
        &self,
        item_ids: &[String],
        feed_id: Option<&str>,
        all_unread: bool,
        options: ArchiveBatchOptions,
    ) -> Result<ArchiveBatchOutcome, AppError> {
        let Some(scope) = ArchiveBatchScope::from_request(item_ids, feed_id, all_unread) else {
            return Err(AppError::bad_request(
                "Specify non-empty item_ids, feed_id, or all_unread: true",
            ));
        };
        if let Some(days) = options.older_than_days
            && !(1..=MAX_BATCH_DISMISS_OLDER_THAN_DAYS).contains(&days)
        {
            return Err(AppError::bad_request(format!(
                "older_than_days must be between 1 and {MAX_BATCH_DISMISS_OLDER_THAN_DAYS}"
            )));
        }
        if let Some(fid) = scope.feed_id() {
            let _ = self.service.feeds().get(fid).await?;
        }
        Ok(self.service.db.items().archive_batch(&scope, options).await?)
    }

    pub async fn restore_batch(&self, item_ids: &[String]) -> Result<u64, AppError> {
        if item_ids.iter().all(|s| s.trim().is_empty()) {
            return Err(AppError::bad_request("Specify non-empty item_ids"));
        }
        Ok(self.service.db.items().restore_batch(item_ids).await?)
    }

    pub async fn unarchive(&self, id: &str) -> Result<ItemDetail, AppError> {
        if !self.service.db.items().unarchive(id).await? {
            return Err(AppError::not_found("Item not found"));
        }
        self.get(id).await
    }

    async fn ensure_item_exists(&self, item_id: &str) -> Result<(), AppError> {
        let existing = self.service.db.items().existing_ids(&[item_id.to_owned()]).await?;
        if !existing.contains(item_id) {
            return Err(AppError::not_found("Item not found"));
        }
        Ok(())
    }

    pub async fn add_tag(
        &self,
        item_id: &str,
        tag_id: Option<&str>,
        name: Option<&str>,
    ) -> Result<ItemDetail, AppError> {
        self.ensure_item_exists(item_id).await?;

        if let Some(tid) = tag_id {
            let tag = self
                .service
                .db
                .tags()
                .get(tid)
                .await?
                .ok_or_else(|| AppError::not_found("Tag not found"))?;
            self.service.db.tags().add_to_item(item_id, &tag.id).await?;
        } else if let Some(name) = name {
            let trimmed = name.trim();
            if trimmed.is_empty() {
                return Err(AppError::bad_request("Tag name cannot be empty"));
            }
            self.service.db.tags().add_named_to_item(item_id, trimmed).await?;
        } else {
            return Err(AppError::bad_request("Either tag_id or name must be provided"));
        }

        self.get(item_id).await
    }

    pub async fn remove_tag(&self, item_id: &str, tag_id: &str) -> Result<(), AppError> {
        self.ensure_item_exists(item_id).await?;
        let _ = self.service.db.tags().remove_from_item(item_id, tag_id).await?;
        Ok(())
    }

    pub async fn list_media(&self, item_id: &str) -> Result<Vec<Media>, AppError> {
        self.ensure_item_exists(item_id).await?;
        Ok(self.service.db.media().list_for_item(item_id).await?)
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use std::collections::HashMap;

    use super::*;
    use crate::{config::Config, db::Db, ingest::FeedFetcher};

    struct DummyItemFetcher;

    impl FeedFetcher for DummyItemFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Ok(String::new()))
        }
    }

    struct MapItemFetcher(HashMap<String, String>);

    impl FeedFetcher for MapItemFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let res = self
                .0
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
            std::future::ready(res)
        }
    }

    #[tokio::test]
    async fn test_finish_reader_item_atomically_archives_and_logs_consumption() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), DummyItemFetcher, Config::default());
        let url = Url::parse("https://example.com/finish-atomically").unwrap();
        let (saved, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &url,
                title: "Finish Atomically",
                summary: None,
                content_html: Some("<p>body</p>"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
                found_in: None,
            })
            .await
            .unwrap();

        let logged =
            service.items().finish_reader_item(&saved.id, Some("Great read")).await.unwrap();
        assert_eq!(logged.entry.id, saved.id);
        assert_eq!(logged.notes.as_deref(), Some("Great read"));

        let updated = service.items().get(&saved.id).await.unwrap();
        assert_eq!(updated.item.status, ItemStatus::Archived);
        assert!((updated.item.read_progress - 1.0).abs() < f64::EPSILON);

        let missing_err = service.items().finish_reader_item("no-such-id", None).await.unwrap_err();
        assert!(matches!(missing_err, AppError::NotFound(_)));
    }

    #[tokio::test]
    async fn test_log_entry_and_resolve_rank_target_handles_reader_and_catalog_entries() {
        use crate::{
            db::UpsertEntryInput,
            domain::{ConsumptionStatus, EntryKind},
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), DummyItemFetcher, Config::default());

        // Seed two reader articles so finishing the second becomes eligible for ranking.
        let mut art_ids = Vec::new();
        for (idx, title) in ["Reader One", "Reader Two"].into_iter().enumerate() {
            let url = Url::parse(&format!("https://example.com/read-{idx}")).unwrap();
            let (saved, _) = db
                .items()
                .save_manual_input_with_tags(&ManualItemInput {
                    url: &url,
                    title,
                    summary: None,
                    content_html: Some("<p>body</p>"),
                    thumbnail_url: None,
                    audio_url: None,
                    duration: None,
                    content_type: ContentType::Article,
                    tags: &[],
                    found_in: None,
                })
                .await
                .unwrap();
            art_ids.push(saved.id);
        }

        // Reader-item branch: Consumed with rank_after=false finishes & archives without rank slug.
        let (log1, slug1) = service
            .log_entry_and_resolve_rank_target(
                &art_ids[0],
                ConsumptionStatus::Consumed,
                Some("first"),
                false,
            )
            .await
            .unwrap();
        assert_eq!(log1.entry.id, art_ids[0]);
        assert_eq!(slug1, None);
        assert_eq!(
            service.items().get(&art_ids[0]).await.unwrap().item.status,
            ItemStatus::Archived
        );

        // Reader-item branch: Consumed with rank_after=true finishes & returns `articles`.
        let (log2, slug2) = service
            .log_entry_and_resolve_rank_target(&art_ids[1], ConsumptionStatus::Consumed, None, true)
            .await
            .unwrap();
        assert_eq!(log2.entry.id, art_ids[1]);
        assert_eq!(slug2.as_deref(), Some("articles"));
        assert_eq!(
            service.items().get(&art_ids[1]).await.unwrap().item.status,
            ItemStatus::Archived
        );

        // Catalog-only branch (no reader item): Started never triggers rank_slug; Consumed with
        // >= 2 movies resolves `movies` only when `rank_after=true`.
        let m1 = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Stalker".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let m2 = service
            .db()
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Solaris".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let (_, started_slug) = service
            .log_entry_and_resolve_rank_target(&m1.id, ConsumptionStatus::Started, None, true)
            .await
            .unwrap();
        assert_eq!(started_slug, None);

        let (_, m1_no_rank) = service
            .log_entry_and_resolve_rank_target(&m1.id, ConsumptionStatus::Consumed, None, false)
            .await
            .unwrap();
        assert_eq!(m1_no_rank, None);

        let (_, m2_rank) = service
            .log_entry_and_resolve_rank_target(
                &m2.id,
                ConsumptionStatus::Consumed,
                Some("wow"),
                true,
            )
            .await
            .unwrap();
        assert_eq!(m2_rank.as_deref(), Some("movies"));
    }

    #[tokio::test]
    async fn test_arxiv_save_enrichment_preserves_separate_authors_in_creators_json() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let paper_url = Url::parse("https://arxiv.org/abs/2402.54321").unwrap();
        let api_url = "https://export.arxiv.org/api/query?id_list=2402.54321";
        let arxiv_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>ArXiv Query</title>
          <entry>
            <id>http://arxiv.org/abs/2402.54321v1</id>
            <title>Multi Author Paper</title>
            <summary>Abstract text.</summary>
            <author><name>Alice Smith</name></author>
            <author><name>Bob Jones</name></author>
            <link rel="alternate" type="text/html" href="https://arxiv.org/abs/2402.54321"/>
          </entry>
        </feed>"#;

        let fetcher = MapItemFetcher(HashMap::from([(api_url.to_owned(), arxiv_xml.to_owned())]));
        let service = RocheService::new(db.clone(), fetcher, Config::default());
        let (saved, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &paper_url,
                title: paper_url.as_str(),
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Paper,
                tags: &[],
                found_in: None,
            })
            .await
            .unwrap();

        ItemService::enrich_and_ingest_saved_item(
            &service,
            &saved.id,
            &paper_url,
            ContentType::Paper,
            Some("2402.54321"),
            false,
        )
        .await;

        let creators_json: String =
            sqlx::query_scalar("SELECT creators_json FROM entries WHERE id = ?")
                .bind(&saved.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(creators_json, r#"["Alice Smith","Bob Jones"]"#);

        let item = db.items().get(&saved.id).await.unwrap().unwrap();
        assert_eq!(item.title, "Multi Author Paper");
        assert_eq!(item.author.as_deref(), Some("Alice Smith, Bob Jones"));
    }

    #[tokio::test]
    async fn test_save_single_youtube_video_enriches_lightweight_metadata_and_queues_to_want_videos()
     {
        struct YouTubeWatchFetcher(String);
        impl FeedFetcher for YouTubeWatchFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Ok(String::new()))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let res = if url.as_str() == "https://www.youtube.com/watch?v=dQw4w9WgXcQ" {
                    Some(self.0.clone())
                } else {
                    None
                };
                std::future::ready(Ok(res))
            }
        }

        let watch_html = r#"<!doctype html><html><head>
            <title>Saved Talk - YouTube</title>
            <meta itemprop="duration" content="PT12M05S">
            <meta property="og:image" content="https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg">
            <script>var ytInitialPlayerResponse = {"videoDetails":{
                "title":"Saved Talk",
                "author":"Conference Channel",
                "shortDescription":"Slides at https://example.org/slides\n\nThanks for watching!"
            }};</script>
        </head><body></body></html>"#
            .to_owned();

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service =
            RocheService::new(db.clone(), YouTubeWatchFetcher(watch_html), Config::default());
        let saved_url = Url::parse("https://youtu.be/dQw4w9WgXcQ").unwrap();

        let outcome = service.items().save(&saved_url, None, &[], None).await.unwrap();
        assert!(outcome.was_newly_inserted);
        let detail = outcome.detail;
        assert_eq!(detail.item.url.as_str(), "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assert!(service.shutdown_background_tasks(std::time::Duration::from_secs(5)).await);

        let reloaded = service.items().get(&detail.item.id).await.unwrap();
        assert_eq!(reloaded.item.title, "Saved Talk");
        assert_eq!(reloaded.item.author.as_deref(), Some("Conference Channel"));
        assert_eq!(reloaded.item.duration, Some(725));
        assert_eq!(
            reloaded.item.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
        );
        assert!(
            reloaded
                .item
                .content_html
                .as_deref()
                .unwrap_or("")
                .contains("<a href=\"https://example.org/slides\"")
        );
        assert!(
            reloaded.media.is_empty(),
            "must not auto-download MP4 when auto_download_videos=false"
        );
        assert!(reloaded.item.in_want_to_read);
        assert_eq!(reloaded.item.status, ItemStatus::Unread);

        let want_videos = db.catalog().get_collection_summary("want:videos").await.unwrap();
        assert_eq!(want_videos.member_count, 1);
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_fetch_full_content_replaces_summary_respects_user_edits_and_rejects_media() {
        use std::collections::HashMap;

        struct PageMapFetcher(HashMap<String, String>);
        impl FeedFetcher for PageMapFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Ok(String::new()))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                std::future::ready(Ok(self.0.get(url.as_str()).cloned()))
            }
        }

        let article_url = "https://example.com/essays/full-article";
        let aged_url = "https://example.com/essays/aged-article";
        let board_url_str = "https://example.com/essays/board-article";
        let empty_url = "https://example.com/essays/empty-page";
        let full_article_html = r#"<!doctype html><html><head>
                    <title>Publisher Page Title</title>
                    <meta name="author" content="Ada Lovelace">
                </head><body><article>
                    <p>This is the complete extracted article retrieved from the original website.</p>
                    <p>Second paragraph with real substance beyond the RSS teaser.</p>
                </article></body></html>"#;
        let pages = HashMap::from([
            (article_url.to_owned(), full_article_html.to_owned()),
            (aged_url.to_owned(), full_article_html.to_owned()),
            (board_url_str.to_owned(), full_article_html.to_owned()),
            (empty_url.to_owned(), "<html><body></body></html>".to_owned()),
        ]);

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), PageMapFetcher(pages), Config::default());

        let feed_url = Url::parse("https://example.com/rss.xml").unwrap();
        let feed =
            db.feeds().create(crate::domain::FeedType::Rss, &feed_url, None, None).await.unwrap();
        let batch = crate::db::PollBatch {
            title: Some("Example Blog".to_owned()),
            description: None,
            language: None,
            site_url: None,
            feed_thumbnail_url: None,
            items: vec![
                crate::db::PollItemCandidate {
                    title: "Original Feed Title".to_owned(),
                    url: Url::parse(article_url).unwrap(),
                    guid: None,
                    creators: vec![],
                    published_at: None,
                    summary: "Nerfed teaser.".to_owned(),
                    content_html: Some("<p>Nerfed teaser.</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                    has_shared_url: false,
                },
                crate::db::PollItemCandidate {
                    title: "Empty Target".to_owned(),
                    url: Url::parse(empty_url).unwrap(),
                    guid: None,
                    creators: vec![],
                    published_at: None,
                    summary: "Keep me.".to_owned(),
                    content_html: Some("<p>Keep me.</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                    has_shared_url: false,
                },
                crate::db::PollItemCandidate {
                    title: "Video Item".to_owned(),
                    url: Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
                    guid: None,
                    creators: vec![],
                    published_at: None,
                    summary: "Video".to_owned(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: Some(60),
                    podcast_meta: None,
                    content_type: ContentType::Video,
                    has_shared_url: false,
                },
            ],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
        let article_id = inserted[0].0.clone();
        let empty_id = inserted[1].0.clone();
        let video_id = inserted[2].0.clone();

        // User edits title -> fetch_full_content must replace content_html without clobbering title
        db.catalog()
            .update_entry(
                &article_id,
                &crate::db::UpdateEntryInput {
                    title: Some("My Edited Title".to_owned()),
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        let refreshed = service.items().fetch_full_content(&article_id).await.unwrap();
        assert_eq!(refreshed.item.title, "My Edited Title");
        assert!(
            refreshed
                .item
                .content_html
                .as_deref()
                .unwrap_or("")
                .contains("complete extracted article retrieved from the original website")
        );

        // Empty extraction returns BadGateway and leaves existing teaser intact
        let empty_err = service.items().fetch_full_content(&empty_id).await.unwrap_err();
        assert!(matches!(empty_err, AppError::BadGateway(_)));
        let untouched = service.items().get(&empty_id).await.unwrap();
        assert_eq!(untouched.item.content_html.as_deref(), Some("<p>Keep me.</p>"));

        // Video item is rejected with BadRequest
        let vid_err = service.items().fetch_full_content(&video_id).await.unwrap_err();
        assert!(matches!(vid_err, AppError::BadRequest(_)));

        // Auto-finish undo & progress-reset semantics:
        // 1. Partial progress on unread article resets to 0.0 when full article is fetched
        service
            .items()
            .update_with_source(&article_id, None, None, Some(0.65), Some(ProgressSource::Reader))
            .await
            .unwrap();
        let after_partial = service
            .items()
            .fetch_full_content_with_options(&article_id, false, false)
            .await
            .unwrap();
        assert!(after_partial.item.read_progress.abs() < f64::EPSILON);
        assert_eq!(after_partial.item.status, ItemStatus::Unread);

        // 2. Previously-finished article with undo_auto_finish=false keeps its Finished status
        service.items().finish_reader_item(&article_id, None).await.unwrap();
        let kept_finished = service
            .items()
            .fetch_full_content_with_options(&article_id, false, false)
            .await
            .unwrap();
        assert!(kept_finished.item.is_finished);

        // 3. Teaser auto-finished article (un-noted, recent) with undo_auto_finish=true reverts to Unread + 0.0
        let undone = service
            .items()
            .fetch_full_content_with_options(&article_id, true, false)
            .await
            .unwrap();
        assert!(!undone.item.is_finished);
        assert_eq!(undone.item.status, ItemStatus::Unread);
        assert!(undone.item.read_progress.abs() < f64::EPSILON);

        // 4. Annotated Diary entry must NOT be deleted even when undo_auto_finish=true
        service.items().finish_reader_item(&article_id, Some("Loved this essay")).await.unwrap();
        let kept_annotated = service
            .items()
            .fetch_full_content_with_options(&article_id, true, false)
            .await
            .unwrap();
        assert!(kept_annotated.item.is_finished);
        service.items().unfinish_reader_item_with_options(&article_id, false).await.unwrap();

        // 5. Dismissed item must NOT be un-dismissed even when undo_auto_finish=true
        service.items().dismiss(&article_id).await.unwrap();
        let kept_dismissed = service
            .items()
            .fetch_full_content_with_options(&article_id, true, false)
            .await
            .unwrap();
        assert_eq!(kept_dismissed.item.status, ItemStatus::Archived);
        assert!(!kept_dismissed.item.is_finished);

        // 6. Failed extraction with undo_auto_finish=true must NOT undo finished state
        service.items().finish_reader_item(&empty_id, None).await.unwrap();
        assert!(
            service.items().fetch_full_content_with_options(&empty_id, true, false).await.is_err()
        );
        assert!(service.items().get(&empty_id).await.unwrap().item.is_finished);

        // 7. arXiv paper without official HTML5 must NOT fall through to scraping /abs/
        let arxiv_url = Url::parse("https://arxiv.org/abs/2401.12345").unwrap();
        let arxiv_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&feed.id),
                title: "Reflowed Paper",
                url: &arxiv_url,
                author: None,
                published_at: None,
                summary: Some("Abstract"),
                content_type: ContentType::Paper,
            })
            .await
            .unwrap();
        db.items()
            .save_extracted_content_html_if_empty(&arxiv_item.id, "<p>Reflowed PDF body</p>")
            .await
            .unwrap();
        let arxiv_err = service.items().fetch_full_content(&arxiv_item.id).await.unwrap_err();
        assert!(matches!(arxiv_err, AppError::BadGateway(_)));
        assert_eq!(
            service.items().get(&arxiv_item.id).await.unwrap().item.content_html.as_deref(),
            Some("<p>Reflowed PDF body</p>")
        );

        // 8. Backfill full content protects >64 KiB RSS essays from short paywall stubs
        let long_body =
            format!("<p>{}</p>", "Long-form architectural essay paragraph. ".repeat(2000));
        assert!(long_body.len() > 65_536);
        let long_url = Url::parse("https://example.com/essays/full-article").unwrap();
        let long_feed = db
            .feeds()
            .create_with_params(
                crate::domain::FeedType::Rss,
                &Url::parse("https://example.com/long.xml").unwrap(),
                crate::db::CreateFeedParams {
                    title: Some("Long Essay Feed"),
                    poll_interval: 30,
                    fetch_full_content: Some(true),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let long_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&long_feed.id),
                title: "Long Essay",
                url: &long_url,
                author: None,
                published_at: None,
                summary: Some("Summary"),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        db.items().save_extracted_content_html_if_empty(&long_item.id, &long_body).await.unwrap();
        service.feeds().backfill_full_content_for_feed(&long_feed.id).await;
        let preserved = service.items().get(&long_item.id).await.unwrap();
        assert_eq!(
            preserved.item.content_html.as_deref(),
            Some(long_body.as_str()),
            "backfill must not let a shorter fetched page overwrite a >64 KiB RSS body"
        );

        // 9. Un-noted Diary log older than 15 minutes stored in RFC3339 'T' format (e.g. from
        //    Android peer sync earlier the same UTC day) must NOT be deleted when
        //    undo_auto_finish=true.
        let old_log_url = Url::parse(aged_url).unwrap();
        let old_log_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&feed.id),
                title: "Aged Diary Article",
                url: &old_log_url,
                author: None,
                published_at: None,
                summary: Some("Short teaser."),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        service.items().finish_reader_item(&old_log_item.id, None).await.unwrap();
        let aged_rfc3339 = (roche_core::UtcDateTime::now() - jiff::SignedDuration::from_mins(30))
            .to_rfc3339_secs();
        sqlx::query("UPDATE consumption_log SET created_at = ?, ts = ? WHERE entry_id = ?")
            .bind(&aged_rfc3339)
            .bind(&aged_rfc3339)
            .bind(&old_log_item.id)
            .execute(db.pool())
            .await
            .unwrap();
        let kept_aged = service
            .items()
            .fetch_full_content_with_options(&old_log_item.id, true, false)
            .await
            .unwrap();
        assert!(
            kept_aged.item.is_finished,
            "an un-noted RFC3339 'T' Diary entry >15 min old must not be undone"
        );

        // 10. Non-feed item with undo_auto_finish=true and requeue_non_feed=false must undo
        //     without adding the item into Want to Read.
        let board_url = Url::parse(board_url_str).unwrap();
        let board_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Promoted Board Article",
                url: &board_url,
                author: None,
                published_at: None,
                summary: Some("Short teaser."),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        service.items().finish_reader_item(&board_item.id, None).await.unwrap();
        let undone_non_feed = service
            .items()
            .fetch_full_content_with_options(&board_item.id, true, false)
            .await
            .unwrap();
        assert!(!undone_non_feed.item.is_finished);
        let in_wtr: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM collection_entries
             WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
        .bind(&board_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(
            in_wtr, 0,
            "requeue_non_feed=false must not push non-feed item into Want to Read"
        );
    }

    #[tokio::test]
    async fn test_fetch_full_content_arxiv_pdf_content_type_and_offline_guard() {
        struct ArxivHtml5Fetcher;

        impl FeedFetcher for ArxivHtml5Fetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let s = url.as_str().to_owned();
                async move {
                    if s == "https://arxiv.org/html/2612.32252" {
                        Ok(concat!(
                            r#"<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>"#,
                            r#"<article class="ltx_document"><h1>Riemann-8K</h1><section><h2>1 Introduction</h2>"#,
                            r#"<p>Official arXiv HTML5 paper content with enough prose to verify that ContentType::Pdf entries with an arXiv ID can still upgrade to HTML5 cleanly.</p>"#,
                            r#"<p>Additional experimental evaluation confirms strong improvements across all benchmarks.</p>"#,
                            r#"</section></article></body></html>"#,
                        )
                        .to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected url: {s}"))
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.expect("db");
        let service = RocheService::new(db.clone(), ArxivHtml5Fetcher, Config::default());
        let url = Url::parse("https://arxiv.org/abs/2612.32252").expect("url");
        let item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Riemann-8K",
                url: &url,
                author: None,
                published_at: None,
                summary: Some("Short abstract."),
                content_type: ContentType::Pdf,
            })
            .await
            .expect("create pdf-typed arxiv paper");
        assert_eq!(item.content_type, ContentType::Pdf);

        let updated = service.items().fetch_full_content(&item.id).await.expect("fetch html5");
        assert!(updated.item.content_html.as_deref().unwrap_or("").contains("1 Introduction"));

        // Offline mode must return an explicit offline error without attempting network requests.
        let offline_cfg = Config::default();
        let offline_media = crate::media::MediaStore::new(&offline_cfg.storage.media_dir);
        let offline_service = RocheService::with_parts(
            db.clone(),
            offline_cfg,
            crate::service::ServiceRuntimeParts {
                media_store: offline_media,
                fetcher: crate::ingest::DynFeedFetcher::offline(),
                video_downloader: crate::service::DynVideoDownloader::offline(),
                artist_enricher: crate::service::enrich::ArtistEnricher::disabled(),
                lounge_transport: crate::service::smarttube::DynLoungeTransport::offline(),
            },
        );
        let offline_url = Url::parse("https://arxiv.org/abs/2401.99999").expect("url");
        let offline_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Offline Paper",
                url: &offline_url,
                author: None,
                published_at: None,
                summary: Some("Abstract."),
                content_type: ContentType::Paper,
            })
            .await
            .expect("create offline paper");
        let err = offline_service.items().fetch_full_content(&offline_item.id).await.unwrap_err();
        assert!(err.to_string().to_ascii_lowercase().contains("offline"), "got: {err}");
    }

    #[tokio::test]
    async fn test_save_paper_reader_html_upgrades_stub_and_preserves_full_html() {
        let db = Db::connect("sqlite::memory:").await.expect("db");
        let stub_url = Url::parse("https://arxiv.org/abs/2402.11111").expect("url");
        let stub_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Stub Paper",
                url: &stub_url,
                author: None,
                published_at: None,
                summary: Some("An abstract of a formal methods paper."),
                content_type: ContentType::Paper,
            })
            .await
            .expect("create stub");
        db.items()
            .save_extracted_content_html_if_empty(
                &stub_item.id,
                "<p>An abstract of a formal methods paper.</p>",
            )
            .await
            .expect("seed stub");
        let full_html = "<h2>1 Introduction</h2><p>Full official HTML5 body with substantial formal proofs and experiments.</p>";
        assert!(
            db.items().save_paper_reader_html(&stub_item.id, full_html, true).await.expect("save")
        );
        // Once full structured paper HTML exists, a second call must NOT overwrite it.
        assert!(
            !db.items()
                .save_paper_reader_html(&stub_item.id, "<p>Replacement</p>", true)
                .await
                .expect("preserve full")
        );
        let persisted = db.items().get(&stub_item.id).await.expect("get").expect("exists");
        assert!(persisted.content_html.as_deref().unwrap_or("").contains("1 Introduction"));
        let meta = db.items().get_metadata(&stub_item.id).await.expect("meta");
        assert!(
            roche_core::crdt::extract_entry_edited_hlc_from_value(meta.as_ref()).is_none(),
            "save_paper_reader_html must not stamp edited_hlc"
        );
    }

    #[tokio::test]
    async fn test_lookup_save_and_attach_found_in_via_item_service() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), DummyItemFetcher, Config::default());

        // Unsafe/SSRF lookup returns queueable=false without erroring.
        let unsafe_lookup =
            service.items().lookup_by_url("http://127.0.0.1/internal").await.unwrap();
        assert!(!unsafe_lookup.queueable);
        assert!(unsafe_lookup.matched.is_none());

        // Save with found_in persists normalized provenance and reflects in lookup_by_url.
        let target_url = Url::parse("https://example.com/service-target").unwrap();
        let prov = FoundInSource {
            entry_id: Some("origin-entry".to_owned()),
            title: "Origin Story".to_owned(),
            url: Some("https://origin.example.com/story".to_owned()),
            source_name: Some("Origin Feed".to_owned()),
            saved_at: None,
        };
        let saved_outcome = service
            .items()
            .save(&target_url, Some("Service Target"), &[], Some(&prov))
            .await
            .unwrap();
        assert!(saved_outcome.was_newly_inserted);
        let saved = saved_outcome.detail;
        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);

        let looked_up = service
            .items()
            .lookup_by_url("https://www.example.com/service-target?utm_source=test")
            .await
            .unwrap();
        assert!(looked_up.queueable);
        let m = looked_up.matched.unwrap();
        assert_eq!(m.entry_id, saved.item.id);
        assert!(m.in_queue);
        assert_eq!(m.found_in.len(), 1);
        assert_eq!(m.found_in[0].entry_id.as_deref(), Some("origin-entry"));
        assert!(m.found_in[0].saved_at.is_some());

        // attach_found_in rejects malformed provenance and returns NotFound for missing IDs.
        let bad_prov = FoundInSource {
            entry_id: None,
            title: "   ".to_owned(),
            url: None,
            source_name: None,
            saved_at: None,
        };
        assert!(matches!(
            service.items().attach_found_in(&saved.item.id, &bad_prov, false).await.unwrap_err(),
            AppError::BadRequest(_)
        ));
        assert!(matches!(
            service.items().attach_found_in("missing-id", &prov, true).await.unwrap_err(),
            AppError::NotFound(_)
        ));
    }
}
