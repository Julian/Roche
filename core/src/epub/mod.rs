mod archive;
mod chapter;
mod container;
mod opf;
#[cfg(test)]
mod tests;
mod toc;

use std::{
    collections::HashMap,
    fs::File,
    io::{Cursor, Read, Seek},
    path::Path,
};

use serde::{Deserialize, Serialize};
use thiserror::Error;

pub use self::archive::{
    MAX_EPUB_ARCHIVE_BYTES, MAX_EPUB_CHAPTER_BYTES, MAX_EPUB_IMAGE_BYTES, MAX_EPUB_XML_ENTRY_BYTES,
    is_valid_epub_bytes, is_valid_epub_file,
};
pub(crate) use self::archive::{encode_epub_archive_path, normalize_epub_archive_path};
use self::{
    archive::{
        EpubArchive, MAX_EPUB_ARCHIVE_PATH_BYTES, normalize_raster_image_media_type,
        normalize_zip_entry_name, sniff_raster_image_media_type,
    },
    chapter::{
        compute_spine_weights_from_archive, render_chapter_from_archive, search_epub_in_archive,
    },
    container::parse_container_rootfile,
    opf::{ParsedOpf, parse_opf_package},
    toc::parse_toc_and_landmarks,
};
#[cfg(any(feature = "uniffi", test))]
use crate::html::reader::{ParsedArticleDocument, parse_epub_chapter_article_document};
use crate::{
    UtcDateTime,
    document_meta::{ExtractedDocumentMetadata, extract_arxiv_id_from_text, normalize_doi},
    html::{policy::normalize_prose_id, reader::CodeHighlightHook},
};

/// Internal URI scheme used in sanitized EPUB chapter HTML/blocks for archive-resident images
/// when no HTTP `asset_url_prefix` is supplied (e.g. Android Coil ZIP-backed fetcher).
pub const EPUB_ASSET_SCHEME: &str = "epub-asset://";

/// Internal fragment prefix used in sanitized EPUB chapter HTML for cross-chapter spine links
/// (`#epub-spine-<index>` or `#epub-spine-<index>--prose-<fragment>`).
pub const EPUB_SPINE_HREF_PREFIX: &str = "#epub-spine-";

pub(super) const CONTAINER_XML_PATH: &str = "META-INF/container.xml";

#[derive(Debug, Clone, PartialEq, Eq, Error)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Error))]
pub enum EpubError {
    #[error("EPUB archive exceeds maximum size of {max_bytes} bytes")]
    TooLarge { max_bytes: u64 },

    #[error("Invalid EPUB archive: {0}")]
    InvalidArchive(String),

    #[error("DRM-encrypted EPUB files are not supported")]
    EncryptedDrm,

    #[error("Blocked external XML DTD/entity reference inside EPUB")]
    ExternalDtdBlocked,

    #[error("EPUB entry '{path}' exceeds maximum decompressed size of {max_bytes} bytes")]
    EntryTooLarge { path: String, max_bytes: u64 },

    #[error("EPUB archive exceeds maximum entry count of {max_entries}")]
    TooManyEntries { max_entries: u32 },

    #[error("Required EPUB archive entry missing: {0}")]
    MissingEntry(String),

    #[error("Invalid EPUB archive path: {0}")]
    InvalidPath(String),

    #[error("Malformed XML in EPUB entry '{path}': {reason}")]
    MalformedXml { path: String, reason: String },

    #[error("EPUB spine index {index} out of bounds (spine length {count})")]
    InvalidSpineIndex { index: u32, count: u32 },

