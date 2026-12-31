use std::{
    collections::HashMap,
    fs::File,
    io::{Cursor, Read, Seek, SeekFrom},
    path::Path,
};

use percent_encoding::{AsciiSet, CONTROLS, percent_decode_str, utf8_percent_encode};
use quick_xml::{Reader, events::Event};
use zip::ZipArchive;

use super::{CONTAINER_XML_PATH, EpubError};
use crate::{
    http_body::decode_xml_or_text_owned,
    url_guard::{has_ascii_control_byte, has_ascii_uri_scheme},
    xml_util::{doctype_contains_external_entity, find_non_empty_attr},
};

/// Maximum accepted raw `.epub` archive size (100 MiB).
pub const MAX_EPUB_ARCHIVE_BYTES: usize = 100 * 1024 * 1024;
/// Maximum number of entries allowed in an EPUB ZIP central directory.
pub(super) const MAX_EPUB_ZIP_ENTRIES: usize = 10_000;
/// Maximum byte length for any normalized EPUB archive path or internal href.
pub(super) const MAX_EPUB_ARCHIVE_PATH_BYTES: usize = 2_048;
/// Maximum decompressed size for XML control files (`container.xml`, `encryption.xml`, OPF, NCX/Nav).
pub const MAX_EPUB_XML_ENTRY_BYTES: usize = 2 * 1024 * 1024;
/// Maximum decompressed size for a single spine XHTML chapter.
pub const MAX_EPUB_CHAPTER_BYTES: usize = 4 * 1024 * 1024;
/// Maximum decompressed size for a single linked EPUB CSS stylesheet.
pub(super) const MAX_EPUB_STYLESHEET_BYTES: usize = 512 * 1024;
/// Maximum number of linked CSS stylesheets inspected per chapter.
pub(super) const MAX_EPUB_CHAPTER_STYLESHEETS: usize = 8;
/// Maximum decompressed size for an extracted cover or inline image resource.
pub const MAX_EPUB_IMAGE_BYTES: usize = 16 * 1024 * 1024;
/// Maximum number of spine items processed in a single EPUB package.
pub(super) const MAX_EPUB_SPINE_ITEMS: usize = 2_000;
/// Maximum number of TOC entries materialized from Nav/NCX.
pub(super) const MAX_EPUB_TOC_ENTRIES: usize = 4_000;
/// Maximum nesting depth permitted in TOC trees.
pub(super) const MAX_EPUB_TOC_DEPTH: usize = 16;
/// Maximum cumulative raw decompressed bytes scanned during spine weight calculation or search.
pub(super) const MAX_EPUB_TOTAL_SCAN_BYTES: usize = 32 * 1024 * 1024;
/// Maximum per-chapter head read size when synthesizing a fallback TOC without Nav/NCX.
pub(super) const MAX_EPUB_FALLBACK_TOC_HEAD_BYTES: usize = 32 * 1024;
/// Maximum cumulative decompressed bytes read when synthesizing a fallback TOC.
pub(super) const MAX_EPUB_FALLBACK_TOC_TOTAL_BYTES: usize = 2 * 1024 * 1024;
/// Maximum byte length allowed for an in-book search query.
pub(super) const MAX_EPUB_SEARCH_QUERY_BYTES: usize = 512;

const MAX_MIMETYPE_BYTES: usize = 256;
const ZIP_LOCAL_FILE_MAGIC: &[u8; 4] = b"PK\x03\x04";
const EPUB_MIMETYPE: &str = "application/epub+zip";
const ENCRYPTION_XML_PATH: &str = "META-INF/encryption.xml";
const IDPF_FONT_OBFUSCATION_ALG: &str = "http://www.idpf.org/2008/embedding";
const ADOBE_FONT_OBFUSCATION_ALG: &str = "http://ns.adobe.com/pdf/enc#RC";
const ALLOWED_OBFUSCATED_FONT_EXTENSIONS: [&str; 6] = ["ttf", "otf", "woff", "woff2", "eot", "ttc"];

