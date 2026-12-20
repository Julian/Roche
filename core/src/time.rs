use std::{
    fmt,
    ops::{Add, Sub},
    str::FromStr,
};

use jiff::{
    SignedDuration, Timestamp,
    civil::{self, Date},
    fmt::{rfc2822, strtime, temporal},
    tz::Offset,
};
use serde::{Deserialize, Deserializer, Serialize, Serializer};

static TEMPORAL_PARSER: temporal::DateTimeParser = temporal::DateTimeParser::new();
static RFC2822_PARSER: rfc2822::DateTimeParser = rfc2822::DateTimeParser::new();

/// Error returned when parsing a [`UtcDateTime`] fails.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[error("{message}")]
pub struct ParseDateTimeError {
    message: String,
}

impl ParseDateTimeError {
    fn new(message: impl Into<String>) -> Self {
        Self { message: message.into() }
    }
}

/// Canonical UTC instant across `roche-core`, `roche-core-ffi`, and `roche-server`.
///
/// Wraps [`jiff::Timestamp`] transparently with:
/// - JSON `serde` serialization in RFC 3339 UTC with `Z` and `AutoSi` fractional precision
///   (0, 3, 6, or 9 digits), preserving exact wire parity with existing clients.
/// - Optional SQLite `sqlx` encoding in RFC 3339 UTC with `+00:00` and `AutoSi` fractional
///   precision (preserving SQLite `BINARY` ASCII ordering alongside `DEFAULT` column values) and
///   decoding of all legacy SQLite timestamp formats (RFC 3339 `Z` / offsets, space-separated
///   `CURRENT_TIMESTAMP` with or without offset, Unix epoch integers, and Julian day floats).
/// - Optional `ts-rs` TypeScript mapping to `"string"`.
/// - Optional `UniFFI` custom-type mapping to whole-second RFC 3339 UTC (`YYYY-MM-DDTHH:MM:SSZ`).
#[derive(Default, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[repr(transparent)]
pub struct UtcDateTime(Timestamp);

impl UtcDateTime {
    /// Unix epoch (`1970-01-01T00:00:00Z`).
    pub const UNIX_EPOCH: Self = Self(Timestamp::UNIX_EPOCH);

    /// Minimum representable UTC instant (`jiff::Timestamp::MIN`).
    pub const MIN: Self = Self(Timestamp::MIN);

    /// Maximum representable UTC instant (`jiff::Timestamp::MAX`).
    pub const MAX: Self = Self(Timestamp::MAX);

    /// Start of Common Era (`0001-01-01T00:00:00Z`).
    pub const YEAR_1: Self = Self(Timestamp::constant(-62_135_596_800, 0));

    /// Returns the current system clock instant in UTC.
    #[must_use]
    pub fn now() -> Self {
        Self(Timestamp::now())
    }

    /// Wraps a [`jiff::Timestamp`] directly.
    #[must_use]
    pub const fn from_timestamp(ts: Timestamp) -> Self {
        Self(ts)
    }

    /// Unwraps the inner [`jiff::Timestamp`].
    #[must_use]
    pub const fn into_timestamp(self) -> Timestamp {
        self.0
    }

    /// Constructs a UTC timestamp from whole seconds since the Unix epoch.
    #[must_use]
    pub fn from_unix_secs(secs: i64) -> Option<Self> {
        Timestamp::from_second(secs).ok().map(Self)
    }

    /// Constructs a UTC timestamp from Unix seconds and a nanosecond adjustment.
    #[must_use]
    pub fn from_unix_secs_nanos(secs: i64, nanos: i32) -> Option<Self> {
        Timestamp::new(secs, nanos).ok().map(Self)
    }

    /// Constructs a UTC timestamp from milliseconds since the Unix epoch.
    #[must_use]
    pub fn from_unix_millis(ms: i64) -> Option<Self> {
        Timestamp::from_millisecond(ms).ok().map(Self)
    }

    /// Constructs a UTC timestamp from calendar components `(year, month, day, hour, minute, second)`.
    #[must_use]
    pub fn from_ymd_hms(
        year: i32,
        month: u32,
        day: u32,
        hour: u32,
        minute: u32,
        second: u32,
    ) -> Option<Self> {
        Self::from_ymd_hms_with_offset(year, month, day, hour, minute, second, 0)
    }

