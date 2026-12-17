use std::fs::{File as LockFile, Metadata, OpenOptions};
use std::io::{self, ErrorKind, SeekFrom};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::fs::{self, File};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt, BufWriter};
use tokio::time::timeout;

const MAGIC: &[u8; 8] = b"DROPBOX\x01";
const AUTH_OK: u8 = 1;
const TOKEN_SIZE: usize = 32;
const MAX_FRAME: usize = 4096;
const BUFFER_SIZE: usize = 256 * 1024;
const AUTH_TIMEOUT: Duration = Duration::from_secs(15);
const DATA_TIMEOUT: Duration = Duration::from_secs(120);
const STAGE_DIR: &str = ".dropbox-partials";

#[derive(Debug)]
pub struct AuthenticationFailed;

impl std::fmt::Display for AuthenticationFailed {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("pairing invitation was rejected")
    }
}

impl std::error::Error for AuthenticationFailed {}

#[derive(Debug)]
pub struct RetryableDisconnect;

impl std::fmt::Display for RetryableDisconnect {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("temporary connection failure")
    }
}

pub fn retryable_connection_error(error: anyhow::Error) -> anyhow::Error {
    if error.chain().any(|cause| {
        cause.is::<tokio::time::error::Elapsed>()
            || cause.downcast_ref::<io::Error>().is_some_and(|error| {
                matches!(
                    error.kind(),
                    ErrorKind::BrokenPipe
                        | ErrorKind::ConnectionAborted
                        | ErrorKind::ConnectionRefused
                        | ErrorKind::ConnectionReset
                        | ErrorKind::HostUnreachable
                        | ErrorKind::NetworkDown
                        | ErrorKind::NetworkUnreachable
                        | ErrorKind::NotConnected
                        | ErrorKind::TimedOut
                        | ErrorKind::UnexpectedEof
                )
            })
    }) {
        error.context(RetryableDisconnect)
    } else {
        error
    }
}

#[derive(Debug)]
pub struct SendReport {
    pub bytes: u64,
    pub resumed_from: u64,
}

#[derive(Debug)]
pub struct ReceiveReport {
    pub bytes: u64,
    pub resumed_from: u64,
    pub path: PathBuf,
    pub already_present: bool,
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Offer {
    name: String,
    bytes: u64,
    sha256: String,
}

#[derive(Debug, Serialize, Deserialize)]
enum Reply {
    Offset(u64),
    Stored,
    Rejected(String),
}

/// Keeps the file and its original identity open across connection retries.
pub struct PreparedFile {
    source: File,
    offer: Offer,
    modified: Option<SystemTime>,
    buffer: Vec<u8>,
}

impl PreparedFile {
    pub async fn open(path: &Path) -> Result<Self> {
        let name = path
            .file_name()
            .and_then(|s| s.to_str())
            .context("file name must be UTF-8")?;
        validate_name(name)?;
        ensure!(
            fs::metadata(path).await?.is_file(),
            "source must be a regular file"
        );
        let mut source = File::open(path).await.context("opening the source file")?;
        let metadata = source.metadata().await?;
        ensure!(metadata.is_file(), "source must be a regular file");
        let bytes = metadata.len();
        let modified = metadata.modified().ok();
        let mut buffer = vec![0u8; BUFFER_SIZE];
        let sha256 = hash_exact(&mut source, bytes, &mut buffer).await?;
        let prepared = Self {
            source,
            offer: Offer {
                name: name.into(),
                bytes,
                sha256: hex::encode(sha256),
            },
            modified,
            buffer,
        };
        prepared.check_unchanged().await?;
        Ok(prepared)
    }

    async fn check_unchanged(&self) -> Result<()> {
        let current = self.source.metadata().await?;
        ensure!(
            current.len() == self.offer.bytes
                && self
                    .modified
                    .is_none_or(|modified| current.modified().ok() == Some(modified)),
            "source changed; start a new transfer"
        );
        Ok(())
    }

