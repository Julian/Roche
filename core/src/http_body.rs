//! Bounded HTTP response body decompression and character-set decoding.
//!
//! Shared between `roche-server` and `roche-core-ffi` (Android) so every client enforces the same
//! compression limits, RFC 9110 `Content-Encoding` semantics, MIME-aware charset precedence, and
//! zero-copy owned fast paths.

use std::{
    borrow::Cow,
    io::{Cursor, Read},
};

use brotli_decompressor::Decompressor as BrotliDecompressor;
use encoding_rs::{Encoding, UTF_8, UTF_16BE, UTF_16LE, WINDOWS_1252};
use flate2::read::{DeflateDecoder, MultiGzDecoder, ZlibDecoder};
use thiserror::Error;

pub use crate::http_head::{HeadEndScanner, looks_like_binary_payload};

/// Maximum number of stacked `Content-Encoding` layers permitted on a single HTTP response.
const MAX_CONTENT_ENCODING_LAYERS: usize = 4;

const DECOMPRESS_CHUNK_BYTES: usize = 16 * 1024;
const BROTLI_BUFFER_BYTES: usize = 4096;
const CHARSET_SNIFF_BYTES: usize = 1024;
const MAX_UNSUPPORTED_ENCODING_CHARS: usize = 32;

/// Errors returned during bounded HTTP response body decompression.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum HttpBodyError {
    /// The uncompressed or decompressed payload exceeded the configured byte ceiling.
    #[error("HTTP response body exceeded maximum allowed size of {max_bytes} bytes")]
    ResponseTooLarge { max_bytes: usize },

    /// The `Content-Encoding` header contained an unsupported coding token.
    #[error("Unsupported HTTP Content-Encoding: {encoding}")]
    UnsupportedEncoding { encoding: String },

    /// The `Content-Encoding` header stacked more compression layers than allowed.
    #[error("Too many stacked HTTP Content-Encoding layers ({count} exceeds maximum of {max})")]
    TooManyEncodings { count: usize, max: usize },

    /// The compressed stream was malformed, truncated, or failed integrity verification.
    #[error("Invalid {encoding}-compressed HTTP body: {message}")]
    InvalidCompressedStream { encoding: String, message: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ContentCoding {
    Gzip,
    XGzip,
    Deflate,
    Br,
}

impl ContentCoding {
    const fn as_str(self) -> &'static str {
        match self {
            Self::Gzip => "gzip",
            Self::XGzip => "x-gzip",
            Self::Deflate => "deflate",
            Self::Br => "br",
        }
    }
}

struct DecodedCodings {
    /// Encodings ordered outermost-first (reverse RFC 9110 decode order).
    items: [ContentCoding; MAX_CONTENT_ENCODING_LAYERS],
    len: usize,
}

impl DecodedCodings {
    fn as_slice(&self) -> &[ContentCoding] {
        &self.items[..self.len]
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MimeClass {
    /// `application/json`, `text/json`, or `*+json`
    Json,
    /// `text/plain`
    PlainText,
    /// `application/xml`, `text/xml`, or `*+xml` (excluding `application/xhtml+xml`)
    NonXhtmlXml,
    /// `text/html` or `application/xhtml+xml`
    HtmlOrXhtml,
    /// Absent or empty `Content-Type` essence
    Unknown,
    /// Explicit non-HTML, non-XML, non-JSON, non-plain MIME type (e.g. `text/css`)
    Other,
}

/// Validates an HTTP `Content-Encoding` header value against the supported codec allowlist and
/// [`MAX_CONTENT_ENCODING_LAYERS`] limit without allocating or inspecting any body bytes.
pub fn validate_content_encoding(content_encoding: Option<&str>) -> Result<(), HttpBodyError> {
    parse_content_encodings(content_encoding).map(|_| ())
}

/// Decompresses an owned HTTP response body according to its `Content-Encoding` header while
/// strictly enforcing `max_bytes` on every decompressed layer.
///
/// Comma-separated coding tokens are trimmed, ASCII-lowercased, stripped of empty entries and
/// `"identity"`, capped at [`MAX_CONTENT_ENCODING_LAYERS`], and decoded in reverse order per
/// RFC 9110 §8.4. When no compression codings apply and `wire_bytes.len() <= max_bytes`, returns
/// `wire_bytes` directly without cloning.
///
/// Supported codings:
/// - `"gzip"` / `"x-gzip"` (including multi-member gzip streams per RFC 1952)
/// - `"deflate"` (zlib-wrapped RFC 9110 §8.4.2 first, falling back to raw RFC 1951 deflate on
///   stream errors)
/// - `"br"` (Brotli per RFC 7932)
pub fn decompress_http_body_owned(
    wire_bytes: Vec<u8>,
    content_encoding: Option<&str>,
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let codings = parse_content_encodings(content_encoding)?;
    if codings.len == 0 {
        if wire_bytes.len() > max_bytes {
            return Err(HttpBodyError::ResponseTooLarge { max_bytes });
        }
        return Ok(wire_bytes);
    }
    decompress_layers(&wire_bytes, codings.as_slice(), max_bytes)
}

/// Decompresses a potentially truncated HTTP response body prefix according to its
/// `Content-Encoding` header, returning as many valid decompressed bytes as possible up to
/// `max_bytes`.
///
/// Unlike [`decompress_http_body_owned`], this helper:
/// - Caps decompressed output at `max_bytes` without failing with
///   [`HttpBodyError::ResponseTooLarge`] (bounding memory against zip/Brotli bombs while
///   allowing large pages to yield their `<head>` prefix).
/// - Accepts `UnexpectedEof` / truncated stream trailers once at least one valid output byte has
///   been decoded from a compressed layer.
///
/// Still rejects unsupported encodings, more than [`MAX_CONTENT_ENCODING_LAYERS`] stacked layers,
/// and empty or unparseable compressed streams that yield zero bytes before failing.
pub fn decompress_http_body_prefix(
    wire_bytes: &[u8],
    content_encoding: Option<&str>,
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let codings = parse_content_encodings(content_encoding)?;
    if codings.len == 0 {
        return Ok(wire_bytes[..wire_bytes.len().min(max_bytes)].to_vec());
    }
    decompress_layers_prefix(wire_bytes, codings.as_slice(), max_bytes)
}

fn parse_content_encodings(
    content_encoding: Option<&str>,
) -> Result<DecodedCodings, HttpBodyError> {
    let mut out =
        DecodedCodings { items: [ContentCoding::Gzip; MAX_CONTENT_ENCODING_LAYERS], len: 0 };
    let Some(header) = content_encoding else {
        return Ok(out);
    };

    let mut raw = [""; MAX_CONTENT_ENCODING_LAYERS];
    let mut count = 0usize;
    for token in header.split(',').map(str::trim) {
        if token.is_empty() || token.eq_ignore_ascii_case("identity") {
            continue;
        }
        if count < MAX_CONTENT_ENCODING_LAYERS {
            raw[count] = token;
        }
        count += 1;
    }

    if count > MAX_CONTENT_ENCODING_LAYERS {
        return Err(HttpBodyError::TooManyEncodings { count, max: MAX_CONTENT_ENCODING_LAYERS });
    }

    // Validate and store in reverse decode order (RFC 9110 §8.4) before doing any decompression.
    for (idx, token) in raw[..count].iter().rev().enumerate() {
        out.items[idx] = if token.eq_ignore_ascii_case("gzip") {
            ContentCoding::Gzip
        } else if token.eq_ignore_ascii_case("x-gzip") {
            ContentCoding::XGzip
        } else if token.eq_ignore_ascii_case("deflate") {
            ContentCoding::Deflate
        } else if token.eq_ignore_ascii_case("br") {
            ContentCoding::Br
        } else {
            return Err(HttpBodyError::UnsupportedEncoding {
                encoding: sanitize_encoding_label(token),
            });
        };
    }
    out.len = count;
    Ok(out)
}

fn sanitize_encoding_label(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(MAX_UNSUPPORTED_ENCODING_CHARS));
    let mut char_count = 0usize;
    let mut pending_space = false;

    for ch in raw.chars() {
        if ch.is_control() {
            continue;
        }
        if ch.is_whitespace() {
            if char_count > 0 {
                pending_space = true;
            }
            continue;
        }
        if pending_space {
            if char_count + 1 >= MAX_UNSUPPORTED_ENCODING_CHARS {
                break;
            }
            out.push(' ');
            char_count += 1;
            pending_space = false;
        }
        if char_count >= MAX_UNSUPPORTED_ENCODING_CHARS {
            break;
        }
        out.push(ch.to_ascii_lowercase());
        char_count += 1;
    }

    if out.is_empty() { "unknown".to_owned() } else { out }
}

fn decompress_layers(
    wire_bytes: &[u8],
    codings_rev: &[ContentCoding],
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let mut current = Cow::Borrowed(wire_bytes);
    for &coding in codings_rev {
        let decoded = decompress_single_layer(&current, coding, max_bytes)?;
        current = Cow::Owned(decoded);
    }
    Ok(current.into_owned())
}

fn decompress_single_layer(
    input: &[u8],
    coding: ContentCoding,
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let encoding = coding.as_str();
    if input.is_empty() {
        return Err(HttpBodyError::InvalidCompressedStream {
            encoding: encoding.to_owned(),
            message: "empty compressed stream".to_owned(),
        });
    }
    match coding {
        ContentCoding::Gzip | ContentCoding::XGzip => {
            read_bounded_stream(MultiGzDecoder::new(input), encoding, max_bytes)
        }
        ContentCoding::Deflate => {
            match read_bounded_stream(ZlibDecoder::new(input), encoding, max_bytes) {
                // Only fall back to raw RFC 1951 deflate on stream errors — never mask
                // ResponseTooLarge.
                Err(HttpBodyError::InvalidCompressedStream { .. }) => {
                    read_bounded_stream(DeflateDecoder::new(input), encoding, max_bytes)
                }
                other => other,
            }
        }
        ContentCoding::Br => read_bounded_stream(
            BrotliDecompressor::new(Cursor::new(input), BROTLI_BUFFER_BYTES),
            encoding,
            max_bytes,
        ),
    }
}

fn decompress_layers_prefix(
    wire_bytes: &[u8],
    codings_rev: &[ContentCoding],
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let mut current = Cow::Borrowed(wire_bytes);
    for &coding in codings_rev {
        let decoded = decompress_single_layer_prefix(&current, coding, max_bytes)?;
        current = Cow::Owned(decoded);
    }
    Ok(current.into_owned())
}

struct EofTrackingSlice<'a> {
    remaining: &'a [u8],
    hit_eof: bool,
}