/// Percent-encoding set for individual archive path segments (preserves `/` when joined and
/// encodes `:` so root-level filenames with colons round-trip cleanly through `epub-asset://`).
const PATH_SEGMENT_ENCODE_SET: &AsciiSet = &CONTROLS
    .add(b' ')
    .add(b'"')
    .add(b'#')
    .add(b'%')
    .add(b':')
    .add(b'<')
    .add(b'>')
    .add(b'?')
    .add(b'`')
    .add(b'{')
    .add(b'}')
    .add(b'\\')
    .add(b'^')
    .add(b'|')
    .add(b'[')
    .add(b']');

/// Fast preflight check over in-memory EPUB bytes.
///
/// Returns `true` when `bytes` is a bounded ZIP archive containing `META-INF/container.xml` and
/// either no `mimetype` entry or a `mimetype` entry equal to `application/epub+zip`.
#[must_use]
pub fn is_valid_epub_bytes(bytes: &[u8]) -> bool {
    if bytes.len() < ZIP_LOCAL_FILE_MAGIC.len() || bytes.len() > MAX_EPUB_ARCHIVE_BYTES {
        return false;
    }
    if &bytes[..4] != ZIP_LOCAL_FILE_MAGIC {
        return false;
    }
    is_valid_epub_reader(Cursor::new(bytes))
}

/// Fast preflight check over a local file on disk (rejecting non-regular files and oversized
/// archives without reading the full file into RAM).
#[must_use]
pub fn is_valid_epub_file(path: &Path) -> bool {
    let Ok(pre_meta) = std::fs::metadata(path) else {
        return false;
    };
    if !pre_meta.is_file() || pre_meta.len() > MAX_EPUB_ARCHIVE_BYTES as u64 {
        return false;
    }
    let Ok(file) = File::open(path) else {
        return false;
    };
    let Ok(fd_meta) = file.metadata() else {
        return false;
    };
    if !fd_meta.is_file() || fd_meta.len() > MAX_EPUB_ARCHIVE_BYTES as u64 {
        return false;
    }
    is_valid_epub_reader(file)
}

fn is_valid_epub_reader<R: Read + Seek>(mut reader: R) -> bool {
    let Ok(total_len) = reader.seek(SeekFrom::End(0)) else {
        return false;
    };
    if total_len < ZIP_LOCAL_FILE_MAGIC.len() as u64 || total_len > MAX_EPUB_ARCHIVE_BYTES as u64 {
        return false;
    }
    if reader.seek(SeekFrom::Start(0)).is_err() {
        return false;
    }
    let mut magic = [0u8; 4];
    if reader.read_exact(&mut magic).is_err() || &magic != ZIP_LOCAL_FILE_MAGIC {
        return false;
    }
    if reader.seek(SeekFrom::Start(0)).is_err() {
        return false;
    }
    let Ok(mut zip) = ZipArchive::new(reader) else {
        return false;
    };
    if zip.len() > MAX_EPUB_ZIP_ENTRIES {
        return false;
    }

    let mut mimetype_idx: Option<usize> = None;
    let mut has_container = false;
    for idx in 0..zip.len() {
        let Ok(entry) = zip.by_index_raw(idx) else {
            continue;
        };
        let Ok(raw_name) = entry.name() else {
            continue;
        };
        if raw_name.ends_with('/') {
            continue;
        }
        let Some(norm) = normalize_zip_entry_name(raw_name.as_ref()) else {
            continue;
        };
        if norm.eq_ignore_ascii_case("mimetype") && mimetype_idx.is_none() {
            mimetype_idx = Some(idx);
        } else if norm.eq_ignore_ascii_case(CONTAINER_XML_PATH) {
            has_container = true;
        }
    }
    if !has_container {
        return false;
    }
    if let Some(idx) = mimetype_idx {
        let Ok(entry) = zip.by_index(idx) else {
            return false;
        };
        let mut buf = Vec::new();
        if entry.take((MAX_MIMETYPE_BYTES + 1) as u64).read_to_end(&mut buf).is_err()
            || buf.len() > MAX_MIMETYPE_BYTES
        {
            return false;
        }
        let Ok(mime_str) = std::str::from_utf8(&buf) else {
            return false;
        };
        if !mime_str.trim().eq_ignore_ascii_case(EPUB_MIMETYPE) {
            return false;
        }
    }
    true
}

