//! The JNI surface, `Java_org_fips_node_FipsNative_*` (`FipsNative.kt`).
//!
//! One [`Core`] per process, made by `init`. Every call is short: none waits
//! on the node except `request`, which Kotlin calls only from a Binder
//! thread. Strings in and out are JSON where they carry more than one value.
//!
//! Every entry point runs its body through [`guarded`]: a panic unwinding
//! out of an `extern "system"` fn would abort the app, so it is caught,
//! logged, and the call returns an error answer (or does nothing). Calls
//! that change the core use [`core_guarded`], which also stops the node and
//! sets the core's error (see [`Core::stop_after_panic`]).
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
use crate::guard::{guarded, guarded_or_reset};

static CORE: OnceLock<Arc<Mutex<Core>>> = OnceLock::new();

fn core() -> Option<&'static Arc<Mutex<Core>>> {
    CORE.get()
}

fn with_core<T>(f: impl FnOnce(&mut Core) -> T) -> Option<T> {
    let core = core()?;
    let mut guard = core.lock().unwrap_or_else(|e| e.into_inner());
    Some(f(&mut guard))
}

/// [`guarded`] for a call that changes the core: a panic also stops the node
/// and sets the core's error, so the next start builds a fresh one.
pub(crate) fn core_guarded<T>(call: &str, fallback: T, f: impl FnOnce() -> T) -> T {
    guarded_or_reset(call, fallback, f, || {
        with_core(|c| c.stop_after_panic());
    })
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
    core_guarded("start", (), || {
        with_core(|c| c.start());
    })
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_stop(_env: JNIEnv, _class: JClass) {
    core_guarded("stop", (), || {
        with_core(|c| c.stop());
    })
}

/// The network underneath moved (`NetworkWatch.kt`). See
/// `Core::network_changed`.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_networkChanged(_env: JNIEnv, _class: JClass) {
    // A poke that changes nothing in the core: no reset needed.
    guarded("networkChanged", (), || {
        with_core(|c| c.network_changed());
    })
}

/// Everything the UI shows, as JSON (see `Core::status_json`).
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_status(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let status = guarded(
        "status",
        json!({"phase": "off", "error": "internal error"}).to_string(),
        || {
            with_core(|c| c.status_json())
                .unwrap_or_else(|| json!({"phase": "off", "error": "not set up"}).to_string())
        },
    );
    jstr(&mut env, status)
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_setSharing(
    _env: JNIEnv,
    _class: JClass,
    on: jboolean,
) {
    core_guarded("setSharing", (), || {
        with_core(|c| c.set_sharing(on != JNI_FALSE));
    })
}

/// Attach the app with `uid`: `{"fd": n, "grant": {...}}` or `{"error": "..."}`.
/// Kotlin adopts the fd into a `ParcelFileDescriptor` and hands it over.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_attach(
    mut env: JNIEnv,
    _class: JClass,
    uid: jint,
) -> jstring {
    let answer = core_guarded(
        "attach",
        json!({"error": "internal error"}),
        || match with_core(|c| c.attach(uid as u32)) {
            Some(Ok((grant, fd))) => {
                let grant: serde_json::Value = serde_json::from_str(&grant).unwrap_or_default();
                json!({"fd": fd.into_raw_fd(), "grant": grant})
            }
            Some(Err(e)) => json!({"error": e}),
            None => json!({"error": "not set up"}),
        },
    );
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
    let answer = guarded(
        "request",
        json!({"error": "internal_error"}).to_string(),
        || {
            let request = get_string(&mut env, &request);
            match core() {
                Some(c) => core::request(c, uid as u32, &request),
                None => json!({"error": "not_set_up"}).to_string(),
            }
        },
    );
    jstr(&mut env, answer)
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_detach(
    _env: JNIEnv,
    _class: JClass,
    uid: jint,
) {
    core_guarded("detach", (), || {
        with_core(|c| c.detach(uid as u32));
    })
}

/// Add a peer the user typed, with a nickname or an empty one. Null on
/// success, or why not.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_addPeer(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
    addr: JString,
    name: JString,
) -> jstring {
    let failed = core_guarded("addPeer", Some("internal error".into()), || {
        let npub = get_string(&mut env, &npub);
        let addr = get_string(&mut env, &addr);
        let name = get_string(&mut env, &name);
        match with_core(|c| c.add_peer(&npub, &addr, &name)) {
            Some(Ok(())) => None,
            Some(Err(e)) => Some(e),
            None => Some("not set up".into()),
        }
    });
    match failed {
        None => std::ptr::null_mut(),
        Some(e) => jstr(&mut env, e),
    }
}

/// Change a saved peer's nickname, or take it away with an empty one. Null
/// on success, or why not.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_renamePeer(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
    name: JString,
) -> jstring {
    let failed = core_guarded("renamePeer", Some("internal error".into()), || {
        let npub = get_string(&mut env, &npub);
        let name = get_string(&mut env, &name);
        match with_core(|c| c.rename_peer(&npub, &name)) {
            Some(Ok(())) => None,
            Some(Err(e)) => Some(e),
            None => Some("not set up".into()),
        }
    });
    match failed {
        None => std::ptr::null_mut(),
        Some(e) => jstr(&mut env, e),
    }
}

/// The nickname a peer would get for this one, which another may have. Null
/// when it is no name.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_freeName(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
    name: JString,
) -> jstring {
    let free = guarded("freeName", None, || {
        let npub = get_string(&mut env, &npub);
        let name = get_string(&mut env, &name);
        with_core(|c| c.free_name(&npub, &name).ok()).flatten()
    });
    match free {
        None => std::ptr::null_mut(),
        Some(name) => jstr(&mut env, name),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_removePeer(
    mut env: JNIEnv,
    _class: JClass,
    npub: JString,
) {
    core_guarded("removePeer", (), || {
        let npub = get_string(&mut env, &npub);
        with_core(|c| {
            if let Err(e) = c.remove_peer(&npub) {
                tracing::warn!(error = %e, "removing a saved peer failed");
            }
        });
    })
}

/// The USB switch went off: close the USB links without an unplug.
#[no_mangle]
pub extern "system" fn Java_org_fips_node_FipsNative_dropUsbLinks(_env: JNIEnv, _class: JClass) {
    core_guarded("dropUsbLinks", (), || {
        with_core(|c| c.drop_usb_links());
    })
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
    core_guarded("setAwareDataPaths", (), || {
        let count = u8::try_from(count.max(0)).unwrap_or(u8::MAX);
        with_core(|c| c.set_aware_data_paths(count));
    })
}
