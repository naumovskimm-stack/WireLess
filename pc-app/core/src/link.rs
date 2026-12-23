//! The control connection: TLS 1.3 with our certificate, the TV's pinned by fingerprint.

use std::io::{self, ErrorKind, Read, Write};
use std::net::{SocketAddrV4, TcpStream};
use std::sync::Arc;
use std::time::{Duration, Instant};

use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::client::Resumption;
// Deprecated only for lacking post-quantum key exchange, which the TV (Android TLS) is not asked for.
// The alternative provider needs extra build tools.
#[allow(deprecated)]
use rustls::crypto::ring::default_provider;
use rustls::crypto::{verify_tls13_signature, WebPkiSupportedAlgorithms};
use rustls::pki_types::{CertificateDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{CertificateError, ClientConfig, ClientConnection, DigitallySignedStruct, SignatureScheme, StreamOwned};
use serde_json::{json, Value};

use crate::wire;

const CONNECT: Duration = Duration::from_secs(3);
const HANDSHAKE: Duration = Duration::from_secs(5);
const PING: Duration = Duration::from_secs(5);
const SILENCE: Duration = Duration::from_secs(15);
/// How long one `receive` waits for bytes.
const SLICE: Duration = Duration::from_millis(100);

#[derive(Debug)]
pub enum ConnectError {
    /// Nothing answered, or the connection broke.
    Unreachable(io::Error),
    /// The certificate is not the pinned one. Nothing was sent to it.
    WrongTv,
    /// TLS failed, for example a handshake signature that does not match the certificate.
    Tls(String),
}

impl std::fmt::Display for ConnectError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        match self {
            ConnectError::Unreachable(e) => write!(f, "no answer ({})", e.kind()),
            ConnectError::WrongTv => write!(f, "this is not the paired TV"),
            ConnectError::Tls(e) => write!(f, "secure connection failed ({e})"),
        }
    }
}

/// Accepts the pinned certificate (or, while pairing, any), and always checks that the
/// peer holds its private key.
#[derive(Debug)]
struct Pin {
    expected: Option<[u8; 32]>,
    algorithms: WebPkiSupportedAlgorithms,
}

impl ServerCertVerifier for Pin {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer,
        _intermediates: &[CertificateDer],
        _server_name: &ServerName,
        _ocsp: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        match self.expected {
            Some(pin) if wire::sha256(&[end_entity.as_ref()]) != pin => {
                Err(rustls::Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure))
            }
            _ => Ok(ServerCertVerified::assertion()),
        }
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Err(rustls::Error::General("TLS 1.2 is not allowed".into()))
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(message, cert, dss, &self.algorithms)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algorithms.supported_schemes()
    }
}

fn tls_config(certificate: &[u8], key: &[u8], pin: Option<[u8; 32]>) -> Result<ClientConfig, rustls::Error> {
    #[allow(deprecated)]
    let provider = Arc::new(default_provider());
    let verifier = Arc::new(Pin { expected: pin, algorithms: provider.signature_verification_algorithms });
    let mut config = ClientConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(
            vec![CertificateDer::from(certificate.to_vec())],
            PrivatePkcs8KeyDer::from(key.to_vec()).into(),
        )?;
    config.resumption = Resumption::disabled();
    Ok(config)
}

pub struct Link {
    stream: StreamOwned<ClientConnection, Deadline>,
    buffer: Vec<u8>,
    last_frame: Instant,
    last_ping: Instant,
    /// SHA-256 of the TV's certificate.
    pub fingerprint: [u8; 32],
    pub address: SocketAddrV4,
}