/// Hardened read-only wrapper over any seekable EPUB ZIP source (`File`, `Cursor<&[u8]>`,
/// `Cursor<Vec<u8>>`) with strict entry-count, path-normalization, and streaming decompression
/// byte bounds.
pub(super) struct EpubArchive<R: Read + Seek> {
    zip: ZipArchive<R>,
    exact_indices: HashMap<String, usize>,
    lower_indices: HashMap<String, usize>,
}

impl<R: Read + Seek> EpubArchive<R> {
    pub(super) fn open_reader(mut reader: R) -> Result<Self, EpubError> {
        let total_len = reader
            .seek(SeekFrom::End(0))
            .map_err(|err| EpubError::InvalidArchive(err.to_string()))?;
        if total_len > MAX_EPUB_ARCHIVE_BYTES as u64 {
            return Err(EpubError::TooLarge { max_bytes: MAX_EPUB_ARCHIVE_BYTES as u64 });
        }
        if total_len < ZIP_LOCAL_FILE_MAGIC.len() as u64 {
            return Err(EpubError::InvalidArchive(
                "Input does not start with a ZIP archive header".to_owned(),
            ));
        }
        reader
            .seek(SeekFrom::Start(0))
            .map_err(|err| EpubError::InvalidArchive(err.to_string()))?;
        let mut magic = [0u8; 4];
        reader.read_exact(&mut magic).map_err(|err| EpubError::InvalidArchive(err.to_string()))?;
        if &magic != ZIP_LOCAL_FILE_MAGIC {
            return Err(EpubError::InvalidArchive(
                "Input does not start with a ZIP archive header".to_owned(),
            ));
        }
        reader
            .seek(SeekFrom::Start(0))
            .map_err(|err| EpubError::InvalidArchive(err.to_string()))?;

        let mut zip =
            ZipArchive::new(reader).map_err(|err| EpubError::InvalidArchive(err.to_string()))?;
        if zip.len() > MAX_EPUB_ZIP_ENTRIES {
            return Err(EpubError::TooManyEntries {
                max_entries: u32::try_from(MAX_EPUB_ZIP_ENTRIES).unwrap_or(u32::MAX),
            });
        }

        let mut exact_indices = HashMap::with_capacity(zip.len());
        let mut lower_indices = HashMap::with_capacity(zip.len());
        for idx in 0..zip.len() {
            let Ok(entry) = zip.by_index_raw(idx) else {
                continue;
            };
            let Ok(raw_name) = entry.name() else {
                continue;
            };
            if raw_name.ends_with('/') {
                continue;
            }
            if let Some(norm) = normalize_zip_entry_name(raw_name.as_ref()) {
                let lower = norm.to_ascii_lowercase();
                exact_indices.entry(norm).or_insert(idx);
                lower_indices.entry(lower).or_insert(idx);
            }
        }

        Ok(Self { zip, exact_indices, lower_indices })
    }

    /// Checks whether an already-decoded normalized archive path exists in the ZIP archive.
    #[must_use]
    pub(super) fn contains_path(&self, decoded_path: &str) -> bool {
        self.resolve_entry_index(decoded_path).is_some()
    }

    fn resolve_entry_index(&self, decoded_path: &str) -> Option<usize> {
        let norm = normalize_zip_entry_name(decoded_path)?;
        self.exact_indices
            .get(&norm)
            .copied()
            .or_else(|| self.lower_indices.get(&norm.to_ascii_lowercase()).copied())
    }

    /// Reads and decompresses an archive entry by its already-decoded archive path using a strict
    /// streaming `take(max_bytes + 1)` cap (never trusting spoofed ZIP `uncompressed_size`).
    pub(super) fn read_entry_bounded(
        &mut self,
        decoded_path: &str,
        max_bytes: usize,
    ) -> Result<Vec<u8>, EpubError> {
        let mut budget = max_bytes;
        self.read_entry_with_budget(decoded_path, max_bytes, &mut budget)
    }

