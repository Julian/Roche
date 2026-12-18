use hayro_syntax::object::{
    Array, Dict, FromBytes, Name, Number, Object, ObjectIdentifier, dict::keys,
};

use super::{
    decode::{decode_raw_with_filters, parse_filters_and_params},
    encoding::MAX_XREF_OR_OBJSTM_BYTES,
};

const MAX_PREFLIGHT_STREAMS: usize = 4_096;
const MAX_STREAM_DICT_LOOKBACK: usize = 32 * 1024;
const MAX_TRAILER_CHAIN: usize = 16;
const MAX_TYPE2_OBJSTMS: usize = 512;
const MAX_XREF_SUBSECTIONS: usize = 4_096;
const MAX_CLASSIC_FALLBACK_ENTRIES: usize = 200_000;
const MAX_TOTAL_XREF_BYTES: usize = 16 * 1024 * 1024;

/// Summary returned by [`inspect_pdf_preflight`] when a PDF passes bounded structural validation.
#[derive(Debug, Clone, Copy, Default)]
pub(super) struct PreflightResult {
    pub(super) info_ref: Option<ObjectIdentifier>,
    pub(super) has_startxref: bool,
}

struct ClassicSubsection {
    first_obj: u32,
    count: usize,
    entries_start: usize,
    fixed_20: bool,
}

struct ParsedXrefStream {
    decoded: Vec<u8>,
    widths: [usize; 3],
    subsections: Vec<(u32, usize)>,
}

enum XrefSection {
    Classic(Vec<ClassicSubsection>),
    Stream(ParsedXrefStream),
}

enum XrefLookup {
    Found(usize),
    NotType1,
    Absent,
}

/// Pre-flight structural zip-bomb guard and unified trailer walker executed before `Pdf::new(...)`.
///
/// Validates all stream filter chains, structural `/XRef` and `/ObjStm` streams, and every
/// stream targeted by a type-2 `XRef` entry against [`MAX_XREF_OR_OBJSTM_BYTES`], returning the
/// latest trailer `/Info` reference and `startxref` presence on success.
pub(super) fn inspect_pdf_preflight(bytes: &[u8]) -> Option<PreflightResult> {
    let saw_objstm = scan_all_streams(bytes)?;
    walk_trailers(bytes, saw_objstm)
}

fn scan_all_streams(bytes: &[u8]) -> Option<bool> {
    let mut offset = 0usize;
    let mut inspected = 0usize;
    let mut saw_objstm = false;

    while offset < bytes.len() {
        let Some(rel) = memchr::memmem::find(&bytes[offset..], b"stream") else {
            break;
        };
        let stream_kw = offset + rel;
        let after_kw = stream_kw + b"stream".len();
        // Always advance strictly past `stream`; never trust untrusted `/Length` to skip forward.
        offset = after_kw;

        if stream_kw == 0 || !is_pdf_delimiter(bytes[stream_kw - 1]) {
            continue;
        }
        let Some(data_start) = skip_stream_eol(bytes, after_kw) else {
            continue;
        };
        let Some(dict_end) = find_preceding_dict_end(bytes, stream_kw) else {
            continue;
        };

        inspected += 1;
        if inspected > MAX_PREFLIGHT_STREAMS {
            return None;
        }
        let dict = find_preceding_stream_dict(bytes, dict_end)?;
        let is_objstm = is_objstm_dict(&dict);
        let is_structural = is_objstm || is_xref_dict(&dict);
        if is_objstm {
            saw_objstm = true;
        }

        let filters_and_params = parse_filters_and_params(&dict, is_structural)?;
        if filters_and_params.iter().filter(|(f, _)| f.is_amplifying()).count() > 1 {
            return None;
        }
        if is_structural {
            let raw = extract_stream_payload(bytes, &dict, data_start, MAX_XREF_OR_OBJSTM_BYTES)?;
            let _ = decode_raw_with_filters(raw, &filters_and_params, MAX_XREF_OR_OBJSTM_BYTES)?;
        }
    }

    Some(saw_objstm)
}

