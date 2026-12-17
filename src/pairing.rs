use std::{fmt, net::SocketAddr, str::FromStr, sync::Arc};

use anyhow::{Context, Result, anyhow, ensure};
use ring::rand::{SecureRandom, SystemRandom};
use rustls::{
    ClientConfig, DigitallySignedStruct, ServerConfig, SignatureScheme,
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    crypto::{CryptoProvider, WebPkiSupportedAlgorithms, verify_tls13_signature},
    pki_types::{CertificateDer, PrivatePkcs8KeyDer, ServerName, UnixTime},
};
use sha2::{Digest, Sha256};
use tokio::net::TcpStream;
use tokio_rustls::{TlsAcceptor, TlsConnector, client::TlsStream};

const INVITE_PREFIX: &str = "dropbox-v1://";
const MAX_INVITE_LEN: usize = 256;
const TLS_SERVER_NAME: &str = "dropbox.local";

#[allow(
    deprecated,
    reason = "ring is the selected TLS provider for this version"
)]
fn tls_provider() -> CryptoProvider {
    rustls::crypto::ring::default_provider()
}

pub struct Invitation {
    pub address: SocketAddr,
    pub token: String,
    fingerprint: [u8; 32],
}

fn validate_address(address: SocketAddr) -> Result<()> {
    let ip = address.ip().to_canonical();
    ensure!(
        address.port() != 0
            && !ip.is_unspecified()
            && !ip.is_multicast()
            && ip != std::net::Ipv4Addr::BROADCAST,
        "invitation requires a reachable unicast address and a nonzero port"
    );
    Ok(())
}

fn decode_32_bytes(hexadecimal: &str) -> Result<[u8; 32]> {
    let mut bytes = [0; 32];
    hex::decode_to_slice(hexadecimal, &mut bytes)
        .map_err(|_| anyhow!("invalid invitation fingerprint or token"))?;
    Ok(bytes)
}

impl FromStr for Invitation {
    type Err = anyhow::Error;

    fn from_str(input: &str) -> Result<Self> {
        let input = input.trim();
        ensure!(input.len() <= MAX_INVITE_LEN, "invalid invitation length");
        let mut parts = input
            .strip_prefix(INVITE_PREFIX)
            .context("invalid invitation prefix")?
            .split('/');
        let address = parts
            .next()
            .context("missing invitation address")?
            .parse::<SocketAddr>()
            .context("invalid invitation address")?;
        validate_address(address)?;
        let fingerprint =
            decode_32_bytes(parts.next().context("missing certificate fingerprint")?)?;
        let token = decode_32_bytes(parts.next().context("missing invitation token")?)?;
        ensure!(parts.next().is_none(), "invalid invitation structure");
        Ok(Self {
            address,
            token: hex::encode(token),
            fingerprint,
        })
    }
}

impl fmt::Display for Invitation {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{INVITE_PREFIX}{}/{}/{}",
            self.address,
            hex::encode(self.fingerprint),
            self.token
        )
    }
}

pub fn new_receiver(address: SocketAddr) -> Result<(Invitation, TlsAcceptor)> {
    validate_address(address)?;
    let rcgen::CertifiedKey { cert, key_pair } =
        rcgen::generate_simple_self_signed(vec![TLS_SERVER_NAME.to_owned()])
            .context("could not generate receiver identity")?;
    let fingerprint = Sha256::digest(cert.der().as_ref()).into();
    let private_key = PrivatePkcs8KeyDer::from(key_pair.serialize_der());
    let config = ServerConfig::builder_with_provider(Arc::new(tls_provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_no_client_auth()
        .with_single_cert(vec![cert.der().clone()], private_key.into())?;

    let mut token = [0_u8; 32];
    SystemRandom::new()
        .fill(&mut token)
        .map_err(|_| anyhow!("could not generate an invitation token"))?;

    Ok((
        Invitation {
            address,
            token: hex::encode(token),
            fingerprint,
        },
        TlsAcceptor::from(Arc::new(config)),
    ))
}

#[derive(Debug)]
struct PinnedServer {
    fingerprint: [u8; 32],
    algorithms: WebPkiSupportedAlgorithms,
}

impl ServerCertVerifier for PinnedServer {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> std::result::Result<ServerCertVerified, rustls::Error> {
        // The invitation is the trust root. The generated certificate has
        // no public issuer, and only the exact certificate from pairing is valid.
        let actual: [u8; 32] = Sha256::digest(end_entity.as_ref()).into();
        if actual != self.fingerprint {
            return Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::ApplicationVerificationFailure,
            ));
        }
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        Err(rustls::Error::General("TLS 1.2 is disabled".into()))
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(message, cert, dss, &self.algorithms)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algorithms.supported_schemes()
    }
}

pub async fn connect(invite: &Invitation) -> Result<TlsStream<TcpStream>> {
    validate_address(invite.address)?;
    let provider = tls_provider();
    let verifier = PinnedServer {
        fingerprint: invite.fingerprint,
        algorithms: provider.signature_verification_algorithms,
    };
    let config = ClientConfig::builder_with_provider(Arc::new(provider))
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_no_client_auth();

    let socket = TcpStream::connect(invite.address)
        .await
        .with_context(|| format!("could not connect to receiver at {}", invite.address))?;
    socket.set_nodelay(true)?;
    TlsConnector::from(Arc::new(config))
        .connect(ServerName::try_from(TLS_SERVER_NAME)?, socket)
        .await
        .context("TLS pairing failed; make sure you have the current receiver invitation")
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[test]
    fn parses_ipv6_invite_and_rejects_wildcard() -> Result<()> {
        let address = "[::1]:7123".parse()?;
        let (invite, _) = new_receiver(address)?;
        let text = invite.to_string();
        let parsed: Invitation = text.parse()?;
        assert_eq!(parsed.address, address);
        assert!(parsed.token == invite.token);
        assert_eq!(parsed.fingerprint, invite.fingerprint);
        assert!(text.replace("[::1]", "[::]").parse::<Invitation>().is_err());
        Ok(())
    }

    #[tokio::test]
    async fn rejects_another_receiver_certificate() -> Result<()> {
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let address = listener.local_addr()?;
        let (actual, acceptor) = new_receiver(address)?;
        let (another, _) = new_receiver(address)?;
        assert_ne!(actual.fingerprint, another.fingerprint);

        let server = tokio::spawn(async move {
            let (socket, _) = listener.accept().await?;
            acceptor.accept(socket).await.map(|_| ())
        });
        assert!(connect(&another).await.is_err());
        assert!(server.await?.is_err());
        Ok(())
    }
}
