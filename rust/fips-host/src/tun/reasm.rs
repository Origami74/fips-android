//! IPv6 reassembly on the mesh → device path, ahead of everything that
//! judges a packet by its ports.
//!
//! When a FIPS path can't carry a whole IPv6 packet of up to 1280 bytes, the
//! node that put it on the mesh may split it into ordinary IPv6 fragments
//! (RFC 8200 promises that every path carries 1280) and expects the
//! destination host to reassemble them. Only the first fragment carries the
//! TCP/UDP ports, so [`super::Firewall`] refuses fragments: without this, the
//! device loses any packet bigger than the path's IPv6 MTU (1203 bytes on a
//! 1280-byte link).
//!
//! So fragments are put back together first, and the firewall judges, and the
//! app gets, the whole packet. Only the simple shape is taken: a Fragment
//! header straight after the fixed header, a whole packet of at most
//! [`MAX_PACKET`] bytes. A fragment of a bigger packet, one that overlaps
//! another (RFC 5722), or one that doesn't fit the datagram's announced end
//! drops the whole datagram. Incomplete datagrams go after [`TIMEOUT`], and
//! at most [`MAX_PENDING`] are held at once.
//!
//! Ported from fips-apple's `rust/src/reasm.rs` (6073d3b): same limits.

use std::collections::HashMap;
use std::time::{Duration, Instant};

/// Largest packet put back together: the IPv6 minimum MTU, which is also the
/// largest a FIPS node splits.
pub(super) const MAX_PACKET: usize = 1280;
/// How long an incomplete datagram waits for its other fragments.
pub(super) const TIMEOUT: Duration = Duration::from_secs(10);
/// Most incomplete datagrams held at once; past it the oldest goes.
pub(super) const MAX_PENDING: usize = 64;

const HDR: usize = 40;
const FRAG_HDR: usize = 8;
const NH_FRAGMENT: u8 = 44;

type Key = ([u8; 16], [u8; 16], u32);

struct Pending {
    started: Instant,
    inner_nh: u8,
    /// The first fragment's fixed header, once it has come.
    header: Option<[u8; HDR]>,
    /// End of the fragmentable data, once the last fragment has come.
    total: Option<usize>,
    /// (offset, data), in arrival order.
    chunks: Vec<(usize, Vec<u8>)>,
}

impl Pending {
    /// The whole packet, when every byte from 0 to the end has come.
    fn assemble(&mut self) -> Option<Vec<u8>> {
        let (header, total) = (self.header?, self.total?);
        self.chunks.sort_by_key(|(off, _)| *off);
        let mut at = 0;
        for (off, data) in &self.chunks {
            if *off != at {
                return None;
            }
            at += data.len();
        }
        if at != total {
            return None;
        }
        let mut pkt = Vec::with_capacity(HDR + total);
        pkt.extend_from_slice(&header);
        pkt[6] = self.inner_nh;
        pkt[4..6].copy_from_slice(&(total as u16).to_be_bytes());
        for (_, data) in &self.chunks {
            pkt.extend_from_slice(data);
        }
        Some(pkt)
    }
}

/// Fragments in, whole packets out. One per installed node, used
/// from its inbound thread only.
#[derive(Default)]
pub(super) struct Reassembler {
    pending: HashMap<Key, Pending>,
}

impl Reassembler {
    pub(super) fn new() -> Self {
        Self::default()
    }

    /// A packet from the mesh: anything that isn't a fragment comes straight
    /// back; a fragment comes back as the whole packet once it completes
    /// one, else `None` (held, or dropped).
    pub(super) fn push(&mut self, pkt: Vec<u8>) -> Option<Vec<u8>> {
        self.push_at(pkt, Instant::now())
    }

    #[cfg(test)]
    fn pending(&self) -> usize {
        self.pending.len()
    }

