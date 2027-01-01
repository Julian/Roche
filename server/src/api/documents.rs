use std::sync::Arc;

use axum::{
    Json,
    body::Body,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt as _;
use roche_core::{epub::EpubRenderedChapter, math::strip_inline_math_delimiters};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt as _;

use super::{
    error::{ApiError, ProblemPath, ProblemQuery},
    http_media::{media_response_headers, safe_inline_disposition},
    items::SaveItemResponse,
    views::sanitize_item_detail_for_web,
};
use crate::{
    domain::EntryKind,
    service::{
        EpubPackageResponse, EpubSearchResponse, RocheService, SaveItemOutcome,
        UploadDocumentOptions, UploadedDocKind,
    },
};

const MAGIC_PROBE_BYTES: usize = 5;

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UploadDocumentQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    filename: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    title: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    kind: Option<EntryKind>,
    /// Optional comma-separated list of tags to apply to the uploaded document.
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    tags: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    want_to_read: Option<bool>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct EpubSearchQuery {
    #[serde(default)]
    q: String,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    limit: Option<usize>,
}

fn sniff_uploaded_document_kind(header: &[u8]) -> Result<UploadedDocKind, ApiError> {
    if header.starts_with(b"%PDF-") {
        Ok(UploadedDocKind::Pdf)
    } else if header.len() >= 4 && &header[..4] == b"PK\x03\x04" {
        Ok(UploadedDocKind::Epub)
    } else {
        Err(ApiError::bad_request(
            "Unsupported document format: expected a valid EPUB (.epub) or PDF (.pdf) file",
        ))
    }
}

/// Streams a binary EPUB or PDF upload directly into a private staging file inside `media_dir`,
/// validates magic bytes and per-format size limits incrementally while computing SHA-256, and
/// persists the entry + media atomically.
pub(super) async fn documents_upload(
    State(service): State<Arc<RocheService>>,
    headers: HeaderMap,
    ProblemQuery(q): ProblemQuery<UploadDocumentQuery>,
    body: Body,
) -> Result<(StatusCode, Json<SaveItemResponse>), ApiError> {
    if let Some(content_len) = headers
        .get(header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<u64>().ok())
        && content_len > crate::service::MAX_UPLOAD_EPUB_BYTES
    {
        let max_bytes = crate::service::MAX_UPLOAD_EPUB_BYTES;
        return Err(ApiError::payload_too_large_with_limit(
            format!(
                "Uploaded document exceeds maximum allowed size of {} MiB",
                max_bytes / (1024 * 1024)
            ),
            max_bytes,
        ));
    }
    let _upload_permit = service.try_acquire_document_upload_permit()?;
    let tmp =
        service.media_store().create_private_staging_file("doc-upload").await.map_err(|e| {
            ApiError::internal(anyhow::anyhow!("Failed to create document staging file: {e}"))
        })?;
    let async_std_file = tmp.reopen().map_err(|e| {
        ApiError::internal(anyhow::anyhow!("Failed to open document staging file: {e}"))
    })?;
    let mut writer = tokio::fs::File::from_std(async_std_file);

    let mut stream = body.into_data_stream();
    let mut header_buf: Vec<u8> = Vec::with_capacity(MAGIC_PROBE_BYTES);
    let mut detected_kind: Option<UploadedDocKind> = None;
    let mut total_bytes: u64 = 0;
    let mut hasher = Sha256::new();

    while let Some(chunk_res) = stream.next().await {
        let chunk = chunk_res
            .map_err(|e| ApiError::bad_request(format!("Failed reading upload stream: {e}")))?;
        if chunk.is_empty() {
            continue;
        }
        if detected_kind.is_none() && header_buf.len() < MAGIC_PROBE_BYTES {
            let take = (MAGIC_PROBE_BYTES - header_buf.len()).min(chunk.len());
            header_buf.extend_from_slice(&chunk[..take]);
            if header_buf.len() >= MAGIC_PROBE_BYTES {
                detected_kind = Some(sniff_uploaded_document_kind(&header_buf)?);
            }
        }
        total_bytes = total_bytes.saturating_add(u64::try_from(chunk.len()).unwrap_or(u64::MAX));
        let max_bytes =
            detected_kind.map_or(crate::service::MAX_UPLOAD_EPUB_BYTES, UploadedDocKind::max_bytes);
        if total_bytes > max_bytes {
            return Err(ApiError::payload_too_large_with_limit(
                format!(
                    "Uploaded document exceeds maximum allowed size of {} MiB",
                    max_bytes / (1024 * 1024)
                ),
                max_bytes,
            ));
        }
        hasher.update(&chunk);
        writer.write_all(&chunk).await.map_err(|e| {
            ApiError::internal(anyhow::anyhow!("Failed buffering uploaded document: {e}"))
        })?;
    }

    if total_bytes == 0 {
        return Err(ApiError::bad_request("Uploaded document body cannot be empty"));
    }
    let doc_kind = match detected_kind {
        Some(k) => k,
        None => sniff_uploaded_document_kind(&header_buf)?,
    };
    if total_bytes > doc_kind.max_bytes() {
        return Err(ApiError::payload_too_large_with_limit(
            format!(
                "Uploaded document exceeds maximum allowed size of {} MiB",
                doc_kind.max_bytes() / (1024 * 1024)
            ),
            doc_kind.max_bytes(),
        ));
    }

    writer.flush().await.map_err(|e| {
        ApiError::internal(anyhow::anyhow!("Failed flushing uploaded document: {e}"))
    })?;
    drop(writer);

    let sha256_hex = hex::encode(hasher.finalize());
    let tags = q
        .tags
        .as_deref()
        .map_or_else(Vec::new, |raw| raw.split(',').map(|s| s.trim().to_owned()).collect());
    let opts = UploadDocumentOptions {
        filename: q.filename,
        title: q.title,
        kind: q.kind,
        tags,
        want_to_read: q.want_to_read.unwrap_or(true),
    };

    let SaveItemOutcome { mut detail, was_newly_inserted } =
        service.documents().upload_staged_document(doc_kind, tmp, &sha256_hex, opts).await?;
    let title_plain = strip_inline_math_delimiters(&detail.item.title);
    sanitize_item_detail_for_web(&mut detail);
    let status = if was_newly_inserted { StatusCode::CREATED } else { StatusCode::OK };
    Ok((status, Json(SaveItemResponse { detail, title_plain, was_newly_inserted })))
}

pub(super) async fn item_epub_package_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<EpubPackageResponse>, ApiError> {
    let payload = service.documents().epub_package(&id).await?;
    Ok(Json(payload))
}

pub(super) async fn item_epub_chapter_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath((id, spine_index)): ProblemPath<(String, u32)>,
) -> Result<Json<EpubRenderedChapter>, ApiError> {
    let rendered = service.documents().epub_chapter(&id, spine_index).await?;
    Ok(Json(rendered))
}