    pub async fn send<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        stream: &mut S,
        token: &str,
        mut progress: impl FnMut(u64, u64),
    ) -> Result<SendReport> {
        self.check_unchanged().await?;
        let bytes = self.offer.bytes;
        let mut intro = [0u8; MAGIC.len() + TOKEN_SIZE];
        intro[..MAGIC.len()].copy_from_slice(MAGIC);
        intro[MAGIC.len()..].copy_from_slice(&token_bytes(token)?);
        timeout(AUTH_TIMEOUT, async {
            stream.write_all(&intro).await?;
            stream.flush().await?;
            ensure!(stream.read_u8().await? == AUTH_OK, AuthenticationFailed);
            Ok::<_, anyhow::Error>(())
        })
        .await
        .context("pairing timed out")?
        .context("authenticating to the receiver")?;

        write_frame(stream, &self.offer)
            .await
            .map_err(retryable_connection_error)?;
        let offset = match read_frame(stream)
            .await
            .map_err(retryable_connection_error)?
        {
            Reply::Offset(offset) if offset <= bytes => offset,
            Reply::Stored => {
                progress(bytes, bytes);
                return Ok(SendReport {
                    bytes,
                    resumed_from: bytes,
                });
            }
            Reply::Rejected(reason) => bail!("receiver rejected the file: {reason:?}"),
            _ => bail!("unexpected transfer response from receiver"),
        };

        self.source.seek(SeekFrom::Start(offset)).await?;
        progress(offset, bytes);
        let mut position = offset;
        while position < bytes {
            let length = bounded_read(bytes - position, &self.buffer);
            self.source
                .read_exact(&mut self.buffer[..length])
                .await
                .context("source changed or could not be read")?;
            send_payload(stream.write_all(&self.buffer[..length])).await?;
            position += length as u64;
            progress(position, bytes);
        }
        send_payload(stream.flush()).await?;

        match read_frame(stream)
            .await
            .map_err(retryable_connection_error)?
        {
            Reply::Stored => Ok(SendReport {
                bytes,
                resumed_from: offset,
            }),
            Reply::Rejected(reason) => bail!("receiver could not save the file: {reason:?}"),
            _ => bail!("unexpected completion response from receiver"),
        }
    }
}

async fn send_payload(write: impl Future<Output = io::Result<()>>) -> Result<()> {
    timeout(DATA_TIMEOUT, write)
        .await
        .context("receiver stopped reading")
        .and_then(|result| result.context("writing to the receiver"))
        .map_err(retryable_connection_error)
}

/// Receives one file. A network interruption leaves the saved partial
/// available to a later authenticated sender offering the same file.
pub async fn receive_file<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    directory: &Path,
    token: &str,
    mut progress: impl FnMut(u64, u64),
) -> Result<ReceiveReport> {
    authenticate(stream, token).await?;
    let offer: Offer = read_frame(stream).await?;
    let sha256 = match validate_offer(&offer) {
        Ok(digest) => digest,
        Err(error) => {
            let _ = reject(stream, "invalid file offer").await;
            return Err(error);
        }
    };
    let result = receive_offer(stream, directory, offer, sha256, &mut progress).await;
    if result.is_err() {
        // Local filesystem errors can carry private paths. Keep them local.
        let _ = reject(stream, "transfer could not be completed").await;
    }
    result
}

async fn authenticate<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    token: &str,
) -> Result<()> {
    let expected = token_bytes(token)?;
    let mut input = [0u8; MAGIC.len() + TOKEN_SIZE];
    timeout(AUTH_TIMEOUT, stream.read_exact(&mut input))
        .await
        .context("pairing timed out")??;
    let magic_matches = input[..MAGIC.len()].ct_eq(MAGIC);
    let token_matches = input[MAGIC.len()..].ct_eq(&expected);
    ensure!(
        bool::from(magic_matches & token_matches),
        AuthenticationFailed
    );
    timeout(AUTH_TIMEOUT, async {
        stream.write_u8(AUTH_OK).await?;
        stream.flush().await
    })
    .await
    .context("pairing timed out")??;
    Ok(())
}

