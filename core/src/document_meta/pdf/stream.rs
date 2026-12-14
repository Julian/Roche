use std::io::Read;

use flate2::read::ZlibDecoder;

pub(super) const MAX_PDF_SCAN_BYTES: usize = 32 * 1024 * 1024;
pub(super) const MAX_DECOMPRESSED_STREAM_BYTES: u64 = 2 * 1024 * 1024;
pub(super) const MAX_STREAMS_TO_INSPECT: usize = 64;
pub(super) const MAX_MULTI_PAGE_STREAMS: usize = 512;
pub(super) const MAX_OBJSTM_BYTES: u64 = 1024 * 1024;

/// A single raw `stream`..`endstream` block along with the preceding PDF dictionary slice.
#[derive(Debug, Clone, Copy)]
pub(super) struct PdfRawStream<'a> {
    pub(super) dict: &'a [u8],
    pub(super) raw: &'a [u8],
}

impl PdfRawStream<'_> {
    /// Returns the stream payload bounded to `max_bytes`, inflating `/FlateDecode` streams when
    /// indicated by the preceding dictionary slice.
    pub(super) fn decode(&self, max_bytes: u64) -> Option<Vec<u8>> {
        if find_subslice(self.dict, b"/FlateDecode").is_some() {
            inflate_bounded(self.raw, max_bytes)
        } else {
            let max_raw = usize::try_from(max_bytes).unwrap_or(usize::MAX);
            Some(self.raw[..self.raw.len().min(max_raw)].to_vec())
        }
    }
}

pub(super) enum StreamParseAt<'a> {
    Found { stream: PdfRawStream<'a>, next_offset: usize },
    NotStreamKeyword { next_offset: usize },
    NoEndstream,
}

/// Parses a `stream\r?\n...endstream` block whose `stream` keyword begins at `abs_kw`, capturing
/// `&bytes[dict_start..abs_kw]` as its preceding dictionary slice.
pub(super) fn parse_stream_at(bytes: &[u8], abs_kw: usize, dict_start: usize) -> StreamParseAt<'_> {
    let mut data_start = abs_kw + b"stream".len();
    if bytes.get(data_start) == Some(&b'\r') && bytes.get(data_start + 1) == Some(&b'\n') {
        data_start += 2;
    } else if bytes.get(data_start) == Some(&b'\n') {
        data_start += 1;
    } else {
        return StreamParseAt::NotStreamKeyword { next_offset: data_start };
    }
    let Some(end_rel) = find_subslice(&bytes[data_start..], b"endstream") else {
        return StreamParseAt::NoEndstream;
    };
    let raw = &bytes[data_start..data_start + end_rel];
    let next_offset = data_start + end_rel + b"endstream".len();
    let dict = trim_dict_to_object_boundary(&bytes[dict_start..abs_kw]);
    StreamParseAt::Found { stream: PdfRawStream { dict, raw }, next_offset }
}

fn rfind_pdf_keyword_end(slice: &[u8], keyword: &[u8]) -> Option<usize> {
    let mut end = slice.len();
    while let Some(pos) = memchr::memmem::rfind(&slice[..end], keyword) {
        let after = pos + keyword.len();
        let before_ok = pos == 0 || (is_pdf_delimiter(slice[pos - 1]) && slice[pos - 1] != b'/');
        let after_ok = after == slice.len() || is_pdf_delimiter(slice[after]);
        if before_ok && after_ok {
            return Some(after);
        }
        end = pos;
    }
    None
}

pub(super) fn trim_dict_to_object_boundary(raw_dict: &[u8]) -> &[u8] {
    let after_endobj = rfind_pdf_keyword_end(raw_dict, b"endobj").unwrap_or(0);
    let after_endstream = rfind_pdf_keyword_end(raw_dict, b"endstream").unwrap_or(0);
    &raw_dict[after_endobj.max(after_endstream)..]
}

/// Iterator over raw `stream`..`endstream` blocks in a PDF byte slice with bounded stream inspection.
pub(super) struct PdfStreamIter<'a> {
    bytes: &'a [u8],
    offset: usize,
    dict_lookback: usize,
    inspected: usize,
    max_streams: usize,
}

impl<'a> PdfStreamIter<'a> {
    pub(super) const fn new(bytes: &'a [u8], dict_lookback: usize, max_streams: usize) -> Self {
        Self { bytes, offset: 0, dict_lookback, inspected: 0, max_streams }
    }
}

