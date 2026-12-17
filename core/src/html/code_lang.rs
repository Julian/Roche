use super::dom::DomElement;

const MAX_LANGUAGE_TOKEN_LEN: usize = 32;

/// Canonical language IDs enabled in Roche's curated syntax-highlighting grammar set.
const SUPPORTED_HIGHLIGHT_LANGUAGES: &[&str] = &[
    "bash",
    "c",
    "cpp",
    "css",
    "diff",
    "go",
    "html",
    "java",
    "javascript",
    "json",
    "kotlin",
    "markdown",
    "python",
    "rust",
    "sql",
    "toml",
    "tsx",
    "typescript",
    "xml",
    "yaml",
];

fn is_valid_raw_language_token(raw: &str) -> bool {
    !raw.is_empty()
        && raw.len() <= MAX_LANGUAGE_TOKEN_LEN
        && raw.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'+' | b'#' | b'-'))
}

/// Validates and canonicalizes a raw code language identifier (e.g. `rs` -> `rust`, `py` ->
/// `python`, `c++` -> `cpp`) strictly within `[a-z0-9_+#-]{1,32}`.
#[must_use]
fn canonicalize_code_language(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if !is_valid_raw_language_token(trimmed) {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let canonical = match lower.as_str() {
        "rs" | "rust" => "rust",
        "py" | "py3" | "python" | "python3" => "python",
        "ts" | "mts" | "cts" | "typescript" => "typescript",
        "js" | "mjs" | "cjs" | "jsx" | "javascript" => "javascript",
        "tsx" => "tsx",
        "kt" | "kts" | "kotlin" => "kotlin",
        "java" => "java",
        "c" | "h" => "c",
        "cpp" | "c++" | "cxx" | "cc" | "hpp" | "hh" | "hxx" => "cpp",
        "go" | "golang" => "go",
        "bash" | "sh" | "shell" | "zsh" => "bash",
        "sql" | "sqlite" | "postgres" | "postgresql" | "mysql" => "sql",
        "json" | "jsonc" => "json",
        "toml" => "toml",
        "yaml" | "yml" => "yaml",
        "html" | "htm" => "html",
        "css" => "css",
        "xml" | "svg" | "xsl" | "xslt" => "xml",
        "diff" | "patch" => "diff",
        "md" | "mdx" | "markdown" => "markdown",
        _ => return Some(lower),
    };
    Some(canonical.to_owned())
}

/// Returns `true` when `canonical_lang` is in Roche's curated syntax-highlighting grammar set.
#[must_use]
pub fn is_supported_highlight_language(canonical_lang: &str) -> bool {
    SUPPORTED_HIGHLIGHT_LANGUAGES.contains(&canonical_lang)
}

/// Extracts and canonicalizes a `language-*` / `lang-*` / `highlight-source-*` class hint from a
/// whitespace-separated HTML `class` attribute.
#[must_use]
pub fn extract_language_hint_from_class(class_attr: &str) -> Option<String> {
    for raw_tok in class_attr.split_whitespace() {
        let lower = raw_tok.to_ascii_lowercase();
        let candidate = lower
            .strip_prefix("language-")
            .or_else(|| lower.strip_prefix("lang-"))
            .or_else(|| lower.strip_prefix("highlight-source-"))
            .or_else(|| lower.strip_prefix("brush:"));
        if let Some(raw_lang) = candidate
            && let Some(canon) = canonicalize_code_language(raw_lang)
        {
            return Some(canon);
        }
    }
    None
}

/// Extracts a canonical code language hint from an element's `class`, `data-lang`, or
/// `data-language` attributes.
#[must_use]
pub(super) fn extract_language_hint_from_element(el: &DomElement) -> Option<String> {
    if let Some(cls) = el.attr("class")
        && let Some(lang) = extract_language_hint_from_class(cls)
    {
        return Some(lang);
    }
    for attr in ["data-lang", "data-language"] {
        if let Some(raw) = el.attr(attr)
            && let Some(lang) = canonicalize_code_language(raw)
        {
            return Some(lang);
        }
    }
    None
}

/// Normalizes an untrusted `code` element `class` attribute into a single strictly whitelisted
/// `language-<norm>` class token, dropping any other classes.
#[must_use]
pub(super) fn normalize_code_class_attr(class_attr: &str) -> Option<String> {
    extract_language_hint_from_class(class_attr).map(|lang| format!("language-{lang}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn language_hint_normalization_and_validation() {
        assert_eq!(extract_language_hint_from_class("hljs language-rs"), Some("rust".to_owned()));
        assert_eq!(extract_language_hint_from_class("lang-py3"), Some("python".to_owned()));
        assert_eq!(extract_language_hint_from_class("language-c++"), Some("cpp".to_owned()));
        assert_eq!(
            extract_language_hint_from_class("highlight-source-ts"),
            Some("typescript".to_owned())
        );
        assert_eq!(normalize_code_class_attr("evil lang-sh other"), Some("language-bash".into()));
        assert_eq!(extract_language_hint_from_class("language-bad!chars"), None);
        assert_eq!(extract_language_hint_from_class("language-"), None);
        assert_eq!(extract_language_hint_from_class(&format!("language-{}", "a".repeat(33))), None);
        assert_eq!(extract_language_hint_from_class("plain-class no-hint"), None);
    }
}
