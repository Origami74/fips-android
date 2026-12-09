//! BLE lane: the bridge between the Kotlin `BleRadio`
//! (`org.fips.node.ble`) and fips's Android BLE backend.
//!
//! Kotlin owns the radio. This module is the glue:
//!
//! - [`KotlinRadio`] implements fips's `AndroidRadio` by calling methods on the
//!   Kotlin `BleRadio` over JNI (`listen`, `connect`, `startAdvertising`, …).
//!   These are rare control upcalls; the byte path never crosses here.
//! - The `Java_org_fips_node_ble_BleNative_*` exports are what the Kotlin
//!   radio calls to push inbound bytes and events into the bridge and to pull
//!   outbound bytes.
//!
//! Ported from Myco's `ble_bridge_jni.rs`. Two things differ: Kotlin's handle
//! names an entry in a registry rather than a leaked pointer, so a late call
//! after the radio is gone finds nothing instead of freed memory; and a bridge
//! that served a node that has since drained is never handed to the next one
//! (the old node's transport took its accept and scan fan-ins), the radio is
//! asked to rebuild instead.

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, JNI_FALSE};
use jni::{JNIEnv, JavaVM};

use fips::transport::ble::addr::BleAddr;
use fips::transport::ble::io_android::{AndroidBleBridge, AndroidRadio, BleRadioSlot};

/// Adapter tag in every address Kotlin hands over (`ble0/AA:BB:…`).
const ADAPTER: &str = "ble0";

// ============================================================================
// JavaVM
// ============================================================================

/// The process's JavaVM, captured by `BleNative.init`. Needed to attach the
/// node's runtime threads before a control upcall into the Kotlin radio.
static JAVA_VM: OnceLock<JavaVM> = OnceLock::new();

/// Run `f` with a JNIEnv attached to the current thread. `default` if the VM
/// was never captured or the attach fails.
fn with_env<R>(default: R, f: impl FnOnce(&mut JNIEnv) -> R) -> R {
    let Some(vm) = JAVA_VM.get() else {
        return default;
    };
    match vm.attach_current_thread() {
        Ok(mut guard) => {
            let out = f(&mut guard);
            // A Kotlin exception must not stay pending on a thread that goes
            // on to make other JNI calls.
            if guard.exception_check().unwrap_or(false) {
                let _ = guard.exception_describe();
                let _ = guard.exception_clear();
            }
            out
        }
        Err(_) => default,
    }
}

// ============================================================================
// KotlinRadio: fips's AndroidRadio over JNI
// ============================================================================

/// The Kotlin `BleRadio` the bridge issues commands to.
struct KotlinRadio {
    radio: GlobalRef,
}

impl KotlinRadio {
    fn call_void(&self, name: &str, sig: &str, args: &[JValue]) {
        with_env((), |env| {
            let _ = env.call_method(&self.radio, name, sig, args);
        });
    }

    /// Ask the Kotlin lane to replace this radio with a fresh one.
    fn request_rebuild(&self) {
        self.call_void("requestRebuild", "()V", &[]);
    }
}

impl AndroidRadio for KotlinRadio {
    fn listen(&self) -> u16 {
        with_env(0, |env| {
            env.call_method(&self.radio, "listen", "()I", &[])
                .and_then(|v| v.i())
                .ok()
                .and_then(|psm| u16::try_from(psm).ok())
                .unwrap_or(0)
        })
    }

    fn connect(&self, connect_id: i64, addr: &BleAddr, psm: u16) {
        let addr_str = addr.to_string_repr();
        with_env((), |env| {
            if let Ok(jaddr) = env.new_string(&addr_str) {
                let _ = env.call_method(
                    &self.radio,
                    "connect",
                    "(JLjava/lang/String;I)V",
                    &[
                        JValue::Long(connect_id),
                        JValue::Object(&jaddr),
                        JValue::Int(i32::from(psm)),
                    ],
                );
            }
        });
    }

    fn start_advertising(&self, psm: u16) {
        self.call_void("startAdvertising", "(I)V", &[JValue::Int(i32::from(psm))]);
    }

    fn stop_advertising(&self) {
        self.call_void("stopAdvertising", "()V", &[]);
    }

    fn start_scanning(&self) {
        self.call_void("startScanning", "()V", &[]);
    }

    fn stop_scanning(&self) {
        self.call_void("stopScanning", "()V", &[]);
    }

    fn close_channel(&self, ch_id: i64) {
        self.call_void("closeChannel", "(J)V", &[JValue::Long(ch_id)]);
    }
}

// ============================================================================
// Installation: matching the node's lifecycle to the radio's
// ============================================================================

/// The running node's radio slot and the radio Kotlin last built. Either can
/// come first (the lane starts right after `FipsNative.start`, which builds
/// the node on another thread), so both are kept and married whenever one
/// changes.
struct Installation {
    slot: Option<Arc<BleRadioSlot>>,
    bridge: Option<Held>,
}