fn token_bytes(token: &str) -> Result<[u8; TOKEN_SIZE]> {
    let mut bytes = [0u8; TOKEN_SIZE];
    hex::decode_to_slice(token, &mut bytes).context("invalid invitation token")?;
    Ok(bytes)
}

async fn receive_offer<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    directory: &Path,
    offer: Offer,
    expected_digest: [u8; 32],
    progress: &mut impl FnMut(u64, u64),
) -> Result<ReceiveReport> {
    let directory = fs::canonicalize(directory)
        .await
        .context("opening the destination directory")?;
    ensure!(
        fs::metadata(&directory).await?.is_dir(),
        "destination must be a directory"
    );

    let stage = directory.join(STAGE_DIR);
    prepare_stage(&stage).context("preparing the private partial transfer directory")?;
    let _stage_lock = lock_stage(&stage)?;
    let final_path = directory.join(&offer.name);
    let partial_path = stage.join(partial_name(&offer, &expected_digest));
    let mut buffer = vec![0u8; BUFFER_SIZE];

    // On a lost completion response, offer the same file again. An existing
    // byte-identical file already satisfies the transfer and remains untouched.
    if let Some(metadata) = optional_metadata(&final_path)? {
        ensure!(
            is_plain_file(&metadata) && metadata.len() == offer.bytes,
            "destination already exists"
        );
        let mut existing = File::open(&final_path).await?;
        ensure!(
            hash_exact(&mut existing, offer.bytes, &mut buffer).await? == expected_digest,
            "destination already exists with different contents"
        );
        progress(offer.bytes, offer.bytes);
        write_frame(stream, &Reply::Stored).await?;
        return Ok(ReceiveReport {
            bytes: offer.bytes,
            resumed_from: offer.bytes,
            path: final_path,
            already_present: true,
        });
    }

    let mut part = File::from_std(open_stage_file(&partial_path)?);
    let offset = part.metadata().await?.len();
    ensure!(
        offset <= offer.bytes,
        "retained partial exceeds the offered size"
    );
    let mut hasher = Sha256::new();
    hash_into(&mut part, offset, &mut buffer, &mut hasher)
        .await
        .context("reading the retained partial")?;
    write_frame(stream, &Reply::Offset(offset)).await?;
    progress(offset, offer.bytes);

    let mut writer = BufWriter::with_capacity(BUFFER_SIZE, part);
    let transfer = append_from_stream(
        stream,
        &mut writer,
        offset,
        offer.bytes,
        &mut buffer,
        &mut hasher,
        progress,
    )
    .await;
    // Flush pending writes even on a disconnect so the next attempt can resume.
    writer.flush().await.context("flushing received bytes")?;
    transfer?;
    let part = writer.into_inner();
    let digest: [u8; 32] = hasher.finalize().into();
    if digest != expected_digest {
        part.set_len(0)
            .await
            .context("resetting an invalid partial")?;
        part.sync_all().await?;
        bail!("received SHA-256 did not match; partial was reset");
    }
    part.sync_all()
        .await
        .context("syncing the completed file")?;
    drop(part);

    // Linking on the same filesystem is atomic and cannot overwrite an existing
    // path even if another application creates it after our earlier check.
    fs::hard_link(&partial_path, &final_path)
        .await
        .context("publishing the file without overwriting an existing destination (the filesystem must support hard links)")?;
    sync_directory(&directory).await?;
    if let Err(error) = fs::remove_file(&partial_path).await {
        // Delivery is complete. A leftover hard link can be cleaned up later.
        eprintln!("warning: could not remove the completed partial: {error}");
    }
    write_frame(stream, &Reply::Stored).await?;
    Ok(ReceiveReport {
        bytes: offer.bytes,
        resumed_from: offset,
        path: final_path,
        already_present: false,
    })
}

