//! Transparent zstd compression codec and SQL helpers for `entry_content` HTML storage.
//!
//! `entry_content` stores short, whitespace-only, or incompressible bodies in `content_html TEXT`
//! and compressible non-blank bodies in `content_html_zstd BLOB`, while recording the exact
//! uncompressed UTF-8 byte length in `content_html_bytes INTEGER` for O(1) SQL length checks
//! without reading overflow pages or decompressing.

use std::io::Read as _;

use sqlx::error::BoxDynError;
use sqlx::sqlite::{SqliteTypeInfo, SqliteValueRef};
use sqlx::{Decode, Sqlite, SqliteConnection, Type, TypeInfo as _, ValueRef as _};

use super::ContentType;

/// Minimum UTF-8 byte length before attempting zstd compression on `entry_content` HTML.
pub const CONTENT_HTML_ZSTD_MIN_BYTES: usize = 96;

/// Zstd compression level for `entry_content.content_html_zstd` (fast writes, ~2.5-3x ratio).
const CONTENT_HTML_ZSTD_LEVEL: i32 = 3;

/// Defensive cap on decompressed `entry_content` HTML size (16 MiB) to guard against corrupt blobs.
const MAX_DECOMPRESSED_CONTENT_HTML_BYTES: u64 = 16 * 1024 * 1024;

/// SQL expression returning the stored content column (`BLOB` if compressed, `TEXT` if plain, or
/// `NULL`) for decoding via [`DecodedContentHtml`].
pub const CONTENT_HTML_VALUE_SQL: &str = "COALESCE(ec.content_html_zstd, ec.content_html)";

/// SQL expression returning the uncompressed UTF-8 byte length of `entry_content` HTML in O(1) for
/// Rust-written rows while remaining compatible with raw-SQL `content_html` inserts.
pub const CONTENT_HTML_BYTES_SQL: &str =
    "COALESCE(NULLIF(ec.content_html_bytes, 0), OCTET_LENGTH(ec.content_html), 0)";

/// Encoded representation of `entry_content` HTML ready to bind to
/// `(content_html, content_html_zstd, content_html_bytes)`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EncodedContentHtml {
    pub plain: Option<String>,
    pub zstd: Option<Vec<u8>>,
    pub byte_len: i64,
}

/// Encodes `html` for storage in `entry_content`: compresses bodies whose trimmed UTF-8 length is
/// `>= 96` bytes with zstd when compression actually shrinks the payload, otherwise stores inline
/// UTF-8 in `content_html`.
///
/// Records the trimmed UTF-8 byte length in `content_html_bytes` so O(1) SQL length checks (both
/// feed-poll richness comparison and list-view/sync caps) match `str::trim().len()` without
/// decompressing, and whitespace-only bodies are never placed in `content_html_zstd`.
#[must_use]
pub fn encode_content_html(html: Option<&str>) -> EncodedContentHtml {
    let Some(raw) = html else {
        return EncodedContentHtml { plain: None, zstd: None, byte_len: 0 };
    };
    if raw.is_empty() {
        return EncodedContentHtml { plain: Some(String::new()), zstd: None, byte_len: 0 };
    }
    let trimmed_len = raw.trim().len();
    let byte_len = i64::try_from(trimmed_len).unwrap_or(i64::MAX);
    if trimmed_len >= CONTENT_HTML_ZSTD_MIN_BYTES
        && let Ok(compressed) = zstd::bulk::compress(raw.as_bytes(), CONTENT_HTML_ZSTD_LEVEL)
        && compressed.len() < raw.len()
    {
        return EncodedContentHtml { plain: None, zstd: Some(compressed), byte_len };
    }
    EncodedContentHtml { plain: Some(raw.to_owned()), zstd: None, byte_len }
}

/// Decompresses a zstd-encoded `entry_content.content_html_zstd` blob into UTF-8 HTML with a
/// bounded output cap.
///
/// Fast-paths standard `zstd::bulk::compress` frames that embed exact content size in the frame
/// header (allocating only the exact output buffer instead of a ~128 KiB streaming `ZSTD_DStream`).
pub fn decompress_content_html(zstd_bytes: &[u8]) -> Result<String, BoxDynError> {
    if let Ok(Some(expected_len)) = zstd::zstd_safe::get_frame_content_size(zstd_bytes) {
        if expected_len > MAX_DECOMPRESSED_CONTENT_HTML_BYTES {
            return Err(format!(
                "decompressed entry_content HTML exceeded {MAX_DECOMPRESSED_CONTENT_HTML_BYTES} byte cap"
            )
            .into());
        }
        if let Ok(cap) = usize::try_from(expected_len) {
            let out = zstd::bulk::decompress(zstd_bytes, cap)?;
            return Ok(String::from_utf8(out)?);
        }
    }

    let decoder = zstd::stream::read::Decoder::new(zstd_bytes)?;
    let mut out = Vec::new();
    let mut limited = decoder.take(MAX_DECOMPRESSED_CONTENT_HTML_BYTES + 1);
    limited.read_to_end(&mut out)?;
    if (out.len() as u64) > MAX_DECOMPRESSED_CONTENT_HTML_BYTES {
        return Err(format!(
            "decompressed entry_content HTML exceeded {MAX_DECOMPRESSED_CONTENT_HTML_BYTES} byte cap"
        )
        .into());
    }
    Ok(String::from_utf8(out)?)
}

