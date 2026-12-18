use std::{borrow::Cow, io::Read};

use flate2::read::{DeflateDecoder, ZlibDecoder};
use hayro_syntax::object::{Dict, Name, Object, Stream, dict::keys};

const MAX_FILTER_CHAIN_LEN: usize = 2;
const MAX_FILTER_ARRAY_SCAN: usize = 4;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum PdfFilter {
    Crypt,
    AsciiHex,
    Ascii85,
    Flate,
    RunLength,
    Lzw,
    Unsupported,
}

impl PdfFilter {
    fn from_name(name: &Name<'_>) -> Self {
        match name.as_ref() {
            keys::CRYPT => Self::Crypt,
            keys::ASCII_HEX_DECODE | keys::ASCII_HEX_DECODE_ABBREVIATION => Self::AsciiHex,
            keys::ASCII85_DECODE | keys::ASCII85_DECODE_ABBREVIATION => Self::Ascii85,
            keys::FLATE_DECODE | keys::FLATE_DECODE_ABBREVIATION => Self::Flate,
            keys::RUN_LENGTH_DECODE | keys::RUN_LENGTH_DECODE_ABBREVIATION => Self::RunLength,
            keys::LZW_DECODE | keys::LZW_DECODE_ABBREVIATION => Self::Lzw,
            _ => Self::Unsupported,
        }
    }

    pub(super) const fn is_amplifying(self) -> bool {
        matches!(self, Self::Flate | Self::RunLength | Self::Lzw)
    }
}

enum FilterLookup<'a> {
    Found(Object<'a>),
    Absent,
    Invalid,
}

/// Strictly bounded stream decoder replacing `hayro-syntax`'s unbounded `Stream::decoded_data()`.
///
/// Uses `stream.raw_data()` (preserving decryption) and enforces a hard `max_bytes` cap during
/// inflation so crafted high-ratio zip bombs cannot trigger OOM.
pub(super) fn decode_stream_bounded<'a>(
    stream: &Stream<'a>,
    max_bytes: usize,
) -> Option<Cow<'a, [u8]>> {
    if max_bytes == 0 {
        return None;
    }
    let dict = stream.dict();
    let filters_and_params = parse_filters_and_params(dict, true)?;
    let raw = stream.raw_data();
    if filters_and_params.is_empty() {
        return Some(cap_cow(raw, max_bytes));
    }
    decode_raw_with_filters(&raw, &filters_and_params, max_bytes).map(Cow::Owned)
}

/// Parses `/Filter` (or inline `/F`) and `/DecodeParms` (or `/DP`) strictly, treating
/// `Object::Null(_)` as omitted per ISO 32000-1 §7.3.7 and rejecting non-`Name` or unresolved
/// indirect elements inside `/Filter` arrays.
pub(super) fn parse_filters_and_params<'a>(
    dict: &Dict<'a>,
    strict_structural: bool,
) -> Option<Vec<(PdfFilter, Dict<'a>)>> {
    if strict_structural
        && matches!(dict.get::<Object<'_>>(keys::F), Some(Object::String(_) | Object::Dict(_)))
    {
        return None;
    }

    let mut out = Vec::new();
    match resolve_filter_object(dict, strict_structural) {
        FilterLookup::Absent => {}
        FilterLookup::Found(Object::Name(name)) => {
            let params = resolve_decode_parms(dict, strict_structural, false)?
                .into_iter()
                .next()
                .unwrap_or_default();
            out.push((PdfFilter::from_name(&name), params));
        }
        FilterLookup::Found(Object::Array(arr)) => {
            let raw_count = arr.raw_iter().take(MAX_FILTER_ARRAY_SCAN + 1).count();
            if raw_count > MAX_FILTER_ARRAY_SCAN {
                return None;
            }
            for obj in arr.iter::<Object<'_>>() {
                let Object::Name(name) = obj else {
                    return None;
                };
                out.push((PdfFilter::from_name(&name), Dict::empty()));
            }
            if out.len() != raw_count {
                return None;
            }
            let param_list = resolve_decode_parms(dict, strict_structural, true)?;
            for (slot, params) in out.iter_mut().zip(param_list) {
                slot.1 = params;
            }
        }
        FilterLookup::Invalid | FilterLookup::Found(_) => return None,
    }

    if out.first().is_some_and(|(f, _)| *f == PdfFilter::Crypt) {
        out.remove(0);
    }
    Some(out)
}

