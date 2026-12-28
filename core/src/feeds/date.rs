use jiff::civil::{Date, Time};

use crate::UtcDateTime;

const MAX_DATE_INPUT_LEN: usize = 128;

/// Parses real-world RSS, Atom, and RDF timestamps into a [`UtcDateTime`] truncated to whole
/// seconds.
///
/// Supports RFC 3339 / ISO 8601 (with or without seconds, fractional seconds, `T` separator, or
/// timezone, including bare `YYYY-MM-DD` and `YYYY-MM`) as well as strict and lenient RFC 2822 /
/// RFC 822 dates (1-digit days, optional or mismatched day-of-week, missing seconds, 2-digit
/// years, `Mon DD, YYYY`, `DD-Mon-YYYY`, `AM`/`PM`, multi-word parenthesized timezone comments,
/// and common US/EU/global timezone abbreviations).
#[must_use]
pub(super) fn parse_feed_date(raw: &str) -> Option<UtcDateTime> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_DATE_INPUT_LEN {
        return None;
    }

    let is_leap = has_leap_second_token(trimmed);
    if let Ok(dt) = UtcDateTime::parse_rfc3339(trimmed) {
        return validate_and_truncate_utc(dt, is_leap);
    }
    if let Some(dt) = UtcDateTime::parse_rfc2822_strict(trimmed) {
        return validate_and_truncate_utc(dt, is_leap);
    }

    parse_lenient_iso8601(trimmed).or_else(|| parse_lenient_rfc2822(trimmed))
}

fn has_leap_second_token(input: &str) -> bool {
    let before_comment = input.split('(').next().unwrap_or(input);
    let bytes = before_comment.as_bytes();
    bytes.windows(3).enumerate().any(|(i, w)| {
        w == b":60"
            && i > 0
            && bytes[i - 1].is_ascii_digit()
            && !bytes.get(i + 3).is_some_and(u8::is_ascii_digit)
    })
}

fn validate_and_truncate_utc(dt: UtcDateTime, is_leap_second: bool) -> Option<UtcDateTime> {
    if is_leap_second && (dt.hour() != 23 || dt.minute() != 59) {
        return None;
    }
    Some(dt.trunc_secs())
}

fn make_date(year: i32, month: u32, day: u32) -> Option<Date> {
    let y = i16::try_from(year).ok()?;
    let m = i8::try_from(month).ok()?;
    let d = i8::try_from(day).ok()?;
    Date::new(y, m, d).ok()
}

fn make_time(hour: u32, min: u32, sec: u32) -> Option<Time> {
    let h = i8::try_from(hour).ok()?;
    let m = i8::try_from(min).ok()?;
    let s = i8::try_from(sec).ok()?;
    Time::new(h, m, s, 0).ok()
}

fn combine_with_offset(
    date: Date,
    time: Time,
    is_leap_second: bool,
    offset_secs: i32,
) -> Option<UtcDateTime> {
    let utc = UtcDateTime::from_civil_with_offset(date.to_datetime(time), offset_secs)?;
    validate_and_truncate_utc(utc, is_leap_second)
}

fn parse_u32_digits(s: &str) -> Option<u32> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<u32>().ok()
}

fn parse_lenient_iso8601(input: &str) -> Option<UtcDateTime> {
    let bytes = input.as_bytes();
    if bytes.len() < 7 || !bytes[..4].iter().all(u8::is_ascii_digit) {
        return None;
    }
    let sep = bytes[4];
    if sep != b'-' && sep != b'/' {
        return None;
    }

    let year = input[..4].parse::<i32>().ok()?;
    let rest = &input[5..];

    let (month_str, after_month) = take_leading_digits(rest);
    if month_str.is_empty() || month_str.len() > 2 {
        return None;
    }
    let month = month_str.parse::<u32>().ok()?;

    let (day, after_date) = if after_month.is_empty() {
        (1, "")
    } else {
        let next_b = *after_month.as_bytes().first()?;
        if next_b != sep {
            return None;
        }
        let (day_str, tail) = take_leading_digits(&after_month[1..]);
        if day_str.is_empty() || day_str.len() > 2 {
            return None;
        }
        (day_str.parse::<u32>().ok()?, tail)
    };

    let date = make_date(year, month, day)?;
    let tail = after_date.trim();
    if tail.is_empty() {
        return combine_with_offset(date, Time::MIN, false, 0);
    }

    let time_and_tz = match tail.as_bytes()[0] {
        b'T' | b't' => tail[1..].trim_start(),
        _ if after_date.as_bytes().first().is_some_and(u8::is_ascii_whitespace) => tail,
        _ => return None,
    };

    let (time, is_leap_second, rest_after_time) = parse_time_prefix(time_and_tz)?;
    let tz_str = rest_after_time.trim();
    let offset_secs = if tz_str.is_empty() { 0 } else { parse_tz_tokens(tz_str)? };

    combine_with_offset(date, time, is_leap_second, offset_secs)
}

