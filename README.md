# DropBox file transfer

The first milestone is a command-line app for sending one file directly between
two devices on a local network. It uses TLS 1.3, preserves the source bytes, and
can resume an interrupted transfer. It needs no account or internet connection
at runtime.

## Try it on two computers

Install a current stable Rust toolchain on both computers, then build the app:

```sh
cargo build --release --locked
```

1. On the receiving computer, choose a destination folder and listen on the IP
   address of its Wi-Fi or Ethernet adapter. Replace the example IP with that
   computer's actual LAN IP.

   ```sh
   ./target/release/dropbox receive --output ./received --listen 192.168.1.20:43210
   ```

2. Copy the value that follows `Invitation:` and give it privately to the
   intended sender. The invitation authorizes one completed transfer. Keep the
   receiver running while the sender connects.
3. On the sending computer, run the following and paste the invitation when
   prompted. Paste just the code, without the `Invitation:` label.

   ```sh
   ./target/release/dropbox send ./example.zip
   ```

On Windows, use `.\target\release\dropbox.exe` with the same arguments. Use
`127.0.0.1:0` for a two-terminal demo on one computer. If a host firewall prompts
for access, allow the chosen TCP port only on the intended private network.
Guest Wi-Fi networks sometimes block devices from reaching one another.

Ethernet uses the same commands. Choose the receiver's Ethernet IP. For a
direct cable without a router or DHCP server, configure the two Ethernet
interfaces with addresses in the same private subnet before connecting.

If a transfer stops, run the send command again with the same source file. Use
the same invitation while the receiver remains open. If the receiver was
restarted, use its new invitation and the same output folder. The sender reports
how many bytes it resumed from. Keep the destination folder and its
`.dropbox-partials` directory until the transfer finishes.

## How it works

- The receiver generates a TLS certificate and a random invitation secret. The
  sender verifies the certificate fingerprint from the invitation before sending
  the secret. Anyone with the invitation can attempt that one file transfer.
- The sender hashes the source with SHA-256 and streams its original bytes once
  the receiver returns its resume offset. The receiver saves progress to disk,
  verifies the complete file, then publishes it without replacing an existing
  destination. The chosen filesystem must support hard links, such as NTFS,
  APFS, or ext4. FAT and exFAT destinations are currently unsupported.
- The CLI targets Linux, Windows, and macOS. Flutter clients, phone integrations,
  QR pairing, and internet relay are later milestones.

Run the local CLI and transfer checks with `cargo test --locked`.