    fn push_at(&mut self, mut pkt: Vec<u8>, now: Instant) -> Option<Vec<u8>> {
        if pkt.len() < HDR || pkt[0] >> 4 != 6 || pkt[6] != NH_FRAGMENT {
            return Some(pkt);
        }
        let payload = u16::from_be_bytes([pkt[4], pkt[5]]) as usize;
        if payload < FRAG_HDR || HDR + payload > pkt.len() {
            return None;
        }
        pkt.truncate(HDR + payload);
        let inner_nh = pkt[HDR];
        let field = u16::from_be_bytes([pkt[HDR + 2], pkt[HDR + 3]]);
        let offset = usize::from(field >> 3) * 8;
        let more = field & 1 == 1;
        let ident = u32::from_be_bytes(pkt[HDR + 4..HDR + 8].try_into().expect("4 bytes"));
        let data = pkt[HDR + FRAG_HDR..].to_vec();
        let end = offset + data.len();
        let key: Key = (
            pkt[8..24].try_into().expect("16 bytes"),
            pkt[24..40].try_into().expect("16 bytes"),
            ident,
        );

        if offset == 0 && !more {
            // An atomic fragment (RFC 6946): the whole packet already.
            let mut whole = pkt[..HDR].to_vec();
            whole[6] = inner_nh;
            whole[4..6].copy_from_slice(&(data.len() as u16).to_be_bytes());
            whole.extend_from_slice(&data);
            return Some(whole);
        }
        if (more && !data.len().is_multiple_of(8)) || data.is_empty() || HDR + end > MAX_PACKET {
            self.pending.remove(&key);
            return None;
        }

        self.pending
            .retain(|_, p| now.saturating_duration_since(p.started) < TIMEOUT);
        if !self.pending.contains_key(&key) && self.pending.len() >= MAX_PENDING {
            if let Some(oldest) = self
                .pending
                .iter()
                .min_by_key(|(_, p)| p.started)
                .map(|(k, _)| *k)
            {
                self.pending.remove(&oldest);
            }
        }
        let p = self.pending.entry(key).or_insert_with(|| Pending {
            started: now,
            inner_nh,
            header: None,
            total: None,
            chunks: Vec::new(),
        });

        let duplicate = p.chunks.iter().any(|(o, d)| *o == offset && *d == data);
        if duplicate {
            return None;
        }
        let bad = p.inner_nh != inner_nh
            || p.chunks
                .iter()
                .any(|(o, d)| offset < o + d.len() && *o < end)
            || p.total.is_some_and(|t| end > t || (!more && end != t))
            || (!more && p.chunks.iter().any(|(o, d)| o + d.len() > end));
        if bad {
            self.pending.remove(&key);
            return None;
        }
        if !more {
            p.total = Some(end);
        }
        if offset == 0 {
            p.header = Some(pkt[..HDR].try_into().expect("40 bytes"));
        }
        p.chunks.push((offset, data));
        let whole = p.assemble()?;
        self.pending.remove(&key);
        Some(whole)
    }
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;

    fn udp_packet(len: usize) -> Vec<u8> {
        let mut p = vec![0u8; len];
        p[0] = 0x60;
        p[4..6].copy_from_slice(&((len - HDR) as u16).to_be_bytes());
        p[6] = 17;
        p[7] = 64;
        p[8] = 0xfd;
        p[23] = 2;
        p[24] = 0xfd;
        p[39] = 1;
        p[40..42].copy_from_slice(&443u16.to_be_bytes());
        p[42..44].copy_from_slice(&50000u16.to_be_bytes());
        p[44..46].copy_from_slice(&((len - HDR) as u16).to_be_bytes());
        for (i, b) in p[48..].iter_mut().enumerate() {
            *b = i as u8;
        }
        p
    }