fn take_leading_digits(s: &str) -> (&str, &str) {
    let len = s.bytes().take_while(u8::is_ascii_digit).count();
    s.split_at(len)
}

/// Parses `HH:MM[:SS[.fff...]]` from the start of `input`, returning
/// `(Time, is_leap_second, remaining_str)`.
fn parse_time_prefix(input: &str) -> Option<(Time, bool, &str)> {
    let (h_str, rest) = take_leading_digits(input);
    if h_str.is_empty() || h_str.len() > 2 {
        return None;
    }
    let rest = rest.strip_prefix(':')?;
    let (m_str, rest) = take_leading_digits(rest);
    if m_str.is_empty() || m_str.len() > 2 {
        return None;
    }

    let (sec, is_leap_second, rest) = if let Some(after_colon) = rest.strip_prefix(':') {
        let (s_str, after_s) = take_leading_digits(after_colon);
        if s_str.is_empty() || s_str.len() > 2 {
            return None;
        }
        let raw_sec = s_str.parse::<u32>().ok()?;
        let is_leap = raw_sec == 60;
        let clamped_sec = if is_leap { 59 } else { raw_sec };
        let after_frac = if let Some(frac_tail) = after_s.strip_prefix('.') {
            let (frac_digits, tail) = take_leading_digits(frac_tail);
            if frac_digits.is_empty() {
                return None;
            }
            tail
        } else {
            after_s
        };
        (clamped_sec, is_leap, after_frac)
    } else {
        (0, false, rest)
    };

    let hour = h_str.parse::<u32>().ok()?;
    let min = m_str.parse::<u32>().ok()?;
    let time = make_time(hour, min, sec)?;
    Some((time, is_leap_second, rest))
}

fn parse_lenient_rfc2822(input: &str) -> Option<UtcDateTime> {
    let raw_tokens: Vec<&str> = input
        .split(|c: char| c.is_ascii_whitespace() || c == ',')
        .filter(|s| !s.is_empty())
        .collect();
    if raw_tokens.is_empty() {
        return None;
    }

    let mut idx = 0;
    if is_weekday_token(raw_tokens[idx]) {
        idx += 1;
    }
    let rest = raw_tokens.get(idx..)?;
    if rest.is_empty() {
        return None;
    }

    // Support RFC 850 / hyphenated dates such as `05-Jan-2026 12:30:00 GMT` or `05-Jan-26 ...`.
    if let Some((date, time_tokens)) = parse_hyphenated_date(rest) {
        return finish_rfc2822_time_and_tz(date, time_tokens);
    }

    if rest.len() < 3 {
        return None;
    }

    // Form A: `DD Mon YYYY ...` (standard RFC 2822 / RFC 822)
    if let Some(day) = parse_day_token(rest[0])
        && let Some(month) = parse_month_token(rest[1])
        && let Some(year) = parse_year_token(rest[2])
    {
        let date = make_date(year, month, day)?;
        return finish_rfc2822_time_and_tz(date, &rest[3..]);
    }

    // Form B: `Mon DD YYYY ...` (US human RSS dates) or `Mon DD HH:MM:SS [TZ] YYYY` (ctime/asctime)
    if let Some(month) = parse_month_token(rest[0])
        && let Some(day) = parse_day_token(rest[1])
    {
        if let Some(year) = parse_year_token(rest[2]) {
            let date = make_date(year, month, day)?;
            return finish_rfc2822_time_and_tz(date, &rest[3..]);
        }
        // ctime: `May 1 12:30:00 2026` or `May 1 12:30:00 UTC 2026`
        if rest[2].contains(':') {
            let last = *rest.last()?;
            if rest.len() >= 4
                && let Some(year) = parse_four_digit_year(last)
            {
                let date = make_date(year, month, day)?;
                return finish_rfc2822_time_and_tz(date, &rest[2..rest.len() - 1]);
            }
        }
    }

    None
}