/// `SQLx` wrapper that transparently decodes `COALESCE(ec.content_html_zstd, ec.content_html)`
/// whether SQLite returns `BLOB` (zstd-compressed), `TEXT` (plain UTF-8), or `NULL`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct DecodedContentHtml(pub Option<String>);

impl Type<Sqlite> for DecodedContentHtml {
    fn type_info() -> SqliteTypeInfo {
        <String as Type<Sqlite>>::type_info()
    }

    fn compatible(ty: &SqliteTypeInfo) -> bool {
        matches!(ty.name(), "TEXT" | "BLOB" | "NULL")
    }
}

impl<'r> Decode<'r, Sqlite> for DecodedContentHtml {
    fn decode(value: SqliteValueRef<'r>) -> Result<Self, BoxDynError> {
        if value.is_null() {
            return Ok(Self(None));
        }
        let type_name = value.type_info().name().to_owned();
        if type_name == "BLOB" {
            let blob = <Vec<u8> as Decode<'r, Sqlite>>::decode(value)?;
            return decompress_content_html(&blob).map(|s| Self(Some(s)));
        }
        let text = <String as Decode<'r, Sqlite>>::decode(value)?;
        Ok(Self(Some(text)))
    }
}

impl From<DecodedContentHtml> for Option<String> {
    fn from(value: DecodedContentHtml) -> Self {
        value.0
    }
}

/// Reads and decodes `entry_content` HTML for a single entry.
pub async fn select_entry_content_html_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
) -> std::result::Result<Option<String>, sqlx::Error> {
    let row: Option<(DecodedContentHtml,)> = sqlx::query_as(
        "SELECT COALESCE(content_html_zstd, content_html) FROM entry_content WHERE entry_id = ?",
    )
    .bind(entry_id)
    .fetch_optional(&mut *tx)
    .await?;
    Ok(row.and_then(|(d,)| d.0))
}

/// Reads and decodes `(content_html, content_type)` for a single entry.
pub async fn select_entry_content_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
) -> std::result::Result<Option<(Option<String>, ContentType)>, sqlx::Error> {
    let row: Option<(DecodedContentHtml, ContentType)> = sqlx::query_as(
        "SELECT COALESCE(content_html_zstd, content_html), content_type
         FROM entry_content
         WHERE entry_id = ?",
    )
    .bind(entry_id)
    .fetch_optional(&mut *tx)
    .await?;
    Ok(row.map(|(html, ct)| (html.0, ct)))
}

/// Inserts a fresh `entry_content` row, compressing HTML when beneficial.
pub async fn insert_encoded_entry_content_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: Option<&str>,
    content_type: ContentType,
) -> std::result::Result<(), sqlx::Error> {
    let enc = encode_content_html(content_html);
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_html_zstd, content_html_bytes, content_type)
         VALUES (?, ?, ?, ?, ?)",
    )
    .bind(entry_id)
    .bind(enc.plain)
    .bind(enc.zstd)
    .bind(enc.byte_len)
    .bind(content_type)
    .execute(&mut *tx)
    .await?;
    Ok(())
}

/// Upserts `entry_content`, overwriting both HTML and `content_type`.
pub async fn upsert_encoded_entry_content_overwrite_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: Option<&str>,
    content_type: ContentType,
) -> std::result::Result<(), sqlx::Error> {
    let enc = encode_content_html(content_html);
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_html_zstd, content_html_bytes, content_type)
         VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(entry_id) DO UPDATE SET
             content_html = excluded.content_html,
             content_html_zstd = excluded.content_html_zstd,
             content_html_bytes = excluded.content_html_bytes,
             content_type = excluded.content_type",
    )
    .bind(entry_id)
    .bind(enc.plain)
    .bind(enc.zstd)
    .bind(enc.byte_len)
    .bind(content_type)
    .execute(&mut *tx)
    .await?;
    Ok(())
}

/// Upserts `entry_content`, overwriting only HTML when `entry_id` already exists (preserving
/// existing `content_type`).
pub async fn upsert_encoded_entry_content_html_only_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: Option<&str>,
    content_type_on_insert: ContentType,
) -> std::result::Result<(), sqlx::Error> {
    let enc = encode_content_html(content_html);
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_html_zstd, content_html_bytes, content_type)
         VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(entry_id) DO UPDATE SET
             content_html = excluded.content_html,
             content_html_zstd = excluded.content_html_zstd,
             content_html_bytes = excluded.content_html_bytes",
    )
    .bind(entry_id)
    .bind(enc.plain)
    .bind(enc.zstd)
    .bind(enc.byte_len)
    .bind(content_type_on_insert)
    .execute(&mut *tx)
    .await?;
    Ok(())
}

