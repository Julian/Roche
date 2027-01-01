mod manifest;
mod media;
#[cfg(test)]
mod tests;

use std::{
    collections::HashMap,
    future::Future,
    path::PathBuf,
    pin::Pin,
    sync::{Arc, Mutex},
    time::Duration,
};

use anyhow::{Context, Result, bail};
use governor::DefaultDirectRateLimiter;
use roche_core::{document_meta::extract_arxiv_id_from_doi, html::HtmlSanitizer};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::{sync::Semaphore, task::JoinSet};
use url::Url;

pub use self::manifest::LocalDocsImportManifest;
#[cfg(test)]
pub use self::manifest::{LocalDocCollectionSpec, LocalDocSpec};
use self::{
    manifest::{
        DocFormat, MAX_LOCAL_EPUB_BYTES, MAX_LOCAL_HTML_BYTES, MAX_LOCAL_PDF_BYTES,
        ValidatedDocJob, validate_manifest_jobs,
    },
    media::{DocMediaOutcome, ensure_document_media_stored, read_file_bounded},
};
pub use crate::content::document::derive_pdf_canonical_url;
use crate::{
    content::{
        HttpFetchError, SafeHttpClient, TextFetchError, TextFetcher,
        document::{
            DocumentIdentifierHint, build_document_identifiers, discover_verified_pdf_metadata,
            inspect_epub_shared_bytes, resolve_document_summary, resolve_document_title,
            resolve_paper_reader_html, store_cover_thumbnail_if_missing,
        },
        is_valid_pdf_bytes, retry_async,
    },
    db::{
        BatchCollectionInput, ContentType, Db, LocalDocDbBatch, LocalDocDbBatchResult,
        LocalDocDbInput, UpsertEntryInput,
    },
    domain::EntryKind,
    media::MediaStore,
    util::{
        media_urls::{extract_arxiv_id, strip_arxiv_version},
        rate_limit::{interval_limiter, try_acquire_or_wait_once},
    },
};

const MAX_IMPORT_TITLE_CHARS: usize = 300;

const DEFAULT_IMPORT_CONCURRENCY: usize = 4;
const MAX_IMPORT_CONCURRENCY: usize = 16;
const MAX_ENRICH_FETCH_ATTEMPTS: usize = 3;

struct HostPacer {
    limiter: Arc<DefaultDirectRateLimiter>,
    backoff_until: Option<tokio::time::Instant>,
}

/// Per-host paced, transient-retry wrapper around [`SafeHttpClient`] for batch document
/// enrichment so concurrent imports against Crossref, `DataCite`, and arXiv stay polite and
/// recover cleanly from HTTP 429 / 5xx throttling.
struct PoliteEnrichmentFetcher {
    client: SafeHttpClient,
    pacers_by_host: Mutex<HashMap<String, HostPacer>>,
}

impl PoliteEnrichmentFetcher {
    fn new(client: SafeHttpClient) -> Self {
        Self { client, pacers_by_host: Mutex::new(HashMap::new()) }
    }

    const fn host_spacing(host: &str) -> Duration {
        if host.eq_ignore_ascii_case("export.arxiv.org") || host.eq_ignore_ascii_case("arxiv.org") {
            Duration::from_millis(1_000)
        } else if host.eq_ignore_ascii_case("api.crossref.org")
            || host.eq_ignore_ascii_case("api.datacite.org")
        {
            Duration::from_millis(450)
        } else {
            Duration::from_millis(250)
        }
    }

