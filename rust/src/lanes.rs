//! The node's UDP lanes: which instance, which port, which radio. From Myco's
//! `myco-core/src/runtime.rs`, kept in step with it.

use std::path::Path;

/// The internet lane's instance: public nodes and peers the user added.
/// Myco calls its own `internet`.
pub const PUBLIC_UDP_INSTANCE: &str = "public";

/// The node runs **several** UDP transport instances, not one, and everything
/// below names them: one for the LAN/AP lane, and a fixed pool for Wi-Fi Aware.
///
/// One socket cannot serve both lanes. Android routes by the network a socket
/// is *marked* with, not by destination alone: `Network.bindSocket` pins a
/// descriptor to one `android.net.Network`, and a socket pinned to
/// infrastructure Wi-Fi cannot reach a Wi-Fi Aware peer, whose NDP is a
/// separate `Network` with its own routing table. With a single shared socket
/// the AP lane's bind won, so Aware discovery worked end to end (match, npub
/// exchange, NDP up) and then every dial over it timed out in the handshake.
///
/// So: one instance per lane, each pinned by its own Kotlin radio (see
/// [`crate::udp_fd_bridge`]), and peer addresses qualified with the instance
/// name (`"udp/lan"`, `"udp/aware0"`) so fips dials down the lane the peer was
/// actually observed on rather than whichever transport id sorted lowest.
pub const LAN_UDP_INSTANCE: &str = "lan";

/// The Wi-Fi Aware lane's instance **pool** — one socket per concurrent peer.
///
/// The same exclusivity that separates the lanes also separates peers *within*
/// the Aware lane: every NDP is its own `android.net.Network`, so a single
/// socket can be marked for only one of them and the most recent bind silently
/// blackholes the rest. That, and not the chipset, is what limited Aware to one
/// peer — a Pixel 7 Pro advertises 8 concurrent data paths and a Galaxy A52s 2,
/// against the one Myco carried. See `reference/aware-multipeer-limit.md`.
///
/// These are the names a pool can draw on; how many are actually bound is the
/// chipset's answer, not a constant — see [`aware_udp_slots`]. A **fixed set**
/// rather than an instance per peer because fips builds its transports from
/// config at node start (`create_transports`) and has no way to add one at
/// runtime; the cap bounds what an implausible capability report can cost us in
/// bound sockets.
///
/// The slot is chosen by `AwareRadio`, which pins slot *i*'s socket to peer
/// *i*'s NDP and pushes the peer under the lane label `"aware<i>"`.
pub const AWARE_UDP_INSTANCES: [&str; 8] = [
    "aware0", "aware1", "aware2", "aware3", "aware4", "aware5", "aware6", "aware7",
];

/// How many instances to bind when the chipset has not said otherwise — an API
/// below 33 (`Characteristics.getNumberOfSupportedDataPaths()` is 33+, above
/// our minSdk of 29), or a first launch with Wi-Fi off, when the capability is
/// simply not readable yet.
///
/// Four is a room-sized guess, and it is only ever the guess: the real number
/// is persisted the first time Kotlin can read it and used from then on.
pub const AWARE_UDP_DEFAULT_SLOTS: u8 = 4;

/// UDP port for the LAN / `!FIPS` AP lane. Unchanged at 4871: this lane talks
/// to desktop fips nodes today and works, and desktop peers are discovered by
/// mDNS advert, so moving it would break a working lane for nothing.
pub const LAN_UDP_PORT: u16 = 4871;

/// First UDP port of the Wi-Fi Aware pool: slot *i* binds `base + i`, so
/// `aware0…aware3` listen on 4872–4875. Both peers bind their own and exchange
/// over the NDP — symmetric, no listener/dialer roles. UDP is fips's native
/// transport and the LAN-discovery path (which this reuses) is already UDP +
/// scoped link-local IPv6. See docs/design/fips/wifi-aware-interop.md.
///
/// **The port is per peer, and that is what makes the pool work.** A phone
/// advertises, in the Aware identity exchange, the port of the socket it has
/// pinned to *that* peer's NDP, and is dialled there. A peer discovered before
/// its slot is known is told the base port, which is slot 0 — so a pair of
/// phones needs no correction at all, and a phone on a build from before this
/// port existed (which advertises no port and listens on [`LAN_UDP_PORT`]) is
/// still reachable. `AwareRadio` formats `"[fe80::x%ifindex]:<peer's port>"`;
/// see its `parsePeer`.
pub const AWARE_UDP_BASE_PORT: u16 = 4872;

