mod pairing;
mod protocol;

use std::{
    io::{self, BufRead, Read, Write},
    net::SocketAddr,
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use clap::{Parser, Subcommand};
use pairing::Invitation;
use tokio::{net::TcpListener, time::timeout};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const INVITATION_INPUT_LIMIT: u64 = 512;
const PROGRESS_INTERVAL: Duration = Duration::from_millis(800);

#[derive(Parser)]
#[command(version, about)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Send one file using an invitation from the receiving device.
    Send {
        /// File to send.
        path: PathBuf,
        /// Read the receiving device's invitation from standard input.
        #[arg(long)]
        invite_stdin: bool,
    },
    /// Invite a sender and receive one file into a local folder.
    Receive {
        /// Folder for the received file and any unfinished transfer.
        #[arg(long, default_value = ".")]
        output: PathBuf,
        /// IP address and port to listen on. Use the receiver's LAN IP for another device.
        #[arg(long, default_value = "127.0.0.1:0")]
        listen: SocketAddr,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    match Cli::parse().command {
        Command::Send { path, invite_stdin } => {
            if !invite_stdin {
                eprintln!("Paste the receiver's invitation and press Enter.");
            }
            let invite = read_invitation()?;
            let mut stream = timeout(HANDSHAKE_TIMEOUT, pairing::connect(&invite))
                .await
                .context("Timed out connecting to the receiver")??;
            let report =
                protocol::send_file(&mut stream, &path, &invite.token, transfer_progress("Sent"))
                    .await?;
            eprintln!(
                "Sent {} bytes (resumed from {} bytes).",
                report.bytes, report.resumed_from
            );
            Ok(())
        }
        Command::Receive { output, listen } => receive(&output, listen).await,
    }
}

fn read_invitation() -> Result<Invitation> {
    let mut input = String::new();
    let count = io::stdin()
        .lock()
        .take(INVITATION_INPUT_LIMIT)
        .read_line(&mut input)
        .context("Could not read the invitation")?;
    ensure!(
        count < INVITATION_INPUT_LIMIT as usize,
        "Invitation line is too long"
    );
    input.trim().parse()
}

async fn receive(output: &Path, listen: SocketAddr) -> Result<()> {
    ensure!(
        !listen.ip().is_unspecified() && !listen.ip().is_multicast(),
        "Use a specific receiver IP address, such as 127.0.0.1 or the receiver's LAN IP"
    );
    tokio::fs::create_dir_all(output)
        .await
        .with_context(|| format!("Could not create output folder {}", output.display()))?;
    let output = tokio::fs::canonicalize(output)
        .await
        .context("Could not open the output folder")?;
    let listener = TcpListener::bind(listen)
        .await
        .with_context(|| format!("Could not listen on {listen}"))?;
    let (invite, acceptor) = pairing::new_receiver(listener.local_addr()?)?;
    writeln!(io::stdout(), "Invitation: {invite}").context("Could not print the invitation")?;
    io::stdout().flush()?;
    eprintln!("Waiting for one file. Share the invitation only with the intended sender.");

    loop {
        let (socket, peer) = listener
            .accept()
            .await
            .context("Could not accept a sender")?;
        let mut stream = match timeout(HANDSHAKE_TIMEOUT, acceptor.accept(socket)).await {
            Ok(Ok(stream)) => stream,
            _ => {
                eprintln!("Ignored a connection from {peer} without a completed TLS handshake.");
                continue;
            }
        };
        match protocol::receive_file(
            &mut stream,
            &output,
            &invite.token,
            transfer_progress("Received"),
        )
        .await
        {
            Ok(report) => {
                let outcome = if report.already_present {
                    "Already stored"
                } else {
                    "Received"
                };
                eprintln!(
                    "{outcome} {} bytes at {:?} (resumed from {} bytes).",
                    report.bytes, report.path, report.resumed_from
                );
                return Ok(());
            }
            Err(error) => {
                eprintln!("Connection from {peer} did not complete: {error:#}");
                eprintln!("Waiting for the sender to retry with the same invitation.");
            }
        }
    }
}

fn transfer_progress(label: &'static str) -> impl FnMut(u64, u64) {
    let mut last_update = None::<Instant>;
    move |bytes, total| {
        if bytes == total || last_update.is_none_or(|last| last.elapsed() >= PROGRESS_INTERVAL) {
            eprintln!("{label} {bytes}/{total} bytes");
            last_update = Some(Instant::now());
        }
    }
}