    /// Reads and decompresses an archive entry while enforcing both `per_entry_max` and a shared
    /// cumulative `remaining_budget`. Deducts every decompressed byte from `remaining_budget`
    /// even when the entry fails with [`EpubError::EntryTooLarge`].
    pub(super) fn read_entry_with_budget(
        &mut self,
        decoded_path: &str,
        per_entry_max: usize,
        remaining_budget: &mut usize,
    ) -> Result<Vec<u8>, EpubError> {
        let norm = normalize_zip_entry_name(decoded_path)
            .ok_or_else(|| EpubError::InvalidPath(decoded_path.to_owned()))?;
        let Some(idx) = self.resolve_entry_index(&norm) else {
            return Err(EpubError::MissingEntry(norm));
        };
        let effective_max = per_entry_max.min(*remaining_budget);
        if effective_max == 0 {
            return Err(EpubError::EntryTooLarge { path: norm, max_bytes: per_entry_max as u64 });
        }
        let entry = self
            .zip
            .by_index(idx)
            .map_err(|err| EpubError::InvalidArchive(format!("{norm}: {err}")))?;
        let cap_hint =
            usize::try_from(entry.size()).unwrap_or(effective_max).min(effective_max).min(65536);
        let mut buf = Vec::with_capacity(cap_hint);
        let limit = u64::try_from(effective_max).unwrap_or(u64::MAX).saturating_add(1);
        let mut limited = entry.take(limit);
        let read_res = limited.read_to_end(&mut buf);
        *remaining_budget = remaining_budget.saturating_sub(buf.len());
        read_res.map_err(|err| EpubError::InvalidArchive(format!("{norm}: {err}")))?;
        if buf.len() > effective_max {
            return Err(EpubError::EntryTooLarge { path: norm, max_bytes: effective_max as u64 });
        }
        Ok(buf)
    }

    /// Reads up to `max_bytes` prefix bytes from an archive entry (truncating cleanly without
    /// erroring when the entry is larger) while strictly charging `remaining_budget`.
    pub(super) fn read_entry_prefix_with_budget(
        &mut self,
        decoded_path: &str,
        max_bytes: usize,
        remaining_budget: &mut usize,
    ) -> Result<Vec<u8>, EpubError> {
        let norm = normalize_zip_entry_name(decoded_path)
            .ok_or_else(|| EpubError::InvalidPath(decoded_path.to_owned()))?;
        let Some(idx) = self.resolve_entry_index(&norm) else {
            return Err(EpubError::MissingEntry(norm));
        };
        let effective_max = max_bytes.min(*remaining_budget);
        if effective_max == 0 {
            return Ok(Vec::new());
        }
        let entry = self
            .zip
            .by_index(idx)
            .map_err(|err| EpubError::InvalidArchive(format!("{norm}: {err}")))?;
        let mut buf = Vec::with_capacity(effective_max.min(8_192));
        let limit = u64::try_from(effective_max).unwrap_or(u64::MAX);
        let read_res = entry.take(limit).read_to_end(&mut buf);
        *remaining_budget = remaining_budget.saturating_sub(buf.len());
        read_res.map_err(|err| EpubError::InvalidArchive(format!("{norm}: {err}")))?;
        Ok(buf)
    }

    pub(super) fn read_text_bounded(
        &mut self,
        decoded_path: &str,
        max_bytes: usize,
        content_type: Option<&str>,
    ) -> Result<String, EpubError> {
        let bytes = self.read_entry_bounded(decoded_path, max_bytes)?;
        Ok(decode_xml_or_text_owned(bytes, content_type))
    }

    pub(super) fn read_text_with_budget(
        &mut self,
        decoded_path: &str,
        per_entry_max: usize,
        remaining_budget: &mut usize,
        content_type: Option<&str>,
    ) -> Result<String, EpubError> {
        let bytes = self.read_entry_with_budget(decoded_path, per_entry_max, remaining_budget)?;
        Ok(decode_xml_or_text_owned(bytes, content_type))
    }