    /// Constructs a UTC timestamp from civil components interpreted at a fixed UTC offset in seconds.
    #[must_use]
    pub fn from_ymd_hms_with_offset(
        year: i32,
        month: u32,
        day: u32,
        hour: u32,
        minute: u32,
        second: u32,
        offset_secs: i32,
    ) -> Option<Self> {
        let year_i16 = i16::try_from(year).ok()?;
        let month_i8 = i8::try_from(month).ok()?;
        let day_i8 = i8::try_from(day).ok()?;
        let hour_i8 = i8::try_from(hour).ok()?;
        let minute_i8 = i8::try_from(minute).ok()?;
        let second_i8 = i8::try_from(second).ok()?;
        let dt = civil::DateTime::new(year_i16, month_i8, day_i8, hour_i8, minute_i8, second_i8, 0)
            .ok()?;
        Self::from_civil_with_offset(dt, offset_secs)
    }

    /// Constructs a UTC timestamp from a civil [`Date`] and UTC `hour:minute:second`.
    #[must_use]
    pub fn from_date_hms(date: Date, hour: u32, minute: u32, second: u32) -> Option<Self> {
        Self::from_date_hms_with_offset(date, hour, minute, second, 0)
    }

    /// Constructs a UTC timestamp from a civil [`Date`], `hour:minute:second`, and fixed UTC offset.
    #[must_use]
    pub fn from_date_hms_with_offset(
        date: Date,
        hour: u32,
        minute: u32,
        second: u32,
        offset_secs: i32,
    ) -> Option<Self> {
        let h = i8::try_from(hour).ok()?;
        let min = i8::try_from(minute).ok()?;
        let s = i8::try_from(second).ok()?;
        let time = civil::Time::new(h, min, s, 0).ok()?;
        Self::from_civil_with_offset(date.to_datetime(time), offset_secs)
    }

    /// Converts a civil [`civil::DateTime`] assumed to be in UTC into a [`UtcDateTime`].
    #[must_use]
    pub fn from_utc_datetime(dt: civil::DateTime) -> Option<Self> {
        Offset::UTC.to_timestamp(dt).ok().map(Self)
    }

    /// Converts a civil [`civil::DateTime`] at `offset_secs` east of UTC into a [`UtcDateTime`].
    #[must_use]
    pub fn from_civil_with_offset(dt: civil::DateTime, offset_secs: i32) -> Option<Self> {
        let offset = Offset::from_seconds(offset_secs).ok()?;
        offset.to_timestamp(dt).ok().map(Self)
    }

    /// Returns whole seconds since the Unix epoch, floored toward `-∞` for pre-epoch subseconds.
    #[must_use]
    pub fn timestamp_secs(self) -> i64 {
        let secs = self.0.as_second();
        if self.0.subsec_nanosecond() < 0 { secs - 1 } else { secs }
    }

    /// Returns whole milliseconds since the Unix epoch, floored toward `-∞` for pre-epoch instants.
    #[must_use]
    pub fn timestamp_millis(self) -> i64 {
        i64::try_from(self.0.as_nanosecond().div_euclid(1_000_000))
            .unwrap_or_else(|_| if self.0.as_nanosecond() < 0 { i64::MIN } else { i64::MAX })
    }

    /// Converts this UTC instant into a civil [`civil::DateTime`] at UTC (`+00:00`).
    #[must_use]
    pub fn to_utc_datetime(self) -> civil::DateTime {
        Offset::UTC.to_datetime(self.0)
    }

    /// Returns the UTC calendar date of this instant.
    #[must_use]
    pub fn date_utc(self) -> Date {
        self.to_utc_datetime().date()
    }

    /// Returns the UTC calendar year.
    #[must_use]
    pub fn year(self) -> i32 {
        i32::from(self.date_utc().year())
    }

    /// Returns the UTC calendar month (`1..=12`).
    #[must_use]
    pub fn month(self) -> u32 {
        u32::try_from(self.date_utc().month()).unwrap_or(1)
    }

    /// Returns the UTC day of month (`1..=31`).
    #[must_use]
    pub fn day(self) -> u32 {
        u32::try_from(self.date_utc().day()).unwrap_or(1)
    }

    /// Returns the UTC hour (`0..=23`).
    #[must_use]
    pub fn hour(self) -> u32 {
        u32::try_from(self.to_utc_datetime().hour()).unwrap_or(0)
    }

    /// Returns the UTC minute (`0..=59`).
    #[must_use]
    pub fn minute(self) -> u32 {
        u32::try_from(self.to_utc_datetime().minute()).unwrap_or(0)
    }