fn parse_hyphenated_date<'a>(tokens: &'a [&'a str]) -> Option<(Date, &'a [&'a str])> {
    let first = *tokens.first()?;
    let mut parts = first.split('-');
    let p0 = parts.next()?;
    let p1 = parts.next()?;
    let p2 = parts.next()?;
    if parts.next().is_some() {
        return None;
    }
    let day = parse_day_token(p0)?;
    let month = parse_month_token(p1)?;
    let year = parse_year_token(p2)?;
    let date = make_date(year, month, day)?;
    Some((date, &tokens[1..]))
}

fn finish_rfc2822_time_and_tz(date: Date, tokens: &[&str]) -> Option<UtcDateTime> {
    if tokens.is_empty() {
        return combine_with_offset(date, Time::MIN, false, 0);
    }

    let mut pos = 0;
    let mut inline_tz: Option<&str> = None;

    let (time, is_leap_second) = if tokens[pos].contains(':') {
        let (parsed_time, is_leap, tail) = parse_time_prefix(tokens[pos])?;
        pos += 1;
        let tail = tail.trim();
        let (adjusted_time, after_ampm) = if tail.eq_ignore_ascii_case("am") {
            (apply_ampm(parsed_time, false)?, "")
        } else if tail.eq_ignore_ascii_case("pm") {
            (apply_ampm(parsed_time, true)?, "")
        } else if let Some(&ampm_tok) = tokens.get(pos)
            && tail.is_empty()
            && (ampm_tok.eq_ignore_ascii_case("am") || ampm_tok.eq_ignore_ascii_case("pm"))
        {
            pos += 1;
            (apply_ampm(parsed_time, ampm_tok.eq_ignore_ascii_case("pm"))?, "")
        } else {
            (parsed_time, tail)
        };
        if !after_ampm.is_empty() {
            inline_tz = Some(after_ampm);
        }
        (adjusted_time, is_leap)
    } else {
        (Time::MIN, false)
    };

    let offset_secs = if let Some(tz) = inline_tz {
        if !are_balanced_parenthesized_comments(&tokens[pos..]) {
            return None;
        }
        parse_single_tz(tz)?
    } else {
        parse_tz_slice(&tokens[pos..])?
    };

    combine_with_offset(date, time, is_leap_second, offset_secs)
}

fn apply_ampm(time: Time, is_pm: bool) -> Option<Time> {
    let h = time.hour();
    if h == 0 || h > 12 {
        return None;
    }
    let adjusted_hour = match (h, is_pm) {
        (12, false) => 0,
        (12, true) => 12,
        (other, true) => other + 12,
        (other, false) => other,
    };
    Time::new(adjusted_hour, time.minute(), time.second(), 0).ok()
}

fn is_single_parenthesized_token(tok: &str) -> bool {
    tok.starts_with('(') && tok.ends_with(')') && tok.len() >= 2
}

/// Validates that trailing timezone comment tokens form one or more balanced `(...)` groups,
/// supporting multi-word comments such as `"(Coordinated Universal Time)"` or
/// `"(Eastern Daylight Time)"`.
fn are_balanced_parenthesized_comments(tokens: &[&str]) -> bool {
    let mut depth: usize = 0;
    for &tok in tokens {
        if depth == 0 && !tok.starts_with('(') {
            return false;
        }
        for ch in tok.chars() {
            match ch {
                '(' => depth += 1,
                ')' => {
                    let Some(next) = depth.checked_sub(1) else {
                        return false;
                    };
                    depth = next;
                }
                _ if depth == 0 => return false,
                _ => {}
            }
        }
    }
    depth == 0
}

fn parse_tz_tokens(raw: &str) -> Option<i32> {
    let tokens: Vec<&str> = raw.split_ascii_whitespace().collect();
    parse_tz_slice(&tokens)
}

fn parse_tz_slice(tokens: &[&str]) -> Option<i32> {
    let Some(&first) = tokens.first() else {
        return Some(0);
    };
    if !are_balanced_parenthesized_comments(&tokens[1..]) {
        return None;
    }
    let clean_first =
        if is_single_parenthesized_token(first) { &first[1..first.len() - 1] } else { first };
    parse_single_tz(clean_first)
}

fn parse_single_tz(raw: &str) -> Option<i32> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    if let Some(secs) = parse_numeric_offset(trimmed) {
        return Some(secs);
    }

    // Handle `GMT+02:00`, `UTC-0500`, `GMT+2`, etc.
    if let Some(after_prefix) = trimmed
        .strip_prefix("GMT")
        .or_else(|| trimmed.strip_prefix("gmt"))
        .or_else(|| trimmed.strip_prefix("UTC"))
        .or_else(|| trimmed.strip_prefix("utc"))
        && !after_prefix.is_empty()
        && let Some(secs) = parse_numeric_offset(after_prefix)
    {
        return Some(secs);
    }

    let hours_mins: (i32, i32) = match trimmed.to_ascii_uppercase().as_str() {
        "Z" | "UT" | "UTC" | "GMT" | "WET" => (0, 0),
        "BST" | "CET" | "WEST" => (1, 0),
        "CEST" | "EET" => (2, 0),
        "EEST" | "MSK" => (3, 0),
        "IST" => (5, 30),
        "JST" | "KST" => (9, 0),
        "AEST" => (10, 0),
        "AEDT" => (11, 0),
        "NZST" => (12, 0),
        "NZDT" => (13, 0),
        "ADT" => (-3, 0),
        "AST" | "EDT" => (-4, 0),
        "EST" | "CDT" => (-5, 0),
        "CST" | "MDT" => (-6, 0),
        "MST" | "PDT" => (-7, 0),
        "PST" | "AKDT" => (-8, 0),
        "AKST" => (-9, 0),
        "HST" => (-10, 0),
        _ => return None,
    };

    let sign = if hours_mins.0 < 0 { -1 } else { 1 };
    Some(sign * (hours_mins.0.abs() * 3_600 + hours_mins.1 * 60))
}