impl<'a> EofTrackingSlice<'a> {
    const fn new(remaining: &'a [u8]) -> Self {
        Self { remaining, hit_eof: false }
    }
}

impl Read for EofTrackingSlice<'_> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        if self.remaining.is_empty() {
            self.hit_eof = true;
            return Ok(0);
        }
        let n = buf.len().min(self.remaining.len());
        buf[..n].copy_from_slice(&self.remaining[..n]);
        self.remaining = &self.remaining[n..];
        Ok(n)
    }
}

fn decompress_single_layer_prefix(
    input: &[u8],
    coding: ContentCoding,
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let encoding = coding.as_str();
    if input.is_empty() {
        return Err(HttpBodyError::InvalidCompressedStream {
            encoding: encoding.to_owned(),
            message: "empty compressed stream".to_owned(),
        });
    }
    match coding {
        ContentCoding::Gzip | ContentCoding::XGzip => {
            read_prefix_stream(MultiGzDecoder::new(input), encoding, max_bytes, |_, err| {
                err.kind() == std::io::ErrorKind::UnexpectedEof
            })
        }
        ContentCoding::Deflate => {
            match read_prefix_stream(ZlibDecoder::new(input), encoding, max_bytes, |_, err| {
                err.kind() == std::io::ErrorKind::UnexpectedEof
            }) {
                Err(HttpBodyError::InvalidCompressedStream { .. }) => {
                    read_prefix_stream(DeflateDecoder::new(input), encoding, max_bytes, |_, err| {
                        err.kind() == std::io::ErrorKind::UnexpectedEof
                    })
                }
                other => other,
            }
        }
        ContentCoding::Br => {
            // `brotli_decompressor::Decompressor` surfaces input EOF during `NeedsMoreInput` as
            // `ErrorKind::InvalidData` rather than `UnexpectedEof`; track whether the underlying
            // slice actually hit EOF so genuinely truncated prefixes succeed while corrupt streams
            // still fail closed.
            let decoder =
                BrotliDecompressor::new(EofTrackingSlice::new(input), BROTLI_BUFFER_BYTES);
            read_prefix_stream(decoder, encoding, max_bytes, |dec, err| {
                err.kind() == std::io::ErrorKind::UnexpectedEof
                    || (err.kind() == std::io::ErrorKind::InvalidData && dec.get_ref().hit_eof)
            })
        }
    }
}

/// Streaming multi-member gzip decoder (`RFC 1952`) enforcing an exact decompressed byte ceiling
/// (`max_bytes`) without buffering the full decompressed payload in memory.
pub struct BoundedGzipReader<R: Read> {
    decoder: MultiGzDecoder<R>,
    max_bytes: usize,
    bytes_read: usize,
    limit_exceeded: bool,
    stream_error: Option<String>,
}

impl<R: Read> BoundedGzipReader<R> {
    #[must_use]
    pub fn new(reader: R, max_bytes: usize) -> Self {
        Self {
            decoder: MultiGzDecoder::new(reader),
            max_bytes,
            bytes_read: 0,
            limit_exceeded: false,
            stream_error: None,
        }
    }

    #[must_use]
    pub const fn limit_exceeded(&self) -> bool {
        self.limit_exceeded
    }

    pub const fn take_stream_error(&mut self) -> Option<String> {
        self.stream_error.take()
    }
}

impl<R: Read> Read for BoundedGzipReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        if self.limit_exceeded {
            return Err(std::io::Error::other("decompressed stream exceeded maximum size"));
        }
        if buf.is_empty() {
            return Ok(0);
        }
        let remaining = self.max_bytes.saturating_sub(self.bytes_read);
        loop {
            if remaining == 0 {
                let mut probe = [0u8; 1];
                match self.decoder.read(&mut probe) {
                    Ok(0) => return Ok(0),
                    Ok(_) => {
                        self.limit_exceeded = true;
                        return Err(std::io::Error::other(
                            "decompressed stream exceeded maximum size",
                        ));
                    }
                    Err(err) if err.kind() == std::io::ErrorKind::Interrupted => {}
                    Err(err) => {
                        if self.stream_error.is_none() {
                            self.stream_error = Some(err.to_string());
                        }
                        return Err(err);
                    }
                }
            } else {
                let to_read = buf.len().min(remaining);
                match self.decoder.read(&mut buf[..to_read]) {
                    Ok(n) => {
                        self.bytes_read = self.bytes_read.saturating_add(n);
                        return Ok(n);
                    }
                    Err(err) if err.kind() == std::io::ErrorKind::Interrupted => {}
                    Err(err) => {
                        if self.stream_error.is_none() {
                            self.stream_error = Some(err.to_string());
                        }
                        return Err(err);
                    }
                }
            }
        }
    }
}

