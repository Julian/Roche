use std::{io::SeekFrom, ops::Bound};

use axum::{
    body::Body,
    http::{HeaderMap, HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use axum_extra::TypedHeader;
use headers::{AcceptRanges, ContentRange, Header as _, Range};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio_util::io::ReaderStream;

use crate::service::{AppError, RocheService};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ByteRangeParse {
    IgnoreUnit,
    Satisfiable { start: u64, end: u64 },
    Unsatisfiable,
}

const MEDIA_CONTENT_SECURITY_POLICY: &str = "default-src 'none'; img-src 'self'; media-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'self'; base-uri 'none'; form-action 'none'";
const PDF_MEDIA_CONTENT_SECURITY_POLICY: &str = "default-src 'none'; object-src 'self' blob:; frame-src 'self' blob:; img-src 'self' data: blob:; style-src 'unsafe-inline'; frame-ancestors 'self'; base-uri 'none'; form-action 'none'";

#[must_use]
const fn media_csp_for_content_type(content_type: &str) -> &'static str {
    if content_type.eq_ignore_ascii_case("application/pdf") {
        PDF_MEDIA_CONTENT_SECURITY_POLICY
    } else {
        MEDIA_CONTENT_SECURITY_POLICY
    }
}

pub async fn serve_media_stream(
    service: &RocheService,
    id: &str,
    headers: &HeaderMap,
) -> Result<Response, AppError> {
    let stream = service.media().open_stream(id).await?;
    let disposition = format!("inline; filename=\"{}\"", stream.filename);

    if let Some(range_val) = headers.get(header::RANGE) {
        let parsed = range_val
            .to_str()
            .ok()
            .map_or(ByteRangeParse::Unsatisfiable, |s| parse_byte_range(s, stream.total_len));
        match parsed {
            ByteRangeParse::IgnoreUnit => {}
            ByteRangeParse::Unsatisfiable => {
                return Ok((
                    StatusCode::RANGE_NOT_SATISFIABLE,
                    TypedHeader(AcceptRanges::bytes()),
                    TypedHeader(ContentRange::unsatisfied_bytes(stream.total_len)),
                    [(header::X_CONTENT_TYPE_OPTIONS, "nosniff")],
                    Body::empty(),
                )
                    .into_response());
            }
            ByteRangeParse::Satisfiable { start, end } => {
                let len = end - start + 1;
                let content_range = ContentRange::bytes(start..=end, stream.total_len)
                    .map_err(|_| AppError::Internal(anyhow::anyhow!("invalid byte range")))?;
                let mut file = stream.file;
                file.seek(SeekFrom::Start(start))
                    .await
                    .map_err(|e| AppError::Internal(e.into()))?;
                let body = Body::from_stream(ReaderStream::new(file.take(len)));

                return Ok((
                    StatusCode::PARTIAL_CONTENT,
                    TypedHeader(AcceptRanges::bytes()),
                    TypedHeader(content_range),
                    [
                        (header::CONTENT_TYPE, stream.content_type.to_string()),
                        (header::CONTENT_LENGTH, len.to_string()),
                        (header::CONTENT_DISPOSITION, disposition),
                        (header::CACHE_CONTROL, "private, max-age=86400".to_string()),
                        (header::X_CONTENT_TYPE_OPTIONS, "nosniff".to_string()),
                        (header::REFERRER_POLICY, "no-referrer".to_string()),
                        (
                            header::CONTENT_SECURITY_POLICY,
                            media_csp_for_content_type(stream.content_type).to_string(),
                        ),
                    ],
                    body,
                )
                    .into_response());
            }
        }
    }

    let csp = media_csp_for_content_type(stream.content_type).to_string();
    let body = Body::from_stream(ReaderStream::new(stream.file));
    Ok((
        StatusCode::OK,
        TypedHeader(AcceptRanges::bytes()),
        [
            (header::CONTENT_TYPE, stream.content_type.to_string()),
            (header::CONTENT_LENGTH, stream.total_len.to_string()),
            (header::CONTENT_DISPOSITION, disposition),
            (header::CACHE_CONTROL, "private, max-age=86400".to_string()),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff".to_string()),
            (header::REFERRER_POLICY, "no-referrer".to_string()),
            (header::CONTENT_SECURITY_POLICY, csp),
        ],
        body,
    )
        .into_response())
}

#[must_use]
pub fn parse_byte_range(range_header: &str, total_len: u64) -> ByteRangeParse {
    let trimmed = range_header.trim();
    let Some(spec) = trimmed
        .get(..6)
        .filter(|prefix| prefix.eq_ignore_ascii_case("bytes="))
        .and_then(|_| trimmed.get(6..))
    else {
        return ByteRangeParse::IgnoreUnit;
    };

    let spec = spec.trim();
    if total_len == 0 || spec.contains(',') {
        return ByteRangeParse::Unsatisfiable;
    }

    let normalized = format!("bytes={spec}");
    let Ok(header_val) = HeaderValue::from_str(&normalized) else {
        return ByteRangeParse::Unsatisfiable;
    };
    let Ok(range) = Range::decode(&mut std::iter::once(&header_val)) else {
        return ByteRangeParse::Unsatisfiable;
    };

    let bounds = match range.satisfiable_ranges(total_len).next() {
        Some(bounds) => bounds,
        None if spec.starts_with('-') => {
            // `headers::Range::satisfiable_ranges` drops suffix ranges longer than `total_len`,
            // whereas RFC 9110 §14.1.2 clamps any non-zero suffix larger than the representation
            // to the full entity (`0..=total_len - 1`).
            match range.satisfiable_ranges(u64::MAX).next() {
                Some((Bound::Included(start), Bound::Unbounded)) if start < u64::MAX => {
                    (Bound::Included(0), Bound::Unbounded)
                }
                _ => return ByteRangeParse::Unsatisfiable,
            }
        }
        None => return ByteRangeParse::Unsatisfiable,
    };

    match bounds {
        (Bound::Included(start), Bound::Included(end)) if start < total_len && start <= end => {
            ByteRangeParse::Satisfiable { start, end: end.min(total_len - 1) }
        }
        (Bound::Included(start), Bound::Unbounded) if start < total_len => {
            ByteRangeParse::Satisfiable { start, end: total_len - 1 }
        }
        _ => ByteRangeParse::Unsatisfiable,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_byte_range_edge_cases() {
        assert_eq!(
            parse_byte_range("BYTES=0-3", 16),
            ByteRangeParse::Satisfiable { start: 0, end: 3 }
        );
        assert_eq!(
            parse_byte_range("bytes=-999", 16),
            ByteRangeParse::Satisfiable { start: 0, end: 15 }
        );
        assert_eq!(parse_byte_range("bytes=-0", 16), ByteRangeParse::Unsatisfiable);
        assert_eq!(parse_byte_range("bytes=-", 16), ByteRangeParse::Unsatisfiable);
        assert_eq!(parse_byte_range("bytes=0-0", 0), ByteRangeParse::Unsatisfiable);
        assert_eq!(parse_byte_range("bytes=0-1, 3-4", 16), ByteRangeParse::Unsatisfiable);
        assert_eq!(parse_byte_range("items=0-5", 16), ByteRangeParse::IgnoreUnit);
        assert_eq!(
            parse_byte_range("bytes=0-0", 1),
            ByteRangeParse::Satisfiable { start: 0, end: 0 }
        );
        assert_eq!(parse_byte_range("bytes=10-", 10), ByteRangeParse::Unsatisfiable);
        assert_eq!(parse_byte_range("bytes=5-2", 10), ByteRangeParse::Unsatisfiable);
        assert_eq!(
            parse_byte_range("bytes=0-18446744073709551615", 10),
            ByteRangeParse::Satisfiable { start: 0, end: 9 }
        );
        assert_eq!(
            parse_byte_range("bytes=-18446744073709551615", 10),
            ByteRangeParse::Satisfiable { start: 0, end: 9 }
        );
    }
}
