// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::{fs::File, io::Cursor, path::Path, sync::Mutex};

use roche_core::{
    document_meta::ExtractedDocumentMetadata,
    epub::{
        EpubDocument, EpubError, EpubLinkTarget, EpubMetadata, EpubPackage,
        EpubRenderedChapterBlocks, EpubResource, EpubSearchMatch, is_valid_epub_bytes,
        is_valid_epub_file, parse_epub_asset_path, parse_epub_internal_href,
    },
    html::reader::prepare_epub_inline_html_for_compose,
};

enum FfiEpubInner {
    File(EpubDocument<File>),
    Bytes(EpubDocument<Cursor<Vec<u8>>>),
}

macro_rules! with_doc {
    ($self:expr, |$doc:ident| $body:expr) => {{
        let mut guard = $self.inner.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        match &mut *guard {
            FfiEpubInner::File($doc) => $body,
            FfiEpubInner::Bytes($doc) => $body,
        }
    }};
}

/// Stateful EPUB reading session backed by a local file on disk (preferred on Android to avoid
/// copying large EPUBs across JNI) or an in-memory byte buffer.
///
/// Parses the ZIP central directory, verifies DRM absence, and loads `container.xml` +
/// `package.opf` once on open. Callers should close the handle promptly (e.g. Kotlin `.use {}`).
#[derive(uniffi::Object)]
pub struct FfiEpubDocument {
    inner: Mutex<FfiEpubInner>,
}

#[uniffi::export]
impl FfiEpubDocument {
    /// Opens an EPUB archive directly from a local file path (zero JNI byte copying).
    #[uniffi::constructor]
    pub fn open_file(path: String) -> Result<Self, EpubError> {
        let doc = EpubDocument::open_file(Path::new(&path))?;
        Ok(Self { inner: Mutex::new(FfiEpubInner::File(doc)) })
    }

    /// Opens an EPUB archive from an in-memory byte buffer.
    #[uniffi::constructor]
    pub fn open_bytes(bytes: Vec<u8>) -> Result<Self, EpubError> {
        let doc = EpubDocument::from_owned_bytes(bytes)?;
        Ok(Self { inner: Mutex::new(FfiEpubInner::Bytes(doc)) })
    }

    pub fn package(&self) -> Result<EpubPackage, EpubError> {
        with_doc!(self, |doc| doc.package())
    }

    #[must_use]
    pub fn metadata(&self) -> EpubMetadata {
        with_doc!(self, |doc| doc.metadata().clone())
    }

    #[must_use]
    pub fn document_metadata(&self) -> ExtractedDocumentMetadata {
        with_doc!(self, |doc| doc.metadata().to_document_metadata())
    }

    pub fn extract_cover(&self) -> Result<Option<EpubResource>, EpubError> {
        with_doc!(self, |doc| doc.extract_cover())
    }

    pub fn read_image_resource(&self, archive_path: String) -> Result<EpubResource, EpubError> {
        with_doc!(self, |doc| doc.read_image_resource(&archive_path))
    }

    pub fn render_chapter_blocks(
        &self,
        spine_index: u32,
    ) -> Result<EpubRenderedChapterBlocks, EpubError> {
        with_doc!(self, |doc| doc.render_chapter_blocks(spine_index))
    }

    pub fn compute_spine_weights(&self) -> Result<Vec<u32>, EpubError> {
        with_doc!(self, |doc| doc.compute_spine_weights())
    }

    pub fn search_text(
        &self,
        query: String,
        max_matches: u32,
    ) -> Result<Vec<EpubSearchMatch>, EpubError> {
        with_doc!(self, |doc| {
            doc.search_text(&query, usize::try_from(max_matches).unwrap_or(usize::MAX))
        })
    }
}

#[uniffi::export]
#[must_use]
pub fn epub_is_valid_bytes(bytes: Vec<u8>) -> bool {
    is_valid_epub_bytes(&bytes)
}

#[uniffi::export]
#[must_use]
pub fn epub_is_valid_file(path: String) -> bool {
    is_valid_epub_file(Path::new(&path))
}

#[uniffi::export]
#[must_use]
pub fn epub_parse_internal_href(href: String) -> Option<EpubLinkTarget> {
    parse_epub_internal_href(&href)
}

#[uniffi::export]
#[must_use]
pub fn epub_parse_asset_path(raw_url: String) -> Option<String> {
    parse_epub_asset_path(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn epub_prepare_inline_html_for_compose(
    html_fragment: String,
    mark_background_hex: Option<String>,
) -> String {
    prepare_epub_inline_html_for_compose(&html_fragment, mark_background_hex.as_deref())
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn epub_ffi_helpers_enforce_bounds_and_preserve_spine_links() {
        assert!(!epub_is_valid_bytes(b"plain text".to_vec()));
        assert!(!epub_is_valid_file("/nonexistent/roche/missing.epub".to_owned()));
        assert_eq!(
            epub_parse_internal_href("#epub-spine-3--prose-fn2".to_owned()),
            Some(EpubLinkTarget::Spine { spine_index: 3, fragment: Some("prose-fn2".to_owned()) })
        );
        // Leading zeros and oversized inputs must be rejected.
        assert_eq!(epub_parse_internal_href("#epub-spine-0001".to_owned()), None);
        assert_eq!(epub_parse_internal_href(format!("#epub-spine-{}", "0".repeat(3_000))), None);
        assert_eq!(
            epub_parse_asset_path("epub-asset://OEBPS/Images/fig%201.png".to_owned()).as_deref(),
            Some("OEBPS/Images/fig 1.png")
        );
        assert_eq!(epub_parse_asset_path(format!("epub-asset://{}", "a".repeat(3_000))), None);
        assert!(epub_parse_asset_path("epub-asset://../secret.png".to_owned()).is_none());

        // `epub_prepare_inline_html_for_compose` preserves both `#epub-spine-` and same-chapter
        // `#prose-` links alongside `<mark>`/`<code>`.
        let prepared = epub_prepare_inline_html_for_compose(
            r##"See <mark>note</mark> <code>x</code> <a href="#epub-spine-2--prose-fn1">1</a> <a href="#prose-fn2">2</a>"##
                .to_owned(),
            Some("#ffeeaa".to_owned()),
        );
        assert!(prepared.contains("#epub-spine-2--prose-fn1"), "prepared: {prepared}");
        assert!(prepared.contains("#prose-fn2"), "prepared: {prepared}");
        assert!(prepared.contains("background-color:#ffeeaa"), "prepared: {prepared}");
    }
}