    /// Returns the UTC second (`0..=59`).
    #[must_use]
    pub fn second(self) -> u32 {
        u32::try_from(self.to_utc_datetime().second()).unwrap_or(0)
    }

    /// Returns the non-negative subsecond nanoseconds (`0..=999_999_999`) within the UTC second.
    #[must_use]
    pub fn subsec_nanos(self) -> u32 {
        u32::try_from(self.to_utc_datetime().subsec_nanosecond()).unwrap_or(0)
    }

    /// Returns `(iso_week_year, iso_week)` for the UTC calendar date.
    #[must_use]
    pub fn iso_week_year_and_week(self) -> (i32, u32) {
        let iso = self.date_utc().iso_week_date();
        (i32::from(iso.year()), u32::try_from(iso.week()).unwrap_or(1))
    }

    /// Floors subsecond fractional precision to whole seconds.
    #[must_use]
    pub fn trunc_secs(self) -> Self {
        Self::from_unix_secs(self.timestamp_secs()).unwrap_or(self)
    }

    /// Floors sub-millisecond fractional precision to whole milliseconds.
    #[must_use]
    pub fn trunc_millis(self) -> Self {
        Self::from_unix_millis(self.timestamp_millis()).unwrap_or(self)
    }

    /// Adds a [`SignedDuration`], returning `None` on overflow.
    #[must_use]
    pub fn checked_add(self, dur: SignedDuration) -> Option<Self> {
        self.0.checked_add(dur).ok().map(Self)
    }

    /// Subtracts a [`SignedDuration`], returning `None` on overflow.
    #[must_use]
    pub fn checked_sub(self, dur: SignedDuration) -> Option<Self> {
        self.0.checked_sub(dur).ok().map(Self)
    }

    /// Adds a [`SignedDuration`], saturating at [`Self::MAX`] or [`Self::MIN`] on overflow.
    #[must_use]
    pub fn saturating_add(self, dur: SignedDuration) -> Self {
        self.checked_add(dur)
            .unwrap_or_else(|| if dur < SignedDuration::ZERO { Self::MIN } else { Self::MAX })
    }

    /// Subtracts a [`SignedDuration`], saturating at [`Self::MIN`] or [`Self::MAX`] on overflow.
    #[must_use]
    pub fn saturating_sub(self, dur: SignedDuration) -> Self {
        self.checked_sub(dur)
            .unwrap_or_else(|| if dur < SignedDuration::ZERO { Self::MAX } else { Self::MIN })
    }

    /// Returns the signed duration from `earlier` to `self` (`self - earlier`).
    #[must_use]
    pub fn duration_since(self, earlier: Self) -> SignedDuration {
        self.0.duration_since(earlier.0)
    }

    /// Parses an RFC 3339 timestamp (with `Z` or whole-minute numeric offset in `-23:59..=+23:59`
    /// and no RFC 9557 `[...]` time zone annotations) into UTC.
    pub fn parse_rfc3339(raw: &str) -> Result<Self, ParseDateTimeError> {
        let pieces = TEMPORAL_PARSER
            .parse_pieces(raw)
            .map_err(|e| ParseDateTimeError::new(e.to_string()))?;
        if pieces.time_zone_annotation().is_some() {
            return Err(ParseDateTimeError::new(format!(
                "unexpected time zone annotation in RFC 3339 timestamp: {raw}"
            )));
        }
        let Some(time) = pieces.time() else {
            return Err(ParseDateTimeError::new(format!(
                "missing time component in RFC 3339 timestamp: {raw}"
            )));
        };
        let Some(offset) = pieces.to_numeric_offset() else {
            return Err(ParseDateTimeError::new(format!(
                "missing UTC offset in RFC 3339 timestamp: {raw}"
            )));
        };
        // RFC 3339 strictly bounds numeric offsets to whole minutes in -23:59..=+23:59
        // (whereas jiff's Temporal parser permits sub-minute offsets and up to ±25:59:59).
        if offset.seconds().abs() >= 86_400 || offset.seconds() % 60 != 0 {
            return Err(ParseDateTimeError::new(format!("RFC 3339 offset out of range: {raw}")));
        }
        let dt = pieces.date().to_datetime(time);
        offset.to_timestamp(dt).map(Self).map_err(|e| ParseDateTimeError::new(e.to_string()))
    }

    /// Trims `raw` and parses an RFC 3339 timestamp, returning `None` if blank or invalid.
    #[must_use]
    pub fn parse_rfc3339_trimmed(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        Self::parse_rfc3339(trimmed).ok()
    }