fn walk_trailers(bytes: &[u8], saw_objstm: bool) -> Option<PreflightResult> {
    let Some(mut offset) = parse_last_startxref(bytes) else {
        return (!saw_objstm).then_some(PreflightResult { info_ref: None, has_startxref: false });
    };

    let mut info_ref: Option<ObjectIdentifier> = None;
    let mut has_encrypt = false;
    let mut visited = Vec::new();
    let mut xref_sections: Vec<XrefSection> = Vec::new();
    let mut type2_objstms: Vec<u32> = Vec::new();
    let mut total_xref_bytes = 0usize;
    let mut reached_chain_end = false;

    for _ in 0..MAX_TRAILER_CHAIN {
        if offset >= bytes.len() {
            return None;
        }
        if visited.contains(&offset) {
            reached_chain_end = true;
            break;
        }
        visited.push(offset);

        let start = skip_ws_and_comments(bytes, offset);
        let trailer_dict = if bytes.get(start..start + 4) == Some(b"xref")
            && bytes.get(start + 4).is_none_or(|&b| is_pdf_delimiter(b))
        {
            let (trailer, subsections) = parse_classic_xref_and_trailer(bytes, start + 4)?;
            xref_sections.push(XrefSection::Classic(subsections));
            if has_non_null_key(&trailer, keys::XREF_STM) {
                let stm_off = parse_usize_number(&trailer, keys::XREF_STM)?;
                if stm_off >= bytes.len() {
                    return None;
                }
                let (stm_dict, parsed_stm) = parse_and_validate_xref_stream_at(
                    bytes,
                    stm_off,
                    &mut total_xref_bytes,
                    &mut type2_objstms,
                )?;
                if has_non_null_key(&stm_dict, keys::PREV) {
                    return None;
                }
                if has_non_null_key(&stm_dict, keys::ENCRYPT) {
                    has_encrypt = true;
                }
                xref_sections.push(XrefSection::Stream(parsed_stm));
            }
            trailer
        } else {
            let (dict, parsed_stm) = parse_and_validate_xref_stream_at(
                bytes,
                start,
                &mut total_xref_bytes,
                &mut type2_objstms,
            )?;
            xref_sections.push(XrefSection::Stream(parsed_stm));
            dict
        };

        if info_ref.is_none()
            && let Some(r) = trailer_dict.get_ref(keys::INFO)
        {
            info_ref = Some(ObjectIdentifier::new(r.obj_number, r.gen_number));
        }
        if has_non_null_key(&trailer_dict, keys::ENCRYPT) {
            has_encrypt = true;
        }
        if has_non_null_key(&trailer_dict, keys::PREV) {
            offset = parse_usize_number(&trailer_dict, keys::PREV)?;
        } else {
            reached_chain_end = true;
            break;
        }
    }
    if !reached_chain_end || (has_encrypt && (saw_objstm || !type2_objstms.is_empty())) {
        return None;
    }

    for obj_num in type2_objstms {
        let obj_offset = resolve_type1_offset(bytes, &xref_sections, obj_num)?;
        let _ = decode_indirect_stream_at(bytes, obj_offset, MAX_XREF_OR_OBJSTM_BYTES)?;
    }

    Some(PreflightResult { info_ref, has_startxref: true })
}