/// Which UDP transport instance a Kotlin radio's lane rides.
///
/// `lane` is the label the radio itself pushes (`AwareRadio` sends the slot it
/// allocated the peer — `"aware0"`… — and `ApRadio` sends `"udp"`); this is the
/// single place it is turned into a fips instance name, so the name a socket is
/// pinned by and the name a dial is routed by cannot drift apart.
///
/// A bare `"aware"` is a radio from before the pool existed and takes slot 0,
/// which is the port such a build advertises anyway. Anything else — including
/// a slot number beyond the pool, which would mean Kotlin and this file
/// disagree about its size — is the AP lane, the one that behaves as UDP always
/// has. Kotlin reads the size from the status (`aware_slots`) rather than
/// keeping its own copy, so that case is a bug, not a version skew.
pub fn udp_instance_for_lane(lane: &str) -> &'static str {
    if lane == "aware" {
        return AWARE_UDP_INSTANCES[0];
    }
    // The public-node lane: Kotlin pins it to the default internet network.
    if lane == PUBLIC_UDP_INSTANCE {
        return PUBLIC_UDP_INSTANCE;
    }
    AWARE_UDP_INSTANCES
        .iter()
        .find(|instance| **instance == lane)
        .copied()
        .unwrap_or(LAN_UDP_INSTANCE)
}

/// How many peers the Aware lane can carry at once: **what the chipset says it
/// supports**, clamped to what this file can name.
///
/// Sizing the pool to the hardware rather than to a constant is what stops the
/// two mistakes a constant makes at once — a Galaxy A52s holding idle sockets
/// it can never use (it supports 2 concurrent data paths), and a Pixel 7 Pro
/// refusing a fifth peer it could have carried (it supports 8).
///
/// `reported` is Kotlin's last answer from
/// `Characteristics.getNumberOfSupportedDataPaths()`, persisted in
/// [`store_aware_slots`]'s file. `None` — never readable, or a host build — falls
/// back to [`AWARE_UDP_DEFAULT_SLOTS`]. A reported 0 is not taken at face
/// value: it would leave the lane with no socket at all, which is worse than a
/// guess, so it clamps up to one.
pub fn aware_udp_slots(reported: Option<u8>) -> u8 {
    reported
        .unwrap_or(AWARE_UDP_DEFAULT_SLOTS)
        .clamp(1, AWARE_UDP_INSTANCES.len() as u8)
}

const AWARE_SLOTS_FILE: &str = "aware_slots";

/// Kotlin's last answer about the chipset, if there has been one.
pub fn load_aware_slots(data_dir: &Path) -> Option<u8> {
    std::fs::read_to_string(data_dir.join(AWARE_SLOTS_FILE))
        .ok()?
        .trim()
        .parse()
        .ok()
}

/// Keep what the chipset says it can carry. The next node built uses it; a
/// running one is never rebuilt for it, which would drop every live link.
pub fn store_aware_slots(data_dir: &Path, reported: u8) -> std::io::Result<()> {
    if load_aware_slots(data_dir) == Some(reported) {
        return Ok(());
    }
    std::fs::write(data_dir.join(AWARE_SLOTS_FILE), reported.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_kotlin_lane_label_names_its_own_instance() {
        assert_eq!(udp_instance_for_lane("udp"), LAN_UDP_INSTANCE);
        assert_eq!(udp_instance_for_lane("aware"), "aware0");
        assert_eq!(udp_instance_for_lane("aware3"), "aware3");
        assert_eq!(udp_instance_for_lane("aware9"), LAN_UDP_INSTANCE);
        assert_eq!(udp_instance_for_lane("public"), PUBLIC_UDP_INSTANCE);
    }

    #[test]
    fn the_aware_pool_follows_the_chipset_within_bounds() {
        assert_eq!(aware_udp_slots(None), AWARE_UDP_DEFAULT_SLOTS);
        assert_eq!(aware_udp_slots(Some(0)), 1);
        assert_eq!(aware_udp_slots(Some(2)), 2);
        assert_eq!(aware_udp_slots(Some(200)), 8);
    }

    #[test]
    fn the_chipset_report_is_kept() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(load_aware_slots(dir.path()), None);
        store_aware_slots(dir.path(), 8).unwrap();
        assert_eq!(load_aware_slots(dir.path()), Some(8));
    }
}
