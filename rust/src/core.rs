//! The node on the phone: its lifecycle, its status, and the apps attached
//! to it.
//!
//! [`Core`] owns one tokio runtime and, on it:
//!
//! - a [`NodeHost`], so at most one node runs and a start during a drain
//!   waits for it;
//! - a [`Bridge`] between the node's app-owned TUN channels, this app's own
//!   [`Netstack`] (so the node's address answers pings) and the share
//!   [`Hub`];
//! - a [`StatusCache`] fed from the control socket, read by the UI without
//!   waiting;
//! - the found-peer drainer ([`crate::platform_peers`]).
//!
//! The netstack and hub outlive any one node: a node rebuilt after a stop
//! comes up with the same identity, so attached apps keep their pipes and
//! ports, and their traffic flows again once it is up.
//!
//! Apps attach by Android uid, one attachment each ([`Core::attach`]); the
//! Binder service (`FipsNodeService.kt`) checks the caller's permission and
//! passes its uid.

use std::collections::HashMap;
use std::os::fd::OwnedFd;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use fips_host::control::{ControlClient, StatusCache};
use fips_host::netstack::{Config as StackConfig, Netstack};
use fips_host::node::{NodeHost, Started};
use fips_host::share::{ClientHandle, Hub, ShareConfig};
use fips_host::tun::{Bridge, NoHooks, Pump};
use fips_host::LocalIdentity;

use crate::config::{self, SavedPeer};
use crate::nickname;

/// How often the status cache asks the node for its peers.
const STATUS_EVERY: Duration = Duration::from_secs(2);
/// How often a start queued behind a drain is retried.
const PENDING_EVERY: Duration = Duration::from_millis(500);

/// The USB transport's id as the control socket names it: a single
/// instance has no name, so `path_pin` needs its id.
async fn usb_transport_id(control: &ControlClient) -> Option<String> {
    let out = control.request("show_transports", None).await.ok()?;
    let list = out.get("transports").unwrap_or(&out).as_array()?.clone();
    list.iter()
        .find(|t| t.get("type").and_then(Value::as_str) == Some("usb"))
        .and_then(|t| t.get("transport_id"))
        .and_then(|id| match id {
            Value::Number(n) => Some(n.to_string()),
            // "transport:3"
            Value::String(s) => s.rsplit(':').next().map(str::to_string),
            _ => None,
        })
}

/// What the radios last said they were doing, `null` where one never has.
/// For diagnosis; nothing decides by it.
fn radios() -> Value {
    #[cfg(target_os = "android")]
    return json!({
        "ble_scanning": crate::ble_bridge_jni::ble_scanning(),
        "ble_advertising": crate::ble_bridge_jni::ble_advertising(),
        "aware_discovering": crate::aware_bridge_jni::aware_discovering(),
    });
    #[cfg(not(target_os = "android"))]
    Value::Null
}

/// Let the user's devices among `peers`, and only those, open connections to
/// the apps on this phone.
fn let_in(bridge: &Bridge, peers: &[SavedPeer]) {
    let devices = peers.iter().filter(|p| p.device);
    bridge
        .firewall()
        .set_allowed_peers(devices.filter_map(|p| Some(LocalIdentity::from_npub(&p.npub)?.addr())));
}

fn aware_slots(data_dir: &Path) -> u8 {
    crate::lanes::aware_udp_slots(crate::lanes::load_aware_slots(data_dir))
}

/// Where the node stands, for the UI.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    Off,
    /// A start waits for the previous node to finish draining.
    Starting,
    On,
    Stopping,
}

impl Phase {
    fn as_str(self) -> &'static str {
        match self {
            Phase::Off => "off",
            Phase::Starting => "starting",
            Phase::On => "on",
            Phase::Stopping => "stopping",
        }
    }
}

/// One attached app.
struct Attachment {
    handle: ClientHandle,
    since: Instant,
}

