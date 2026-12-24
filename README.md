# FIPS for Android

An Android app that runs one FIPS mesh node on the phone and shares it with
other apps. An app like Myco then uses this node instead of embedding its own:
one node, one identity, one set of radios per phone.

The node code started in Myco. Its `fips-host` crate is copied into this repo,
so the app doesn't depend on Myco. The look follows the FIPS Node apps
(fips.network colours, one big switch).

## What it does

- **Runs a FIPS node**, with no VPN, and brings it back after a reboot. The node's packets stay in the app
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
- **Adds a device by its npub**, typed, pasted or scanned from a QR code. No
  address needed: FIPS looks up the one the device publishes on Nostr, or a
  radio or the local network finds it. A device that publishes nothing and isn't
  nearby is reached through the mesh, without a direct link. One behind a home
  router that publishes `udp:nat` links directly only if it lists this phone
  too, which is FIPS's own rule. An address (`host:port`) can still be given, and is dialled at
  every start. The phone itself never publishes where it is.
- **Nicknames.** Give a device you add one, and `homelab.fips` opens it from
  any app on the phone while the VPN is on. It is FIPS's own peer alias: kept
  on this phone, seen by nobody else. A name already taken gets a number.
- **Lets the devices you add connect to it.** While the VPN is on, they can
  open connections to apps on the phone. Everyone else on the mesh, the public
  nodes included, can only answer. Removing a device cuts it off at once.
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
  - `src/nickname.rs` — the nicknames of saved peers.
  - `src/lanes.rs` — each lane's ports and transport instances.
  - `src/platform_peers.rs` — found peers handed to the node over its control
    socket.
  - `src/ble_bridge_jni.rs`, `aware_bridge_jni.rs`, `usb_bridge.rs`,
    `udp_fd_bridge.rs`, `tun_bridge_jni.rs` — the bridges to the radios and the
    VPN (`core/NativeCore.kt`).
  - `src/jni_abi.rs` — the app's own calls (`FipsNative.kt`).
- `android/app/` — the app (Kotlin, Compose).
  - `service/NodeService.kt` — runs the node in the foreground.
  - `service/FipsNodeService.kt` — the node, for other apps.
  - `lanes/` — the transport switches and what each needs.
  - `ap/` (LAN), `ble/`, `aware/`, `usb/` — the radios.
  - `core/` — the native bridges, and pinning a lane's socket to its network.
  - `vpn/` — the VPN for other apps.
  - `ui/` — Home, Peers, Ways to connect, Apps, first-start setup.
- `android/client/` — the library other apps add to use the node.

## Where the code comes from

Most of it is Myco's (MIT), copied at commit `9b364ea` and fitted: package and
JNI names, and one node service in place of Myco's one service per radio.

| Here | In Myco |
| --- | --- |
| `rust/fips-host/` | `fips-host/` |
| `rust/src/*_bridge*.rs`, `platform_peers.rs`, `node_hooks.rs` | `myco-core/src/`, same names |
| `lanes.rs`, `config.rs` | `myco-core/src/runtime.rs` |
| `identity.rs` | `myco-core/src/identity_store.rs` |
| `ble/`, `aware/`, `usb/`, `ap/`, `core/` | `android/.../`, same names |
| `BleLane.kt`, `AwareLane.kt`, `UsbLane.kt` | `BleService.kt`, `AwareService.kt`, `UsbService.kt` |
| `vpn/FipsVpnService.kt` | `vpn/MycoVpnService.kt` |
| `BootReceiver.kt`, `Node.ensure` | `MeshStart.kt` |
| `FipsNodeService.kt`, `IFipsNode.aidl` | `fipsnode/` |

To bring over a fix, diff the two files. What differs on purpose:

- **LAN:** holds a multicast lock while browsing, retries a browse that failed
  to start, and keeps dialling a peer that has only one address.
- **Wi-Fi Aware:** all its work runs on one thread, and a refused permission
  stops a data path instead of crashing the app.
- **Bluetooth:** the node can ask for a fresh radio after it restarts, and a
  failing channel doesn't end the accept loop. Advertised names aren't read.
- **USB:** switching the lane off drops its links.
- **VPN:** no HTTP or SOCKS exit.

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
