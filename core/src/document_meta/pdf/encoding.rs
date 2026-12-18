use chrono::{DateTime, FixedOffset, NaiveDate, TimeZone, Utc};
use hayro_syntax::object::DateTime as HayroDateTime;

pub(super) const MAX_PDF_SCAN_BYTES: usize = 32 * 1024 * 1024;
pub(super) const MAX_DECOMPRESSED_STREAM_BYTES: usize = 2 * 1024 * 1024;
pub(super) const MAX_CMAP_STREAM_BYTES: usize = 512 * 1024;
pub(super) const MAX_XMP_BYTES: usize = 512 * 1024;
pub(super) const MAX_XREF_OR_OBJSTM_BYTES: usize = 4 * 1024 * 1024;

/// `PDFDocEncoding` diacritical marks at byte codes `0x18..=0x1F` (ISO 32000-1 Annex D, Table D.2).
const PDF_DOC_18_1F: [char; 8] = [
    '\u{02D8}', // 0x18 breve
    '\u{02C7}', // 0x19 caron
    '\u{02C6}', // 0x1A circumflex
    '\u{02D9}', // 0x1B dotaccent
    '\u{02DD}', // 0x1C hungarumlaut
    '\u{02DB}', // 0x1D ogonek
    '\u{02DA}', // 0x1E ring
    '\u{02DC}', // 0x1F tilde
];

/// `PDFDocEncoding` entries at byte codes `0x80..=0x9E` (ISO 32000-1 Annex D, Table D.2).
const PDF_DOC_80_9E: [char; 31] = [
    '\u{2022}', // 0x80 bullet
    '\u{2020}', // 0x81 dagger
    '\u{2021}', // 0x82 daggerdbl
    '\u{2026}', // 0x83 ellipsis
    '\u{2014}', // 0x84 emdash
    '\u{2013}', // 0x85 endash
    '\u{0192}', // 0x86 florin
    '\u{2044}', // 0x87 fraction
    '\u{2039}', // 0x88 guilsinglleft
    '\u{203A}', // 0x89 guilsinglright
    '\u{2212}', // 0x8A minus
    '\u{2030}', // 0x8B perthousand
    '\u{201E}', // 0x8C quotedblbase
    '\u{201C}', // 0x8D quotedblleft
    '\u{201D}', // 0x8E quotedblright
    '\u{2018}', // 0x8F quoteleft
    '\u{2019}', // 0x90 quoteright
    '\u{201A}', // 0x91 quotesinglbase
    '\u{2122}', // 0x92 trademark
    '\u{FB01}', // 0x93 fi
    '\u{FB02}', // 0x94 fl
    '\u{0141}', // 0x95 Lslash
    '\u{0152}', // 0x96 OE
    '\u{0160}', // 0x97 Scaron
    '\u{0178}', // 0x98 Ydieresis
    '\u{017D}', // 0x99 Zcaron
    '\u{0131}', // 0x9A dotlessi
    '\u{0142}', // 0x9B lslash
    '\u{0153}', // 0x9C oe
    '\u{0161}', // 0x9D scaron
    '\u{017E}', // 0x9E zcaron
];

/// WHATWG Windows-1252 (`WinAnsiEncoding`) lookup table for bytes `0x80..=0x9F`.
///
/// The five undefined C1 bytes (`0x81`, `0x8D`, `0x8F`, `0x90`, `0x9D`) pass through as
/// `U+0081..=U+009D`, matching `encoding_rs::WINDOWS_1252.decode_without_bom_handling`.
const WIN1252_80_9F: [char; 32] = [
    '\u{20AC}', '\u{0081}', '\u{201A}', '\u{0192}', '\u{201E}', '\u{2026}', '\u{2020}', '\u{2021}',
    '\u{02C6}', '\u{2030}', '\u{0160}', '\u{2039}', '\u{0152}', '\u{008D}', '\u{017D}', '\u{008F}',
    '\u{0090}', '\u{2018}', '\u{2019}', '\u{201C}', '\u{201D}', '\u{2022}', '\u{2013}', '\u{2014}',
    '\u{02DC}', '\u{2122}', '\u{0161}', '\u{203A}', '\u{0153}', '\u{009D}', '\u{017E}', '\u{0178}',
];

