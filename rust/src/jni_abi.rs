//! The JNI surface, `Java_org_fips_node_FipsNative_*` (`FipsNative.kt`).
//!
//! One [`Core`] per process, made by `init`. Every call is short: none waits
//! on the node except `request`, which Kotlin calls only from a Binder
//! thread. Strings in and out are JSON where they carry more than one value.
//!
//! Android only: host `cargo test` drives [`Core`] directly, so this file is
//! checked by the cargo-ndk build.

use std::os::fd::IntoRawFd as _;
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE};
use jni::JNIEnv;
use serde_json::json;

use crate::core::{self, Core};

static CORE: OnceLock<Arc<Mutex<Core>>> = OnceLock::new();

fn core() -> Option<&'static Arc<Mutex<Core>>> {
    CORE.get()
}

fn with_core<T>(f: impl FnOnce(&mut Core) -> T) -> Option<T> {
    let core = core()?;
    let mut guard = core.lock().unwrap_or_else(|e| e.into_inner());
    Some(f(&mut guard))
}

fn jstr(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s)
        .map(|o| o.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn get_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(|js| js.into()).unwrap_or_default()
}

/// `tracing` (ours and fips's) to logcat, tag `fips`. INFO by default.
fn init_logging() {
    use std::sync::Once;
    static INIT: Once = Once::new();
    INIT.call_once(|| {
        use tracing_subscriber::layer::SubscriberExt;
        use tracing_subscriber::util::SubscriberInitExt;
        use tracing_subscriber::EnvFilter;
        let writer = paranoid_android::AndroidLogMakeWriter::new("fips".to_owned());
        let _ = tracing_subscriber::registry()
            .with(
                tracing_subscriber::fmt::layer()
                    .with_ansi(false)
                    .with_writer(writer),
            )
            .with(EnvFilter::new("info"))
            .try_init();
    });
}

/// Set up the core on `dataDir` (the app's no-backup files dir). Returns
/// null on success, or why it failed. A second call does nothing.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_init(
    mut env: JNIEnv,
    _class: JClass,
    data_dir: JString,
) -> jstring {
    init_logging();
    if CORE.get().is_some() {
        return std::ptr::null_mut();
    }
    let data_dir = get_string(&mut env, &data_dir);
    match Core::new(Path::new(&data_dir)) {
        Ok(core) => {
            let _ = CORE.set(core);
            std::ptr::null_mut()
        }
        Err(e) => jstr(&mut env, format!("{e:#}")),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_start(_env: JNIEnv, _class: JClass) {
    with_core(|c| c.start());
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_stop(_env: JNIEnv, _class: JClass) {
    with_core(|c| c.stop());
}

/// The network underneath moved (`NetworkWatch.kt`). See
/// `Core::network_changed`.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_networkChanged(_env: JNIEnv, _class: JClass) {
    with_core(|c| c.network_changed());
}

/// Everything the UI shows, as JSON (see `Core::status_json`).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_status(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let status = with_core(|c| c.status_json())
        .unwrap_or_else(|| json!({"phase": "off", "error": "not set up"}).to_string());
    jstr(&mut env, status)
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_setSharing(
    _env: JNIEnv,
    _class: JClass,
    on: jboolean,
) {
    with_core(|c| c.set_sharing(on != JNI_FALSE));
}

/// Attach the app with `uid`: `{"fd": n, "grant": {...}}` or `{"error": "..."}`.
/// Kotlin adopts the fd into a `ParcelFileDescriptor` and hands it over.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_attach(
    mut env: JNIEnv,
    _class: JClass,
    uid: jint,
) -> jstring {
    let answer = match with_core(|c| c.attach(uid as u32)) {
        Some(Ok((grant, fd))) => {
            let grant: serde_json::Value = serde_json::from_str(&grant).unwrap_or_default();
            json!({"fd": fd.into_raw_fd(), "grant": grant})
        }
        Some(Err(e)) => json!({"error": e}),
        None => json!({"error": "not set up"}),
    };
    jstr(&mut env, answer.to_string())
}

/// One request from the `uid` app (`fips_host::share::Request` JSON); the
/// `Response` JSON. Blocks the calling Binder thread.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_request(
    mut env: JNIEnv,
    _class: JClass,
    uid: jint,
    request: JString,
) -> jstring {
    let request = get_string(&mut env, &request);
    let answer = match core() {
        Some(c) => core::request(c, uid as u32, &request),
        None => json!({"error": "not_set_up"}).to_string(),
    };
    jstr(&mut env, answer)
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_detach(
    _env: JNIEnv,
    _class: JClass,
    uid: jint,
) {
    with_core(|c| c.detach(uid as u32));
}

/// Add a peer the user typed. Null on success, or why not.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_addPeer(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
    addr: JString,
) -> jstring {
    let npub = get_string(&mut env, &npub);
    let addr = get_string(&mut env, &addr);
    match with_core(|c| c.add_peer(&npub, &addr)) {
        Some(Ok(())) => std::ptr::null_mut(),
        Some(Err(e)) => jstr(&mut env, e),
        None => jstr(&mut env, "not set up".into()),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_removePeer(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
) {
    let npub = get_string(&mut env, &npub);
    with_core(|c| {
        if let Err(e) = c.remove_peer(&npub) {
            tracing::warn!(error = %e, "removing a saved peer failed");
        }
    });
}

/// The USB switch went off: close the USB links without an unplug.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_dropUsbLinks(_env: JNIEnv, _class: JClass) {
    with_core(|c| c.drop_usb_links());
}

/// The VpnService tunnel's pump, once the core is set up.
pub(crate) fn pump() -> Option<Arc<fips_host::tun::Pump>> {
    with_core(|c| c.pump())
}

/// The resolvers other apps' non-`.fips` DNS goes to.
pub(crate) fn set_upstream_dns(servers: Vec<std::net::SocketAddr>) {
    with_core(|c| c.set_upstream_dns(servers));
}

/// How many peers the Wi-Fi Aware chipset can carry at once. Kept; the next
/// node built binds that many sockets (see `crate::lanes::aware_udp_slots`).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_setAwareDataPaths(
    _env: JNIEnv,
    _class: JClass,
    count: jint,
) {
    let count = u8::try_from(count.max(0)).unwrap_or(u8::MAX);
    with_core(|c| c.set_aware_data_paths(count));
}
