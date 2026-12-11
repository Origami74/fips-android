//! The JNI surface, `Java_org_fips_node_FipsNative_*` (`FipsNative.kt`).
//!
//! One [`Core`] per process, made by `init`. Every call is short: none waits
//! on the node except `request`, which Kotlin calls only from a Binder
//! thread. Strings in and out are JSON where they carry more than one value.
//!
//! Every entry point runs its body through [`guarded`]: a panic unwinding
//! out of an `extern "system"` fn would abort the app, so it is caught,
//! logged, and the call returns an error answer (or does nothing).
//!
//! Android only: host `cargo test` drives [`Core`] directly, so this file is
//! checked by the cargo-ndk build.

use std::os::fd::{FromRawFd as _, IntoRawFd as _};
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::json;

use crate::core::{self, Core};
use crate::guard::guarded;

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
    let failed = guarded("init", Some("setting up the core panicked".into()), || {
        if CORE.get().is_some() {
            return None;
        }
        let data_dir = get_string(&mut env, &data_dir);
        match Core::new(Path::new(&data_dir)) {
            Ok(core) => {
                let _ = CORE.set(core);
                None
            }
            Err(e) => Some(format!("{e:#}")),
        }
    });
    match failed {
        None => std::ptr::null_mut(),
        Some(e) => jstr(&mut env, e),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_start(_env: JNIEnv, _class: JClass) {
    guarded("start", None, || with_core(|c| c.start()));
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_stop(_env: JNIEnv, _class: JClass) {
    guarded("stop", None, || with_core(|c| c.stop()));
}

/// Everything the UI shows, as JSON (see `Core::status_json`).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_status(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let status = guarded(
        "status",
        Some(json!({"phase": "off", "error": "internal error"}).to_string()),
        || with_core(|c| c.status_json()),
    )
    .unwrap_or_else(|| json!({"phase": "off", "error": "not set up"}).to_string());
    jstr(&mut env, status)
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_setSharing(
    _env: JNIEnv,
    _class: JClass,
    on: jboolean,
) {
    guarded("setSharing", None, || {
        with_core(|c| c.set_sharing(on != JNI_FALSE))
    });
}

/// Attach the app with `uid`: `{"fd": n, "grant": {...}}` or `{"error": "..."}`.
/// Kotlin adopts the fd into a `ParcelFileDescriptor` and hands it over.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_attach(
    mut env: JNIEnv,
    _class: JClass,
    uid: jint,
) -> jstring {
    let answer = match guarded("attach", Some(Err("internal error".into())), || {
        with_core(|c| c.attach(uid as u32))
    }) {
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
    let answer = guarded(
        "request",
        Some(json!({"error": "internal_error"}).to_string()),
        || core().map(|c| core::request(c, uid as u32, &request)),
    )
    .unwrap_or_else(|| json!({"error": "not_set_up"}).to_string());
    jstr(&mut env, answer)
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_detach(
    _env: JNIEnv,
    _class: JClass,
    uid: jint,
) {
    guarded("detach", None, || with_core(|c| c.detach(uid as u32)));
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
    match guarded("addPeer", Some(Err("internal error".into())), || {
        with_core(|c| c.add_peer(&npub, &addr))
    }) {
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
    guarded("removePeer", None, || {
        with_core(|c| {
            if let Err(e) = c.remove_peer(&npub) {
                tracing::warn!(error = %e, "removing a saved peer failed");
            }
        })
    });
}

/// The USB switch went off: close the USB links without an unplug.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_dropUsbLinks(_env: JNIEnv, _class: JClass) {
    guarded("dropUsbLinks", None, || with_core(|c| c.drop_usb_links()));
}

/// Pump the VpnService tunnel's `fd` (a detached duplicate; ownership passes
/// here). Replaces any pump running. False when `fd` is not a descriptor.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_tunStart(
    _env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jboolean {
    if fd < 0 {
        return JNI_FALSE;
    }
    // SAFETY: Kotlin detached this descriptor and hands over sole ownership.
    // Taken first, so a panic below still closes it.
    let fd = unsafe { std::os::fd::OwnedFd::from_raw_fd(fd) };
    guarded("tunStart", JNI_FALSE, || {
        let Some(pump) = with_core(|c| c.pump()) else {
            return JNI_FALSE;
        };
        pump.start(fd);
        JNI_TRUE
    })
}

/// Move the pump onto the `fd` of a tunnel just re-established with new
/// routes, keeping queue and firewall state. True once the old fd is no
/// longer used; false means the pump stopped and Kotlin starts it afresh.
/// Blocks up to two seconds.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_tunSwap(
    _env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jboolean {
    if fd < 0 {
        return JNI_FALSE;
    }
    // SAFETY: as in tunStart.
    let fd = unsafe { std::os::fd::OwnedFd::from_raw_fd(fd) };
    guarded("tunSwap", JNI_FALSE, || {
        let Some(pump) = with_core(|c| c.pump()) else {
            return JNI_FALSE;
        };
        match pump.swap(fd) {
            Ok(()) => JNI_TRUE,
            Err(e) => {
                tracing::warn!(error = %e, "TUN swap failed; Kotlin restarts the pump");
                JNI_FALSE
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_tunStop(_env: JNIEnv, _class: JClass) {
    guarded("tunStop", (), || {
        if let Some(pump) = with_core(|c| c.pump()) {
            pump.stop();
        }
    });
}

/// The upstream resolvers, comma-separated (`8.8.8.8,2a00::53`; port 53
/// unless given).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_setUpstreamDns(
    mut env: JNIEnv,
    _class: JClass,
    servers: JString,
) {
    let list = get_string(&mut env, &servers);
    guarded("setUpstreamDns", None, || {
        let parsed: Vec<std::net::SocketAddr> = list
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .filter_map(|s| {
                s.parse::<std::net::SocketAddr>()
                    .ok()
                    .or_else(|| s.parse::<std::net::IpAddr>().ok().map(|ip| (ip, 53).into()))
            })
            .collect();
        with_core(|c| c.set_upstream_dns(parsed))
    });
}

/// A peer the LAN browser found. Never blocks (see `crate::peers`).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_peerFound(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
    address: JString,
    transport: JString,
) -> jboolean {
    let npub = get_string(&mut env, &npub);
    let address = get_string(&mut env, &address);
    let transport = get_string(&mut env, &transport);
    guarded("peerFound", JNI_FALSE, || {
        if crate::peers::push(&npub, &address, &transport) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}
