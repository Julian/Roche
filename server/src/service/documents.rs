use std::{path::Path, sync::Arc};

use roche_core::{
    document_meta::{ExtractedDocumentMetadata, extract_arxiv_id_from_doi},
    epub::{
        EpubChapterRenderOptions, EpubDocument, EpubError, EpubPackage, EpubRenderedChapter,
        EpubResource, EpubSearchMatch, MAX_EPUB_ARCHIVE_BYTES,
    },
};
use serde::Serialize;

use super::{AppError, RocheService, SaveItemOutcome};
use crate::{
    content::{
        SafeHttpClient,
        document::{
            DocumentIdentifierHint, EpubFileInspectError, build_document_identifiers,
            derive_pdf_canonical_url, discover_verified_pdf_metadata, inspect_epub_file_blocking,
            resolve_document_summary, resolve_document_title, resolve_paper_reader_html,
            sanitize_document_text, store_cover_thumbnail_if_missing,
        },
        with_code_highlighter,
    },
    db::{LocalDocDbBatch, LocalDocDbInput, UpsertEntryInput},
    domain::{ContentType, EntryKind, MediaType},
    media::MediaStore,
    util::media_urls::strip_arxiv_version,
};

/// Maximum accepted raw PDF upload size (50 MiB, matching CLI local document import).
pub const MAX_UPLOAD_PDF_BYTES: u64 = 50 * 1024 * 1024;
/// Maximum accepted raw EPUB upload size (100 MiB, matching `roche_core::epub::MAX_EPUB_ARCHIVE_BYTES`).
pub const MAX_UPLOAD_EPUB_BYTES: u64 = MAX_EPUB_ARCHIVE_BYTES as u64;
const DEFAULT_EPUB_SEARCH_LIMIT: usize = 50;
const MAX_EPUB_SEARCH_LIMIT: usize = 200;
const MAX_UPLOAD_TITLE_CHARS: usize = 300;
const MAX_UPLOAD_TAG_CHARS: usize = 128;
const MAX_UPLOAD_TAGS: usize = 32;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UploadedDocKind {
    Pdf,
    Epub,
}

impl UploadedDocKind {
    #[must_use]
    pub const fn max_bytes(self) -> u64 {
        match self {
            Self::Pdf => MAX_UPLOAD_PDF_BYTES,
            Self::Epub => MAX_UPLOAD_EPUB_BYTES,
        }
    }

    #[must_use]
    pub const fn media_type(self) -> MediaType {
        match self {
            Self::Pdf => MediaType::Pdf,
            Self::Epub => MediaType::Epub,
        }
    }

    #[must_use]
    pub const fn content_type(self) -> ContentType {
        match self {
            Self::Pdf => ContentType::Pdf,
            Self::Epub => ContentType::Epub,
        }
    }

    #[must_use]
    pub const fn default_entry_kind(self) -> EntryKind {
        match self {
            Self::Pdf => EntryKind::Paper,
            Self::Epub => EntryKind::Book,
        }
    }

    #[must_use]
    const fn fallback_title(self) -> &'static str {
        match self {
            Self::Pdf => "Untitled Document",
            Self::Epub => "Untitled Book",
        }
    }
}