    fn get_or_init_host<'a>(
        pacers: &'a mut HashMap<String, HostPacer>,
        host: &str,
    ) -> &'a mut HostPacer {
        if !pacers.contains_key(host) {
            let limiter = interval_limiter(Self::host_spacing(host))
                .expect("host_spacing is always non-zero");
            pacers.insert(
                host.to_owned(),
                HostPacer { limiter: Arc::new(limiter), backoff_until: None },
            );
        }
        pacers.get_mut(host).expect("host pacer was just inserted")
    }

    async fn wait_for_host_slot(&self, host: &str) {
        loop {
            let (limiter, backoff_until) = {
                let mut pacers =
                    self.pacers_by_host.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
                let pacer = Self::get_or_init_host(&mut pacers, host);
                let res = (Arc::clone(&pacer.limiter), pacer.backoff_until);
                drop(pacers);
                res
            };
            if let Some(deadline) = backoff_until
                && deadline > tokio::time::Instant::now()
            {
                tokio::time::sleep_until(deadline).await;
                continue;
            }
            if try_acquire_or_wait_once(&limiter).await {
                return;
            }
        }
    }

    fn push_host_backoff(&self, host: &str, backoff: Duration) {
        let target = tokio::time::Instant::now() + backoff;
        let mut pacers =
            self.pacers_by_host.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let pacer = Self::get_or_init_host(&mut pacers, host);
        if pacer.backoff_until.is_none_or(|cur| cur < target) {
            pacer.backoff_until = Some(target);
        }
        drop(pacers);
    }
}

impl TextFetcher for PoliteEnrichmentFetcher {
    fn fetch_text_classified<'a>(
        &'a self,
        url: &'a Url,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<String, TextFetchError>> + Send + 'a>>
    {
        Box::pin(async move {
            let host = url.host_str().unwrap_or("").to_ascii_lowercase();
            retry_async(
                MAX_ENRICH_FETCH_ATTEMPTS.saturating_sub(1),
                || async {
                    if !host.is_empty() {
                        self.wait_for_host_slot(&host).await;
                    }
                    self.client.fetch_text(url, max_bytes).await
                },
                HttpFetchError::is_retryable,
                |attempt, _| {
                    let mult = u64::try_from(attempt + 1).unwrap_or(u64::MAX);
                    let backoff = Duration::from_secs(2u64.saturating_mul(mult));
                    if !host.is_empty() {
                        self.push_host_backoff(&host, backoff);
                    }
                    std::future::ready(())
                },
            )
            .await
            .map_err(|err| err.to_text_fetch_error())
        })
    }
}

/// Execution options controlling document extraction, online verification, and persistence.
#[derive(Debug, Clone)]
pub struct LocalDocsImportOptions {
    pub base_dir_override: Option<PathBuf>,
    pub enrich: bool,
    pub reflow_pdfs: bool,
    pub concurrency: usize,
    pub dry_run: bool,
}

impl Default for LocalDocsImportOptions {
    fn default() -> Self {
        Self {
            base_dir_override: None,
            enrich: false,
            reflow_pdfs: true,
            concurrency: DEFAULT_IMPORT_CONCURRENCY,
            dry_run: false,
        }
    }
}

/// Per-document import summary included in [`LocalDocsImportReport`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ImportedDocumentReport {
    pub source_path: String,
    pub entry_id: String,
    pub kind: EntryKind,
    pub title: String,
    pub creators: Vec<String>,
    pub release_year: Option<i32>,
    pub url: Option<String>,
    pub doi: Option<String>,
    pub arxiv_id: Option<String>,
    pub created: bool,
    pub content_html_bytes: usize,
    pub pdf_stored_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub epub_stored_path: Option<String>,
    pub added_to_want_to_read: bool,
}

/// Aggregate import report emitted by [`import_local_documents`].
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocalDocsImportReport {
    pub dry_run: bool,
    pub collections_processed: usize,
    pub documents_total: usize,
    pub entries_created: usize,
    pub entries_updated: usize,
    pub pdf_media_stored: usize,
    pub pdf_media_reused: usize,
    #[serde(default)]
    pub epub_media_stored: usize,
    #[serde(default)]
    pub epub_media_reused: usize,
    pub reflowed_html_count: usize,
    pub dois_detected: usize,
    pub arxiv_ids_detected: usize,
    pub added_to_want_to_read: usize,
    pub items: Vec<ImportedDocumentReport>,
}

#[derive(Debug)]
struct PreparedDoc {
    index: usize,
    display_path: String,
    format: DocFormat,
    doc_bytes: Option<Arc<[u8]>>,
    cover_image: Option<roche_core::epub::EpubResource>,
    doi: Option<String>,
    arxiv_id: Option<String>,
    db_input: LocalDocDbInput,
}