async fn append_from_stream<S: AsyncRead + Unpin>(
    stream: &mut S,
    file: &mut (impl AsyncWrite + Unpin),
    mut position: u64,
    total: u64,
    buffer: &mut [u8],
    hasher: &mut Sha256,
    progress: &mut impl FnMut(u64, u64),
) -> Result<()> {
    while position < total {
        let length = bounded_read(total - position, buffer);
        let received = timeout(DATA_TIMEOUT, stream.read(&mut buffer[..length]))
            .await
            .context("sender stopped responding; transfer can be retried")??;
        ensure!(
            received != 0,
            "sender disconnected; transfer can be retried"
        );
        file.write_all(&buffer[..received])
            .await
            .context("writing the partial transfer")?;
        hasher.update(&buffer[..received]);
        position += received as u64;
        progress(position, total);
    }
    Ok(())
}

async fn hash_exact(file: &mut File, bytes: u64, buffer: &mut [u8]) -> Result<[u8; 32]> {
    let mut hasher = Sha256::new();
    hash_into(file, bytes, buffer, &mut hasher).await?;
    Ok(hasher.finalize().into())
}

async fn hash_into(
    file: &mut File,
    mut remaining: u64,
    buffer: &mut [u8],
    hash: &mut Sha256,
) -> Result<()> {
    while remaining > 0 {
        let length = bounded_read(remaining, buffer);
        let read = file.read(&mut buffer[..length]).await?;
        ensure!(read != 0, "file ended before the expected size");
        hash.update(&buffer[..read]);
        remaining -= read as u64;
    }
    Ok(())
}

fn bounded_read(remaining: u64, buffer: &[u8]) -> usize {
    remaining.min(buffer.len() as u64) as usize
}

async fn reject<S: AsyncWrite + Unpin>(stream: &mut S, reason: &str) -> Result<()> {
    write_frame(stream, &Reply::Rejected(reason.into())).await
}

async fn write_frame<S: AsyncWrite + Unpin, T: Serialize>(stream: &mut S, value: &T) -> Result<()> {
    let mut frame = vec![0u8; 4];
    serde_json::to_writer(&mut frame, value)?;
    let length = frame.len() - 4;
    ensure!(
        length <= MAX_FRAME,
        "control message exceeds the protocol limit"
    );
    frame[..4].copy_from_slice(&(length as u32).to_be_bytes());
    timeout(DATA_TIMEOUT, async {
        stream.write_all(&frame).await?;
        stream.flush().await
    })
    .await
    .context("control message timed out")??;
    Ok(())
}

async fn read_frame<S: AsyncRead + Unpin, T: DeserializeOwned>(stream: &mut S) -> Result<T> {
    // The peer may hash a large local file before emitting a control message.
    // Once the first byte arrives, require the remainder within the data timeout.
    let first = stream
        .read_u8()
        .await
        .context("reading the transfer response")?;
    timeout(DATA_TIMEOUT, async {
        let mut length = [first, 0, 0, 0];
        stream.read_exact(&mut length[1..]).await?;
        let length = u32::from_be_bytes(length) as usize;
        ensure!(
            (1..=MAX_FRAME).contains(&length),
            "invalid control message size"
        );
        let mut frame = vec![0; length];
        stream.read_exact(&mut frame).await?;
        serde_json::from_slice(&frame).context("invalid control message")
    })
    .await
    .context("control message timed out")?
}

fn validate_offer(offer: &Offer) -> Result<[u8; 32]> {
    validate_name(&offer.name)?;
    let mut sha256 = [0u8; 32];
    hex::decode_to_slice(&offer.sha256, &mut sha256).context("invalid SHA-256 in offer")?;
    Ok(sha256)
}