struct Held {
    bridge: Arc<AndroidBleBridge>,
    radio: Arc<KotlinRadio>,
    /// Installed in a node that has since drained. That node's transport
    /// took the bridge's accept and scan fan-ins, which cannot be handed to
    /// another node, so this bridge never goes into a new slot: the radio is
    /// rebuilt instead.
    spent: bool,
}

static INSTALLATION: Mutex<Installation> = Mutex::new(Installation {
    slot: None,
    bridge: None,
});

fn installation() -> std::sync::MutexGuard<'static, Installation> {
    INSTALLATION.lock().unwrap_or_else(|e| e.into_inner())
}

/// A node was built and is about to start: take its radio slot, and install
/// the radio Kotlin is running, if any.
pub fn attach(node: &mut fips::Node) {
    let slot = node.enable_app_owned_ble_radio();
    let rebuild = {
        let mut install = installation();
        let rebuild = match install.bridge.as_ref() {
            Some(held) if held.spent => Some(Arc::clone(&held.radio)),
            Some(held) => {
                slot.install(Arc::clone(&held.bridge));
                None
            }
            None => None,
        };
        install.slot = Some(slot);
        rebuild
    };
    // Outside the lock: the upcall only posts to the lane's handler, but a
    // JNI call has no business holding it either way.
    if let Some(radio) = rebuild {
        tracing::info!("BLE radio served a node that drained; asking the lane to rebuild it");
        radio.request_rebuild();
    }
}

/// The node is about to drain: forget its slot, so a radio built from now on
/// waits for the next node instead of going into one that is ending. The
/// radio it holds is marked spent (see [`Held::spent`]).
pub fn draining() {
    let mut install = installation();
    let Some(slot) = install.slot.take() else {
        return;
    };
    if let Some(held) = install.bridge.as_mut() {
        if slot
            .current()
            .is_some_and(|c| Arc::ptr_eq(&c, &held.bridge))
        {
            held.spent = true;
        }
    }
}

/// Record the radio Kotlin just built and install it in the current slot.
fn set_radio_bridge(bridge: Arc<AndroidBleBridge>, radio: Arc<KotlinRadio>) {
    let mut install = installation();
    if let Some(slot) = install.slot.as_ref() {
        slot.install(Arc::clone(&bridge));
    }
    install.bridge = Some(Held {
        bridge,
        radio,
        spent: false,
    });
}

/// Retract a radio Kotlin shut down, out of the node's slot too. Only the one
/// it was handed: a newer radio may already be installed, and a stop racing a
/// start must not take that one down.
fn clear_radio_bridge(bridge: &Arc<AndroidBleBridge>) {
    let mut install = installation();
    if !install
        .bridge
        .as_ref()
        .is_some_and(|held| Arc::ptr_eq(&held.bridge, bridge))
    {
        return;
    }
    install.bridge = None;
    if let Some(slot) = install.slot.as_ref() {
        if slot.current().is_some_and(|c| Arc::ptr_eq(&c, bridge)) {
            slot.clear();
        }
    }
}

// ============================================================================
// Handles
// ============================================================================

/// Bridges by the handle Kotlin holds. A handle released here is simply not
/// found by a call that arrives late (a dial answered after the radio shut
/// down, a reader winding down), which then reports the channel gone.
struct Registry {
    next: jlong,
    bridges: HashMap<jlong, Arc<AndroidBleBridge>>,
}

static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();

fn registry() -> std::sync::MutexGuard<'static, Registry> {
    REGISTRY
        .get_or_init(|| {
            Mutex::new(Registry {
                next: 1,
                bridges: HashMap::new(),
            })
        })
        .lock()
        .unwrap_or_else(|e| e.into_inner())
}

fn bridge(handle: jlong) -> Option<Arc<AndroidBleBridge>> {
    if handle == 0 {
        return None;
    }
    registry().bridges.get(&handle).cloned()
}

fn jstring_to_addr(env: &mut JNIEnv, s: &JString) -> Option<BleAddr> {
    let owned: String = env.get_string(s).ok()?.into();
    BleAddr::parse(&owned).ok()
}

fn mtu(v: jint) -> u16 {
    u16::try_from(v.max(0)).unwrap_or(u16::MAX)
}

/// Android's `ScanResult.rssi` in dBm. `127` is the platform's "unknown".
fn rssi_from_jint(rssi: jint) -> Option<i16> {
    match rssi {
        127 => None,
        v => i16::try_from(v).ok(),
    }
}

// ============================================================================
// JNI exports (org.fips.node.ble.BleNative)
// ============================================================================

/// Capture the JavaVM. Called once before the first radio is built.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_init(env: JNIEnv, _class: JClass) {
    if let Ok(vm) = env.get_java_vm() {
        let _ = JAVA_VM.set(vm);
    }
}

