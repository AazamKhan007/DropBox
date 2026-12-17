mod network;
mod pairing;
mod protocol;

use std::{
    io::{self, BufRead, Read, Write},
    net::{IpAddr, SocketAddr},
    path::{Path, PathBuf},
    process::ExitCode,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use clap::{Parser, Subcommand};
use pairing::Invitation;
use serde::Serialize;
use tokio::{
    net::TcpListener,
    time::{sleep, timeout},
};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const INVITATION_INPUT_LIMIT: u64 = 512;
const TEXT_PROGRESS_INTERVAL: Duration = Duration::from_millis(800);
const EVENT_PROGRESS_INTERVAL: Duration = Duration::from_millis(200);

#[derive(Parser)]
#[command(version, about)]
struct Cli {
    /// Write machine-readable JSON events to standard output.
    #[arg(long, global = true)]
    events: bool,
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
        /// Retry a dropped connection with the same invitation.
        #[arg(long, default_value_t = 0, value_parser = clap::value_parser!(u8).range(0..=10))]
        retries: u8,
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
    /// List local IP addresses you can use to receive over Wi-Fi or Ethernet.
    Addresses,
}

#[derive(Clone, Copy)]
enum Output {
    Text,
    Events,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum Phase {
    Preparing,
    Connecting,
    Waiting,
    Retrying,
}

#[derive(Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum Event<'a> {
    Address {
        address: IpAddr,
        interface: &'a str,
        listen: SocketAddr,
    },
    Phase {
        phase: Phase,
        message: &'a str,
    },
    Invitation {
        value: &'a str,
    },
    Progress {
        bytes: u64,
        total: u64,
        elapsed_ms: f64,
    },
    Completed {
        bytes: u64,
        resumed_from: u64,
        #[serde(skip_serializing_if = "Option::is_none")]
        path: Option<&'a str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        already_present: Option<bool>,
    },
    Error {
        message: &'a str,
    },
}

fn emit_event(event: Event<'_>) -> Result<()> {
    let mut out = io::stdout().lock();
    serde_json::to_writer(&mut out, &event)?;
    writeln!(out)?;
    out.flush().context("Could not write event")
}

impl Output {
    fn phase(self, phase: Phase, message: &str) -> Result<()> {
        match self {
            Self::Text => {
                if !message.is_empty() {
                    eprintln!("{message}");
                }
                Ok(())
            }
            Self::Events => emit_event(Event::Phase { phase, message }),
        }
    }
}

#[tokio::main]
async fn main() -> ExitCode {
    let cli = match Cli::try_parse() {
        Ok(cli) => cli,
        Err(error) if error.use_stderr() && event_flag_present() => {
            // Parser errors can quote unrecognized arguments. Report a safe
            // message even if someone accidentally passed an invitation there.
            let _ = emit_event(Event::Error {
                message: "Invalid command-line arguments. See dropbox --help for usage.",
            });
            return ExitCode::from(2);
        }
        Err(error) => error.exit(),
    };
    let output = if cli.events {
        Output::Events
    } else {
        Output::Text
    };
    match run(cli.command, output).await {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            match output {
                Output::Text => eprintln!("Error: {error:?}"),
                Output::Events => {
                    let message = format!("{error:#}");
                    let _ = emit_event(Event::Error { message: &message });
                }
            }
            ExitCode::FAILURE
        }
    }
}

fn event_flag_present() -> bool {
    std::env::args_os()
        .skip(1)
        .take_while(|arg| arg != "--")
        .any(|arg| arg == "--events")
}

async fn run(command: Command, output: Output) -> Result<()> {
    match command {
        Command::Send {
            path,
            invite_stdin,
            retries,
        } => {
            if !invite_stdin && matches!(output, Output::Text) {
                eprintln!("Paste the receiver's invitation and press Enter.");
            }
            let invite = read_invitation()?;
            send(&path, &invite, retries, output)
                .await
                .map_err(|error| {
                    let description = format!("{error:#}");
                    if description.to_ascii_lowercase().contains(&invite.token) {
                        anyhow::Error::msg(redact_invitation(&description, &invite))
                    } else {
                        error
                    }
                })
        }
        Command::Receive {
            output: directory,
            listen,
        } => receive(&directory, listen, output).await,
        Command::Addresses => match output {
            Output::Text => network::print_addresses(),
            Output::Events => {
                for (address, interface) in network::selectable_addresses()? {
                    emit_event(Event::Address {
                        address,
                        interface: &interface,
                        listen: SocketAddr::new(address, 0),
                    })?;
                }
                Ok(())
            }
        },
    }
}

async fn send(path: &Path, invite: &Invitation, retries: u8, output: Output) -> Result<()> {
    output.phase(
        Phase::Preparing,
        "Preparing the file and calculating its SHA-256.",
    )?;
    let mut source = protocol::PreparedFile::open(path).await?;
    let mut attempted_retries = 0;
    loop {
        if matches!(output, Output::Events) {
            output.phase(Phase::Connecting, "Connecting to the receiver.")?;
        }
        match send_attempt(&mut source, invite, output).await {
            Ok(report) => {
                match output {
                    Output::Text => eprintln!(
                        "Sent {} bytes (resumed from {} bytes).",
                        report.bytes, report.resumed_from
                    ),
                    Output::Events => emit_event(Event::Completed {
                        bytes: report.bytes,
                        resumed_from: report.resumed_from,
                        path: None,
                        already_present: None,
                    })?,
                }
                return Ok(());
            }
            Err(error)
                if attempted_retries < retries && error.is::<protocol::RetryableDisconnect>() =>
            {
                let delay = Duration::from_secs(1 << attempted_retries.min(2));
                attempted_retries += 1;
                let interruption = redact_invitation(&format!("{error:#}"), invite);
                output.phase(Phase::Retrying, &format!(
                    "Connection interrupted. Retrying in {}s ({attempted_retries}/{retries}): {interruption}",
                    delay.as_secs(),
                ))?;
                sleep(delay).await;
            }
            Err(error) => return Err(error),
        }
    }
}