    /// Inspects `META-INF/encryption.xml` (if present) and rejects DRM-encrypted content while
    /// allowing standard IDPF/Adobe font obfuscation applied strictly to font resources.
    pub(super) fn verify_no_content_drm(&mut self) -> Result<(), EpubError> {
        if !self.contains_path(ENCRYPTION_XML_PATH) {
            return Ok(());
        }
        let xml = self.read_text_bounded(
            ENCRYPTION_XML_PATH,
            MAX_EPUB_XML_ENTRY_BYTES,
            Some("application/xml"),
        )?;
        inspect_encryption_xml_for_drm(&xml)
    }
}

struct EncryptedDataFrame {
    depth: usize,
    method_count: usize,
    algorithm: Option<String>,
    cipher_ref_count: usize,
    cipher_uri: Option<String>,
    has_cipher_value: bool,
}

fn inspect_encryption_xml_for_drm(xml: &str) -> Result<(), EpubError> {
    let mut reader = Reader::from_str(xml);
    let mut active: Option<EncryptedDataFrame> = None;

    loop {
        match reader.read_event() {
            Ok(Event::DocType(dt)) => {
                if doctype_contains_external_entity(dt.as_ref()) {
                    return Err(EpubError::ExternalDtdBlocked);
                }
            }
            Ok(Event::Start(ref tag)) => {
                let local = tag.local_name();
                let name = local.as_ref();
                if name.eq_ignore_ascii_case("EncryptedData") {
                    if active.is_some() {
                        return Err(EpubError::EncryptedDrm);
                    }
                    active = Some(EncryptedDataFrame {
                        depth: 0,
                        method_count: 0,
                        algorithm: None,
                        cipher_ref_count: 0,
                        cipher_uri: None,
                        has_cipher_value: false,
                    });
                } else if let Some(ref mut frame) = active {
                    frame.depth += 1;
                    record_encryption_child(frame, name, tag);
                }
            }
            Ok(Event::Empty(ref tag)) => {
                let local = tag.local_name();
                let name = local.as_ref();
                if name.eq_ignore_ascii_case("EncryptedData") {
                    return Err(EpubError::EncryptedDrm);
                }
                if let Some(ref mut frame) = active {
                    frame.depth += 1;
                    record_encryption_child(frame, name, tag);
                    frame.depth -= 1;
                }
            }
            Ok(Event::End(ref tag)) => {
                let local = tag.local_name();
                let name = local.as_ref();
                if let Some(ref mut frame) = active {
                    if frame.depth == 0 && name.eq_ignore_ascii_case("EncryptedData") {
                        let finished = active.take();
                        if let Some(f) = finished
                            && !is_benign_encrypted_frame(&f)
                        {
                            return Err(EpubError::EncryptedDrm);
                        }
                    } else {
                        frame.depth = frame.depth.saturating_sub(1);
                    }
                }
            }
            Ok(Event::Eof) => break,
            Err(err) => {
                return Err(EpubError::MalformedXml {
                    path: ENCRYPTION_XML_PATH.to_owned(),
                    message: err.to_string(),
                });
            }
            _ => {}
        }
    }
    if let Some(f) = active
        && !is_benign_encrypted_frame(&f)
    {
        return Err(EpubError::EncryptedDrm);
    }
    Ok(())
}

fn record_encryption_child(
    frame: &mut EncryptedDataFrame,
    local_name: &str,
    tag: &quick_xml::events::BytesStart<'_>,
) {
    // Only accept a single direct `<EncryptionMethod>` (depth 1) and single `<CipherData>` ->
    // `<CipherReference>` (depth 2) child of `<EncryptedData>`, never nested `<KeyInfo>` or
    // duplicate references.
    if frame.depth == 1 && local_name.eq_ignore_ascii_case("EncryptionMethod") {
        frame.method_count += 1;
        if frame.method_count == 1 {
            frame.algorithm = find_non_empty_attr(tag, "Algorithm");
        }
    } else if local_name.eq_ignore_ascii_case("CipherValue") {
        frame.has_cipher_value = true;
    } else if frame.depth == 2 && local_name.eq_ignore_ascii_case("CipherReference") {
        frame.cipher_ref_count += 1;
        if frame.cipher_ref_count == 1 {
            frame.cipher_uri = find_non_empty_attr(tag, "URI");
        }
    }
}