/// Imports a declarative manifest of local PDF and HTML documents into `db` and `media_store`.
///
/// Heavy CPU and network work (PDF parsing, Crossref/arXiv/DataCite verification, PDF-to-HTML
/// reflow, HTML sanitization) runs concurrently off-DB before persisting all catalog rows in one
/// atomic SQLite transaction. PDF files are copied into `media_store` only after the DB commit
/// succeeds (and never during `dry_run`).
pub async fn import_local_documents(
    db: &Db,
    media_store: &MediaStore,
    manifest: &LocalDocsImportManifest,
    opts: &LocalDocsImportOptions,
) -> Result<LocalDocsImportReport> {
    let fetcher = if opts.enrich {
        Some(Arc::new(PoliteEnrichmentFetcher::new(
            SafeHttpClient::new(Duration::from_secs(15))
                .context("Failed to initialize HTTP client for document enrichment")?,
        )))
    } else {
        None
    };
    import_local_documents_with_fetcher(db, media_store, manifest, opts, fetcher).await
}

/// Generic variant of [`import_local_documents`] allowing deterministic test fetchers.
pub async fn import_local_documents_with_fetcher<M: TextFetcher + 'static>(
    db: &Db,
    media_store: &MediaStore,
    manifest: &LocalDocsImportManifest,
    opts: &LocalDocsImportOptions,
    fetcher: Option<Arc<M>>,
) -> Result<LocalDocsImportReport> {
    let effective_base = opts.base_dir_override.as_deref().or(manifest.base_dir.as_deref());
    let jobs = validate_manifest_jobs(manifest, effective_base).await?;

    let active_fetcher = if opts.enrich { fetcher } else { None };
    let mut prepared = prepare_documents_concurrently(
        jobs,
        opts.reflow_pdfs,
        opts.dry_run,
        opts.concurrency.clamp(1, MAX_IMPORT_CONCURRENCY),
        active_fetcher,
    )
    .await?;

    let collections: Vec<BatchCollectionInput> = manifest
        .collections
        .iter()
        .map(|col| BatchCollectionInput {
            ref_key: col.ref_key.clone(),
            id: None,
            title: col.title.clone(),
            slug: col.slug.clone(),
            role: col.role,
            summary: col.summary.clone(),
            color: col.color.clone(),
            members: Vec::new(),
            replace_members: false,
        })
        .collect();

    let db_batch = LocalDocDbBatch {
        collections,
        documents: prepared.iter().map(|p| p.db_input.clone()).collect(),
        dry_run: opts.dry_run,
    };

    let db_result = db
        .catalog()
        .apply_local_document_batch(&db_batch)
        .await
        .context("Failed to persist imported local documents to database")?;

    finalize_import_report_and_media(db, media_store, &mut prepared, &db_result, opts.dry_run).await
}