fn decode_indirect_stream_at(
    bytes: &[u8],
    offset: usize,
    max_bytes: usize,
) -> Option<(Dict<'_>, Vec<u8>)> {
    let pos = skip_ws_and_comments(bytes, offset);
    let (_, after_num) = read_ascii_uint(bytes, pos)?;
    let (_, after_gen) = read_ascii_uint(bytes, skip_ws_and_comments(bytes, after_num))?;
    let obj_kw = skip_ws_and_comments(bytes, after_gen);
    if bytes.get(obj_kw..obj_kw + 3) != Some(b"obj")
        || bytes.get(obj_kw + 3).is_some_and(|&b| !is_pdf_delimiter(b))
    {
        return None;
    }
    let dict_pos = skip_ws_and_comments(bytes, obj_kw + 3);
    let dict = Dict::from_bytes(bytes.get(dict_pos..)?)?;
    let after_dict = dict_pos.checked_add(dict.data().len())?;
    let kw_pos = skip_ws_and_comments(bytes, after_dict);
    if bytes.get(kw_pos..kw_pos + b"stream".len()) != Some(b"stream") {
        return None;
    }
    let data_start = skip_stream_eol(bytes, kw_pos + b"stream".len())?;
    let filters_and_params = parse_filters_and_params(&dict, true)?;
    let raw = extract_stream_payload(bytes, &dict, data_start, max_bytes)?;
    let decoded = decode_raw_with_filters(raw, &filters_and_params, max_bytes)?;
    Some((dict, decoded))
}

fn parse_and_validate_xref_stream_at<'a>(
    bytes: &'a [u8],
    offset: usize,
    total_xref_bytes: &mut usize,
    type2_objstms: &mut Vec<u32>,
) -> Option<(Dict<'a>, ParsedXrefStream)> {
    let (dict, decoded) = decode_indirect_stream_at(bytes, offset, MAX_XREF_OR_OBJSTM_BYTES)?;
    if !is_xref_dict(&dict) {
        return None;
    }
    *total_xref_bytes = total_xref_bytes.saturating_add(decoded.len());
    if *total_xref_bytes > MAX_TOTAL_XREF_BYTES {
        return None;
    }
    let parsed = parse_xref_stream_entries(&dict, decoded, type2_objstms)?;
    Some((dict, parsed))
}

fn parse_xref_stream_entries(
    dict: &Dict<'_>,
    decoded: Vec<u8>,
    type2_objstms: &mut Vec<u32>,
) -> Option<ParsedXrefStream> {
    let w_arr = dict.get::<Array<'_>>(keys::W)?;
    if w_arr.raw_iter().take(4).count() != 3 {
        return None;
    }
    let mut widths = [0usize; 3];
    let mut idx = 0usize;
    for num in w_arr.iter::<Number>() {
        let width = usize::try_from(num.as_i64()).ok()?;
        if width > 8 {
            return None;
        }
        widths[idx] = width;
        idx += 1;
    }
    let entry_size = widths[0] + widths[1] + widths[2];
    if idx != 3 || entry_size == 0 {
        return None;
    }

    let size = u32::try_from(dict.get::<Number>(keys::SIZE)?.as_i64()).ok()?;
    let subsections = parse_xref_index_subsections(dict, size)?;
    let parsed = ParsedXrefStream { decoded, widths, subsections };

    let mut entry_idx = 0usize;
    'outer: for &(_, count) in &parsed.subsections {
        for _ in 0..count {
            let Some((field_type, field2)) = read_xref_stream_entry(&parsed, entry_idx) else {
                break 'outer;
            };
            entry_idx += 1;
            if field_type == 2 {
                let objstm_num = u32::try_from(field2).ok()?;
                if !type2_objstms.contains(&objstm_num) {
                    if type2_objstms.len() >= MAX_TYPE2_OBJSTMS {
                        return None;
                    }
                    type2_objstms.push(objstm_num);
                }
            }
        }
    }

    Some(parsed)
}

fn read_xref_stream_entry(stream: &ParsedXrefStream, entry_idx: usize) -> Option<(u64, u64)> {
    let entry_size = stream.widths[0] + stream.widths[1] + stream.widths[2];
    let byte_pos = entry_idx.checked_mul(entry_size)?;
    let entry = stream.decoded.get(byte_pos..byte_pos + entry_size)?;
    let field_type =
        if stream.widths[0] == 0 { 1 } else { read_be_uint(&entry[..stream.widths[0]]) };
    let field2 = read_be_uint(&entry[stream.widths[0]..stream.widths[0] + stream.widths[1]]);
    Some((field_type, field2))
}