impl<'a> Iterator for PdfStreamIter<'a> {
    type Item = PdfRawStream<'a>;

    fn next(&mut self) -> Option<Self::Item> {
        while self.inspected < self.max_streams {
            let stream_kw = find_subslice(&self.bytes[self.offset..], b"stream")?;
            let abs_kw = self.offset + stream_kw;
            let dict_start = abs_kw.saturating_sub(self.dict_lookback);
            match parse_stream_at(self.bytes, abs_kw, dict_start) {
                StreamParseAt::Found { stream, next_offset } => {
                    self.offset = next_offset;
                    self.inspected += 1;
                    return Some(stream);
                }
                StreamParseAt::NotStreamKeyword { next_offset } => {
                    self.offset = next_offset;
                }
                StreamParseAt::NoEndstream => {
                    self.inspected = self.max_streams;
                    self.offset = self.bytes.len();
                    return None;
                }
            }
        }
        None
    }
}

fn inflate_bounded(raw: &[u8], max_bytes: u64) -> Option<Vec<u8>> {
    let trimmed = raw.strip_suffix(b"\r\n").or_else(|| raw.strip_suffix(b"\n")).unwrap_or(raw);
    let mut decoder = ZlibDecoder::new(trimmed).take(max_bytes);
    let mut out = Vec::new();
    decoder.read_to_end(&mut out).ok()?;
    (!out.is_empty()).then_some(out)
}

/// Scans a PDF byte slice for `/Key (...)` or `/Key <hex>` dictionary entries.
pub(super) fn find_pdf_dict_string(bytes: &[u8], key: &[u8]) -> Option<String> {
    let mut offset = 0;
    while let Some(rel) = find_subslice(&bytes[offset..], key) {
        let after_key = offset + rel + key.len();
        offset = after_key;
        // Require boundary after key name
        if let Some(&next_b) = bytes.get(after_key)
            && (next_b.is_ascii_alphanumeric() || next_b == b'_' || next_b == b'-')
        {
            continue;
        }
        let mut pos = after_key;
        while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if pos >= bytes.len() {
            break;
        }
        let decoded = match bytes[pos] {
            b'(' => parse_pdf_literal_string(bytes, pos).map(|(s, _)| decode_pdf_text_bytes(&s)),
            b'<' if bytes.get(pos + 1) != Some(&b'<') => {
                parse_pdf_hex_string(bytes, pos).map(|(s, _)| decode_pdf_text_bytes(&s))
            }
            _ => None,
        };
        if let Some(val) = decoded
            && !val.trim().is_empty()
        {
            return Some(val);
        }
    }
    None
}

pub(super) fn parse_pdf_name_after(bytes: &[u8], mut pos: usize) -> Option<String> {
    while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
        pos += 1;
    }
    if bytes.get(pos) != Some(&b'/') {
        return None;
    }
    pos += 1;
    let start = pos;
    while pos < bytes.len() && !is_pdf_delimiter(bytes[pos]) {
        pos += 1;
    }
    (pos > start).then(|| String::from_utf8_lossy(&bytes[start..pos]).into_owned())
}

pub(super) fn parse_pdf_dict_uint(dict: &[u8], key: &[u8]) -> Option<u32> {
    let mut offset = 0usize;
    while let Some(rel) = find_subslice(&dict[offset..], key) {
        let mut pos = offset + rel + key.len();
        offset = pos;
        if dict.get(pos).is_some_and(u8::is_ascii_alphanumeric) {
            continue;
        }
        while pos < dict.len() && dict[pos].is_ascii_whitespace() {
            pos += 1;
        }
        let start = pos;
        while pos < dict.len() && dict[pos].is_ascii_digit() {
            pos += 1;
        }
        if pos > start
            && let Ok(val) = std::str::from_utf8(&dict[start..pos]).unwrap_or("").parse::<u32>()
        {
            return Some(val);
        }
    }
    None
}

pub(super) fn find_preceding_obj_number(slice: &[u8]) -> Option<u32> {
    let text = String::from_utf8_lossy(slice);
    let tokens: Vec<&str> = text.split_whitespace().collect();
    for idx in (2..tokens.len()).rev() {
        if tokens[idx] == "obj"
            && tokens[idx - 1] == "0"
            && let Ok(num) = tokens[idx - 2].parse::<u32>()
        {
            return Some(num);
        }
    }
    None
}

