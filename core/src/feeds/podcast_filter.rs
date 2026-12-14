use std::collections::HashSet;

use crate::domain::PodcastFeedSettings;

/// Parses a podcast title filter string into normalized, deduplicated lowercase search terms.
///
/// Supports comma/newline-delimited terms, `AntennaPod`-style whitespace + `"quoted phrases"`,
/// and mixed forms (e.g. `interview, "deep dive" bonus` and `"deep, dive", trailer`):
/// - Splits outside double-quotes on `,`, `\n`, and `\r`.
/// - Comma/newline-delimited segments without quotes stay intact as multi-word phrases.
/// - Segments containing quotes (or inputs without comma/newline delimiters) are tokenized on
///   whitespace while preserving `"quoted phrases"` together (an unclosed trailing quote treats
///   the remainder as one phrase).
#[must_use]
pub fn parse_podcast_filter_terms(raw: &str) -> Vec<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }

    let mut terms = Vec::new();
    let mut seen = HashSet::new();
    let mut push_term = |candidate: &str| {
        let cleaned = candidate.trim();
        if cleaned.is_empty() {
            return;
        }
        let lower = cleaned.to_lowercase();
        if seen.insert(lower.clone()) {
            terms.push(lower);
        }
    };

    let mut segments: Vec<String> = Vec::new();
    let mut cur = String::new();
    let mut in_quotes = false;
    let mut saw_delimiter = false;
    for ch in trimmed.chars() {
        if ch == '"' {
            in_quotes = !in_quotes;
            cur.push(ch);
        } else if !in_quotes && matches!(ch, ',' | '\n' | '\r') {
            saw_delimiter = true;
            segments.push(std::mem::take(&mut cur));
        } else {
            cur.push(ch);
        }
    }
    segments.push(cur);

    for seg in &segments {
        let s = seg.trim();
        if s.is_empty() {
            continue;
        }
        if saw_delimiter && !s.contains('"') {
            push_term(s);
        } else {
            tokenize_space_and_quotes(s, &mut push_term);
        }
    }

    terms
}

fn tokenize_space_and_quotes(input: &str, push_term: &mut impl FnMut(&str)) {
    let mut in_quotes = false;
    let mut buf = String::new();
    for ch in input.chars() {
        if ch == '"' {
            if !buf.is_empty() {
                push_term(&buf);
                buf.clear();
            }
            in_quotes = !in_quotes;
        } else if ch.is_whitespace() && !in_quotes {
            if !buf.is_empty() {
                push_term(&buf);
                buf.clear();
            }
        } else {
            buf.push(ch);
        }
    }
    if !buf.is_empty() {
        push_term(&buf);
    }
}