fn validate_name(name: &str) -> Result<()> {
    ensure!(
        !name.is_empty()
            && name.len() <= 240
            && !name.starts_with(' ')
            && !name.ends_with([' ', '.'])
            && !name.eq_ignore_ascii_case(STAGE_DIR)
            && !name.chars().any(|c| c.is_control()
                || matches!(
                    c,
                    '/' | '\\'
                        | ':'
                        | '*'
                        | '?'
                        | '"'
                        | '<'
                        | '>'
                        | '|'
                        | '\u{061c}'
                        | '\u{200e}'..='\u{200f}'
                        | '\u{2028}'..='\u{202e}'
                        | '\u{2066}'..='\u{2069}'
                )),
        "file name is not safe on all supported systems"
    );
    let stem = name
        .split('.')
        .next()
        .unwrap_or_default()
        .trim_end_matches(' ')
        .to_ascii_uppercase();
    let reserved_port = stem
        .strip_prefix("COM")
        .or_else(|| stem.strip_prefix("LPT"))
        .is_some_and(|suffix| {
            matches!(
                suffix,
                "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
            )
        });
    ensure!(
        !reserved_port
            && !matches!(
                stem.as_str(),
                "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
            ),
        "file name uses a reserved device name"
    );
    Ok(())
}

fn partial_name(offer: &Offer, digest: &[u8; 32]) -> String {
    let mut identity = Sha256::new();
    identity.update(digest);
    identity.update(offer.bytes.to_be_bytes());
    identity.update(offer.name.as_bytes());
    format!("{}.part", hex::encode(identity.finalize()))
}

fn prepare_stage(stage: &Path) -> Result<()> {
    let builder = std::fs::DirBuilder::new();
    #[cfg(unix)]
    let builder = {
        use std::os::unix::fs::DirBuilderExt;
        let mut builder = builder;
        builder.mode(0o700);
        builder
    };
    match builder.create(stage) {
        Ok(()) => {}
        Err(error) if error.kind() == ErrorKind::AlreadyExists => {}
        Err(error) => return Err(error.into()),
    }
    let metadata = std::fs::symlink_metadata(stage)?;
    ensure!(
        metadata.is_dir() && !is_link(&metadata),
        "partial transfer directory is not a regular local directory"
    );
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        ensure!(
            metadata.permissions().mode() & 0o077 == 0,
            "partial transfer directory must be private (mode 0700)"
        );
    }
    Ok(())
}

fn lock_stage(stage: &Path) -> Result<LockFile> {
    let lock = open_stage_file(&stage.join(".lock"))?;
    fs2::FileExt::try_lock_exclusive(&lock).context("another transfer owns this destination")?;
    Ok(lock)
}

fn open_stage_file(path: &Path) -> Result<LockFile> {
    let mut options = OpenOptions::new();
    options.read(true).write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    match options.open(path) {
        Ok(file) => Ok(file),
        Err(error) if error.kind() == ErrorKind::AlreadyExists => {
            let metadata = std::fs::symlink_metadata(path)?;
            ensure!(
                is_plain_file(&metadata),
                "refusing a non-regular staged file"
            );
            #[cfg(unix)]
            {
                use std::os::unix::fs::{MetadataExt, PermissionsExt};
                ensure!(
                    metadata.nlink() == 1 && metadata.permissions().mode() & 0o077 == 0,
                    "refusing a staged file with unexpected links or permissions"
                );
            }
            let file = OpenOptions::new().read(true).write(true).open(path)?;
            ensure!(is_plain_file(&file.metadata()?), "invalid staged file");
            Ok(file)
        }
        Err(error) => Err(error.into()),
    }
}

fn is_plain_file(metadata: &Metadata) -> bool {
    metadata.is_file() && !is_link(metadata)
}

fn is_link(metadata: &Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        // Windows reparse points include directory junctions as well as symlinks.
        metadata.file_type().is_symlink() || metadata.file_attributes() & 0x400 != 0
    }
    #[cfg(not(windows))]
    {
        metadata.file_type().is_symlink()
    }
}

fn optional_metadata(path: &Path) -> Result<Option<Metadata>> {
    match std::fs::symlink_metadata(path) {
        Ok(metadata) => Ok(Some(metadata)),
        Err(error) if error.kind() == ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error.into()),
    }
}

async fn sync_directory(_directory: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(_directory)
        .await?
        .sync_all()
        .await
        .context("syncing the destination directory")?;
    Ok(())
}