pub struct Core {
    rt: tokio::runtime::Runtime,
    data_dir: PathBuf,
    me: LocalIdentity,
    host: NodeHost,
    status: StatusCache,
    control: ControlClient,
    hub: Hub,
    bridge: Bridge,
    /// The VpnService tunnel's pump, while other apps use the node.
    pump: Arc<Pump>,
    clients: HashMap<u32, Attachment>,
    sharing: bool,
    started_at: Option<Instant>,
    error: Option<String>,
    /// The Wi-Fi Aware sockets the node last built binds.
    aware_slots: u8,
    /// Wakes the node's network-change detector. It belongs to one node,
    /// so it is taken again from every node built (see [`Core::set_node`]).
    netmon: fips::NetmonTrigger,
    /// The next start builds a fresh node: set after a caught panic, since a
    /// node built before it isn't trusted, and when the saved peers change
    /// under a node built but not started.
    rebuild: bool,
    /// Tests: panic in `start` after the node is built, before it runs.
    #[cfg(test)]
    panic_in_start: bool,
    /// Tests: panic in `stop` before the node is stopped.
    #[cfg(test)]
    panic_in_stop: bool,
}

/// The core's error after a caught panic stopped the node.
pub const PANIC_ERROR: &str = "Something went wrong, the node was stopped";

impl Core {
    /// Set up the runtime, the bridge, the netstack and the hub, and build
    /// the first node (which makes the key on first run). Nothing is bound
    /// until [`Core::start`].
    pub fn new(data_dir: &Path) -> anyhow::Result<Arc<Mutex<Core>>> {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("fips")
            .enable_all()
            .build()?;
        let node = config::build_node(data_dir)?;
        let aware_slots = aware_slots(data_dir);
        let me = LocalIdentity::of_node(&node);
        let netmon = node.netmon_trigger();

        let bridge = Bridge::new(NoHooks);
        let_in(&bridge, &config::load_peers(data_dir));
        let mut host = NodeHost::new(Arc::new(crate::node_hooks::NodeHooks {
            bridge: bridge.clone(),
        }));
        host.set_node(node);

        let to_mesh = bridge.clone();
        let stack = Netstack::start(
            StackConfig::new(me.addr()),
            Box::new(move |packet| {
                to_mesh.to_mesh(packet);
            }),
            rt.handle(),
        );
        bridge.set_netstack(stack.clone());

        let status = StatusCache::new();
        let control =
            ControlClient::new(fips_host::control::socket_path(&data_dir.to_string_lossy()));
        status.poll(
            rt.handle(),
            control.clone(),
            STATUS_EVERY,
            Some(host.live()),
        );
        crate::platform_peers::spawn_drainer(rt.handle(), control.clone(), host.live());

        let to_mesh = bridge.clone();
        let hub = Hub::new(
            me.clone(),
            ShareConfig::default(),
            Box::new(move |packet| {
                to_mesh.to_mesh(packet);
            }),
        );
        hub.set_owner_stack(stack);
        hub.set_status(status.clone());
        bridge.set_share(hub.clone());

        let core = Arc::new(Mutex::new(Core {
            rt,
            data_dir: data_dir.to_path_buf(),
            me,
            host,
            status,
            control,
            hub,
            pump: Arc::new(Pump::new(bridge.clone())),
            bridge,
            clients: HashMap::new(),
            sharing: true,
            started_at: None,
            error: None,
            aware_slots,
            netmon,
            rebuild: false,
            #[cfg(test)]
            panic_in_start: false,
            #[cfg(test)]
            panic_in_stop: false,
        }));
        Self::spawn_pending_poll(&core);
        Ok(core)
    }

    /// A start queued behind a drain goes ahead once the drain is done,
    /// whether or not anything is looking.
    fn spawn_pending_poll(core: &Arc<Mutex<Core>>) {
        let weak: Weak<Mutex<Core>> = Arc::downgrade(core);
        let handle = core.lock().unwrap().rt.handle().clone();
        handle.spawn(async move {
            loop {
                tokio::time::sleep(PENDING_EVERY).await;
                let Some(core) = weak.upgrade() else { return };
                let mut core = core.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(result) = core.host.poll_pending() {
                    core.after_start(result);
                }
            }
        });
    }

