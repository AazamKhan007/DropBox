# Pitlane · DropBox file transfer

## Browser-to-browser website (preview)

Live preview: [pitlane-share.vercel.app](https://pitlane-share.vercel.app).

The `web/` app lets **two browsers** pair with a private QR/link and send files
in both directions over a WebRTC data channel. This includes iPhone Safari,
Android Chrome, and current Linux, Windows, or macOS browsers. The browser
version is separate from the native Pitlane protocol: both devices must open
the website. A native app cannot currently pair with the browser version.

The link contains a random room ID and a 256-bit secret in its URL fragment.
The signaling service sees the room ID and encrypted WebRTC descriptions; it
does not receive the secret or file bytes. Each receiver must accept the file.
The browser checks SHA-256 before enabling Save. Keep both tabs open. The
current browser limit is 64 MiB per file, with no interrupted-transfer resume.
Direct connections can fail on isolated Wi-Fi or restrictive NAT/firewalls;
there is no TURN relay yet. Real iPhone/Android cross-device transfer remains
to be tested after deployment, so this is not yet a verified mobile release.

For local development, use `npm ci` and `npm run dev` inside `web/`, then open
`http://127.0.0.1:5173` in two browser tabs. `npm run build` builds the static
site; `npm run check` runs signaling and encrypted transfer tests. The local
server keeps pairing messages in memory. It is intended for localhost testing.

To self-host on Vercel, set the project root to this repository and
create an Upstash Redis database. Add its `UPSTASH_REDIS_REST_URL` and
`UPSTASH_REDIS_REST_TOKEN` as Vercel environment variables (the Marketplace integration also supports its
`KV_REST_API_URL` and `KV_REST_API_TOKEN` aliases), then deploy using
`vercel.json`. These credentials stay on the server; never add them to `web/`
or a `VITE_` variable. Vercel's HTTPS site and Redis signaling require internet
access while pairing. Once paired, file bytes take the direct WebRTC path if
the network allows it. Merely deploying the static files without the Redis
variables will leave pairing unavailable.

Pitlane is the racing-inspired desktop interface for the DropBox transfer
engine. Select a file, scan the receiver's QR or paste its invitation, and send.
The live dashboard shows measured MB/s, peak speed, bytes and progress.

## Download the desktop app

Open [GitHub Actions](https://github.com/AazamKhan007/DropBox/actions/workflows/ci.yml),
select the latest successful run on `main`, then download the `pitlane-`
artifact for your computer. Sign in to GitHub if necessary.

| Computer | Desktop artifact | Open after extraction |
| --- | --- | --- |
| Windows x64 | `pitlane-windows-x64` | `Pitlane/Pitlane.exe` |
| Apple Silicon Mac | `pitlane-macos-apple-silicon` | `Pitlane.app` |
| Intel Mac | `pitlane-macos-intel` | `Pitlane.app` |
| Linux x64 | `pitlane-linux-x64` | `Pitlane/pitlane` |

Extract the downloaded artifact, then extract the ZIP or TAR.GZ inside it.
Keep the whole app folder together. These test builds have no commercial
code-signing certificate or macOS notarization. Your OS may require you to
approve opening the downloaded app.

Connect both devices to the same Wi-Fi, the Android phone's local hotspot, or
an Android USB tethering connection. Internet service is not needed. On the
receiver, choose **Receive** and **Create receive code**. The sender can scan
the QR with the Pitlane camera button or paste the invitation, choose a file,
and tap **Send file**. The QR is a one-time bearer secret: show it only to the
intended sender. **Cancel transfer** stops the operation and retains
received progress for a retry.

Tap **Find nearby Pitlane devices** on either device to check whether another
Pitlane app is reachable. Discovery uses local UDP broadcast and announces only
device type, never the invitation secret. Some guest networks and firewalls
block broadcasts; if discovery finds nothing, QR pairing can still work. A
found device is not authenticated until the one-time QR invitation is scanned.

For a hotspot connection, tap **Start phone hotspot** in the Android app and
allow the requested permission. On the computer choose **Phone hotspot**, enter
the Wi-Fi name and password shown on Android, then tap **Join phone hotspot**.
Pitlane asks Linux NetworkManager, macOS networksetup, or Windows netsh to join.
The computer may require a network permission prompt. If automatic join fails,
use **Open Wi-Fi settings** to connect manually with those credentials, then
tap **Refresh connections**. The Android app cannot silently turn Wi-Fi on;
if it is off, the app opens Android Wi-Fi settings for you. The local-only
hotspot may show “No internet” on the computer; stay connected to it. For a cable connection,
connect Android to the computer by USB, tap **USB cable · Set up tethering**,
enable USB tethering in Android settings, then tap **Refresh connections** on
the computer and return to Pitlane on Android. The computer will not select a
Wi-Fi adapter in USB mode. This uses an IP connection over the USB cable, not
USB file storage. Depending on the computer's adapter name, choose its USB
connection under **Connection settings** if automatic selection misses it. Some
phones or computers do not support USB tethering. Hotspot and USB are local connections;
the same encrypted transfer protocol and QR pairing apply to all three modes.

### Phone and computer acceptance check

Use the APK and desktop build from successful CI runs for the **same commit**. Keep
Pitlane open on both devices. Use a small file first, then a larger file and
compare its SHA-256 on both devices after saving the Android receive result.

1. **Same Wi-Fi, both directions:** Put phone and computer on the same normal
   Wi-Fi. Tap **Find nearby Pitlane devices** on both. On the phone tap
   **Receive**, scan its QR with desktop Pitlane, and send computer → phone.
   Save the received file. Then create a desktop receive QR, scan it on the
   phone, and send phone → computer.
2. **Phone hotspot, both directions:** Disconnect the computer from the normal
   Wi-Fi. Start the hotspot in Android Pitlane, enter its shown credentials on
   the desktop, and tap **Join phone hotspot**. Approve any OS prompt; use Wi-Fi
   settings if automatic join is refused. Stay on the hotspot despite any
   “No internet” warning. Refresh connections on both apps, check discovery,
   and repeat both transfer directions using fresh QR codes.
3. **USB tethering, both directions:** Stop the hotspot, connect a data-capable
   USB cable, and enable **USB tethering** in Android settings. Select **USB
   cable** on desktop and refresh connections on both apps. The receive side
   should use the USB adapter shown in **Connection settings**. Repeat both
   directions with fresh QR codes. Unplug and reconnect the cable, refresh,
   and check that the USB adapter returns before starting a new receive code.

If discovery is empty, scan the QR anyway. If a transfer cannot connect, check
that the receiver is on the selected adapter, the two devices can reach each
other, and the computer firewall allows Pitlane on this private network.
Addresses appear only under **Connection settings** and inside the optional
advanced invitation code view.

For a two-window test on one computer, select the `127.0.0.1` address in
the receiving window. For two computers, select the receiving computer's
Wi-Fi or Ethernet address. At completion the engine verifies the file's
SHA-256. Instantaneous speed returns to zero when idle, with peak speed
retained until the next transfer.

## Develop the desktop UI

Build the release engine with Rust, then run `npm ci` and `npm start` in
`desktop/`. This needs Node.js 22.12 or later. `npm run package:dir`
creates the native app for the current OS. The app bundles the Rust engine
and runs it locally. Invitations stay in memory and are passed via standard
input. The sandboxed renderer has a limited preload API.

Run `npm run smoke` on a desktop session or `xvfb-run -a npm run smoke` on
Linux CI. The test opens two real app windows, selects a temporary file,
transfers it over localhost, verifies SHA-256, checks measured speed and
exercises stopping and restarting a receiver.

## Android test app

An installable Android 10+ test APK is built by the
[Android workflow](https://github.com/AazamKhan007/DropBox/actions/workflows/android.yml).
Open a successful run, download `pitlane-android-debug` from **Artifacts**,
extract the ZIP, and open `Pitlane-Android-test.apk` on your phone.
Android may ask you to allow installation from the browser or file manager
you use. The APK is signed with a debug key for testing.

Connect the phone and desktop with one of the methods above. To send from
Android, choose **Send**, select a file, and scan the desktop receiver's QR or
paste its invitation. To send to Android, choose **Receive** and scan its QR
with desktop Pitlane or copy its invitation. Received files stay in the app until you choose
**Save received file…** to export them to Files or Downloads.

Keep the app open during transfers. Selected source files are temporarily copied
to private app cache, so leave enough phone storage for that copy. An interrupted
incoming transfer retains progress in app storage. Start a new receiver and share
the fresh invitation to resume. Save received files before uninstalling or clearing
the app's data. Test APKs built in different workflow runs can have different debug
signing keys, so a later build may require uninstalling the earlier test app.

The Android app has native Kotlin controls and the same original-byte protocol
as the Rust desktop engine, including TLS 1.3 certificate pinning and SHA-256
verification. JVM tests exchange real files with the desktop engine in both
directions. An Android emulator test checks app launch and encrypted loopback
transfer on the device runtime.

## Command-line engine

DropBox sends one file per invitation between two devices on a local network.
It uses TLS 1.3, preserves the source bytes, and resumes interrupted transfers.
The command-line app needs no account or internet connection at runtime.

## Download a desktop test build

Open [GitHub Actions](https://github.com/AazamKhan007/DropBox/actions/workflows/ci.yml),
select the latest successful run on `main`, and scroll to **Artifacts**.
Sign in to GitHub if the download is unavailable. Choose the ZIP for your computer:

| Computer | Artifact |
| --- | --- |
| Windows x64 | `dropbox-windows-x64` |
| Mac with an Apple chip | `dropbox-macos-apple-silicon` |
| Mac with an Intel processor | `dropbox-macos-intel` |
| Linux x64 (Ubuntu 22.04 or compatible) | `dropbox-linux-x64` |

Extract the ZIP and open a terminal in that folder. On macOS or Linux, run
`chmod +x dropbox` because the downloaded archive may not preserve the
executable bit. These are command-line test builds. An Android test APK is
available above; an iPhone app is not available.

If you prefer to build from source, clone this repo with Git, install stable
Rust, and run `cargo build --release --locked` in the checkout. The executable
will be in `target/release/`.

## Try it on two computers

Connect both computers to the same Wi-Fi or Ethernet network. In each terminal,
work from the folder containing the executable.

1. On the receiving computer, run `./dropbox addresses` to list
   local addresses by adapter. Choose a destination folder and use the address
   of the adapter connected to the sender's network.

   ```sh
   ./dropbox receive --output ./received --listen 192.168.1.20:43210
   ```

2. Copy the value that follows `Invitation:` and give it privately to the
   intended sender. The invitation authorizes one completed transfer. Keep the
   receiver running while the sender connects.
3. On the sending computer, run the following and paste the invitation when
   prompted. Paste just the code, without the `Invitation:` label.

   ```sh
   ./dropbox send ./example.zip --retries 2
   ```

On Windows, use `.\dropbox.exe` in place of `./dropbox`. Use
`127.0.0.1:0` for a two-terminal demo on one computer. If a host firewall prompts
for access, allow the chosen TCP port only on the intended private network.
Guest Wi-Fi networks sometimes block devices from reaching one another.

## Connect by Ethernet

- **Through a switch or router.** Plug both computers into the same LAN. On the
  receiver, run `dropbox addresses` and use the Ethernet adapter's IP for
  `--listen`. You can leave Wi-Fi enabled if the receiver's Ethernet address
  is on a separate subnet.
- **One cable between the computers.** If both Ethernet adapters already show
  IPv4 link-local addresses starting with `169.254.`, try the receiver's
  address. Otherwise assign them two static addresses on an unused private
  subnet, for example `192.168.50.10/24` on the receiver and
  `192.168.50.11/24` on the sender. Leave gateway and DNS blank for this link.
  Bind the receiver to `192.168.50.10:43210` and use its new invitation. A
  computer without an Ethernet port can use a compatible USB-to-Ethernet adapter.

## Resume after an interruption

Opt in to automatic reconnects with `--retries 2`. The sender retries temporary
connection failures with the same invitation and reuses its previously calculated
file hash. Other errors, such as a rejected invitation or conflicting destination
file, need to be resolved before trying again.

If the receiver stops or restarts, start it in the same output folder and send
the same source file with the new invitation. The sender reports how many bytes
it resumed from. Keep the `.dropbox-partials` directory and keep the source file
unchanged until the transfer finishes. A forced exit can leave a small amount of
recently buffered data to retransmit.

## Measure performance

Use Python 3 and the release build for comparable results:

```sh
python3 scripts/bench_lan.py --binary target/release/dropbox
```

The benchmark uses synthetic files, times a 256 MiB transfer and 64 separate
16 KiB transfers, and checks the SHA-256 of every result. It includes process
startup, pairing, hashing, and saving. You can supply a local IP with
`--bind-ip`, but both processes still run on one machine.

For a real Wi-Fi or cable measurement, transfer the same large file between two
computers. Use the receiving adapter's IP for each run, time the send command
through successful completion, and compare file hashes. If both adapters
share a subnet, disable Wi-Fi on the test computers for the wired run to make
sure traffic uses the cable.

## How it works

- The receiver generates a TLS certificate and a random invitation secret. The
  sender verifies the certificate fingerprint from the invitation before sending
  the secret. Anyone with the invitation can attempt that one file transfer.
- The sender hashes the source with SHA-256 and streams its original bytes once
  the receiver returns its resume offset. The receiver saves progress to disk,
  verifies the complete file, then publishes it without replacing an existing
  destination. The chosen filesystem must support hard links, such as NTFS,
  APFS, or ext4. FAT and exFAT destinations are currently unsupported.
- The CLI targets Linux, Windows, and macOS. The Android app and QR pairing are
  available as test builds. Internet relay is not implemented.

Run the local CLI and transfer checks with `cargo test --locked`.