pub(super) const fn is_pdf_delimiter(b: u8) -> bool {
    b.is_ascii_whitespace()
        || matches!(b, b'(' | b')' | b'<' | b'>' | b'[' | b']' | b'{' | b'}' | b'/' | b'%')
}

pub(super) fn parse_pdf_literal_string(bytes: &[u8], start: usize) -> Option<(Vec<u8>, usize)> {
    if bytes.get(start) != Some(&b'(') {
        return None;
    }
    let mut out = Vec::new();
    let mut pos = start + 1;
    let mut depth = 1usize;
    while pos < bytes.len() && out.len() < 4096 {
        let b = bytes[pos];
        if b == b'\\' && pos + 1 < bytes.len() {
            pos += 1;
            let esc = bytes[pos];
            match esc {
                b'n' => {
                    out.push(b'\n');
                    pos += 1;
                }
                b'r' => {
                    out.push(b'\r');
                    pos += 1;
                }
                b't' => {
                    out.push(b'\t');
                    pos += 1;
                }
                b'b' => {
                    out.push(0x08);
                    pos += 1;
                }
                b'f' => {
                    out.push(0x0C);
                    pos += 1;
                }
                b'\r' => {
                    pos += 1;
                    if bytes.get(pos) == Some(&b'\n') {
                        pos += 1;
                    }
                }
                b'\n' => {
                    pos += 1;
                }
                b'0'..=b'7' => {
                    let mut val = u32::from(esc - b'0');
                    pos += 1;
                    for _ in 0..2 {
                        if let Some(&oct) = bytes.get(pos)
                            && (b'0'..=b'7').contains(&oct)
                        {
                            val = val * 8 + u32::from(oct - b'0');
                            pos += 1;
                        } else {
                            break;
                        }
                    }
                    #[allow(clippy::cast_possible_truncation)]
                    out.push((val & 0xFF) as u8);
                }
                other => {
                    out.push(other);
                    pos += 1;
                }
            }
        } else if b == b'(' {
            depth += 1;
            out.push(b);
            pos += 1;
        } else if b == b')' {
            depth -= 1;
            pos += 1;
            if depth == 0 {
                return Some((out, pos));
            }
            out.push(b);
        } else {
            out.push(b);
            pos += 1;
        }
    }
    None
}

pub(super) fn parse_pdf_hex_string(bytes: &[u8], start: usize) -> Option<(Vec<u8>, usize)> {
    if bytes.get(start) != Some(&b'<') {
        return None;
    }
    let mut hex = Vec::new();
    let mut pos = start + 1;
    while pos < bytes.len() && hex.len() < 8192 {
        let b = bytes[pos];
        pos += 1;
        if b == b'>' {
            if !hex.len().is_multiple_of(2) {
                hex.push(b'0');
            }
            let out: Vec<u8> = hex
                .as_chunks::<2>()
                .0
                .iter()
                .filter_map(|pair| {
                    let s = std::str::from_utf8(pair).ok()?;
                    u8::from_str_radix(s, 16).ok()
                })
                .collect();
            return Some((out, pos));
        }
        if b.is_ascii_hexdigit() {
            hex.push(b);
        }
    }
    None
}

/// WHATWG Windows-1252 lookup table for bytes `0x80..=0x9F`.
///
/// The five undefined C1 bytes (`0x81`, `0x8D`, `0x8F`, `0x90`, `0x9D`) pass through as
/// `U+0081..=U+009D`, matching `encoding_rs::WINDOWS_1252.decode_without_bom_handling`.
const WIN1252_80_9F: [char; 32] = [
    '\u{20AC}', '\u{0081}', '\u{201A}', '\u{0192}', '\u{201E}', '\u{2026}', '\u{2020}', '\u{2021}',
    '\u{02C6}', '\u{2030}', '\u{0160}', '\u{2039}', '\u{0152}', '\u{008D}', '\u{017D}', '\u{008F}',
    '\u{0090}', '\u{2018}', '\u{2019}', '\u{201C}', '\u{201D}', '\u{2022}', '\u{2013}', '\u{2014}',
    '\u{02DC}', '\u{2122}', '\u{0161}', '\u{203A}', '\u{0153}', '\u{009D}', '\u{017E}', '\u{0178}',
];

