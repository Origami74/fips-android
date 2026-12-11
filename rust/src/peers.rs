//! Peers the phone found itself, handed to the running node.
//!
//! The app's mDNS browser (`lan/LanDiscovery.kt`) finds other FIPS phones on
//! the same Wi-Fi and calls [`push`] from its own callback thread. The node
//! learns a peer through its control socket's `connect` command, which runs
//! inside the node's packet loop and may take a while. So [`push`] never
//! blocks and never touches the socket; one task ([`spawn_drainer`]) owns the
//! socket and issues the `connect`s.
//!
//! From Myco (`myco-core/src/platform_peers.rs`): bounded, drop-new when
//! full, and a repeat of the same `(npub, address)` inside
//! [`REPUSH_SUPPRESSION`] is dropped, since mDNS re-reports a peer often and
//! each `connect` is a dial.
//!
//! Only local addresses are taken (see [`crate::config::is_local_addr`]):
//! the advert is unauthenticated, so this is checked here, in one place no
//! platform code can skip.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use tokio::sync::mpsc::{Receiver, Sender};

use fips_host::control::ControlClient;

const QUEUE_CAP: usize = 64;
const REPUSH_SUPPRESSION: Duration = Duration::from_secs(10);
/// A push can land while the node is up but its control socket is not bound
/// yet; a few tries cover that window.
const CONNECT_ATTEMPTS: u32 = 3;
const CONNECT_RETRY_DELAY: Duration = Duration::from_secs(2);

/// One peer the platform found.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FoundPeer {
    /// From the mDNS TXT record. A routing hint only: the Noise handshake is
    /// what authenticates.
    pub npub: String,
    /// `"[fe80::x%3]:4871"`: link-locals carry a numeric scope.
    pub address: String,
    /// The lane to dial it on, `"udp/lan"`.
    pub transport: String,
}

struct Queue {
    tx: Sender<FoundPeer>,
    rx: Mutex<Option<Receiver<FoundPeer>>>,
    last_push: Mutex<HashMap<(String, String), Instant>>,
}

static QUEUE: OnceLock<Queue> = OnceLock::new();

fn queue() -> &'static Queue {
    QUEUE.get_or_init(Queue::new)
}

impl Queue {
    fn new() -> Self {
        let (tx, rx) = tokio::sync::mpsc::channel(QUEUE_CAP);
        Queue {
            tx,
            rx: Mutex::new(Some(rx)),
            last_push: Mutex::new(HashMap::new()),
        }
    }

    fn push(&self, npub: &str, address: &str, transport: &str) -> bool {
        // An mDNS advert is unauthenticated: anyone on the Wi-Fi can list any
        // address in it. A found peer is a neighbour, so only a local address
        // is dialled; anything else would let a stranger on the LAN make this
        // phone send handshakes to a host of their choosing on the internet.
        if !crate::config::is_local_addr(address) {
            tracing::warn!(%address, "ignoring a found peer at a non-local address");
            return false;
        }
        let key = (npub.to_string(), address.to_string());
        {
            let mut last = self.last_push.lock().unwrap_or_else(|e| e.into_inner());
            let now = Instant::now();
            last.retain(|_, at| now.duration_since(*at) < REPUSH_SUPPRESSION);
            if last.contains_key(&key) {
                return false;
            }
            last.insert(key, now);
        }
        self.tx
            .try_send(FoundPeer {
                npub: npub.to_string(),
                address: address.to_string(),
                transport: transport.to_string(),
            })
            .is_ok()
    }
}

/// Queue a found peer for the node. Never blocks; any thread. Returns whether
/// it was taken (for logs only).
pub fn push(npub: &str, address: &str, transport: &str) -> bool {
    queue().push(npub, address, transport)
}

/// Hand queued peers to the node, for the life of the process. While no node
/// is up (`live` false) the queue holds them, so a peer found just before
/// the node starts is not lost. Spawned once; later calls do nothing.
pub fn spawn_drainer(
    handle: &tokio::runtime::Handle,
    control: ControlClient,
    live: Arc<AtomicBool>,
) {
    let Some(mut rx) = queue().rx.lock().unwrap_or_else(|e| e.into_inner()).take() else {
        return;
    };
    handle.spawn(async move {
        loop {
            while !live.load(Ordering::Relaxed) {
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
            let Some(peer) = rx.recv().await else {
                return;
            };
            deliver(&control, &peer).await;
        }
    });
}

async fn deliver(control: &ControlClient, peer: &FoundPeer) {
    for attempt in 1..=CONNECT_ATTEMPTS {
        match control
            .connect_peer(&peer.npub, &peer.address, &peer.transport)
            .await
        {
            Ok(()) => return,
            Err(e) if attempt == CONNECT_ATTEMPTS => {
                tracing::warn!(npub = %peer.npub, address = %peer.address, error = %e,
                    "gave up handing a found peer to the node; discovery will find it again");
            }
            Err(e) => {
                tracing::debug!(npub = %peer.npub, attempt, error = %e, "found peer not taken yet; retrying");
                tokio::time::sleep(CONNECT_RETRY_DELAY).await;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn drain_now(rx: &mut Receiver<FoundPeer>) -> Vec<FoundPeer> {
        let mut out = Vec::new();
        while let Ok(p) = rx.try_recv() {
            out.push(p);
        }
        out
    }

    /// On a queue of its own: the process-wide one belongs to whichever
    /// core's drainer took it first.
    #[test]
    fn the_queue_drops_repeats_and_never_blocks() {
        let q = Queue::new();
        let mut rx = q.rx.lock().unwrap().take().unwrap();

        assert!(q.push("npub1a", "[fe80::1%3]:4871", "udp/lan"));
        assert!(
            !q.push("npub1a", "[fe80::1%3]:4871", "udp/lan"),
            "a repeat is a second dial"
        );
        assert!(
            q.push("npub1a", "[fe80::2%3]:4871", "udp/lan"),
            "a new address gets through"
        );
        let got = drain_now(&mut rx);
        assert_eq!(got.len(), 2);
        assert_eq!(got[1].address, "[fe80::2%3]:4871");

        let mut taken = 0;
        for i in 0..(QUEUE_CAP * 2) {
            if q.push("npub1full", &format!("[fe80::{i}%3]:4871"), "udp/lan") {
                taken += 1;
            }
        }
        assert_eq!(taken, QUEUE_CAP, "full means dropped, not blocked");
        assert_eq!(drain_now(&mut rx).len(), taken);
    }

    /// The LAN browser passes on whatever addresses an advert lists. Only
    /// local ones may become a dial.
    #[test]
    fn only_local_addresses_are_dialled() {
        let q = Queue::new();
        let mut rx = q.rx.lock().unwrap().take().unwrap();

        for local in [
            "[fe80::1%3]:4871",
            "[::ffff:192.168.1.7]:4871",
            "[::ffff:10.0.0.7]:4871",
            "[::ffff:169.254.3.4]:4871",
            "[fd12:3456::1]:4871",
        ] {
            assert!(q.push("npub1a", local, "udp/lan"), "{local} is a neighbour");
        }
        for remote in [
            "[::ffff:203.0.113.7]:4871",
            "[2001:db8::7]:4871",
            "203.0.113.7:4871",
            "node.example.org:4871",
        ] {
            assert!(
                !q.push("npub1a", remote, "udp/lan"),
                "{remote} is not on this LAN"
            );
        }
        let got = drain_now(&mut rx);
        assert_eq!(got.len(), 5, "only the local addresses were queued");
    }
}
