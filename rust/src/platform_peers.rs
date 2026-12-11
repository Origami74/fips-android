//! Bounded queue and drainer for platform-discovered peers.
//!
//! Wi-Fi Aware and the `!FIPS` AP lane are discovered by Kotlin, not by the
//! mesh stack, so the app has to tell a *running* node "peer `<npub>` is
//! reachable at `<address>`". fips used to expose a process-global queue for
//! exactly this; it is now the control socket's `connect` command, and that
//! changes the threading contract enough to need an adapter on this side.
//!
//! `connect` is a mutation, so it does not render off a snapshot — it goes
//! through the rx loop's control arm and is awaited inside the packet loop,
//! behind whatever that loop is doing. The push, meanwhile, arrives on
//! `AwareRadio`'s or `ApRadio`'s single `HandlerThread`, which also serves
//! every `NetworkCallback` and discovery callback for that lane. Blocking one
//! of those for a control round-trip would serialise every subsequent NDP-up,
//! NDP-lost and network-change event behind it — during a discovery burst,
//! which is precisely when several peers are coming up at once.
//!
//! So: [`push`] never blocks and never touches the socket, and a tokio task
//! owns the client and issues `connect`.
//!
//! **Overflow policy: drop-new.** A full queue discards the arriving push
//! rather than the oldest queued one. Both are defensible; drop-new is what a
//! bounded `try_send` gives, and it favours peers already waiting to be dialled
//! over a burst that is, by definition, still arriving. Losing a push is
//! acceptable either way — platform discovery re-fires periodically.
//!
//! There is no withdrawal counterpart, deliberately. Myco's old `peer_lost`
//! call was a no-op (the UDP transport does not override
//! `close_connection`), and the control socket's `disconnect` keys on npub
//! alone and does a full peer teardown — so a routine Aware NDP drop would
//! kill a live BLE session to the same peer and suppress its reconnect.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use tokio::sync::mpsc::{Receiver, Sender};

use fips_host::control::ControlClient;

/// Queued pushes held before the drainer gets to them.
///
/// Sized for a discovery burst, not for a backlog: a peer that does not make it
/// out of here within a few seconds is better re-discovered than re-dialled
/// from a stale address.
const QUEUE_CAP: usize = 64;

/// How long the same `(npub, address)` is suppressed after being enqueued.
///
/// Kotlin re-pushes on every rediscovery, on the assumption that the mesh
/// dedups. That is true of the *handshake*, not of the dial: `api_connect`
/// either refreshes an already-connected peer's path or calls
/// `initiate_peer_connection` outright, with no freshness gate and no connect
/// budget of the kind the old in-tree queue had. Without this, an Aware
/// discovery burst becomes a dial burst.
const REPUSH_SUPPRESSION: Duration = Duration::from_secs(10);

/// Attempts per queued push, covering the window where the node is up but the
/// control socket is not yet accepting — fips binds it inside `run_rx_loop`,
/// which only starts after `node.start()` completes.
const CONNECT_ATTEMPTS: u32 = 3;
const CONNECT_RETRY_DELAY: Duration = Duration::from_secs(2);

/// One platform-discovered peer, as Kotlin observed it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlatformPeer {
    /// The peer's npub, from the Aware service-info or the mDNS TXT record. A
    /// routing hint only — Noise IK is what authenticates.
    pub npub: String,
    /// A fully-formatted socket address. Link-locals carry a *numeric* scope
    /// (`"[fe80::x%3]:4871"`); interface-name scopes do not parse.
    pub address: String,
    /// The fips transport that will carry it, qualified with the instance
    /// name of the lane's own UDP socket (`"udp/aware"`, `"udp/lan"`). Both
    /// lanes ride UDP, but each has its own socket pinned to its own
    /// `android.net.Network`, and a dial down the wrong one is unroutable.
    pub transport: String,
}

struct Queue {
    tx: Sender<PlatformPeer>,
    /// Taken once, by the drainer.
    rx: Mutex<Option<Receiver<PlatformPeer>>>,
    /// When each `(npub, address)` was last accepted, for re-push suppression.
    last_push: Mutex<HashMap<(String, String), Instant>>,
}