/// Parses numeric UTC offsets: `+HHMM`, `-HHMM`, `+HH:MM`, `-HH:MM`, `+HH`, `-HH`.
fn parse_numeric_offset(raw: &str) -> Option<i32> {
    let bytes = raw.as_bytes();
    let sign = match *bytes.first()? {
        b'+' => 1_i32,
        b'-' => -1_i32,
        _ => return None,
    };
    let rest = &raw[1..];

    let (hours, mins) = if let Some((h, m)) = rest.split_once(':') {
        if h.is_empty() || h.len() > 2 || m.len() != 2 {
            return None;
        }
        (parse_u32_digits(h)?, parse_u32_digits(m)?)
    } else {
        if !rest.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        match rest.len() {
            1 | 2 => (parse_u32_digits(rest)?, 0),
            4 => (parse_u32_digits(&rest[..2])?, parse_u32_digits(&rest[2..])?),
            _ => return None,
        }
    };

    if hours > 23 || mins > 59 {
        return None;
    }
    let total = i32::try_from(hours * 3_600 + mins * 60).ok()?;
    Some(sign * total)
}

#[must_use]
pub fn is_weekday_token(raw: &str) -> bool {
    let clean = raw.trim_end_matches('.');
    if clean.len() > 9 || !clean.is_ascii() {
        return false;
    }
    let mut buf = [0u8; 9];
    for (dst, &src) in buf.iter_mut().zip(clean.as_bytes()) {
        *dst = src.to_ascii_lowercase();
    }
    matches!(
        &buf[..clean.len()],
        b"mon"
            | b"monday"
            | b"tue"
            | b"tues"
            | b"tuesday"
            | b"wed"
            | b"weds"
            | b"wednesday"
            | b"thu"
            | b"thur"
            | b"thurs"
            | b"thursday"
            | b"fri"
            | b"friday"
            | b"sat"
            | b"saturday"
            | b"sun"
            | b"sunday"
    )
}