#[derive(Debug, Clone)]
pub struct UploadDocumentOptions {
    pub filename: Option<String>,
    pub title: Option<String>,
    pub kind: Option<EntryKind>,
    pub tags: Vec<String>,
    pub want_to_read: bool,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct EpubPackageResponse {
    pub media_id: String,
    pub package: EpubPackage,
    pub spine_weights: Vec<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub cover_media_id: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct EpubSearchResponse {
    pub matches: Vec<EpubSearchMatch>,
}

pub struct DocumentService<'a> {
    pub(super) service: &'a RocheService,
}

impl DocumentService<'_> {
    /// Processes a privately staged EPUB or PDF upload (streamed to disk under `media_dir`),
    /// extracts bibliographic metadata, persists the entry atomically via Roche's unified local
    /// document batch path, and atomically moves the staged file into `epubs/` or `pdfs/`.
    pub async fn upload_staged_document(
        &self,
        doc_kind: UploadedDocKind,
        staged_file: tempfile::NamedTempFile,
        sha256_hex: &str,
        options: UploadDocumentOptions,
    ) -> Result<SaveItemOutcome, AppError> {
        let entry_kind = match options.kind {
            Some(EntryKind::Collection) => {
                return Err(AppError::bad_request(
                    "Uploaded documents cannot have kind 'collection'",
                ));
            }
            Some(k) => k,
            None => doc_kind.default_entry_kind(),
        };
        let tags: Vec<String> = options
            .tags
            .iter()
            .filter_map(|t| sanitize_document_text(t, MAX_UPLOAD_TAG_CHARS))
            .take(MAX_UPLOAD_TAGS)
            .collect();

        let doc_client = self.service.artist_enricher.active_doc_http_client();
        let (discovered_meta, content_html, cover_image) = inspect_staged_document(
            doc_kind,
            staged_file.path(),
            options.title.as_deref(),
            options.filename.as_deref(),
            doc_client,
        )
        .await?;

        let sha256_norm = sha256_hex.trim().to_ascii_lowercase();
        let existing_sha_entry_id = self
            .service
            .db
            .catalog()
            .find_entry_id_by_identifier("doc_sha256", &sha256_norm)
            .await?;
        let db_batch = build_upload_db_batch(
            doc_kind,
            entry_kind,
            discovered_meta,
            content_html,
            &sha256_norm,
            &options,
            tags,
        );

        let db_result = self.service.db.catalog().apply_local_document_batch(&db_batch).await?;
        let applied = db_result.items.into_iter().next().ok_or_else(|| {
            AppError::Internal(anyhow::anyhow!("Document upload batch returned no applied item"))
        })?;
        let entry_id = applied.entry_id;
        let same_sha_reupload = existing_sha_entry_id.as_deref() == Some(entry_id.as_str());

        self.persist_uploaded_document_media(
            &entry_id,
            doc_kind,
            staged_file,
            &sha256_norm,
            same_sha_reupload,
            cover_image,
        )
        .await?;

        let detail = self.service.items().get(&entry_id).await?;
        Ok(SaveItemOutcome { detail, was_newly_inserted: applied.created })
    }

    async fn persist_uploaded_document_media(
        &self,
        entry_id: &str,
        doc_kind: UploadedDocKind,
        staged_file: tempfile::NamedTempFile,
        sha256_norm: &str,
        same_sha_reupload: bool,
        cover_image: Option<EpubResource>,
    ) -> Result<(), AppError> {
        let media_type = doc_kind.media_type();
        let rel_path = MediaStore::document_rel_path(media_type, entry_id).ok_or_else(|| {
            AppError::Internal(anyhow::anyhow!("No storage path for media type {media_type:?}"))
        })?;
        let existing_media = self.service.db.media().list_for_item(entry_id).await?;
        let has_other_document_media = existing_media.iter().any(|m| {
            matches!(m.media_type, MediaType::Pdf | MediaType::Epub) && m.media_type != media_type
        });
        let existing_docs: Vec<crate::db::Media> =
            existing_media.into_iter().filter(|m| m.media_type == media_type).collect();
        let had_prior_same_type_doc = !existing_docs.is_empty();
        let mut any_existing_doc_on_disk = false;
        for m in &existing_docs {
            if let Ok(validated) =
                self.service.media_store.validate_path_async(Path::new(&m.path)).await
                && tokio::fs::metadata(&validated).await.is_ok_and(|meta| meta.is_file())
            {
                any_existing_doc_on_disk = true;
                break;
            }
        }

        if same_sha_reupload && any_existing_doc_on_disk {
            // Exact duplicate of an already-stored file: drop staging file cleanly off async runtime.
            let _ = tokio::task::spawn_blocking(move || drop(staged_file)).await;
        } else {
            let had_existing_file =
                match self.service.media_store.validate_path_async(Path::new(&rel_path)).await {
                    Ok(p) => tokio::fs::metadata(&p).await.is_ok_and(|meta| meta.is_file()),
                    Err(_) => false,
                };
            let stale_other_path_rows: Vec<crate::db::Media> =
                existing_docs.into_iter().filter(|m| m.path != rel_path).collect();

            self.service
                .media_store
                .persist_staged_media_with_db(
                    &self.service.db,
                    entry_id,
                    media_type,
                    &rel_path,
                    staged_file,
                    had_existing_file,
                )
                .await
                .map_err(AppError::Internal)?;

            // Remove stale alternate-path rows only AFTER the replacement file is durably persisted.
            if !stale_other_path_rows.is_empty() {
                let _ = super::media::unlink_and_delete_media_rows(
                    &self.service.db,
                    &self.service.media_store,
                    stale_other_path_rows,
                )
                .await;
            }

            if !same_sha_reupload && had_prior_same_type_doc && !has_other_document_media {
                let _ = self
                    .service
                    .db
                    .catalog()
                    .replace_entry_identifier_for_scheme(entry_id, "doc_sha256", sha256_norm)
                    .await;
            }
        }

        let _ = store_cover_thumbnail_if_missing(
            &self.service.media_store,
            &self.service.db,
            entry_id,
            cover_image.as_ref(),
            true,
        )
        .await;
        Ok(())
    }