static QUEUE: OnceLock<Queue> = OnceLock::new();

fn queue() -> &'static Queue {
    QUEUE.get_or_init(|| {
        let (tx, rx) = tokio::sync::mpsc::channel(QUEUE_CAP);
        Queue {
            tx,
            rx: Mutex::new(Some(rx)),
            last_push: Mutex::new(HashMap::new()),
        }
    })
}

/// Take the process's one receiver. In tests a [`crate::core::Core`] takes it
/// first or this module's test does, never both.
fn take_rx() -> Option<Receiver<PlatformPeer>> {
    queue().rx.lock().unwrap_or_else(|e| e.into_inner()).take()
}

/// Widest subnet taken from the Wi-Fi's on-link routes. A wider one would
/// let a misconfigured or hostile network open most of the internet again.
const MIN_V4_PREFIX: u8 = 16;
const MIN_V6_PREFIX: u8 = 48;

/// The Wi-Fi's on-link subnets, from the connected routes in its
/// `LinkProperties` (not its addresses, which a rogue Router Advertisement
/// can add to). An address inside one is on our link even when it is a
/// public or CGNAT IPv4 or a global IPv6.
static LAN_SUBNETS: Mutex<Vec<(IpAddr, u8)>> = Mutex::new(Vec::new());

/// Replace the Wi-Fi's subnets with `list`, comma-separated `addr/prefix`
/// (`"100.64.12.7/20,2001:db8:1::5/64"`). Entries that do not parse, and ones
/// wider than [`MIN_V4_PREFIX`] / [`MIN_V6_PREFIX`], are dropped. An empty
/// list clears them, as when Wi-Fi goes down.
pub fn set_lan_subnets(list: &str) {
    let parsed = parse_subnets(list);
    tracing::debug!(subnets = ?parsed, "Wi-Fi subnets for the LAN address gate");
    *LAN_SUBNETS.lock().unwrap_or_else(|e| e.into_inner()) = parsed;
}

fn lan_subnets() -> Vec<(IpAddr, u8)> {
    LAN_SUBNETS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
}

fn parse_subnets(list: &str) -> Vec<(IpAddr, u8)> {
    list.split(',')
        .filter_map(|s| {
            let (ip, len) = s.trim().split_once('/')?;
            let ip = ip.parse::<IpAddr>().ok()?;
            let len = len.parse::<u8>().ok()?;
            let ok = match ip {
                IpAddr::V4(_) => (MIN_V4_PREFIX..=32).contains(&len),
                IpAddr::V6(_) => (MIN_V6_PREFIX..=128).contains(&len),
            };
            ok.then_some((ip, len))
        })
        .collect()
}

fn unmap(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v6) => v6.to_ipv4_mapped().map_or(ip, IpAddr::V4),
        v4 => v4,
    }
}

/// Whether `address` may be dialled: local by [`crate::config::is_local_addr`],
/// or inside one of the Wi-Fi's own `subnets`. Android 13 and older resolve an
/// advert to one address only, so on a network with public or CGNAT IPv4 or
/// global IPv6 the local check alone would leave that neighbour unreachable.
fn is_dialable(address: &str, subnets: &[(IpAddr, u8)]) -> bool {
    if crate::config::is_local_addr(address) {
        return true;
    }
    let Ok(sa) = address.parse::<SocketAddr>() else {
        return false; // a host name, resolved on the internet
    };
    let ip = unmap(sa.ip());
    subnets.iter().any(|&(net, len)| in_subnet(ip, net, len))
}

fn in_subnet(ip: IpAddr, net: IpAddr, len: u8) -> bool {
    match (ip, net) {
        (IpAddr::V4(a), IpAddr::V4(n)) => {
            let mask = u32::MAX.checked_shl(32 - u32::from(len)).unwrap_or(0);
            u32::from(a) & mask == u32::from(n) & mask
        }
        (IpAddr::V6(a), IpAddr::V6(n)) => {
            let mask = u128::MAX.checked_shl(128 - u32::from(len)).unwrap_or(0);
            u128::from(a) & mask == u128::from(n) & mask
        }
        _ => false,
    }
}

