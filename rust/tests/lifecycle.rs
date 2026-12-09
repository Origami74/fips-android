//! A real node on the host: start, read status over the control socket, let
//! an app attach and ask for status through the hub, stop, start again.
//!
//! Binds the LAN lane's fixed port (4871), so it fails if Myco or another
//! FIPS node on this machine holds it.

use std::time::{Duration, Instant};

use fips_android::core::{self, Core, Phase};
use serde_json::Value;

fn wait_for(what: &str, mut ok: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(20);
    while !ok() {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(100));
    }
}

#[test]
fn the_node_starts_serves_an_app_stops_and_starts_again() {
    // Short path: a Unix socket path holds about 104 bytes on macOS.
    let dir = tempfile::Builder::new()
        .prefix("fa")
        .tempdir_in("/tmp")
        .unwrap();
    let core = Core::new(dir.path()).unwrap();

    core.lock().unwrap().start();
    wait_for("the node to run", || {
        core.lock().unwrap().phase() == Phase::On
    });
    wait_for("a status read without error", || {
        let s: Value = serde_json::from_str(&core.lock().unwrap().status_json()).unwrap();
        s["peers_error"].is_null() && s["phase"] == "on"
    });

    let (grant, _pipe) = core.lock().unwrap().attach(10_001).unwrap();
    let grant: Value = serde_json::from_str(&grant).unwrap();
    assert!(grant["npub"].as_str().unwrap().starts_with("npub1"));
    let answer = core::request(&core, 10_001, r#"{"op":"status"}"#);
    assert!(
        !answer.contains("\"error\""),
        "status through the hub: {answer}"
    );

    core.lock().unwrap().stop();
    // A start during the drain is queued, then goes ahead by itself.
    core.lock().unwrap().start();
    wait_for("the queued start to run", || {
        core.lock().unwrap().phase() == Phase::On
    });
    assert!(
        core.lock().unwrap().client(10_001).is_some(),
        "the app stays attached"
    );

    core.lock().unwrap().stop();
    wait_for("the node to stop", || {
        core.lock().unwrap().phase() == Phase::Off
    });
}
