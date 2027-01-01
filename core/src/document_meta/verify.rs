use super::{
    ExtractedDocumentMetadata,
    external_apis::CrossrefWorkCandidate,
    title::{
        count_author_surname_overlap, is_spurious_auxiliary_title, normalize_title_tokens,
        title_main_part_matches, token_f1,
    },
};

/// Verifies whether a Crossref work record matches the expected paper title, authors, and year,
/// rejecting proceedings containers, cited works, and unrelated papers with similar keywords.
#[must_use]
pub fn crossref_work_matches_paper(
    expected_title: &str,
    expected_authors: &[String],
    expected_year: Option<i32>,
    candidate: &CrossrefWorkCandidate,
) -> bool {
    score_crossref_candidate(expected_title, expected_authors, expected_year, candidate).is_some()
}

/// Selects the highest-confidence verified Crossref match for a paper, preferring published
/// journal/conference DOIs over preprints when both match cleanly.
#[must_use]
pub fn select_verified_crossref_match<'a>(
    expected_title: &str,
    expected_authors: &[String],
    expected_year: Option<i32>,
    candidates: &'a [CrossrefWorkCandidate],
) -> Option<&'a CrossrefWorkCandidate> {
    candidates
        .iter()
        .filter_map(|cand| {
            let score =
                score_crossref_candidate(expected_title, expected_authors, expected_year, cand)?;
            Some((score, cand))
        })
        .max_by_key(|(score, _)| *score)
        .map(|(_, cand)| cand)
}

/// Returns `true` when an arXiv metadata record matches an expected paper's title and authors.
#[must_use]
pub fn document_metadata_matches_paper(
    expected_title: &str,
    expected_authors: &[String],
    expected_year: Option<i32>,
    candidate_title: Option<&str>,
    candidate_authors: &[String],
    candidate_year: Option<i32>,
) -> bool {
    let synth = CrossrefWorkCandidate {
        metadata: ExtractedDocumentMetadata {
            title: candidate_title.map(ToOwned::to_owned),
            authors: candidate_authors.to_vec(),
            release_year: candidate_year,
            ..ExtractedDocumentMetadata::default()
        },
        work_type: None,
    };
    score_crossref_candidate(expected_title, expected_authors, expected_year, &synth).is_some()
}

/// Composite match priority tuple:
/// `(not_preprint, exact_title, author_matches, f1_milli, well_formed_authors, year_closeness)`.
fn score_crossref_candidate(
    expected_title: &str,
    expected_authors: &[String],
    expected_year: Option<i32>,
    candidate: &CrossrefWorkCandidate,
) -> Option<(u8, u8, usize, u32, u8, i32)> {
    if candidate.is_container_or_auxiliary_type() {
        return None;
    }
    let cand_title = candidate.metadata.title.as_deref()?;
    if is_spurious_auxiliary_title(expected_title, cand_title) {
        return None;
    }
    let exp_tokens = normalize_title_tokens(expected_title);
    let cand_tokens = normalize_title_tokens(cand_title);
    if exp_tokens.is_empty() || cand_tokens.is_empty() {
        return None;
    }

    let exact_full = exp_tokens == cand_tokens;
    let main_title_match = title_main_part_matches(expected_title, cand_title);
    let f1 = token_f1(&exp_tokens, &cand_tokens);

    let author_overlap =
        count_author_surname_overlap(expected_authors, &candidate.metadata.authors);
    let both_have_authors = !expected_authors.is_empty() && !candidate.metadata.authors.is_empty();
    if both_have_authors && author_overlap == 0 {
        return None;
    }

    let year_delta = match (expected_year, candidate.metadata.release_year) {
        (Some(ey), Some(cy)) => Some((ey - cy).abs()),
        _ => None,
    };
    let max_year_delta = if exact_full || (main_title_match && author_overlap > 0) { 6 } else { 3 };
    if year_delta.is_some_and(|d| d > max_year_delta) {
        return None;
    }

    let title_ok = if both_have_authors {
        exact_full
            || (f1 >= 0.80)
            || (main_title_match && f1 >= 0.45)
            || (author_overlap >= 2 && f1 >= 0.72)
    } else {
        exact_full || f1 >= 0.92
    };
    if !title_ok {
        return None;
    }

    #[expect(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let f1_milli = (f1 * 1000.0).round() as u32;
    let not_preprint = u8::from(!candidate.is_preprint());
    let exact_flag = u8::from(exact_full);
    // Prefer primary records with proper full author names (`"Longqi Yang"`) over secondary
    // digest/yearbook records with inverted single-letter family fields (`"Yang L"`).
    let well_formed_authors = u8::from(candidate.metadata.authors.iter().any(|a| {
        a.split_whitespace()
            .last()
            .is_some_and(|tok| tok.chars().filter(|c| c.is_alphabetic()).count() >= 2)
    }));
    let year_closeness = -year_delta.unwrap_or(2);
    Some((not_preprint, exact_flag, author_overlap, f1_milli, well_formed_authors, year_closeness))
}