fn parse_xref_index_subsections(dict: &Dict<'_>, size: u32) -> Option<Vec<(u32, usize)>> {
    if !has_non_null_key(dict, keys::INDEX) {
        return Some(vec![(0, usize::try_from(size).ok()?)]);
    }
    let arr = dict.get::<Array<'_>>(keys::INDEX)?;
    let raw_count = arr.raw_iter().take(MAX_XREF_SUBSECTIONS * 2 + 1).count();
    if raw_count == 0 || !raw_count.is_multiple_of(2) || raw_count > MAX_XREF_SUBSECTIONS * 2 {
        return None;
    }
    let vals: Vec<i64> = arr.iter::<Number>().map(|n| n.as_i64()).collect();
    if vals.len() != raw_count {
        return None;
    }
    let mut subsections = Vec::with_capacity(vals.len() / 2);
    for &[first, count] in vals.as_chunks::<2>().0 {
        subsections.push((u32::try_from(first).ok()?, usize::try_from(count).ok()?));
    }
    Some(subsections)
}

fn resolve_type1_offset(bytes: &[u8], sections: &[XrefSection], target_obj: u32) -> Option<usize> {
    for section in sections {
        match lookup_in_section(bytes, section, target_obj) {
            XrefLookup::Found(offset) => return Some(offset),
            XrefLookup::NotType1 => return None,
            XrefLookup::Absent => {}
        }
    }
    None
}

fn lookup_in_section(bytes: &[u8], section: &XrefSection, target_obj: u32) -> XrefLookup {
    match section {
        XrefSection::Stream(stream) => {
            let mut entry_idx = 0usize;
            for &(first, count) in &stream.subsections {
                if let Some(delta) = target_obj.checked_sub(first)
                    && let Ok(delta_usize) = usize::try_from(delta)
                    && delta_usize < count
                {
                    let Some(idx) = entry_idx.checked_add(delta_usize) else {
                        return XrefLookup::NotType1;
                    };
                    let Some((1, off)) = read_xref_stream_entry(stream, idx) else {
                        return XrefLookup::NotType1;
                    };
                    return usize::try_from(off).map_or(XrefLookup::NotType1, XrefLookup::Found);
                }
                entry_idx = entry_idx.saturating_add(count);
            }
        }
        XrefSection::Classic(subsections) => {
            for sub in subsections {
                if let Some(delta) = target_obj.checked_sub(sub.first_obj)
                    && let Ok(delta_usize) = usize::try_from(delta)
                    && delta_usize < sub.count
                {
                    return lookup_classic_entry(bytes, sub, delta_usize);
                }
            }
        }
    }
    XrefLookup::Absent
}

fn lookup_classic_entry(bytes: &[u8], sub: &ClassicSubsection, delta: usize) -> XrefLookup {
    if sub.fixed_20 {
        let Some(pos) = delta.checked_mul(20).and_then(|d| sub.entries_start.checked_add(d)) else {
            return XrefLookup::NotType1;
        };
        let Some(entry) = bytes.get(pos..pos + 20) else {
            return XrefLookup::NotType1;
        };
        if entry[17] != b'n' {
            return XrefLookup::NotType1;
        }
        return read_ascii_uint(entry, 0)
            .and_then(|(off, _)| usize::try_from(off).ok())
            .map_or(XrefLookup::NotType1, XrefLookup::Found);
    }

    let mut pos = sub.entries_start;
    for idx in 0..=delta {
        let Some((next_pos, off, is_in_use)) = parse_classic_entry_line(bytes, pos) else {
            return XrefLookup::NotType1;
        };
        if idx == delta {
            return if is_in_use { XrefLookup::Found(off) } else { XrefLookup::NotType1 };
        }
        pos = next_pos;
    }
    XrefLookup::NotType1
}