fn is_benign_encrypted_frame(frame: &EncryptedDataFrame) -> bool {
    if frame.has_cipher_value || frame.method_count != 1 || frame.cipher_ref_count != 1 {
        return false;
    }
    let Some(alg) = frame.algorithm.as_deref().map(str::trim) else {
        return false;
    };
    let is_font_alg = alg.eq_ignore_ascii_case(IDPF_FONT_OBFUSCATION_ALG)
        || alg.eq_ignore_ascii_case(ADOBE_FONT_OBFUSCATION_ALG);
    if !is_font_alg {
        return false;
    }
    let Some(raw_uri) = frame.cipher_uri.as_deref().map(str::trim) else {
        return false;
    };
    if raw_uri.is_empty() || raw_uri.contains('?') || raw_uri.contains('#') {
        return false;
    }
    let Some(norm_path) = normalize_epub_archive_path(raw_uri) else {
        return false;
    };
    Path::new(&norm_path).extension().and_then(|e| e.to_str()).is_some_and(|ext| {
        ALLOWED_OBFUSCATED_FONT_EXTENSIONS.iter().any(|allowed| ext.eq_ignore_ascii_case(allowed))
    })
}

/// Validates and normalizes an **already-decoded** ZIP archive entry path (no percent-decoding,
/// no `#`/`?` stripping, allowing `:` in filenames) while rejecting traversal above archive root,
/// backslashes, control bytes, and overly long paths.
#[must_use]
pub(super) fn normalize_zip_entry_name(raw: &str) -> Option<String> {
    if raw.is_empty()
        || raw.len() > MAX_EPUB_ARCHIVE_PATH_BYTES
        || raw.contains('\\')
        || has_ascii_control_byte(raw)
    {
        return None;
    }
    normalize_path_segments(raw)
}

/// Normalizes a URI-encoded EPUB archive path (percent-decoding once, stripping `#`/`?`,
/// rejecting URI schemes, traversal above archive root, backslashes, and control bytes).
#[must_use]
pub fn normalize_epub_archive_path(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_EPUB_ARCHIVE_PATH_BYTES
        || trimmed.contains('\\')
        || has_ascii_control_byte(trimmed)
    {
        return None;
    }
    let without_frag = trimmed.split('#').next().unwrap_or("");
    let without_query = without_frag.split('?').next().unwrap_or("");
    if has_ascii_uri_scheme(without_query) {
        return None;
    }
    let decoded = percent_decode_str(without_query).decode_utf8().ok()?;
    normalize_zip_entry_name(&decoded)
}

fn normalize_path_segments(raw: &str) -> Option<String> {
    let mut stack: Vec<&str> = Vec::new();
    for seg in raw.split('/') {
        if seg.is_empty() || seg == "." {
            continue;
        }
        if seg == ".." {
            stack.pop()?;
            continue;
        }
        stack.push(seg);
    }
    (!stack.is_empty()).then(|| stack.join("/"))
}