    /// Loads the parsed EPUB package (metadata, spine, TOC, landmarks) and weighted spine lengths
    /// for an item's local cached EPUB archive.
    pub async fn epub_package(&self, item_id: &str) -> Result<EpubPackageResponse, AppError> {
        let (epub_media, cover_media_id) = self.resolve_item_epub_media(item_id).await?;
        let media_store = self.service.media_store.clone();
        let stored_path = epub_media.path.clone();
        let (package, spine_weights) = tokio::task::spawn_blocking(move || {
            let (_safe_path, file) = open_epub_file(&media_store, &stored_path)?;
            let mut doc = EpubDocument::from_reader(file).map_err(|e| map_epub_error(&e, true))?;
            let package = doc.package().map_err(|e| map_epub_error(&e, true))?;
            let weights = doc.compute_spine_weights().map_err(|e| map_epub_error(&e, true))?;
            Ok::<_, AppError>((package, weights))
        })
        .await
        .map_err(|e| AppError::Internal(anyhow::anyhow!("EPUB package task failed: {e}")))??;

        Ok(EpubPackageResponse { media_id: epub_media.id, package, spine_weights, cover_media_id })
    }

    /// Renders and sanitizes a single EPUB spine chapter for Web/API consumption, rewriting
    /// internal image URLs to `/api/v1/media/{media_id}/epub-asset/` and applying Roche's shared
    /// server-side syntax highlighter to `<pre><code>` blocks.
    pub async fn epub_chapter(
        &self,
        item_id: &str,
        spine_index: u32,
    ) -> Result<EpubRenderedChapter, AppError> {
        let (epub_media, _) = self.resolve_item_epub_media(item_id).await?;
        let media_store = self.service.media_store.clone();
        let stored_path = epub_media.path.clone();
        let asset_prefix = format!("/api/v1/media/{}/epub-asset/", epub_media.id);

        tokio::task::spawn_blocking(move || {
            let (_safe_path, file) = open_epub_file(&media_store, &stored_path)?;
            let mut doc = EpubDocument::from_reader(file).map_err(|e| map_epub_error(&e, true))?;
            let opts = EpubChapterRenderOptions { asset_url_prefix: Some(asset_prefix) };
            with_code_highlighter(|hook| {
                doc.render_chapter_with_highlighter(spine_index, &opts, hook)
            })
            .map_err(|e| map_epub_error(&e, true))
        })
        .await
        .map_err(|e| AppError::Internal(anyhow::anyhow!("EPUB chapter task failed: {e}")))?
    }

    /// Performs bounded case-insensitive Unicode in-book search across an item's local EPUB.
    pub async fn epub_search(
        &self,
        item_id: &str,
        query: &str,
        limit: Option<usize>,
    ) -> Result<Vec<EpubSearchMatch>, AppError> {
        let (epub_media, _) = self.resolve_item_epub_media(item_id).await?;
        let effective_limit = limit.unwrap_or(DEFAULT_EPUB_SEARCH_LIMIT).min(MAX_EPUB_SEARCH_LIMIT);
        if query.trim().is_empty() || effective_limit == 0 {
            return Ok(Vec::new());
        }
        let media_store = self.service.media_store.clone();
        let stored_path = epub_media.path.clone();
        let owned_query = query.to_owned();

        tokio::task::spawn_blocking(move || {
            let (_safe_path, file) = open_epub_file(&media_store, &stored_path)?;
            let mut doc = EpubDocument::from_reader(file).map_err(|e| map_epub_error(&e, true))?;
            doc.search_text(&owned_query, effective_limit).map_err(|e| map_epub_error(&e, true))
        })
        .await
        .map_err(|e| AppError::Internal(anyhow::anyhow!("EPUB search task failed: {e}")))?
    }

