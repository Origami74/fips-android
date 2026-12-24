//! The node's config, and the peers the user added by hand.
//!
//! Two UDP lanes, as in Myco:
//!
//! - **`udp/lan`** on [`LAN_PORT`], for neighbours on the same Wi-Fi. They
//!   find each other by mDNS (`_fips._udp`), which the app runs, and the app
//!   hands each one to the node as a `udp/lan` peer
//!   ([`crate::platform_peers`]).
//! - **`udp/public`**, outbound only, on an ephemeral port: for peers on the
//!   internet the user added. A phone is never dialled from the internet, so
//!   it accepts no handshakes there.
//! - **`udp/aware0`…**, the Wi-Fi Aware lane's data paths, as many as the
//!   chipset can carry.
//!
//! Their names and ports are in [`crate::lanes`].
//!
//! On Android also BLE and USB. Every transport is configured whether or not
//! its switch is on: the switches start and stop the app's radios (which find
//! peers and hand them over), never the node's transport set. So flipping one
//! never restarts the node or drops the links on the others.
//!
//! No system TUN, the `.fips` responder on port 0 and the control socket in
//! app storage come from [`fips_host::node::prepare`].

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::path::Path;

use serde_json::{json, Value};

use crate::lanes::{
    aware_udp_slots, load_aware_slots, AWARE_UDP_BASE_PORT, AWARE_UDP_INSTANCES, LAN_UDP_INSTANCE,
    LAN_UDP_PORT, PUBLIC_UDP_INSTANCE,
};

const PEERS_FILE: &str = "peers.json";

/// Cap on the redial backoff for a lost peer, in seconds (fips: 300).
const PHONE_MAX_BACKOFF_SECS: u64 = 30;

/// A peer the user added: its npub and, when they know one, a `host:port`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SavedPeer {
    pub npub: String,
    /// `None`: fips looks the address up in the peer's Nostr advert. A peer
    /// that publishes none is linked when a radio or the LAN finds it, and
    /// reached through the mesh until then.
    pub addr: Option<String>,
    /// It may open connections to this phone. False for a public node, and
    /// for a peer saved before adding one meant that.
    pub device: bool,
    /// The name it goes by on this phone, see [`crate::nickname`].
    pub alias: Option<String>,
}

impl SavedPeer {
    /// Its entry in the node's `peers`. Built through serde, so fields fips
    /// adds later keep their defaults.
    fn config(&self) -> serde_json::Result<fips::config::PeerConfig> {
        let mut row = match &self.addr {
            Some(addr) => json!({
                "npub": self.npub,
                "addresses": [{"transport": lane_for(addr), "addr": addr}],
            }),
            None => json!({"npub": self.npub, "via_nostr": true}),
        };
        if let Some(alias) = &self.alias {
            row["alias"] = json!(alias);
        }
        serde_json::from_value(row)
    }
}

/// The lane a dial to a `host:port` goes out on: `udp/lan` for link-local
/// and private addresses, `udp/public` for the rest (and for host names,
/// which are resolved on the internet).
pub fn lane_for(addr: &str) -> String {
    let local = match addr.parse::<SocketAddr>() {
        Ok(sa) => is_local(sa.ip()),
        // "[fe80::1%wlan0]:4871" does not parse as a SocketAddr.
        Err(_) => addr.starts_with("[fe80:") || addr.starts_with("[FE80:"),
    };
    let instance = if local {
        LAN_UDP_INSTANCE
    } else {
        PUBLIC_UDP_INSTANCE
    };
    format!("udp/{instance}")
}

fn is_local(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_private() || v4.is_link_local(),
        IpAddr::V6(v6) => {
            let first = v6.segments()[0];
            (first & 0xffc0) == 0xfe80 || (first & 0xfe00) == 0xfc00
        }
    }
}

