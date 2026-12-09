# FIPS for Android

An Android app that runs one FIPS mesh node on the phone and shares it with
other apps. An app like Myco then uses this node instead of embedding its own:
one node, one identity, one set of radios per phone.

The node code started in Myco. Its `fips-host` crate is copied into this repo,
so the app doesn't depend on Myco. The look follows the FIPS Node apps
(fips.network colours, one big switch).

## What it does

- **Runs a FIPS node**, with no VPN. The node's packets stay in the app
  (an app-owned TUN), so the phone's one VPN slot stays free.
- **Links to public nodes.** Two of the FIPS project's recommended nodes,
  picked per phone. Their addresses come from their Nostr adverts: UDP first,
  TCP where they offer it.
- **Reaches phones nearby**, each way with its own switch:
  - LAN: mDNS (`_fips._udp`), UDP 4871.
  - Bluetooth LE.
  - Wi-Fi Aware: UDP 4872–4875, one port per data path.
  - USB: a cable to a computer or phone (Android Open Accessory).

  All four speak Myco's lanes, so the two apps link with each other.
- **Dials peers you add by hand**: an npub and a `host:port`, saved and
  dialled at every start.
- **Shares the node with other apps**, two ways:
  - Over Binder (`org.fips.NODE`): each app gets a packet pipe and its own
    ports, and runs its own userspace TCP/IP stack on it.
  - Through a VPN, opt-in, for apps that don't know FIPS.

## Layout

- `rust/` — the native core, `libfips_android.so`. A Cargo workspace.
  - `fips-host/` — hosting a FIPS node in an app: lifecycle, netstack,
    control client, TUN bridge and pump, node sharing.
  - `src/core.rs` — the node's lifecycle, its status, and the share hub.
  - `src/config.rs` — the node's transports and saved peers.
  - `src/bootstrap.rs` — the recommended public nodes.
  - `src/peers.rs` — found peers handed to the node over its control socket.
  - `src/ble.rs`, `src/aware.rs`, `src/usb.rs` — the radio bridges.
  - `src/jni_abi.rs` — the JNI surface (`FipsNative.kt`).
- `android/app/` — the app (Kotlin, Compose).
  - `service/NodeService.kt` — runs the node in the foreground.
  - `service/FipsNodeService.kt` — the node, for other apps.
  - `lanes/` — the transport switches and what each needs.
  - `lan/`, `ble/`, `aware/`, `usb/` — the radios.
  - `vpn/` — the VPN for other apps.
  - `ui/` — Home, Peers, Ways to connect, Apps, first-start setup.
- `android/client/` — the library other apps add to use the node.

## Where the code comes from

Most of it is ported from Myco (MIT):

| Here | From Myco |
| --- | --- |
| `rust/fips-host/` | `fips-host/`, copied at commit `9b364ea` |
| `config.rs` transports | `myco-core/src/runtime.rs` `build_node` |
| `peers.rs` | `myco-core/src/platform_peers.rs` |
| `identity.rs` | `myco-core/src/identity_store.rs` |
| `ble.rs`, `aware.rs`, `usb.rs` | `ble_bridge_jni.rs`, `aware_bridge_jni.rs` + `udp_fd_bridge.rs`, `usb_bridge.rs` |
| `ble/`, `aware/`, `usb/`, `lan/` | `android/.../ble/`, `aware/`, `usb/`, `ap/ApRadio.kt` |
| `vpn/` | `android/.../vpn/` |
| `FipsNodeService.kt`, `IFipsNode.aidl` | `android/.../fipsnode/` |

Changes to `fips-host` here are this repo's own from now on.

fips itself is a git dependency on `jmcorgan/fips` `feat/usb-transport`,
pinned by `Cargo.lock`.

## Build

Needs Rust with the `aarch64-linux-android` target, `cargo-ndk`, the Android
SDK and NDK, and JDK 17.

```sh
cd rust && cargo test --workspace           # host tests, no Android needed
cd android
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew assembleDebug testDebugUnitTest   # builds the Rust through cargo-ndk
```

`rust/tests/lifecycle.rs` starts a real node, so it binds UDP 4871. It fails
if Myco or another FIPS node on the machine holds that port.

## Using the node from another app

1. Add `android/client` (`org.fips.client`).
2. Ask the user for `org.fips.permission.USE_NODE`. It is a runtime
   permission, defined by this app only.
3. Bind with `FipsNodeClient(context).connect(listener)`, then call
   `session.attach()` off the main thread. You get a `ParcelFileDescriptor`
   (one IPv6 packet per message, both ways) and a grant: the npub and address
   your sockets act as, and the ports you dial from.
4. Hand the fd to fips-host's `share::Client` in your native code and open
   sockets on it. `session.request(json)` resolves npubs, asks to listen on a
   port, and reads the node's status.

Today every app shares the node's npub. Per-app identities wait on fips
giving a node extra identities; the API already takes an identity, so that
change won't touch it.

## Not yet

- **The permission name.** Myco defines `org.fips.permission.USE_NODE` too,
  so the two can't be installed side by side until one stops defining it.
- **Starting the node when an app binds.** The node runs while the user has
  it switched on. An app that attaches while it is off gets its pipe, but no
  traffic until the node is on.
- **USB on devices.** Ported, not yet tried with a cable.
- **Closing one USB link.** fips has no call for it; switching USB off drops
  the peer and lets the other lanes find it again.
