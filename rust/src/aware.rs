//! The Wi-Fi Aware lane, native half. Ported from Myco
//! (`myco-core/src/aware_bridge_jni.rs`, `udp_fd_bridge.rs`).
//!
//! A Wi-Fi Aware data path (NDP) ends in a kernel network interface, so this
//! lane needs no byte bridge: its bytes ride the node's UDP instances
//! `aware0`…`aware3` ([`crate::config::AWARE_INSTANCES`], ports 4872–4875).
//! The Kotlin `AwareRadio` runs discovery, brings each peer's NDP up, and
//! hands the peer to the node through `FipsNative.peerFound` as
//! `udp/aware<slot>` ([`crate::peers`]).
//!
//! What this module adds is the socket side. Every NDP is its own
//! `android.net.Network`, and a socket must be marked for a network
//! (`Network.bindSocket`) to reach a peer on it. A socket takes one mark, so
//! each peer gets a slot and Kotlin pins that slot's socket to that peer's
//! NDP. To do that Kotlin needs the sockets' fds: [`attach`] arms the node to
//! announce them ([`fips::Node::enable_app_owned_udp_fd`]), [`udp_fd`] files
//! them by instance, and `AwareNative.nextUdpTransportFd` hands each slot its
//! own. [`draining`] withdraws them before the node closes them.

mod udp_fd;

use jni::objects::{JClass, JString};
use jni::sys::{jint, jlong};
use jni::JNIEnv;

/// A node was built and is about to start: arm it to announce its UDP
/// sockets, so the Aware radio can pin its slots' sockets.
pub fn attach(node: &mut fips::Node) {
    udp_fd::install(node.enable_app_owned_udp_fd());
}

/// The node is about to drain: withdraw every fd, so the radio forgets the
/// numbers before the sockets behind them close.
pub fn draining() {
    udp_fd::withdraw_all();
}

/// The raw fd of the UDP instance `instance` (`"aware0"`…`"aware3"`), once it
/// is newer than `since_version`. Blocks up to `timeout_ms`.
///
/// Packs `(version << 32) | fd`: an unchanged version means nothing newer; a
/// new version with fd `-1` means the node withdrew the socket. Pass 0 first,
/// then the returned version. Only the Aware instances are served: this lane
/// pins what it is given, and pinning another lane's socket to an NDP would
/// cut that lane off.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_aware_AwareNative_nextUdpTransportFd(
    mut env: JNIEnv,
    _class: JClass,
    instance: JString,
    since_version: jlong,
    timeout_ms: jint,
) -> jlong {
    let since = since_version.max(0) as u64;
    let nothing = ((since << 32) | (-1i32 as u32 as u64)) as jlong;
    let Ok(instance) = env.get_string(&instance).map(String::from) else {
        return nothing;
    };
    if !crate::config::AWARE_INSTANCES.contains(&instance.as_str()) {
        tracing::warn!(%instance, "not an Aware UDP instance; no fd");
        return nothing;
    }
    let (version, fd) = udp_fd::next_fd(
        &instance,
        since,
        std::time::Duration::from_millis(timeout_ms.max(0) as u64),
    );
    ((version << 32) | (fd as u32 as u64)) as jlong
}