/// Check a peer the user typed: an npub, and a `host:port` or nothing.
pub fn check_peer(npub: &str, addr: &str) -> Result<SavedPeer, String> {
    let npub = npub.trim().to_lowercase();
    let addr = addr.trim().to_string();
    if fips_host::LocalIdentity::from_npub(&npub).is_none() {
        return Err("not an npub".into());
    }
    let public = is_public_node(&npub);
    if addr.is_empty() {
        // The phone picks which public nodes it links to; it is not one of
        // the user's devices.
        if public {
            return Err("this is a public node, not a device of yours".into());
        }
        return Ok(SavedPeer {
            npub,
            addr: None,
            device: true,
            alias: None,
        });
    }
    let port_ok = addr
        .rsplit_once(':')
        .and_then(|(host, port)| (!host.is_empty()).then_some(port))
        .and_then(|port| port.parse::<u16>().ok())
        .is_some_and(|port| port != 0);
    if !port_ok {
        return Err("the address needs a host and a port, like 203.0.113.7:2121".into());
    }
    Ok(SavedPeer {
        npub,
        addr: Some(addr),
        device: !public,
        alias: None,
    })
}

fn is_public_node(npub: &str) -> bool {
    crate::bootstrap::RECOMMENDED.iter().any(|r| r.npub == npub)
}

/// The peers the user added, in the order added.
pub fn load_peers(data_dir: &Path) -> Vec<SavedPeer> {
    let Ok(text) = std::fs::read_to_string(data_dir.join(PEERS_FILE)) else {
        return Vec::new();
    };
    let Ok(Value::Array(rows)) = serde_json::from_str::<Value>(&text) else {
        tracing::warn!("peers.json is unreadable; starting with no saved peers");
        return Vec::new();
    };
    rows.iter()
        .filter_map(|row| {
            let npub = row.get("npub")?.as_str()?.to_string();
            let device = row.get("device") == Some(&Value::Bool(true)) && !is_public_node(&npub);
            Some(SavedPeer {
                npub,
                addr: row.get("addr").and_then(Value::as_str).map(str::to_string),
                device,
                alias: row.get("alias").and_then(Value::as_str).map(str::to_string),
            })
        })
        .collect()
}

/// Store the peers, replacing the file atomically.
pub fn save_peers(data_dir: &Path, peers: &[SavedPeer]) -> std::io::Result<()> {
    let rows: Vec<Value> = peers
        .iter()
        .map(|p| json!({"npub": p.npub, "addr": p.addr, "device": p.device, "alias": p.alias}))
        .collect();
    let path = data_dir.join(PEERS_FILE);
    let tmp = path.with_extension("tmp");
    std::fs::write(&tmp, serde_json::to_vec_pretty(&rows)?)?;
    std::fs::rename(tmp, path)
}