pub(super) async fn item_epub_search_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<EpubSearchQuery>,
) -> Result<Json<EpubSearchResponse>, ApiError> {
    let matches = service.documents().epub_search(&id, &q.q, q.limit).await?;
    Ok(Json(EpubSearchResponse { matches }))
}

pub(super) async fn media_epub_asset_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath((media_id, archive_path)): ProblemPath<(String, String)>,
) -> Result<Response, ApiError> {
    let resource = service.documents().read_epub_asset(&media_id, &archive_path).await?;
    let disposition = safe_inline_disposition(&resource.path, "asset");
    let content_len = u64::try_from(resource.bytes.len()).unwrap_or(u64::MAX);
    Ok((
        StatusCode::OK,
        media_response_headers(&resource.media_type, content_len, disposition),
        resource.bytes,
    )
        .into_response())
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
pub mod test_zip {
    fn crc32_ieee(bytes: &[u8]) -> u32 {
        let mut crc: u32 = 0xFFFF_FFFF;
        for &b in bytes {
            crc ^= u32::from(b);
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
            }
        }
        !crc
    }

    pub fn build_stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut cd = Vec::new();
        for &(name, data) in entries {
            let name_bytes = name.as_bytes();
            let offset = u32::try_from(out.len()).unwrap();
            let crc = crc32_ieee(data);
            let size = u32::try_from(data.len()).unwrap();
            let name_len = u16::try_from(name_bytes.len()).unwrap();

            out.extend_from_slice(b"PK\x03\x04");
            out.extend_from_slice(&20u16.to_le_bytes());
            out.extend_from_slice(&0x0800u16.to_le_bytes()); // UTF-8 flag
            out.extend_from_slice(&0u16.to_le_bytes()); // Stored
            out.extend_from_slice(&0u32.to_le_bytes()); // mod time/date
            out.extend_from_slice(&crc.to_le_bytes());
            out.extend_from_slice(&size.to_le_bytes());
            out.extend_from_slice(&size.to_le_bytes());
            out.extend_from_slice(&name_len.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(name_bytes);
            out.extend_from_slice(data);

            cd.extend_from_slice(b"PK\x01\x02");
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&0x0800u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&crc.to_le_bytes());
            cd.extend_from_slice(&size.to_le_bytes());
            cd.extend_from_slice(&size.to_le_bytes());
            cd.extend_from_slice(&name_len.to_le_bytes());
            cd.extend_from_slice(&[0u8; 12]);
            cd.extend_from_slice(&offset.to_le_bytes());
            cd.extend_from_slice(name_bytes);
        }
        let cd_offset = u32::try_from(out.len()).unwrap();
        let cd_size = u32::try_from(cd.len()).unwrap();
        let count = u16::try_from(entries.len()).unwrap();
        out.extend_from_slice(&cd);
        out.extend_from_slice(b"PK\x05\x06");
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&count.to_le_bytes());
        out.extend_from_slice(&count.to_le_bytes());
        out.extend_from_slice(&cd_size.to_le_bytes());
        out.extend_from_slice(&cd_offset.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out
    }

    pub const TINY_PNG: &[u8] = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR";

    pub fn build_sample_server_epub() -> Vec<u8> {
        let container = br#"<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"#;
        let opf = br#"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Frankenstein</dc:title>
    <dc:creator>Mary Shelley</dc:creator>
    <dc:identifier>urn:isbn:978-0-14-143947-1</dc:identifier>
    <dc:date>1818</dc:date>
    <dc:description>The Modern Prometheus.</dc:description>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="cov" href="Images/cover.png" media-type="image/png" properties="cover-image"/>
    <item id="p1" href="Images/plate 1.png" media-type="image/png"/>
    <item id="special" href="Images/a:b%c#1.png" media-type="image/png"/>
    <item id="svg" href="Images/diagram.svg" media-type="image/svg+xml"/>
    <item id="ch1" href="Text/ch01.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="ch1"/></spine>
</package>"#;
        let nav = br#"<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body><nav epub:type="toc"><ol><li><a href="Text/ch01.xhtml">Letter 1</a></li></ol></nav></body></html>"#;
        let ch1 = br#"<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Letter 1</title></head>
<body>
  <h1 id="sec1">Letter 1</h1>
  <p>You will rejoice to hear that no disaster has accompanied the commencement of an enterprise.</p>
  <img src="../Images/plate%201.png" alt="Plate 1"/>
  <img src="../Images/a%3Ab%25c%231.png" alt="Special"/>
  <pre><code class="language-rust">fn main() { let x = 42; }</code></pre>
</body></html>"#;
        build_stored_zip(&[
            ("mimetype", b"application/epub+zip"),
            ("META-INF/container.xml", container),
            ("OEBPS/package.opf", opf),
            ("OEBPS/nav.xhtml", nav),
            ("OEBPS/Images/cover.png", TINY_PNG),
            ("OEBPS/Images/plate 1.png", TINY_PNG),
            ("OEBPS/Images/a:b%c#1.png", TINY_PNG),
            ("OEBPS/Images/diagram.svg", b"<svg xmlns='http://www.w3.org/2000/svg'/>"),
            ("OEBPS/Text/ch01.xhtml", ch1),
        ])
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::time::Duration;

    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use serde_json::Value;
    use tower::ServiceExt as _;
    use url::Url;

    use super::test_zip::{TINY_PNG, build_sample_server_epub, build_stored_zip};
    use crate::{
        api::ApiRoutes, config::Config, content::HttpFetchError, db::Db, ingest::FeedFetcher,
        service::RocheService,
    };

    struct TestEpubFetcher {
        epub_bytes: Vec<u8>,
    }

    impl FeedFetcher for TestEpubFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Ok(String::new()))
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let err = if url.path().contains("download-book") {
                Err(HttpFetchError::DisallowedContentType {
                    url: url.to_string(),
                    mime: "application/epub+zip".to_owned(),
                }
                .into())
            } else {
                Ok(None)
            };
            std::future::ready(err)
        }

        fn fetch_epub(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<Vec<u8>>>> + Send {
            let bytes = self.epub_bytes.clone();
            std::future::ready(Ok(Some(bytes)))
        }
    }

    async fn setup_test_api(
        epub_bytes: Vec<u8>,
    ) -> (axum::Router, RocheService, String, std::path::PathBuf) {
        let temp_dir = std::env::temp_dir().join(format!("roche-doc-api-{}", uuid::Uuid::new_v4()));
        let mut config = Config::default();
        config.storage.media_dir = temp_dir.clone();
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token =
            crate::service::create_device_token(db.auth(), "test-device", 32).await.unwrap();
        let service = RocheService::new(db, TestEpubFetcher { epub_bytes }, config);
        let router = ApiRoutes::router_with_service(service.clone());
        (router, service, token, temp_dir)
    }

    #[tokio::test]
    async fn migration_047_preserves_triggers_and_indexes_for_epub() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let triggers: Vec<String> = sqlx::query_scalar(
            "SELECT name FROM sqlite_master WHERE type = 'trigger' AND (tbl_name IN ('entry_content', 'entry_media') OR name = 'entries_fts_ad') ORDER BY name",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(
            triggers,
            vec![
                "entries_fts_ad",
                "entry_content_fts_ad",
                "entry_content_fts_ai",
                "entry_content_fts_au",
                "entry_content_pk_read_cache_au",
                "entry_content_sync_seq_ad",
                "entry_content_sync_seq_ai",
                "entry_content_sync_seq_au",
                "entry_media_sync_seq_ad",
                "entry_media_sync_seq_ai",
                "entry_media_sync_seq_au",
            ]
        );
        let indexes: Vec<String> = sqlx::query_scalar(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'entry_media' AND name NOT LIKE 'sqlite_autoindex_%' ORDER BY name",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(indexes, vec!["idx_entry_media_local_path", "idx_entry_media_sync_covering"]);
    }

    async fn get_json(app: &axum::Router, token: &str, uri: &str) -> (StatusCode, Value) {
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(uri)
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let status = resp.status();
        let body = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
        let json = serde_json::from_slice(&body).unwrap_or(Value::Null);
        (status, json)
    }

    async fn post_upload(
        app: &axum::Router,
        token: &str,
        uri: &str,
        bytes: Vec<u8>,
    ) -> (StatusCode, Value) {
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(uri)
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::from(bytes))
                    .unwrap(),
            )
            .await
            .unwrap();
        let status = resp.status();
        let body = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
        let json = serde_json::from_slice(&body).unwrap_or(Value::Null);
        (status, json)
    }

    #[tokio::test]
    async fn upload_epub_serves_package_chapter_search_assets_and_position_sync() {
        let epub = build_sample_server_epub();
        let (app, _service, token, temp_dir) = setup_test_api(epub.clone()).await;

        // 1. Upload EPUB -> 201 Created, creates Book + EPUB + extracted cover thumbnail.
        let (status, body) = post_upload(
            &app,
            &token,
            "/api/v1/documents/upload?filename=frankenstein.epub&tags=classics,scifi",
            epub.clone(),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        assert_eq!(body["was_newly_inserted"], true);
        assert_eq!(body["title"], "Frankenstein");
        assert_eq!(body["content_type"], "epub");
        assert_eq!(body["entry_kind"], "book");
        let item_id = body["id"].as_str().unwrap().to_owned();
        let media = body["media"].as_array().unwrap();
        let epub_media_id = media.iter().find(|m| m["media_type"] == "epub").unwrap()["id"]
            .as_str()
            .unwrap()
            .to_owned();
        assert!(media.iter().any(|m| m["media_type"] == "thumbnail"));

        // 2. Idempotent re-upload returns 200 OK with same ID and `was_newly_inserted = false`.
        let (status2, body2) =
            post_upload(&app, &token, "/api/v1/documents/upload?filename=frankenstein.epub", epub)
                .await;
        assert_eq!(status2, StatusCode::OK);
        assert_eq!(body2["id"], item_id);
        assert_eq!(body2["was_newly_inserted"], false);

        // 3. `GET /api/v1/items/{id}/epub/package` returns TOC, spine, weights, and cover_media_id.
        let (pkg_status, pkg) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/epub/package")).await;
        assert_eq!(pkg_status, StatusCode::OK);
        assert_eq!(pkg["media_id"], epub_media_id);
        assert_eq!(pkg["package"]["metadata"]["title"], "Frankenstein");
        assert_eq!(pkg["package"]["toc"][0]["label"], "Letter 1");
        assert!(pkg["spine_weights"][0].as_u64().unwrap() > 10);
        assert!(pkg["cover_media_id"].as_str().is_some());

        // 4. `GET /api/v1/items/{id}/epub/chapters/0` rewrites image prefixes & syntax-highlights code.
        let (ch_status, ch) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/epub/chapters/0")).await;
        assert_eq!(ch_status, StatusCode::OK);
        let html = ch["html"].as_str().unwrap();
        assert!(
            html.contains(&format!(
                "/api/v1/media/{epub_media_id}/epub-asset/OEBPS/Images/plate%201.png"
            )),
            "chapter HTML: {html}"
        );
        assert!(
            html.contains(&format!(
                "/api/v1/media/{epub_media_id}/epub-asset/OEBPS/Images/a%3Ab%25c%231.png"
            )),
            "special chars encoded: {html}"
        );
        assert!(html.contains("syn-kw"), "arborium Rust syntax highlight missing: {html}");

        // Out-of-bounds spine index returns 404.
        let (oob_status, _) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/epub/chapters/99")).await;
        assert_eq!(oob_status, StatusCode::NOT_FOUND);

        // 5. `GET /api/v1/items/{id}/epub/search?q=enterprise` finds the match.
        let (search_status, search) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/epub/search?q=enterprise"))
                .await;
        assert_eq!(search_status, StatusCode::OK);
        assert_eq!(search["matches"].as_array().unwrap().len(), 1);
        assert_eq!(search["matches"][0]["chapter_title"], "Letter 1");

        // 6. `PATCH /api/v1/items/{id}` persists `epub_position` + `read_progress`, visible in `/reader`.
        let patch_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/items/{item_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "read_progress": 0.42,
                            "progress_source": "reader",
                            "epub_position": {
                                "spine_index": 0,
                                "chapter_progress": 0.42,
                                "fragment": "#sec1"
                            }
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(patch_resp.status(), StatusCode::OK);

        let (reader_status, reader) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/reader")).await;
        assert_eq!(reader_status, StatusCode::OK);
        assert_eq!(reader["epub_media_id"], epub_media_id);
        assert_eq!(reader["epub_position"]["spine_index"], 0);
        assert_eq!(reader["epub_position"]["fragment"], "prose-sec1");

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn media_epub_stream_and_asset_endpoint_enforce_security_and_encoding() {
        let epub = build_sample_server_epub();
        let (app, _service, token, temp_dir) = setup_test_api(epub.clone()).await;

        let upload_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/documents/upload?filename=book.epub")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::from(epub))
                    .unwrap(),
            )
            .await
            .unwrap();
        let uploaded: Value =
            serde_json::from_slice(&to_bytes(upload_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        let media = uploaded["media"].as_array().unwrap();
        let epub_media_id = media.iter().find(|m| m["media_type"] == "epub").unwrap()["id"]
            .as_str()
            .unwrap()
            .to_owned();
        let thumb_media_id = media.iter().find(|m| m["media_type"] == "thumbnail").unwrap()["id"]
            .as_str()
            .unwrap()
            .to_owned();

        // Raw EPUB byte-range streaming (`application/epub+zip` + `206 Partial Content`).
        let range_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/v1/media/{epub_media_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::RANGE, "bytes=0-3")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(range_resp.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(range_resp.headers().get(header::CONTENT_TYPE).unwrap(), "application/epub+zip");
        assert_eq!(to_bytes(range_resp.into_body(), 16).await.unwrap().as_ref(), b"PK\x03\x04");

        // Asset serving with spaces, colons, literal `%`, and `#` in archive paths.
        for encoded_path in ["OEBPS/Images/plate%201.png", "OEBPS/Images/a%3Ab%25c%231.png"] {
            let asset_resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .uri(format!("/api/v1/media/{epub_media_id}/epub-asset/{encoded_path}"))
                        .header(header::AUTHORIZATION, format!("Bearer {token}"))
                        .body(Body::empty())
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(asset_resp.status(), StatusCode::OK, "failed path: {encoded_path}");
            assert_eq!(asset_resp.headers().get(header::CONTENT_TYPE).unwrap(), "image/png");
            assert_eq!(
                asset_resp.headers().get(header::X_CONTENT_TYPE_OPTIONS).unwrap(),
                "nosniff"
            );
            assert!(asset_resp.headers().get(header::CONTENT_SECURITY_POLICY).is_some());
            assert_eq!(to_bytes(asset_resp.into_body(), 1024).await.unwrap().as_ref(), TINY_PNG);
        }

        // SVG, traversal, missing entry, and non-EPUB media ID must all fail closed.
        for (uri, expected_status) in [
            (
                format!("/api/v1/media/{epub_media_id}/epub-asset/OEBPS/Images/diagram.svg"),
                StatusCode::BAD_REQUEST,
            ),
            (
                format!("/api/v1/media/{epub_media_id}/epub-asset/%2e%2e/secret.png"),
                StatusCode::BAD_REQUEST,
            ),
            (
                format!("/api/v1/media/{epub_media_id}/epub-asset/OEBPS/Images/missing.png"),
                StatusCode::NOT_FOUND,
            ),
            (
                format!("/api/v1/media/{thumb_media_id}/epub-asset/OEBPS/Images/cover.png"),
                StatusCode::NOT_FOUND,
            ),
        ] {
            let r = app
                .clone()
                .oneshot(
                    Request::builder()
                        .uri(&uri)
                        .header(header::AUTHORIZATION, format!("Bearer {token}"))
                        .body(Body::empty())
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(r.status(), expected_status, "uri={uri}");
        }

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn upload_handles_pdf_and_rejects_drm_or_invalid_files() {
        let (app, _service, token, temp_dir) = setup_test_api(Vec::new()).await;

        // Valid minimal PDF upload succeeds through the exact same unified endpoint.
        let pdf = b"%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n";
        let pdf_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/documents/upload?filename=attention_paper.pdf")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::from(pdf.as_slice()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(pdf_resp.status(), StatusCode::CREATED);
        let pdf_body: Value =
            serde_json::from_slice(&to_bytes(pdf_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        assert_eq!(pdf_body["content_type"], "pdf");
        assert_eq!(pdf_body["entry_kind"], "paper");
        assert_eq!(pdf_body["title"], "attention paper");

        // DRM-encrypted EPUB is rejected cleanly with 400.
        let drm_epub = build_stored_zip(&[
            ("mimetype", b"application/epub+zip"),
            (
                "META-INF/container.xml",
                br#"<container><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#,
            ),
            (
                "META-INF/encryption.xml",
                br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/><enc:CipherData><enc:CipherReference URI="OEBPS/ch1.xhtml"/></enc:CipherData></enc:EncryptedData></encryption>"#,
            ),
            (
                "OEBPS/package.opf",
                br#"<package version="3.0"><metadata/><manifest><item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"#,
            ),
            ("OEBPS/ch1.xhtml", b"<html><body><p>locked</p></body></html>"),
        ]);
        let drm_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/documents/upload?filename=locked.epub")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::from(drm_epub))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(drm_resp.status(), StatusCode::BAD_REQUEST);
        let drm_txt =
            String::from_utf8(to_bytes(drm_resp.into_body(), 64 * 1024).await.unwrap().to_vec())
                .unwrap();
        assert!(drm_txt.contains("DRM-encrypted"), "drm error body: {drm_txt}");

        // Invalid magic bytes & empty body rejected with 400.
        for bad in [b"".as_slice(), b"not a pdf or epub".as_slice()] {
            let r = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/api/v1/documents/upload")
                        .header(header::AUTHORIZATION, format!("Bearer {token}"))
                        .body(Body::from(bad))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(r.status(), StatusCode::BAD_REQUEST);
        }

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn save_url_ingests_direct_epub_and_auto_upgrades_extensionless_epub_mime() {
        let epub = build_sample_server_epub();
        let (app, service, token, temp_dir) = setup_test_api(epub).await;

        let mut saved_items = Vec::new();
        for url in [
            "https://books.example.org/files/frankenstein.epub",
            "https://books.example.org/download-book/84",
        ] {
            let save_resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/api/v1/items/save")
                        .header(header::AUTHORIZATION, format!("Bearer {token}"))
                        .header(header::CONTENT_TYPE, "application/json")
                        .body(Body::from(serde_json::json!({ "url": url }).to_string()))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(save_resp.status(), StatusCode::CREATED);
            let saved: Value = serde_json::from_slice(
                &to_bytes(save_resp.into_body(), 1024 * 1024).await.unwrap(),
            )
            .unwrap();
            saved_items.push((url, saved["id"].as_str().unwrap().to_owned()));
        }

        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);

        for (url, item_id) in saved_items {
            let detail = service.items().get(&item_id).await.unwrap();
            assert_eq!(detail.item.content_type, crate::domain::ContentType::Epub, "url={url}");
            assert_eq!(detail.item.entry_kind, crate::domain::EntryKind::Book, "url={url}");
            assert_eq!(detail.item.title, "Frankenstein", "url={url}");
            assert!(
                detail.media.iter().any(|m| m.media_type == crate::domain::MediaType::Epub),
                "missing epub media for {url}"
            );
            assert!(
                detail.media.iter().any(|m| m.media_type == crate::domain::MediaType::Thumbnail),
                "missing cover thumbnail for {url}"
            );
        }

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn upload_spoofed_zip_oversized_header_replacement_and_merged_id() {
        let epub = build_sample_server_epub();
        let (app, service, token, temp_dir) = setup_test_api(epub.clone()).await;

        // 1. Spoofed non-EPUB ZIP (`PK\x03\x04`, missing container.xml) -> 400 (not 404).
        let fake_zip = build_stored_zip(&[("hello.txt", b"not an epub")]);
        let (bad_st, _) = post_upload(&app, &token, "/api/v1/documents/upload", fake_zip).await;
        assert_eq!(bad_st, StatusCode::BAD_REQUEST);

        // 2. Oversized Content-Length fast-rejects with 413 + max_bytes.
        let oversized = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/documents/upload")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(
                        header::CONTENT_LENGTH,
                        (crate::service::MAX_UPLOAD_EPUB_BYTES + 1).to_string(),
                    )
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(oversized.status(), StatusCode::PAYLOAD_TOO_LARGE);

        // 3. Upload EPUB v1, then upload modified EPUB v2 with same ISBN -> replaces stored file.
        let (st1, b1) = post_upload(&app, &token, "/api/v1/documents/upload", epub).await;
        assert_eq!(st1, StatusCode::CREATED);
        let item_id = b1["id"].as_str().unwrap().to_owned();

        let epub_v2 = build_stored_zip(&[
            ("mimetype", b"application/epub+zip"),
            (
                "META-INF/container.xml",
                br#"<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#,
            ),
            (
                "package.opf",
                br#"<package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Frankenstein</dc:title><dc:identifier>urn:isbn:978-0-14-143947-1</dc:identifier></metadata><manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"#,
            ),
            (
                "c1.xhtml",
                b"<html xmlns='http://www.w3.org/1999/xhtml'><body><p>Revised Second Edition</p></body></html>",
            ),
        ]);
        let (st2, b2) = post_upload(&app, &token, "/api/v1/documents/upload", epub_v2).await;
        assert_eq!(st2, StatusCode::OK);
        assert_eq!(b2["id"], item_id);
        let (ch_st, ch) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/epub/chapters/0")).await;
        assert_eq!(ch_st, StatusCode::OK);
        assert!(ch["html"].as_str().unwrap().contains("Revised Second Edition"));

        // 4. Folding EPUB duplicate into existing Article upgrades content_type & merged ID resolves.
        let (target_article, _) = service
            .db()
            .items()
            .save_manual_with_tags(
                &Url::parse("https://books.example.org/notes").unwrap(),
                "Notes",
                &[],
            )
            .await
            .unwrap();
        service.db().catalog().merge_entries(&item_id, &target_article.id).await.unwrap();
        let merged_detail = service.items().get(&target_article.id).await.unwrap();
        assert_eq!(merged_detail.item.content_type, crate::domain::ContentType::Epub);
        let (pkg_st, _) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/epub/package")).await;
        assert_eq!(pkg_st, StatusCode::OK);

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn epub_reader_suppresses_summary_minutes_and_position_patch_edges() {
        let epub = build_sample_server_epub();
        let (app, service, token, temp_dir) = setup_test_api(epub.clone()).await;
        let (st, b1) = post_upload(&app, &token, "/api/v1/documents/upload", epub).await;
        assert_eq!(st, StatusCode::CREATED);
        let item_id = b1["id"].as_str().unwrap().to_owned();

        // Reader suppresses bogus summary reading_minutes for EPUBs.
        let (r_st, reader) =
            get_json(&app, &token, &format!("/api/v1/items/{item_id}/reader")).await;
        assert_eq!(r_st, StatusCode::OK);
        assert!(reader["reading_minutes"].is_null(), "EPUB reader must not show summary min read");

        // Long 125-char fragment round-trips & identical PATCH does not churn sync_seq.
        let long_frag = "x".repeat(125);
        let patch_body = serde_json::json!({
            "epub_position": { "spine_index": 0, "chapter_progress": 0.5, "fragment": long_frag }
        })
        .to_string();
        for expected_bump in [true, false] {
            let before_seq: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
                .bind(&item_id)
                .fetch_one(service.db().pool())
                .await
                .unwrap();
            let p = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("PATCH")
                        .uri(format!("/api/v1/items/{item_id}"))
                        .header(header::AUTHORIZATION, format!("Bearer {token}"))
                        .header(header::CONTENT_TYPE, "application/json")
                        .body(Body::from(patch_body.clone()))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(p.status(), StatusCode::OK);
            let after_seq: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
                .bind(&item_id)
                .fetch_one(service.db().pool())
                .await
                .unwrap();
            assert_eq!(after_seq > before_seq, expected_bump);
        }
        let (_, r2) = get_json(&app, &token, &format!("/api/v1/items/{item_id}/reader")).await;
        assert_eq!(r2["epub_position"]["fragment"], format!("prose-{}", "x".repeat(125)));

        // Out-of-range chapter_progress returns 400 Bad Request (consistent with read_progress).
        let bad_prog = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/items/{item_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "epub_position": { "spine_index": 0, "chapter_progress": 1.5 }
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(bad_prog.status(), StatusCode::BAD_REQUEST);

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn undo_inline_queue_deletes_epub_and_remote_drm_records_fetch_error() {
        let epub = build_sample_server_epub();
        let (app, service, token, temp_dir) = setup_test_api(epub).await;

        let save_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/items/save")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({ "url": "https://books.example.org/undo.epub" })
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(save_resp.status(), StatusCode::CREATED);
        let saved: Value =
            serde_json::from_slice(&to_bytes(save_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        let item_id = saved["id"].as_str().unwrap().to_owned();
        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);

        let undo_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(format!("/api/v1/items/{item_id}/undo-queue"))
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"was_newly_inserted":true}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(undo_resp.status(), StatusCode::OK);
        let undo_json: Value =
            serde_json::from_slice(&to_bytes(undo_resp.into_body(), 64 * 1024).await.unwrap())
                .unwrap();
        assert_eq!(undo_json["deleted_entry"], true);
        assert!(service.db().catalog().get_entry(&item_id).await.unwrap().is_none());
        let _ = tokio::fs::remove_dir_all(&temp_dir).await;

        // Remote DRM-encrypted EPUB records a sanitized fetch_error on the entry.
        let drm_epub = build_stored_zip(&[
            ("mimetype", b"application/epub+zip"),
            ("META-INF/container.xml", br#"<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="p.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#),
            ("META-INF/encryption.xml", br#"<encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><EncryptedData><CipherData><CipherReference URI="c.xhtml"/></CipherData></EncryptedData></encryption>"#),
            ("p.opf", br#"<package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Locked</dc:title></metadata><manifest><item id="c" href="c.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c"/></spine></package>"#),
            ("c.xhtml", b"encrypted"),
        ]);
        let (drm_app, drm_service, drm_token, drm_tmp) = setup_test_api(drm_epub).await;
        let drm_save = drm_app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/items/save")
                    .header(header::AUTHORIZATION, format!("Bearer {drm_token}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({ "url": "https://books.example.org/locked.epub" })
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        let drm_saved: Value =
            serde_json::from_slice(&to_bytes(drm_save.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        let drm_id = drm_saved["id"].as_str().unwrap().to_owned();
        assert!(drm_service.shutdown_background_tasks(Duration::from_secs(5)).await);
        let drm_entry = drm_service.db().catalog().get_entry(&drm_id).await.unwrap().unwrap();
        let drm_meta_str = drm_entry.metadata.to_string();
        assert!(
            drm_meta_str.contains("DRM-encrypted"),
            "expected fetch_error recording DRM rejection, got: {drm_meta_str}"
        );
        let _ = tokio::fs::remove_dir_all(&drm_tmp).await;
    }

    struct PanicOnBinaryEpubTextFetcher;

    impl crate::content::TextFetcher for PanicOnBinaryEpubTextFetcher {
        fn fetch_text_classified<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> std::pin::Pin<
            Box<
                dyn std::future::Future<
                        Output = std::result::Result<String, crate::content::TextFetchError>,
                    > + Send
                    + 'a,
            >,
        > {
            let u = url.to_string();
            Box::pin(async move {
                assert!(
                    !u.contains("download-book"),
                    "fetch_text must never be called on binary EPUB URL: {u}"
                );
                Err(crate::content::TextFetchError::Failed)
            })
        }
    }

    #[tokio::test]
    async fn refresh_metadata_skips_binary_html_and_protects_user_edited_cover() {
        let epub = build_sample_server_epub();
        let (app, service, token, temp_dir) = setup_test_api(epub).await;
        let save_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/items/save")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({ "url": "https://books.example.org/download-book/84" })
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        let saved: Value =
            serde_json::from_slice(&to_bytes(save_resp.into_body(), 1024 * 1024).await.unwrap())
                .unwrap();
        let item_id = saved["id"].as_str().unwrap().to_owned();
        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);

        // Simulate user clearing cover + stamping edited_hlc.
        let thumbs: Vec<_> = service
            .db()
            .media()
            .list_for_item(&item_id)
            .await
            .unwrap()
            .into_iter()
            .filter(|m| m.media_type == crate::domain::MediaType::Thumbnail)
            .collect();
        let _ = crate::service::unlink_and_delete_media_rows(
            service.db(),
            &service.media_store(),
            thumbs,
        )
        .await
        .unwrap();
        service
            .db()
            .catalog()
            .update_entry(
                &item_id,
                &crate::db::UpdateEntryInput {
                    title: Some("Frankenstein (Custom)".to_owned()),
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        let mut detail = service.db().catalog().get_entry_detail(&item_id).await.unwrap().unwrap();
        crate::service::enrich_document_detail_with_fetcher(
            &service,
            &mut detail,
            Some(&PanicOnBinaryEpubTextFetcher),
            false,
        )
        .await;

        let media_after = service.db().media().list_for_item(&item_id).await.unwrap();
        assert!(
            !media_after.iter().any(|m| m.media_type == crate::domain::MediaType::Thumbnail),
            "Refresh Metadata must not overwrite user-edited/cleared cover"
        );

        // Catalog Book with direct .epub URL (no initial entry_content) becomes reader-openable
        // after Refresh Metadata fetches & stores the remote EPUB.
        let catalog_book = service
            .db()
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(crate::domain::EntryKind::Book),
                title: "Catalog Book".to_owned(),
                url: Some("https://books.example.org/files/catalog-frankenstein.epub".to_owned()),
                ..Default::default()
            })
            .await
            .unwrap();
        let mut cat_detail =
            service.db().catalog().get_entry_detail(&catalog_book.id).await.unwrap().unwrap();
        crate::service::enrich_document_detail_with_fetcher(
            &service,
            &mut cat_detail,
            Some(&PanicOnBinaryEpubTextFetcher),
            false,
        )
        .await;
        let (pkg_st, _) =
            get_json(&app, &token, &format!("/api/v1/items/{}/epub/package", catalog_book.id))
                .await;
        assert_eq!(pkg_st, StatusCode::OK, "refreshed catalog Book EPUB must open in EPUB reader");
        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    async fn sync_entries_between(
        from: &Db,
        to: &Db,
        from_peer: &str,
        to_peer: &str,
        since_seq: i64,
    ) -> crate::db::PeerSyncResponse {
        let (pull, _) = from
            .sync()
            .merge_peer_state(&crate::db::PeerSyncRequest {
                peer_id: to_peer.to_owned(),
                since_seq,
                ..Default::default()
            })
            .await
            .unwrap();
        let _ = to
            .sync()
            .merge_peer_state(&crate::db::PeerSyncRequest {
                peer_id: from_peer.to_owned(),
                entries: pull.entries.clone(),
                collection_entries: pull.collection_entries.clone(),
                ..Default::default()
            })
            .await
            .unwrap();
        pull
    }

    #[tokio::test]
    async fn peer_sync_converges_extensionless_epub_promotion_and_clamps_rogue_position_hlc() {
        let db_a = Db::connect("sqlite::memory:").await.unwrap();
        let db_b = Db::connect("sqlite::memory:").await.unwrap();
        let url = Url::parse("https://books.example.org/download-book/84").unwrap();

        // 1. Peer A initially saves extension-less URL as Article and syncs to Peer B.
        let (item_a, _) =
            db_a.items().save_manual_with_tags(&url, url.as_str(), &[]).await.unwrap();
        let pull_1 = sync_entries_between(&db_a, &db_b, "peer-a", "peer-b", 0).await;
        assert_eq!(
            db_b.items().get(&item_a.id).await.unwrap().unwrap().entry_kind,
            crate::domain::EntryKind::Article
        );

        // 2. Peer A promotes to EPUB Book + saves reading position, then syncs to Peer B.
        let meta = roche_core::document_meta::ExtractedDocumentMetadata {
            title: Some("Frankenstein".to_owned()),
            authors: vec!["Mary Shelley".to_owned()],
            ..Default::default()
        };
        assert!(db_a.items().promote_entry_to_epub(&item_a.id, &meta).await.unwrap());
        let pos_a = roche_core::crdt::EpubReadingPosition {
            spine_index: 2,
            chapter_progress: 0.35,
            fragment: Some("#ch2".to_owned()),
            updated_hlc: None,
        };
        assert!(
            db_a.items()
                .update_with_source_and_epub_position(
                    &item_a.id,
                    None,
                    None,
                    Some(0.35),
                    crate::db::ReadAtPatch::Unchanged,
                    Some(crate::domain::ProgressSource::Reader),
                    Some(&pos_a),
                )
                .await
                .unwrap()
        );
        let pull_2 = sync_entries_between(&db_a, &db_b, "peer-a", "peer-b", pull_1.sync_seq).await;
        let b_promoted = db_b.items().get(&item_a.id).await.unwrap().unwrap();
        assert_eq!(b_promoted.entry_kind, crate::domain::EntryKind::Book);
        assert_eq!(b_promoted.content_type, crate::domain::ContentType::Epub);
        assert_eq!(b_promoted.title, "Frankenstein");

        // 3. Rogue future-skewed epub_position.updated_hlc is drift-clamped and overridden by local save.
        let mut rogue_entry = pull_2.entries.iter().find(|e| e.id == item_a.id).unwrap().clone();
        rogue_entry.metadata = Some(serde_json::json!({
            "epub_position": {
                "spine_index": 9,
                "chapter_progress": 0.9,
                "updated_hlc": "999999999999999-ffff-rogue"
            }
        }));
        let _ = db_b
            .sync()
            .merge_peer_state(&crate::db::PeerSyncRequest {
                peer_id: "rogue-peer".to_owned(),
                entries: vec![rogue_entry],
                ..Default::default()
            })
            .await
            .unwrap();
        let local_pos = roche_core::crdt::EpubReadingPosition {
            spine_index: 4,
            chapter_progress: 0.6,
            fragment: None,
            updated_hlc: None,
        };
        assert!(
            db_b.items()
                .update_with_source_and_epub_position(
                    &item_a.id,
                    None,
                    None,
                    Some(0.6),
                    crate::db::ReadAtPatch::Unchanged,
                    Some(crate::domain::ProgressSource::Reader),
                    Some(&local_pos),
                )
                .await
                .unwrap()
        );
        let b_entry = db_b.catalog().get_entry(&item_a.id).await.unwrap().unwrap();
        let final_pos =
            roche_core::crdt::extract_epub_position_from_value(Some(&b_entry.metadata)).unwrap();
        assert_eq!(final_pos.spine_index, 4, "local update must dominate drift-clamped rogue HLC");
    }
}
