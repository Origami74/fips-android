//! The public FIPS nodes a phone links to by default, so it is on the mesh
//! from the first start, before any neighbour is in range.
//!
//! The list is the one join.fips.network marks as recommended: the FIPS
//! project's test nodes (the same list Myco ships). `-next` nodes are left
//! out: they speak another protocol version.
//!
//! The node dials each one with `via_nostr`: their addresses are not shipped
//! here, fips reads them from the node's signed advert on Nostr (kind 37195,
//! `d` = `fips-overlay-v1`) at dial time, so a node that moves keeps working.
//! The advert lists UDP first and, where the node offers it, TCP on 443;
//! fips tries them in that order, so a network that blocks UDP still gets
//! through over TCP.
//!
//! Each phone takes [`PICK`] of them: one that offers TCP (so the fallback
//! exists) and one other, chosen from the node's own npub. That spreads
//! phones over the nodes, and never changes for one phone.

/// How many bootstrap nodes a phone links to.
pub const PICK: usize = 2;

/// A recommended public node.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Recommended {
    pub name: &'static str,
    pub npub: &'static str,
    /// Its advert offered TCP (443) beside UDP when this list was made
    /// (2026-12-09). Only used to choose; the advert decides at dial time.
    pub tcp: bool,
}

/// join.fips.network's recommended nodes, as of 2026-12-09.
pub const RECOMMENDED: &[Recommended] = &[
    Recommended {
        name: "test-us01",
        npub: "npub1qmc3cvfz0yu2hx96nq3gp55zdan2qclealn7xshgr448d3nh6lks7zel98",
        tcp: false,
    },
    Recommended {
        name: "test-us02",
        npub: "npub10yffd020a4ag8zcy75f9pruq3rnghvvhd5hphl9s62zgp35s560qrksp9u",
        tcp: true,
    },
    Recommended {
        name: "test-us03",
        npub: "npub136yqae6na688fs75g95ppps3lxe07fvxefj77938zf47uhm6074sxw8ctm",
        tcp: true,
    },
    Recommended {
        name: "test-us04",
        npub: "npub1gd7ye2qp2lphhzx75fynnjzaxx4dqanddecet0wtt5ss5ek8h9ps62wdkf",
        tcp: false,
    },
    Recommended {
        name: "test-de01",
        npub: "npub1260n42s06vzc7796w0fh3ny7zcpw6tlk4gq3940gmfrzl5c9pv2s3657q8",
        tcp: false,
    },
    Recommended {
        name: "test-es01",
        npub: "npub17lpmzulpc98d8ff727k6e98atxn3phzupzsqqwe54ytduym747ws4tw5zm",
        tcp: false,
    },
    Recommended {
        name: "test-uk01",
        npub: "npub1u0z26dc4qeneu5rvwvmpfhtwh3522ed6rlgxr9jarrfnjrc6ew4qxjysrs",
        tcp: false,
    },
];

/// The bootstrap nodes for the node with `own_npub`: one that offers TCP,
/// then one of the others, both picked from a hash of the npub.
pub fn pick(own_npub: &str) -> Vec<Recommended> {
    let seed = fnv1a(own_npub.as_bytes());
    let with_tcp: Vec<_> = RECOMMENDED.iter().filter(|r| r.tcp).collect();
    let mut chosen = Vec::with_capacity(PICK);
    if !with_tcp.is_empty() {
        chosen.push(*with_tcp[(seed % with_tcp.len() as u64) as usize]);
    }
    let rest: Vec<_> = RECOMMENDED
        .iter()
        .filter(|r| !chosen.iter().any(|c| c.npub == r.npub))
        .collect();
    let mut i = (seed >> 32) as usize;
    while chosen.len() < PICK && !rest.is_empty() {
        let next = *rest[i % rest.len()];
        if !chosen.iter().any(|c| c.npub == next.npub) {
            chosen.push(next);
        }
        i = i.wrapping_add(1);
    }
    chosen
}

/// FNV-1a: stable across Rust versions, unlike `DefaultHasher`.
fn fnv1a(bytes: &[u8]) -> u64 {
    bytes.iter().fold(0xcbf2_9ce4_8422_2325, |h, b| {
        (h ^ u64::from(*b)).wrapping_mul(0x0100_0000_01b3)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_listed_npub_is_a_real_key() {
        for r in RECOMMENDED {
            assert!(
                fips_host::LocalIdentity::from_npub(r.npub).is_some(),
                "{}",
                r.name
            );
        }
    }

    #[test]
    fn a_phone_picks_two_one_with_tcp_and_keeps_them() {
        for _ in 0..50 {
            let npub = fips::Identity::generate().npub();
            let picked = pick(&npub);
            assert_eq!(picked.len(), PICK);
            assert_ne!(picked[0].npub, picked[1].npub);
            assert!(picked.iter().any(|r| r.tcp));
            assert_eq!(pick(&npub), picked, "the same phone always picks the same");
        }
    }

    #[test]
    fn phones_spread_over_the_nodes() {
        let mut seen = std::collections::HashSet::new();
        for _ in 0..200 {
            for r in pick(&fips::Identity::generate().npub()) {
                seen.insert(r.name);
            }
        }
        assert_eq!(seen.len(), RECOMMENDED.len());
    }
}