fn read_bounded_stream<R: Read>(
    mut reader: R,
    encoding: &str,
    max_bytes: usize,
) -> Result<Vec<u8>, HttpBodyError> {
    let mut out = Vec::new();
    let mut chunk = [0u8; DECOMPRESS_CHUNK_BYTES];
    loop {
        let remaining = max_bytes.saturating_sub(out.len());
        let to_read = remaining.saturating_add(1).min(DECOMPRESS_CHUNK_BYTES);
        match reader.read(&mut chunk[..to_read]) {
            Ok(0) => return Ok(out),
            Ok(n) => {
                if n > remaining {
                    return Err(HttpBodyError::ResponseTooLarge { max_bytes });
                }
                out.extend_from_slice(&chunk[..n]);
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => {}
            Err(err) => {
                return Err(HttpBodyError::InvalidCompressedStream {
                    encoding: encoding.to_owned(),
                    message: err.to_string(),
                });
            }
        }
    }
}

fn read_prefix_stream<R: Read>(
    mut reader: R,
    encoding: &str,
    max_bytes: usize,
    is_truncated_eof: impl Fn(&R, &std::io::Error) -> bool,
) -> Result<Vec<u8>, HttpBodyError> {
    if max_bytes == 0 {
        let mut probe = [0u8; 1];
        loop {
            match reader.read(&mut probe) {
                Ok(_) => return Ok(Vec::new()),
                Err(err) if err.kind() == std::io::ErrorKind::Interrupted => {}
                Err(err) => {
                    return Err(HttpBodyError::InvalidCompressedStream {
                        encoding: encoding.to_owned(),
                        message: err.to_string(),
                    });
                }
            }
        }
    }

    let mut out = Vec::new();
    let mut chunk = [0u8; DECOMPRESS_CHUNK_BYTES];
    loop {
        let remaining = max_bytes.saturating_sub(out.len());
        if remaining == 0 {
            return Ok(out);
        }
        let to_read = remaining.min(DECOMPRESS_CHUNK_BYTES);
        match reader.read(&mut chunk[..to_read]) {
            Ok(0) => return Ok(out),
            Ok(n) => {
                out.extend_from_slice(&chunk[..n]);
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => {}
            Err(err) if !out.is_empty() && is_truncated_eof(&reader, &err) => {
                return Ok(out);
            }
            Err(err) => {
                return Err(HttpBodyError::InvalidCompressedStream {
                    encoding: encoding.to_owned(),
                    message: err.to_string(),
                });
            }
        }
    }
}

/// Decodes owned XML, HTML, JSON, or plain-text bytes into a Rust `String`, honoring an optional
/// HTTP `Content-Type` header with MIME-aware charset precedence.
///
/// Charset precedence:
/// 1. Leading BOM (`UTF-8`, `UTF-16LE`, `UTF-16BE`)
/// 2. BOM-less `UTF-16LE` / `UTF-16BE` NUL-interleaved heuristic
/// 3. Explicit XML prolog (`<?xml ... encoding="..."?>`, skipped for JSON and `text/plain`)
/// 4. HTTP `Content-Type` `charset=` parameter
/// 5. Hardened HTML `<meta charset=...>` / `<meta http-equiv="Content-Type" ...>` prescan (only
///    for `text/html`, `application/xhtml+xml`, or absent `Content-Type` that does not look like
///    JSON/XML/RSS/Atom/RDF)
/// 6. Valid `UTF-8`, falling back to `WINDOWS_1252`
///
/// When the resolved encoding is `UTF-8` with no BOM and `bytes` is valid `UTF-8`, converts the
/// `Vec<u8>` into a `String` without copying, and returns it directly whenever no leading BOM,
/// XML-prolog whitespace, or XML prolog encoding rewrite is needed.
#[must_use]
pub fn decode_xml_or_text_owned(bytes: Vec<u8>, content_type: Option<&str>) -> String {
    let mime = classify_mime(content_type);
    let decoded = if let Some((enc, bom_len)) = Encoding::for_bom(&bytes) {
        enc.decode_without_bom_handling(&bytes[bom_len..]).0.into_owned()
    } else {
        match bytes.as_slice() {
            [b0, 0, b2, 0, ..] if *b0 != 0 && *b2 != 0 => {
                UTF_16LE.decode_without_bom_handling(&bytes).0.into_owned()
            }
            [0, b1, 0, b3, ..] if *b1 != 0 && *b3 != 0 => {
                UTF_16BE.decode_without_bom_handling(&bytes).0.into_owned()
            }
            _ => match detect_declared_encoding(&bytes, content_type, mime) {
                Some(declared) if declared == UTF_8 => {
                    String::from_utf8(bytes).unwrap_or_else(|err| {
                        UTF_8.decode_without_bom_handling(err.as_bytes()).0.into_owned()
                    })
                }
                Some(declared) => declared.decode_without_bom_handling(&bytes).0.into_owned(),
                None => String::from_utf8(bytes).unwrap_or_else(|err| {
                    WINDOWS_1252.decode_without_bom_handling(err.as_bytes()).0.into_owned()
                }),
            },
        }
    };

    finalize_decoded_text(decoded, mime)
}

/// Decompresses an owned HTTP response body within `max_bytes` and decodes it to text, combining
/// [`decompress_http_body_owned`] and [`decode_xml_or_text_owned`].
pub fn decode_http_text_body_owned(
    wire_bytes: Vec<u8>,
    content_encoding: Option<&str>,
    content_type: Option<&str>,
    max_bytes: usize,
) -> Result<String, HttpBodyError> {
    let decoded_bytes = decompress_http_body_owned(wire_bytes, content_encoding, max_bytes)?;
    Ok(decode_xml_or_text_owned(decoded_bytes, content_type))
}

/// Decodes a potentially truncated XML/HTML/text byte prefix into a `String`, trimming an
/// incomplete trailing multi-byte UTF-8 sequence so valid UTF-8 prefixes do not fall back to
/// `Windows-1252`.
#[must_use]
pub(crate) fn decode_xml_or_text_prefix_owned(
    mut bytes: Vec<u8>,
    content_type: Option<&str>,
) -> String {
    trim_truncated_trailing_utf8(&mut bytes, content_type);
    decode_xml_or_text_owned(bytes, content_type)
}

/// Decompresses a potentially truncated HTTP response body prefix up to `max_bytes` and decodes
/// the result to UTF-8 text, combining [`decompress_http_body_prefix`] and
/// [`decode_xml_or_text_owned`].
///
/// Strips an incomplete trailing multi-byte UTF-8 sequence when the prefix was cut mid-character
/// so valid UTF-8 HTML `<head>` prefixes never fall back to `Windows-1252`.
pub fn decode_http_text_prefix(
    wire_bytes: &[u8],
    content_encoding: Option<&str>,
    content_type: Option<&str>,
    max_bytes: usize,
) -> Result<String, HttpBodyError> {
    let decoded_bytes = decompress_http_body_prefix(wire_bytes, content_encoding, max_bytes)?;
    Ok(decode_xml_or_text_prefix_owned(decoded_bytes, content_type))
}

fn trim_truncated_trailing_utf8(bytes: &mut Vec<u8>, content_type: Option<&str>) {
    if bytes.is_empty() || Encoding::for_bom(bytes).is_some() {
        return;
    }
    if matches!(bytes.as_slice(), [b0, 0, b2, 0, ..] if *b0 != 0 && *b2 != 0)
        || matches!(bytes.as_slice(), [0, b1, 0, b3, ..] if *b1 != 0 && *b3 != 0)
    {
        return;
    }
    let mime = classify_mime(content_type);
    let declared = detect_declared_encoding(bytes, content_type, mime);
    if let Some(enc) = declared
        && enc != UTF_8
    {
        return;
    }
    if let Err(err) = std::str::from_utf8(bytes)
        && err.error_len().is_none()
    {
        let valid_up_to = err.valid_up_to();
        let trailing_len = bytes.len().saturating_sub(valid_up_to);
        let declared_utf8 = declared == Some(UTF_8);
        let has_prior_multibyte_utf8 = !bytes[..valid_up_to].is_ascii();
        if declared_utf8 || has_prior_multibyte_utf8 || trailing_len >= 2 {
            bytes.truncate(valid_up_to);
        }
    }
}

fn classify_mime(content_type: Option<&str>) -> MimeClass {
    let Some(raw) = content_type else {
        return MimeClass::Unknown;
    };
    let essence = raw.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
    if essence.is_empty() || essence == "application/octet-stream" {
        return MimeClass::Unknown;
    }
    if essence == "application/json" || essence == "text/json" || essence.ends_with("+json") {
        MimeClass::Json
    } else if essence == "text/plain" {
        MimeClass::PlainText
    } else if essence == "text/html" || essence == "application/xhtml+xml" {
        MimeClass::HtmlOrXhtml
    } else if matches!(
        essence.as_str(),
        "application/xml" | "text/xml" | "application/rss" | "text/rss" | "application/atom"
    ) || essence.ends_with("+xml")
    {
        MimeClass::NonXhtmlXml
    } else {
        MimeClass::Other
    }
}

const fn permits_xml_prolog(mime: MimeClass) -> bool {
    matches!(mime, MimeClass::NonXhtmlXml | MimeClass::HtmlOrXhtml | MimeClass::Unknown)
}

fn permits_html_meta(mime: MimeClass, ascii: &str) -> bool {
    match mime {
        MimeClass::HtmlOrXhtml => true,
        MimeClass::Unknown => !looks_like_non_html_document(ascii),
        MimeClass::Json | MimeClass::PlainText | MimeClass::NonXhtmlXml | MimeClass::Other => false,
    }
}

fn starts_with_xml_decl(s: &str) -> bool {
    s.starts_with("<?xml") && s.as_bytes().get(5).is_some_and(u8::is_ascii_whitespace)
}

fn looks_like_non_html_document(ascii: &str) -> bool {
    let trimmed = ascii.trim_start();
    trimmed.starts_with(['{', '['])
        || starts_with_xml_decl(trimmed)
        || starts_with_ascii_tag(trimmed, "<rss", true)
        || starts_with_ascii_tag(trimmed, "<feed", true)
        || trimmed.get(..5).is_some_and(|head| head.eq_ignore_ascii_case("<rdf:"))
}

fn finalize_decoded_text(decoded: String, mime: MimeClass) -> String {
    let without_bom = decoded.strip_prefix('\u{FEFF}');
    let base = without_bom.unwrap_or(&decoded);

    if permits_xml_prolog(mime) {
        let trimmed = base.trim_start();
        if starts_with_xml_decl(trimmed)
            && let Some(prolog_end) = trimmed.find("?>")
        {
            let prolog = &trimmed[..prolog_end + 2];
            if let Some(normalized_prolog) = normalize_xml_prolog_encoding(prolog) {
                return format!("{normalized_prolog}{}", &trimmed[prolog_end + 2..]);
            }
            if trimmed.len() == decoded.len() {
                return decoded;
            }
            return trimmed.to_owned();
        }
    }

    if without_bom.is_some() { base.to_owned() } else { decoded }
}

fn detect_declared_encoding(
    bytes: &[u8],
    content_type: Option<&str>,
    mime: MimeClass,
) -> Option<&'static Encoding> {
    let header_encoding = || {
        content_type.and_then(extract_charset_from_content_type).and_then(resolve_declared_encoding)
    };

    if !permits_xml_prolog(mime) {
        return header_encoding();
    }

    let head = &bytes[..bytes.len().min(CHARSET_SNIFF_BYTES)];
    let ascii: String =
        head.iter().map(|&b| if b.is_ascii() { char::from(b) } else { ' ' }).collect();

    sniff_xml_prolog_encoding(&ascii).or_else(header_encoding).or_else(|| {
        if permits_html_meta(mime, &ascii) { sniff_html_meta_encoding(&ascii) } else { None }
    })
}

fn resolve_declared_encoding(label: &str) -> Option<&'static Encoding> {
    let enc = Encoding::for_label(label.trim().as_bytes())?;
    // Per WHATWG HTML §13.2.3.2, non-ASCII-compatible labels (such as UTF-16LE/BE) declared
    // inside an ASCII-compatible byte stream are remapped to UTF-8 so mislabeled UTF-8
    // documents are never decoded into UTF-16 garbage.
    Some(if enc.is_ascii_compatible() { enc } else { UTF_8 })
}

fn starts_with_ascii_tag(slice: &str, prefix: &str, allow_end_or_gt: bool) -> bool {
    let Some(head) = slice.get(..prefix.len()) else {
        return false;
    };
    if !head.eq_ignore_ascii_case(prefix) {
        return false;
    }
    match slice.as_bytes().get(prefix.len()) {
        Some(&b) if b.is_ascii_whitespace() || b == b'/' => true,
        Some(b'>') | None => allow_end_or_gt,
        Some(_) => false,
    }
}

fn sniff_xml_prolog_encoding(ascii: &str) -> Option<&'static Encoding> {
    let trimmed = ascii.trim_start();
    if starts_with_xml_decl(trimmed)
        && let Some(prolog_end) = trimmed.find("?>")
        && let Some((attrs, _)) = parse_tag_attrs(&trimmed[5..prolog_end], false)
        && let Some(&(_, label)) = attrs.iter().find(|(k, _)| k.eq_ignore_ascii_case("encoding"))
    {
        return resolve_declared_encoding(label);
    }
    None
}

fn skip_rawtext_element(
    ascii: &str,
    tag_start: usize,
    open_tag: &str,
    close_tag: &str,
) -> Option<usize> {
    let rest = &ascii[tag_start..];
    let (_, consumed) = parse_tag_attrs(&rest[open_tag.len()..], true)?;
    let mut scan = tag_start + open_tag.len() + consumed;
    while let Some(rel) = ascii[scan..].find('<') {
        let candidate_start = scan + rel;
        let candidate = &ascii[candidate_start..];
        if starts_with_ascii_tag(candidate, close_tag, true) {
            let gt_rel = candidate[close_tag.len()..].find('>')?;
            return Some(candidate_start + close_tag.len() + gt_rel + 1);
        }
        scan = candidate_start + 1;
    }
    None
}

fn sniff_html_meta_encoding(ascii: &str) -> Option<&'static Encoding> {
    let mut cursor = 0usize;
    'tags: while let Some(rel) = ascii[cursor..].find('<') {
        let tag_start = cursor + rel;
        let rest = &ascii[tag_start..];
        if let Some(after_comment_open) = rest.strip_prefix("<!--") {
            let Some(end_rel) = after_comment_open.find("-->") else {
                break;
            };
            cursor = tag_start + 4 + end_rel + 3;
            continue;
        }
        if starts_with_ascii_tag(rest, "</head", true) || starts_with_ascii_tag(rest, "<body", true)
        {
            break;
        }
        for (open_tag, close_tag) in
            [("<title", "</title"), ("<script", "</script"), ("<style", "</style")]
        {
            if starts_with_ascii_tag(rest, open_tag, true) {
                cursor = skip_rawtext_element(ascii, tag_start, open_tag, close_tag)?;
                continue 'tags;
            }
        }
        if starts_with_ascii_tag(rest, "<meta", false) {
            let Some((attrs, consumed)) = parse_tag_attrs(&rest[5..], true) else {
                break;
            };
            if let Some(label) = extract_charset_from_meta_attrs(&attrs)
                && let Some(enc) = resolve_declared_encoding(label)
            {
                return Some(enc);
            }
            cursor = tag_start + 5 + consumed;
            continue;
        }
        cursor = tag_start + 1;
    }
    None
}

