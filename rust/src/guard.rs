//! Panic guard for calls that come in over JNI.
//!
//! A Rust panic that unwinds out of an `extern "system"` fn aborts the whole
//! app process. Every JNI entry point in `jni_abi` runs its body through
//! [`guarded`]: a panic is caught, logged, and the call returns its fallback
//! (an error answer, or nothing). The release profile keeps
//! `panic = "unwind"` so this works.
//!
//! The core's mutex may be poisoned by a caught panic; `with_core` already
//! takes a poisoned lock, so the next call still runs.

use std::panic::{catch_unwind, AssertUnwindSafe};

/// Run `f`; if it panics, log it and return `fallback`.
pub fn guarded<T>(call: &str, fallback: T, f: impl FnOnce() -> T) -> T {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(value) => value,
        Err(payload) => {
            let message = payload
                .downcast_ref::<&str>()
                .map(|s| s.to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "non-string panic".into());
            tracing::error!(call, panic = %message, "a native call panicked; returned its fallback");
            fallback
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