fn extract_stream_payload<'a>(
    bytes: &'a [u8],
    dict: &Dict<'_>,
    data_start: usize,
    max_bytes: usize,
) -> Option<&'a [u8]> {
    // Mirror `hayro-syntax`'s `parse_proper` + `parse_fallback`: only trust `/Length` when it
    // lands directly before whitespace + `endstream`; otherwise scan to `endstream`.
    if let Some(len) = dict.get::<u32>(keys::LENGTH)
        && let Ok(len_usize) = usize::try_from(len)
        && let Some(end) = data_start.checked_add(len_usize)
        && end <= bytes.len()
    {
        let after = skip_ascii_ws(bytes, end);
        if bytes.get(after..after + b"endstream".len()) == Some(b"endstream") {
            return Some(&bytes[data_start..end]);
        }
    }

    let search_end = data_start.saturating_add(max_bytes.saturating_mul(4)).min(bytes.len());
    let tail = &bytes[data_start..search_end];
    let end_rel = memchr::memmem::find(tail, b"endstream")?;
    let mut trimmed = end_rel;
    while trimmed > 0 && (tail[trimmed - 1].is_ascii_whitespace() || tail[trimmed - 1] == 0) {
        trimmed -= 1;
    }
    Some(&tail[..trimmed])
}

/// Checks whether a `stream` keyword is preceded by `>>` (allowing whitespace, inline `% ...`
/// comments on the `>>` line, and arbitrarily long `% ...` comment blocks between `>>` and
/// `stream`, while ignoring `stream` inside `%` comments).
fn find_preceding_dict_end(bytes: &[u8], stream_kw: usize) -> Option<usize> {
    let mut pos = stream_kw;
    let mut crossed_eol = false;
    while pos > 0 && (bytes[pos - 1].is_ascii_whitespace() || bytes[pos - 1] == 0) {
        crossed_eol |= matches!(bytes[pos - 1], b'\n' | b'\r');
        pos -= 1;
    }
    if pos >= 2 && bytes.get(pos - 2..pos) == Some(b">>") {
        return Some(pos);
    }
    if !crossed_eol {
        return None;
    }

    while pos > 0 {
        let mut line_start = pos;
        while line_start > 0 && !matches!(bytes[line_start - 1], b'\n' | b'\r') {
            line_start -= 1;
        }
        let first_non_ws = skip_ascii_ws(bytes, line_start);
        if first_non_ws < pos && bytes[first_non_ws] != b'%' {
            let mut search_end = pos;
            while let Some(gt) = memchr::memmem::rfind(&bytes[line_start..search_end], b">>") {
                let cand = line_start + gt + 2;
                if skip_ws_and_comments(bytes, cand) == stream_kw {
                    return Some(cand);
                }
                search_end = line_start + gt;
            }
            break;
        }
        pos = line_start;
        while pos > 0 && (bytes[pos - 1].is_ascii_whitespace() || bytes[pos - 1] == 0) {
            pos -= 1;
        }
        if pos >= 2 && bytes.get(pos - 2..pos) == Some(b">>") {
            return Some(pos);
        }
    }
    None
}

fn find_preceding_stream_dict(bytes: &[u8], dict_end: usize) -> Option<Dict<'_>> {
    let lookback_start = dict_end.saturating_sub(MAX_STREAM_DICT_LOOKBACK);
    let prefix = &bytes[lookback_start..dict_end];

    let mut search_end = prefix.len();
    for _ in 0..16 {
        let Some(rel) = memchr::memmem::rfind(&prefix[..search_end], b"obj") else {
            break;
        };
        let after = rel + b"obj".len();
        let before_ok = rel == 0 || (is_pdf_delimiter(prefix[rel - 1]) && prefix[rel - 1] != b'/');
        let after_ok = after == prefix.len() || is_pdf_delimiter(prefix[after]);
        if before_ok && after_ok {
            let dict_start = skip_ws_and_comments(bytes, lookback_start + after);
            if bytes.get(dict_start..dict_start + 2) == Some(b"<<")
                && let Some(dict) = Dict::from_bytes(&bytes[dict_start..dict_end])
                && dict_start + dict.data().len() == dict_end
            {
                return Some(dict);
            }
        }
        search_end = rel;
    }

    let mut depth = 1usize;
    let mut pos = dict_end.checked_sub(2)?;
    while pos >= lookback_start + 2 && depth > 0 {
        if bytes.get(pos - 2..pos) == Some(b">>") {
            depth += 1;
            pos -= 2;
        } else if bytes.get(pos - 2..pos) == Some(b"<<") {
            depth -= 1;
            pos -= 2;
            if depth == 0
                && let Some(dict) = Dict::from_bytes(&bytes[pos..dict_end])
                && pos + dict.data().len() == dict_end
            {
                return Some(dict);
            }
        } else {
            pos -= 1;
        }
    }
    None
}