/// Build the node: its identity from `data_dir`, Myco's two lanes, and the
/// saved peers as static peers, so fips itself keeps them connected.
pub fn build_node(data_dir: &Path) -> anyhow::Result<fips::Node> {
    let nsec = crate::identity::load_or_generate(data_dir)?;
    let identity = fips::Identity::from_secret_str(&nsec)
        .map_err(|e| anyhow::anyhow!("stored node key unreadable: {e}"))?;

    let mut config = fips::Config::new();
    let control = fips_host::control::socket_path(&data_dir.to_string_lossy());
    fips_host::node::prepare(&mut config, Path::new(&control));

    let mut lanes: HashMap<String, fips::config::UdpConfig> = HashMap::new();
    lanes.insert(
        LAN_UDP_INSTANCE.to_string(),
        fips::config::UdpConfig {
            bind_addr: Some(format!("[::]:{LAN_UDP_PORT}")),
            ..Default::default()
        },
    );
    // As many as the chipset says it can carry — see `aware_udp_slots`. Read
    // here rather than pushed live: a report that arrives after the node is up
    // takes effect at the next start, not by restarting it under a working
    // mesh.
    let slots = aware_udp_slots(load_aware_slots(data_dir));
    tracing::info!(
        slots,
        "Wi-Fi Aware UDP pool sized from the chipset's report"
    );
    for (slot, instance) in AWARE_UDP_INSTANCES.iter().take(slots as usize).enumerate() {
        lanes.insert(
            instance.to_string(),
            fips::config::UdpConfig {
                bind_addr: Some(format!("[::]:{}", AWARE_UDP_BASE_PORT + slot as u16)),
                ..Default::default()
            },
        );
    }
    // The internet is the path to use only when no radio or LAN path is.
    lanes.insert(
        PUBLIC_UDP_INSTANCE.to_string(),
        fips::config::UdpConfig {
            outbound_only: Some(true),
            role: fips::config::TransportRole::Backup,
            ..Default::default()
        },
    );
    config.transports.udp = fips::config::TransportInstances::Named(lanes);

    // BLE: the Kotlin radio drives fips's Android backend through the bridge
    // in `ble_bridge_jni`. A backup path: BLE's ~30 ms RTT scores close to an idle Wi-Fi
    // Aware path, but carries kilobytes where Aware carries megabits, so a
    // session should leave it as soon as anything else is up.
    #[cfg(target_os = "android")]
    {
        config.transports.ble = fips::config::TransportInstances::Single(fips::config::BleConfig {
            auto_connect: Some(true),
            role: fips::config::TransportRole::Backup,
            ..Default::default()
        });
        // USB: links arrive when a cable does (see `usb_bridge`).
        config.transports.usb =
            fips::config::TransportInstances::Single(fips::config::UsbConfig::default());
    }

    // TCP, outbound only (no bind address): the fallback to a bootstrap node
    // that advertises TCP, for networks that block UDP. Backup, like the
    // internet UDP lane.
    config.transports.tcp = fips::config::TransportInstances::Single(fips::config::TcpConfig {
        role: fips::config::TransportRole::Backup,
        ..Default::default()
    });

    // Nostr is used only to read the adverts of the bootstrap nodes and of
    // peers added without an address. This phone never advertises itself: a
    // public advert would publish its IP address.
    // `configured_only` keeps advert-derived dials to the peers named below.
    let nostr = &mut config.node.rendezvous.nostr;
    nostr.enabled = true;
    nostr.advertise = false;
    nostr.policy = fips::config::NostrRendezvousPolicy::ConfiguredOnly;

    // A backup, not the network-change fix: that is the poke when the
    // network underneath moves (`Core::network_changed`), which moves
    // linked peers without a redial. This covers a peer already lost, such
    // as one whose other end was away: redial it within 30 s rather than up
    // to five minutes later (default 300).
    config.node.retry.max_backoff_secs = PHONE_MAX_BACKOFF_SECS;

    let own_npub = identity.npub();
    for node in crate::bootstrap::pick(&own_npub) {
        let row = json!({"npub": node.npub, "alias": node.name, "via_nostr": true});
        match serde_json::from_value::<fips::config::PeerConfig>(row) {
            Ok(pc) => config.peers.push(pc),
            Err(e) => tracing::warn!(node = node.name, error = %e, "skipping a bootstrap node"),
        }
    }

    for peer in load_peers(data_dir) {
        if config.peers.iter().any(|p| p.npub == peer.npub) {
            continue;
        }
        match peer.config() {
            Ok(pc) => config.peers.push(pc),
            Err(e) => tracing::warn!(npub = %peer.npub, error = %e, "skipping a saved peer"),
        }
    }

    fips::Node::with_identity(identity, config)
        .map_err(|e| anyhow::anyhow!("building the node failed: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_addresses_go_out_on_the_lan_lane() {
        assert_eq!(lane_for("192.168.1.7:4871"), "udp/lan");
        assert_eq!(lane_for("[fe80::1%3]:4871"), "udp/lan");
        assert_eq!(lane_for("[fd12::1]:4871"), "udp/lan");
        assert_eq!(lane_for("203.0.113.7:2121"), "udp/public");
        assert_eq!(lane_for("node.example.org:2121"), "udp/public");
    }

    #[test]
    fn a_typed_peer_needs_an_npub_and_a_port() {
        let npub = fips::Identity::generate().npub();
        assert!(check_peer(&npub, "203.0.113.7:2121").is_ok());
        assert!(check_peer(&npub, "203.0.113.7").is_err());
        assert!(check_peer(&npub, ":2121").is_err());
        assert!(check_peer("npub1nope", "203.0.113.7:2121").is_err());
        assert!(check_peer("npub1nope", "").is_err());
    }

    /// An npub alone: fips finds the address in the peer's advert, as it
    /// does for the bootstrap nodes, and dials it by itself.
    #[test]
    fn a_peer_added_by_npub_alone_is_looked_up_on_nostr() {
        let dir = tempfile::tempdir().unwrap();
        let npub = fips::Identity::generate().npub();
        let peer = check_peer(&format!(" {} ", npub.to_uppercase()), " ").unwrap();
        assert_eq!(
            peer,
            SavedPeer {
                npub: npub.clone(),
                addr: None,
                device: true,
                alias: None
            }
        );
        save_peers(dir.path(), std::slice::from_ref(&peer)).unwrap();
        assert_eq!(load_peers(dir.path()), [peer]);

        let node = build_node(dir.path()).unwrap();
        let config = node.config();
        let entry = config.peers.iter().find(|p| p.npub == npub).unwrap();
        assert!(entry.via_nostr && entry.addresses.is_empty());
        assert!(entry.is_auto_connect());
        config.validate().expect("fips accepts the config");
    }

    /// A nickname is fips's alias, read back from its own name table.
    #[test]
    fn a_nickname_is_a_name_the_node_resolves() {
        let dir = tempfile::tempdir().unwrap();
        let mut peers = Vec::new();
        for (alias, addr) in [("homelab", ""), ("Laptop", "203.0.113.7:2121")] {
            let mut peer = check_peer(&fips::Identity::generate().npub(), addr).unwrap();
            peer.alias = Some(alias.into());
            peers.push(peer);
        }
        save_peers(dir.path(), &peers).unwrap();
        assert_eq!(load_peers(dir.path()), peers);
        let node = build_node(dir.path()).unwrap();
        let names = fips::hosts::HostMap::from_peer_configs(&node.config().peers);
        assert_eq!(names.lookup_npub("homelab"), Some(&*peers[0].npub));
        assert_eq!(names.lookup_npub("laptop"), Some(&*peers[1].npub));
    }

    #[test]
    fn a_public_node_is_not_added_as_a_device() {
        for r in crate::bootstrap::RECOMMENDED {
            assert!(check_peer(r.npub, "").is_err(), "{}", r.name);
            let dialled = check_peer(r.npub, "203.0.113.7:2121").unwrap();
            assert!(!dialled.device, "{} must not be let in", r.name);
        }
    }

    /// The list of public nodes grows: one saved as a device before it was on
    /// it is not let in any more.
    #[test]
    fn a_public_node_saved_as_a_device_is_not_one() {
        let dir = tempfile::tempdir().unwrap();
        let npub = crate::bootstrap::RECOMMENDED[0].npub;
        let rows = json!([{"npub": npub, "addr": null, "device": true}]);
        std::fs::write(dir.path().join(PEERS_FILE), rows.to_string()).unwrap();
        assert!(!load_peers(dir.path())[0].device);
    }

    /// A peers.json from before the address was optional. Peers were dialled
    /// then, never let in.
    #[test]
    fn a_peer_saved_with_an_address_keeps_it_and_is_not_let_in() {
        let dir = tempfile::tempdir().unwrap();
        let npub = fips::Identity::generate().npub();
        let old = json!([{"npub": npub, "addr": "203.0.113.7:2121"}]);
        std::fs::write(dir.path().join(PEERS_FILE), old.to_string()).unwrap();
        assert_eq!(
            load_peers(dir.path()),
            [SavedPeer {
                npub,
                addr: Some("203.0.113.7:2121".into()),
                device: false,
                alias: None
            }]
        );
    }

    #[test]
    fn saved_peers_round_trip_and_reach_the_config() {
        let dir = tempfile::tempdir().unwrap();
        let npub = fips::Identity::generate().npub();
        let peers = vec![check_peer(&npub, "203.0.113.7:2121").unwrap()];
        save_peers(dir.path(), &peers).unwrap();
        assert_eq!(load_peers(dir.path()), peers);
        let node = build_node(dir.path()).unwrap();
        assert!(node.npub().starts_with("npub1"));
    }

    /// The redial cap, read back from the node `build_node` makes. The
    /// session idle timeout stays fips's: the far end drops an idle session
    /// on its own default without telling us, so a longer one here only
    /// keeps a session the other side has already forgotten.
    #[test]
    fn a_lost_peer_is_redialled_within_30_s() {
        let dir = tempfile::tempdir().unwrap();
        let node = build_node(dir.path()).unwrap();
        let config = node.config();
        assert_eq!(config.node.retry.max_backoff_secs, 30);
        assert_eq!(
            config.node.session.idle_timeout_secs,
            fips::Config::new().node.session.idle_timeout_secs
        );
    }

    /// The privacy settings, read back from the node `build_node` makes.
    /// fips's defaults can change on any bump, and most of these are
    /// defaults this file leans on rather than sets. If one flips, this
    /// fails before a phone starts publishing where it is.
    #[test]
    fn the_node_never_publishes_where_the_phone_is() {
        let dir = tempfile::tempdir().unwrap();
        let npub = fips::Identity::generate().npub();
        save_peers(
            dir.path(),
            &[
                check_peer(&npub, "203.0.113.7:2121").unwrap(),
                check_peer(&fips::Identity::generate().npub(), "").unwrap(),
            ],
        )
        .unwrap();
        let node = build_node(dir.path()).unwrap();
        let config = node.config();

        // Nostr is read-only: bootstrap adverts in, nothing out.
        let nostr = &config.node.rendezvous.nostr;
        assert!(!nostr.advertise, "the phone must not post a Nostr advert");
        assert!(
            matches!(
                nostr.policy,
                fips::config::NostrRendezvousPolicy::ConfiguredOnly
            ),
            "advert-derived dials must stay limited to the configured peers"
        );
        assert!(
            !nostr.share_local_candidates,
            "LAN addresses must not go into Nostr signalling"
        );

        // The app runs its own mDNS (ApRadio); fips's must stay off.
        assert!(
            !config.node.rendezvous.lan.enabled,
            "fips's own mDNS must stay off"
        );

        // No transport is advertised or claims a public address.
        let udp: Vec<_> = config.transports.udp.iter().collect();
        assert!(!udp.is_empty());
        for (name, lane) in udp {
            assert!(
                !lane.advertise_on_nostr(),
                "udp/{name:?} advertised on Nostr"
            );
            assert!(!lane.is_public(), "udp/{name:?} marked public");
            assert!(
                lane.external_addr.is_none(),
                "udp/{name:?} has an external_addr"
            );
        }
        for (name, lane) in config.transports.tcp.iter() {
            assert!(
                !lane.advertise_on_nostr(),
                "tcp/{name:?} advertised on Nostr"
            );
            assert!(
                lane.external_addr.is_none(),
                "tcp/{name:?} has an external_addr"
            );
            assert!(lane.bind_addr.is_none(), "tcp/{name:?} listens");
        }

        // The internet lane dials out and accepts nothing.
        let public = config
            .transports
            .udp
            .iter()
            .find(|(name, _)| *name == Some(PUBLIC_UDP_INSTANCE))
            .map(|(_, lane)| lane)
            .expect("the internet lane is configured");
        assert!(public.outbound_only(), "udp/public must be outbound only");

        // The .fips responder answers this device only.
        let dns_ip: IpAddr = config
            .dns
            .bind_addr()
            .trim_matches(|c| c == '[' || c == ']')
            .parse()
            .expect("the DNS bind address is an IP");
        assert!(dns_ip.is_loopback(), "DNS must bind loopback, got {dns_ip}");
    }
}
