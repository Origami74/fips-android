//! **FIPS for Android, native core.** One FIPS node on the phone, which other
//! apps use instead of running their own.
//!
//! - [`identity`] — the node's key, made on first run and kept in app storage.
//! - [`config`] — the node's config: Myco's lanes (a LAN UDP lane, an
//!   outbound-only internet lane) and the peers the user added.
//! - [`lanes`] — the UDP lanes' instances and ports, and how many Wi-Fi Aware
//!   sockets to bind.
//! - [`platform_peers`] — peers the phone found itself (mDNS on the LAN,
//!   Wi-Fi Aware), queued and handed to the running node over its control
//!   socket.
//! - `node_hooks` — the node's ends handed to the Android bridges.
//! - [`core`] — the node's lifecycle on one runtime, its status, and the
//!   share hub other apps attach to.
//! - [`dns_override`] — resolvers on the mesh, picked by npub, that take the
//!   VPN's non-`.fips` DNS instead of the network's, failing closed.
//!
//! The node runs with an app-owned TUN and no VPN. Its packets go through a
//! [`fips_host::tun::Bridge`] to this app's own netstack (which answers
//! pings) and to the apps attached through [`fips_host::share::Hub`]. Every
//! node-hosting piece comes from `fips-host`; this crate only wires it to
//! Android.
//!
//! The bridges (`*_bridge*.rs`, `platform_peers`, `node_hooks`, `lanes`) are
//! Myco's files, fitted: same names, same comments, so a fix in one repo can
//! be carried to the other by a diff. `NativeCore.kt` is their Kotlin side.

pub mod bootstrap;
pub mod config;
pub mod core;
pub mod dns_override;
pub mod identity;
pub mod lanes;
mod node_hooks;
pub mod platform_peers;
mod udp_fd_bridge;
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod usb_bridge;

#[cfg(target_os = "android")]
mod aware_bridge_jni;
#[cfg(target_os = "android")]
mod ble_bridge_jni;
#[cfg(target_os = "android")]
mod jni_abi;
#[cfg(target_os = "android")]
mod tun_bridge_jni;
#[cfg(target_os = "android")]
mod usb_bridge_jni;
