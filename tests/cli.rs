use std::{
    fs,
    io::{self, BufRead, BufReader, Read, Write},
    net::{Shutdown, SocketAddr, TcpListener, TcpStream},
    path::Path,
    process::{Child, Command, ExitStatus, Stdio},
    sync::mpsc,
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

const CHILD_TIMEOUT: Duration = Duration::from_secs(30);
const POLL_INTERVAL: Duration = Duration::from_millis(20);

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

fn send_file(path: &Path, invite: &str) -> (ExitStatus, String) {
    let mut sender = Process::spawn(
        Command::new(env!("CARGO_BIN_EXE_dropbox"))
            .arg("send")
            .arg(path)
            .arg("--invite-stdin")
            .stdin(Stdio::piped())
            .stdout(Stdio::null()),
    );
    writeln!(sender.child.stdin.take().unwrap(), "{invite}")
        .expect("write the invitation to stdin");
    sender.finish()
}

fn interrupt_once(listener: TcpListener, target: SocketAddr, byte_limit: u64) -> io::Result<u64> {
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
    let reverse = thread::spawn(move || io::copy(&mut from_receiver, &mut to_sender));
    let mut from_sender = sender.try_clone()?.take(byte_limit);
    let mut to_receiver = receiver.try_clone()?;
    let forwarded = io::copy(&mut from_sender, &mut to_receiver);
    let _ = sender.shutdown(Shutdown::Both);
    let _ = receiver.shutdown(Shutdown::Both);
    let _ = reverse.join();
    forwarded
}

#[test]
fn resumes_an_interrupted_transfer_and_preserves_file_bytes() {
    let temp = tempfile::tempdir().unwrap();
    let source = temp.path().join("example.bin");
    let destination = temp.path().join("downloads");
    fs::create_dir(&destination).unwrap();
    let original: Vec<u8> = (0..4 * 1024 * 1024)
        .map(|index| (index % 251) as u8)
        .collect();
    fs::write(&source, &original).unwrap();

    let (receiver, invite) = start_receiver(&destination);
    let (address, credentials) = invite
        .strip_prefix("dropbox-v1://")
        .and_then(|offer| offer.split_once('/'))
        .expect("invitation should contain an address and credentials");
    let target = address
        .parse::<SocketAddr>()
        .expect("parse receiver address");
    assert!(target.ip().is_loopback());
    let proxy = TcpListener::bind("127.0.0.1:0").unwrap();
    let interrupted_invite = format!("dropbox-v1://{}/{credentials}", proxy.local_addr().unwrap());
    let byte_limit = 1024 * 1024;
    let listener = thread::spawn(move || interrupt_once(proxy, target, byte_limit));

    let (status, log) = send_file(&source, &interrupted_invite);
    assert!(
        !status.success(),
        "interrupted transfer reported success: {log}"
    );
    assert_eq!(listener.join().unwrap().unwrap(), byte_limit);
    assert!(!destination.join("example.bin").exists());

    let (status, log) = send_file(&source, &invite);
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
    let (status, log) = send_file(&source, &invite);

    assert!(
        !status.success(),
        "sender accepted a filename collision: {log}"
    );
    assert_eq!(fs::read(&existing).unwrap(), b"existing file contents");
}
