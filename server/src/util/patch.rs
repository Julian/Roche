use std::ops::Deref;

use serde::{Deserialize, Deserializer};

/// Tri-state JSON PATCH field distinguishing omitted ([`Patch::Unchanged`]), explicit `null`
/// ([`Patch::Clear`]), and an explicit value ([`Patch::Set`]).
///
/// Pair with `#[serde(default)]` on deserialized request structs so omitted JSON properties
/// deserialize to `Patch::Unchanged`, explicit `null` deserializes to `Patch::Clear`, and any
/// concrete value deserializes to `Patch::Set(value)`.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub enum Patch<T> {
    #[default]
    Unchanged,
    Clear,
    Set(T),
}

impl<T> Patch<T> {
    #[must_use]
    pub const fn is_unchanged(&self) -> bool {
        matches!(self, Self::Unchanged)
    }

    #[must_use]
    pub fn as_deref(&self) -> Patch<&T::Target>
    where
        T: Deref,
    {
        match self {
            Self::Unchanged => Patch::Unchanged,
            Self::Clear => Patch::Clear,
            Self::Set(val) => Patch::Set(&**val),
        }
    }

    #[must_use]
    pub fn apply_or(self, existing: Option<T>) -> Option<T> {
        match self {
            Self::Unchanged => existing,
            Self::Clear => None,
            Self::Set(val) => Some(val),
        }
    }
}

impl<'de, T: Deserialize<'de>> Deserialize<'de> for Patch<T> {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: Deserializer<'de>,
    {
        Ok(Option::<T>::deserialize(deserializer)?.map_or(Self::Clear, Self::Set))
    }
}

#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use super::Patch;

    #[derive(Debug, Default, Deserialize, PartialEq, Eq)]
    struct SamplePatch {
        #[serde(default)]
        name: Patch<String>,
        #[serde(default)]
        year: Patch<i32>,
    }

    #[test]
    fn patch_distinguishes_omitted_null_and_value() {
        let omitted: SamplePatch = serde_json::from_str("{}").expect("omitted");
        assert_eq!(omitted, SamplePatch { name: Patch::Unchanged, year: Patch::Unchanged });

        let cleared: SamplePatch =
            serde_json::from_str(r#"{"name":null,"year":null}"#).expect("cleared");
        assert_eq!(cleared, SamplePatch { name: Patch::Clear, year: Patch::Clear });

        let set: SamplePatch = serde_json::from_str(r#"{"name":"Ada","year":2026}"#).expect("set");
        assert_eq!(set, SamplePatch { name: Patch::Set("Ada".to_owned()), year: Patch::Set(2026) });
    }

    #[test]
    fn patch_rejects_invalid_field_type() {
        let err = serde_json::from_str::<SamplePatch>(r#"{"year":"bad"}"#)
            .expect_err("non-integer year must fail deserialization");
        assert!(err.is_data(), "expected JSON data error, got: {err}");
    }
}