    /// Reads a validated raster image asset from an EPUB stored under `media_id`.
    pub async fn read_epub_asset(
        &self,
        media_id: &str,
        archive_path: &str,
    ) -> Result<EpubResource, AppError> {
        let media = self
            .service
            .db
            .media()
            .get(media_id)
            .await?
            .filter(|m| m.media_type == MediaType::Epub)
            .ok_or_else(|| AppError::not_found("EPUB media not found"))?;
        let media_store = self.service.media_store.clone();
        let stored_path = media.path;
        let requested_path = archive_path.to_owned();

        tokio::task::spawn_blocking(move || {
            let (_safe_path, file) = open_epub_file(&media_store, &stored_path)?;
            let mut doc = EpubDocument::from_reader(file).map_err(|e| map_epub_error(&e, true))?;
            doc.read_image_resource(&requested_path).map_err(|e| map_epub_error(&e, true))
        })
        .await
        .map_err(|e| AppError::Internal(anyhow::anyhow!("EPUB asset task failed: {e}")))?
    }

    async fn resolve_item_epub_media(
        &self,
        item_id: &str,
    ) -> Result<(crate::db::Media, Option<String>), AppError> {
        let canon_id = self
            .service
            .db
            .catalog()
            .follow_merged_id(item_id)
            .await?
            .ok_or_else(|| AppError::not_found("Item not found"))?;
        let item = self
            .service
            .db
            .items()
            .get(&canon_id)
            .await?
            .ok_or_else(|| AppError::not_found("Item not found"))?;
        let media_list = self.service.db.media().list_for_item(&item.id).await?;
        let cover_media_id =
            media_list.iter().find(|m| m.media_type == MediaType::Thumbnail).map(|m| m.id.clone());
        let epub_media = media_list
            .into_iter()
            .find(|m| m.media_type == MediaType::Epub)
            .ok_or_else(|| AppError::not_found("EPUB file not found for item"))?;
        Ok((epub_media, cover_media_id))
    }
}

fn build_upload_db_batch(
    doc_kind: UploadedDocKind,
    entry_kind: EntryKind,
    discovered_meta: ExtractedDocumentMetadata,
    content_html: Option<String>,
    sha256_norm: &str,
    options: &UploadDocumentOptions,
    tags: Vec<String>,
) -> LocalDocDbBatch {
    let title = resolve_document_title(
        options.title.as_deref(),
        discovered_meta.title.as_deref(),
        options.filename.as_deref(),
        doc_kind.fallback_title(),
        MAX_UPLOAD_TITLE_CHARS,
    );
    let summary = resolve_document_summary(None, discovered_meta.summary.as_deref());
    let final_doi = discovered_meta.doi.clone();
    let final_arxiv_id = discovered_meta
        .arxiv_id
        .clone()
        .or_else(|| final_doi.as_deref().and_then(extract_arxiv_id_from_doi))
        .map(|id| strip_arxiv_version(&id).to_owned());
    let canonical_url = if doc_kind == UploadedDocKind::Pdf {
        derive_pdf_canonical_url(None, final_doi.as_deref(), final_arxiv_id.as_deref())
    } else {
        None
    };
    let identifiers = build_document_identifiers(
        Some(sha256_norm),
        final_doi.as_deref(),
        final_arxiv_id.as_deref(),
        discovered_meta.isbn.as_deref(),
        &[],
    );
    LocalDocDbBatch {
        collections: Vec::new(),
        documents: vec![LocalDocDbInput {
            entry: UpsertEntryInput {
                id: None,
                kind: Some(entry_kind),
                title,
                creators: discovered_meta.authors,
                url: canonical_url,
                published_at: discovered_meta.published_at,
                release_year: discovered_meta.release_year,
                summary,
                thumbnail_url: None,
                metadata: None,
                identifiers,
                parent_collection_id: None,
                parent_position: None,
            },
            content_type: doc_kind.content_type(),
            content_html,
            collections: Vec::new(),
            position: None,
            want_to_read: options.want_to_read,
            tags,
        }],
        dry_run: false,
    }
}