fn parse_last_startxref(raw_bytes: &[u8]) -> Option<usize> {
    let mut search_end = raw_bytes.len();
    for _ in 0..16 {
        let pos = memchr::memmem::rfind(&raw_bytes[..search_end], b"startxref")?;
        let after = pos + b"startxref".len();
        let before_ok =
            pos == 0 || (is_pdf_delimiter(raw_bytes[pos - 1]) && raw_bytes[pos - 1] != b'/');
        let after_ok = after == raw_bytes.len() || is_pdf_delimiter(raw_bytes[after]);
        if before_ok && after_ok {
            let num_start = skip_ws_and_comments(raw_bytes, after);
            if let Some((off, _)) = read_ascii_uint(raw_bytes, num_start)
                && let Ok(off_usize) = usize::try_from(off)
            {
                return Some(off_usize);
            }
        }
        search_end = pos;
    }
    None
}

fn parse_classic_xref_and_trailer(
    bytes: &[u8],
    after_xref: usize,
) -> Option<(Dict<'_>, Vec<ClassicSubsection>)> {
    let mut pos = skip_ws_and_comments(bytes, after_xref);
    let mut subsections = Vec::new();

    for _ in 0..=MAX_XREF_SUBSECTIONS {
        if bytes.get(pos..pos + 7) == Some(b"trailer")
            && bytes.get(pos + 7).is_none_or(|&b| is_pdf_delimiter(b))
        {
            let dict_pos = skip_ws_and_comments(bytes, pos + 7);
            return Some((Dict::from_bytes(bytes.get(dict_pos..)?)?, subsections));
        }

        let (first_val, after_first) = read_ascii_uint(bytes, pos)?;
        let first_obj = u32::try_from(first_val).ok()?;
        let (count_val, after_count) =
            read_ascii_uint(bytes, skip_ws_and_comments(bytes, after_first))?;
        let count = usize::try_from(count_val).ok()?;
        pos = skip_ws_and_comments(bytes, after_count);
        if count == 0 {
            continue;
        }

        let entries_start = pos;
        if let Some(fixed_end) = count.checked_mul(20).and_then(|n| pos.checked_add(n))
            && fixed_end <= bytes.len()
            && is_fixed_20_xref_entry(&bytes[pos..pos + 20])
            && is_fixed_20_xref_entry(&bytes[fixed_end - 20..fixed_end])
        {
            subsections.push(ClassicSubsection { first_obj, count, entries_start, fixed_20: true });
            pos = skip_ws_and_comments(bytes, fixed_end);
        } else {
            if count > MAX_CLASSIC_FALLBACK_ENTRIES {
                return None;
            }
            for _ in 0..count {
                let (next_pos, _, _) = parse_classic_entry_line(bytes, pos)?;
                pos = next_pos;
            }
            subsections.push(ClassicSubsection {
                first_obj,
                count,
                entries_start,
                fixed_20: false,
            });
            pos = skip_ws_and_comments(bytes, pos);
        }
    }
    None
}

