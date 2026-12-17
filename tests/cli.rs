use std::{
    fs,
    io::{self, BufRead, BufReader, Read, Write},
    net::{Shutdown, SocketAddr, TcpListener, TcpStream},
    path::{Path, PathBuf},
    process::{Child, Command, ExitStatus, Stdio},
    sync::mpsc,
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

const CHILD_TIMEOUT: Duration = Duration::from_secs(30);
const POLL_INTERVAL: Duration = Duration::from_millis(20);
const INTERRUPT_AFTER: u64 = 1024 * 1024;

struct Process {
    child: Child,
    stderr: Option<JoinHandle<io::Result<Vec<u8>>>>,
}

impl Process {
    fn spawn(command: &mut Command) -> Self {
        let mut child = command
            .stderr(Stdio::piped())
            .spawn()
            .expect("start the dropbox CLI");
        let mut stderr = child.stderr.take().unwrap();
        let stderr = thread::spawn(move || {
            let mut output = Vec::new();
            stderr.read_to_end(&mut output)?;
            Ok(output)
        });
        Self {
            child,
            stderr: Some(stderr),
        }
    }

    fn finish(mut self) -> (ExitStatus, String) {
        let deadline = Instant::now() + CHILD_TIMEOUT;
        let status = loop {
            if let Some(status) = self.child.try_wait().expect("poll the dropbox CLI") {
                break status;
            }
            assert!(
                Instant::now() < deadline,
                "dropbox CLI did not exit within {CHILD_TIMEOUT:?}"
            );
            thread::sleep(POLL_INTERVAL);
        };
        let output = self.stderr.take().unwrap().join().unwrap().unwrap();
        (status, String::from_utf8_lossy(&output).into_owned())
    }
}

impl Drop for Process {
    fn drop(&mut self) {
        if self.child.try_wait().ok().flatten().is_none() {
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

fn start_receiver(output: &Path) -> (Process, String) {
    let mut receiver = Process::spawn(
        Command::new(env!("CARGO_BIN_EXE_dropbox"))
            .arg("receive")
            .arg("--output")
            .arg(output)
            .args(["--listen", "127.0.0.1:0"])
            .stdout(Stdio::piped()),
    );
    let stdout = receiver.child.stdout.take().unwrap();
    let (send_line, receive_line) = mpsc::channel();
    thread::spawn(move || {
        let mut stdout = BufReader::new(stdout);
        let mut line = String::new();
        let result = stdout.read_line(&mut line).map(|_| line);
        let _ = send_line.send(result);
        let _ = io::copy(&mut stdout, &mut io::sink());
    });
    let line = receive_line
        .recv_timeout(CHILD_TIMEOUT)
        .expect("receiver should print an invitation promptly")
        .expect("read the receiver's invitation line");
    let invite = line
        .trim()
        .strip_prefix("Invitation: ")
        .expect("receiver should print an invitation")
        .to_owned();
    (receiver, invite)
}

fn send_file(path: &Path, invite: &str, options: &[&str]) -> (ExitStatus, String) {
    let mut sender = Process::spawn(
        Command::new(env!("CARGO_BIN_EXE_dropbox"))
            .arg("send")
            .arg(path)
            .arg("--invite-stdin")
            .args(options)
            .stdin(Stdio::piped())
            .stdout(Stdio::null()),
    );
    writeln!(sender.child.stdin.take().unwrap(), "{invite}")
        .expect("write the invitation to stdin");
    sender.finish()
}

fn relay_connection(
    listener: &TcpListener,
    target: SocketAddr,
    byte_limit: Option<u64>,
) -> io::Result<u64> {
    listener.set_nonblocking(true)?;
    let deadline = Instant::now() + CHILD_TIMEOUT;
    let (sender, _) = loop {
        match listener.accept() {
            Ok(connection) => break connection,
            Err(err) if err.kind() == io::ErrorKind::WouldBlock && Instant::now() < deadline => {
                thread::sleep(POLL_INTERVAL);
            }
            Err(err) => return Err(err),
        }
    };
    let receiver = TcpStream::connect_timeout(&target, CHILD_TIMEOUT)?;
    for connection in [&sender, &receiver] {
        // Some platforms inherit nonblocking mode from the listening socket.
        connection.set_nonblocking(false)?;
        connection.set_read_timeout(Some(CHILD_TIMEOUT))?;
        connection.set_write_timeout(Some(CHILD_TIMEOUT))?;
    }
    let mut to_sender = sender.try_clone()?;
    let mut from_receiver = receiver.try_clone()?;
    let reverse = thread::spawn(move || {
        let _ = io::copy(&mut from_receiver, &mut to_sender);
        let _ = to_sender.shutdown(Shutdown::Write);
    });
    let mut to_receiver = receiver.try_clone()?;
    let forwarded = match byte_limit {
        Some(limit) => io::copy(&mut (&sender).take(limit), &mut to_receiver),
        None => io::copy(&mut &sender, &mut to_receiver),
    };
    if byte_limit.is_some() || forwarded.is_err() {
        let _ = sender.shutdown(Shutdown::Both);
        let _ = receiver.shutdown(Shutdown::Both);
    } else {
        let _ = receiver.shutdown(Shutdown::Write);
    }
    let _ = reverse.join();
    forwarded
}

fn sample_file(workspace: &Path) -> (PathBuf, PathBuf, Vec<u8>) {
    let source = workspace.join("example.bin");
    let destination = workspace.join("downloads");
    fs::create_dir(&destination).unwrap();
    let original: Vec<u8> = (0..4 * 1024 * 1024)
        .map(|index| (index % 251) as u8)
        .collect();
    fs::write(&source, &original).unwrap();
    (source, destination, original)
}

fn test_proxy(invite: &str) -> (SocketAddr, TcpListener, String) {
    let (address, credentials) = invite
        .strip_prefix("dropbox-v1://")
        .and_then(|offer| offer.split_once('/'))
        .expect("invitation should contain an address and credentials");
    let target = address
        .parse::<SocketAddr>()
        .expect("parse receiver address");
    assert!(target.ip().is_loopback());
    let proxy = TcpListener::bind("127.0.0.1:0").unwrap();
    let proxy_invite = format!("dropbox-v1://{}/{credentials}", proxy.local_addr().unwrap());
    (target, proxy, proxy_invite)
}

fn wait_for_retained_partial(destination: &Path) -> PathBuf {
    let deadline = Instant::now() + CHILD_TIMEOUT;
    let stage = destination.join(".dropbox-partials");
    loop {
        if let Ok(entries) = fs::read_dir(&stage) {
            for entry in entries {
                let path = entry
                    .expect("read a partial transfer directory entry")
                    .path();
                if path
                    .extension()
                    .is_some_and(|extension| extension == "part")
                    && path.metadata().is_ok_and(|metadata| metadata.len() > 0)
                {
                    return path;
                }
            }
        }
        assert!(
            Instant::now() < deadline,
            "receiver did not write a nonempty partial"
        );
        thread::sleep(POLL_INTERVAL);
    }
}

fn assert_completed(
    receiver: Process,
    destination: &Path,
    original: &[u8],
    status: ExitStatus,
    log: &str,
) -> u64 {
    assert!(status.success(), "resumed sender failed:\n{log}");
    let resumed_from = log
        .split_once("resumed from ")
        .and_then(|(_, rest)| rest.split_whitespace().next())
        .and_then(|offset| offset.parse::<u64>().ok())
        .expect("successful sender should report the resume offset");
    assert!(resumed_from > 0 && resumed_from < original.len() as u64);
    let (status, log) = receiver.finish();
    assert!(status.success(), "resumed receiver failed:\n{log}");
    assert_eq!(fs::read(destination.join("example.bin")).unwrap(), original);
    resumed_from
}

#[test]
fn resumes_after_receiver_restart_using_a_new_invitation() {
    let temp = tempfile::tempdir().unwrap();
    let (source, destination, original) = sample_file(temp.path());
    let (receiver, invite) = start_receiver(&destination);
    let (target, proxy, interrupted_invite) = test_proxy(&invite);
    let listener = thread::spawn(move || relay_connection(&proxy, target, Some(INTERRUPT_AFTER)));

    let (status, log) = send_file(&source, &interrupted_invite, &[]);
    assert!(
        !status.success(),
        "interrupted transfer reported success: {log}"
    );
    assert_eq!(listener.join().unwrap().unwrap(), INTERRUPT_AFTER);
    assert!(!destination.join("example.bin").exists());
    let partial = wait_for_retained_partial(&destination);
    drop(receiver);
    let retained = partial.metadata().unwrap().len();

    let (restarted, new_invite) = start_receiver(&destination);
    assert!(
        invite != new_invite,
        "restart should create a fresh invitation"
    );
    let (status, log) = send_file(&source, &new_invite, &[]);
    let resumed_from = assert_completed(restarted, &destination, &original, status, &log);
    assert_eq!(resumed_from, retained);
}

#[test]
fn sender_automatically_retries_after_a_transport_interruption() {
    let temp = tempfile::tempdir().unwrap();
    let (source, destination, original) = sample_file(temp.path());
    let (receiver, invite) = start_receiver(&destination);
    let (target, proxy, proxy_invite) = test_proxy(&invite);
    let listener = thread::spawn(move || {
        let forwarded = relay_connection(&proxy, target, Some(INTERRUPT_AFTER))?;
        assert_eq!(forwarded, INTERRUPT_AFTER);
        relay_connection(&proxy, target, None)
    });

    let (status, log) = send_file(&source, &proxy_invite, &["--retries", "2"]);
    assert_completed(receiver, &destination, &original, status, &log);
    listener.join().unwrap().unwrap();
}

#[test]
fn receiving_does_not_overwrite_an_existing_file() {
    let temp = tempfile::tempdir().unwrap();
    let source = temp.path().join("same-name.txt");
    let destination = temp.path().join("downloads");
    let existing = destination.join("same-name.txt");
    fs::create_dir(&destination).unwrap();
    fs::write(&source, b"new file contents").unwrap();
    fs::write(&existing, b"existing file contents").unwrap();

    let (_receiver, invite) = start_receiver(&destination);
    let (status, log) = send_file(&source, &invite, &["--retries", "2"]);

    assert!(
        !status.success(),
        "sender accepted a filename collision: {log}"
    );
    assert!(log.contains("receiver rejected"), "{log}");
    assert!(!log.contains("Retrying"), "{log}");
    assert_eq!(fs::read(&existing).unwrap(), b"existing file contents");
}