/// Upserts `entry_content`, keeping any existing non-empty HTML and filling it only when absent
/// or empty/whitespace-only. When `update_content_type` is `true`, updates `content_type` on
/// conflict as well.
pub async fn upsert_encoded_entry_content_if_empty_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: Option<&str>,
    content_type: ContentType,
    update_content_type: bool,
) -> std::result::Result<(), sqlx::Error> {
    let clean_html = content_html.filter(|s| !s.trim().is_empty());
    let enc = encode_content_html(clean_html);
    if clean_html.is_none() {
        if update_content_type {
            sqlx::query(
                "INSERT INTO entry_content (entry_id, content_html, content_html_zstd, content_html_bytes, content_type)
                 VALUES (?, NULL, NULL, 0, ?)
                 ON CONFLICT(entry_id) DO UPDATE SET content_type = excluded.content_type
                 WHERE entry_content.content_type IS NOT excluded.content_type",
            )
            .bind(entry_id)
            .bind(content_type)
            .execute(&mut *tx)
            .await?;
        } else {
            sqlx::query(
                "INSERT OR IGNORE INTO entry_content (entry_id, content_html, content_html_zstd, content_html_bytes, content_type)
                 VALUES (?, NULL, NULL, 0, ?)",
            )
            .bind(entry_id)
            .bind(content_type)
            .execute(&mut *tx)
            .await?;
        }
        return Ok(());
    }

    let existing_empty_pred = "(entry_content.content_html_zstd IS NULL AND NULLIF(TRIM(COALESCE(entry_content.content_html, '')), '') IS NULL)";
    let ct_clause = if update_content_type { ", content_type = excluded.content_type" } else { "" };
    let where_clause = if update_content_type {
        format!(
            "WHERE {existing_empty_pred} OR entry_content.content_type IS NOT excluded.content_type"
        )
    } else {
        format!("WHERE {existing_empty_pred}")
    };
    let sql = format!(
        "INSERT INTO entry_content (entry_id, content_html, content_html_zstd, content_html_bytes, content_type)
         VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(entry_id) DO UPDATE SET
             content_html = CASE WHEN {existing_empty_pred} THEN excluded.content_html ELSE entry_content.content_html END,
             content_html_zstd = CASE WHEN {existing_empty_pred} THEN excluded.content_html_zstd ELSE entry_content.content_html_zstd END,
             content_html_bytes = CASE WHEN {existing_empty_pred} THEN excluded.content_html_bytes ELSE entry_content.content_html_bytes END{ct_clause}
         {where_clause}"
    );
    sqlx::query(sqlx::AssertSqlSafe(sql))
        .bind(entry_id)
        .bind(enc.plain)
        .bind(enc.zstd)
        .bind(enc.byte_len)
        .bind(content_type)
        .execute(&mut *tx)
        .await?;
    Ok(())
}

/// Updates an existing `entry_content` row's HTML only if it currently has no HTML, returning
/// `true` if the row was modified.
pub async fn update_encoded_entry_content_if_empty_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: &str,
) -> std::result::Result<bool, sqlx::Error> {
    let enc = encode_content_html(Some(content_html));
    let res = sqlx::query(
        "UPDATE entry_content
         SET content_html = ?,
             content_html_zstd = ?,
             content_html_bytes = ?
         WHERE entry_id = ?
           AND content_html_zstd IS NULL
           AND (content_html IS NULL OR content_html = '')",
    )
    .bind(enc.plain)
    .bind(enc.zstd)
    .bind(enc.byte_len)
    .bind(entry_id)
    .execute(&mut *tx)
    .await?;
    Ok(res.rows_affected() > 0)
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn encode_decode_round_trips_none_empty_whitespace_short_and_long_html() {
        assert_eq!(
            encode_content_html(None),
            EncodedContentHtml { plain: None, zstd: None, byte_len: 0 }
        );
        assert_eq!(
            encode_content_html(Some("")),
            EncodedContentHtml { plain: Some(String::new()), zstd: None, byte_len: 0 }
        );

        // Whitespace-only strings >= 96 B must never be placed in `content_html_zstd`.
        let nbsp_padding = "\u{00a0}".repeat(60);
        let enc_ws = encode_content_html(Some(&nbsp_padding));
        assert!(enc_ws.zstd.is_none());
        assert_eq!(enc_ws.plain.as_deref(), Some(nbsp_padding.as_str()));

        let short = "<p>Short</p>";
        let enc_short = encode_content_html(Some(short));
        assert_eq!(enc_short.plain.as_deref(), Some(short));
        assert!(enc_short.zstd.is_none());
        assert_eq!(enc_short.byte_len, i64::try_from(short.len()).unwrap());

        let long = format!("<article>{}</article>", "<p>Repeated prose paragraph.</p>".repeat(40));
        let enc_long = encode_content_html(Some(&long));
        assert!(enc_long.plain.is_none());
        let blob = enc_long.zstd.as_ref().expect("long HTML should compress");
        assert!(blob.len() < long.len() / 2);
        assert_eq!(enc_long.byte_len, i64::try_from(long.len()).unwrap());
        assert_eq!(decompress_content_html(blob).unwrap(), long);
    }
}