pub(super) fn decode_pdf_text_bytes(bytes: &[u8]) -> String {
    if bytes.len() >= 2 && bytes[0] == 0xFE && bytes[1] == 0xFF {
        let units: Vec<u16> =
            bytes[2..].as_chunks::<2>().0.iter().map(|c| u16::from_be_bytes(*c)).collect();
        return char::decode_utf16(units)
            .map(|r| r.unwrap_or(char::REPLACEMENT_CHARACTER))
            .collect();
    }
    if bytes.len() >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if let Ok(utf8) = std::str::from_utf8(bytes) {
        return utf8.to_owned();
    }
    bytes.iter().copied().map(decode_winansi_byte).collect()
}

pub(super) fn decode_winansi_byte(b: u8) -> char {
    if (0x80..=0x9F).contains(&b) { WIN1252_80_9F[usize::from(b - 0x80)] } else { char::from(b) }
}

pub(super) fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return None;
    }
    memchr::memmem::find(haystack, needle)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_win1252_lookup_table_matches_whatwg_spec() {
        // ASCII 0x00..=0x7F and Latin-1 0xA0..=0xFF map 1:1 to Unicode code points.
        for b in 0x00_u8..=0x7F {
            assert_eq!(decode_winansi_byte(b), char::from(b), "ASCII byte 0x{b:02X}");
        }
        for b in 0xA0_u8..=0xFF {
            assert_eq!(decode_winansi_byte(b), char::from(b), "Latin-1 byte 0x{b:02X}");
        }

        // All 27 Windows-1252 non-Latin-1 code points in 0x80..=0x9F.
        let expected_mapped: [(u8, char); 27] = [
            (0x80, '\u{20AC}'), // €
            (0x82, '\u{201A}'), // ‚
            (0x83, '\u{0192}'), // ƒ
            (0x84, '\u{201E}'), // „
            (0x85, '\u{2026}'), // …
            (0x86, '\u{2020}'), // †
            (0x87, '\u{2021}'), // ‡
            (0x88, '\u{02C6}'), // ˆ
            (0x89, '\u{2030}'), // ‰
            (0x8A, '\u{0160}'), // Š
            (0x8B, '\u{2039}'), // ‹
            (0x8C, '\u{0152}'), // Œ
            (0x8E, '\u{017D}'), // Ž
            (0x91, '\u{2018}'), // ‘
            (0x92, '\u{2019}'), // ’
            (0x93, '\u{201C}'), // “
            (0x94, '\u{201D}'), // ”
            (0x95, '\u{2022}'), // •
            (0x96, '\u{2013}'), // –
            (0x97, '\u{2014}'), // —
            (0x98, '\u{02DC}'), // ˜
            (0x99, '\u{2122}'), // ™
            (0x9A, '\u{0161}'), // š
            (0x9B, '\u{203A}'), // ›
            (0x9C, '\u{0153}'), // œ
            (0x9E, '\u{017E}'), // ž
            (0x9F, '\u{0178}'), // Ÿ
        ];
        for (b, expected) in expected_mapped {
            assert_eq!(decode_winansi_byte(b), expected, "mapped Win1252 byte 0x{b:02X}");
            assert_eq!(
                decode_pdf_text_bytes(&[b]),
                expected.to_string(),
                "decode_pdf_text_bytes for 0x{b:02X}"
            );
        }

        // Five undefined C1 bytes pass through as U+0081..=U+009D.
        for b in [0x81_u8, 0x8D, 0x8F, 0x90, 0x9D] {
            assert_eq!(decode_winansi_byte(b), char::from(b), "C1 pass-through byte 0x{b:02X}");
            assert_eq!(
                decode_pdf_text_bytes(&[b]),
                char::from(b).to_string(),
                "decode_pdf_text_bytes C1 pass-through for 0x{b:02X}"
            );
        }

        // Full non-UTF-8 byte sequence fallback preserves Windows-1252 punctuation & Latin-1.
        let sample = [b'A', 0x93, b'x', 0x96, b'y', 0x94, b' ', 0x80, 0xE9];
        assert_eq!(decode_pdf_text_bytes(&sample), "A\u{201C}x\u{2013}y\u{201D} \u{20AC}\u{00E9}");
    }
}
