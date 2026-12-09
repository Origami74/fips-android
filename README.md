# FIPS for Android

An Android app that runs one FIPS mesh node on the phone and shares it with
other apps. An app like Myco then uses this node instead of embedding its own:
one node, one identity, one set of radios per phone.

The node code comes from Myco, through its `fips-host` crate. The look follows
the FIPS Node apps (fips.network colours, one big switch).

## What it does

- **Runs a FIPS node**, with no VPN. The node's packets stay in the app
  (an app-owned TUN), so the phone's one VPN slot stays free.
- **Finds nodes on the same Wi-Fi** by mDNS (`_fips._udp`), and advertises
  itself the same way. It speaks Myco's LAN lane (UDP 4871).
- **Dials peers you add by hand**: an npub and a `host:port`, saved and
  dialled at every start.
- **Shares the node with other apps** over Binder (`org.fips.NODE`). Each app
  gets a packet pipe and its own ports, and runs its own userspace TCP/IP
  stack on the pipe.

## Layout

- `rust/` — the native core, `libfips_android.so`.
  - `core.rs` — the node's lifecycle, its status, and the share hub.
  - `config.rs` — the node's config and saved peers.
  - `peers.rs` — found peers handed to the node over its control socket.
  - `identity.rs` — the node key, made on first run.
  - `jni_abi.rs` — the JNI surface (`FipsNative.kt`).
- `android/app/` — the app (Kotlin, Compose).
  - `service/NodeService.kt` — runs the node in the foreground.
  - `service/FipsNodeService.kt` — the node, for other apps.
  - `lan/LanDiscovery.kt` — mDNS on the LAN.
  - `ui/` — Home, Peers, Apps.
- `android/client/` — the library other apps add to use the node.

## Where the code comes from

| Here | From Myco |
| --- | --- |
| Node lifecycle, netstack, control client, node sharing | `fips-host` (git dependency, branch `test/fips-host-all`) |
| `config.rs` lanes | `myco-core/src/runtime.rs` `build_node` (LAN and public lanes) |
| `peers.rs` | `myco-core/src/platform_peers.rs` |
| `identity.rs` | `myco-core/src/identity_store.rs` |
| `FipsNodeService.kt`, `IFipsNode.aidl` | `android/.../fipsnode/` |
| `LanDiscovery.kt` | `android/.../ap/ApRadio.kt`, slimmed |

fips itself is a git dependency on `jmcorgan/fips` `feat/usb-transport`, the
same source `fips-host` uses, pinned by `Cargo.lock`.

## Build

Needs Rust with the `aarch64-linux-android` target, `cargo-ndk`, the Android
SDK and NDK, and JDK 17.

```sh
cd rust && cargo test                       # host tests, no Android needed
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

- **Bluetooth, Wi-Fi Aware, USB.** Only UDP for now (LAN and internet).
  Myco's radios are the next thing to move over.
- **Public nodes from Nostr.** Myco finds public FIPS nodes by their adverts;
  here they are added by hand.
- **A VPN for apps that don't know FIPS.** fips-host has it (`tun`); the app
  doesn't offer it yet.
- **Starting the node when an app binds.** The node runs while the user has
  it switched on. An app that attaches while it is off gets its pipe, but no
  traffic until the node is on.
- **Device tests.** It builds and its host tests pass. It has not run on a
  phone.
