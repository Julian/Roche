use std::borrow::Cow;

/// Returns `true` for Unicode bidirectional overrides, isolates, marks, and line/paragraph
/// separators that can visually reorder or spoof terminal output.
#[must_use]
const fn is_bidi_or_invisible_format_char(ch: char) -> bool {
    matches!(
        ch,
        '\u{061C}'
            | '\u{200E}'
            | '\u{200F}'
            | '\u{2028}'..='\u{202E}'
            | '\u{2066}'..='\u{2069}'
            | '\u{FEFF}'
    )
}

/// Maps 8-bit ECMA-48 C1 sequence introducers/terminators to their 7-bit `ESC` equivalents so
/// UTF-8 `vte` / `strip-ansi-escapes` parses them identically to 7-bit escape sequences.
fn normalize_c1_escapes(input: &str) -> Cow<'_, str> {
    if !input.chars().any(|c| matches!(c, '\u{0090}' | '\u{0098}' | '\u{009B}'..='\u{009F}')) {
        return Cow::Borrowed(input);
    }
    let mut out = String::with_capacity(input.len() + 8);
    for ch in input.chars() {
        match ch {
            '\u{0090}' => out.push_str("\x1bP"),
            '\u{0098}' => out.push_str("\x1bX"),
            '\u{009B}' => out.push_str("\x1b["),
            '\u{009C}' => out.push_str("\x1b\\"),
            '\u{009D}' => out.push_str("\x1b]"),
            '\u{009E}' => out.push_str("\x1b^"),
            '\u{009F}' => out.push_str("\x1b_"),
            c => out.push(c),
        }
    }
    Cow::Owned(out)
}

/// Strips ANSI CSI/OSC/DCS/ESC escape sequences, ASCII/Unicode control characters, and Unicode
/// bidirectional override/isolate/mark characters before printing untrusted text to a terminal
/// or TUI buffer.
#[must_use]
pub fn sanitize_terminal_text(input: &str) -> String {
    let normalized = normalize_c1_escapes(input);
    let stripped = strip_ansi_escapes::strip_str(normalized.as_ref());
    stripped.chars().filter(|&c| !c.is_control() && !is_bidi_or_invisible_format_char(c)).collect()
}

#[cfg(test)]
mod tests {
    use super::sanitize_terminal_text;

    #[test]
    fn test_sanitize_terminal_text_strips_controls_ansi_and_bidi_overrides() {
        let malicious = concat!(
            "Safe\x1b[31mRed",
            "\x1b]8;;https://evil.example\x07Link\x1b]8;;\x1b\\",
            "\u{009B}1;32mGreen",
            "\x1b(B",
            "\u{202E}txt.exe\u{202C}",
            "\u{2066}LRI\u{2067}RLI\u{2068}FSI\u{2069}PDI",
            "\u{061C}\u{200E}\u{200F}\u{2028}\u{2029}\u{FEFF}",
            "\r\n\tTitle — こんにちは"
        );
        assert_eq!(
            sanitize_terminal_text(malicious),
            "SafeRedLinkGreentxt.exeLRIRLIFSIPDITitle — こんにちは"
        );
    }

    #[test]
    fn test_sanitize_terminal_text_handles_unterminated_and_interrupted_escape_sequences() {
        // ESC at EOF
        assert_eq!(sanitize_terminal_text("Hello\x1b"), "Hello");
        // Unterminated CSI at EOF and CSI interrupted by another CSI
        assert_eq!(sanitize_terminal_text("Hello\x1b[31"), "Hello");
        assert_eq!(sanitize_terminal_text("Hello\x1b[31\x1b[32mWorld"), "HelloWorld");
        // Unterminated OSC and DCS at EOF
        assert_eq!(sanitize_terminal_text("Hello\x1b]0;unterminated"), "Hello");
        assert_eq!(sanitize_terminal_text("Hello\x1bPunterminated"), "Hello");
        // Unterminated OSC terminated by CAN (\x18) or SUB (\x1a)
        assert_eq!(
            sanitize_terminal_text("\x1b]0;title\x18Hello\x1b]0;other\x1aWorld"),
            "HelloWorld"
        );
        // Unterminated OSC followed by CSI (7-bit and C1)
        assert_eq!(sanitize_terminal_text("\x1b]0;unterminated\x1b[31mHello"), "Hello");
        assert_eq!(sanitize_terminal_text("\u{009D}0;unterminated\x1b[31mHello"), "Hello");
        // Chained unterminated OSCs transition iteratively without recursion
        assert_eq!(sanitize_terminal_text("\x1b]0;first\x1b]0;second\x1b[31mDone"), "Done");
    }
}
