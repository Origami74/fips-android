//! Panic guard for calls that come in over JNI.
//!
//! A Rust panic that unwinds out of an `extern "system"` fn aborts the whole
//! app process. Every JNI entry point (`jni_abi` and the BLE, Aware, TUN and
//! USB bridges) runs its body through [`guarded`]: a panic is caught, logged,
//! and the call returns its fallback (an error answer, the call's own "gone"
//! or "refused" value, or nothing). The release profile keeps
//! `panic = "unwind"` so this works. A descriptor already taken by the call
//! is closed as the panic unwinds, not leaked.
//!
//! A caught panic in a call that changes the core leaves it however far the
//! call got. Those calls use [`guarded_or_reset`]: after the panic the core
//! is reset (the node stopped, its `error` set), so it can't run
//! half-started and the next start builds a fresh node. Calls that only read
//! keep the plain fallback. The core's mutex may be poisoned by a caught
//! panic; `with_core` already takes a poisoned lock, so the next call still
//! runs.

use std::panic::{catch_unwind, AssertUnwindSafe};

/// Run `f`; if it panics, log it and return `fallback`.
pub fn guarded<T>(call: &str, fallback: T, f: impl FnOnce() -> T) -> T {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(value) => value,
        Err(payload) => {
            log_panic(
                call,
                &*payload,
                "a native call panicked; returned its fallback",
            );
            fallback
        }
    }
}

/// [`guarded`] for a call that changes the core: after a panic, `reset`
/// runs (it stops the node and sets the core's error), then `fallback` is
/// returned. A panic in `reset` itself is logged, not passed on.
pub fn guarded_or_reset<T>(
    call: &str,
    fallback: T,
    f: impl FnOnce() -> T,
    reset: impl FnOnce(),
) -> T {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(value) => value,
        Err(payload) => {
            log_panic(call, &*payload, "a native call panicked; stopping the node");
            if let Err(payload) = catch_unwind(AssertUnwindSafe(reset)) {
                log_panic(
                    call,
                    &*payload,
                    "resetting the core after a panic panicked too",
                );
            }
            fallback
        }
    }
}

fn log_panic(call: &str, payload: &(dyn std::any::Any + Send), what: &str) {
    let message = payload
        .downcast_ref::<&str>()
        .map(|s| s.to_string())
        .or_else(|| payload.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "non-string panic".into());
    tracing::error!(call, panic = %message, "{what}");
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The JNI files only build for Android, so this reads their source: every
    /// `extern "system"` fn must run its body through `guarded`. A new entry
    /// point added without it fails here, on the host.
    #[test]
    fn every_jni_entry_point_is_guarded() {
        let files = [
            ("jni_abi.rs", include_str!("jni_abi.rs")),
            ("ble_bridge_jni.rs", include_str!("ble_bridge_jni.rs")),
            ("aware_bridge_jni.rs", include_str!("aware_bridge_jni.rs")),
            ("tun_bridge_jni.rs", include_str!("tun_bridge_jni.rs")),
            ("usb_bridge_jni.rs", include_str!("usb_bridge_jni.rs")),
        ];
        let mut seen = 0;
        for (file, src) in files {
            for chunk in src.split("pub extern \"system\" fn ").skip(1) {
                let name = chunk.split('(').next().unwrap_or_default();
                let body = chunk.split("\n}\n").next().unwrap_or_default();
                assert!(body.contains("guarded("), "{file}: {name} is not guarded");
                seen += 1;
            }
        }
        assert_eq!(seen, 36, "the JNI surface changed size; check the new ones");
    }

    #[test]
    fn a_panic_returns_the_fallback() {
        assert_eq!(guarded("t", 7, || 1), 1);
        assert_eq!(guarded("t", 7, || -> i32 { panic!("boom") }), 7);
        let s = String::from("owned");
        assert_eq!(guarded("t", None, || -> Option<u8> { panic!("{s}") }), None);
    }

    /// The case that matters: a panic while the core's lock is held, as
    /// inside `with_core`. The call returns its fallback, and the next call
    /// still gets the core.
    #[test]
    fn the_next_call_still_gets_the_core_after_a_panic() {
        use std::sync::Mutex;
        let core = Mutex::new(0u32);
        let with_core = |f: &dyn Fn(&mut u32) -> u32| {
            let mut guard = core.lock().unwrap_or_else(|e| e.into_inner());
            f(&mut guard)
        };

        let got = guarded("t", 99, || with_core(&|_| panic!("inside the lock")));
        assert_eq!(got, 99);
        assert!(core.is_poisoned());
        assert_eq!(
            guarded("t", 99, || with_core(&|c| {
                *c += 1;
                *c
            })),
            1
        );
    }
}