const fn is_fixed_20_xref_entry(entry: &[u8]) -> bool {
    entry.len() == 20
        && entry[0].is_ascii_digit()
        && entry[9].is_ascii_digit()
        && entry[10] == b' '
        && entry[11].is_ascii_digit()
        && entry[15].is_ascii_digit()
        && entry[16] == b' '
        && matches!(entry[17], b'n' | b'f')
        && matches!(entry[18], b' ' | b'\r' | b'\n')
        && matches!(entry[19], b'\r' | b'\n')
}

fn parse_classic_entry_line(bytes: &[u8], start: usize) -> Option<(usize, usize, bool)> {
    let pos = skip_ws_and_comments(bytes, start);
    let (off_u64, after_off) = read_ascii_uint(bytes, pos)?;
    let off = usize::try_from(off_u64).ok()?;
    let (_, after_gen) = read_ascii_uint(bytes, skip_ws_and_comments(bytes, after_off))?;
    let flag_pos = skip_ws_and_comments(bytes, after_gen);
    let is_in_use = match bytes.get(flag_pos).copied()? {
        b'n' => true,
        b'f' => false,
        _ => return None,
    };
    Some((flag_pos + 1, off, is_in_use))
}

fn read_be_uint(slice: &[u8]) -> u64 {
    let mut val = 0_u64;
    for &b in slice {
        val = (val << 8) | u64::from(b);
    }
    val
}

fn has_non_null_key(dict: &Dict<'_>, key: &[u8]) -> bool {
    dict.contains_key(key) && !matches!(dict.get::<Object<'_>>(key), Some(Object::Null(_)))
}

fn parse_usize_number(dict: &Dict<'_>, key: &[u8]) -> Option<usize> {
    usize::try_from(dict.get::<Number>(key)?.as_i64()).ok()
}

fn is_objstm_dict(dict: &Dict<'_>) -> bool {
    dict.get::<Name<'_>>(keys::TYPE).as_deref() == Some(keys::OBJ_STM)
        || (has_non_null_key(dict, keys::N) && has_non_null_key(dict, keys::FIRST))
}

fn is_xref_dict(dict: &Dict<'_>) -> bool {
    dict.get::<Name<'_>>(keys::TYPE).as_deref() == Some(keys::XREF)
        || (has_non_null_key(dict, keys::W) && has_non_null_key(dict, keys::SIZE))
}

fn skip_stream_eol(bytes: &[u8], mut pos: usize) -> Option<usize> {
    while matches!(bytes.get(pos), Some(b' ' | b'\t')) {
        pos += 1;
    }
    if bytes.get(pos..pos + 2) == Some(b"\r\n") {
        Some(pos + 2)
    } else if matches!(bytes.get(pos), Some(b'\n' | b'\r')) {
        Some(pos + 1)
    } else {
        None
    }
}

fn read_ascii_uint(bytes: &[u8], start: usize) -> Option<(u64, usize)> {
    let mut pos = start;
    while pos < bytes.len() && bytes[pos].is_ascii_digit() {
        pos += 1;
    }
    if pos == start {
        return None;
    }
    let val = std::str::from_utf8(&bytes[start..pos]).ok()?.parse::<u64>().ok()?;
    Some((val, pos))
}

const fn skip_ascii_ws(bytes: &[u8], mut pos: usize) -> usize {
    while pos < bytes.len() && (bytes[pos].is_ascii_whitespace() || bytes[pos] == 0) {
        pos += 1;
    }
    pos
}

pub(super) const fn skip_ws_and_comments(bytes: &[u8], mut pos: usize) -> usize {
    while pos < bytes.len() {
        let b = bytes[pos];
        if b.is_ascii_whitespace() || b == 0 {
            pos += 1;
        } else if b == b'%' {
            while pos < bytes.len() && bytes[pos] != b'\n' && bytes[pos] != b'\r' {
                pos += 1;
            }
        } else {
            break;
        }
    }
    pos
}

pub(super) const fn is_pdf_delimiter(b: u8) -> bool {
    b == 0
        || b.is_ascii_whitespace()
        || matches!(b, b'(' | b')' | b'<' | b'>' | b'[' | b']' | b'{' | b'}' | b'/' | b'%')
}