    #[error("Unsupported media type '{media_type}' for EPUB resource '{path}'")]
    UnsupportedMediaType { path: String, media_type: String },
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "lowercase")]
pub enum EpubVersion {
    Epub2,
    Epub3,
    #[default]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubIdentifier {
    pub scheme: Option<String>,
    pub value: String,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubMetadata {
    pub title: Option<String>,
    pub subtitle: Option<String>,
    pub authors: Vec<String>,
    pub contributors: Vec<String>,
    pub description: Option<String>,
    pub publisher: Option<String>,
    pub language: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub isbn: Option<String>,
    pub identifiers: Vec<EpubIdentifier>,
    pub subjects: Vec<String>,
    pub series_name: Option<String>,
    pub series_index: Option<String>,
    pub cover_path: Option<String>,
    pub cover_media_type: Option<String>,
    pub epub_version: EpubVersion,
}

impl EpubMetadata {
    /// Converts EPUB OPF metadata into Roche's unified [`ExtractedDocumentMetadata`] contract,
    /// including any DOI or arXiv identifier declared in OPF `<dc:identifier>`.
    #[must_use]
    pub fn to_document_metadata(&self) -> ExtractedDocumentMetadata {
        let title = match (&self.title, &self.subtitle) {
            (Some(t), Some(sub))
                if !sub.is_empty()
                    && !t.to_ascii_lowercase().contains(&sub.to_ascii_lowercase()) =>
            {
                Some(format!("{t}: {sub}"))
            }
            (Some(t), _) => Some(t.clone()),
            (None, Some(sub)) => Some(sub.clone()),
            (None, None) => None,
        };
        let doi = self.identifiers.iter().find_map(|id| normalize_doi(&id.value));
        let arxiv_id = self.identifiers.iter().find_map(|id| extract_arxiv_id_from_text(&id.value));
        ExtractedDocumentMetadata {
            title,
            authors: self.authors.clone(),
            published_at: self.published_at,
            release_year: self.release_year,
            summary: self.description.clone(),
            doi,
            arxiv_id,
            isbn: self.isbn.clone(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubSpineItem {
    pub index: u32,
    pub idref: String,
    pub path: String,
    pub media_type: String,
    pub linear: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubTocEntry {
    pub index: u32,
    pub parent_index: Option<u32>,
    pub depth: u32,
    pub label: String,
    pub href: Option<String>,
    pub spine_index: Option<u32>,
    pub fragment: Option<String>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubLandmarks {
    pub bodymatter_spine_index: Option<u32>,
    pub toc_spine_index: Option<u32>,
    pub cover_spine_index: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubPackage {
    pub package_path: String,
    pub metadata: EpubMetadata,
    pub spine: Vec<EpubSpineItem>,
    pub toc: Vec<EpubTocEntry>,
    pub landmarks: EpubLandmarks,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubResource {
    pub path: String,
    pub media_type: String,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct EpubChapterRenderOptions {
    /// Optional safe URL prefix (e.g. `"/api/v1/media/{id}/epub-asset/"`) used for internal image
    /// `src` attributes. When `None`, emits `epub-asset://<percent-encoded-archive-path>`.
    pub asset_url_prefix: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubRenderedChapter {
    pub spine_index: u32,
    pub path: String,
    pub title: Option<String>,
    pub html: String,
    pub plain_char_count: u32,
    pub word_count: u32,
    pub reading_minutes: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum EpubLinkTarget {
    SameChapter { fragment: String },
    Spine { spine_index: u32, fragment: Option<String> },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubSearchMatch {
    pub spine_index: u32,
    pub chapter_title: Option<String>,
    pub snippet: String,
    pub char_offset: u32,
}

#[cfg(any(feature = "uniffi", test))]
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubRenderedChapterBlocks {
    pub spine_index: u32,
    pub path: String,
    pub title: Option<String>,
    pub document: ParsedArticleDocument,
    pub plain_char_count: u32,
    pub word_count: u32,
    pub reading_minutes: Option<u32>,
}

/// Stateful, seekable EPUB reading session backed by any `Read + Seek` source (`File`,
/// `Cursor<&[u8]>`, `Cursor<Vec<u8>>`).
///
/// Parses the ZIP central directory, verifies DRM absence, and loads `container.xml` +
/// `package.opf` once on open, then lazily caches TOC/landmarks and spine progress weights across
/// chapter turns, inline image fetches, and in-book searches.
pub struct EpubDocument<R: Read + Seek> {
    archive: EpubArchive<R>,
    opf: ParsedOpf,
    cached_toc: Option<(Vec<EpubTocEntry>, EpubLandmarks)>,
    cached_spine_weights: Option<Vec<u32>>,
}

impl EpubDocument<File> {
    /// Opens an EPUB file on disk without loading the entire archive into memory, rejecting
    /// non-regular files and archives exceeding [`MAX_EPUB_ARCHIVE_BYTES`].
    pub fn open_file(path: &Path) -> Result<Self, EpubError> {
        let pre_meta = std::fs::metadata(path)
            .map_err(|err| EpubError::InvalidArchive(format!("{}: {err}", path.display())))?;
        if !pre_meta.is_file() {
            return Err(EpubError::InvalidArchive(format!(
                "Path '{}' is not a regular file",
                path.display()
            )));
        }
        if pre_meta.len() > MAX_EPUB_ARCHIVE_BYTES as u64 {
            return Err(EpubError::TooLarge { max_bytes: MAX_EPUB_ARCHIVE_BYTES as u64 });
        }
        let file = File::open(path)
            .map_err(|err| EpubError::InvalidArchive(format!("{}: {err}", path.display())))?;
        let fd_meta = file
            .metadata()
            .map_err(|err| EpubError::InvalidArchive(format!("{}: {err}", path.display())))?;
        if !fd_meta.is_file() {
            return Err(EpubError::InvalidArchive(format!(
                "Path '{}' is not a regular file",
                path.display()
            )));
        }
        if fd_meta.len() > MAX_EPUB_ARCHIVE_BYTES as u64 {
            return Err(EpubError::TooLarge { max_bytes: MAX_EPUB_ARCHIVE_BYTES as u64 });
        }
        Self::from_reader(file)
    }
}

impl<'a> EpubDocument<Cursor<&'a [u8]>> {
    /// Opens an EPUB from an in-memory byte slice.
    pub fn from_bytes(bytes: &'a [u8]) -> Result<Self, EpubError> {
        Self::from_reader(Cursor::new(bytes))
    }
}

impl EpubDocument<Cursor<Vec<u8>>> {
    /// Opens an EPUB from an owned in-memory byte buffer.
    pub fn from_owned_bytes(bytes: Vec<u8>) -> Result<Self, EpubError> {
        Self::from_reader(Cursor::new(bytes))
    }
}

impl<R: Read + Seek> EpubDocument<R> {
    /// Opens an EPUB from any seekable reader, enforcing ZIP limits, DRM absence, and valid OPF.
    pub fn from_reader(reader: R) -> Result<Self, EpubError> {
        let mut archive = EpubArchive::open_reader(reader)?;
        archive.verify_no_content_drm()?;
        let container_xml = archive.read_text_bounded(
            CONTAINER_XML_PATH,
            MAX_EPUB_XML_ENTRY_BYTES,
            Some("application/xml"),
        )?;
        let package_path = parse_container_rootfile(&archive, &container_xml)?;
        let opf_xml = archive.read_text_bounded(
            &package_path,
            MAX_EPUB_XML_ENTRY_BYTES,
            Some("application/oebps-package+xml"),
        )?;
        let opf = parse_opf_package(&mut archive, &package_path, &opf_xml)?;
        Ok(Self { archive, opf, cached_toc: None, cached_spine_weights: None })
    }

    #[must_use]
    pub const fn metadata(&self) -> &EpubMetadata {
        &self.opf.metadata
    }

    #[must_use]
    pub fn spine(&self) -> &[EpubSpineItem] {
        &self.opf.spine
    }

    #[must_use]
    pub fn package_path(&self) -> &str {
        &self.opf.package_path
    }

    fn ensure_toc_loaded(&mut self) -> Result<&(Vec<EpubTocEntry>, EpubLandmarks), EpubError> {
        if self.cached_toc.is_none() {
            let parsed = parse_toc_and_landmarks(&mut self.archive, &self.opf)?;
            self.cached_toc = Some(parsed);
        }
        self.cached_toc.as_ref().ok_or_else(|| {
            EpubError::InvalidArchive("Internal TOC cache unexpectedly empty".to_owned())
        })
    }

    /// Returns the parsed package summary (metadata, spine, TOC, and landmarks).
    pub fn package(&mut self) -> Result<EpubPackage, EpubError> {
        let (toc, landmarks) = self.ensure_toc_loaded()?.clone();
        Ok(EpubPackage {
            package_path: self.opf.package_path.clone(),
            metadata: self.opf.metadata.clone(),
            spine: self.opf.spine.clone(),
            toc,
            landmarks,
        })
    }

    /// Extracts the EPUB's raster cover image (if present), verifying its raster magic bytes.
    pub fn extract_cover(&mut self) -> Result<Option<EpubResource>, EpubError> {
        let Some(cover_path) = self.opf.metadata.cover_path.clone() else {
            return Ok(None);
        };
        let img_bytes = self.archive.read_entry_bounded(&cover_path, MAX_EPUB_IMAGE_BYTES)?;
        let Some(sniffed_mt) = sniff_raster_image_media_type(&img_bytes) else {
            return Err(EpubError::UnsupportedMediaType {
                path: cover_path,
                media_type: self
                    .opf
                    .metadata
                    .cover_media_type
                    .clone()
                    .unwrap_or_else(|| "unknown".to_owned()),
            });
        };
        Ok(Some(EpubResource {
            path: cover_path,
            media_type: sniffed_mt.to_owned(),
            bytes: img_bytes,
        }))
    }

    /// Reads an archive-resident raster image resource by its decoded normalized archive path,
    /// rejecting path traversal, non-raster declared MIME types, spoofed non-raster bytes (such
    /// as HTML/SVG renamed to `.png`), and oversized entries.
    pub fn read_image_resource(&mut self, archive_path: &str) -> Result<EpubResource, EpubError> {
        let norm = normalize_zip_entry_name(archive_path.trim())
            .ok_or_else(|| EpubError::InvalidPath(archive_path.to_owned()))?;
        let declared_mt = self.opf.manifest_entry(&norm).map(|m| m.media_type.as_str());
        if normalize_raster_image_media_type(declared_mt, &norm).is_none() {
            return Err(EpubError::UnsupportedMediaType {
                path: norm,
                media_type: declared_mt.unwrap_or("unknown").to_owned(),
            });
        }
        let img_bytes = self.archive.read_entry_bounded(&norm, MAX_EPUB_IMAGE_BYTES)?;
        let Some(sniffed_mt) = sniff_raster_image_media_type(&img_bytes) else {
            return Err(EpubError::UnsupportedMediaType {
                path: norm,
                media_type: declared_mt.unwrap_or("unknown").to_owned(),
            });
        };
        Ok(EpubResource { path: norm, media_type: sniffed_mt.to_owned(), bytes: img_bytes })
    }

    /// Renders and sanitizes a single spine chapter by 0-based `spine_index`.
    pub fn render_chapter(
        &mut self,
        spine_index: u32,
        options: &EpubChapterRenderOptions,
    ) -> Result<EpubRenderedChapter, EpubError> {
        render_chapter_from_archive(&mut self.archive, &self.opf, spine_index, options, None)
    }

    /// Renders and sanitizes a single spine chapter with optional server-side code syntax
    /// highlighting.
    pub fn render_chapter_with_highlighter(
        &mut self,
        spine_index: u32,
        options: &EpubChapterRenderOptions,
        highlight_code: CodeHighlightHook<'_>,
    ) -> Result<EpubRenderedChapter, EpubError> {
        render_chapter_from_archive(
            &mut self.archive,
            &self.opf,
            spine_index,
            options,
            Some(highlight_code),
        )
    }

    /// Renders a single spine chapter directly into Roche's `Compose`-ready
    /// [`ParsedArticleDocument`] block AST, preserving validated `epub-asset://` images and
    /// `#epub-spine-...` links.
    #[cfg(any(feature = "uniffi", test))]
    pub fn render_chapter_blocks(
        &mut self,
        spine_index: u32,
    ) -> Result<EpubRenderedChapterBlocks, EpubError> {
        let rendered = self.render_chapter(spine_index, &EpubChapterRenderOptions::default())?;
        let document = parse_epub_chapter_article_document(&rendered.html, None);
        Ok(EpubRenderedChapterBlocks {
            spine_index: rendered.spine_index,
            path: rendered.path,
            title: rendered.title,
            document,
            plain_char_count: rendered.plain_char_count,
            word_count: rendered.word_count,
            reading_minutes: rendered.reading_minutes,
        })
    }

    /// Computes (and caches for this session) visible plain-text character weights per spine item.
    pub fn compute_spine_weights(&mut self) -> Result<Vec<u32>, EpubError> {
        if let Some(ref cached) = self.cached_spine_weights {
            return Ok(cached.clone());
        }
        let weights = compute_spine_weights_from_archive(&mut self.archive, &self.opf);
        self.cached_spine_weights = Some(weights.clone());
        Ok(weights)
    }

    /// Performs bounded case-insensitive Unicode in-book search over visible chapter text.
    pub fn search_text(
        &mut self,
        query: &str,
        max_matches: usize,
    ) -> Result<Vec<EpubSearchMatch>, EpubError> {
        let (toc, _) = self.ensure_toc_loaded()?;
        let mut toc_titles: HashMap<u32, String> = HashMap::new();
        for entry in toc {
            if let Some(idx) = entry.spine_index {
                toc_titles.entry(idx).or_insert_with(|| entry.label.clone());
            }
        }
        Ok(search_epub_in_archive(&mut self.archive, &self.opf, &toc_titles, query, max_matches))
    }
}

/// Formats a canonical cross-chapter EPUB link fragment (`#epub-spine-<idx>` or
/// `#epub-spine-<idx>--<normalized_prose_fragment>`).
#[must_use]
pub(crate) fn format_epub_spine_href(spine_index: u32, fragment: Option<&str>) -> String {
    fragment.and_then(normalize_prose_id).map_or_else(
        || format!("{EPUB_SPINE_HREF_PREFIX}{spine_index}"),
        |norm| format!("{EPUB_SPINE_HREF_PREFIX}{spine_index}--{norm}"),
    )
}

/// Returns `true` when `href` is a syntactically valid `#epub-spine-<index>[--prose-<frag>]` link.
#[cfg(any(feature = "uniffi", test))]
#[must_use]
pub(crate) fn is_valid_epub_spine_href(href: &str) -> bool {
    matches!(parse_epub_internal_href(href), Some(EpubLinkTarget::Spine { .. }))
}

/// Parses an internal EPUB link (`#epub-spine-<idx>[--prose-<frag>]` or `#prose-<frag>`),
/// rejecting oversized inputs and non-canonical leading-zero spine indices (e.g. `#epub-spine-01`).
#[must_use]
pub fn parse_epub_internal_href(href: &str) -> Option<EpubLinkTarget> {
    let trimmed = href.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_EPUB_ARCHIVE_PATH_BYTES {
        return None;
    }
    if let Some(rest) = trimmed.strip_prefix(EPUB_SPINE_HREF_PREFIX) {
        let (idx_str, frag_opt) = match rest.split_once("--") {
            Some((idx, frag)) => (idx, Some(frag)),
            None => (rest, None),
        };
        if idx_str.is_empty()
            || !idx_str.bytes().all(|b| b.is_ascii_digit())
            || (idx_str.len() > 1 && idx_str.starts_with('0'))
        {
            return None;
        }
        let spine_index = idx_str.parse::<u32>().ok()?;
        let fragment = match frag_opt {
            Some(raw_frag) => Some(normalize_prose_id(raw_frag)?.into_owned()),
            None => None,
        };
        return Some(EpubLinkTarget::Spine { spine_index, fragment });
    }
    if let Some(frag) = trimmed.strip_prefix('#') {
        let norm = normalize_prose_id(frag)?;
        return Some(EpubLinkTarget::SameChapter { fragment: norm.into_owned() });
    }
    None
}

/// Parses an `epub-asset://<percent-encoded-archive-path>` URI and returns its validated,
/// decoded archive path (rejecting traversal, schemes, query/fragment, or control bytes).
#[must_use]
pub fn parse_epub_asset_path(raw_url: &str) -> Option<String> {
    let trimmed = raw_url.trim();
    if trimmed.len() > MAX_EPUB_ARCHIVE_PATH_BYTES {
        return None;
    }
    let rest = trimmed.strip_prefix(EPUB_ASSET_SCHEME)?;
    if rest.is_empty() || rest.contains('?') || rest.contains('#') {
        return None;
    }
    normalize_epub_archive_path(rest)
}

/// Convenience one-shot helper for parsing package metadata, spine, TOC, and landmarks from bytes.
pub fn parse_epub_package(bytes: &[u8]) -> Result<EpubPackage, EpubError> {
    EpubDocument::from_bytes(bytes)?.package()
}

/// Convenience one-shot helper for extracting OPF metadata from bytes.
pub fn extract_epub_metadata(bytes: &[u8]) -> Result<EpubMetadata, EpubError> {
    Ok(EpubDocument::from_bytes(bytes)?.metadata().clone())
}

/// Convenience one-shot helper for extracting the raster cover image from bytes.
pub fn extract_epub_cover(bytes: &[u8]) -> Result<Option<EpubResource>, EpubError> {
    EpubDocument::from_bytes(bytes)?.extract_cover()
}

/// Convenience one-shot helper for rendering a single spine chapter from bytes.
pub fn render_epub_chapter(
    bytes: &[u8],
    spine_index: u32,
    options: &EpubChapterRenderOptions,
) -> Result<EpubRenderedChapter, EpubError> {
    EpubDocument::from_bytes(bytes)?.render_chapter(spine_index, options)
}
