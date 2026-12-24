//! Nicknames: the short name a device the user added goes by on this phone,
//! the `homelab` of `homelab.fips`.
//!
//! A nickname is fips's own `alias` in the peer's config entry, which its
//! `.fips` responder answers for. So it is a valid host name, it is known on
//! this phone only, and it works from the node's next start on. fips lets the
//! last of two equal names win without a word, so a clash is settled here.

use crate::config::SavedPeer;

/// Longest name a number is put behind, well inside a host name's 63.
const LONGEST: usize = 40;

/// `name` as the device `npub` can have it: itself, or `name2`, `name3`, …
/// when another device or a public node has it. Or why it is no name.
pub fn free(peers: &[SavedPeer], npub: &str, name: &str) -> Result<String, String> {
    let name = name.trim();
    fips::hosts::validate_hostname(name)
        .map_err(|_| "a nickname is made of letters, numbers and dashes")?;
    let taken = |name: &str| {
        let public = crate::bootstrap::RECOMMENDED.iter().map(|r| r.name);
        let others = peers.iter().filter(|p| p.npub != npub);
        others
            .filter_map(|p| p.alias.as_deref())
            .chain(public)
            .any(|t| t.eq_ignore_ascii_case(name))
    };
    if !taken(name) {
        return Ok(name.to_string());
    }
    // ASCII, checked above, so any cut is a character's.
    let base = &name[..name.len().min(LONGEST)];
    Ok((2..)
        .map(|n| format!("{base}{n}"))
        .find(|name| !taken(name))
        .expect("the peers are finite"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn device(npub: &str, alias: &str) -> SavedPeer {
        SavedPeer {
            npub: npub.into(),
            addr: None,
            device: true,
            alias: Some(alias.into()),
        }
    }

    #[test]
    fn a_free_name_is_kept_as_typed() {
        assert_eq!(free(&[], "a", " HomeLab ").unwrap(), "HomeLab");
    }

    #[test]
    fn a_taken_name_gets_the_first_free_number() {
        let peers = [device("a", "homelab"), device("b", "homelab2")];
        assert_eq!(free(&peers, "c", "HomeLab").unwrap(), "HomeLab3");
        // Its own name is not taken from it.
        assert_eq!(free(&peers, "a", "homelab").unwrap(), "homelab");
    }

    #[test]
    fn a_public_nodes_name_is_taken() {
        let name = crate::bootstrap::RECOMMENDED[0].name;
        assert_eq!(free(&[], "a", name).unwrap(), format!("{name}2"));
    }

    #[test]
    fn a_long_taken_name_still_fits_a_host_name() {
        let long = "a".repeat(63);
        let got = free(&[device("a", &long)], "b", &long).unwrap();
        assert_eq!(got, format!("{}2", "a".repeat(LONGEST)));
    }

    #[test]
    fn what_fips_would_skip_is_refused() {
        for bad in [
            "",
            " ",
            "my phone",
            "-a",
            "a-",
            "npub1abc",
            "caf\u{e9}",
            "a.b",
        ] {
            assert!(free(&[], "a", bad).is_err(), "{bad:?}");
        }
    }
}
