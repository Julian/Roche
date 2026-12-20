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

/// Consumes an OSC/DCS/SOS/PM/APC control string until BEL (`\x07`) or ST (`\x1b\\` / `\u{009C}`).
fn consume_string_escape_sequence(chars: &mut std::iter::Peekable<std::str::Chars<'_>>) {
    while let Some(c) = chars.next() {
        match c {
            '\x07' | '\u{009C}' => break,
            '\x1b' if chars.peek() == Some(&'\\') => {
                chars.next();
                break;
            }
            _ => {}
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
            '\x1b' => match chars.peek().copied() {
                Some('[') => {
                    chars.next();
                    consume_csi_sequence(&mut chars);
                }
                Some(']' | 'P' | 'X' | '^' | '_') => {
                    chars.next();
                    consume_string_escape_sequence(&mut chars);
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
                }
                Some('\x30'..='\x7E') => {
                    chars.next();
                }
                _ => {}
            },
            '\u{009B}' => consume_csi_sequence(&mut chars),
            '\u{0090}' | '\u{0098}' | '\u{009D}' | '\u{009E}' | '\u{009F}' => {
                consume_string_escape_sequence(&mut chars);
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
}
