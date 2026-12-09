//! Against the real mesh: a fresh node links to one of its bootstrap nodes.
//! Needs the internet and the relays, so it is ignored by default:
//!
//!     cargo test --test bootstrap_live -- --ignored --nocapture

use std::time::{Duration, Instant};

use fips_android::core::Core;
use serde_json::Value;

#[test]
#[ignore = "needs the internet"]
fn a_fresh_node_links_to_a_bootstrap_node() {
    let dir = tempfile::Builder::new()
        .prefix("fb")
        .tempdir_in("/tmp")
        .unwrap();
    let core = Core::new(dir.path()).unwrap();
    let own = core.lock().unwrap().identity().npub().to_string();
    let picked: Vec<_> = fips_android::bootstrap::pick(&own);
    println!(
        "bootstrap: {:?}",
        picked.iter().map(|r| r.name).collect::<Vec<_>>()
    );

    core.lock().unwrap().start();
    let started = Instant::now();
    let deadline = started + Duration::from_secs(90);
    loop {
        let s: Value = serde_json::from_str(&core.lock().unwrap().status_json()).unwrap();
        let linked: Vec<String> = s["peers"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|p| p["connected"] == true)
            .map(|p| format!("{} {} {}", p["npub"], p["transport"], p["address"]))
            .collect();
        if !linked.is_empty() {
            println!("linked after {:?}: {linked:?}", started.elapsed());
            assert!(picked
                .iter()
                .any(|r| linked.iter().any(|l| l.contains(r.npub))));
            break;
        }
        assert!(Instant::now() < deadline, "no bootstrap link in 90 s: {s}");
        std::thread::sleep(Duration::from_secs(1));
    }
    core.lock().unwrap().stop();
}