    /// Split `pkt` the way a FIPS node does for a path of IPv6 MTU `mtu`
    /// (1203 on a 1280-byte link): 1152-byte data chunks, the rest last.
    pub(in crate::tun) fn split(pkt: &[u8], mtu: usize, ident: u32) -> Vec<Vec<u8>> {
        let chunk = (mtu - HDR - FRAG_HDR) & !7;
        let data = pkt.len() - HDR;
        let mut out = Vec::new();
        let mut off = 0;
        while off < data {
            let len = chunk.min(data - off);
            out.push(frag(pkt, off, len, off + len < data, ident));
            off += len;
        }
        out
    }

    fn engine_split(pkt: &[u8]) -> Vec<Vec<u8>> {
        let frags = split(pkt, 1203, 0xabcd);
        assert!(frags.len() >= 2);
        assert!(frags.iter().all(|f| f[6] == NH_FRAGMENT && f.len() <= 1203));
        frags
    }

    #[test]
    fn a_whole_packet_passes_untouched() {
        let mut r = Reassembler::new();
        let p = udp_packet(1203);
        assert_eq!(r.push(p.clone()), Some(p));
        let v4 = vec![0x45u8; 60];
        assert_eq!(r.push(v4.clone()), Some(v4));
    }

    #[test]
    fn every_size_from_1204_to_1280_comes_back_whole_in_any_order() {
        for len in 1204..=1280 {
            let p = udp_packet(len);
            let frags = engine_split(&p);
            let mut r = Reassembler::new();
            for f in &frags[..frags.len() - 1] {
                assert_eq!(r.push(f.clone()), None, "{len}");
            }
            assert_eq!(
                r.push(frags.last().unwrap().clone()),
                Some(p.clone()),
                "{len}"
            );
            assert_eq!(r.pending(), 0);
            let mut r = Reassembler::new();
            for f in frags[1..].iter() {
                assert_eq!(r.push(f.clone()), None, "{len} reversed");
            }
            assert_eq!(r.push(frags[0].clone()), Some(p), "{len} reversed");
        }
    }

    #[test]
    fn interleaved_datagrams_are_kept_apart() {
        let (a, b) = (udp_packet(1250), udp_packet(1270));
        let fa = split(&a, 1203, 1);
        let fb = split(&b, 1203, 2);
        let mut r = Reassembler::new();
        assert_eq!(r.push(fa[0].clone()), None);
        assert_eq!(r.push(fb[0].clone()), None);
        assert_eq!(r.push(fb[1].clone()), Some(b));
        assert_eq!(r.push(fa[1].clone()), Some(a));
    }

    #[test]
    fn a_duplicate_fragment_is_ignored() {
        let p = udp_packet(1260);
        let f = engine_split(&p);
        let mut r = Reassembler::new();
        assert_eq!(r.push(f[0].clone()), None);
        assert_eq!(r.push(f[0].clone()), None);
        assert_eq!(r.push(f[1].clone()), Some(p));
    }

    #[test]
    fn an_overlapping_fragment_drops_the_datagram() {
        let p = udp_packet(1260);
        let f = engine_split(&p);
        let mut r = Reassembler::new();
        assert_eq!(r.push(f[0].clone()), None);
        // The second fragment moved back 8 bytes onto the first's data.
        let mut bad = f[1].clone();
        let field = u16::from_be_bytes([bad[42], bad[43]]) - 8;
        bad[42..44].copy_from_slice(&field.to_be_bytes());
        assert_eq!(r.push(bad), None);
        assert_eq!(r.pending(), 0, "the datagram is gone");
        assert_eq!(
            r.push(f[1].clone()),
            None,
            "and its rest no longer completes it"
        );
    }

    #[test]
    fn a_datagram_over_1280_is_never_rebuilt() {
        let mut r = Reassembler::new();
        // A host-made split of a 1400-byte packet: last fragment ends past 1280.
        let p = udp_packet(1400);
        let first = frag(&p, 0, 1000, true, 9);
        let last = frag(&p, 1000, 1400 - HDR - 1000, false, 9);
        assert_eq!(r.push(first), None);
        assert_eq!(r.push(last), None);
        assert_eq!(r.pending(), 0);
    }