async fn finalize_item_document_media(
    db: &Db,
    media_store: &MediaStore,
    prep: &mut PreparedDoc,
    entry_id: &str,
    dry_run: bool,
    report: &mut LocalDocsImportReport,
    media_failures: &mut Vec<String>,
) -> (Option<String>, Option<String>) {
    if !matches!(prep.format, DocFormat::Pdf | DocFormat::Epub) {
        return (None, None);
    }
    let is_pdf = prep.format == DocFormat::Pdf;
    let (media_type, max_bytes) = if is_pdf {
        (crate::domain::MediaType::Pdf, MAX_LOCAL_PDF_BYTES)
    } else {
        (crate::domain::MediaType::Epub, MAX_LOCAL_EPUB_BYTES)
    };
    if dry_run {
        let planned = MediaStore::document_rel_path(media_type, entry_id);
        return if is_pdf { (planned, None) } else { (None, planned) };
    }
    let Some(doc_bytes) = prep.doc_bytes.take() else {
        media_failures.push(format!(
            "entry '{entry_id}' ('{}' / {}): missing prepared document bytes",
            prep.db_input.entry.title, prep.display_path
        ));
        return (None, None);
    };
    let stored_path = match ensure_document_media_stored(
        db,
        media_store,
        entry_id,
        media_type,
        &doc_bytes,
        max_bytes,
    )
    .await
    {
        Ok(DocMediaOutcome::Stored(path)) => {
            if is_pdf {
                report.pdf_media_stored += 1;
            } else {
                report.epub_media_stored += 1;
            }
            Some(path)
        }
        Ok(DocMediaOutcome::Reused(path)) => {
            if is_pdf {
                report.pdf_media_reused += 1;
            } else {
                report.epub_media_reused += 1;
            }
            Some(path)
        }
        Err(err) => {
            media_failures.push(format!(
                "entry '{entry_id}' ('{}' / {}): {err:#}",
                prep.db_input.entry.title, prep.display_path
            ));
            None
        }
    };
    if stored_path.is_some()
        && let Some(cover) = prep.cover_image.take()
    {
        let _ =
            store_cover_thumbnail_if_missing(media_store, db, entry_id, Some(&cover), true).await;
    }
    if is_pdf { (stored_path, None) } else { (None, stored_path) }
}

async fn finalize_import_report_and_media(
    db: &Db,
    media_store: &MediaStore,
    prepared: &mut [PreparedDoc],
    db_result: &LocalDocDbBatchResult,
    dry_run: bool,
) -> Result<LocalDocsImportReport> {
    let mut report = LocalDocsImportReport {
        dry_run,
        collections_processed: db_result.collections_processed,
        documents_total: prepared.len(),
        items: Vec::with_capacity(prepared.len()),
        ..Default::default()
    };
    let mut media_failures: Vec<String> = Vec::new();

    for (prep, applied) in prepared.iter_mut().zip(db_result.items.iter()) {
        let (pdf_stored_path, epub_stored_path) = finalize_item_document_media(
            db,
            media_store,
            prep,
            &applied.entry_id,
            dry_run,
            &mut report,
            &mut media_failures,
        )
        .await;

        if applied.created {
            report.entries_created += 1;
        } else {
            report.entries_updated += 1;
        }
        let html_bytes = prep.db_input.content_html.as_deref().map_or(0, str::len);
        if html_bytes > 0 {
            report.reflowed_html_count += 1;
        }
        if prep.doi.is_some() {
            report.dois_detected += 1;
        }
        if prep.arxiv_id.is_some() {
            report.arxiv_ids_detected += 1;
        }
        if applied.added_to_want_to_read {
            report.added_to_want_to_read += 1;
        }

        report.items.push(ImportedDocumentReport {
            source_path: prep.display_path.clone(),
            entry_id: applied.entry_id.clone(),
            kind: prep.db_input.entry.kind.unwrap_or(EntryKind::Paper),
            title: prep.db_input.entry.title.clone(),
            creators: prep.db_input.entry.creators.clone(),
            release_year: prep.db_input.entry.release_year,
            url: applied.persisted_url.clone().or_else(|| prep.db_input.entry.url.clone()),
            doi: prep.doi.clone(),
            arxiv_id: prep.arxiv_id.clone(),
            created: applied.created,
            content_html_bytes: html_bytes,
            pdf_stored_path,
            epub_stored_path,
            added_to_want_to_read: applied.added_to_want_to_read,
        });
    }

    if !media_failures.is_empty() {
        bail!(
            "Database batch committed ({} entries), but {} document media file(s) failed to copy/register:\n  - {}",
            report.documents_total,
            media_failures.len(),
            media_failures.join("\n  - ")
        );
    }

    Ok(report)
}