    /// Parses an optional trimmed RFC 3339 timestamp string.
    #[must_use]
    pub fn parse_rfc3339_opt(raw: Option<&str>) -> Option<Self> {
        raw.and_then(Self::parse_rfc3339_trimmed)
    }

    /// Parses a strict RFC 2822 timestamp with an explicit numeric offset or standard RFC 2822
    /// named zone (`UT`, `UTC`, `GMT`, `Z`, `EST`/`EDT`, `CST`/`CDT`, `MST`/`MDT`, `PST`/`PDT`).
    ///
    /// Rejects non-standard alphabetic zones (such as `BST`, `CET`, or arbitrary tokens) rather
    /// than silently coercing them to `-0000` per RFC 2822 §4.3 so callers with extended zone
    /// tables can handle them accurately and reject bogus inputs.
    #[must_use]
    pub fn parse_rfc2822_strict(raw: &str) -> Option<Self> {
        if !has_known_rfc2822_zone(raw) {
            return None;
        }
        RFC2822_PARSER.parse_timestamp(raw).ok().map(Self)
    }

    /// Parses either an RFC 3339 timestamp or a strict `YYYY-MM-DD` date (at `00:00:00Z`).
    #[must_use]
    pub fn parse_rfc3339_or_ymd(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        if let Ok(ts) = Self::parse_rfc3339(trimmed) {
            return Some(ts);
        }
        parse_ymd_date(trimmed).and_then(|date| Self::from_date_hms(date, 0, 0, 0))
    }

    /// Formats as RFC 3339 UTC with `+00:00` and `AutoSi` fractional precision (0, 3, 6, or 9
    /// digits), matching `sqlx-sqlite`'s legacy storage encoding and SQLite `DEFAULT` values.
    #[must_use]
    pub fn to_rfc3339(self) -> String {
        let prec = auto_si_precision(self.0);
        temporal::DateTimePrinter::new()
            .precision(Some(prec))
            .timestamp_with_offset_to_string(&self.0, Offset::UTC)
    }

    /// Formats as RFC 3339 UTC with `Z` and `AutoSi` fractional precision (0, 3, 6, or 9 digits),
    /// matching JSON wire serialization across HTTP and FFI.
    #[must_use]
    pub fn to_rfc3339_z(self) -> String {
        let prec = auto_si_precision(self.0);
        temporal::DateTimePrinter::new().precision(Some(prec)).timestamp_to_string(&self.0)
    }

    /// Formats as canonical whole-second RFC 3339 UTC (`YYYY-MM-DDTHH:MM:SSZ`), flooring
    /// subseconds so SQLite ASCII lexicographical ordering stays monotonic across Rust and Android.
    #[must_use]
    pub fn to_rfc3339_secs(self) -> String {
        let floored = self.trunc_secs();
        temporal::DateTimePrinter::new().precision(Some(0)).timestamp_to_string(&floored.0)
    }

    /// Formats the UTC calendar date as `YYYY-MM-DD`.
    #[must_use]
    pub fn to_ymd_string(self) -> String {
        self.date_utc().to_string()
    }

    /// Formats this UTC instant using a `strftime`-compatible format string.
    #[must_use]
    pub fn format_utc(self, fmt: &str) -> String {
        strtime::format(fmt, self.0).unwrap_or_else(|_| self.to_rfc3339_z())
    }
}

/// Formats a UTC timestamp into canonical whole-second RFC 3339 (`YYYY-MM-DDTHH:MM:SSZ`) so
/// SQLite ASCII lexicographical ordering stays monotonic across Rust and Android.
#[cfg(any(feature = "uniffi", test))]
#[must_use]
pub fn format_utc_datetime_secs(dt: UtcDateTime) -> String {
    dt.to_rfc3339_secs()
}

/// Returns a [`SignedDuration`] corresponding to `days` whole 24-hour days, saturating on overflow.
#[must_use]
pub const fn duration_days(days: i64) -> SignedDuration {
    SignedDuration::from_secs(days.saturating_mul(86_400))
}

/// Returns the signed calendar day difference `later - earlier`.
#[must_use]
pub fn days_between_dates(later: Date, earlier: Date) -> i64 {
    i64::from(later.since(earlier).map_or(0, |span| span.get_days()))
}