    #[test]
    fn incomplete_datagrams_time_out_and_are_capped() {
        let mut r = Reassembler::new();
        let t0 = Instant::now();
        for i in 0..(MAX_PENDING as u32 + 10) {
            let f = split(&udp_packet(1250), 1203, i);
            assert_eq!(r.push_at(f[0].clone(), t0), None);
        }
        assert_eq!(r.pending(), MAX_PENDING);
        let f = split(&udp_packet(1250), 1203, 7777);
        assert_eq!(r.push_at(f[0].clone(), t0 + TIMEOUT), None);
        assert_eq!(r.pending(), 1, "the rest timed out");
    }

    #[test]
    fn an_atomic_fragment_is_the_packet() {
        let p = udp_packet(200);
        let mut r = Reassembler::new();
        assert_eq!(r.push(frag(&p, 0, 200 - HDR, false, 3)), Some(p));
    }

    #[test]
    fn junk_fragments_are_dropped_without_panicking() {
        let mut r = Reassembler::new();
        let mut short = udp_packet(48);
        short[6] = NH_FRAGMENT;
        short[4..6].copy_from_slice(&4u16.to_be_bytes());
        assert_eq!(r.push(short), None);
        let mut lying = udp_packet(100);
        lying[6] = NH_FRAGMENT;
        lying[4..6].copy_from_slice(&500u16.to_be_bytes());
        assert_eq!(r.push(lying), None);
        let p = udp_packet(1250);
        let odd = frag(&p, 0, 1001, true, 4);
        assert_eq!(
            r.push(odd),
            None,
            "a middle fragment must be a multiple of 8"
        );
    }

    /// Taken apart again, a header chain is still the firewall's to refuse:
    /// what comes out is not looked into, or reassembled a second time.
    #[test]
    fn a_fragment_inside_a_fragment_stays_one() {
        let mut inner = udp_packet(1250);
        inner[6] = NH_FRAGMENT;
        let f = split(&inner, 1203, 5);
        let mut r = Reassembler::new();
        assert_eq!(r.push(f[0].clone()), None);
        let whole = r.push(f[1].clone()).expect("complete");
        assert_eq!(whole, inner);
        assert!(!crate::tun::Firewall::new().allow_inbound(&whole));
    }

    #[test]
    fn a_late_fragment_does_not_complete_a_timed_out_datagram() {
        let p = udp_packet(1250);
        let f = split(&p, 1203, 6);
        let t0 = Instant::now();
        let mut r = Reassembler::new();
        assert_eq!(r.push_at(f[0].clone(), t0), None);
        assert_eq!(r.push_at(f[1].clone(), t0 + TIMEOUT), None);
        let mut r = Reassembler::new();
        assert_eq!(r.push_at(f[0].clone(), t0), None);
        let in_time = t0 + TIMEOUT - Duration::from_millis(1);
        assert_eq!(r.push_at(f[1].clone(), in_time), Some(p));
    }

    /// A fragment of `pkt`'s payload [`off`, `off + len`).
    pub(in crate::tun) fn frag(
        pkt: &[u8],
        off: usize,
        len: usize,
        more: bool,
        ident: u32,
    ) -> Vec<u8> {
        let mut f = pkt[..HDR].to_vec();
        f[6] = NH_FRAGMENT;
        f[4..6].copy_from_slice(&((FRAG_HDR + len) as u16).to_be_bytes());
        let field = ((off / 8) as u16) << 3 | more as u16;
        f.extend_from_slice(&[pkt[6], 0]);
        f.extend_from_slice(&field.to_be_bytes());
        f.extend_from_slice(&ident.to_be_bytes());
        f.extend_from_slice(&pkt[HDR + off..HDR + off + len]);
        f
    }
}