async fn prepare_documents_concurrently<M: TextFetcher + 'static>(
    jobs: Vec<ValidatedDocJob>,
    reflow_pdfs: bool,
    dry_run: bool,
    concurrency: usize,
    fetcher: Option<Arc<M>>,
) -> Result<Vec<PreparedDoc>> {
    let sem = Arc::new(Semaphore::new(concurrency));
    let mut join_set = JoinSet::new();

    for job in jobs {
        let permit = Arc::clone(&sem)
            .acquire_owned()
            .await
            .map_err(|_| anyhow::anyhow!("Document import concurrency semaphore closed"))?;
        let task_fetcher = fetcher.as_ref().map(Arc::clone);
        join_set.spawn(async move {
            let _permit = permit;
            prepare_single_document(job, reflow_pdfs, dry_run, task_fetcher.as_deref()).await
        });
    }

    let mut prepared = Vec::new();
    while let Some(joined) = join_set.join_next().await {
        let doc = joined.context("Document preparation worker panicked")??;
        prepared.push(doc);
    }
    prepared.sort_by_key(|p| p.index);
    Ok(prepared)
}

async fn prepare_single_document<M: TextFetcher>(
    job: ValidatedDocJob,
    reflow_pdfs: bool,
    dry_run: bool,
    fetcher: Option<&M>,
) -> Result<PreparedDoc> {
    match job.format {
        DocFormat::Pdf => prepare_pdf_document(job, reflow_pdfs, dry_run, fetcher).await,
        DocFormat::Epub => prepare_epub_document(job, dry_run).await,
        DocFormat::Html => prepare_html_document(job).await,
    }
}

async fn prepare_epub_document(job: ValidatedDocJob, dry_run: bool) -> Result<PreparedDoc> {
    let bytes: Arc<[u8]> = read_file_bounded(&job.source_path, MAX_LOCAL_EPUB_BYTES)
        .await
        .with_context(|| format!("Failed reading EPUB '{}'", job.source_path.display()))?
        .into();
    let sha256_hex = compute_sha256_hex(Arc::clone(&bytes)).await?;
    let (discovered, cover_image) =
        inspect_epub_shared_bytes(Arc::clone(&bytes), !dry_run)
            .await
            .with_context(|| format!("Invalid EPUB '{}'", job.display_path))?;

    let final_title = resolve_document_title(
        job.spec.title.as_deref(),
        discovered.title.as_deref(),
        job.source_path.file_name().and_then(|s| s.to_str()),
        "Untitled Book",
        MAX_IMPORT_TITLE_CHARS,
    );
    let final_creators =
        if job.spec.creators.is_empty() { discovered.authors } else { job.spec.creators.clone() };
    let final_published_at = job.spec.published_at.or(discovered.published_at);
    let final_release_year = job.spec.release_year.or(discovered.release_year);
    let final_summary =
        resolve_document_summary(job.spec.summary.as_deref(), discovered.summary.as_deref());
    let final_doi = job.explicit_doi.or(discovered.doi);
    let final_arxiv_id = job
        .explicit_arxiv_id
        .or(discovered.arxiv_id)
        .or_else(|| final_doi.as_deref().and_then(extract_arxiv_id_from_doi))
        .map(|id| strip_arxiv_version(&id).to_owned());
    let final_isbn = job.explicit_isbn.or(discovered.isbn);

    let identifiers = build_document_identifiers(
        Some(&sha256_hex),
        final_doi.as_deref(),
        final_arxiv_id.as_deref(),
        final_isbn.as_deref(),
        &job.extra_identifiers,
    );

    let entry = UpsertEntryInput {
        id: None,
        kind: Some(job.kind),
        title: final_title,
        creators: final_creators,
        url: job.explicit_url,
        published_at: final_published_at,
        release_year: final_release_year,
        summary: final_summary,
        thumbnail_url: None,
        metadata: job.spec.metadata,
        identifiers,
        parent_collection_id: None,
        parent_position: None,
    };

    Ok(PreparedDoc {
        index: job.index,
        display_path: job.display_path,
        format: DocFormat::Epub,
        doc_bytes: (!dry_run).then_some(bytes),
        cover_image,
        doi: final_doi,
        arxiv_id: final_arxiv_id,
        db_input: LocalDocDbInput {
            entry,
            content_type: ContentType::Epub,
            content_html: None,
            collections: job.spec.collections,
            position: job.spec.position,
            want_to_read: job.spec.want_to_read,
            tags: job.spec.tags,
        },
    })
}

