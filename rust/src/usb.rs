//! The USB lane: hands cables the Kotlin side opened to the node's USB
//! transport (`fips::transport::usb`, Android Open Accessory).
//!
//! Two ways a cable reaches the node, one per side of it:
//!
//! - **Accessory.** A USB host (a desktop fips node, or another phone)
//!   switched this phone into accessory mode; Android starts
//!   `UsbAccessoryActivity`, which opens the accessory and passes its
//!   descriptor here.
//! - **Host.** This phone holds the cable's host role and another phone is
//!   plugged in; `UsbDeviceActivity` (or `UsbHostWatcher`) opens the device
//!   and passes a duplicate of its descriptor here. The node switches it into
//!   accessory mode; it comes back as a new device and is handed over again,
//!   and that time the node links with it.
//!
//! Either way the node owns the descriptor from then on
//! ([`fips::transport::usb::UsbAttach`]): the USB transport runs the link
//! hello and the node dials the peer it names.
//!
//! A descriptor can arrive before there is a node to give it to: plugging in
//! is what starts the app when it is not running, and the node comes up after
//! that, from the `NodeService` the activity starts. So a descriptor that
//! finds no node is held and handed over by [`attach`] when the next node is
//! armed. A draining node gives its handle back ([`draining`]), so nothing is
//! handed to a node that is going away. Process-global, like the other
//! bridges: the JNI calls never take the core's lock.

use std::os::fd::{FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use fips::transport::usb::UsbAttach;
use jni::objects::JClass;
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// A descriptor from Kotlin, waiting for a node.
enum Handed {
    Accessory(OwnedFd),
    HostDevice(OwnedFd),
}

struct Bridge {
    /// The running node's USB handle, from [`attach`] until [`draining`].
    attach: Option<UsbAttach>,
    /// Descriptors opened while no node was armed.
    pending: Vec<Handed>,
}

static BRIDGE: Mutex<Bridge> = Mutex::new(Bridge {
    attach: None,
    pending: Vec::new(),
});

/// Labels for links, unique for the life of the process.
static NEXT_LINK: AtomicU64 = AtomicU64::new(0);

fn lock() -> std::sync::MutexGuard<'static, Bridge> {
    BRIDGE.lock().unwrap_or_else(|e| e.into_inner())
}

fn hand_over(attach: &UsbAttach, handed: Handed) {
    let n = NEXT_LINK.fetch_add(1, Ordering::Relaxed);
    match handed {
        Handed::Accessory(fd) => {
            let label = format!("accessory{n}");
            tracing::info!(link = %label, "USB accessory handed to the node");
            attach.accessory(fd, label);
        }
        Handed::HostDevice(fd) => {
            let label = format!("device{n}");
            tracing::info!(link = %label, "USB device handed to the node");
            attach.host_device(fd, label);
        }
    }
}

/// A node was built and is about to start: descriptors that were waiting for
/// a node go to it now, later ones straight to it.
pub fn attach(node: &mut fips::Node) {
    let attach = node.enable_app_owned_usb();
    let mut bridge = lock();
    for handed in std::mem::take(&mut bridge.pending) {
        hand_over(&attach, handed);
    }
    bridge.attach = Some(attach);
}

/// The node is about to drain: descriptors from now on wait for the next
/// node instead of going to this one. Its links close with it.
pub fn draining() {
    lock().attach = None;
}

fn handed(handed: Handed) {
    let mut bridge = lock();
    match &bridge.attach {
        Some(attach) => hand_over(attach, handed),
        None => {
            tracing::info!("USB descriptor arrived before the node; holding it");
            bridge.pending.push(handed);
        }
    }
}

/// Take a descriptor Kotlin detached. None when `fd` is not one.
fn owned(fd: jint) -> Option<OwnedFd> {
    // SAFETY: Kotlin detached this descriptor and hands over sole ownership.
    (fd >= 0).then(|| unsafe { OwnedFd::from_raw_fd(fd) })
}

/// Kotlin opened an Android Open Accessory and detached its descriptor
/// (`ParcelFileDescriptor.detachFd()`): ownership passes here, and Kotlin must
/// not close it. False when `fd` is not a descriptor, in which case nothing
/// was taken.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_usb_UsbNative_attachAccessory(
    _env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jboolean {
    match owned(fd) {
        Some(fd) => {
            handed(Handed::Accessory(fd));
            JNI_TRUE
        }
        None => JNI_FALSE,
    }
}

/// Kotlin opened a USB device this phone is host of (`UsbDeviceConnection`)
/// and detached a duplicate of its descriptor: ownership passes here. The
/// node switches it into accessory mode, or links with it if it already is
/// one. False when `fd` is not a descriptor, in which case nothing was taken.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_usb_UsbNative_attachHostDevice(
    _env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jboolean {
    match owned(fd) {
        Some(fd) => {
            handed(Handed::HostDevice(fd));
            JNI_TRUE
        }
        None => JNI_FALSE,
    }
}

/// The lane stopped: close the descriptors no node has taken. While one is
/// held, Android cannot start the next accessory session on that cable.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_usb_UsbNative_dropPending(_env: JNIEnv, _class: JClass) {
    let dropped = std::mem::take(&mut lock().pending);
    if !dropped.is_empty() {
        tracing::info!(n = dropped.len(), "USB descriptors no node took closed");
    }
}
