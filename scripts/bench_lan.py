#!/usr/bin/env python3
"""Measure the release CLI between two local processes, with no real user files.

Example: python3 scripts/bench_lan.py --binary target/release/dropbox
"""

import argparse
import asyncio
import hashlib
import ipaddress
from pathlib import Path
import subprocess
import sys
import tempfile
import time


KIB = 1024
MIB = KIB * KIB
INVITATION_LABEL = b"Invitation: "


def positive(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("must be at least 1")
    return number


def make_sample(path, size, seed):
    block = bytes((index + seed) % 256 for index in range(256)) * (MIB // 256)
    with path.open("wb") as sample:
        while size:
            count = min(size, len(block))
            sample.write(block[:count])
            size -= count


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as data:
        for block in iter(lambda: data.read(MIB), b""):
            digest.update(block)
    return digest.digest()


async def stop_process(process):
    if process is not None and process.returncode is None:
        try:
            process.kill()
        except ProcessLookupError:
            pass
        await process.wait()


async def transfer(binary, listen, source, destination, timeout):
    start = time.perf_counter()
    deadline = start + timeout

    def time_left():
        return max(0, deadline - time.perf_counter())

    receiver = await asyncio.create_subprocess_exec(
        binary, "receive", "--output", destination, "--listen", listen,
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
    )
    sender = None
    try:
        line = await asyncio.wait_for(receiver.stdout.readline(), time_left())
        if not line.startswith(INVITATION_LABEL):
            raise RuntimeError(f"Receiver did not issue an invitation on {listen}")
        invitation = line[len(INVITATION_LABEL):]
        sender = await asyncio.create_subprocess_exec(
            binary, "send", source, "--invite-stdin",
            stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        await asyncio.wait_for(sender.communicate(invitation), time_left())
        if sender.returncode:
            raise RuntimeError(f"Sender failed for {source.name} (exit {sender.returncode})")
        await asyncio.wait_for(receiver.communicate(), time_left())
        if receiver.returncode:
            raise RuntimeError(f"Receiver failed for {source.name} (exit {receiver.returncode})")
        elapsed = time.perf_counter() - start
    except asyncio.TimeoutError as err:
        raise RuntimeError(f"Transfer timed out for {source.name} after {timeout}s") from err
    finally:
        await stop_process(sender)
        await stop_process(receiver)

    if sha256(source) != sha256(destination / source.name):
        raise RuntimeError(f"SHA-256 mismatch for {source.name}")
    return elapsed


async def benchmark(args):
    listen = f"[{args.bind_ip}]:0" if args.bind_ip.version == 6 else f"{args.bind_ip}:0"
    with tempfile.TemporaryDirectory(prefix="dropbox-bench-") as temp:
        scratch = Path(temp)
        destination = scratch / "received"
        destination.mkdir()
        print(f"Same-machine CLI baseline on {args.bind_ip}. Timings include receiver setup,")
        print("pairing, sender hashing, streaming, and saving the received file.")

        source = scratch / "large.bin"
        make_sample(source, args.large_mib * MIB, 0)
        elapsed = await transfer(args.binary, listen, source, destination, args.timeout)
        print(f"Large: {args.large_mib} MiB in {elapsed:.2f}s ({args.large_mib / elapsed:.1f} MiB/s)")

        elapsed = 0.0
        for index in range(args.small_files):
            source = scratch / f"small-{index}.bin"
            make_sample(source, args.small_kib * KIB, index)
            elapsed += await transfer(args.binary, listen, source, destination, args.timeout)
        total_mib = args.small_files * args.small_kib * KIB / MIB
        print(
            f"Small: {args.small_files} × {args.small_kib} KiB in {elapsed:.2f}s "
            f"({args.small_files / elapsed:.1f} files/s, {total_mib / elapsed:.1f} MiB/s). "
            "A new receiver is started for each file."
        )
        print("SHA-256 matched for every file. Physical Wi-Fi and Ethernet speeds can differ.")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--binary", type=Path, required=True, help="compiled CLI executable")
    parser.add_argument(
        "--bind-ip", default="127.0.0.1", type=ipaddress.ip_address,
        help="local IP address for both benchmark processes (default: 127.0.0.1)",
    )
    parser.add_argument("--large-mib", type=positive, default=256, help="large file size (default: 256 MiB)")
    parser.add_argument("--small-files", type=positive, default=64, help="small file count (default: 64)")
    parser.add_argument("--small-kib", type=positive, default=16, help="small file size (default: 16 KiB)")
    parser.add_argument("--timeout", type=positive, default=120, help="seconds allowed per file (default: 120)")
    args = parser.parse_args()
    args.binary = args.binary.resolve()
    if not args.binary.is_file():
        parser.error("--binary must point to the compiled executable")
    if args.bind_ip.is_unspecified or args.bind_ip.is_multicast:
        parser.error("--bind-ip must be a specific local unicast address")
    try:
        asyncio.run(benchmark(args))
    except (OSError, RuntimeError) as err:
        print(f"Benchmark failed: {err}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