async fn prepare_pdf_document<M: TextFetcher>(
    job: ValidatedDocJob,
    reflow_pdfs: bool,
    dry_run: bool,
    fetcher: Option<&M>,
) -> Result<PreparedDoc> {
    let bytes: Arc<[u8]> = read_file_bounded(&job.source_path, MAX_LOCAL_PDF_BYTES)
        .await
        .with_context(|| format!("Failed reading PDF '{}'", job.source_path.display()))?
        .into();
    if !is_valid_pdf_bytes(&bytes) {
        bail!("File '{}' is not a valid PDF (missing %PDF- header)", job.display_path);
    }
    let sha256_hex = compute_sha256_hex(Arc::clone(&bytes)).await?;

    let discovered = discover_verified_pdf_metadata(
        Arc::clone(&bytes),
        Some(job.source_path.clone()),
        job.explicit_url.clone(),
        DocumentIdentifierHint {
            title: job.spec.title.as_deref(),
            authors: &job.spec.creators,
            release_year: job.spec.release_year,
            doi: job.explicit_doi.as_deref(),
            arxiv_id: job.explicit_arxiv_id.as_deref(),
        },
        fetcher,
    )
    .await;

    let final_title = resolve_document_title(
        job.spec.title.as_deref(),
        discovered.title.as_deref(),
        job.source_path.file_name().and_then(|s| s.to_str()),
        "Untitled Document",
        MAX_IMPORT_TITLE_CHARS,
    );
    let final_creators =
        if job.spec.creators.is_empty() { discovered.authors } else { job.spec.creators.clone() };
    let final_doi = job.explicit_doi.or(discovered.doi);
    let final_arxiv_id = job
        .explicit_arxiv_id
        .or(discovered.arxiv_id)
        .or_else(|| final_doi.as_deref().and_then(extract_arxiv_id_from_doi))
        .map(|id| strip_arxiv_version(&id).to_owned());
    let final_isbn = job.explicit_isbn.or(discovered.isbn);
    let canonical_url = derive_pdf_canonical_url(
        job.explicit_url.as_deref(),
        final_doi.as_deref(),
        final_arxiv_id.as_deref(),
    );
    let content_html = if reflow_pdfs {
        resolve_paper_reader_html(
            final_arxiv_id.as_deref(),
            Some(&job.source_path),
            None,
            Some(&final_title),
            fetcher,
        )
        .await
    } else {
        None
    };
    let identifiers = build_document_identifiers(
        Some(&sha256_hex),
        final_doi.as_deref(),
        final_arxiv_id.as_deref(),
        final_isbn.as_deref(),
        &job.extra_identifiers,
    );

    let entry = UpsertEntryInput {
        id: None,
        kind: Some(job.kind),
        title: final_title,
        creators: final_creators,
        url: canonical_url,
        published_at: job.spec.published_at.or(discovered.published_at),
        release_year: job.spec.release_year.or(discovered.release_year),
        summary: resolve_document_summary(
            job.spec.summary.as_deref(),
            discovered.summary.as_deref(),
        ),
        thumbnail_url: None,
        metadata: job.spec.metadata,
        identifiers,
        parent_collection_id: None,
        parent_position: None,
    };

    Ok(PreparedDoc {
        index: job.index,
        display_path: job.display_path,
        format: DocFormat::Pdf,
        doc_bytes: (!dry_run).then_some(bytes),
        cover_image: None,
        doi: final_doi,
        arxiv_id: final_arxiv_id,
        db_input: LocalDocDbInput {
            entry,
            content_type: ContentType::Pdf,
            content_html,
            collections: job.spec.collections,
            position: job.spec.position,
            want_to_read: job.spec.want_to_read,
            tags: job.spec.tags,
        },
    })
}