/// Evaluates whether a newly polled podcast episode passes the feed's duration, include, and
/// exclude filters.
///
/// Rules:
/// - **Min duration**: rejects only when both `settings.min_duration_secs > 0` and
///   `duration_secs > 0` and `duration_secs < min_duration_secs` (missing/unknown durations pass).
/// - **Include filter**: OR semantics across parsed terms (case-insensitive substring on `title`).
/// - **Exclude filter**: OR semantics across parsed terms; takes precedence over include.
#[must_use]
pub fn matches_podcast_episode_filter(
    settings: &PodcastFeedSettings,
    title: &str,
    duration_secs: Option<i64>,
) -> bool {
    if let Some(min_secs) = settings.min_duration_secs.filter(|&m| m > 0)
        && let Some(dur) = duration_secs.filter(|&d| d > 0)
        && dur < min_secs
    {
        return false;
    }

    let title_lower = title.to_lowercase();
    let include_terms = parse_podcast_filter_terms(&settings.include_filter);
    if !include_terms.is_empty() && !include_terms.iter().any(|t| title_lower.contains(t.as_str()))
    {
        return false;
    }

    let exclude_terms = parse_podcast_filter_terms(&settings.exclude_filter);
    !exclude_terms.iter().any(|t| title_lower.contains(t.as_str()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_podcast_filter_terms_variants() {
        assert_eq!(parse_podcast_filter_terms(""), Vec::<String>::new());
        assert_eq!(parse_podcast_filter_terms("   \t\n  "), Vec::<String>::new());

        // Comma-separated with optional quotes and duplicates
        assert_eq!(
            parse_podcast_filter_terms(r#"  Interview, "Deep Dive" , bonus, INTERVIEW, "" "#),
            vec!["interview", "deep dive", "bonus"]
        );

        // Newline-separated
        assert_eq!(
            parse_podcast_filter_terms("Trailer\r\n\"Q&A Session\"\nbonus\n"),
            vec!["trailer", "q&a session", "bonus"]
        );

        // Space + quoted AntennaPod style
        assert_eq!(
            parse_podcast_filter_terms(r#"systems "deep dive" RUST "deep dive"  "#),
            vec!["systems", "deep dive", "rust"]
        );

        // Unclosed trailing quote treats remainder as one phrase
        assert_eq!(
            parse_podcast_filter_terms(r#"bonus "special guest episode"#),
            vec!["bonus", "special guest episode"]
        );

        // Comma-separated multi-word phrases without quotes remain intact
        assert_eq!(
            parse_podcast_filter_terms("interview, deep dive"),
            vec!["interview", "deep dive"]
        );

        // Mixed comma + quoted phrase + bare token
        assert_eq!(
            parse_podcast_filter_terms(r#"interview, "deep dive" bonus"#),
            vec!["interview", "deep dive", "bonus"]
        );

        // Quoted term containing a comma stays intact
        assert_eq!(
            parse_podcast_filter_terms(r#""deep, dive", trailer"#),
            vec!["deep, dive", "trailer"]
        );
        assert_eq!(parse_podcast_filter_terms(r#""deep, dive""#), vec!["deep, dive"]);
    }

    #[test]
    fn test_matches_podcast_episode_filter_rules() {
        let default_settings = PodcastFeedSettings::default();
        assert!(matches_podcast_episode_filter(&default_settings, "Any Episode", Some(10)));
        assert!(matches_podcast_episode_filter(&default_settings, "Any Episode", None));

        // Min duration: rejects strictly shorter, allows equal/longer and missing/zero duration
        let min_dur = PodcastFeedSettings { min_duration_secs: Some(600), ..Default::default() };
        assert!(!matches_podcast_episode_filter(&min_dur, "Short Trailer", Some(599)));
        assert!(matches_podcast_episode_filter(&min_dur, "Exact Length", Some(600)));
        assert!(matches_podcast_episode_filter(&min_dur, "Full Episode", Some(1800)));
        assert!(matches_podcast_episode_filter(&min_dur, "No Duration Tag", None));
        assert!(matches_podcast_episode_filter(&min_dur, "Zero Duration Tag", Some(0)));

        // Include OR semantics + Exclude precedence + case-insensitivity
        let filtered = PodcastFeedSettings {
            include_filter: r#"systems, "deep dive""#.to_owned(),
            exclude_filter: r#"trailer "bonus feed""#.to_owned(),
            min_duration_secs: Some(300),
            ..Default::default()
        };
        assert!(matches_podcast_episode_filter(&filtered, "SYSTEMS Programming #42", Some(900)));
        assert!(matches_podcast_episode_filter(&filtered, "A Deep Dive into SQLite", Some(900)));
        assert!(!matches_podcast_episode_filter(&filtered, "Unrelated Chat", Some(900)));
        // Exclude beats include
        assert!(!matches_podcast_episode_filter(&filtered, "Systems Trailer", Some(900)));
        assert!(!matches_podcast_episode_filter(
            &filtered,
            "Deep Dive (Bonus Feed Preview)",
            Some(900)
        ));
        // Min duration still applies
        assert!(!matches_podcast_episode_filter(&filtered, "Systems Quickie", Some(120)));
    }
}