/// Enqueue a platform-discovered peer. Never blocks; safe from any thread,
/// including one with no tokio runtime.
///
/// Only a local address is accepted ([`crate::config::is_local_addr`]), or
/// one inside the Wi-Fi's own subnets ([`set_lan_subnets`]); a refusal is
/// logged at debug level. An
/// mDNS advert or Aware service-info is unauthenticated, and `ApRadio` passes
/// on any IPv4 and global IPv6 it lists, so without this anyone on the same
/// Wi-Fi could make the phone send handshakes to any host on the internet.
/// It sits here, not in Kotlin, so no lane can skip it.
///
/// Returns whether it was accepted, for logging only — no caller can do
/// anything useful with a rejection, and every rejection reason (not local,
/// suppressed as a duplicate, or queue full) is expected traffic rather than
/// a fault.
pub fn push(npub: &str, address: &str, transport: &str) -> bool {
    if !is_dialable(address, &lan_subnets()) {
        tracing::debug!(
            %npub,
            %address,
            %transport,
            "platform peer refused: address is not on the local network"
        );
        return false;
    }
    let key = (npub.to_string(), address.to_string());
    {
        let mut last = queue().last_push.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        // Prune while we hold the lock; the map is otherwise unbounded in the
        // number of addresses a peer has ever been seen at.
        last.retain(|_, at| now.duration_since(*at) < REPUSH_SUPPRESSION);
        if last.contains_key(&key) {
            return false;
        }
        last.insert(key, now);
    }
    queue()
        .tx
        .try_send(PlatformPeer {
            npub: npub.to_string(),
            address: address.to_string(),
            transport: transport.to_string(),
        })
        .is_ok()
}