/// Resolves a relative EPUB `href` against the parent directory of `base_archive_path`, returning
/// `(decoded_normalized_archive_path, optional_decoded_fragment)`.
#[must_use]
pub(super) fn resolve_epub_href(
    base_archive_path: &str,
    raw_href: &str,
) -> Option<(String, Option<String>)> {
    let trimmed = raw_href.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_EPUB_ARCHIVE_PATH_BYTES
        || has_ascii_control_byte(trimmed)
    {
        return None;
    }
    let (path_and_query, raw_frag) = match trimmed.split_once('#') {
        Some((before, frag)) => {
            let trimmed_frag = frag.trim();
            let decoded_frag = (!trimmed_frag.is_empty())
                .then(|| percent_decode_str(trimmed_frag).decode_utf8_lossy().into_owned());
            (before, decoded_frag)
        }
        None => (trimmed, None),
    };
    let path_part = path_and_query.split('?').next().unwrap_or("").trim();
    if path_part.is_empty() {
        let base_norm = normalize_zip_entry_name(base_archive_path)?;
        return Some((base_norm, raw_frag));
    }
    if has_ascii_uri_scheme(path_part) || path_part.starts_with("//") || path_part.contains('\\') {
        return None;
    }
    let decoded_path = percent_decode_str(path_part).decode_utf8().ok()?;
    if decoded_path.len() > MAX_EPUB_ARCHIVE_PATH_BYTES
        || decoded_path.contains('\\')
        || has_ascii_control_byte(&decoded_path)
    {
        return None;
    }
    let joined = decoded_path.strip_prefix('/').map_or_else(
        || {
            base_archive_path.rsplit_once('/').map_or_else(
                || decoded_path.as_ref().to_owned(),
                |(parent_dir, _)| format!("{parent_dir}/{decoded_path}"),
            )
        },
        str::to_owned,
    );
    let resolved = normalize_zip_entry_name(&joined)?;
    Some((resolved, raw_frag))
}

/// Percent-encodes each path segment of a normalized archive path while preserving `/` separators.
#[must_use]
pub fn encode_epub_archive_path(path: &str) -> String {
    path.split('/')
        .map(|seg| utf8_percent_encode(seg, PATH_SEGMENT_ENCODE_SET).to_string())
        .collect::<Vec<_>>()
        .join("/")
}

/// Validates a declared manifest `media-type` (when present) or filename extension against the
/// strict raster image allowlist. Never falls back to extension when an explicit non-raster MIME
/// type (such as `text/html` or `image/svg+xml`) is declared.
#[must_use]
pub(super) fn normalize_raster_image_media_type(
    declared_media_type: Option<&str>,
    path: &str,
) -> Option<&'static str> {
    if let Some(raw) = declared_media_type.map(str::trim).filter(|s| !s.is_empty()) {
        let essence = raw.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
        return match essence.as_str() {
            "image/jpeg" | "image/jpg" => Some("image/jpeg"),
            "image/png" => Some("image/png"),
            "image/gif" => Some("image/gif"),
            "image/webp" => Some("image/webp"),
            "image/avif" => Some("image/avif"),
            "application/octet-stream" => raster_media_type_from_extension(path),
            _ => None,
        };
    }
    raster_media_type_from_extension(path)
}

fn raster_media_type_from_extension(path: &str) -> Option<&'static str> {
    let ext = Path::new(path).extension()?.to_str()?.to_ascii_lowercase();
    match ext.as_str() {
        "jpg" | "jpeg" => Some("image/jpeg"),
        "png" => Some("image/png"),
        "gif" => Some("image/gif"),
        "webp" => Some("image/webp"),
        "avif" => Some("image/avif"),
        _ => None,
    }
}

/// Verifies magic bytes of an extracted image payload against supported raster image formats
/// (PNG, JPEG, GIF, WebP, AVIF), rejecting spoofed HTML/SVG/script payloads.
#[must_use]
pub(super) fn sniff_raster_image_media_type(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        return Some("image/png");
    }
    if bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return Some("image/jpeg");
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return Some("image/gif");
    }
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some("image/webp");
    }
    if bytes.len() >= 12 && &bytes[4..8] == b"ftyp" {
        let box_size =
            usize::try_from(u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]])).ok()?;
        if box_size < 12 || box_size > bytes.len() {
            return None;
        }
        let major_brand = &bytes[8..12];
        if matches!(major_brand, b"avif" | b"avis") {
            return Some("image/avif");
        }
        let compat_end = box_size.min(64);
        if compat_end >= 16
            && bytes[16..compat_end]
                .as_chunks::<4>()
                .0
                .iter()
                .any(|brand| matches!(brand, b"avif" | b"avis"))
        {
            return Some("image/avif");
        }
    }
    None
}