    /// The node's own identity, which attached apps share.
    pub fn identity(&self) -> &LocalIdentity {
        &self.me
    }

    /// The pump over the VpnService's tunnel. Cloned out so a caller can
    /// start, swap (which waits up to 2 s) or stop it without holding the
    /// core's lock.
    pub fn pump(&self) -> Arc<Pump> {
        self.pump.clone()
    }

    /// The resolvers other apps' non-`.fips` DNS queries are relayed to:
    /// those of the network the phone uses now. The tunnel advertises only
    /// the `fd00::53` sentinel, so every query comes here first.
    pub fn set_upstream_dns(&self, servers: Vec<std::net::SocketAddr>) {
        self.bridge.set_upstream_dns(servers);
    }

    pub fn phase(&self) -> Phase {
        if self.host.is_running() {
            Phase::On
        } else if self.host.is_pending() {
            Phase::Starting
        } else if self.host.is_stopping() {
            Phase::Stopping
        } else {
            Phase::Off
        }
    }

    /// Start the node, or queue the start behind a drain. Never blocks.
    pub fn start(&mut self) {
        self.error = None;
        if self.host.is_running() {
            return;
        }
        // Built now even when the start will queue behind a drain: the
        // queued start (`poll_pending`) needs a node to run, and a stop
        // used the last one up.
        if !self.host.has_node() || self.rebuild {
            match config::build_node(&self.data_dir) {
                Ok(node) => {
                    self.set_node(node);
                    self.rebuild = false;
                }
                Err(e) => {
                    self.error = Some(format!("{e}"));
                    return;
                }
            }
        }
        #[cfg(test)]
        if self.panic_in_start {
            panic!("test: panic halfway through start");
        }
        let result = self.host.start(self.rt.handle());
        self.after_start(result);
    }

    /// Hand a freshly built node to the host, keeping what belongs to it.
    fn set_node(&mut self, node: fips::Node) {
        self.aware_slots = aware_slots(&self.data_dir);
        self.netmon = node.netmon_trigger();
        self.host.set_node(node);
    }

    /// The network underneath moved: have the node check the path to
    /// each peer now, rather than at its next poll. Moves linked peers to
    /// the new network without a redial. Cheap and never blocks; a poke with
    /// the node off is spent at its next start.
    pub fn network_changed(&self) {
        self.netmon.poke();
    }

    fn after_start(&mut self, result: Result<Started, fips_host::node::NoNode>) {
        match result {
            Ok(Started::Running) => {
                self.started_at = Some(Instant::now());
                tracing::info!(npub = %self.me.npub(), "node started");
            }
            Ok(_) => {}
            Err(e) => self.error = Some(e.to_string()),
        }
    }

    /// Stop the node. Returns at once; the node drains in the background.
    /// Attached apps stay attached and resume when it is back.
    pub fn stop(&mut self) {
        #[cfg(test)]
        if self.panic_in_stop {
            panic!("test: panic inside stop");
        }
        self.host.stop();
        self.status.clear();
        self.started_at = None;
    }

    /// A call that changes the core panicked, leaving it however far the
    /// call got. Stop the node so it can't run half-started, say so in
    /// `error`, and have the next start build a fresh node. The error and
    /// the rebuild are set before the stop, so a panic inside `stop` can't
    /// lose them.
    pub fn stop_after_panic(&mut self) {
        self.rebuild = true;
        self.error = Some(PANIC_ERROR.into());
        self.stop();
    }

    /// Whether other apps may attach. Off lets every attached app go now.
    pub fn set_sharing(&mut self, on: bool) {
        self.sharing = on;
        if !on {
            for (_, a) in self.clients.drain() {
                a.handle.disconnect();
            }
        }
    }

