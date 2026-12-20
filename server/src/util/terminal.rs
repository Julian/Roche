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

/// Consumes an ECMA-48 CSI parameter/intermediate/final sequence after `\x1b[` or `\u{009B}`.
fn consume_csi_sequence(chars: &mut std::iter::Peekable<std::str::Chars<'_>>) {
    while let Some(&c) = chars.peek() {
        match c {
            '\x30'..='\x3F' | '\x20'..='\x2F' => {
                chars.next();
            }
            '\x40'..='\x7E' => {
                chars.next();
                break;
            }
            _ => break,
        }
    }
}

/// Consumes an OSC/DCS/SOS/PM/APC control string until BEL (`\x07`), CAN (`\x18`), SUB (`\x1a`),
/// C1 ST (`\u{009C}`), 7-bit ST (`\x1b\\`), or another `ESC` (`\x1b`) starting a new escape
/// sequence.
///
/// Returns `true` if a new `ESC` (not followed by `\\`) interrupted the control string so the
/// caller can iteratively parse that next escape sequence.
fn consume_string_escape_sequence(chars: &mut std::iter::Peekable<std::str::Chars<'_>>) -> bool {
    while let Some(c) = chars.next() {
        match c {
            '\x07' | '\x18' | '\x1a' | '\u{009C}' => return false,
            '\x1b' => {
                if chars.peek() == Some(&'\\') {
                    chars.next();
                    return false;
                }
                return true;
            }
            _ => {}
        }
    }
    false
}

/// Consumes a 7-bit escape sequence after `ESC` (`\x1b`), looping iteratively if an unterminated
/// OSC/DCS/SOS/PM/APC control string is interrupted by another `ESC`.
fn consume_escape_sequence(chars: &mut std::iter::Peekable<std::str::Chars<'_>>) {
    loop {
        match chars.peek().copied() {
            Some('[') => {
                chars.next();
                consume_csi_sequence(chars);
                return;
            }
            Some(']' | 'P' | 'X' | '^' | '_') => {
                chars.next();
                if !consume_string_escape_sequence(chars) {
                    return;
                }
            }
            Some('\x20'..='\x2F') => {
                while let Some(&c) = chars.peek() {
                    if ('\x20'..='\x2F').contains(&c) {
                        chars.next();
                    } else {
                        if ('\x30'..='\x7E').contains(&c) {
                            chars.next();
                        }
                        break;
                    }
                }
                return;
            }
            Some('\x30'..='\x7E') => {
                chars.next();
                return;
            }
            _ => return,
        }
    }
}

/// Strips ANSI CSI/OSC/DCS/ESC escape sequences, ASCII/Unicode control characters, and Unicode
/// bidirectional override/isolate/mark characters before printing untrusted text to a terminal
/// or TUI buffer.
#[must_use]
pub fn sanitize_terminal_text(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            '\x1b' => consume_escape_sequence(&mut chars),
            '\u{009B}' => consume_csi_sequence(&mut chars),
            '\u{0090}' | '\u{0098}' | '\u{009D}' | '\u{009E}' | '\u{009F}' => {
                if consume_string_escape_sequence(&mut chars) {
                    consume_escape_sequence(&mut chars);
                }
            }
            c if c.is_control() || is_bidi_or_invisible_format_char(c) => {}
            c => out.push(c),
        }
    }
    out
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
