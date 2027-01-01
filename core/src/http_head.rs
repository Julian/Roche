//! Binary payload prefix sniffing and incremental HTML `<head>` end scanning.
//!
//! Shared between `roche-server` and `roche-core-ffi` (Android) so every client enforces the same
//! magic-byte binary rejection rules, UTF-16 text exemptions, and streaming HTML `<head>` cutoff
//! semantics across arbitrary chunk boundaries.

use crate::classify::has_pdf_magic_header;

const BINARY_NULL_SCAN_BYTES: usize = 4_096;
const PDF_MAGIC_MAX_LEADING_OFFSET: usize = 1_024;

/// Returns `true` when `bytes` begins with a `UTF-16` BOM (`FF FE` or `FE FF`, excluding `UTF-32`
/// BOMs `FF FE 00 00` / `00 00 FE FF`) or BOM-less alternating-NUL `UTF-16` ASCII pairs.
#[must_use]
fn is_likely_utf16_text(bytes: &[u8]) -> bool {
    if bytes.starts_with(&[0xFF, 0xFE, 0x00, 0x00]) || bytes.starts_with(&[0x00, 0x00, 0xFE, 0xFF])
    {
        return false;
    }
    bytes.starts_with(&[0xFF, 0xFE])
        || bytes.starts_with(&[0xFE, 0xFF])
        || matches!(bytes, [b0, 0, b2, 0, ..] if *b0 != 0 && *b2 != 0)
        || matches!(bytes, [0, b1, 0, b3, ..] if *b1 != 0 && *b3 != 0)
}

/// Returns `true` when `bytes` appears to be a non-text binary payload.
///
/// Matches known binary magic signatures (PDF within the first 1,024 bytes, raster images,
/// archives, audio/video containers, ELF, and `WebAssembly`) or any NUL byte within the first
/// 4 KiB outside likely `UTF-16` text.
#[must_use]
pub fn looks_like_binary_payload(bytes: &[u8]) -> bool {
    if bytes.is_empty() {
        return false;
    }
    if has_known_binary_magic(bytes) {
        return true;
    }
    if is_likely_utf16_text(bytes) {
        return false;
    }
    let sample = &bytes[..bytes.len().min(BINARY_NULL_SCAN_BYTES)];
    memchr::memchr(0, sample).is_some()
}

