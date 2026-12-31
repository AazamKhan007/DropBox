<p align="center">
  <img src="docs/pitlane-banner.svg" alt="Pitlane — Share across devices" width="100%">
</p>

<div align="center">

**One idea. Every device. No unnecessary middleman.**

A device-to-device file sharing project by [Aazam Khan](https://github.com/AazamKhan007).

[![Engine & desktop](https://github.com/AazamKhan007/DropBox/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/AazamKhan007/DropBox/actions/workflows/ci.yml)
[![Android](https://github.com/AazamKhan007/DropBox/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/AazamKhan007/DropBox/actions/workflows/android.yml)
[![Web](https://github.com/AazamKhan007/DropBox/actions/workflows/web.yml/badge.svg?branch=main)](https://github.com/AazamKhan007/DropBox/actions/workflows/web.yml)

**[Try in your browser](https://pitlane-share.vercel.app)** · **[Download a test build](#get-pitlane)** · **[How it works](#under-the-hood)** · **[Full user guide](docs/USER-GUIDE.md)**

</div>

## Why I built this

> I wanted one universal way to share files across devices, regardless of the operating system. I spent time searching for a solution that fit how I use my devices, but couldn't find one that met all my needs. So I decided to build it myself.

Pitlane is the interface; DropBox is the underlying native transfer engine. The goal is a simpler experience where the device you own does not dictate how you share a file. The current project offers two complementary ways to connect devices, and is still evolving toward that universal experience.

## Get Pitlane

### 01 / Browser — no installation

Open **[Pitlane Web](https://pitlane-share.vercel.app)** on both devices. Designed for iPhone Safari, Android Chrome, and modern desktop browsers.

1. Create a private room on one device.
2. Scan the QR code using your other device's camera, or open the private link.
3. Choose a file on either device, accept it on the receiver, then save the verified file.

Both devices must use the browser version. Pairing needs internet access; file bytes travel directly over an encrypted WebRTC data channel when the network allows a connection.

### 02 / Native apps — local transfers

| Platform | Download |
| :-- | :-- |
| Windows (64-bit) | **[Download Windows ZIP](https://github.com/AazamKhan007/DropBox/releases/download/v0.1.0-preview.1/pitlane-windows-x64.zip)** |
| macOS (Apple Silicon) | **[Download Apple Silicon](https://github.com/AazamKhan007/DropBox/releases/download/v0.1.0-preview.1/pitlane-macos-apple-silicon.tar.gz)** |
| macOS (Intel) | **[Download Intel Mac](https://github.com/AazamKhan007/DropBox/releases/download/v0.1.0-preview.1/pitlane-macos-intel.tar.gz)** |
| Linux (x64) | **[Download Linux](https://github.com/AazamKhan007/DropBox/releases/download/v0.1.0-preview.1/pitlane-linux-x64.tar.gz)** |
| Android (10+) | **[Download APK](https://github.com/AazamKhan007/DropBox/releases/download/v0.1.0-preview.1/Pitlane-Android-test.apk)** |

[Preview release notes](https://github.com/AazamKhan007/DropBox/releases/tag/v0.1.0-preview.1) · [SHA-256 checksums](https://github.com/AazamKhan007/DropBox/releases/download/v0.1.0-preview.1/SHA256SUMS.txt)

Extract the desktop archive, keep the complete application folder together, and open Pitlane. Windows and macOS test builds aren't commercially signed; Android is a debug-signed APK for testing. See the [installation guide](docs/USER-GUIDE.md#download-the-desktop-app) for exact steps and limitations.

Native apps can transfer on the same local Wi-Fi, phone hotspot, or supported USB/Ethernet network connection, without internet service. Create a receiver invitation, scan or paste it on the sender, choose a file, and accept/save where required.

## A closer look

<p align="center"><img src="docs/desktop-preview.png" width="800" alt="Pitlane desktop app with local connection options, send and receive controls, and live transfer speed gauge"></p>

*Actual desktop interface captured during the automated CI run.*

## What you can do

| | Native (desktop + Android) | Web (iPhone, Android, desktop browsers) |
| :-- | :-- | :-- |
| Pair privately | One-time QR or invitation | Private QR / URL |
| Transfer | Encrypted TLS 1.3 | Encrypted WebRTC data channel |
| Verify original bytes | SHA-256 | SHA-256 |
| Resume interrupted files | Supported, with saved partials | Not yet |
| Internet needed | No, on a reachable local network | Yes, for pairing |
| File size | Depends on storage / filesystem | Up to 64 MiB per file |

The native and browser protocols are currently separate: native-to-native or browser-to-browser, not native-to-browser.

## Under the hood

```text
                 PITLANE
   ┌───────────────┴─────────────────┐
   │                                 │
  Native                           Browser
  Electron / Kotlin                 Vite / JavaScript
        │                                 │
   Rust / TLS 1.3                    WebRTC + AES-GCM signaling
        │                                 │
  Direct local connection            Direct peer data channel
        │                                 │
        └── SHA-256 integrity checks ──────┘
```

- **Rust:** native CLI and transfer engine; encrypted transport, resume, and original-byte verification.
- **Electron:** desktop interface, local device discovery, file selection, QR pairing, speed and progress.
- **Kotlin:** Android test app, compatible with the native protocol.
- **WebRTC + Vite:** browser-to-browser transfers, with encrypted pairing packets and receiver consent.
- **Vercel + Redis:** temporary encrypted signaling messages, not uploaded file storage. The private room secret stays in the link fragment.

## Run it from source

```bash
git clone https://github.com/AazamKhan007/DropBox.git
cd DropBox
cargo build --release --locked
cargo test --locked
```

**Desktop:** after building the Rust engine, run `npm ci` and `npm start` in `desktop/`.

**Browser:** run `npm ci` and `npm run dev` in `web/`, then open the shown localhost URL in two tabs. Run `npm run build` or `npm run check` for build and automated browser checks.

**Android:** open `android/` in Android Studio, or build using the repository's Gradle wrapper. See [the Android test instructions](docs/USER-GUIDE.md#android-test-app).

The complete [user and developer guide](docs/USER-GUIDE.md) covers QR pairing, hotspot and cable setup, CLI commands, benchmarks, interruption recovery, and deployment configuration.

## Current status

This is a working project in development, not a finished production release. Automated CI checks cover the transfer engine, desktop packages, Android test APK and browser transfers. Real cross-device iPhone/Android testing is still required. Browser rooms need a direct network route; there is no TURN relay, and restrictive networks may prevent connection. The browser version has a 64 MiB file limit and does not resume interrupted transfers. Keep both pages open.

**Next milestones:** real-device compatibility testing, more resilient browser connectivity, large-file streaming and stronger integration between native and web experiences.

---

<div align="center">
  <sub>Built from a real problem. Kept practical by design.</sub><br>
  <a href="https://github.com/AazamKhan007">Aazam Khan</a> · <a href="https://github.com/AazamKhan007/DropBox/issues">Report an issue</a>
</div>