async fn send_attempt(
    source: &mut protocol::PreparedFile,
    invite: &Invitation,
    output: Output,
) -> Result<protocol::SendReport> {
    let mut connection = timeout(HANDSHAKE_TIMEOUT, pairing::connect(invite))
        .await
        .context("Timed out connecting to the receiver")
        .and_then(|result| result)
        .map_err(protocol::retryable_connection_error)?;
    source
        .send(
            &mut connection,
            &invite.token,
            transfer_progress("Sent", output),
        )
        .await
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

fn redact_invitation(message: &str, invite: &Invitation) -> String {
    let invitation = invite.to_string();
    let message = message.replace(&invitation, "[invitation]");
    let mut safe = String::new();
    let mut end = 0;
    for (start, token) in message.to_ascii_lowercase().match_indices(&invite.token) {
        safe.push_str(&message[end..start]);
        safe.push_str("[invitation token]");
        end = start + token.len();
    }
    safe.push_str(&message[end..]);
    safe
}

async fn receive(directory: &Path, listen: SocketAddr, output: Output) -> Result<()> {
    ensure!(
        !listen.ip().is_unspecified() && !listen.ip().is_multicast(),
        "Use a specific receiver IP address, such as 127.0.0.1 or the receiver's LAN IP"
    );
    tokio::fs::create_dir_all(directory)
        .await
        .with_context(|| format!("Could not create output folder {}", directory.display()))?;
    let directory = tokio::fs::canonicalize(directory)
        .await
        .context("Could not open the output folder")?;
    let listener = TcpListener::bind(listen)
        .await
        .with_context(|| format!("Could not listen on {listen}"))?;
    let (invite, acceptor) = pairing::new_receiver(listener.local_addr()?)?;
    match output {
        Output::Text => {
            writeln!(io::stdout(), "Invitation: {invite}")
                .context("Could not print the invitation")?;
            io::stdout().flush()?;
        }
        Output::Events => emit_event(Event::Invitation {
            value: &invite.to_string(),
        })?,
    }
    output.phase(
        Phase::Waiting,
        "Waiting for one file. Share the invitation only with the intended sender.",
    )?;

    loop {
        let (socket, peer) = listener
            .accept()
            .await
            .context("Could not accept a sender")?;
        if let Err(error) = socket.set_nodelay(true) {
            output.phase(
                Phase::Waiting,
                &format!("Could not configure the connection from {peer}: {error}"),
            )?;
            continue;
        }
        let mut stream = match timeout(HANDSHAKE_TIMEOUT, acceptor.accept(socket)).await {
            Ok(Ok(stream)) => stream,
            _ => {
                output.phase(
                    Phase::Waiting,
                    &format!("Ignored a connection from {peer} without a completed TLS handshake."),
                )?;
                continue;
            }
        };
        match protocol::receive_file(
            &mut stream,
            &directory,
            &invite.token,
            transfer_progress("Received", output),
        )
        .await
        {
            Ok(report) => {
                match output {
                    Output::Text => {
                        let outcome = if report.already_present {
                            "Already stored"
                        } else {
                            "Received"
                        };
                        eprintln!(
                            "{outcome} {} bytes at {:?} (resumed from {} bytes).",
                            report.bytes, report.path, report.resumed_from
                        );
                    }
                    Output::Events => emit_event(Event::Completed {
                        bytes: report.bytes,
                        resumed_from: report.resumed_from,
                        path: Some(&report.path.to_string_lossy()),
                        already_present: Some(report.already_present),
                    })?,
                }
                return Ok(());
            }
            Err(error) => {
                let reason = redact_invitation(&format!("{error:#}"), &invite);
                output.phase(Phase::Retrying, &format!("Connection from {peer} did not complete: {reason}\nWaiting for the sender to retry with the same invitation."))?;
            }
        }
    }
}

fn transfer_progress(label: &'static str, output: Output) -> impl FnMut(u64, u64) {
    let mut start = None::<Instant>;
    let mut last_update = None::<Instant>;
    let interval = match output {
        Output::Text => TEXT_PROGRESS_INTERVAL,
        Output::Events => EVENT_PROGRESS_INTERVAL,
    };
    move |bytes, total| {
        let now = Instant::now();
        let first = *start.get_or_insert(now);
        if bytes == total || last_update.is_none_or(|last| now.duration_since(last) >= interval) {
            match output {
                Output::Text => eprintln!("{label} {bytes}/{total} bytes"),
                Output::Events => {
                    let elapsed_ms = now.duration_since(first).as_secs_f64() * 1_000.0;
                    let _ = emit_event(Event::Progress {
                        bytes,
                        total,
                        elapsed_ms,
                    });
                }
            }
            last_update = Some(now);
        }
    }
}
