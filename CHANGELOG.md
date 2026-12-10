# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

The first release.

### Added

- **One FIPS node for the whole phone.** The app runs the node in the
  foreground with one switch, without a VPN, and brings it back after a
  reboot or an app update.
- **Phones and computers nearby**, each way with its own switch: the local
  network, Bluetooth LE, Wi-Fi Aware, and a USB cable.
- **Public nodes.** Two of the FIPS project's recommended nodes, picked per
  phone, link it to the wider mesh.
- **Peers added by hand**: an npub and a `host:port`, dialled at every start.
- **Other apps can use the node**, with the user's permission, through the
  client library in `android/client`.
- **A VPN for apps that don't know FIPS**, off by default.
- **Bluetooth reaches iPhones and Macs.** Their adverts can't carry the
  listening PSM, so the app reads it over GATT, the way fips on macOS does.
