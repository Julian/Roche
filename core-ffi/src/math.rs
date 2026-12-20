// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::math::{
    StyledMathRun, normalize_feed_plain_text, normalize_plain_paragraphs, normalize_plain_text,
    normalize_title_text, render_inline_math_styled_runs, should_heal_unnormalized_title,
    strip_inline_math_delimiters,
};

#[uniffi::export]
#[must_use]
pub fn math_strip_inline_delimiters(text: String) -> String {
    strip_inline_math_delimiters(&text)
}

#[uniffi::export]
#[must_use]
pub fn math_render_inline_styled_runs(text: String) -> Vec<StyledMathRun> {
    render_inline_math_styled_runs(&text)
}

#[uniffi::export]
#[must_use]
pub fn math_normalize_title_text(raw: String) -> String {
    normalize_title_text(&raw)
}

#[uniffi::export]
#[must_use]
pub fn math_normalize_plain_text(raw: String) -> String {
    normalize_plain_text(&raw)
}

#[uniffi::export]
#[must_use]
pub fn math_normalize_feed_plain_text(raw: String) -> String {
    normalize_feed_plain_text(&raw)
}

#[uniffi::export]
#[must_use]
pub fn math_normalize_plain_paragraphs(raw: String) -> String {
    normalize_plain_paragraphs(&raw)
}

#[uniffi::export]
#[must_use]
pub fn math_should_heal_unnormalized_title(
    existing_title: String,
    candidate_title: String,
) -> bool {
    should_heal_unnormalized_title(&existing_title, &candidate_title)
}

#[cfg(test)]
mod tests {
    use roche_core::math::MathScript;

    use super::*;

    #[test]
    fn test_math_ffi_strip_and_styled_runs() {
        assert_eq!(
            math_strip_inline_delimiters(
                r"On the recently proposed $o(n \log n)$ integer multiplication algorithm"
                    .to_owned()
            ),
            "On the recently proposed o(n log n) integer multiplication algorithm"
        );
        assert_eq!(
            math_strip_inline_delimiters("Costs $5 and $10 per seat".to_owned()),
            "Costs $5 and $10 per seat"
        );

        let runs = math_render_inline_styled_runs(
            r"Price \$5, CO<sub>2</sub>, and $o(n \log^2 n)$".to_owned(),
        );
        let text: String = runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(text, "Price $5, CO2, and o(n log2 n)");
        assert!(runs.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
        assert!(runs.iter().any(|r| r.text == "2" && r.script == MathScript::Superscript));
        assert!(runs.iter().any(|r| r.text == "o" && r.italic));
        assert!(runs.iter().all(|r| !(r.italic && r.text.contains("log"))));

        assert_eq!(
            math_normalize_title_text(
                r#"<span class="j"><i>Nature</i></span> &mdash; H<sub>2</sub>O"#.to_owned()
            ),
            "<i>Nature</i> — H<sub>2</sub>O"
        );
        assert_eq!(
            math_normalize_plain_text("<i>Nature</i> &amp; &alpha;".to_owned()),
            "Nature & α"
        );
        assert_eq!(
            math_normalize_feed_plain_text("&lt;i&gt;Nature&lt;/i&gt; Feed".to_owned()),
            "Nature Feed"
        );
        assert_eq!(
            math_normalize_plain_paragraphs(
                "First <i>para</i>\r\n  \r\nSecond para with Vec<T>".to_owned()
            ),
            "First para\n\nSecond para with Vec<T>"
        );
        assert!(math_should_heal_unnormalized_title(
            "Vec<I> in Nature".to_owned(),
            "Vec<I> in <i>Nature</i>".to_owned()
        ));
        assert!(!math_should_heal_unnormalized_title(
            "XSS via &lt;script&gt;alert(1)&lt;/script&gt; in JS".to_owned(),
            "XSS via in JS".to_owned()
        ));
    }
}
