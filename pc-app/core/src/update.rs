//! Asks GitHub for the newest released version. Only when the user presses the button.

use std::io;

use crate::win;

/// Where the user downloads a newer version. Fixed: nothing from the network decides what opens.
pub const DOWNLOAD_PAGE: &str = "https://github.com/naumovskimm-stack/WireLess/releases/latest";
const HOST: &str = "api.github.com";
const PATH: &str = "/repos/naumovskimm-stack/WireLess/releases/latest";

/// The newest released version if it is later than `current`, None if `current` is up to date.
pub fn check(current: &str) -> io::Result<Option<String>> {
    newer(&win::https_get(HOST, PATH, 1 << 20)?, current)
}

fn newer(answer: &[u8], current: &str) -> io::Result<Option<String>> {
    let release: serde_json::Value = serde_json::from_slice(answer)?;
    let unreadable = || io::Error::other("no version in the answer");
    let tag = release["tag_name"].as_str().ok_or_else(unreadable)?;
    let found = numbers(tag).ok_or_else(unreadable)?;
    let ours = numbers(current).ok_or_else(unreadable)?;
    Ok((found > ours).then(|| format!("{}.{}.{}", found.0, found.1, found.2)))
}

/// `1.2.3` or `v1.2.3`.
fn numbers(version: &str) -> Option<(u32, u32, u32)> {
    let mut parts = version.strip_prefix('v').unwrap_or(version).split('.').map(|p| p.parse().ok());
    let three = (parts.next()??, parts.next()??, parts.next()??);
    parts.next().is_none().then_some(three)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_later_release_is_an_update() {
        let answer = br#"{"tag_name":"v1.0.10"}"#;
        assert_eq!(newer(answer, "1.0.9").unwrap().as_deref(), Some("1.0.10"));
        assert_eq!(newer(answer, "1.0.10").unwrap(), None);
        assert_eq!(newer(answer, "1.1.0").unwrap(), None);
    }

    #[test]
    fn an_answer_without_a_version_is_an_error() {
        for answer in [&br#"{"message":"Not Found"}"#[..], br#"{"tag_name":"nightly"}"#, b"<html>"] {
            assert!(newer(answer, "1.0.0").is_err());
        }
    }

    #[test]
    #[ignore = "asks GitHub"]
    fn github_answers() {
        assert!(check("0.0.0").unwrap().is_some());
    }
}