fn has_known_binary_magic(bytes: &[u8]) -> bool {
    has_pdf_magic_header(bytes, PDF_MAGIC_MAX_LEADING_OFFSET)
        || bytes.starts_with(b"\x89PNG\r\n\x1A\n")
        || bytes.starts_with(&[0xFF, 0xD8, 0xFF])
        || bytes.starts_with(b"GIF87a")
        || bytes.starts_with(b"GIF89a")
        || (bytes.len() >= 12
            && &bytes[..4] == b"RIFF"
            && matches!(&bytes[8..12], b"WEBP" | b"WAVE" | b"AVI "))
        || bytes.starts_with(b"PK\x03\x04")
        || bytes.starts_with(b"PK\x05\x06")
        || bytes.starts_with(b"PK\x07\x08")
        || bytes.starts_with(&[0x1F, 0x8B, 0x08])
        || (bytes.len() >= 10
            && &bytes[..3] == b"BZh"
            && matches!(bytes[3], b'1'..=b'9')
            && &bytes[4..10] == b"\x31\x41\x59\x26\x53\x59")
        || bytes.starts_with(b"\xFD7zXZ\x00")
        || bytes.starts_with(&[0x28, 0xB5, 0x2F, 0xFD])
        || bytes.starts_with(b"7z\xBC\xAF\x27\x1C")
        || bytes.starts_with(b"OggS")
        || bytes.starts_with(b"fLaC")
        || (bytes.len() >= 5 && &bytes[..3] == b"ID3" && matches!(bytes[3], 2..=4) && bytes[4] == 0)
        || (bytes.len() >= 8 && &bytes[4..8] == b"ftyp")
        || bytes.starts_with(&[0x1A, 0x45, 0xDF, 0xA3])
        || bytes.starts_with(b"\x7FELF")
        || bytes.starts_with(b"\x00asm")
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RawTextKind {
    Script,
    Style,
    Title,
}

impl RawTextKind {
    const fn close_tag(self) -> &'static [u8] {
        match self {
            Self::Script => b"</script",
            Self::Style => b"</style",
            Self::Title => b"</title",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum OpenTagNext {
    TopLevel,
    RawText(RawTextKind),
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
enum HeadScanState {
    #[default]
    TopLevel,
    /// Matching a tag prefix starting at `<` (`tag_start` is the stream byte offset of `<`).
    /// `buf[..len]` stores ASCII-lowercased bytes already consumed (`1 <= len <= 7`).
    InTagPrefix { buf: [u8; 7], len: u8, tag_start: usize },
    /// Matched `</head`; skipping optional ASCII whitespace before `>`.
    InHeadCloseWs,
    /// Inside `<!-- ... -->`; `dashes` tracks consecutive `-` bytes immediately prior (`0..=2`).
    InComment { dashes: u8 },
    /// Inside the tag name of a regular non-special start tag (e.g. `<link>`, `<meta>`,
    /// `<bodyguard>`, `<scriptfoo>`), awaiting `>`, `<`, or a tag-name boundary into `InOpenTag`.
    InOtherTagName,
    /// Inside a regular start tag's attributes (`<link ...>`, `<meta ...>`, `<script ...>`, etc.).
    InOpenTag { quote: Option<u8>, next: OpenTagNext },
    /// Inside `<script>`, `<style>`, or `<title>` raw text.
    InRawText(RawTextKind),
    /// Matched `matched` bytes (`1..=close_tag.len()`) of `kind.close_tag()` inside raw text.
    InRawTextCloseMatch { kind: RawTextKind, matched: u8 },
    /// Matched `</script`/`</style`/`</title` + tag-name boundary; scanning for closing `>`.
    InRawTextCloseGt,
    /// Terminal state storing the stream byte offset where `<head>` ended.
    Found(usize),
}

/// Incremental, zero-allocation HTML `<head>` end scanner.
///
/// Stops at the end of a top-level `</head>` tag (returning the byte offset immediately after `>`)
/// or at the start of a top-level `<body>` tag when `</head>` is omitted (returning the byte
/// offset of `<`), while skipping HTML comments (`<!-- ... -->`), raw-text elements (`<script>`,
/// `<style>`, `<title>`), and quoted start-tag attributes across arbitrary chunk boundaries in
/// `O(n)` total time and `O(1)` space.
#[derive(Debug, Default, Clone, Copy)]
pub struct HeadEndScanner {
    total_bytes: usize,
    state: HeadScanState,
}

impl HeadEndScanner {
    /// Creates a fresh incremental HTML `<head>` end scanner.
    #[must_use]
    pub const fn new() -> Self {
        Self { total_bytes: 0, state: HeadScanState::TopLevel }
    }

    /// Feeds the next consecutive chunk of bytes from an HTML stream.
    ///
    /// Returns `Some(offset)` as soon as `</head>` (offset immediately after `>`) or an
    /// implicit-head-closing `<body>` (offset of `<`) is reached, where `offset` is measured from
    /// the start of the stream across all fed chunks. Once found, subsequent calls continue
    /// returning `Some(offset)` without scanning additional bytes.
    pub fn feed(&mut self, chunk: &[u8]) -> Option<usize> {
        if let HeadScanState::Found(end) = self.state {
            return Some(end);
        }
        let base = self.total_bytes;
        let mut i = 0usize;
        while i < chunk.len() {
            match self.state {
                HeadScanState::Found(end) => return Some(end),
                HeadScanState::TopLevel => {
                    let Some(rel) = memchr::memchr(b'<', &chunk[i..]) else {
                        break;
                    };
                    let lt = i + rel;
                    self.state = start_tag_prefix(base.saturating_add(lt));
                    i = lt + 1;
                }
                HeadScanState::InTagPrefix { buf, len, tag_start } => {
                    let cur_offset = base.saturating_add(i);
                    self.state = step_tag_prefix(buf, len, tag_start, chunk[i], cur_offset);
                    if let HeadScanState::Found(end) = self.state {
                        self.total_bytes = cur_offset.saturating_add(1);
                        return Some(end);
                    }
                    i += 1;
                }
                HeadScanState::InHeadCloseWs => {
                    let b = chunk[i];
                    if b == b'>' {
                        let end = base.saturating_add(i).saturating_add(1);
                        self.state = HeadScanState::Found(end);
                        self.total_bytes = end;
                        return Some(end);
                    }
                    if b == b'<' {
                        self.state = start_tag_prefix(base.saturating_add(i));
                    } else if !b.is_ascii_whitespace() {
                        self.state = HeadScanState::TopLevel;
                    }
                    i += 1;
                }
                HeadScanState::InComment { dashes } => {
                    i = self.advance_in_comment(chunk, i, dashes);
                }
                HeadScanState::InOtherTagName => {
                    let b = chunk[i];
                    if b == b'>' {
                        self.state = HeadScanState::TopLevel;
                    } else if b == b'<' {
                        self.state = start_tag_prefix(base.saturating_add(i));
                    } else if is_tag_name_boundary(b) {
                        self.state =
                            HeadScanState::InOpenTag { quote: None, next: OpenTagNext::TopLevel };
                    }
                    i += 1;
                }
                HeadScanState::InOpenTag { quote, next } => {
                    i = self.advance_in_open_tag(chunk, i, quote, next);
                }
                HeadScanState::InRawText(kind) => {
                    let Some(rel) = memchr::memchr(b'<', &chunk[i..]) else {
                        break;
                    };
                    self.state = HeadScanState::InRawTextCloseMatch { kind, matched: 1 };
                    i += rel + 1;
                }
                HeadScanState::InRawTextCloseMatch { kind, matched } => {
                    self.state = step_raw_text_close_match(kind, matched, chunk[i]);
                    i += 1;
                }
                HeadScanState::InRawTextCloseGt => {
                    let Some(rel) = memchr::memchr(b'>', &chunk[i..]) else {
                        break;
                    };
                    self.state = HeadScanState::TopLevel;
                    i += rel + 1;
                }
            }
        }
        self.total_bytes = base.saturating_add(chunk.len());
        None
    }

    /// Advances the scanner over a growing accumulated buffer (`accumulated_buf`), feeding only
    /// the newly appended trailing bytes since the previous call.
    #[cfg(test)]
    fn advance(&mut self, accumulated_buf: &[u8]) -> Option<usize> {
        if let HeadScanState::Found(end) = self.state {
            return Some(end);
        }
        if accumulated_buf.len() <= self.total_bytes {
            return None;
        }
        self.feed(&accumulated_buf[self.total_bytes..])
    }

    fn advance_in_comment(&mut self, chunk: &[u8], mut i: usize, mut dashes: u8) -> usize {
        while i < chunk.len() && dashes > 0 {
            match chunk[i] {
                b'>' if dashes >= 2 => {
                    self.state = HeadScanState::TopLevel;
                    return i + 1;
                }
                b'-' => {
                    dashes = dashes.saturating_add(1).min(2);
                }
                _ => {
                    dashes = 0;
                }
            }
            i += 1;
        }
        if i >= chunk.len() {
            self.state = HeadScanState::InComment { dashes };
            return chunk.len();
        }
        if let Some(rel) = memchr::memmem::find(&chunk[i..], b"-->") {
            self.state = HeadScanState::TopLevel;
            return i + rel + 3;
        }
        let rem = &chunk[i..];
        let trailing_dashes = if rem.ends_with(b"--") { 2 } else { u8::from(rem.ends_with(b"-")) };
        self.state = HeadScanState::InComment { dashes: trailing_dashes };
        chunk.len()
    }

    fn advance_in_open_tag(
        &mut self,
        chunk: &[u8],
        mut i: usize,
        mut quote: Option<u8>,
        next: OpenTagNext,
    ) -> usize {
        while i < chunk.len() {
            if let Some(q) = quote {
                let Some(rel) = memchr::memchr(q, &chunk[i..]) else {
                    self.state = HeadScanState::InOpenTag { quote: Some(q), next };
                    return chunk.len();
                };
                quote = None;
                i += rel + 1;
            } else {
                let Some(rel) = memchr::memchr3(b'>', b'"', b'\'', &chunk[i..]) else {
                    self.state = HeadScanState::InOpenTag { quote: None, next };
                    return chunk.len();
                };
                let pos = i + rel;
                let b = chunk[pos];
                if b == b'>' {
                    self.state = match next {
                        OpenTagNext::TopLevel => HeadScanState::TopLevel,
                        OpenTagNext::RawText(kind) => HeadScanState::InRawText(kind),
                    };
                    return pos + 1;
                }
                quote = Some(b);
                i = pos + 1;
            }
        }
        self.state = HeadScanState::InOpenTag { quote, next };
        chunk.len()
    }
}

/// Scans a complete HTML prefix in one call, returning the byte offset of the end of `<head>`
/// (immediately after `</head>`, or at `<body` when `</head>` is omitted).
#[cfg(test)]
#[must_use]
fn find_html_head_end(bytes: &[u8]) -> Option<usize> {
    HeadEndScanner::new().feed(bytes)
}

const fn start_tag_prefix(tag_start: usize) -> HeadScanState {
    let mut buf = [0u8; 7];
    buf[0] = b'<';
    HeadScanState::InTagPrefix { buf, len: 1, tag_start }
}

const fn is_tag_name_boundary(b: u8) -> bool {
    matches!(b, b'>' | b'/') || b.is_ascii_whitespace()
}

const fn regular_tag_transition(b: u8) -> HeadScanState {
    if b == b'>' {
        HeadScanState::TopLevel
    } else if is_tag_name_boundary(b) {
        HeadScanState::InOpenTag { quote: None, next: OpenTagNext::TopLevel }
    } else {
        HeadScanState::InOtherTagName
    }
}

const fn raw_text_open_tag_transition(boundary: u8, kind: RawTextKind) -> HeadScanState {
    if boundary == b'>' {
        HeadScanState::InRawText(kind)
    } else if is_tag_name_boundary(boundary) {
        HeadScanState::InOpenTag { quote: None, next: OpenTagNext::RawText(kind) }
    } else {
        HeadScanState::InOtherTagName
    }
}

fn step_tag_prefix(
    mut buf: [u8; 7],
    len: u8,
    tag_start: usize,
    b: u8,
    cur_offset: usize,
) -> HeadScanState {
    if b == b'<' {
        return start_tag_prefix(cur_offset);
    }

    match (len, &buf[..usize::from(len)]) {
        (5, b"<body") => {
            return if is_tag_name_boundary(b) {
                HeadScanState::Found(tag_start)
            } else {
                HeadScanState::InOtherTagName
            };
        }
        (6, b"<style") => return raw_text_open_tag_transition(b, RawTextKind::Style),
        (6, b"<title") => return raw_text_open_tag_transition(b, RawTextKind::Title),
        (7, b"<script") => return raw_text_open_tag_transition(b, RawTextKind::Script),
        _ => {}
    }

    let idx = usize::from(len);
    if idx >= buf.len() {
        return HeadScanState::TopLevel;
    }
    buf[idx] = b.to_ascii_lowercase();
    let next_len = len + 1;
    let prefix = &buf[..usize::from(next_len)];

    if prefix == b"<!--" {
        return HeadScanState::InComment { dashes: 0 };
    }
    if prefix == b"</head" {
        return HeadScanState::InHeadCloseWs;
    }
    if is_candidate_tag_prefix(prefix) {
        return HeadScanState::InTagPrefix { buf, len: next_len, tag_start };
    }
    if buf[1].is_ascii_alphabetic() {
        return regular_tag_transition(b);
    }
    HeadScanState::TopLevel
}

fn is_candidate_tag_prefix(prefix: &[u8]) -> bool {
    const CANDIDATES: [&[u8]; 6] = [b"<!--", b"</head", b"<body", b"<script", b"<style", b"<title"];
    CANDIDATES.iter().any(|candidate| candidate.starts_with(prefix))
}

const fn step_raw_text_close_match(kind: RawTextKind, matched: u8, b: u8) -> HeadScanState {
    let close_tag = kind.close_tag();
    let idx = matched as usize;
    if idx < close_tag.len() {
        if b.eq_ignore_ascii_case(&close_tag[idx]) {
            HeadScanState::InRawTextCloseMatch { kind, matched: matched + 1 }
        } else if b == b'<' {
            HeadScanState::InRawTextCloseMatch { kind, matched: 1 }
        } else {
            HeadScanState::InRawText(kind)
        }
    } else if b == b'>' {
        HeadScanState::TopLevel
    } else if is_tag_name_boundary(b) {
        HeadScanState::InRawTextCloseGt
    } else if b == b'<' {
        HeadScanState::InRawTextCloseMatch { kind, matched: 1 }
    } else {
        HeadScanState::InRawText(kind)
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn scan_with_chunk_size(bytes: &[u8], chunk_size: usize) -> Option<usize> {
        let mut scanner = HeadEndScanner::new();
        for chunk in bytes.chunks(chunk_size) {
            // Interleave empty chunks to verify they never disturb state or offsets.
            assert_eq!(scanner.feed(b""), None);
            if let Some(end) = scanner.feed(chunk) {
                // Terminal state must be idempotent across subsequent feeds.
                assert_eq!(scanner.feed(b"extra</head><body>"), Some(end));
                return Some(end);
            }
        }
        None
    }

    #[test]
    fn binary_payload_detects_all_magic_signatures() {
        assert!(!looks_like_binary_payload(b""));
        assert!(!looks_like_binary_payload(
            b"<!doctype html><html><head><title>Caf\xC3\xA9</title></head></html>"
        ));

        // PDF at offset 0 and with leading preamble up to 1,024 bytes.
        assert!(looks_like_binary_payload(b"%PDF-1.7\n"));
        assert!(looks_like_binary_payload(b"   %PDF-1.4\n"));
        let mut pdf_at_1024 = vec![b' '; 1_024];
        pdf_at_1024.extend_from_slice(b"%PDF-1.7");
        assert!(looks_like_binary_payload(&pdf_at_1024));
        let mut pdf_at_1025 = vec![b' '; 1_025];
        pdf_at_1025.extend_from_slice(b"%PDF-1.7");
        assert!(!looks_like_binary_payload(&pdf_at_1025));

        // Raster images, RIFF containers, archives, audio/video, and executables.
        let positive_cases: &[&[u8]] = &[
            b"\x89PNG\r\n\x1A\nIHDR",
            &[0xFF, 0xD8, 0xFF, 0xE0],
            b"GIF87a...",
            b"GIF89a...",
            b"RIFF1234WEBPdata",
            b"RIFF1234WAVEdata",
            b"RIFF1234AVI data",
            b"PK\x03\x04zip",
            b"PK\x05\x06zip",
            b"PK\x07\x08zip",
            &[0x1F, 0x8B, 0x08, 0x00],
            b"BZh1\x31\x41\x59\x26\x53\x59",
            b"BZh9\x31\x41\x59\x26\x53\x59",
            b"\xFD7zXZ\x00",
            &[0x28, 0xB5, 0x2F, 0xFD],
            b"7z\xBC\xAF\x27\x1C",
            b"OggSdata",
            b"fLaCdata",
            b"ID3\x02\x00tag",
            b"ID3\x03\x00tag",
            b"ID3\x04\x00tag",
            b"1234ftypmp42",
            &[0x1A, 0x45, 0xDF, 0xA3],
            b"\x7FELF",
            b"\x00asm\x01\x00\x00\x00",
        ];
        for sample in positive_cases {
            assert!(looks_like_binary_payload(sample), "expected binary detection for {sample:?}");
        }

        // Near-miss non-binary signatures must not trigger false positives.
        let negative_cases: &[&[u8]] = &[
            b"RIFF1234TEXT",
            b"RIFF1234WEB",
            b"BZh0\x31\x41\x59\x26\x53\x59",
            b"ID3\x01\x01tag",
            b"ID3\x05\x01tag",
            b"1234fty",
        ];
        for sample in negative_cases {
            assert!(
                !looks_like_binary_payload(sample),
                "unexpected binary detection for {sample:?}"
            );
        }
    }

    #[test]
    fn binary_payload_utf16_heuristic_utf32_rejection_and_4kb_nul_window() {
        // UTF-16LE & UTF-16BE with BOM are recognized as text.
        let little_endian_utf16_bom = [0xFF, 0xFE, b'<', 0, b'h', 0, b'>', 0];
        let big_endian_utf16_bom = [0xFE, 0xFF, 0, b'<', 0, b'h', 0, b'>'];
        assert!(is_likely_utf16_text(&little_endian_utf16_bom));
        assert!(is_likely_utf16_text(&big_endian_utf16_bom));
        assert!(!looks_like_binary_payload(&little_endian_utf16_bom));
        assert!(!looks_like_binary_payload(&big_endian_utf16_bom));

        // BOM-less alternating-NUL UTF-16LE & UTF-16BE are recognized as text.
        let little_endian_utf16_raw = [b'<', 0, b'h', 0, b't', 0, b'm', 0, b'l', 0];
        let big_endian_utf16_raw = [0, b'<', 0, b'h', 0, b't', 0, b'm', 0, b'l'];
        assert!(is_likely_utf16_text(&little_endian_utf16_raw));
        assert!(is_likely_utf16_text(&big_endian_utf16_raw));
        assert!(!looks_like_binary_payload(&little_endian_utf16_raw));
        assert!(!looks_like_binary_payload(&big_endian_utf16_raw));

        // UTF-32 BOMs are NOT treated as UTF-16 and are caught by the NUL byte scan.
        let little_endian_utf32_bom = [0xFF, 0xFE, 0x00, 0x00, b'<', 0, 0, 0];
        let big_endian_utf32_bom = [0x00, 0x00, 0xFE, 0xFF, 0, 0, 0, b'<'];
        assert!(!is_likely_utf16_text(&little_endian_utf32_bom));
        assert!(!is_likely_utf16_text(&big_endian_utf32_bom));
        assert!(looks_like_binary_payload(&little_endian_utf32_bom));
        assert!(looks_like_binary_payload(&big_endian_utf32_bom));

        // NUL byte scan inspects exactly the first 4,096 bytes.
        let mut nul_at_4095 = vec![b'a'; 4_096];
        nul_at_4095[4_095] = 0;
        assert!(looks_like_binary_payload(&nul_at_4095));

        let mut nul_at_4096 = vec![b'a'; 4_097];
        nul_at_4096[4_096] = 0;
        assert!(!looks_like_binary_payload(&nul_at_4096));
    }

    #[test]
    fn head_end_scanner_skips_comments_rawtext_and_meta_across_all_chunk_sizes() {
        let html = concat!(
            "<!doctype html><html><head>",
            "<!-- commented </head> and <body> should be ignored -->",
            "<!----> <!-- --!> ---> ",
            "<title>Guide to </head> and <body> tags</title>",
            "<style media=\"all\">/* </head> <body> */ body { color: black; }</style>",
            r#"<script type="text/javascript" data-gt=">">const s = "</head>"; const t = "</scripting>"; const b = "<body>";</script>"#,
            r#"<meta name="description" content="Explaining </head> and <body> behavior">"#,
            r#"<meta name='single' content='> still inside </head>'>"#,
            r#"<meta property="og:image" content="https://cdn.example.com/after.webp">"#,
            "</HEAD \t\n\x0C><body><p>Body</p></body></html>",
        );
        let bytes = html.as_bytes();
        let expected_end = html.rfind("<body>").unwrap();
        assert_eq!(find_html_head_end(bytes), Some(expected_end));
        assert!(html[..expected_end].contains("https://cdn.example.com/after.webp"));
        assert!(html[..expected_end].ends_with("</HEAD \t\n\x0C>"));

        for chunk_size in [1, 2, 3, 5, 7, 13, 32, bytes.len()] {
            assert_eq!(
                scan_with_chunk_size(bytes, chunk_size),
                Some(expected_end),
                "mismatch for chunk_size={chunk_size}"
            );
        }

        // Verify `advance` over a growing accumulated buffer produces the exact same offset.
        let mut scanner = HeadEndScanner::new();
        let mut acc = Vec::with_capacity(bytes.len());
        let mut found = None;
        for &b in bytes {
            acc.push(b);
            if let Some(end) = scanner.advance(&acc) {
                found = Some(end);
                break;
            }
        }
        assert_eq!(found, Some(expected_end));
    }

    #[test]
    fn head_end_scanner_stops_at_implicit_body_open_when_head_close_omitted() {
        let html = concat!(
            "<!doctype html><html><head>",
            "<!-- <body> in comment -->",
            "<script>const x = '<body>';</script>",
            "<bodyclass>ignored</bodyclass>",
            r#"<meta property="og:image" content="https://cdn.example.com/no-head-close.jpg">"#,
            r#"<BODY class="article"><p>Hello</p></BODY></html>"#,
        );
        let bytes = html.as_bytes();
        let expected_end = html.find("<BODY").unwrap();
        assert_eq!(find_html_head_end(bytes), Some(expected_end));
        assert!(html[..expected_end].contains("no-head-close.jpg"));
        assert!(!html[..expected_end].contains("<BODY"));

        for chunk_size in [1, 2, 3, 5] {
            assert_eq!(scan_with_chunk_size(bytes, chunk_size), Some(expected_end));
        }

        // Document beginning directly with <body> stops at offset 0.
        assert_eq!(find_html_head_end(b"<body><p>hi</p></body>"), Some(0));
        assert_eq!(scan_with_chunk_size(b"<body><p>hi</p></body>", 1), Some(0));
        // Self-closing <body/> also triggers head end.
        assert_eq!(find_html_head_end(b"<head><body/>"), Some(6));
        assert_eq!(scan_with_chunk_size(b"<head><body/>", 1), Some(6));
    }

    #[test]
    fn head_end_scanner_handles_adjacent_lt_prefix_collisions_and_unclosed_regions() {
        let tricky_cases: &[(&str, &str)] = &[
            ("<head><</head><body>", "<body>"),
            ("<head><<body>", "<body>"),
            ("<head></head </head><body>", "<body>"),
            ("<head></header></head><body>", "<body>"),
            ("<head></head<body class='x'>", "<body"),
            ("<head><script><</script></head><body>", "<body>"),
            ("<head><script></script</script></head><body>", "<body>"),
            ("<head><script></script  \n></head><body>", "<body>"),
            ("<head><script></script/></head><body>", "<body>"),
            ("<head><scripts></head><body>", "<body>"),
            ("<head><stylesheet></head><body>", "<body>"),
            ("<head><titled></head><body>", "<body>"),
            ("<head><metadata></head><body>", "<body>"),
            ("<head><meta><meta/></head><body>", "<body>"),
            ("<head><b></b><b/><b class=\"</head>\">x</b></head><body>", "<body>"),
            (
                "<head><bo title=\"<body>\"></bo><scr title=\"</head>\"></scr></head><body>",
                "<body>",
            ),
            (
                "<head><link rel=\"alternate\" title='Understanding <body> tags' href=\"/rss\"></head><body>",
                "<body>",
            ),
            (
                "<head><link title=\"</head>\"><meta property=\"og:image\" content=\"/a.jpg\"></head><body>",
                "<body>",
            ),
            ("<head><bodyguard title=\"<body>\"></bodyguard></head><body>", "<body>"),
            ("<head><scriptfoo data-x=\"</head>\"></scriptfoo></head><body>", "<body>"),
            (
                "<head><stylesheet title=\"<body>\"></stylesheet><titled data=\"</head>\"></titled></head><body>",
                "<body>",
            ),
            ("<head><div<body class=\"x\">", "<body"),
            ("<head>1 < 2 and <?xml version=\"1.0\"?></head><body>", "<body>"),
        ];
        for (html, marker) in tricky_cases {
            let expected = html.rfind(marker).unwrap();
            assert_eq!(find_html_head_end(html.as_bytes()), Some(expected), "one-shot: {html}");
            assert_eq!(
                scan_with_chunk_size(html.as_bytes(), 1),
                Some(expected),
                "1-byte chunks: {html}"
            );
        }

        // Non-<meta> start tags with quoted <body> / </head> preserve trailing og:image meta tags.
        let link_quoted = concat!(
            "<!doctype html><html><head>",
            "<link rel=\"alternate\" title='Understanding <body> tags' href=\"/rss\">",
            "<link title=\"</head>\" href=\"/style.css\">",
            "<bodyguard title=\"<body>\"></bodyguard>",
            "<scriptfoo data-x=\"</head>\"></scriptfoo>",
            "<meta property=\"og:image\" content=\"https://cdn.example.com/kept.jpg\">",
            "</head><body><p>Body</p></body></html>",
        );
        let expected_link = link_quoted.rfind("<body>").unwrap();
        for chunk_size in [1, 2, 3, 7, link_quoted.len()] {
            let found = scan_with_chunk_size(link_quoted.as_bytes(), chunk_size);
            assert_eq!(found, Some(expected_link), "chunk_size={chunk_size}");
            assert!(link_quoted[..found.unwrap()].contains("https://cdn.example.com/kept.jpg"));
        }

        // Unclosed comments, raw-text elements, and quoted meta tags never falsely stop.
        for unclosed in [
            b"<head><!-- </head> <body>".as_slice(),
            b"<head><script></head><body>".as_slice(),
            b"<head><style></head><body>".as_slice(),
            b"<head><title></head><body>".as_slice(),
            b"<head><meta content=\"</head><body>".as_slice(),
            b"<head></head".as_slice(),
            b"<head></head   ".as_slice(),
            b"<head><body".as_slice(),
        ] {
            assert_eq!(find_html_head_end(unclosed), None);
            assert_eq!(scan_with_chunk_size(unclosed, 1), None);
        }
    }
}