fn open_epub_file(
    media_store: &MediaStore,
    stored_path: &str,
) -> Result<(std::path::PathBuf, std::fs::File), AppError> {
    media_store.open_std_file(stored_path).map_err(|err| {
        if err
            .downcast_ref::<std::io::Error>()
            .is_some_and(|io_err| io_err.kind() == std::io::ErrorKind::NotFound)
        {
            AppError::not_found("EPUB file not found on disk")
        } else {
            AppError::Internal(err)
        }
    })
}

async fn inspect_staged_document(
    doc_kind: UploadedDocKind,
    staged_path: &Path,
    explicit_title: Option<&str>,
    filename: Option<&str>,
    doc_client: Option<&SafeHttpClient>,
) -> Result<(ExtractedDocumentMetadata, Option<String>, Option<EpubResource>), AppError> {
    match doc_kind {
        UploadedDocKind::Epub => {
            let path = staged_path.to_path_buf();
            let (meta, cover) =
                tokio::task::spawn_blocking(move || inspect_epub_file_blocking(&path, true))
                    .await
                    .map_err(|e| {
                        AppError::Internal(anyhow::anyhow!("EPUB parse task failed: {e}"))
                    })?
                    .map_err(|err| match err {
                        EpubFileInspectError::Io(io_err) => AppError::Internal(anyhow::anyhow!(
                            "Failed reading staged EPUB file: {io_err}"
                        )),
                        EpubFileInspectError::Epub(epub_err) => map_epub_error(&epub_err, false),
                    })?;
            Ok((meta, None, cover))
        }
        UploadedDocKind::Pdf => {
            let path = staged_path.to_path_buf();
            let pdf_bytes: Arc<[u8]> = tokio::fs::read(&path)
                .await
                .map_err(|e| AppError::Internal(anyhow::anyhow!("Failed reading staged PDF: {e}")))?
                .into();
            let meta = discover_verified_pdf_metadata(
                Arc::clone(&pdf_bytes),
                Some(path.clone()),
                None,
                DocumentIdentifierHint { title: explicit_title, ..Default::default() },
                doc_client,
            )
            .await;
            let reflow_title = resolve_document_title(
                explicit_title,
                meta.title.as_deref(),
                filename,
                doc_kind.fallback_title(),
                MAX_UPLOAD_TITLE_CHARS,
            );
            let arxiv_id = meta
                .arxiv_id
                .as_deref()
                .map(str::to_owned)
                .or_else(|| meta.doi.as_deref().and_then(extract_arxiv_id_from_doi))
                .map(|id| strip_arxiv_version(&id).to_owned());
            let reflowed = resolve_paper_reader_html(
                arxiv_id.as_deref(),
                Some(&path),
                None,
                Some(&reflow_title),
                doc_client,
            )
            .await;
            Ok((meta, reflowed, None))
        }
    }
}

fn map_epub_error(err: &EpubError, missing_is_not_found: bool) -> AppError {
    match err {
        EpubError::InvalidSpineIndex { .. } => AppError::not_found(err.to_string()),
        EpubError::MissingEntry(_) if missing_is_not_found => AppError::not_found(err.to_string()),
        EpubError::TooLarge { max_bytes } => {
            AppError::payload_too_large_with_limit(err.to_string(), *max_bytes)
        }
        EpubError::MissingEntry(_)
        | EpubError::EncryptedDrm
        | EpubError::ExternalDtdBlocked
        | EpubError::EntryTooLarge { .. }
        | EpubError::TooManyEntries { .. }
        | EpubError::InvalidArchive(_)
        | EpubError::InvalidPath(_)
        | EpubError::MalformedXml { .. }
        | EpubError::UnsupportedMediaType { .. } => AppError::bad_request(err.to_string()),
    }
}