impl Link {
    pub fn connect(
        address: SocketAddrV4,
        certificate: &[u8],
        key: &[u8],
        pin: Option<[u8; 32]>,
    ) -> Result<Link, ConnectError> {
        let tls = |e: rustls::Error| ConnectError::Tls(e.to_string());
        let config = tls_config(certificate, key, pin).map_err(tls)?;
        let mut client = ClientConnection::new(Arc::new(config), ServerName::from(std::net::IpAddr::from(*address.ip())))
            .map_err(tls)?;
        let socket = TcpStream::connect_timeout(&address.into(), CONNECT).map_err(ConnectError::Unreachable)?;
        let setup = |s: &TcpStream| {
            s.set_nodelay(true)?;
            s.set_read_timeout(Some(SLICE))?;
            s.set_write_timeout(Some(HANDSHAKE))
        };
        setup(&socket).map_err(ConnectError::Unreachable)?;
        let until = Instant::now() + HANDSHAKE;
        let mut socket = Deadline { socket, until };
        while client.is_handshaking() || client.wants_write() {
            match client.complete_io(&mut socket) {
                Ok(_) => {}
                Err(e) if waiting(&e) && Instant::now() < until => {}
                Err(e) => {
                    return Err(match e.get_ref().and_then(|r| r.downcast_ref::<rustls::Error>()) {
                        Some(rustls::Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure)) => {
                            ConnectError::WrongTv
                        }
                        Some(other) => ConnectError::Tls(other.to_string()),
                        None => ConnectError::Unreachable(e),
                    });
                }
            }
        }
        let Some(peer) = client.peer_certificates().and_then(|c| c.first()) else {
            return Err(ConnectError::Tls("no certificate".into()));
        };
        let fingerprint = wire::sha256(&[peer.as_ref()]);
        Ok(Link {
            stream: StreamOwned::new(client, socket),
            buffer: Vec::new(),
            last_frame: Instant::now(),
            last_ping: Instant::now(),
            fingerprint,
            address,
        })
    }

    pub fn send(&mut self, message: &Value) -> io::Result<()> {
        self.stream.sock.until = Instant::now() + HANDSHAKE;
        self.stream.write_all(&wire::frame(message)?)?;
        self.stream.flush()
    }

    /// The next message, or None when nothing arrived within a short wait. Pings are sent and
    /// answered here, so call it at least every few seconds. An error ends the connection.
    pub fn receive(&mut self) -> io::Result<Option<Value>> {
        if self.last_frame.elapsed() >= SILENCE {
            return Err(io::Error::new(ErrorKind::TimedOut, "the TV went silent"));
        }
        if self.last_ping.elapsed() >= PING {
            self.last_ping = Instant::now();
            self.send(&json!({"type": "ping"}))?;
        }
        let mut message = wire::take_frame(&mut self.buffer)?;
        if message.is_none() {
            let mut chunk = [0; 4096];
            // `read` keeps going for as long as bytes arrive, even if they complete nothing.
            self.stream.sock.until = Instant::now() + SLICE;
            match self.stream.read(&mut chunk) {
                Ok(0) => return Err(io::Error::new(ErrorKind::UnexpectedEof, "the TV closed the connection")),
                Ok(n) => self.buffer.extend_from_slice(&chunk[..n]),
                Err(e) if waiting(&e) => return Ok(None),
                Err(e) => return Err(e),
            }
            message = wire::take_frame(&mut self.buffer)?;
        }
        let Some(message) = message else { return Ok(None) };
        self.last_frame = Instant::now();
        match wire::text(&message, "type") {
            Some("ping") => self.send(&json!({"type": "pong"})).map(|()| None),
            Some("pong") => Ok(None),
            _ => Ok(Some(message)),
        }
    }

    /// Waits for the next message.
    pub fn expect(&mut self, limit: Duration) -> io::Result<Value> {
        let started = Instant::now();
        loop {
            if let Some(message) = self.receive()? {
                return Ok(message);
            }
            if started.elapsed() >= limit {
                return Err(io::Error::new(ErrorKind::TimedOut, "no answer from the TV"));
            }
        }
    }
}

/// Fails every read and write after `until`. rustls keeps reading for as long as bytes arrive,
/// so the time limit has to be checked here. What it has read so far is kept for the next call.
struct Deadline {
    socket: TcpStream,
    until: Instant,
}

impl Deadline {
    fn check(&self) -> io::Result<()> {
        if Instant::now() < self.until {
            Ok(())
        } else {
            Err(ErrorKind::TimedOut.into())
        }
    }
}

impl Read for Deadline {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.check()?;
        self.socket.read(buffer)
    }
}

impl Write for Deadline {
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        self.check()?;
        self.socket.write(buffer)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.socket.flush()
    }
}

fn waiting(error: &io::Error) -> bool {
    matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut | ErrorKind::Interrupted)
}