    /// Attach the app with `uid`: its grant (JSON) and its end of the packet
    /// pipe. Attaching again replaces its previous attachment.
    pub fn attach(&mut self, uid: u32) -> Result<(String, OwnedFd), String> {
        if !self.sharing {
            return Err("sharing this node is turned off".into());
        }
        let attached = self.hub.attach().map_err(|e| e.to_string())?;
        let old = self.clients.insert(
            uid,
            Attachment {
                handle: attached.handle,
                since: Instant::now(),
            },
        );
        if let Some(old) = old {
            old.handle.disconnect();
        }
        tracing::info!(uid, "an app attached to the node");
        Ok((attached.grant.to_json(), attached.fd))
    }

    /// The handle to answer `uid`'s requests with, if attached. The caller
    /// awaits it outside the lock (a resolve can take seconds).
    pub fn client(&self, uid: u32) -> Option<(ClientHandle, tokio::runtime::Handle)> {
        let a = self.clients.get(&uid)?;
        Some((a.handle.clone(), self.rt.handle().clone()))
    }

    /// Let the `uid` app go and free its ports.
    pub fn detach(&mut self, uid: u32) {
        if let Some(a) = self.clients.remove(&uid) {
            a.handle.disconnect();
            tracing::info!(uid, "an app detached from the node");
        }
    }

    /// How many concurrent Wi-Fi Aware data paths the chipset says it
    /// carries. Used by the next node built, see `crate::lanes`. One built
    /// but not started yet is built again with it.
    pub fn set_aware_data_paths(&mut self, count: u8) {
        if let Err(e) = crate::lanes::store_aware_slots(&self.data_dir, count) {
            tracing::warn!(error = %e, "keeping the Wi-Fi Aware capability failed");
            return;
        }
        if !self.host.is_running()
            && !self.host.is_pending()
            && self.host.has_node()
            && self.aware_slots != aware_slots(&self.data_dir)
        {
            match config::build_node(&self.data_dir) {
                Ok(node) => self.set_node(node),
                Err(e) => tracing::warn!(error = %e, "rebuilding the node failed"),
            }
        }
    }

    /// Add a peer the user typed and save it. With an address it is dialled
    /// now if the node is up. Without one the node looks it up from its next
    /// start on: a running fips has no call that adds one (`connect` needs
    /// an address), so the app restarts it. Its connections to this phone
    /// pass the VPN's firewall at once.
    ///
    /// `name` is its nickname, numbered if another device has it, and works
    /// from the next start on too. Empty: none, or the one it had.
    pub fn add_peer(&mut self, npub: &str, addr: &str, name: &str) -> Result<(), String> {
        let mut peer = config::check_peer(npub, addr)?;
        if peer.npub == self.me.npub() {
            return Err("this is this phone's own npub".into());
        }
        let mut peers = config::load_peers(&self.data_dir);
        peer.alias = if name.trim().is_empty() {
            let old = peers.iter().find(|p| p.npub == peer.npub);
            old.and_then(|p| p.alias.clone())
        } else {
            Some(nickname::free(&peers, &peer.npub, name)?)
        };
        peers.retain(|p| p.npub != peer.npub);
        peers.push(peer.clone());
        self.save_peers(&peers)?;
        if self.host.is_running() {
            self.dial(&peer);
        }
        Ok(())
    }

    /// Give a saved peer another nickname, or none if `name` is empty. Works
    /// from the node's next start on.
    pub fn rename_peer(&mut self, npub: &str, name: &str) -> Result<(), String> {
        let mut peers = config::load_peers(&self.data_dir);
        let alias = if name.trim().is_empty() {
            None
        } else {
            Some(nickname::free(&peers, npub, name)?)
        };
        let peer = peers.iter_mut().find(|p| p.npub == npub);
        peer.ok_or("this device is not saved any more")?.alias = alias;
        self.save_peers(&peers)
    }

    /// The nickname the device `npub` would get for `name`.
    pub fn free_name(&self, npub: &str, name: &str) -> Result<String, String> {
        nickname::free(&config::load_peers(&self.data_dir), npub, name)
    }