/// Decodes a single `PDFDocEncoding` byte per ISO 32000-1 Annex D, Table D.2.
///
/// Returns `None` for undefined code points (`0x00..=0x08`, `0x0B..=0x0C`, `0x0E..=0x17`,
/// `0x7F`, `0x9F`, and `0xAD`).
pub(super) fn decode_pdf_doc_encoding_byte(b: u8) -> Option<char> {
    match b {
        0x09 | 0x0A | 0x0D | 0x20..=0x7E | 0xA1..=0xAC | 0xAE..=0xFF => Some(char::from(b)),
        0x18..=0x1F => Some(PDF_DOC_18_1F[usize::from(b - 0x18)]),
        0x80..=0x9E => Some(PDF_DOC_80_9E[usize::from(b - 0x80)]),
        0xA0 => Some('\u{20AC}'),
        _ => None,
    }
}

/// Decodes a PDF text string (e.g. `/Info` dictionary `/Title`, `/Author`, `/Subject`) per
/// ISO 32000-2 §7.9.2.2:
/// - UTF-16BE with BOM (`0xFE 0xFF`)
/// - UTF-8 with BOM (`0xEF 0xBB 0xBF`)
/// - `PDFDocEncoding` (ISO 32000-1 Annex D.2) otherwise
pub(super) fn decode_pdf_info_text(bytes: &[u8]) -> String {
    if let Some(utf16_bytes) = bytes.strip_prefix(&[0xFE, 0xFF]) {
        let units = utf16_bytes.as_chunks::<2>().0.iter().map(|chunk| u16::from_be_bytes(*chunk));
        return char::decode_utf16(units)
            .map(|r| r.unwrap_or(char::REPLACEMENT_CHARACTER))
            .collect();
    }
    if let Some(utf8_bytes) = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(utf8_bytes).into_owned();
    }
    bytes.iter().copied().filter_map(decode_pdf_doc_encoding_byte).collect()
}

/// Decodes a `WinAnsiEncoding` content-stream byte slice using WHATWG Windows-1252.
#[cfg(test)]
pub(super) fn decode_winansi_bytes(bytes: &[u8]) -> std::borrow::Cow<'_, str> {
    encoding_rs::WINDOWS_1252.decode_without_bom_handling(bytes).0
}

/// Zero-allocation single-byte `WinAnsiEncoding` (WHATWG Windows-1252) decoder for content streams.
pub(super) fn decode_winansi_byte(b: u8) -> char {
    if (0x80..=0x9F).contains(&b) { WIN1252_80_9F[usize::from(b - 0x80)] } else { char::from(b) }
}

