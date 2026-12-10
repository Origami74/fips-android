//! Where the app plugs its platform bridges into the node's lifecycle, which
//! `fips_host::node::NodeHost` runs.

use fips_host::node::Hooks;

pub(crate) struct NodeHooks {
    pub(crate) bridge: fips_host::tun::Bridge,
}

impl Hooks for NodeHooks {
    /// Hand the node's app-owned ends to the Android bridges before it moves
    /// into its task. The host has no radios.
    fn attach(&self, node: &mut fips::Node) {
        // MSS ceiling from FIPS's effective IPv6 MTU (transport_mtu-77) minus
        // the IPv6+TCP headers — same as the system-TUN path's max_mss.
        let max_mss = node.effective_ipv6_mtu().saturating_sub(60);
        let (tun_outbound_tx, tun_inbound_rx) = node.enable_app_owned_tun();
        self.bridge
            .install(tun_outbound_tx, tun_inbound_rx, max_mss);
        #[cfg(target_os = "android")]
        attach_radios(node);
    }

    /// Withdraw the UDP descriptors, so the radios stop pinning a number that
    /// is about to be closed and may then be reused. Android-only like the
    /// `install` it undoes: on the host the lane registry belongs to the
    /// bridge's own tests, which this would race.
    fn draining(&self) {
        #[cfg(target_os = "android")]
        {
            crate::udp_fd_bridge::withdraw_all();
            // A radio built from now on waits for the next node, and one
            // that served this node is rebuilt for it.
            crate::ble_bridge_jni::draining();
            crate::usb_bridge::draining();
        }
    }
}

/// The radios' half of [`NodeHooks::attach`].
#[cfg(target_os = "android")]
fn attach_radios(node: &mut fips::Node) {
    // Let Android learn each UDP transport's raw fd once it opens, so
    // every lane can pin its own socket to its own local-only network
    // (the Wi-Fi Aware NDP, the `!FIPS` AP) — otherwise handshake
    // replies are lost to a competing validated default network (e.g.
    // cellular), and worse, a socket pinned to one lane's network
    // cannot reach the other lane's peers at all. Deliveries are
    // labelled with the instance name, so a radio can only ever be
    // handed its own descriptor.
    crate::udp_fd_bridge::install(node.enable_app_owned_udp_fd());
    // Hand this node's BLE radio slot to the JNI bridge. The radio
    // itself belongs to `BleLane` and may already be running (it
    // deliberately does not bounce the node when it starts a fresh
    // one), so the bridge installs whatever it is holding into the new
    // slot rather than waiting to be handed a radio.
    crate::ble_bridge_jni::set_radio_slot(node.enable_app_owned_ble_radio());
    // USB accessories opened before this node existed are handed to
    // it now, and later ones go straight to it.
    crate::usb_bridge::install(node.enable_app_owned_usb());
}
