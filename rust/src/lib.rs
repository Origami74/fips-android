//! **FIPS for Android, native core.** One FIPS node on the phone, which other
//! apps use instead of running their own.
//!
//! - [`identity`] — the node's key, made on first run and kept in app storage.
//! - [`config`] — the node's config: Myco's lanes (a LAN UDP lane, an
//!   outbound-only internet lane) and the peers the user added.
//! - [`peers`] — peers the phone found itself (mDNS on the LAN), queued and
//!   handed to the running node over its control socket.
//! - [`core`] — the node's lifecycle on one runtime, its status, and the
//!   share hub other apps attach to.
//! - [`guard`] — catches a panic before it crosses JNI and aborts the app.
//!
//! The node runs with an app-owned TUN and no VPN. Its packets go through a
//! [`fips_host::tun::Bridge`] to this app's own netstack (which answers
//! pings) and to the apps attached through [`fips_host::share::Hub`]. Every
//! node-hosting piece comes from `fips-host`; this crate only wires it to
//! Android.

pub mod bootstrap;
pub mod config;
pub mod core;
pub mod guard;
pub mod identity;
pub mod peers;
pub mod radios;

#[cfg(target_os = "android")]
mod aware;
#[cfg(target_os = "android")]
mod ble;
#[cfg(target_os = "android")]
mod jni_abi;
#[cfg(target_os = "android")]
mod usb;