#[must_use]
pub fn parse_day_token(raw: &str) -> Option<u32> {
    let bytes = raw.as_bytes();
    if bytes.is_empty() || bytes.len() > 4 || !raw.is_ascii() {
        return None;
    }
    let digits = if bytes.len() >= 3
        && matches!(
            [
                bytes[bytes.len() - 2].to_ascii_lowercase(),
                bytes[bytes.len() - 1].to_ascii_lowercase(),
            ],
            [b's', b't'] | [b'n' | b'r', b'd'] | [b't', b'h']
        ) {
        &raw[..raw.len() - 2]
    } else {
        raw
    };
    if digits.is_empty() || digits.len() > 2 {
        return None;
    }
    let day = parse_u32_digits(digits)?;
    (1..=31).contains(&day).then_some(day)
}

#[must_use]
pub fn parse_month_token(raw: &str) -> Option<u32> {
    let clean = raw.trim_end_matches('.');
    if clean.len() > 9 || !clean.is_ascii() {
        return None;
    }
    let mut buf = [0u8; 9];
    for (dst, &src) in buf.iter_mut().zip(clean.as_bytes()) {
        *dst = src.to_ascii_lowercase();
    }
    match &buf[..clean.len()] {
        b"jan" | b"january" => Some(1),
        b"feb" | b"february" => Some(2),
        b"mar" | b"march" => Some(3),
        b"apr" | b"april" => Some(4),
        b"may" => Some(5),
        b"jun" | b"june" => Some(6),
        b"jul" | b"july" => Some(7),
        b"aug" | b"august" => Some(8),
        b"sep" | b"sept" | b"september" => Some(9),
        b"oct" | b"october" => Some(10),
        b"nov" | b"november" => Some(11),
        b"dec" | b"december" => Some(12),
        _ => None,
    }
}

fn parse_four_digit_year(raw: &str) -> Option<i32> {
    if raw.len() != 4 || !raw.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let year = raw.parse::<i32>().ok()?;
    (1900..=9999).contains(&year).then_some(year)
}