/// Converts a `hayro-syntax` parsed PDF [`HayroDateTime`] into a UTC [`DateTime`].
#[allow(clippy::trivially_copy_pass_by_ref)]
pub(super) fn convert_hayro_datetime(dt: &HayroDateTime) -> Option<DateTime<Utc>> {
    let year = i32::from(dt.year);
    if !(1900..=2100).contains(&year) {
        return None;
    }
    let month = u32::from(dt.month).clamp(1, 12);
    let day = u32::from(dt.day).clamp(1, 31);
    let hour = u32::from(dt.hour).min(23);
    let minute = u32::from(dt.minute).min(59);
    let second = u32::from(dt.second).min(59);
    let date = NaiveDate::from_ymd_opt(year, month, day)
        .or_else(|| NaiveDate::from_ymd_opt(year, month, 1))?;
    let naive = date.and_hms_opt(hour, minute, second)?;

    let offset_h = i32::from(dt.utc_offset_hour).abs().min(23);
    let offset_m = i32::from(dt.utc_offset_minute).min(59);
    let sign = if dt.utc_offset_hour < 0 { -1 } else { 1 };
    let offset_secs = sign * (offset_h * 3600 + offset_m * 60);

    if let Some(fixed) = FixedOffset::east_opt(offset_secs)
        && let Some(local) = fixed.from_local_datetime(&naive).single()
    {
        return Some(local.with_timezone(&Utc));
    }
    Some(naive.and_utc())
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_winansi_table_matches_encoding_rs_for_all_256_bytes() {
        for b in 0x00_u8..=0xFF {
            let single = [b];
            let expected = decode_winansi_bytes(&single);
            assert_eq!(
                decode_winansi_byte(b).to_string(),
                expected.as_ref(),
                "Win1252 mismatch for byte 0x{b:02X}"
            );
        }

        let sample = [b'A', 0x93, b'x', 0x96, b'y', 0x94, b' ', 0x80, 0xE9];
        assert_eq!(decode_winansi_bytes(&sample), "A\u{201C}x\u{2013}y\u{201D} \u{20AC}\u{00E9}");
    }

    #[test]
    fn test_pdf_doc_encoding_and_bom_text_strings() {
        // 0x18..=0x1F spacing diacritical marks (PDF 1.7 Annex D.2)
        let accents = [0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F];
        assert_eq!(
            decode_pdf_info_text(&accents),
            "\u{02D8}\u{02C7}\u{02C6}\u{02D9}\u{02DD}\u{02DB}\u{02DA}\u{02DC}"
        );

        // 0x80..=0x9E punctuation, ligatures, and extended Latin (distinct from Windows-1252!)
        let specials = [
            0x80, // bullet
            0x81, // dagger
            0x84, // emdash
            0x85, // endash
            0x8A, // minus
            0x8D, // quotedblleft
            0x8E, // quotedblright
            0x92, // trademark
            0x93, // fi ligature
            0x94, // fl ligature
            0x96, // OE
            0x97, // Scaron
            0x99, // Zcaron
            0x9E, // zcaron
            0xA0, // Euro
        ];
        assert_eq!(decode_pdf_info_text(&specials), "•†—–−“”™ﬁﬂŒŠŽž€");

        // Undefined bytes (0x7F, 0x9F, 0xAD) are omitted cleanly
        assert_eq!(decode_pdf_info_text(&[b'A', 0x7F, 0x9F, 0xAD, b'B']), "AB");

        // UTF-16BE with BOM (including supplementary plane mathematical italic x U+1D465 = D835 DC65)
        let utf16be = [0xFE, 0xFF, 0x00, b'x', 0x20, 0x14, 0xD8, 0x35, 0xDC, 0x65];
        assert_eq!(decode_pdf_info_text(&utf16be), "x—\u{1D465}");

        // UTF-8 with BOM (PDF 2.0)
        let mut utf8_bom = vec![0xEF, 0xBB, 0xBF];
        utf8_bom.extend_from_slice("Gödel — Über formal unentscheidbare Sätze".as_bytes());
        assert_eq!(decode_pdf_info_text(&utf8_bom), "Gödel — Über formal unentscheidbare Sätze");
    }

    #[test]
    fn test_convert_hayro_datetime_handles_offsets_and_bounds() {
        let plus = HayroDateTime {
            year: 2026,
            month: 10,
            day: 20,
            hour: 13,
            minute: 52,
            second: 0,
            utc_offset_hour: 11,
            utc_offset_minute: 0,
        };
        assert_eq!(
            convert_hayro_datetime(&plus).unwrap().format("%Y-%m-%dT%H:%M:%SZ").to_string(),
            "2026-10-20T02:52:00Z"
        );

        let minus = HayroDateTime {
            year: 2024,
            month: 3,
            day: 10,
            hour: 18,
            minute: 30,
            second: 0,
            utc_offset_hour: -5,
            utc_offset_minute: 30,
        };
        assert_eq!(
            convert_hayro_datetime(&minus).unwrap().format("%Y-%m-%dT%H:%M:%SZ").to_string(),
            "2024-03-11T00:00:00Z"
        );

        let implausible = HayroDateTime {
            year: 1700,
            month: 1,
            day: 1,
            hour: 0,
            minute: 0,
            second: 0,
            utc_offset_hour: 0,
            utc_offset_minute: 0,
        };
        assert!(convert_hayro_datetime(&implausible).is_none());
    }
}
