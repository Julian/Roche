use serde::{Deserialize, Serialize};

use super::strip_prefix_ignore_ascii_case;
use crate::{
    UtcDateTime,
    feeds::date::{is_weekday_token, parse_day_token, parse_month_token},
};

/// Normalized publication date extracted from a document, feed, web page, or user edit.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedPublicationDate {
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
}

impl ParsedPublicationDate {
    /// Formats `published_at` as a UTC RFC 3339 whole-seconds timestamp (`YYYY-MM-DDTHH:MM:SSZ`).
    #[must_use]
    pub fn published_at_iso(&self) -> Option<String> {
        self.published_at.map(UtcDateTime::to_rfc3339_secs)
    }
}

/// Parses a PDF Info date (`D:YYYYMMDDHHmmSS+HH'mm'` or `YYYYMMDD`) into a UTC timestamp.
#[must_use]
pub(super) fn parse_pdf_date(raw: &str) -> Option<UtcDateTime> {
    let trimmed = raw.trim();
    let cleaned =
        trimmed.strip_prefix("D:").or_else(|| trimmed.strip_prefix("d:")).unwrap_or(trimmed);
    let digits: String = cleaned.chars().take_while(char::is_ascii_digit).collect();
    if digits.len() < 4 {
        return None;
    }
    let year: i32 = digits[0..4].parse().ok()?;
    if !(1900..=2100).contains(&year) {
        return None;
    }
    let month: u32 = digits.get(4..6).and_then(|s| s.parse().ok()).unwrap_or(1).clamp(1, 12);
    let day: u32 = digits.get(6..8).and_then(|s| s.parse().ok()).unwrap_or(1).clamp(1, 31);
    let hour: u32 = digits.get(8..10).and_then(|s| s.parse().ok()).unwrap_or(12).min(23);
    let min: u32 = digits.get(10..12).and_then(|s| s.parse().ok()).unwrap_or(0).min(59);
    let sec: u32 = digits.get(12..14).and_then(|s| s.parse().ok()).unwrap_or(0).min(59);
    // Apply PDF timezone offset if present (`+HH'mm'`, `-HH'mm'`, `Z`)
    let rest = &cleaned[digits.len().min(cleaned.len())..];
    let offset_secs =
        rest.as_bytes().first().copied().filter(|b| *b == b'+' || *b == b'-').map_or(0, |sign| {
            let tz_digits: String =
                rest[1..].chars().filter(char::is_ascii_digit).take(4).collect();
            if tz_digits.len() >= 2
                && let Ok(tz_h) = tz_digits[0..2].parse::<i32>()
            {
                let tz_m = tz_digits.get(2..4).and_then(|s| s.parse::<i32>().ok()).unwrap_or(0);
                (tz_h.min(23) * 3600 + tz_m.min(59) * 60) * if sign == b'-' { -1 } else { 1 }
            } else {
                0
            }
        });
    UtcDateTime::from_ymd_hms_with_offset(year, month, day, hour, min, sec, offset_secs).or_else(
        || UtcDateTime::from_ymd_hms_with_offset(year, month, 1, hour, min, sec, offset_secs),
    )
}

/// Parses a publication date string (ISO 8601, RFC 3339, PDF date, `20th October 2026`,
/// `October 20, 2026`, `Oct 2026`, `2026`) into a harmonized `(published_at, release_year)` pair.
#[must_use]
pub fn parse_publication_date_str(raw: &str) -> Option<ParsedPublicationDate> {
    let trimmed = raw.trim().trim_matches(|c: char| matches!(c, '(' | ')' | '[' | ']' | '.' | ','));
    if trimmed.is_empty() || trimmed.len() > 80 {
        return None;
    }
    // 1. Full RFC 3339 timestamp
    if let Ok(utc) = UtcDateTime::parse_rfc3339(trimmed) {
        return is_plausible_year(utc.year()).then_some(ParsedPublicationDate {
            published_at: Some(utc),
            release_year: Some(utc.year()),
        });
    }
    // 2. RFC 2822
    if let Some(utc) = UtcDateTime::parse_rfc2822_strict(trimmed) {
        return is_plausible_year(utc.year()).then_some(ParsedPublicationDate {
            published_at: Some(utc),
            release_year: Some(utc.year()),
        });
    }
    // 3. PDF date `D:YYYYMMDD...`
    if trimmed.starts_with("D:") || trimmed.starts_with("d:") {
        let utc = parse_pdf_date(trimmed)?;
        return Some(ParsedPublicationDate {
            published_at: Some(utc),
            release_year: Some(utc.year()),
        });
    }
    // 4. ISO / slash date (`YYYY-MM-DD`, `YYYY/MM/DD`, `YYYY-MM`)
    if let Some(iso) = parse_numeric_ymd_date(trimmed) {
        return Some(iso);
    }
    // 5. Bare 4-digit year (`2026`)
    if trimmed.len() == 4
        && trimmed.bytes().all(|b| b.is_ascii_digit())
        && let Ok(yr) = trimmed.parse::<i32>()
        && is_plausible_year(yr)
    {
        return Some(ParsedPublicationDate { published_at: None, release_year: Some(yr) });
    }
    // 6. Natural-language date (`20th October 2026`, `October 20, 2026`, `Oct 2026`)
    parse_natural_month_date(trimmed)
}

