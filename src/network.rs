use std::io::{self, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};

use anyhow::{Context, Result};
use if_addrs::IfOperStatus;

const EXAMPLE_PORT: u16 = 43210;

pub fn print_addresses() -> Result<()> {
    let mut candidates = interface_addresses()?;
    if candidates.iter().any(|(ip, _)| !ip.is_loopback()) {
        candidates.retain(|(ip, _)| !ip.is_loopback());
    }

    let mut out = io::stdout().lock();
    if candidates.is_empty() {
        writeln!(
            out,
            "No usable local IP addresses found. Connect to Wi-Fi or Ethernet and try again."
        )?;
        return Ok(());
    }

    if candidates.iter().all(|(ip, _)| ip.is_loopback()) {
        writeln!(out, "Loopback only. These addresses work on this computer.")?;
    } else {
        writeln!(
            out,
            "Use an address on the network that connects this computer and the sender."
        )?;
    }

    for (ip, interface) in candidates {
        let listen = SocketAddr::new(ip, EXAMPLE_PORT);
        writeln!(out, "\n{}  {ip}", interface.escape_debug())?;
        writeln!(
            out,
            "  dropbox receive --output ./received --listen \"{listen}\""
        )?;
    }
    Ok(())
}

pub fn selectable_addresses() -> Result<Vec<(IpAddr, String)>> {
    let mut candidates = interface_addresses()?;
    if !candidates.iter().any(|(ip, _)| ip.is_loopback()) {
        candidates.push((Ipv4Addr::LOCALHOST.into(), "loopback".into()));
    }
    // Keep addresses for other devices first, but show loopback for same-host use.
    candidates.sort_by_key(|(ip, _)| ip.is_loopback());
    Ok(candidates)
}

fn interface_addresses() -> Result<Vec<(IpAddr, String)>> {
    let interfaces = if_addrs::get_if_addrs().context("Could not list network interfaces")?;
    let mut candidates: Vec<_> = interfaces
        .into_iter()
        .filter(|interface| {
            matches!(
                interface.oper_status,
                IfOperStatus::Up | IfOperStatus::Unknown
            )
        })
        .filter_map(|interface| {
            let ip = interface.ip().to_canonical();
            usable_address(ip).then_some((ip, interface.name))
        })
        .collect();

    candidates.sort_unstable();
    candidates.dedup();
    Ok(candidates)
}

fn usable_address(ip: IpAddr) -> bool {
    // A link-local IPv6 address needs the sender's interface index, which is
    // chosen on the sender's machine. Our invitations carry one shared address.
    !ip.is_unspecified()
        && !ip.is_multicast()
        && ip != Ipv4Addr::BROADCAST
        && !matches!(ip, IpAddr::V6(ipv6) if ipv6.is_unicast_link_local())
}