/// Parses a strict `YYYY-MM-DD` civil calendar date.
#[must_use]
pub fn parse_ymd_date(raw: &str) -> Option<Date> {
    let bytes = raw.as_bytes();
    if bytes.len() != 10
        || bytes[4] != b'-'
        || bytes[7] != b'-'
        || !bytes[..4].iter().all(u8::is_ascii_digit)
        || !bytes[5..7].iter().all(u8::is_ascii_digit)
        || !bytes[8..10].iter().all(u8::is_ascii_digit)
    {
        return None;
    }
    let y = raw[..4].parse::<i16>().ok()?;
    let m = raw[5..7].parse::<i8>().ok()?;
    let d = raw[8..10].parse::<i8>().ok()?;
    Date::new(y, m, d).ok()
}

/// Parses a SQLite text timestamp covering all legacy and current formats:
/// - RFC 3339 with `Z` or numeric offset (e.g. `2026-01-01T00:00:00Z`, `2026-01-01T00:00:00.123+00:00`)
/// - Space-separated with `Z` or numeric offset (e.g. `2026-01-01 00:00:00+00:00`, `2026-01-01 00:00:00Z`)
/// - Space-separated or `T`-separated without timezone, treated as UTC (e.g. SQLite `CURRENT_TIMESTAMP`
///   `2026-01-01 00:00:00`, `2026-01-01 00:00:00.123`, `2026-01-01 00:00`)
pub fn parse_sqlite_datetime_text(raw: &str) -> Result<UtcDateTime, String> {
    let trimmed = raw.trim();
    let pieces =
        TEMPORAL_PARSER.parse_pieces(trimmed).map_err(|_| format!("invalid datetime: {raw}"))?;
    if pieces.time_zone_annotation().is_some() {
        return Err(format!("invalid datetime: {raw}"));
    }
    let Some(time) = pieces.time() else {
        return Err(format!("invalid datetime: {raw}"));
    };
    let dt = pieces.date().to_datetime(time);
    let offset = match pieces.offset() {
        Some(poffset) => {
            let numeric = poffset.to_numeric_offset();
            if numeric.seconds().abs() >= 86_400 || numeric.seconds() % 60 != 0 {
                return Err(format!("invalid datetime: {raw}"));
            }
            numeric
        }
        None => Offset::UTC,
    };
    offset.to_timestamp(dt).map(UtcDateTime).map_err(|_| format!("invalid datetime: {raw}"))
}

fn has_known_rfc2822_zone(raw: &str) -> bool {
    let before_comment = raw.split('(').next().unwrap_or(raw);
    let Some(last_colon) = before_comment.rfind(':') else {
        return false;
    };
    let after_colon = &before_comment[last_colon + 1..];
    let after_digits = after_colon.trim_start_matches(|c: char| c.is_ascii_digit());
    let zone = after_digits.split_ascii_whitespace().next().unwrap_or("");
    let bytes = zone.as_bytes();
    if bytes.first().is_some_and(|&b| b == b'+' || b == b'-') {
        if bytes.len() != 5 || !bytes[1..].iter().all(u8::is_ascii_digit) {
            return false;
        }
        let hh = (bytes[1] - b'0') * 10 + (bytes[2] - b'0');
        let mm = (bytes[3] - b'0') * 10 + (bytes[4] - b'0');
        return hh <= 23 && mm <= 59;
    }
    matches!(
        zone.to_ascii_lowercase().as_str(),
        "ut" | "utc" | "gmt" | "z" | "est" | "edt" | "cst" | "cdt" | "mst" | "mdt" | "pst" | "pdt"
    )
}

fn auto_si_precision(ts: Timestamp) -> u8 {
    let nanos = Offset::UTC.to_datetime(ts).subsec_nanosecond();
    if nanos == 0 {
        0
    } else if nanos % 1_000_000 == 0 {
        3
    } else if nanos % 1_000 == 0 {
        6
    } else {
        9
    }
}

impl fmt::Debug for UtcDateTime {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.to_rfc3339_z())
    }
}

impl fmt::Display for UtcDateTime {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.to_rfc3339_z())
    }
}

impl FromStr for UtcDateTime {
    type Err = ParseDateTimeError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        Self::parse_rfc3339(s)
    }
}

impl From<Timestamp> for UtcDateTime {
    fn from(ts: Timestamp) -> Self {
        Self(ts)
    }
}

impl From<UtcDateTime> for Timestamp {
    fn from(dt: UtcDateTime) -> Self {
        dt.0
    }
}

impl Add<SignedDuration> for UtcDateTime {
    type Output = Self;

    fn add(self, rhs: SignedDuration) -> Self::Output {
        Self(self.0 + rhs)
    }
}

