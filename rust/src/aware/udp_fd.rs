//! The node's UDP socket fds, filed by instance name, for the Kotlin side to
//! pin each Aware slot's socket to its peer's data path. Ported from Myco's
//! `myco-core/src/udp_fd_bridge.rs`.
//!
//! # Keyed by instance
//!
//! The node runs several UDP instances (`lan`, `public`, `aware0`…`aware3`)
//! and announces each one's fd. `Network.bindSocket` is exclusive, so handing
//! a slot another instance's fd would pin the wrong socket and black-hole a
//! lane. Arrival order says nothing (fips builds transports from a map), so
//! every delivery is filed under the instance name fips labels it with
//! ([`fips::AppOwnedUdpSocket`]), and a caller asks for its own.
//!
//! # A versioned latch, not a queue
//!
//! The radio comes and goes with its switch while the node keeps running, so
//! a radio started after a socket was announced must still learn it. The
//! latest fd per instance is kept, with a version bumped on every
//! announcement (a node restart can reuse the same fd number for a new
//! socket, which still needs pinning).
//!
//! # Withdrawal
//!
//! Before the node stops, every instance is re-announced as `-1` under a new
//! version ([`withdraw_all`]), so the radio drops the number before the
//! kernel can hand it to something else.

use std::collections::HashMap;
use std::os::unix::io::RawFd;
use std::sync::mpsc::{Receiver, RecvTimeoutError};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

use fips::AppOwnedUdpSocket;

/// The kept fd for one instance: `-1` once withdrawn. Version 0 means
/// "nothing announced yet".
#[derive(Clone, Copy)]
struct Announced {
    version: u64,
    fd: RawFd,
}

#[derive(Default)]
struct Instance {
    state: Mutex<Option<Announced>>,
    changed: Condvar,
}

impl Instance {
    fn announce(&self, fd: RawFd) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let version = state.map_or(0, |a| a.version) + 1;
        *state = Some(Announced { version, fd });
        self.changed.notify_all();
    }

    /// Re-announce as no socket. A no-op if already withdrawn or never
    /// announced, so a repeat wakes nobody.
    fn withdraw(&self) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(a) = state.filter(|a| a.fd >= 0) {
            *state = Some(Announced {
                version: a.version + 1,
                fd: -1,
            });
            self.changed.notify_all();
        }
    }

    /// Block until the version passes `since_version` or `timeout` elapses.
    fn wait(&self, since_version: u64, timeout: Duration) -> Option<Announced> {
        let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let (state, _) = self
            .changed
            .wait_timeout_while(state, timeout, |s| {
                s.is_none_or(|a| a.version <= since_version)
            })
            .unwrap_or_else(|e| e.into_inner());
        state.filter(|a| a.version > since_version)
    }
}

type Registry = Mutex<HashMap<String, Arc<Instance>>>;

static REGISTRY: OnceLock<Registry> = OnceLock::new();

/// Serializes install and withdrawal with publication. Lock order:
/// generation, then registry, then instance. Never held across a receive.
static GENERATION: Mutex<u64> = Mutex::new(0);

/// How often an idle fan-out thread checks whether a newer node superseded
/// it. Deliveries and disconnects wake it at once.
const FANOUT_POLL: Duration = Duration::from_secs(4);

fn instance(name: &str) -> Arc<Instance> {
    let mut map = REGISTRY
        .get_or_init(|| Mutex::new(HashMap::new()))
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    Arc::clone(map.entry(name.to_string()).or_default())
}

/// Take a new node's fd announcements, replacing the last node's. A small
/// thread owns the receiver and files each fd under its instance: one
/// consumer per slot, each on its own thread, so draining a shared channel
/// from [`next_fd`] would let one swallow another's.
pub fn install(receiver: Receiver<AppOwnedUdpSocket>) {
    let generation = {
        let mut current = GENERATION.lock().unwrap_or_else(|e| e.into_inner());
        *current += 1;
        *current
    };
    let spawned = std::thread::Builder::new()
        .name("fips-udp-fd".to_string())
        .spawn(move || fan_out(receiver, generation));
    if let Err(e) = spawned {
        tracing::warn!(error = %e, "no UDP fd fan-out thread; Aware cannot pin its sockets");
    }
}

fn fan_out(receiver: Receiver<AppOwnedUdpSocket>, generation: u64) {
    loop {
        if *GENERATION.lock().unwrap_or_else(|e| e.into_inner()) != generation {
            return; // a newer node took over
        }
        match receiver.recv_timeout(FANOUT_POLL) {
            Ok(socket) => {
                // Held through publication: a withdrawal in between would
                // otherwise resurrect an fd that is about to close.
                let current = GENERATION.lock().unwrap_or_else(|e| e.into_inner());
                if *current != generation {
                    return;
                }
                let name = socket.instance.unwrap_or_default();
                tracing::info!(instance = %name, fd = socket.fd, "UDP transport socket available to pin");
                instance(&name).announce(socket.fd);
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => return,
        }
    }
}

/// Withdraw every instance's fd: the node is stopping. Also fences the
/// current fan-out, so a queued announcement cannot bring one back; the next
/// node calls [`install`] afresh.
pub fn withdraw_all() {
    let mut current = GENERATION.lock().unwrap_or_else(|e| e.into_inner());
    *current += 1;
    let all: Vec<Arc<Instance>> = REGISTRY
        .get_or_init(|| Mutex::new(HashMap::new()))
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .values()
        .cloned()
        .collect();
    for i in all {
        i.withdraw();
    }
}

/// The fd of `name` newer than `since_version`, waiting up to `timeout`.
/// `(version, fd)`, or `(since_version, -1)` if nothing newer came. Never
/// another instance's fd.
pub fn next_fd(name: &str, since_version: u64, timeout: Duration) -> (u64, RawFd) {
    match instance(name).wait(since_version, timeout) {
        Some(a) => (a.version, a.fd),
        None => (since_version, -1),
    }
}