    /// Forget a saved peer. Its connections to this phone are cut off now;
    /// for dials it takes effect at the next start.
    pub fn remove_peer(&mut self, npub: &str) -> Result<(), String> {
        let mut peers = config::load_peers(&self.data_dir);
        peers.retain(|p| p.npub != npub);
        self.save_peers(&peers)
    }

    fn save_peers(&mut self, peers: &[SavedPeer]) -> Result<(), String> {
        config::save_peers(&self.data_dir, peers).map_err(|e| e.to_string())?;
        let_in(&self.bridge, peers);
        // A node waiting for its start was built with the old list.
        self.rebuild |= self.host.has_node();
        Ok(())
    }

    /// Close every USB link without unplugging: the USB switch went off.
    /// Returns at once; the work runs on the node's runtime.
    ///
    /// The node has no call to close one path, so for each peer with a USB
    /// path: pin the USB path (so it is the active one), then `disconnect`
    /// the peer, which closes the active path's connection and drops the
    /// peer. Its other lanes find it again (mDNS, BLE, bootstrap), and with
    /// the USB lane off nothing relinks the cable. A USB path that survives
    /// shows in the status, and the app warns about it.
    pub fn drop_usb_links(&self) {
        if !self.host.is_running() {
            return;
        }
        let control = self.control.clone();
        let peers: Vec<String> = self
            .status
            .snapshot()
            .peers
            .iter()
            .filter(|p| {
                p.paths.iter().any(|path| path.transport_type == "usb") || p.transport == "usb"
            })
            .map(|p| p.npub.clone())
            .collect();
        if peers.is_empty() {
            return;
        }
        self.rt.spawn(async move {
            let usb = match usb_transport_id(&control).await {
                Some(id) => id,
                None => {
                    tracing::warn!("no USB transport to drop links on");
                    return;
                }
            };
            for npub in peers {
                let pin = control
                    .request("path_pin", Some(json!({"npub": npub, "transport": usb})))
                    .await;
                if let Err(e) = &pin {
                    // Already the only path, or multipath off: disconnect anyway.
                    tracing::debug!(%npub, error = %e, "pinning the USB path failed");
                }
                match control
                    .request("disconnect", Some(json!({"npub": npub})))
                    .await
                {
                    Ok(_) => tracing::info!(%npub, "USB link dropped: lane switched off"),
                    Err(e) => tracing::warn!(%npub, error = %e, "dropping a USB link failed"),
                }
            }
        });
    }

    fn dial(&self, peer: &SavedPeer) {
        let Some(addr) = peer.addr.clone() else {
            return;
        };
        let control = self.control.clone();
        let npub = peer.npub.clone();
        self.rt.spawn(async move {
            if let Err(e) = control
                .connect_peer(&npub, &addr, &config::lane_for(&addr))
                .await
            {
                tracing::warn!(%npub, error = %e, "dialling an added peer failed");
            }
        });
    }