impl Sub<SignedDuration> for UtcDateTime {
    type Output = Self;

    fn sub(self, rhs: SignedDuration) -> Self::Output {
        Self(self.0 - rhs)
    }
}

impl Sub for UtcDateTime {
    type Output = SignedDuration;

    fn sub(self, rhs: Self) -> Self::Output {
        self.0.duration_since(rhs.0)
    }
}

impl Serialize for UtcDateTime {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(&self.to_rfc3339_z())
    }
}

impl<'de> Deserialize<'de> for UtcDateTime {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct UtcDateTimeVisitor;

        impl serde::de::Visitor<'_> for UtcDateTimeVisitor {
            type Value = UtcDateTime;

            fn expecting(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
                formatter.write_str("an RFC 3339 timestamp string")
            }

            fn visit_str<E: serde::de::Error>(self, value: &str) -> Result<Self::Value, E> {
                UtcDateTime::parse_rfc3339(value).map_err(E::custom)
            }
        }

        deserializer.deserialize_str(UtcDateTimeVisitor)
    }
}

#[cfg(feature = "ts")]
impl ts_rs::TS for UtcDateTime {
    type WithoutGenerics = Self;
    type OptionInnerType = Self;

    fn name(_: &ts_rs::Config) -> String {
        String::from("string")
    }

    fn inline(_: &ts_rs::Config) -> String {
        String::from("string")
    }
}

#[cfg(feature = "sqlx")]
mod sqlx_impl {
    use jiff::{SignedDuration, Timestamp};
    use sqlx::{
        Decode, Encode, Sqlite, Type, TypeInfo as _, ValueRef as _,
        encode::IsNull,
        error::BoxDynError,
        sqlite::{SqliteArgumentsBuffer, SqliteTypeInfo, SqliteValueRef},
    };

    use super::{UtcDateTime, parse_sqlite_datetime_text};

    impl Type<Sqlite> for UtcDateTime {
        fn type_info() -> SqliteTypeInfo {
            <str as Type<Sqlite>>::type_info()
        }

        fn compatible(ty: &SqliteTypeInfo) -> bool {
            matches!(ty.name(), "TEXT" | "DATETIME" | "INTEGER" | "INT" | "REAL")
        }
    }