fn parse_tag_attrs(input: &str, require_closing_gt: bool) -> Option<(Vec<(&str, &str)>, usize)> {
    let bytes = input.as_bytes();
    let mut pos = 0usize;
    let mut attrs = Vec::new();
    while pos < bytes.len() {
        while pos < bytes.len() && (bytes[pos].is_ascii_whitespace() || bytes[pos] == b'/') {
            pos += 1;
        }
        if pos >= bytes.len() {
            break;
        }
        if bytes[pos] == b'>' {
            return Some((attrs, pos + 1));
        }
        if bytes[pos] == b'=' {
            pos += 1;
            continue;
        }
        let name_start = pos;
        while pos < bytes.len()
            && !bytes[pos].is_ascii_whitespace()
            && !matches!(bytes[pos], b'=' | b'>' | b'/')
        {
            pos += 1;
        }
        let name = &input[name_start..pos];
        while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if pos >= bytes.len() || bytes[pos] != b'=' {
            continue;
        }
        pos += 1;
        while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if pos >= bytes.len() {
            break;
        }
        if matches!(bytes[pos], b'"' | b'\'') {
            let quote = bytes[pos];
            pos += 1;
            let val_start = pos;
            while pos < bytes.len() && bytes[pos] != quote {
                pos += 1;
            }
            if pos >= bytes.len() {
                break;
            }
            attrs.push((name, &input[val_start..pos]));
            pos += 1;
        } else if bytes[pos] != b'>' {
            let val_start = pos;
            while pos < bytes.len() && !bytes[pos].is_ascii_whitespace() && bytes[pos] != b'>' {
                pos += 1;
            }
            let raw = &input[val_start..pos];
            let val = if bytes.get(pos) == Some(&b'>') {
                raw.strip_suffix('/').unwrap_or(raw)
            } else {
                raw
            };
            attrs.push((name, val));
        }
    }
    (!require_closing_gt).then_some((attrs, pos))
}

fn extract_charset_from_meta_attrs<'a>(attrs: &[(&'a str, &'a str)]) -> Option<&'a str> {
    if let Some(&(_, charset)) = attrs.iter().find(|(k, _)| k.eq_ignore_ascii_case("charset")) {
        let trimmed = charset.trim();
        if !trimmed.is_empty() {
            return Some(trimmed);
        }
    }
    let is_content_type = attrs
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case("http-equiv"))
        .is_some_and(|(_, v)| v.trim().eq_ignore_ascii_case("content-type"));
    if !is_content_type {
        return None;
    }
    let (_, content) = attrs.iter().find(|(k, _)| k.eq_ignore_ascii_case("content"))?;
    extract_charset_from_content_type(content)
}

fn extract_charset_from_content_type(content: &str) -> Option<&str> {
    let bytes = content.as_bytes();
    let mut pos = 0usize;

    while pos < bytes.len() {
        while pos < bytes.len() && (bytes[pos].is_ascii_whitespace() || bytes[pos] == b';') {
            pos += 1;
        }
        if pos >= bytes.len() {
            break;
        }

        let name_start = pos;
        while pos < bytes.len() && bytes[pos] != b'=' && bytes[pos] != b';' {
            pos += 1;
        }
        let name = content[name_start..pos].trim();

        if pos >= bytes.len() {
            break;
        }
        if bytes[pos] == b';' {
            pos += 1;
            continue;
        }

        // Consume '=' and optional leading whitespace before value.
        pos += 1;
        while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if pos >= bytes.len() {
            break;
        }

        let value = if matches!(bytes[pos], b'"' | b'\'') {
            parse_quoted_param_value(content, &mut pos)
        } else {
            let val_start = pos;
            while pos < bytes.len() && bytes[pos] != b';' {
                pos += 1;
            }
            let raw = content[val_start..pos].trim();
            Some(raw.split(|c: char| c.is_ascii_whitespace()).next().unwrap_or(""))
        };

        if name.eq_ignore_ascii_case("charset")
            && let Some(label) = value
            && !label.is_empty()
        {
            return Some(label);
        }
    }

    None
}

fn parse_quoted_param_value<'a>(content: &'a str, pos: &mut usize) -> Option<&'a str> {
    let bytes = content.as_bytes();
    let quote = bytes[*pos];
    *pos += 1;
    let val_start = *pos;
    let mut closed = false;

    while *pos < bytes.len() {
        if bytes[*pos] == b'\\' && *pos + 1 < bytes.len() {
            *pos += 1;
            if bytes[*pos].is_ascii() {
                *pos += 1;
            }
            continue;
        }
        if bytes[*pos] == quote {
            closed = true;
            break;
        }
        *pos += 1;
    }

    let val_end = *pos;
    if closed {
        *pos += 1;
    }
    while *pos < bytes.len() && bytes[*pos] != b';' {
        *pos += 1;
    }

    closed.then(|| content[val_start..val_end].trim())
}

