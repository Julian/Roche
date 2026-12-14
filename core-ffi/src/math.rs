// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::math::{
    MathScript, StyledMathRun, render_inline_math_styled_runs, render_latex_expr_styled_runs,
    strip_inline_math_delimiters,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMathScript {
    Normal,
    Subscript,
    Superscript,
}

impl From<MathScript> for FfiMathScript {
    fn from(script: MathScript) -> Self {
        match script {
            MathScript::Normal => Self::Normal,
            MathScript::Subscript => Self::Subscript,
            MathScript::Superscript => Self::Superscript,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiStyledMathRun {
    pub text: String,
    pub italic: bool,
    pub bold: bool,
    pub script: FfiMathScript,
}

impl From<StyledMathRun> for FfiStyledMathRun {
    fn from(run: StyledMathRun) -> Self {
        Self {
            text: run.text,
            italic: run.italic,
            bold: run.bold,
            script: FfiMathScript::from(run.script),
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn math_strip_inline_delimiters(text: String) -> String {
    strip_inline_math_delimiters(&text)
}

#[uniffi::export]
#[must_use]
pub fn math_render_inline_styled_runs(text: String) -> Vec<FfiStyledMathRun> {
    render_inline_math_styled_runs(&text).into_iter().map(FfiStyledMathRun::from).collect()
}

#[uniffi::export]
#[must_use]
pub fn math_render_latex_expr_styled_runs(raw_latex: String) -> Vec<FfiStyledMathRun> {
    render_latex_expr_styled_runs(&raw_latex).into_iter().map(FfiStyledMathRun::from).collect()
}

#[cfg(test)]
mod tests {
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
        assert!(runs.iter().any(|r| r.text == "2" && r.script == FfiMathScript::Subscript));
        assert!(runs.iter().any(|r| r.text == "2" && r.script == FfiMathScript::Superscript));
        assert!(runs.iter().any(|r| r.text == "o" && r.italic));
        assert!(runs.iter().all(|r| !(r.italic && r.text.contains("log"))));

        let latex_runs = math_render_latex_expr_styled_runs(r"p \geq 17 + x^\top".to_owned());
        let latex_text: String = latex_runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(latex_text, "p ≥ 17+x⊤");
        assert!(latex_runs.iter().any(|r| r.text == "p" && r.italic));
        assert!(latex_runs.iter().any(|r| r.text == "⊤" && r.script == FfiMathScript::Superscript));
    }
}
