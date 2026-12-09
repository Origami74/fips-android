//! The phone's radios, each a lane into the node: BLE, Wi-Fi Aware and USB
//! (the LAN lane needs nothing here: it is plain UDP, and the app hands its
//! mDNS finds to [`crate::peers`]).
//!
//! The Kotlin side owns each radio and the user's switch for it. The node
//! side is always present (see [`crate::config::build_node`]): these hooks
//! hand each new node's ends to the radio bridges, whatever the switches say.

/// A node was built and is about to start: hand its ends to the bridges.
pub fn attach(node: &mut fips::Node) {
    #[cfg(target_os = "android")]
    {
        crate::ble::attach(node);
        crate::aware::attach(node);
        crate::usb::attach(node);
    }
    #[cfg(not(target_os = "android"))]
    let _ = node;
}

/// The node is about to drain: withdraw whatever a bridge holds of it.
pub fn draining() {
    #[cfg(target_os = "android")]
    {
        crate::ble::draining();
        crate::aware::draining();
        crate::usb::draining();
    }
}