fn normalize_xml_prolog_encoding(prolog: &str) -> Option<String> {
    if !starts_with_xml_decl(prolog) || !prolog.ends_with("?>") {
        return None;
    }
    let bytes = prolog.as_bytes();
    let limit = prolog.len().saturating_sub(2);
    let mut pos = 5usize;

    while pos < limit {
        let mut had_ws = false;
        while pos < limit && bytes[pos].is_ascii_whitespace() {
            pos += 1;
            had_ws = true;
        }
        if !had_ws || pos >= limit {
            break;
        }

        let name_start = pos;
        while pos < limit
            && !bytes[pos].is_ascii_whitespace()
            && !matches!(bytes[pos], b'=' | b'"' | b'\'')
        {
            pos += 1;
        }
        let name = &prolog[name_start..pos];

        while pos < limit && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if pos >= limit || bytes[pos] != b'=' {
            break;
        }
        pos += 1;

        while pos < limit && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if pos >= limit || !matches!(bytes[pos], b'"' | b'\'') {
            break;
        }

        let quote = bytes[pos];
        pos += 1;
        let val_start = pos;
        while pos < limit && bytes[pos] != quote {
            pos += 1;
        }
        if pos >= limit {
            break;
        }
        let close_quote_pos = pos;
        pos += 1;

        if name.eq_ignore_ascii_case("encoding") {
            let declared = prolog[val_start..close_quote_pos].trim();
            if declared.eq_ignore_ascii_case("utf-8") || declared.eq_ignore_ascii_case("utf8") {
                return None;
            }
            return Some(format!("{}UTF-8{}", &prolog[..val_start], &prolog[close_quote_pos..]));
        }
    }

    None
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use std::io::Write as _;

    use encoding_rs::SHIFT_JIS;
    use flate2::{
        Compression,
        write::{DeflateEncoder, GzEncoder, ZlibEncoder},
    };

    use super::*;

    /// Valid RFC 7932 Brotli encoding of:
    /// `\xEF\xBB\xBF<?xml version="1.0" encoding="utf-8"?><rss><title>Café — Brotli</title></rss>`
    const BROTLI_XML_WITH_BOM: &[u8] = &[
        0x1F, 0x52, 0x00, 0x00, 0x8D, 0xC3, 0x38, 0x46, 0x1C, 0x3F, 0xED, 0xC6, 0x54, 0xCA, 0xBD,
        0xBC, 0xEB, 0xC9, 0x72, 0xF9, 0x04, 0x52, 0x52, 0x6C, 0x36, 0x9B, 0x40, 0x2D, 0x42, 0x16,
        0x04, 0x8E, 0x71, 0xC0, 0x7E, 0x2D, 0x8B, 0x2F, 0xD7, 0x42, 0xA3, 0x0C, 0x3B, 0x60, 0xEB,
        0xF1, 0xD0, 0xE2, 0xF7, 0x90, 0x5F, 0x96, 0x14, 0x33, 0xB7, 0x90, 0x51, 0xA8, 0x22, 0x57,
        0x44, 0xED, 0x07, 0x35, 0x87, 0x65, 0x87, 0x9F, 0x0B, 0x94, 0x00,
    ];

    /// Valid RFC 7932 Brotli decompression bomb: 14 compressed bytes expand to 131,072 bytes of `'A'`.
    const BROTLI_BOMB_128K: &[u8] =
        &[0x5F, 0xFF, 0xFF, 0x81, 0x5F, 0x22, 0x28, 0x1E, 0x0B, 0x04, 0x72, 0xEF, 0x03, 0x00];

    /// Valid RFC 7932 Brotli encoding of `b"hello"` (5 bytes).
    const BROTLI_HELLO: &[u8] = &[0x0F, 0x02, 0x80, 0x68, 0x65, 0x6C, 0x6C, 0x6F, 0x03];

    /// Valid RFC 7932 Brotli encoding of `b""` (0 bytes).
    const BROTLI_EMPTY: &[u8] = &[0x3F];

    fn gzip_compress(data: &[u8]) -> Vec<u8> {
        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(data).unwrap();
        enc.finish().unwrap()
    }

    fn zlib_compress(data: &[u8]) -> Vec<u8> {
        let mut enc = ZlibEncoder::new(Vec::new(), Compression::default());
        enc.write_all(data).unwrap();
        enc.finish().unwrap()
    }

    fn raw_deflate_compress(data: &[u8]) -> Vec<u8> {
        let mut enc = DeflateEncoder::new(Vec::new(), Compression::default());
        enc.write_all(data).unwrap();
        enc.finish().unwrap()
    }

    #[test]
    fn decompress_identity_empty_and_none_enforces_exact_bounds() {
        assert_eq!(decompress_http_body_owned(b"hello".to_vec(), None, 5).unwrap(), b"hello");
        assert_eq!(decompress_http_body_owned(b"hello".to_vec(), Some(""), 5).unwrap(), b"hello");
        assert_eq!(
            decompress_http_body_owned(b"hello".to_vec(), Some("identity"), 5).unwrap(),
            b"hello"
        );
        assert_eq!(
            decompress_http_body_owned(b"hello".to_vec(), Some(" , IDENTITY , identity "), 5)
                .unwrap(),
            b"hello"
        );
        assert_eq!(decompress_http_body_owned(Vec::new(), None, 0).unwrap(), b"");

        assert_eq!(
            decompress_http_body_owned(b"hello!".to_vec(), None, 5).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 5 }
        );
        assert_eq!(
            decompress_http_body_owned(b"x".to_vec(), Some("identity"), 0).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 0 }
        );
    }

    #[test]
    fn decompress_gzip_x_gzip_and_multi_member_gzip() {
        let gz = gzip_compress(b"hello gzip");
        assert_eq!(
            decompress_http_body_owned(gz.clone(), Some("gzip"), 64).unwrap(),
            b"hello gzip"
        );
        assert_eq!(decompress_http_body_owned(gz, Some("  X-GZIP "), 64).unwrap(), b"hello gzip");

        // Multi-member gzip stream (RFC 1952 concatenation of two gzip members).
        let mut multi = gzip_compress(b"first-");
        multi.extend_from_slice(&gzip_compress(b"second"));
        assert_eq!(
            decompress_http_body_owned(multi.clone(), Some("gzip"), 12).unwrap(),
            b"first-second"
        );
        assert_eq!(
            decompress_http_body_owned(multi.clone(), Some("gzip"), 11).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 11 }
        );
        assert_eq!(
            decompress_http_body_owned(multi, Some("gzip"), 6).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 6 }
        );
    }

    #[test]
    fn decompress_deflate_supports_zlib_and_raw_rfc1951_without_masking_size_limit() {
        let payload = b"deflate payload with repeated text repeated text repeated text";

        let zlib = zlib_compress(payload);
        assert_eq!(
            decompress_http_body_owned(zlib.clone(), Some("deflate"), payload.len()).unwrap(),
            payload
        );
        assert_eq!(
            decompress_http_body_owned(zlib, Some("deflate"), payload.len() - 1).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: payload.len() - 1 }
        );

        let raw = raw_deflate_compress(payload);
        assert_eq!(
            decompress_http_body_owned(raw.clone(), Some("DEFLATE"), payload.len()).unwrap(),
            payload
        );
        assert_eq!(
            decompress_http_body_owned(raw, Some("deflate"), payload.len() - 1).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: payload.len() - 1 }
        );

        // A zlib decompression bomb must immediately return ResponseTooLarge rather than falling
        // back to raw DeflateDecoder and returning InvalidCompressedStream.
        let zlib_bomb = zlib_compress(&vec![b'Z'; 128 * 1024]);
        assert_eq!(
            decompress_http_body_owned(zlib_bomb, Some("deflate"), 1024).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 1024 }
        );

        // Raw RFC 1951 deflate bomb is also aborted at max_bytes.
        let raw_bomb = raw_deflate_compress(&vec![b'R'; 128 * 1024]);
        assert_eq!(
            decompress_http_body_owned(raw_bomb, Some("deflate"), 1024).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 1024 }
        );

        // Gzip bomb and stacked outer bomb are aborted at max_bytes.
        let gz_bomb = gzip_compress(&vec![b'G'; 128 * 1024]);
        assert_eq!(
            decompress_http_body_owned(gz_bomb, Some("gzip"), 1024).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 1024 }
        );
        let stacked_bomb = gzip_compress(&zlib_compress(&vec![b'S'; 128 * 1024]));
        assert_eq!(
            decompress_http_body_owned(stacked_bomb, Some("deflate, gzip"), 1024).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 1024 }
        );
    }

    #[test]
    fn decompress_brotli_xml_bom_and_bomb_limit() {
        let expected_xml =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — Brotli</title></rss>";
        let decoded_text =
            decode_http_text_body_owned(BROTLI_XML_WITH_BOM.to_vec(), Some("br"), None, 1024)
                .unwrap();
        assert_eq!(decoded_text, expected_xml);

        // Exact boundary checks on Brotli, including max_bytes == 0.
        assert_eq!(
            decompress_http_body_owned(BROTLI_HELLO.to_vec(), Some("br"), 5).unwrap(),
            b"hello"
        );
        assert_eq!(
            decompress_http_body_owned(BROTLI_HELLO.to_vec(), Some("br"), 4).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 4 }
        );
        assert_eq!(decompress_http_body_owned(BROTLI_EMPTY.to_vec(), Some("br"), 0).unwrap(), b"");
        assert_eq!(
            decompress_http_body_owned(BROTLI_HELLO.to_vec(), Some("br"), 0).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 0 }
        );

        // 14-byte Brotli bomb decompressing to 128 KiB must abort cleanly at max_bytes.
        assert!(BROTLI_BOMB_128K.len() < 100);
        assert_eq!(
            decompress_http_body_owned(BROTLI_BOMB_128K.to_vec(), Some("br"), 64 * 1024)
                .unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 64 * 1024 }
        );
        // Full 128 KiB succeeds when ceiling equals exact expanded size.
        let expanded =
            decompress_http_body_owned(BROTLI_BOMB_128K.to_vec(), Some("br"), 128 * 1024).unwrap();
        assert_eq!(expanded.len(), 128 * 1024);
        assert!(expanded.iter().all(|&b| b == b'A'));
    }

    #[test]
    fn decompress_stacked_encodings_in_reverse_order_and_respects_layer_cap() {
        let original = b"stacked encoding test payload";

        // Applied in order: gzip first, then deflate => header "gzip, deflate"
        // Decoded in reverse order: deflate first, then gzip.
        let gzip_then_deflate = zlib_compress(&gzip_compress(original));
        assert_eq!(
            decompress_http_body_owned(gzip_then_deflate.clone(), Some("gzip, deflate"), 1024)
                .unwrap(),
            original
        );
        // Wrong order must fail.
        assert!(matches!(
            decompress_http_body_owned(gzip_then_deflate, Some("deflate, gzip"), 1024)
                .unwrap_err(),
            HttpBodyError::InvalidCompressedStream { encoding, .. } if encoding == "gzip"
        ));

        // Applied in order: deflate first, then gzip => header "deflate, gzip"
        // Mixed case, extra spaces, and ignored "identity" tokens.
        let deflate_then_gzip = gzip_compress(&raw_deflate_compress(original));
        assert_eq!(
            decompress_http_body_owned(
                deflate_then_gzip,
                Some(" identity , DEFLATE , , X-GZip , identity "),
                1024
            )
            .unwrap(),
            original
        );

        // Exactly MAX_CONTENT_ENCODING_LAYERS (4) succeeds.
        let four_layers =
            gzip_compress(&zlib_compress(&gzip_compress(&raw_deflate_compress(original))));
        assert_eq!(
            decompress_http_body_owned(
                four_layers.clone(),
                Some("deflate, gzip, deflate, gzip"),
                1024
            )
            .unwrap(),
            original
        );

        // 5 layers (> MAX_CONTENT_ENCODING_LAYERS) is rejected.
        let five_layers = gzip_compress(&four_layers);
        assert_eq!(
            decompress_http_body_owned(
                five_layers,
                Some("deflate, gzip, deflate, gzip, gzip"),
                1024
            )
            .unwrap_err(),
            HttpBodyError::TooManyEncodings { count: 5, max: MAX_CONTENT_ENCODING_LAYERS }
        );
    }

    #[test]
    fn decompress_rejects_unknown_encodings_and_corrupt_or_truncated_streams() {
        assert_eq!(
            decompress_http_body_owned(b"payload".to_vec(), Some("foo"), 1024).unwrap_err(),
            HttpBodyError::UnsupportedEncoding { encoding: "foo".to_owned() }
        );
        assert_eq!(
            decompress_http_body_owned(b"payload".to_vec(), Some("gzip, ZSTD"), 1024).unwrap_err(),
            HttpBodyError::UnsupportedEncoding { encoding: "zstd".to_owned() }
        );

        // Sanitization of control characters, repeated whitespace, and long unsupported tokens.
        assert_eq!(
            decompress_http_body_owned(b"payload".to_vec(), Some("bad\u{001b}[31m\nenc"), 1024)
                .unwrap_err(),
            HttpBodyError::UnsupportedEncoding { encoding: "bad[31menc".to_owned() }
        );
        let long_header = format!("  BAD   {}  ", "X".repeat(64));
        let long_err =
            decompress_http_body_owned(b"payload".to_vec(), Some(&long_header), 1024).unwrap_err();
        let HttpBodyError::UnsupportedEncoding { encoding: sanitized } = long_err else {
            panic!("expected UnsupportedEncoding, got: {long_err:?}");
        };
        assert_eq!(sanitized.chars().count(), MAX_UNSUPPORTED_ENCODING_CHARS);
        assert!(sanitized.starts_with("bad x"));
        assert!(!sanitized.chars().any(char::is_control));

        // 0-byte wire input for gzip, deflate, and br cleanly returns InvalidCompressedStream.
        for coding in ["gzip", "x-gzip", "deflate", "br"] {
            let empty_err = decompress_http_body_owned(Vec::new(), Some(coding), 1024).unwrap_err();
            assert!(
                matches!(empty_err, HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == coding),
                "expected InvalidCompressedStream for empty {coding}, got: {empty_err:?}"
            );
        }

        // Corrupt bytes for gzip, deflate, br
        for coding in ["gzip", "deflate", "br"] {
            let err = decompress_http_body_owned(
                b"not a valid compressed stream".to_vec(),
                Some(coding),
                1024,
            )
            .unwrap_err();
            assert!(
                matches!(err, HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == coding),
                "expected InvalidCompressedStream for {coding}, got: {err:?}"
            );
        }

        // Truncated streams for gzip, zlib, raw deflate, br
        let gz = gzip_compress(b"hello world from gzip");
        assert!(matches!(
            decompress_http_body_owned(gz[..gz.len() / 2].to_vec(), Some("gzip"), 1024)
                .unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "gzip"
        ));

        let zl = zlib_compress(b"hello world from zlib");
        assert!(matches!(
            decompress_http_body_owned(zl[..zl.len() / 2].to_vec(), Some("deflate"), 1024)
                .unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "deflate"
        ));

        let rd = raw_deflate_compress(b"hello world from raw deflate");
        assert!(matches!(
            decompress_http_body_owned(rd[..rd.len() / 2].to_vec(), Some("deflate"), 1024)
                .unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "deflate"
        ));

        assert!(matches!(
            decompress_http_body_owned(
                BROTLI_XML_WITH_BOM[..BROTLI_XML_WITH_BOM.len() / 2].to_vec(),
                Some("br"),
                1024
            )
            .unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "br"
        ));

        // Corrupt gzip CRC32 trailer and trailing garbage after a valid member must fail.
        let mut bad_crc_gz = gzip_compress(b"hello");
        let len = bad_crc_gz.len();
        bad_crc_gz[len - 5] ^= 0xFF;
        assert!(matches!(
            decompress_http_body_owned(bad_crc_gz, Some("gzip"), 5).unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "gzip"
        ));

        let mut trailing_garbage_gz = gzip_compress(b"hello");
        trailing_garbage_gz.extend_from_slice(b"junk");
        assert!(matches!(
            decompress_http_body_owned(trailing_garbage_gz, Some("gzip"), 64).unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "gzip"
        ));

        // Corrupt zlib adler32 checksum must fail even with raw-deflate fallback.
        let mut bad_adler = zlib_compress(b"hello world");
        let zlen = bad_adler.len();
        bad_adler[zlen - 1] ^= 0xFF;
        assert!(matches!(
            decompress_http_body_owned(bad_adler, Some("deflate"), 64).unwrap_err(),
            HttpBodyError::InvalidCompressedStream { ref encoding, .. } if encoding == "deflate"
        ));
    }

    #[test]
    fn decompress_exact_chunk_and_zero_boundaries_across_codecs() {
        // Test exact boundary around 0 bytes and around DECOMPRESS_CHUNK_BYTES (16 KiB).
        let empty_gz = gzip_compress(b"");
        let one_gz = gzip_compress(b"a");
        assert_eq!(decompress_http_body_owned(empty_gz, Some("gzip"), 0).unwrap(), b"");
        assert_eq!(
            decompress_http_body_owned(one_gz, Some("gzip"), 0).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 0 }
        );

        let empty_zl = zlib_compress(b"");
        let one_zl = zlib_compress(b"a");
        assert_eq!(decompress_http_body_owned(empty_zl, Some("deflate"), 0).unwrap(), b"");
        assert_eq!(
            decompress_http_body_owned(one_zl, Some("deflate"), 0).unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: 0 }
        );

        let exact_chunk = vec![b'k'; DECOMPRESS_CHUNK_BYTES];
        let chunk_gz = gzip_compress(&exact_chunk);
        assert_eq!(
            decompress_http_body_owned(chunk_gz.clone(), Some("gzip"), DECOMPRESS_CHUNK_BYTES)
                .unwrap(),
            exact_chunk
        );
        assert_eq!(
            decompress_http_body_owned(chunk_gz, Some("gzip"), DECOMPRESS_CHUNK_BYTES - 1)
                .unwrap_err(),
            HttpBodyError::ResponseTooLarge { max_bytes: DECOMPRESS_CHUNK_BYTES - 1 }
        );
    }

    #[test]
    fn decode_xml_or_text_bytes_handles_utf16_bom_bomless_and_encoding_prolog() {
        let raw_xml = r#"<?xml version="1.0" encoding="utf-16"?><rss version="2.0"><channel><title>Petzold</title></channel></rss>"#;

        // UTF-16LE with BOM
        let mut little_endian_bom = vec![0xFF, 0xFE];
        for unit in raw_xml.encode_utf16() {
            little_endian_bom.extend_from_slice(&unit.to_le_bytes());
        }
        let from_little_endian_bom = decode_xml_or_text_owned(little_endian_bom.clone(), None);
        assert!(from_little_endian_bom.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(from_little_endian_bom.contains("<title>Petzold</title>"));

        // UTF-16BE with BOM
        let mut big_endian_bom = vec![0xFE, 0xFF];
        for unit in raw_xml.encode_utf16() {
            big_endian_bom.extend_from_slice(&unit.to_be_bytes());
        }
        let from_big_endian_bom = decode_xml_or_text_owned(big_endian_bom.clone(), None);
        assert!(from_big_endian_bom.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(from_big_endian_bom.contains("<title>Petzold</title>"));

        // BOM-less UTF-16LE
        let from_little_endian_raw =
            decode_xml_or_text_owned(little_endian_bom[2..].to_vec(), None);
        assert!(from_little_endian_raw.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(from_little_endian_raw.contains("<title>Petzold</title>"));

        // BOM-less UTF-16BE
        let from_big_endian_raw = decode_xml_or_text_owned(big_endian_bom[2..].to_vec(), None);
        assert!(from_big_endian_raw.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(from_big_endian_raw.contains("<title>Petzold</title>"));
    }

    #[test]
    fn decode_xml_or_text_bytes_handles_iso_8859_1_windows_1252_and_html_meta() {
        // Declared ISO-8859-1 XML feed with café (0xE9) and em-dash (0x97 in Windows-1252)
        let mut latin1_xml =
            b"<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><rss><title>Caf".to_vec();
        latin1_xml.push(0xE9);
        latin1_xml.extend_from_slice(b" ");
        latin1_xml.push(0x97);
        latin1_xml.extend_from_slice(b" News</title></rss>");
        let decoded_xml = decode_xml_or_text_owned(latin1_xml, None);
        assert!(decoded_xml.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(decoded_xml.contains("<title>Café — News</title>"), "got: {decoded_xml}");

        // HTML with <meta charset="windows-1252"> and trademark (0x99) + curly quote (0x92)
        let mut win1252_html =
            b"<!doctype html><html><head><meta charset=\"windows-1252\"></head><body>Roche"
                .to_vec();
        win1252_html.push(0x99);
        win1252_html.extend_from_slice(b" it");
        win1252_html.push(0x92);
        win1252_html.extend_from_slice(b"s live</body></html>");
        let decoded_html = decode_xml_or_text_owned(win1252_html, None);
        assert!(decoded_html.contains("Roche™ it’s live"), "got: {decoded_html}");

        // Undeclared non-UTF-8 bytes fall back to Windows-1252 rather than U+FFFD
        let undeclared = b"Bj\xF6rk \x97 Post";
        assert_eq!(decode_xml_or_text_owned(undeclared.to_vec(), None), "Björk — Post");
    }

    #[test]
    fn decode_xml_or_text_bytes_html_meta_prescan_hardening() {
        // 1. Valid UTF-8 HTML with charset=... inside a description meta tag stays UTF-8.
        let desc_html = "<!doctype html><html><head><meta name=\"description\" content=\"Why charset=iso-8859-1 fails\"></head><body>Café — résumé</body></html>";
        let decoded_desc = decode_xml_or_text_owned(desc_html.as_bytes().to_vec(), None);
        assert!(decoded_desc.contains("Café — résumé"), "got: {decoded_desc}");

        // 2. Non-charset attrs, <metadata>, HTML comments, and body <meta> tags are ignored.
        let decoys_html = concat!(
            "<!doctype html><html><head>",
            "<meta data-charset=\"latin1\">",
            "<metadata charset=\"latin1\">",
            "<!-- <meta charset=\"latin1\"> -->",
            "</head><body>",
            "<meta charset=\"latin1\">",
            "Café — résumé",
            "</body></html>",
        );
        let decoded_decoys = decode_xml_or_text_owned(decoys_html.as_bytes().to_vec(), None);
        assert!(decoded_decoys.contains("Café — résumé"), "got: {decoded_decoys}");

        // 3. Valid UTF-8 HTML declaring <meta charset="utf-16"> is remapped to UTF-8.
        let utf16_meta_html = "<!doctype html><html><head><meta charset=\"utf-16\"></head><body>Café — résumé</body></html>";
        let decoded_utf16_meta =
            decode_xml_or_text_owned(utf16_meta_html.as_bytes().to_vec(), None);
        assert!(decoded_utf16_meta.contains("Café — résumé"), "got: {decoded_utf16_meta}");

        // 4. Windows-1252 HTML with http-equiv="Content-Type" decodes as Windows-1252.
        let mut http_equiv_html = b"<!doctype html><html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=windows-1252\"></head><body>Caf".to_vec();
        http_equiv_html.push(0xE9);
        http_equiv_html.extend_from_slice(b" Roche");
        http_equiv_html.push(0x99);
        http_equiv_html.extend_from_slice(b" it");
        http_equiv_html.push(0x92);
        http_equiv_html.extend_from_slice(b"s live</body></html>");
        let decoded_http_equiv = decode_xml_or_text_owned(http_equiv_html, None);
        assert!(decoded_http_equiv.contains("Café Roche™ it’s live"), "got: {decoded_http_equiv}");

        // 5. Rawtext elements (<title>, <script>, <style>) in <head> cannot hijack UTF-8 HTML.
        let rawtext_decoys = concat!(
            "<!doctype html><html><head>",
            "<title>Why <meta charset=\"latin1\"> fails</title>",
            "<script type=\"text/javascript\">var x = \"<meta charset=latin1>\"; var y = \"</scripture><meta charset=shift_jis>\";</script>",
            "<style>/* <meta charset=\"windows-1252\"> */</style>",
            "</head><body>Café — résumé</body></html>",
        );
        let decoded_rawtext =
            decode_xml_or_text_owned(rawtext_decoys.as_bytes().to_vec(), Some("text/html"));
        assert!(decoded_rawtext.contains("Café — résumé"), "got: {decoded_rawtext}");

        // Real <meta charset=...> after <title>/<style> still takes effect.
        let mut after_title_html =
            b"<!doctype html><html><head><title>News</title><style>body{}</style><meta charset=\"windows-1252\"></head><body>Caf"
                .to_vec();
        after_title_html.push(0xE9);
        after_title_html.extend_from_slice(b"</body></html>");
        let decoded_after_title = decode_xml_or_text_owned(after_title_html, Some("text/html"));
        assert!(decoded_after_title.contains("<body>Café</body>"), "got: {decoded_after_title}");
    }

    #[test]
    fn decode_mime_aware_sniffing_protects_json_rss_and_plain_text() {
        // 1. JSON containing HTML meta snippets and UTF-8 em-dash followed by escaped quote stays UTF-8.
        let json_payload = r#"{"a":"<meta charset='shift_jis'>","b":"<meta charset=windows-1252>","c":"Café — \"quoted\""}"#;
        for ct in [Some("application/json"), Some("text/json"), Some("application/ld+json"), None] {
            assert_eq!(
                decode_xml_or_text_owned(json_payload.as_bytes().to_vec(), ct),
                json_payload,
                "failed for content_type={ct:?}"
            );
        }

        // 2. Non-XHTML XML / RSS with no charset and no prolog encoding ignores embedded HTML <meta>.
        let rss_payload = concat!(
            "<rss version=\"2.0\"><channel><item>",
            "<description><meta charset='windows-1252'>Café — résumé</description>",
            "</item></channel></rss>",
        );
        for ct in [Some("application/rss+xml"), Some("application/xml"), Some("text/xml"), None] {
            assert_eq!(
                decode_xml_or_text_owned(rss_payload.as_bytes().to_vec(), ct),
                rss_payload,
                "failed for content_type={ct:?}"
            );
        }

        // Absent Content-Type also skips HTML <meta> for <feed>, <rdf:RDF>, and <?xml ...?>.
        let atom_payload =
            "<feed><summary><meta charset='windows-1252'>Café — Atom</summary></feed>";
        assert_eq!(decode_xml_or_text_owned(atom_payload.as_bytes().to_vec(), None), atom_payload);
        let rdf_payload =
            "<rdf:RDF><description><meta charset='latin1'>Café — RDF</description></rdf:RDF>";
        assert_eq!(decode_xml_or_text_owned(rdf_payload.as_bytes().to_vec(), None), rdf_payload);
        let xml_no_enc = "<?xml version=\"1.0\"?><doc><meta charset='latin1'>Café — XML</doc>";
        assert_eq!(decode_xml_or_text_owned(xml_no_enc.as_bytes().to_vec(), None), xml_no_enc);

        // 3. text/plain preserves leading indentation/newlines AND ignores <meta> / <?xml>.
        let plain_payload = "\n    indented text\n<meta charset='latin1'>\nCafé — plain";
        assert_eq!(
            decode_xml_or_text_owned(plain_payload.as_bytes().to_vec(), Some("text/plain")),
            plain_payload
        );
        let plain_xml_like = "  <?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\nCafé";
        assert_eq!(
            decode_xml_or_text_owned(plain_xml_like.as_bytes().to_vec(), Some("text/plain")),
            plain_xml_like
        );
    }

    #[test]
    fn decode_xml_prolog_preserves_xml_stylesheet_and_parses_spaced_encoding_attr() {
        // <?xml-stylesheet ...?> with "encoding" in href MUST NOT be corrupted.
        let stylesheet_xml = r#"<?xml-stylesheet type="text/xsl" href="/static/encoding.xsl" media="screen"?><rss><title>Café</title></rss>"#;
        assert_eq!(
            decode_xml_or_text_owned(
                stylesheet_xml.as_bytes().to_vec(),
                Some("application/rss+xml")
            ),
            stylesheet_xml
        );
        assert_eq!(
            decode_xml_or_text_owned(stylesheet_xml.as_bytes().to_vec(), None),
            stylesheet_xml
        );

        // <?xml ... encoding = "ISO-8859-1" standalone="yes"?> with spaces around '=' works.
        let mut spaced_xml =
            b"<?xml version=\"1.0\" encoding = \"ISO-8859-1\" standalone=\"yes\"?><rss>Caf"
                .to_vec();
        spaced_xml.push(0xE9);
        spaced_xml.extend_from_slice(b"</rss>");
        assert_eq!(
            decode_xml_or_text_owned(spaced_xml, Some("application/xml")),
            r#"<?xml version="1.0" encoding = "UTF-8" standalone="yes"?><rss>Café</rss>"#
        );

        // Non-encoding attribute whose name/value contains "encoding" is not corrupted.
        let decoy_attr_xml = r#"<?xml version="1.0" data-encoding="ISO-8859-1"?><rss>Café</rss>"#;
        assert_eq!(
            decode_xml_or_text_owned(decoy_attr_xml.as_bytes().to_vec(), None),
            decoy_attr_xml
        );
    }

    #[test]
    fn extract_charset_from_content_type_tracks_quotes_escapes_and_empty_values() {
        assert_eq!(
            extract_charset_from_content_type(
                r#"text/html; title="why charset=iso-8859-1 fails"; charset=utf-8"#
            ),
            Some("utf-8")
        );
        assert_eq!(
            extract_charset_from_content_type(
                r#"text/html; title="escaped \" quote; charset=iso-8859-1"; charset=utf-8"#
            ),
            Some("utf-8")
        );
        assert_eq!(
            extract_charset_from_content_type(r#"text/html; charset=""; charset=utf-8"#),
            Some("utf-8")
        );
        assert_eq!(
            extract_charset_from_content_type("text/html; charset=; charset=utf-8"),
            Some("utf-8")
        );
        assert_eq!(extract_charset_from_content_type(r#"text/html; charset="unterminated"#), None);

        // End-to-end UTF-8 HTML with decoy title param and empty preceding charset param.
        let html = "<!doctype html><html><body>Café — résumé</body></html>";
        assert_eq!(
            decode_xml_or_text_owned(
                html.as_bytes().to_vec(),
                Some(
                    r#"text/html; title="why charset=iso-8859-1 fails"; charset=""; charset=utf-8"#
                )
            ),
            html
        );
    }

    #[test]
    fn owned_zero_copy_fast_paths_avoid_reallocating_utf8_and_identity_buffers() {
        // 1. decompress_http_body_owned returns the exact buffer without cloning for identity/None.
        let raw = b"{\"hello\":\"Caf\xc3\xa9\"}".to_vec();
        let raw_ptr = raw.as_ptr();
        let decompressed = decompress_http_body_owned(raw, Some("identity"), 1024).unwrap();
        assert_eq!(decompressed.as_ptr(), raw_ptr);

        // 2. decode_xml_or_text_owned converts valid UTF-8 Vec<u8> into String without copying.
        let decoded = decode_xml_or_text_owned(decompressed, Some("application/json"));
        assert_eq!(decoded.as_ptr(), raw_ptr);
        assert_eq!(decoded, "{\"hello\":\"Café\"}");

        // 3. decode_http_text_body_owned end-to-end zero-copy on uncompressed UTF-8 HTML.
        let html_bytes = b"<!doctype html><html><body>Caf\xc3\xa9</body></html>".to_vec();
        let html_ptr = html_bytes.as_ptr();
        let html_out =
            decode_http_text_body_owned(html_bytes, None, Some("text/html; charset=utf-8"), 1024)
                .unwrap();
        assert_eq!(html_out.as_ptr(), html_ptr);
        assert_eq!(html_out, "<!doctype html><html><body>Café</body></html>");

        // 4. Owned decode still falls back to Windows-1252 on invalid UTF-8 and handles gzip.
        assert_eq!(decode_xml_or_text_owned(b"Bj\xF6rk \x97 Post".to_vec(), None), "Björk — Post");
        let gz_json = gzip_compress(b"{\"msg\":\"Caf\xc3\xa9\"}");
        assert_eq!(
            decode_http_text_body_owned(gz_json, Some("gzip"), Some("application/json"), 1024)
                .unwrap(),
            "{\"msg\":\"Café\"}"
        );
    }

    #[test]
    fn decode_charset_precedence_xml_prolog_vs_content_type_vs_html_meta_and_shift_jis() {
        // 1. Shift_JIS via HTTP Content-Type header (no XML prolog, no HTML meta).
        let (sjis_bytes, _, had_errors) = SHIFT_JIS.encode("日本語フィード・テスト");
        assert!(!had_errors);
        let decoded_sjis = decode_xml_or_text_owned(
            sjis_bytes.to_vec(),
            Some("text/plain; charset=\"Shift_JIS\""),
        );
        assert_eq!(decoded_sjis, "日本語フィード・テスト");

        // 2. XML prolog takes precedence over conflicting HTTP Content-Type charset.
        let (sjis_xml, _, had_errors) = SHIFT_JIS.encode(
            r#"<?xml version="1.0" encoding="Shift_JIS"?><rss><title>日本語</title></rss>"#,
        );
        assert!(!had_errors);
        let decoded_xml_wins = decode_xml_or_text_owned(
            sjis_xml.to_vec(),
            Some("application/xml; charset=ISO-8859-1"),
        );
        assert_eq!(
            decoded_xml_wins,
            r#"<?xml version="1.0" encoding="UTF-8"?><rss><title>日本語</title></rss>"#
        );

        // 3. HTTP Content-Type charset takes precedence over HTML <meta charset=...>.
        let (sjis_html, _, had_errors) = SHIFT_JIS.encode(
            r#"<!doctype html><html><head><meta charset="utf-8"></head><body>日本語</body></html>"#,
        );
        assert!(!had_errors);
        let decoded_ct_wins =
            decode_xml_or_text_owned(sjis_html.to_vec(), Some("text/html; charset=shift_jis"));
        assert!(decoded_ct_wins.contains("<body>日本語</body>"), "got: {decoded_ct_wins}");

        // 4. BOM takes precedence over conflicting HTTP Content-Type charset.
        let mut utf8_bom_bytes = vec![0xEF, 0xBB, 0xBF];
        utf8_bom_bytes.extend_from_slice("Café — BOM wins".as_bytes());
        assert_eq!(
            decode_xml_or_text_owned(utf8_bom_bytes, Some("text/plain; charset=ISO-8859-1")),
            "Café — BOM wins"
        );

        // 5. Single-quoted Content-Type charset, trailing params, and decoy x-charset param.
        assert_eq!(
            decode_xml_or_text_owned(
                b"Caf\xE9 \x97 News".to_vec(),
                Some("text/plain; x-charset=utf-8; charset='windows-1252'; format=flowed")
            ),
            "Café — News"
        );

        // 6. ASCII-compatible XML/UTF-8 stream declaring encoding="utf-16" in prolog or header
        //    is remapped to UTF-8 rather than decoded as UTF-16 garbage.
        let mislabeled_xml =
            r#"<?xml version="1.0" encoding="utf-16"?><rss><title>Café</title></rss>"#;
        let decoded_mislabeled = decode_xml_or_text_owned(
            mislabeled_xml.as_bytes().to_vec(),
            Some("application/xml; charset=utf-16"),
        );
        assert_eq!(
            decoded_mislabeled,
            r#"<?xml version="1.0" encoding="UTF-8"?><rss><title>Café</title></rss>"#
        );

        // 7. Single-quoted XML prolog encoding normalization and empty input handling.
        let single_quoted = b"  <?xml version='1.0' encoding='ISO-8859-1'?><r>Caf\xE9</r>";
        assert_eq!(
            decode_xml_or_text_owned(single_quoted.to_vec(), None),
            "<?xml version='1.0' encoding='UTF-8'?><r>Café</r>"
        );
        assert_eq!(decode_xml_or_text_owned(Vec::new(), None), "");

        // 8. Combined gzip + Content-Type charset decode helper.
        let gzipped_sjis = gzip_compress(&sjis_bytes);
        let decoded_combined = decode_http_text_body_owned(
            gzipped_sjis,
            Some("gzip"),
            Some("text/plain; charset=Shift_JIS"),
            1024,
        )
        .unwrap();
        assert_eq!(decoded_combined, "日本語フィード・テスト");

        // 9. Legacy/misconfigured feed MIME types (`application/octet-stream`, `text/rss`,
        //    `application/rss`, `application/atom`) still permit XML prolog sniffing & rewrite.
        let latin1_rss =
            b"<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><rss><title>Caf\xE9</title></rss>";
        for ct in ["application/octet-stream", "text/rss", "application/rss", "application/atom"] {
            assert_eq!(
                decode_xml_or_text_owned(latin1_rss.to_vec(), Some(ct)),
                r#"<?xml version="1.0" encoding="UTF-8"?><rss><title>Café</title></rss>"#,
                "expected XML prolog decode for {ct}"
            );
        }

        // 10. validate_content_encoding & control-char-only unsupported label fallback to "unknown".
        assert!(validate_content_encoding(Some("gzip, deflate, br")).is_ok());
        assert!(validate_content_encoding(Some("identity")).is_ok());
        let ctrl_only = validate_content_encoding(Some("\x01\x07\x1b")).unwrap_err();
        assert!(matches!(
            ctrl_only,
            HttpBodyError::UnsupportedEncoding { ref encoding } if encoding == "unknown"
        ));
    }

    #[test]
    fn test_bounded_gzip_reader_enforces_exact_limit_and_multi_member_streams() {
        let part1 = gzip_compress(b"hello ");
        let part2 = gzip_compress(b"world");
        let mut combined = Vec::new();
        combined.extend_from_slice(&part1);
        combined.extend_from_slice(&part2);

        // Exact limit (11 bytes) succeeds across concatenated multi-member gzip streams.
        let mut exact = BoundedGzipReader::new(combined.as_slice(), 11);
        let mut out = String::new();
        exact.read_to_string(&mut out).unwrap();
        assert_eq!(out, "hello world");
        assert!(!exact.limit_exceeded());
        assert!(exact.take_stream_error().is_none());

        // One byte over limit triggers `limit_exceeded` without reporting a stream error.
        let mut over = BoundedGzipReader::new(combined.as_slice(), 10);
        let mut buf = Vec::new();
        assert!(over.read_to_end(&mut buf).is_err());
        assert!(over.limit_exceeded());
        assert!(over.take_stream_error().is_none());

        // Corrupt gzip reports stream error without setting `limit_exceeded`.
        let mut corrupt = BoundedGzipReader::new(&b"not-gzip"[..], 1024);
        let mut buf2 = Vec::new();
        assert!(corrupt.read_to_end(&mut buf2).is_err());
        assert!(!corrupt.limit_exceeded());
        assert!(corrupt.take_stream_error().is_some());
    }

    #[test]
    fn decompress_and_decode_http_prefix_handles_normal_truncated_and_multilayer_streams() {
        use std::fmt::Write as _;

        let head = r#"<!doctype html><html><head><title>Café — Prefix</title><meta property="og:image" content="https://cdn.example.com/hero.jpg"></head><body>"#;
        // Generate varied body paragraphs so the compressed body spans well past the `<head>` block.
        let mut full_html = String::from(head);
        for idx in 0..400u32 {
            let hash = idx.wrapping_mul(2_654_435_761);
            let _ = write!(full_html, "<p>Paragraph {idx} token {hash:08x} filler text.</p>");
        }
        full_html.push_str("</body></html>");

        // 1. Uncompressed / identity caps at max_bytes without ResponseTooLarge
        let plain_prefix = decompress_http_body_prefix(full_html.as_bytes(), None, 200).unwrap();
        assert_eq!(plain_prefix.len(), 200);
        assert!(plain_prefix.starts_with(b"<!doctype html>"));
        assert_eq!(decompress_http_body_prefix(b"abc", Some("identity"), 10).unwrap(), b"abc");
        assert_eq!(decompress_http_body_prefix(b"", None, 10).unwrap(), b"");

        // 2. Truncated gzip, x-gzip, zlib deflate, and raw deflate streams decode valid prefixes
        let gz_full = gzip_compress(full_html.as_bytes());
        assert!(gz_full.len() > 1000, "expected sizable compressed body, got {}", gz_full.len());
        for cut in [gz_full.len() - 4, gz_full.len() / 2] {
            let decoded = decode_http_text_prefix(
                &gz_full[..cut],
                Some("gzip"),
                Some("text/html; charset=utf-8"),
                4096,
            )
            .unwrap();
            assert!(
                decoded.contains("https://cdn.example.com/hero.jpg"),
                "gzip cut={cut} lost og:image: {decoded}"
            );
            assert!(decoded.contains("Café — Prefix"));
        }
        let xgz = decode_http_text_prefix(
            &gz_full[..gz_full.len() - 6],
            Some("x-gzip"),
            Some("text/html"),
            4096,
        )
        .unwrap();
        assert!(xgz.contains("https://cdn.example.com/hero.jpg"));

        let zlib_full = zlib_compress(full_html.as_bytes());
        let zlib_decoded = decode_http_text_prefix(
            &zlib_full[..zlib_full.len() - 4],
            Some("deflate"),
            Some("text/html"),
            4096,
        )
        .unwrap();
        assert!(zlib_decoded.contains("https://cdn.example.com/hero.jpg"));

        let raw_deflate_full = raw_deflate_compress(full_html.as_bytes());
        let raw_decoded = decode_http_text_prefix(
            &raw_deflate_full[..raw_deflate_full.len() - 4],
            Some("deflate"),
            Some("text/html"),
            4096,
        )
        .unwrap();
        assert!(raw_decoded.contains("https://cdn.example.com/hero.jpg"));

        // 3. Normal & truncated Brotli
        let br_full =
            decode_http_text_prefix(BROTLI_XML_WITH_BOM, Some("br"), Some("application/xml"), 4096)
                .unwrap();
        assert!(br_full.contains("Café — Brotli"));
        let br_trunc = decompress_http_body_prefix(
            &BROTLI_XML_WITH_BOM[..BROTLI_XML_WITH_BOM.len() - 10],
            Some("br"),
            4096,
        )
        .unwrap();
        assert!(String::from_utf8_lossy(&br_trunc).contains("<?xml"));

        // 4. Multi-layer stacked encoding (inner gzip, outer gzip; and inner br, outer gzip)
        let double_gz = gzip_compress(&gz_full);
        let double_trunc = decode_http_text_prefix(
            &double_gz[..double_gz.len() - 8],
            Some("gzip, gzip"),
            Some("text/html"),
            4096,
        )
        .unwrap();
        assert!(double_trunc.contains("https://cdn.example.com/hero.jpg"));

        let br_then_gz = gzip_compress(BROTLI_XML_WITH_BOM);
        let br_gz_trunc = decompress_http_body_prefix(
            &br_then_gz[..br_then_gz.len() - 12],
            Some("br, gzip"),
            4096,
        )
        .unwrap();
        assert!(String::from_utf8_lossy(&br_gz_trunc).contains("<?xml"));
    }

    #[test]
    fn decompress_and_decode_http_prefix_enforces_bomb_caps_utf8_boundaries_and_errors() {
        // 1. Zip / Brotli bombs are strictly capped at `max_bytes` without blowing memory
        let br_bomb = decompress_http_body_prefix(BROTLI_BOMB_128K, Some("br"), 512).unwrap();
        assert_eq!(br_bomb.len(), 512);
        assert!(br_bomb.iter().all(|&b| b == b'A'));

        let gz_bomb = gzip_compress(&vec![b'Z'; 256 * 1024]);
        let gz_capped = decompress_http_body_prefix(&gz_bomb, Some("gzip"), 1024).unwrap();
        assert_eq!(gz_capped.len(), 1024);
        assert!(gz_capped.iter().all(|&b| b == b'Z'));

        // 2. Truncated trailing UTF-8 multibyte character does not fall back to Windows-1252
        let utf8_html = "<html><head><title>Café — Hello</title></head></html>";
        let em_pos = utf8_html.find('—').unwrap();
        let cut_mid_char = &utf8_html.as_bytes()[..em_pos + 2];
        let decoded_mid =
            decode_http_text_prefix(cut_mid_char, None, Some("text/html"), 4096).unwrap();
        assert_eq!(decoded_mid, "<html><head><title>Café ");

        // 3. Rejects unsupported encodings, >4 stacked layers, empty compressed streams,
        //    and unparseable / zero-output truncated headers
        assert!(matches!(
            decompress_http_body_prefix(b"abc", Some("zstd"), 1024),
            Err(HttpBodyError::UnsupportedEncoding { .. })
        ));
        assert!(matches!(
            decompress_http_body_prefix(b"abc", Some("gzip, gzip, gzip, gzip, gzip"), 1024),
            Err(HttpBodyError::TooManyEncodings { count: 5, max: 4 })
        ));
        for enc in ["gzip", "x-gzip", "deflate", "br"] {
            assert!(
                matches!(
                    decompress_http_body_prefix(b"", Some(enc), 1024),
                    Err(HttpBodyError::InvalidCompressedStream { .. })
                ),
                "empty {enc} must fail"
            );
            assert!(
                matches!(
                    decompress_http_body_prefix(b"not-valid-compressed-data", Some(enc), 1024),
                    Err(HttpBodyError::InvalidCompressedStream { .. })
                ),
                "corrupt {enc} must fail"
            );
        }
        // Truncated gzip header (0 output bytes decoded) must fail
        assert!(matches!(
            decompress_http_body_prefix(&gz_bomb[..5], Some("gzip"), 1024),
            Err(HttpBodyError::InvalidCompressedStream { .. })
        ));
        // Valid empty gzip / Brotli streams cleanly return Ok(vec![])
        assert_eq!(
            decompress_http_body_prefix(&gzip_compress(b""), Some("gzip"), 64).unwrap(),
            b""
        );
        assert_eq!(decompress_http_body_prefix(BROTLI_EMPTY, Some("br"), 64).unwrap(), b"");
    }
}