/// Build a bridge over a Kotlin `BleRadio`, install it in the node's slot (or
/// hold it until a node hands one over), and return its handle. 0 on failure.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_bridgeNew(
    env: JNIEnv,
    _class: JClass,
    radio: JObject,
) -> jlong {
    let Ok(global) = env.new_global_ref(&radio) else {
        return 0;
    };
    let radio = Arc::new(KotlinRadio { radio: global });
    let bridge = AndroidBleBridge::new(Arc::clone(&radio) as Arc<dyn AndroidRadio>);
    let handle = {
        let mut reg = registry();
        let handle = reg.next;
        reg.next += 1;
        reg.bridges.insert(handle, Arc::clone(&bridge));
        handle
    };
    set_radio_bridge(bridge, radio);
    handle
}

/// The radio behind `handle` shut down: take it out of the node's slot and
/// release the handle.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_release(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let removed = registry().bridges.remove(&handle);
    if let Some(bridge) = removed {
        clear_radio_bridge(&bridge);
    }
}

/// Kotlin accepted an inbound L2CAP channel. Returns its channel id, or 0
/// (close the socket).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_deliverInbound(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    addr: JString,
    send_mtu: jint,
    recv_mtu: jint,
) -> jlong {
    let Some(bridge) = bridge(handle) else {
        return 0;
    };
    let Some(addr) = jstring_to_addr(&mut env, &addr) else {
        return 0;
    };
    bridge.deliver_inbound(addr, mtu(send_mtu), mtu(recv_mtu))
}

/// Kotlin finished (ok) or failed a dial. Returns the channel id, or 0 (close
/// the socket).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_deliverConnectResult(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    connect_id: jlong,
    ok: jboolean,
    addr: JString,
    send_mtu: jint,
    recv_mtu: jint,
) -> jlong {
    let Some(bridge) = bridge(handle) else {
        return 0;
    };
    let addr = jstring_to_addr(&mut env, &addr).unwrap_or(BleAddr {
        adapter: ADAPTER.to_string(),
        device: [0; 6],
    });
    bridge.deliver_connect_result(
        connect_id,
        ok != JNI_FALSE,
        addr,
        mtu(send_mtu),
        mtu(recv_mtu),
    )
}

/// Kotlin heard a FIPS advert carrying `psm`.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_deliverScan(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    addr: JString,
    psm: jint,
    rssi: jint,
) {
    let Some(bridge) = bridge(handle) else {
        return;
    };
    if let Some(addr) = jstring_to_addr(&mut env, &addr) {
        let psm = u16::try_from(psm).unwrap_or(0);
        bridge.deliver_scan(addr, psm, rssi_from_jint(rssi));
    }
}

/// Kotlin read `len` bytes off channel `ch_id`. Waits while the channel's
/// inbound queue is full (the reader is a dedicated thread, and L2CAP flow
/// control then pushes back on the peer): a dropped chunk would desync the
/// FMP reframer for the rest of the link. False: the channel is gone.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_channelDeliverRecv(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    ch_id: jlong,
    data: JByteArray,
    len: jint,
) -> jboolean {
    let Some(bridge) = bridge(handle) else {
        return JNI_FALSE;
    };
    let n = usize::try_from(len).unwrap_or(0);
    let mut buf = vec![0i8; n];
    if env.get_byte_array_region(&data, 0, &mut buf).is_err() {
        return JNI_FALSE;
    }
    let bytes: Vec<u8> = buf.into_iter().map(|b| b as u8).collect();
    jboolean::from(bridge.deliver_recv_blocking(ch_id, &bytes))
}

/// Kotlin's channel closed (EOF, socket gone).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_channelClosed(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    ch_id: jlong,
) {
    if let Some(bridge) = bridge(handle) {
        bridge.channel_closed(ch_id);
    }
}

/// Kotlin's writer pulls the next outbound packet, waiting up to
/// `timeout_ms`. >0: bytes written into `out`; 0: timed out, ask again; -1:
/// the channel is closed, stop.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_ble_BleNative_channelNextSend(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    ch_id: jlong,
    out: JByteArray,
    timeout_ms: jint,
) -> jint {
    let Some(bridge) = bridge(handle) else {
        return -1;
    };
    let timeout = Duration::from_millis(u64::try_from(timeout_ms).unwrap_or(0));
    match bridge.next_send(ch_id, timeout) {
        Some(bytes) => {
            let cap = usize::try_from(env.get_array_length(&out).unwrap_or(0)).unwrap_or(0);
            if bytes.len() > cap {
                // The buffer is sized well above the reported MTU, so this
                // should not happen; a truncated packet would desync the
                // peer's framer, so the channel goes instead.
                tracing::warn!(
                    ch_id,
                    len = bytes.len(),
                    cap,
                    "BLE packet larger than the writer's buffer; closing the channel"
                );
                bridge.channel_closed(ch_id);
                return -1;
            }
            let i8buf: Vec<i8> = bytes.iter().map(|&b| b as i8).collect();
            if env.set_byte_array_region(&out, 0, &i8buf).is_err() {
                return -1;
            }
            jint::try_from(i8buf.len()).unwrap_or(-1)
        }
        None if bridge.channel_open(ch_id) => 0,
        None => -1,
    }
}
