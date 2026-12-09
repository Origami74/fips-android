package org.fips.node.usb

import org.fips.node.FipsNative

/** The USB lane's half of the native core (`rust/src/usb.rs`). */
object UsbNative {
    init {
        // The library is loaded by FipsNative's initialiser.
        FipsNative.javaClass
    }

    /** An opened accessory's detached descriptor; ownership passes to the
     *  core, which closes it when the link ends. False: not taken. */
    external fun attachAccessory(fd: Int): Boolean

    /** A detached duplicate of a host-role device's descriptor; ownership
     *  passes to the core. False: not taken. */
    external fun attachHostDevice(fd: Int): Boolean

    /** Close the descriptors still waiting for a node to start. */
    external fun dropPending()
}