async fn prepare_html_document(job: ValidatedDocJob) -> Result<PreparedDoc> {
    let bytes = read_file_bounded(&job.source_path, MAX_LOCAL_HTML_BYTES)
        .await
        .with_context(|| format!("Failed reading HTML '{}'", job.source_path.display()))?;
    let raw_html = String::from_utf8_lossy(&bytes).into_owned();

    let explicit_url_parsed = job.explicit_url.as_deref().and_then(|u| Url::parse(u).ok());
    let fallback_base = explicit_url_parsed.or_else(|| job.explicit_base_url.clone());

    let snap = tokio::task::spawn_blocking(move || {
        HtmlSanitizer::extract_snapshot_with_base(&raw_html, fallback_base.as_ref())
    })
    .await
    .context("HTML snapshot extraction task failed")?;

    let final_url = job
        .explicit_url
        .clone()
        .or_else(|| snap.canonical_url.map(String::from))
        .or_else(|| job.explicit_base_url.as_ref().map(ToString::to_string));

    let final_title = resolve_document_title(
        job.spec.title.as_deref(),
        snap.title.as_deref(),
        job.source_path.file_name().and_then(|s| s.to_str()),
        "Untitled Document",
        MAX_IMPORT_TITLE_CHARS,
    );
    let final_creators =
        if job.spec.creators.is_empty() { snap.authors } else { job.spec.creators.clone() };
    let final_published_at = job.spec.published_at.or(snap.published_at);
    let final_release_year = job.spec.release_year.or(snap.release_year);
    let final_summary =
        resolve_document_summary(job.spec.summary.as_deref(), snap.summary.as_deref());
    let final_doi = job.explicit_doi.or(snap.doi);
    let final_arxiv_id = job
        .explicit_arxiv_id
        .or_else(|| final_url.as_deref().and_then(extract_arxiv_id))
        .or_else(|| final_doi.as_deref().and_then(extract_arxiv_id_from_doi))
        .map(|id| strip_arxiv_version(&id).to_owned());
    let final_isbn = job.explicit_isbn.or(snap.isbn);

    let identifiers = build_document_identifiers(
        None,
        final_doi.as_deref(),
        final_arxiv_id.as_deref(),
        final_isbn.as_deref(),
        &job.extra_identifiers,
    );
    let content_html = (!snap.content_html.trim().is_empty()).then_some(snap.content_html);

    let entry = UpsertEntryInput {
        id: None,
        kind: Some(job.kind),
        title: final_title,
        creators: final_creators,
        url: final_url,
        published_at: final_published_at,
        release_year: final_release_year,
        summary: final_summary,
        thumbnail_url: snap.thumbnail_url,
        metadata: job.spec.metadata,
        identifiers,
        parent_collection_id: None,
        parent_position: None,
    };

    Ok(PreparedDoc {
        index: job.index,
        display_path: job.display_path,
        format: DocFormat::Html,
        doc_bytes: None,
        cover_image: None,
        doi: final_doi,
        arxiv_id: final_arxiv_id,
        db_input: LocalDocDbInput {
            entry,
            content_type: ContentType::Article,
            content_html,
            collections: job.spec.collections,
            position: job.spec.position,
            want_to_read: job.spec.want_to_read,
            tags: job.spec.tags,
        },
    })
}

/// Extracts a public canonical URL from `<link rel="canonical" href="...">` or
/// `<meta property="og:url" content="...">` inside a local HTML document.
#[cfg(test)]
#[must_use]
pub fn extract_canonical_html_url(raw_html: &str) -> Option<Url> {
    extract_canonical_html_url_with_base(raw_html, None)
}

/// Extracts a canonical URL from local HTML, resolving relative `href`s against `fallback_base`.
#[cfg(test)]
#[must_use]
pub fn extract_canonical_html_url_with_base(
    raw_html: &str,
    fallback_base: Option<&Url>,
) -> Option<Url> {
    HtmlSanitizer::extract_snapshot_with_options(
        raw_html,
        fallback_base,
        roche_core::html::ExtractSnapshotOptions {
            include_body_html: false,
            preserve_channel_authors: false,
        },
    )
    .canonical_url
}

async fn compute_sha256_hex(bytes: Arc<[u8]>) -> Result<String> {
    tokio::task::spawn_blocking(move || hex::encode(Sha256::digest(&bytes)))
        .await
        .context("SHA-256 hash task failed")
}