/// Drain the queue onto the control socket, forever.
///
/// Held rather than dropped while the node is down: `ApRadio` arms its network
/// callback independently of node lifecycle, so pushes routinely precede
/// the node's start and outlive its rebuild. The queue is process-global
/// and the drainer is spawned once, so both survive a node being replaced
/// underneath them.
pub fn spawn_drainer(
    rt: &tokio::runtime::Handle,
    control: ControlClient,
    node_live: Arc<AtomicBool>,
) {
    let Some(mut rx) = take_rx() else {
        return; // already spawned
    };
    rt.spawn(async move {
        loop {
            // Wait for a node before taking the item, so a push that raced
            // StartNode is held in the queue rather than binned on arrival.
            while !node_live.load(Ordering::Relaxed) {
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
            let Some(peer) = rx.recv().await else {
                return; // sender is static, so only on shutdown
            };
            deliver(&control, &peer).await;
        }
    });
}

/// Issue one `connect`, retrying a few times so a push that arrives while the
/// rx loop is still coming up is not lost to the startup window.
async fn deliver(control: &ControlClient, peer: &PlatformPeer) {
    for attempt in 1..=CONNECT_ATTEMPTS {
        match control
            .connect_peer(&peer.npub, &peer.address, &peer.transport)
            .await
        {
            Ok(()) => return,
            Err(e) if attempt == CONNECT_ATTEMPTS => {
                tracing::warn!(
                    npub = %peer.npub,
                    address = %peer.address,
                    error = %e,
                    "platform peer push gave up; discovery will re-fire"
                );
            }
            Err(e) => {
                tracing::debug!(
                    npub = %peer.npub,
                    attempt,
                    error = %e,
                    "platform peer push failed; retrying"
                );
                tokio::time::sleep(CONNECT_RETRY_DELAY).await;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The queue is process-global, so the tests share it and must not assume
    /// they own it — and there is exactly one receiver to take, so this is one
    /// test rather than several racing for it.
    fn drain_now(rx: &mut Receiver<PlatformPeer>) -> Vec<PlatformPeer> {
        let mut out = Vec::new();
        while let Ok(p) = rx.try_recv() {
            out.push(p);
        }
        out
    }

    /// Refusals only: they never reach the queue, so this cannot race the
    /// queue test below for its contents.
    #[test]
    fn only_local_addresses_are_dialled() {
        for addr in [
            "[::ffff:203.0.113.7]:4871", // public IPv4, as ApRadio sends it
            "203.0.113.7:4871",
            "[2001:db8::7]:4871", // global IPv6
            "node.example.org:4871",
        ] {
            assert!(!push("npub1gate", addr, "udp/lan"), "{addr} is not local");
        }
        for addr in [
            "[::ffff:192.168.1.7]:4871", // private IPv4, as ApRadio sends it
            "[::ffff:169.254.3.4]:4871",
            "10.0.0.7:4871",
            "[fe80::1%3]:4871",
            "[fe80::1%wlan0]:4871",
        ] {
            assert!(crate::config::is_local_addr(addr), "{addr} is local");
        }
    }

    #[test]
    fn addresses_in_the_wifi_subnets_are_dialled() {
        // A network handing out CGNAT IPv4 and global IPv6. Android 13 and
        // older resolve an advert to one address, which may be either.
        let subnets = parse_subnets("100.64.12.7/20, 2001:db8:1::5/64, fe80::1/64");
        for addr in [
            "[::ffff:100.64.9.3]:4871",
            "100.64.15.255:4871",
            "[2001:db8:1::77]:4871",
        ] {
            assert!(is_dialable(addr, &subnets), "{addr} is on the Wi-Fi");
            assert!(!is_dialable(addr, &[]), "{addr} needs the subnet");
        }
        for addr in [
            "[::ffff:100.64.16.1]:4871", // next /20
            "[2001:db8:2::77]:4871",
            "[::ffff:203.0.113.7]:4871",
            "node.example.org:4871",
        ] {
            assert!(!is_dialable(addr, &subnets), "{addr} is not on the Wi-Fi");
        }
        // Local addresses need no subnet.
        assert!(is_dialable("[::ffff:192.168.1.7]:4871", &[]));
    }

    #[test]
    fn wide_or_broken_subnets_are_ignored() {
        assert!(parse_subnets("203.0.0.1/8,2001:db8::1/32,junk,10.0.0.1/33").is_empty());
        assert_eq!(
            parse_subnets("100.64.12.7/20"),
            vec![("100.64.12.7".parse().unwrap(), 20)],
        );
        assert!(parse_subnets("").is_empty());
    }

    #[tokio::test]
    async fn the_queue_suppresses_duplicates_and_drops_rather_than_blocks() {
        let Some(mut rx) = take_rx() else {
            return;
        };

        // Re-push suppression is per (npub, address): the same pair inside the
        // window is a duplicate dial, a new address for the same peer is a path
        // change and must get through.
        assert!(push("npub1sup", "[fe80::1%3]:4871", "udp"));
        assert!(
            !push("npub1sup", "[fe80::1%3]:4871", "udp"),
            "an immediate re-push of the same (npub, address) is a duplicate dial"
        );
        assert!(
            push("npub1sup", "[fe80::2%3]:4871", "udp"),
            "a new address for the same peer is a path change, not a duplicate"
        );

        let got = drain_now(&mut rx);
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].address, "[fe80::1%3]:4871");
        assert_eq!(got[1].address, "[fe80::2%3]:4871");
        assert_eq!(got[0].transport, "udp");

        // Overflow must not block the caller: it is a framework callback thread
        // that also serves every other event on its lane. Nothing is drained
        // meanwhile, so the queue genuinely fills.
        let mut accepted = 0;
        for i in 0..(QUEUE_CAP * 2) {
            if push("npub1full", &format!("[fe80::{i}%3]:4871"), "udp") {
                accepted += 1;
            }
        }
        assert!(
            accepted <= QUEUE_CAP,
            "the queue is bounded at {QUEUE_CAP}, accepted {accepted}"
        );
        assert!(accepted > 0, "pushes must get through at all");
        assert_eq!(
            drain_now(&mut rx).len(),
            accepted,
            "everything accepted is queued, and nothing else is"
        );

        *queue().rx.lock().unwrap() = Some(rx);
    }
}
