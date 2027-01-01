mod inline_text;
mod latex;
mod mathml;
#[cfg(test)]
mod tests;

pub(crate) use inline_text::normalize_feed_title_text;
pub use inline_text::{
    contains_reader_html_markup, normalize_feed_plain_text, normalize_plain_paragraphs,
    normalize_plain_text, normalize_title_text, render_inline_math_html,
    render_inline_math_styled_runs, should_heal_unnormalized_title, strip_inline_math_delimiters,
};
#[cfg(any(feature = "uniffi", test))]
pub(crate) use latex::render_latex_expr_styled_runs;
pub use mathml::render_latex_expr_to_mathml;
#[cfg(any(feature = "uniffi", test))]
pub(crate) use mathml::render_mathml_styled_runs;

const MAX_INLINE_MATH_LEN: usize = 240;
const MAX_DISPLAY_MATH_LEN: usize = 2048;
const MAX_MATH_DEPTH: usize = 16;

/// Vertical baseline shift for a styled inline-math text run.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MathScript {
    #[default]
    Normal,
    Subscript,
    Superscript,
}

/// Coalesced styled text run emitted by [`render_inline_math_styled_runs`] for rich-text UI
/// toolkits (e.g. Jetpack Compose `AnnotatedString`).
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct StyledMathRun {
    pub text: String,
    pub italic: bool,
    pub bold: bool,
    pub script: MathScript,
}

#[derive(Clone)]
enum MathNode {
    Mi(String, Option<&'static str>),
    Mn(String),
    Mo(String, bool),
    Mtext(String),
    Mspace(&'static str),
    Mrow(Vec<Self>),
    Msup(Box<Self>, Box<Self>),
    Msub(Box<Self>, Box<Self>),
    Msubsup(Box<Self>, Box<Self>, Box<Self>),
    Mfrac(Box<Self>, Box<Self>),
    Msqrt(Box<Self>),
    Mover(Box<Self>, &'static str),
}