fn resolve_filter_object<'a>(dict: &Dict<'a>, strict_structural: bool) -> FilterLookup<'a> {
    for key in [keys::F, keys::FILTER] {
        match dict.get::<Object<'a>>(key) {
            Some(Object::Null(_)) => {}
            Some(Object::String(_) | Object::Dict(_)) if key == keys::F => {}
            Some(obj) => return FilterLookup::Found(obj),
            None if dict.contains_key(key)
                && (strict_structural || dict.get_ref(key).is_none()) =>
            {
                return FilterLookup::Invalid;
            }
            None => {}
        }
    }
    FilterLookup::Absent
}

fn resolve_decode_parms<'a>(
    dict: &Dict<'a>,
    strict_structural: bool,
    allow_array: bool,
) -> Option<Vec<Dict<'a>>> {
    for key in [keys::DP, keys::DECODE_PARMS] {
        match dict.get::<Object<'a>>(key) {
            Some(Object::Dict(d)) => return Some(vec![d]),
            Some(Object::Array(arr)) if allow_array => {
                let raw_count = arr.raw_iter().take(MAX_FILTER_ARRAY_SCAN + 1).count();
                if raw_count > MAX_FILTER_ARRAY_SCAN {
                    return None;
                }
                let mut params = Vec::with_capacity(raw_count);
                for item in arr.iter::<Object<'a>>() {
                    match item {
                        Object::Dict(d) => params.push(d),
                        Object::Null(_) => params.push(Dict::empty()),
                        _ => return None,
                    }
                }
                if params.len() != raw_count && strict_structural {
                    return None;
                }
                return Some(params);
            }
            Some(Object::Null(_)) => {}
            Some(_) => return None,
            None if dict.contains_key(key)
                && (strict_structural || dict.get_ref(key).is_none()) =>
            {
                return None;
            }
            None => {}
        }
    }
    Some(Vec::new())
}