    /// Everything the UI shows, as JSON. Never waits on the node.
    pub fn status_json(&mut self) -> String {
        // Notices a node whose task ended on its own. Only while running:
        // during a drain `ready()` queues a start, so calling it from a
        // status read would restart every node the user stopped.
        if self.host.is_running() {
            let _ = self.host.ready();
        }
        self.clients.retain(|_, a| a.handle.is_attached());
        let snapshot = self.status.snapshot();
        let peers: Vec<Value> = snapshot
            .peers
            .iter()
            .map(|p| {
                json!({
                    "npub": p.npub,
                    "connected": p.connected,
                    "transport": p.transport,
                    "address": p.transport_addr,
                    "srtt_ms": p.srtt_ms,
                    "name": p.display_name,
                    "last_seen_ms": p.last_seen_ms,
                    "authenticated_at_ms": p.authenticated_at_ms,
                    // Every path fips holds to the peer, the active one
                    // flagged. Empty until the paths are probed.
                    "paths": p.paths.iter().map(|path| json!({
                        "transport": path.transport_type,
                        "instance": path.instance,
                        "state": path.state,
                        "active": path.active,
                        "role": path.role,
                        "min_rtt_ms": path.min_rtt_ms,
                        "rtt_samples": path.rtt_samples,
                        "etx": path.etx,
                        "score": path.score,
                    })).collect::<Vec<_>>(),
                })
            })
            .collect();
        let saved: Vec<Value> = config::load_peers(&self.data_dir)
            .iter()
            .map(|p| json!({"npub": p.npub, "addr": p.addr, "device": p.device, "alias": p.alias}))
            .collect();
        let apps: Vec<Value> = self
            .clients
            .iter()
            .map(|(uid, a)| {
                json!({
                    "uid": uid,
                    "since_s": a.since.elapsed().as_secs(),
                    "grant": a.handle.grant().map(|g| serde_json::from_str::<Value>(&g.to_json()).unwrap_or(Value::Null)),
                })
            })
            .collect();
        json!({
            "phase": self.phase().as_str(),
            "npub": self.me.npub(),
            "address": self.me.addr().to_string(),
            "uptime_s": self.started_at.map(|t| t.elapsed().as_secs()),
            "linked": snapshot.peers.iter().filter(|p| p.connected).count(),
            "peers": peers,
            "peers_error": snapshot.error,
            "saved_peers": saved,
            "bootstrap": crate::bootstrap::pick(self.me.npub())
                .iter()
                .map(|r| json!({"name": r.name, "npub": r.npub}))
                .collect::<Vec<_>>(),
            "sharing": self.sharing,
            "aware_port": crate::lanes::AWARE_UDP_BASE_PORT,
            "aware_slots": self.aware_slots,
            "apps": apps,
            "radios": radios(),
            "error": self.error,
        })
        .to_string()
    }
}

impl Drop for Core {
    fn drop(&mut self) {
        self.host.stop();
    }
}