pub(super) const fn is_plausible_year(year: i32) -> bool {
    year >= 1450 && year <= 2100
}

fn parse_numeric_ymd_date(raw: &str) -> Option<ParsedPublicationDate> {
    // Take leading date portion before `T` or space if present (e.g. `2026-10-20 14:30:00`)
    let date_part = raw.split(['T', ' ']).next().unwrap_or(raw).trim();
    let sep = if date_part.contains('-') {
        '-'
    } else if date_part.contains('/') {
        '/'
    } else {
        return None;
    };
    let parts: Vec<&str> = date_part.split(sep).collect();
    if parts.len() == 3
        && parts[0].len() == 4
        && let (Ok(y), Ok(m), Ok(d)) =
            (parts[0].parse::<i32>(), parts[1].parse::<u32>(), parts[2].parse::<u32>())
        && is_plausible_year(y)
        && let Some(dt) = UtcDateTime::from_ymd_hms(y, m, d, 12, 0, 0)
    {
        return Some(ParsedPublicationDate { published_at: Some(dt), release_year: Some(y) });
    }
    if parts.len() == 2
        && parts[0].len() == 4
        && let (Ok(y), Ok(m)) = (parts[0].parse::<i32>(), parts[1].parse::<u32>())
        && is_plausible_year(y)
        && let Some(dt) = UtcDateTime::from_ymd_hms(y, m, 1, 12, 0, 0)
    {
        return Some(ParsedPublicationDate { published_at: Some(dt), release_year: Some(y) });
    }
    None
}

fn parse_natural_month_date(raw: &str) -> Option<ParsedPublicationDate> {
    // Strip optional leading labels like "Date:", "Published:", "Updated:", "v1:"
    let stripped = strip_date_label_prefix(raw);
    let tokens: Vec<String> = stripped
        .split(|c: char| c.is_whitespace() || matches!(c, ',' | ';'))
        .map(|t| t.trim_matches('.'))
        .filter(|t| !t.is_empty())
        .map(ToOwned::to_owned)
        .collect();
    if tokens.is_empty() || tokens.len() > 5 {
        return None;
    }

    let mut month: Option<u32> = None;
    let mut day: Option<u32> = None;
    let mut year: Option<i32> = None;

    for tok in &tokens {
        if month.is_none()
            && let Some(m) = parse_month_token(tok)
        {
            month = Some(m);
            continue;
        }
        if year.is_none()
            && tok.len() == 4
            && tok.bytes().all(|b| b.is_ascii_digit())
            && let Ok(y) = tok.parse::<i32>()
            && is_plausible_year(y)
        {
            year = Some(y);
            continue;
        }
        if day.is_none()
            && let Some(d) = parse_day_token(tok)
        {
            day = Some(d);
            continue;
        }
        // Reject stray non-date words (except weekday names or "of")
        if !is_ignorable_date_token(tok) {
            return None;
        }
    }

    let y = year?;
    let m = month?;
    let d = day.unwrap_or(1);
    let dt = UtcDateTime::from_ymd_hms(y, m, d, 12, 0, 0)?;
    Some(ParsedPublicationDate { published_at: Some(dt), release_year: Some(y) })
}

fn strip_date_label_prefix(raw: &str) -> &str {
    let trimmed = raw.trim();
    for prefix in
        ["date:", "published:", "published on", "posted:", "updated:", "last revised:", "revised:"]
    {
        if let Some(rest) = strip_prefix_ignore_ascii_case(trimmed, prefix) {
            return rest.trim();
        }
    }
    trimmed
}

fn is_ignorable_date_token(tok: &str) -> bool {
    tok.eq_ignore_ascii_case("of") || is_weekday_token(tok)
}