fn parse_year_token(raw: &str) -> Option<i32> {
    if !raw.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    match raw.len() {
        4 => parse_four_digit_year(raw),
        2 => {
            let yy = raw.parse::<i32>().ok()?;
            Some(if yy < 50 { 2000 + yy } else { 1900 + yy })
        }
        _ => None,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn fmt_iso(raw: &str) -> Option<String> {
        parse_feed_date(raw).map(UtcDateTime::to_rfc3339_secs)
    }

    #[test]
    fn parses_rfc3339_and_iso8601_variants() {
        assert_eq!(fmt_iso("2026-05-01T12:30:00Z").as_deref(), Some("2026-05-01T12:30:00Z"));
        assert_eq!(
            fmt_iso("2026-05-01T14:30:45.987654+02:00").as_deref(),
            Some("2026-05-01T12:30:45Z")
        );
        assert_eq!(fmt_iso("2026-05-01t12:30:00z").as_deref(), Some("2026-05-01T12:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01 12:30:00Z").as_deref(), Some("2026-05-01T12:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01T12:30:00+0200").as_deref(), Some("2026-05-01T10:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01T12:30:00-05").as_deref(), Some("2026-05-01T17:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01T12:30Z").as_deref(), Some("2026-05-01T12:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01T12:30:00").as_deref(), Some("2026-05-01T12:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01 12:30 EST").as_deref(), Some("2026-05-01T17:30:00Z"));
        assert_eq!(fmt_iso("2026-05-01").as_deref(), Some("2026-05-01T00:00:00Z"));
        assert_eq!(fmt_iso("2026-05").as_deref(), Some("2026-05-01T00:00:00Z"));
        assert_eq!(fmt_iso("2026/05/01 08:15:00 UTC").as_deref(), Some("2026-05-01T08:15:00Z"));
    }

    #[test]
    fn parses_real_world_rfc2822_and_quirky_rss_dates() {
        // Standard RFC 2822
        assert_eq!(
            fmt_iso("Fri, 01 May 2026 12:30:00 +0000").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        // 1-digit day + missing space after comma + timezone abbrev
        assert_eq!(fmt_iso("Fri,5 Jan 2026 9:05:00 EST").as_deref(), Some("2026-01-05T14:05:00Z"));
        // Mismatched weekday (2026-05-01 is Friday, feed erroneously says Monday)
        assert_eq!(
            fmt_iso("Mon, 01 May 2026 12:30:00 GMT").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        // Missing day-of-week + missing seconds
        assert_eq!(fmt_iso("5 Jan 2026 14:20 PST").as_deref(), Some("2026-01-05T22:20:00Z"));
        // 2-digit years (RFC 2822 pivot at 50)
        assert_eq!(fmt_iso("15 Mar 26 10:00:00 UTC").as_deref(), Some("2026-03-15T10:00:00Z"));
        assert_eq!(fmt_iso("15 Mar 99 10:00:00 GMT").as_deref(), Some("1999-03-15T10:00:00Z"));
        // Common US & EU timezone abbreviations
        assert_eq!(fmt_iso("01 Jul 2026 12:00:00 EDT").as_deref(), Some("2026-07-01T16:00:00Z"));
        assert_eq!(fmt_iso("01 Jan 2026 12:00:00 CST").as_deref(), Some("2026-01-01T18:00:00Z"));
        assert_eq!(fmt_iso("01 Jul 2026 12:00:00 CDT").as_deref(), Some("2026-07-01T17:00:00Z"));
        assert_eq!(fmt_iso("01 Jan 2026 12:00:00 MST").as_deref(), Some("2026-01-01T19:00:00Z"));
        assert_eq!(fmt_iso("01 Jul 2026 12:00:00 MDT").as_deref(), Some("2026-07-01T18:00:00Z"));
        assert_eq!(fmt_iso("01 Jul 2026 12:00:00 PDT").as_deref(), Some("2026-07-01T19:00:00Z"));
        assert_eq!(fmt_iso("01 Jul 2026 12:00:00 BST").as_deref(), Some("2026-07-01T11:00:00Z"));
        assert_eq!(fmt_iso("01 Jan 2026 12:00:00 CET").as_deref(), Some("2026-01-01T11:00:00Z"));
        assert_eq!(fmt_iso("01 Jul 2026 12:00:00 CEST").as_deref(), Some("2026-07-01T10:00:00Z"));
        // Trailing single- and multi-word parenthesized tz comments
        assert_eq!(
            fmt_iso("Friday, 01 May 2026 12:30:00 +02:00 (CEST)").as_deref(),
            Some("2026-05-01T10:30:00Z")
        );
        assert_eq!(
            fmt_iso("Fri, 01 May 2026 12:30:00 +0000 (Coordinated Universal Time)").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        assert_eq!(
            fmt_iso("Fri, 01 May 2026 12:30:00 -0400 (Eastern Daylight Time)").as_deref(),
            Some("2026-05-01T16:30:00Z")
        );
        assert_eq!(
            fmt_iso("2026-05-01 12:30:00 +0000 (Coordinated Universal Time)").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        // Parenthesized comment containing `:60` must not trigger leap-second rejection
        assert_eq!(
            fmt_iso("Fri, 01 May 2026 12:30:00 +0000 (ref 1:60)").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        // US `Mon DD, YYYY` + AM/PM
        assert_eq!(fmt_iso("May 1, 2026 12:30:00 PM EDT").as_deref(), Some("2026-05-01T16:30:00Z"));
        assert_eq!(fmt_iso("May 1st, 2026 12:15 AM UTC").as_deref(), Some("2026-05-01T00:15:00Z"));
        // Hyphenated RFC 850 style & ctime style
        assert_eq!(
            fmt_iso("Friday, 01-May-26 12:30:00 GMT").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        assert_eq!(
            fmt_iso("Fri May  1 12:30:00 UTC 2026").as_deref(),
            Some("2026-05-01T12:30:00Z")
        );
        // Missing timezone defaults to UTC, extra whitespace tolerated
        assert_eq!(
            fmt_iso("  Tue,   05   May  2026   08:00:00  ").as_deref(),
            Some("2026-05-05T08:00:00Z")
        );
        // Valid UTC 23:59 leap seconds (including offset-shifted UTC 23:59)
        assert_eq!(fmt_iso("2016-12-31T23:59:60Z").as_deref(), Some("2016-12-31T23:59:59Z"));
        assert_eq!(fmt_iso("2017-01-01T05:29:60+05:30").as_deref(), Some("2016-12-31T23:59:59Z"));
        assert_eq!(fmt_iso("31 Dec 2026 23:59:60 GMT").as_deref(), Some("2026-12-31T23:59:59Z"));
        assert_eq!(fmt_iso("01 Jan 2027 05:29:60 IST").as_deref(), Some("2026-12-31T23:59:59Z"));
    }

    #[test]
    fn rejects_invalid_malformed_and_multibyte_utf8_offset_dates() {
        for bad in [
            "",
            "   ",
            "not a date",
            "2026-02-30T12:00:00Z",
            "2026-13-01T00:00:00Z",
            "2026-05-01T25:00:00Z",
            "32 Jan 2026 12:00:00 GMT",
            "5 Jan 2026 12:00:00 BOGUS",
            "5 Jan 2026 13:00 PM UTC",
            "2026-05-01T12:00:00+25:00",
            // Leap seconds outside UTC 23:59 must be rejected
            "2026-05-01T12:30:60Z",
            "01 May 2026 12:30:60 GMT",
            "01 May 2026 23:59:60 EST",
            // Unbalanced or trailing junk around parenthesized comments
            "Fri, 01 May 2026 12:30:00 +0000 (unclosed comment",
            "Fri, 01 May 2026 12:30:00 +0000 (UTC) junk",
            "Fri, 01 May 2026 12:30:00 +0000 (UTC)junk",
            // Multibyte UTF-8 sequences of byte length 4 after `+`/`-` must never panic
            "2026-05-01T12:00:00+😀",
            "2026-05-01T12:00:00-😀",
            "2026-05-01T12:00:00+aéa",
            "2026-05-01T12:00:00+中a",
            "Fri, 01 May 2026 12:30:00 +😀",
            "Fri, 01 May 2026 12:30:00 +aéa",
            "Fri, 01 May 2026 12:30:00 +中a",
            "Fri, 01 May 2026 12:30:00 GMT+😀",
            "Fri, 01 May 2026 12:30:00 UTC-中a",
        ] {
            assert_eq!(parse_feed_date(bad), None, "expected None for '{bad}'");
        }
    }

    #[test]
    fn calendar_token_parsers_cover_all_names_abbreviations_and_ordinals() {
        for w in [
            "mon",
            "Monday",
            "tue",
            "tues.",
            "Tuesday",
            "wed",
            "weds",
            "Wednesday",
            "thu",
            "thur",
            "thurs.",
            "Thursday",
            "fri",
            "Friday",
            "sat",
            "Saturday",
            "sun",
            "Sunday",
        ] {
            assert!(is_weekday_token(w), "expected weekday for '{w}'");
        }
        assert!(!is_weekday_token("funday"));
        assert!(!is_weekday_token(""));
        assert!(!is_weekday_token("wednesdays"));

        for (tok, expected) in [
            ("jan", 1),
            ("January", 1),
            ("feb.", 2),
            ("february", 2),
            ("mar", 3),
            ("march", 3),
            ("apr", 4),
            ("april", 4),
            ("may", 5),
            ("jun", 6),
            ("june", 6),
            ("jul", 7),
            ("july", 7),
            ("aug", 8),
            ("august", 8),
            ("sep", 9),
            ("sept.", 9),
            ("september", 9),
            ("oct", 10),
            ("october", 10),
            ("nov", 11),
            ("november", 11),
            ("dec", 12),
            ("december", 12),
        ] {
            assert_eq!(parse_month_token(tok), Some(expected), "month mismatch for '{tok}'");
        }
        assert_eq!(parse_month_token("januarys"), None);
        assert_eq!(parse_month_token("nonmonth"), None);

        assert_eq!(parse_day_token("1"), Some(1));
        assert_eq!(parse_day_token("1st"), Some(1));
        assert_eq!(parse_day_token("2ND"), Some(2));
        assert_eq!(parse_day_token("3rd"), Some(3));
        assert_eq!(parse_day_token("04th"), Some(4));
        assert_eq!(parse_day_token("31st"), Some(31));
        assert_eq!(parse_day_token("0"), None);
        assert_eq!(parse_day_token("32"), None);
        assert_eq!(parse_day_token("st"), None);
        assert_eq!(parse_day_token("100st"), None);
        assert_eq!(parse_day_token("1é"), None);
    }
}
