# FIPS for Android v0.1.0

**Released**: not yet

The first release. FIPS for Android runs **one FIPS mesh node on your phone**
and shares it with your other apps, so each app doesn't have to bring its own.

## At a glance

- **One switch.** The node runs in the background, without a VPN, and comes
  back after a reboot.
- **Finds what is nearby** over the local network, Bluetooth, Wi-Fi Aware or a
  USB cable. Each has its own switch.
- **Joins the wider mesh** through two public nodes, picked per phone.
- **Add a peer by hand** with its npub and address.
- **Other apps can use the node** once you allow it. For apps that don't know
  FIPS there is a VPN, off by default.

Needs Android 10 or newer, on a 64-bit ARM phone.

## Known issues

- **It can't be installed beside Myco yet.** Both define the same Android
  permission.
- **USB is new**: not yet tried with a cable.
- **Every app shares the node's identity**, so peers can't tell them apart.