/// Answer an attached app's request (a `fips_host::share::Request` as JSON)
/// on the core's runtime, outside its lock. Blocks the calling thread (a
/// Binder thread) for at most the resolve timeout.
pub fn request(core: &Mutex<Core>, uid: u32, json: &str) -> String {
    let client = core.lock().unwrap_or_else(|e| e.into_inner()).client(uid);
    match client {
        Some((handle, rt)) => rt.block_on(handle.handle_json(json)),
        None => json!({"error": "not_attached", "message": "attach first"}).to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_new_core_is_off_and_knows_its_identity() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        assert_eq!(core.phase(), Phase::Off);
        let status: Value = serde_json::from_str(&core.status_json()).unwrap();
        assert_eq!(status["phase"], "off");
        assert!(status["npub"].as_str().unwrap().starts_with("npub1"));
        assert!(status["address"].as_str().unwrap().starts_with("fd"));
    }

    #[test]
    fn the_chipset_report_reaches_the_first_node() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        core.set_aware_data_paths(8);
        let status: Value = serde_json::from_str(&core.status_json()).unwrap();
        assert_eq!(status["aware_slots"], 8);
    }

    /// `Core::new` builds the first node, so a peer added before the first
    /// start is not in it: the start has to build another.
    #[test]
    fn a_peer_added_before_the_first_start_is_in_the_node_that_starts() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        let npub = fips::Identity::generate().npub();
        core.add_peer(&npub, "", "").unwrap();
        let status: Value = serde_json::from_str(&core.status_json()).unwrap();
        assert_eq!(
            status["saved_peers"],
            json!([{"npub": npub, "addr": null, "device": true, "alias": null}])
        );
        assert!(
            core.rebuild,
            "the next start must build a node with the peer"
        );
    }

    #[test]
    fn this_phone_is_not_added_to_itself() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        let own = core.identity().npub().to_string();
        assert!(core.add_peer(&own, "", "").is_err());
        assert!(core.add_peer(&own, "203.0.113.7:2121", "").is_err());
        assert!(config::load_peers(dir.path()).is_empty());
    }

    #[test]
    fn a_nickname_is_numbered_kept_changed_and_taken_away() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        let (a, b) = (
            fips::Identity::generate().npub(),
            fips::Identity::generate().npub(),
        );
        let names = || -> Vec<Option<String>> {
            let peers = config::load_peers(dir.path());
            peers.into_iter().map(|p| p.alias).collect()
        };
        core.add_peer(&a, "", "homelab").unwrap();
        assert_eq!(core.free_name(&b, "homelab").unwrap(), "homelab2");
        core.add_peer(&b, "", "homelab").unwrap();
        assert_eq!(names(), [Some("homelab".into()), Some("homelab2".into())]);
        // Added again without a name, it keeps the one it had.
        core.add_peer(&b, "203.0.113.7:2121", "").unwrap();
        assert_eq!(names()[1].as_deref(), Some("homelab2"));

        core.rename_peer(&a, "").unwrap();
        core.rename_peer(&b, "homelab").unwrap();
        assert_eq!(names(), [None, Some("homelab".into())]);
        assert!(core.rename_peer(&a, "not a name").is_err());
        core.remove_peer(&a).unwrap();
        assert!(core.rename_peer(&a, "homelab").is_err());
        assert_eq!(names(), [Some("homelab".into())]);
    }

    /// A panic inside `start`, caught the way the JNI `start` catches it,
    /// leaves the core's error set and the node stopped, and the next start
    /// builds a fresh node.
    #[test]
    fn a_panic_inside_start_stops_the_node_and_sets_the_error() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        core.lock().unwrap().panic_in_start = true;
        let with_core = |f: &dyn Fn(&mut Core)| {
            let mut guard = core.lock().unwrap_or_else(|e| e.into_inner());
            f(&mut guard)
        };

        crate::guard::guarded_or_reset(
            "start",
            (),
            || with_core(&|c| c.start()),
            || with_core(&|c| c.stop_after_panic()),
        );

        let mut c = core.lock().unwrap_or_else(|e| e.into_inner());
        assert_eq!(c.phase(), Phase::Off);
        assert!(!c.host.is_running() && !c.host.is_pending());
        assert!(c.rebuild, "the next start must build a fresh node");
        let status: Value = serde_json::from_str(&c.status_json()).unwrap();
        assert_eq!(status["phase"], "off");
        assert_eq!(status["error"], PANIC_ERROR);
    }

    /// A panic inside the stop that follows a caught panic still leaves the
    /// error and the rebuild set.
    #[test]
    fn a_panic_inside_the_reset_stop_keeps_the_error() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        {
            let mut c = core.lock().unwrap();
            c.panic_in_start = true;
            c.panic_in_stop = true;
        }
        let with_core = |f: &dyn Fn(&mut Core)| {
            let mut guard = core.lock().unwrap_or_else(|e| e.into_inner());
            f(&mut guard)
        };

        crate::guard::guarded_or_reset(
            "start",
            (),
            || with_core(&|c| c.start()),
            || with_core(&|c| c.stop_after_panic()),
        );

        let mut c = core.lock().unwrap_or_else(|e| e.into_inner());
        assert!(c.rebuild, "the next start must build a fresh node");
        let status: Value = serde_json::from_str(&c.status_json()).unwrap();
        assert_eq!(status["error"], PANIC_ERROR);
    }

    #[test]
    fn sharing_off_refuses_and_lets_go() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        let (grant, _fd) = core.attach(10_123).unwrap();
        assert!(grant.contains("npub1"));
        assert!(core.client(10_123).is_some());
        core.set_sharing(false);
        assert!(core.client(10_123).is_none());
        assert!(core.attach(10_123).is_err());
    }

    #[test]
    fn attaching_again_replaces_the_old_attachment() {
        let dir = tempfile::tempdir().unwrap();
        let core = Core::new(dir.path()).unwrap();
        let mut core = core.lock().unwrap();
        let _first = core.attach(10_200).unwrap();
        let (old, _) = core.client(10_200).unwrap();
        let _second = core.attach(10_200).unwrap();
        assert!(!old.is_attached());
        assert!(core.client(10_200).unwrap().0.is_attached());
    }
}
