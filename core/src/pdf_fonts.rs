/// Coarse typographic classification of a PDF font name (from a PDF `/BaseFont` entry or
/// Poppler `pdftohtml -xml` `<fontspec family="...">`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum PdfFontKind {
    #[default]
    Roman,
    MathItalic,
    MathSymbol,
    BlackboardBold,
    Bold,
    TextItalic,
    Mono,
}

impl PdfFontKind {
    /// Returns `true` when this font represents mathematical variables, symbols, or blackboard bold.
    #[must_use]
    pub const fn is_math(self) -> bool {
        matches!(self, Self::MathItalic | Self::MathSymbol | Self::BlackboardBold)
    }
}

/// Classifies a PDF `/BaseFont` or `pdftohtml` font family name into a [`PdfFontKind`], stripping
/// any 6-uppercase-letter subset prefix (e.g. `ENDZGJ+CMMI12` -> `CMMI12`).
#[must_use]
pub fn classify_pdf_font_name(name: &str) -> PdfFontKind {
    let stripped = match name.split_once('+') {
        Some((tag, rest)) if tag.len() == 6 && tag.bytes().all(|b| b.is_ascii_uppercase()) => rest,
        _ => name,
    };
    let lower = stripped.to_ascii_lowercase();
    if lower.contains("msbm")
        || lower.contains("bbold")
        || lower.contains("dsrom")
        || lower.contains("mathbb")
    {
        return PdfFontKind::BlackboardBold;
    }
    if lower.contains("cmmi")
        || lower.contains("lmmi")
        || lower.contains("mathitalic")
        || lower.contains("math-italic")
        || lower.contains("mathit")
        || lower.contains("mtmi")
        || lower.contains("txmi")
        || lower.contains("pxmi")
        || lower.contains("newtxmi")
        || lower.contains("zplmmi")
        || lower.contains("eurm")
    {
        return PdfFontKind::MathItalic;
    }
    if lower.contains("cmsy")
        || lower.contains("cmex")
        || lower.contains("lmsy")
        || lower.contains("lmex")
        || lower.contains("msam")
        || lower.contains("mtsy")
        || lower.contains("txsy")
        || lower.contains("pxsy")
        || lower.contains("mathsym")
        || lower.contains("eusm")
        || lower.contains("wasy")
        || lower == "symbol"
    {
        return PdfFontKind::MathSymbol;
    }
    if lower.contains("cmti")
        || lower.contains("cmsl")
        || lower.contains("lmti")
        || lower.contains("italic")
        || lower.contains("oblique")
        || lower.contains("slant")
    {
        return PdfFontKind::TextItalic;
    }
    if lower.contains("cmbx")
        || lower.contains("lmbx")
        || lower.contains("bold")
        || lower.contains("black")
        || lower.contains("heavy")
        || lower.contains("demi")
    {
        return PdfFontKind::Bold;
    }
    if lower.contains("cmtt")
        || lower.contains("lmtt")
        || lower.contains("mono")
        || lower.contains("courier")
        || lower.contains("consolas")
    {
        return PdfFontKind::Mono;
    }
    PdfFontKind::Roman
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_subsetted_and_plain_pdf_fonts() {
        assert_eq!(classify_pdf_font_name("ABCDEF+MSBM10"), PdfFontKind::BlackboardBold);
        assert_eq!(classify_pdf_font_name("ENDZGJ+CMMI12"), PdfFontKind::MathItalic);
        assert_eq!(classify_pdf_font_name("XYZABC+CMSY10"), PdfFontKind::MathSymbol);
        assert_eq!(classify_pdf_font_name("Symbol"), PdfFontKind::MathSymbol);
        assert_eq!(classify_pdf_font_name("GJXXPT+CMTI10"), PdfFontKind::TextItalic);
        assert_eq!(classify_pdf_font_name("XERXVS+CMBX10"), PdfFontKind::Bold);
        assert_eq!(classify_pdf_font_name("CMTT10"), PdfFontKind::Mono);
        assert_eq!(classify_pdf_font_name("FRQZFX+CMR17"), PdfFontKind::Roman);

        assert!(PdfFontKind::MathItalic.is_math());
        assert!(PdfFontKind::MathSymbol.is_math());
        assert!(PdfFontKind::BlackboardBold.is_math());
        assert!(!PdfFontKind::TextItalic.is_math());
        assert!(!PdfFontKind::Roman.is_math());
    }
}