/// Shared bounded stream decode pipeline used by both [`decode_stream_bounded`] and structural
/// pre-flight validation.
pub(super) fn decode_raw_with_filters(
    raw: &[u8],
    filters_and_params: &[(PdfFilter, Dict<'_>)],
    max_bytes: usize,
) -> Option<Vec<u8>> {
    if !validate_decode_chain(filters_and_params) {
        return None;
    }
    if filters_and_params.is_empty() {
        return (raw.len() <= max_bytes).then(|| raw.to_vec());
    }
    if raw.len() > max_bytes.saturating_mul(4) {
        return None;
    }

    let mut current = raw.to_vec();
    for (filter, params) in filters_and_params {
        current = match filter {
            PdfFilter::AsciiHex => decode_ascii_hex_bounded(&current, max_bytes)?,
            PdfFilter::Ascii85 => decode_ascii85_bounded(&current, max_bytes)?,
            PdfFilter::RunLength => decode_run_length_bounded(&current, max_bytes)?,
            PdfFilter::Flate => decode_flate_bounded(&current, params, max_bytes)?,
            PdfFilter::Crypt | PdfFilter::Lzw | PdfFilter::Unsupported => return None,
        };
    }
    Some(current)
}

fn validate_decode_chain(chain: &[(PdfFilter, Dict<'_>)]) -> bool {
    if chain.len() > MAX_FILTER_CHAIN_LEN {
        return false;
    }
    let mut seen_amplifying = false;
    for (filter, _) in chain {
        match filter {
            PdfFilter::Crypt | PdfFilter::Lzw | PdfFilter::Unsupported => return false,
            PdfFilter::Flate | PdfFilter::RunLength => {
                if seen_amplifying {
                    return false;
                }
                seen_amplifying = true;
            }
            PdfFilter::AsciiHex | PdfFilter::Ascii85 => {
                if seen_amplifying {
                    return false;
                }
            }
        }
    }
    true
}

fn cap_cow(data: Cow<'_, [u8]>, max_bytes: usize) -> Cow<'_, [u8]> {
    match data {
        Cow::Borrowed(slice) => Cow::Borrowed(&slice[..slice.len().min(max_bytes)]),
        Cow::Owned(mut vec) => {
            vec.truncate(max_bytes);
            Cow::Owned(vec)
        }
    }
}

fn decode_flate_bounded(raw: &[u8], params: &Dict<'_>, max_bytes: usize) -> Option<Vec<u8>> {
    let trimmed = raw.strip_suffix(b"\r\n").or_else(|| raw.strip_suffix(b"\n")).unwrap_or(raw);
    let limit = u64::try_from(max_bytes).unwrap_or(u64::MAX).saturating_add(1);

    let mut out = Vec::new();
    let zlib_ok = ZlibDecoder::new(trimmed).take(limit).read_to_end(&mut out).is_ok();
    if out.len() > max_bytes {
        return None;
    }
    if !zlib_ok && out.is_empty() {
        let deflate_ok = DeflateDecoder::new(trimmed).take(limit).read_to_end(&mut out).is_ok();
        if out.len() > max_bytes || (!deflate_ok && out.is_empty()) {
            return None;
        }
    }
    apply_predictor(out, params, max_bytes)
}

fn validate_predictor_params(params: &Dict<'_>, max_bytes: usize) -> Option<(i32, usize, usize)> {
    let predictor = params.get::<i32>(keys::PREDICTOR).unwrap_or(1);
    if predictor <= 1 {
        return Some((1, 1, 0));
    }
    if predictor != 2 && !(10..=15).contains(&predictor) {
        return None;
    }

    let colors = usize::try_from(params.get::<i32>(keys::COLORS).unwrap_or(1)).ok()?;
    let bpc = usize::try_from(params.get::<i32>(keys::BITS_PER_COMPONENT).unwrap_or(8)).ok()?;
    let columns = usize::try_from(params.get::<i32>(keys::COLUMNS).unwrap_or(1)).ok()?;
    if !(1..=64).contains(&colors)
        || !matches!(bpc, 1 | 2 | 4 | 8 | 16)
        || (predictor == 2 && bpc != 8)
        || columns == 0
        || columns > max_bytes
    {
        return None;
    }
    let bpp = colors.checked_mul(bpc)?.div_ceil(8).max(1);
    let row_bytes = columns.checked_mul(colors)?.checked_mul(bpc)?.div_ceil(8);
    if row_bytes == 0 || row_bytes > max_bytes {
        return None;
    }
    Some((predictor, bpp, row_bytes))
}

fn apply_predictor(mut data: Vec<u8>, params: &Dict<'_>, max_bytes: usize) -> Option<Vec<u8>> {
    let (predictor, bpp, row_bytes) = validate_predictor_params(params, max_bytes)?;
    if predictor <= 1 {
        return Some(data);
    }
    if predictor == 2 {
        for row in data.chunks_mut(row_bytes) {
            for idx in bpp..row.len() {
                row[idx] = row[idx].wrapping_add(row[idx - bpp]);
            }
        }
        return Some(data);
    }
    unfilter_png_rows(&data, row_bytes, bpp, max_bytes)
}

fn unfilter_png_rows(
    data: &[u8],
    row_bytes: usize,
    bpp: usize,
    max_bytes: usize,
) -> Option<Vec<u8>> {
    let stride = row_bytes.checked_add(1)?;
    let alloc_row = row_bytes.min(data.len());
    let mut out = Vec::with_capacity(data.len().min(max_bytes));
    let mut prev = vec![0_u8; alloc_row];
    let mut cur = vec![0_u8; alloc_row];

    for chunk in data.chunks(stride) {
        let Some((&filter_type, src)) = chunk.split_first() else {
            break;
        };
        if src.is_empty() {
            break;
        }
        let len = src.len();
        match filter_type {
            0 => cur[..len].copy_from_slice(src),
            1 => {
                for i in 0..len {
                    let left = if i >= bpp { cur[i - bpp] } else { 0 };
                    cur[i] = src[i].wrapping_add(left);
                }
            }
            2 => {
                for ((dst, &s), &p) in cur[..len].iter_mut().zip(src).zip(&prev[..len]) {
                    *dst = s.wrapping_add(p);
                }
            }
            3 => {
                for i in 0..len {
                    let left = if i >= bpp { cur[i - bpp] } else { 0 };
                    cur[i] = src[i].wrapping_add(left.midpoint(prev[i]));
                }
            }
            4 => {
                for i in 0..len {
                    let left = if i >= bpp { cur[i - bpp] } else { 0 };
                    let up_left = if i >= bpp { prev[i - bpp] } else { 0 };
                    cur[i] = src[i].wrapping_add(paeth_predictor(left, prev[i], up_left));
                }
            }
            _ => return None,
        }
        if out.len().saturating_add(len) > max_bytes {
            return None;
        }
        out.extend_from_slice(&cur[..len]);
        prev[..len].copy_from_slice(&cur[..len]);
    }

    Some(out)
}

fn paeth_predictor(left: u8, up: u8, up_left: u8) -> u8 {
    let left_i = i16::from(left);
    let up_i = i16::from(up);
    let diag_i = i16::from(up_left);
    let pred = left_i + up_i - diag_i;
    let dist_left = (pred - left_i).abs();
    let dist_up = (pred - up_i).abs();
    let dist_diag = (pred - diag_i).abs();
    if dist_left <= dist_up && dist_left <= dist_diag {
        left
    } else if dist_up <= dist_diag {
        up
    } else {
        up_left
    }
}

fn decode_ascii_hex_bounded(raw: &[u8], max_bytes: usize) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity((raw.len() / 2).min(max_bytes));
    let mut high: Option<u8> = None;

    for &b in raw {
        if b == b'>' {
            break;
        }
        if b.is_ascii_whitespace() || b == 0 {
            continue;
        }
        let nibble = match b {
            b'0'..=b'9' => b - b'0',
            b'a'..=b'f' => b - b'a' + 10,
            b'A'..=b'F' => b - b'A' + 10,
            _ => return None,
        };
        if let Some(hi) = high.take() {
            if out.len() >= max_bytes {
                return None;
            }
            out.push((hi << 4) | nibble);
        } else {
            high = Some(nibble);
        }
    }
    if let Some(hi) = high {
        if out.len() >= max_bytes {
            return None;
        }
        out.push(hi << 4);
    }
    Some(out)
}

fn decode_ascii85_bounded(raw: &[u8], max_bytes: usize) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(raw.len().min(max_bytes));
    let mut group = [0_u8; 5];
    let mut count = 0usize;
    for &b in raw {
        if b.is_ascii_whitespace() || b == 0 {
            continue;
        }
        if b == b'~' {
            break;
        }
        if b == b'z' {
            if count != 0 || out.len().saturating_add(4) > max_bytes {
                return None;
            }
            out.extend_from_slice(&[0, 0, 0, 0]);
            continue;
        }
        if !(b'!'..=b'u').contains(&b) {
            return None;
        }
        group[count] = b - b'!';
        count += 1;
        if count == 5 {
            let val = decode_ascii85_tuple(group)?;
            if out.len().saturating_add(4) > max_bytes {
                return None;
            }
            out.extend_from_slice(&val.to_be_bytes());
            count = 0;
        }
    }

    if count == 1 {
        return None;
    }
    if count > 1 {
        for slot in &mut group[count..] {
            *slot = 84;
        }
        let val = decode_ascii85_tuple(group)?;
        let emit = count - 1;
        if out.len().saturating_add(emit) > max_bytes {
            return None;
        }
        out.extend_from_slice(&val.to_be_bytes()[..emit]);
    }
    Some(out)
}

fn decode_ascii85_tuple(group: [u8; 5]) -> Option<u32> {
    let mut acc = 0_u64;
    for digit in group {
        acc = acc * 85 + u64::from(digit);
    }
    u32::try_from(acc).ok()
}

fn decode_run_length_bounded(raw: &[u8], max_bytes: usize) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut pos = 0usize;

    while pos < raw.len() {
        let control = raw[pos];
        pos += 1;
        match control {
            128 => break,
            0..=127 => {
                let count = usize::from(control) + 1;
                if pos + count > raw.len() || out.len().saturating_add(count) > max_bytes {
                    return None;
                }
                out.extend_from_slice(&raw[pos..pos + count]);
                pos += count;
            }
            129..=255 => {
                let byte = *raw.get(pos)?;
                pos += 1;
                let count = 257_usize - usize::from(control);
                if out.len().saturating_add(count) > max_bytes {
                    return None;
                }
                out.resize(out.len() + count, byte);
            }
        }
    }

    Some(out)
}