    impl Encode<'_, Sqlite> for UtcDateTime {
        fn encode_by_ref(&self, buf: &mut SqliteArgumentsBuffer) -> Result<IsNull, BoxDynError> {
            Encode::<Sqlite>::encode(self.to_rfc3339(), buf)
        }
    }

    impl<'r> Decode<'r, Sqlite> for UtcDateTime {
        fn decode(value: SqliteValueRef<'r>) -> Result<Self, BoxDynError> {
            match value.type_info().name() {
                "TEXT" | "DATETIME" => {
                    let raw = <&str as Decode<Sqlite>>::decode(value)?;
                    parse_sqlite_datetime_text(raw).map_err(Into::into)
                }
                "INTEGER" | "INT" => {
                    let secs = <i64 as Decode<Sqlite>>::decode(value)?;
                    Ok(Self(Timestamp::from_second(secs)?))
                }
                "REAL" => {
                    let days = <f64 as Decode<Sqlite>>::decode(value)?;
                    decode_julian_days(days)
                }
                other => Err(format!("unsupported sqlite datetime column type: {other}").into()),
            }
        }
    }

    fn decode_julian_days(days: f64) -> Result<UtcDateTime, BoxDynError> {
        const EPOCH_IN_JULIAN_DAYS: f64 = 2_440_587.5;
        const SECONDS_PER_DAY: f64 = 86_400.0;

        let timestamp_secs = (days - EPOCH_IN_JULIAN_DAYS) * SECONDS_PER_DAY;
        if !timestamp_secs.is_finite() {
            return Err(format!("non-finite sqlite julian day: {days}").into());
        }
        let sdur = SignedDuration::try_from_secs_f64(timestamp_secs)?;
        Ok(UtcDateTime(Timestamp::from_duration(sdur)?))
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn rfc3339_auto_si_and_serde_parity() {
        let whole = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00Z").unwrap();
        let half = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.5Z").unwrap();
        let micros = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.12345Z").unwrap();
        let nanos = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.123456789Z").unwrap();

        assert_eq!(whole.to_rfc3339_z(), "2026-01-01T00:00:00Z");
        assert_eq!(whole.to_rfc3339(), "2026-01-01T00:00:00+00:00");
        assert_eq!(half.to_rfc3339_z(), "2026-01-01T00:00:00.500Z");
        assert_eq!(half.to_rfc3339(), "2026-01-01T00:00:00.500+00:00");
        assert_eq!(micros.to_rfc3339_z(), "2026-01-01T00:00:00.123450Z");
        assert_eq!(nanos.to_rfc3339_z(), "2026-01-01T00:00:00.123456789Z");

        // SQLite ASCII monotonic ordering with `+00:00` between whole-second and subsecond instants
        assert!(whole.to_rfc3339() < half.to_rfc3339());
        assert!(
            half.to_rfc3339()
                < UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.501Z").unwrap().to_rfc3339()
        );

        // JSON serde roundtrip
        let json = serde_json::to_string(&half).unwrap();
        assert_eq!(json, "\"2026-01-01T00:00:00.500Z\"");
        let parsed: UtcDateTime = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed, half);
    }

    #[test]
    fn pre_epoch_floor_and_truncation_semantics() {
        let pre = UtcDateTime::parse_rfc3339("1969-12-31T23:59:59.500999Z").unwrap();
        assert_eq!(pre.timestamp_secs(), -1);
        assert_eq!(pre.timestamp_millis(), -500);
        assert_eq!(pre.trunc_secs().to_rfc3339_z(), "1969-12-31T23:59:59Z");
        assert_eq!(pre.trunc_millis().to_rfc3339_z(), "1969-12-31T23:59:59.500Z");
        assert_eq!(pre.to_rfc3339_secs(), "1969-12-31T23:59:59Z");
        assert_eq!(UtcDateTime::YEAR_1.to_rfc3339_secs(), "0001-01-01T00:00:00Z");
    }

    #[test]
    fn parses_all_legacy_sqlite_text_formats() {
        let expected_whole = UtcDateTime::from_ymd_hms(2026, 1, 1, 0, 0, 0).unwrap();
        let expected_millis =
            UtcDateTime::from_unix_secs_nanos(expected_whole.timestamp_secs(), 123_000_000)
                .unwrap();
        let expected_micros =
            UtcDateTime::from_unix_secs_nanos(expected_whole.timestamp_secs(), 123_456_000)
                .unwrap();

        for raw in [
            "2026-01-01T00:00:00Z",
            "2026-01-01T00:00:00+00:00",
            "2026-01-01 00:00:00",
            "2026-01-01 00:00:00+00:00",
            "2026-01-01 00:00:00Z",
            "2026-01-01 00:00",
            "2026-01-01T00:00",
            "2026-01-01T02:00:00+02:00",
        ] {
            assert_eq!(
                parse_sqlite_datetime_text(raw).unwrap(),
                expected_whole,
                "failed for {raw}"
            );
        }

        assert_eq!(
            parse_sqlite_datetime_text("2026-01-01T00:00:00.123+00:00").unwrap(),
            expected_millis
        );
        assert_eq!(parse_sqlite_datetime_text("2026-01-01 00:00:00.123").unwrap(), expected_millis);
        assert_eq!(
            parse_sqlite_datetime_text("2026-01-01T00:00:00.123456Z").unwrap(),
            expected_micros
        );

        assert!(parse_sqlite_datetime_text("not-a-timestamp").is_err());
        assert!(parse_sqlite_datetime_text("2026-01-01").is_err());
    }

    #[test]
    fn parse_rfc3339_or_ymd_handles_dates_and_timestamps() {
        assert_eq!(
            UtcDateTime::parse_rfc3339_or_ymd("2026-05-01"),
            UtcDateTime::from_ymd_hms(2026, 5, 1, 0, 0, 0)
        );
        assert_eq!(
            UtcDateTime::parse_rfc3339_or_ymd("2026-05-01T12:30:00+02:00"),
            UtcDateTime::from_ymd_hms(2026, 5, 1, 10, 30, 0)
        );
        assert_eq!(UtcDateTime::parse_rfc3339_or_ymd("2026-02-30"), None);
        assert_eq!(UtcDateTime::parse_rfc3339_or_ymd(""), None);
    }

    #[test]
    fn rfc3339_enforces_2359_offset_bounds_and_rfc2822_strict_rejects_unknown_zones() {
        assert!(UtcDateTime::parse_rfc3339("2026-05-01T12:00:00+23:59").is_ok());
        assert!(UtcDateTime::parse_rfc3339("2026-05-01T12:00:00-23:59").is_ok());
        for bad in [
            "2026-05-01T12:00:00+24:00",
            "2026-05-01T12:00:00+25:00",
            "2026-05-01T12:00:00-24:00",
            "2026-05-01T12:00:00+02:00:30",
            "2026-05-01T12:00:00Z[America/New_York]",
            "2026-05-01T12:00:00+00:00[Bogus/Zone]",
            "2026-05-01",
        ] {
            assert!(UtcDateTime::parse_rfc3339(bad).is_err(), "parse_rfc3339 must reject {bad}");
            let json = serde_json::to_string(bad).unwrap();
            assert!(
                serde_json::from_str::<UtcDateTime>(&json).is_err(),
                "Deserialize must reject {bad}"
            );
        }
        // Non-string JSON tokens must be rejected by Deserialize.
        for bad_json in ["1700000000", "true", "null", "{}", "[]"] {
            assert!(
                serde_json::from_str::<UtcDateTime>(bad_json).is_err(),
                "Deserialize must reject JSON token {bad_json}"
            );
        }

        // SQLite text parser must never silently strip an overflowing or annotated offset.
        assert!(parse_sqlite_datetime_text("9999-12-31T23:59:59-01:00").is_err());
        assert!(parse_sqlite_datetime_text("2026-01-01T00:00:00Z[America/New_York]").is_err());
        assert!(parse_sqlite_datetime_text("2026-01-01T00:00:00+24:00").is_err());
        assert!(parse_sqlite_datetime_text("2026-01-01T00:00:00+02:00:30").is_err());

        assert_eq!(
            UtcDateTime::parse_rfc2822_strict("Fri, 01 May 2026 12:30:00 +0000"),
            UtcDateTime::from_ymd_hms(2026, 5, 1, 12, 30, 0)
        );
        assert_eq!(
            UtcDateTime::parse_rfc2822_strict("01 Jul 2026 12:00:00 EDT"),
            UtcDateTime::from_ymd_hms(2026, 7, 1, 16, 0, 0)
        );
        // Non-RFC-2822 zones and out-of-range ±HHMM offsets must return None.
        assert_eq!(UtcDateTime::parse_rfc2822_strict("01 Jul 2026 12:00:00 BST"), None);
        assert_eq!(UtcDateTime::parse_rfc2822_strict("5 Jan 2026 12:00:00 BOGUS"), None);
        assert_eq!(UtcDateTime::parse_rfc2822_strict("Fri, 01 May 2026 12:30:00 +2400"), None);
        assert_eq!(UtcDateTime::parse_rfc2822_strict("Fri, 01 May 2026 12:30:00 +2500"), None);
        assert_eq!(UtcDateTime::parse_rfc2822_strict("Fri, 01 May 2026 12:30:00 -2400"), None);
        assert_eq!(UtcDateTime::parse_rfc2822_strict("Fri, 01 May 2026 12:30:00 +0060"), None);
    }

    #[test]
    fn duration_days_saturating_arithmetic_and_format_utc_directives() {
        assert_eq!(duration_days(i64::MAX), SignedDuration::from_secs(i64::MAX));
        assert_eq!(duration_days(i64::MIN), SignedDuration::from_secs(i64::MIN));

        let sample = UtcDateTime::from_ymd_hms(2026, 5, 1, 12, 30, 0).unwrap();
        assert_eq!(sample.saturating_add(SignedDuration::from_secs(i64::MAX)), UtcDateTime::MAX);
        assert_eq!(sample.saturating_add(SignedDuration::from_secs(i64::MIN)), UtcDateTime::MIN);
        assert_eq!(sample.saturating_sub(SignedDuration::from_secs(i64::MAX)), UtcDateTime::MIN);
        assert_eq!(sample.saturating_sub(SignedDuration::from_secs(i64::MIN)), UtcDateTime::MAX);
        assert_eq!(
            UtcDateTime::MAX.saturating_add(SignedDuration::from_millis(1)),
            UtcDateTime::MAX
        );
        assert_eq!(
            UtcDateTime::MIN.saturating_sub(SignedDuration::from_millis(1)),
            UtcDateTime::MIN
        );

        // `format_utc` passes `Timestamp` so `%s`, `%z`, `%:z` all work cleanly in UTC.
        assert_eq!(sample.format_utc("%s"), sample.timestamp_secs().to_string());
        assert_eq!(sample.format_utc("%z"), "+0000");
        assert_eq!(sample.format_utc("%:z"), "+00:00");
    }
}
