//! A fake driver and a fake TV that speaks the control protocol over real TLS.

#![allow(dead_code)]

use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddrV4, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

#[allow(deprecated)]
use rustls::crypto::ring::default_provider;
use rustls::crypto::{verify_tls13_signature, WebPkiSupportedAlgorithms};
use rustls::pki_types::{CertificateDer, PrivatePkcs8KeyDer, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::server::{ClientHello, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use rustls::{
    DigitallySignedStruct, DistinguishedName, ServerConfig, ServerConnection, SignatureScheme, StreamOwned,
    SupportedProtocolVersion,
};
use serde_json::{json, Value};

use wireless_core::config::Identity;
use wireless_core::driver::{Driver, DriverError, Port, ReceiveMode};
use wireless_core::wire::{self, BusId};

#[derive(Default)]
pub struct DriverState {
    pub ports: Vec<Port>,
    pub calls: Vec<String>,
    /// Results for the next attaches; success when empty.
    pub failures: Vec<DriverError>,
    pub broken: Option<DriverError>,
    pub detach_fails: bool,
    /// A detach that reports failure although the port is gone, as at Windows shutdown.
    pub detach_closes_anyway: bool,
    /// How often the port list was read.
    pub port_reads: usize,
    next_port: u8,
}

impl DriverState {
    pub fn add(&mut self, tv: Ipv4Addr, busid: &str) {
        self.next_port += 1;
        self.ports.push(Port {
            port: self.next_port,
            host: tv.to_string(),
            service: "3240".into(),
            busid: BusId::parse(busid).unwrap(),
            vid_pid: Some("2dc8:310a".into()),
        });
    }

    pub fn busids(&self) -> Vec<String> {
        let mut all: Vec<String> = self.ports.iter().map(|p| p.busid.to_string()).collect();
        all.sort();
        all
    }

    pub fn count(&self, call: &str) -> usize {
        self.calls.iter().filter(|c| *c == call).count()
    }
}

#[derive(Clone, Default)]
pub struct FakeDriver(pub Arc<Mutex<DriverState>>);

impl FakeDriver {
    pub fn state(&self) -> std::sync::MutexGuard<'_, DriverState> {
        self.0.lock().unwrap()
    }
}

impl Driver for FakeDriver {
    fn check(&mut self) -> Result<(), DriverError> {
        match &self.state().broken {
            Some(e) => Err(e.clone()),
            None => Ok(()),
        }
    }

    fn attach(&mut self, tv: Ipv4Addr, busid: &BusId, _mode: ReceiveMode) -> Result<(), DriverError> {
        let mut state = self.state();
        state.calls.push(format!("attach {busid}"));
        if state.failures.is_empty() {
            state.add(tv, busid.as_str());
            Ok(())
        } else {
            Err(state.failures.remove(0))
        }
    }

    fn stop(&mut self, _tv: Ipv4Addr, busid: &BusId) -> Result<(), DriverError> {
        self.state().calls.push(format!("stop {busid}"));
        Ok(())
    }

    fn detach(&mut self, port: u8) -> Result<(), DriverError> {
        let mut state = self.state();
        state.calls.push(format!("detach port {port}"));
        if state.detach_closes_anyway {
            state.ports.retain(|p| p.port != port);
            return Err(DriverError::Failed);
        }
        if state.detach_fails {
            return Err(DriverError::Failed);
        }
        state.ports.retain(|p| p.port != port);
        Ok(())
    }

    fn ports(&mut self) -> Result<Vec<Port>, DriverError> {
        let mut state = self.state();
        state.port_reads += 1;
        Ok(state.ports.clone())
    }
}

pub fn device(busid: &str, state: &str) -> Value {
    json!({"key": "2dc8:310a:-", "busid": busid, "name": "Test controller", "vid": "2dc8",
           "pid": "310a", "state": state, "reason": null})
}

#[derive(Clone)]
pub struct Keys {
    pub certificate: Vec<u8>,
    pub key: Vec<u8>,
}

impl Keys {
    pub fn new() -> Keys {
        let pair = rcgen::KeyPair::generate_for(&rcgen::PKCS_ECDSA_P256_SHA256).unwrap();
        let params = rcgen::CertificateParams::new(Vec::<String>::new()).unwrap();
        Keys { certificate: params.self_signed(&pair).unwrap().der().to_vec(), key: pair.serialize_der() }
    }

    pub fn fingerprint(&self) -> [u8; 32] {
        wire::sha256(&[&self.certificate])
    }

    pub fn identity(&self) -> Identity {
        Identity {
            device_id: "pc".into(),
            name: "Test PC".into(),
            certificate: self.certificate.clone(),
            key: self.key.clone(),
        }
    }
}

#[derive(Debug)]
struct AnyClient(WebPkiSupportedAlgorithms);

impl ClientCertVerifier for AnyClient {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }
    fn verify_client_cert(
        &self,
        _end_entity: &CertificateDer,
        _intermediates: &[CertificateDer],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, rustls::Error> {
        Ok(ClientCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer,
        dss: &DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &self.0)
    }
    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer,
        dss: &DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(message, cert, dss, &self.0)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.supported_schemes()
    }
}

#[derive(Debug)]
struct Present(Arc<CertifiedKey>);

impl ResolvesServerCert for Present {
    fn resolve(&self, _hello: ClientHello) -> Option<Arc<CertifiedKey>> {
        Some(self.0.clone())
    }
}

/// Presents `certificate` but signs with `signer`'s key; a real TV uses one for both.
pub fn server_config(certificate: &Keys, signer: &Keys, version: &'static SupportedProtocolVersion) -> Arc<ServerConfig> {
    #[allow(deprecated)]
    let provider = Arc::new(default_provider());
    let key = provider
        .key_provider
        .load_private_key(PrivatePkcs8KeyDer::from(signer.key.clone()).into())
        .unwrap();
    let certified = CertifiedKey::new(vec![CertificateDer::from(certificate.certificate.clone())], key);
    let algorithms = provider.signature_verification_algorithms;
    Arc::new(
        ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[version])
            .unwrap()
            .with_client_cert_verifier(Arc::new(AnyClient(algorithms)))
            .with_cert_resolver(Arc::new(Present(Arc::new(certified)))),
    )
}

pub fn listen() -> (TcpListener, SocketAddrV4) {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    (listener, SocketAddrV4::new(Ipv4Addr::LOCALHOST, port))
}

/// The TV's end of one connection.
pub struct Tv {
    stream: StreamOwned<ServerConnection, TcpStream>,
    buffer: Vec<u8>,
}

impl Tv {
    pub fn accept(listener: &TcpListener, config: &Arc<ServerConfig>) -> Tv {
        let (socket, _) = listener.accept().unwrap();
        socket.set_read_timeout(Some(Duration::from_millis(100))).unwrap();
        let connection = ServerConnection::new(config.clone()).unwrap();
        Tv { stream: StreamOwned::new(connection, socket), buffer: Vec::new() }
    }

    /// The next message other than pings, or None once the PC is gone or after 5 s.
    pub fn read(&mut self) -> Option<Value> {
        let started = Instant::now();
        while started.elapsed() < Duration::from_secs(5) {
            if let Some(message) = wire::take_frame(&mut self.buffer).ok()? {
                match message["type"].as_str() {
                    Some("ping") => self.send(json!({"type": "pong"})),
                    Some("pong") => {}
                    _ => return Some(message),
                }
                continue;
            }
            let mut chunk = [0; 4096];
            match self.stream.read(&mut chunk) {
                Ok(0) => return None,
                Ok(n) => self.buffer.extend_from_slice(&chunk[..n]),
                Err(e) if matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut) => {}
                Err(_) => return None,
            }
        }
        None
    }

    pub fn expect(&mut self, kind: &str) -> Value {
        let message = self.read().unwrap_or_else(|| panic!("no {kind}"));
        assert_eq!(message["type"], kind, "{message}");
        message
    }

    pub fn send(&mut self, message: Value) {
        let _ = self.stream.write_all(&wire::frame(&message).unwrap());
        let _ = self.stream.flush();
    }

    /// `hello` both ways.
    pub fn greet(&mut self, paired: bool) {
        // The handshake runs on the first read, so wait for the PC's hello first.
        let hello = self.expect("hello");
        assert_eq!(hello["v"], 1);
        self.send(json!({"type": "hello", "v": 1, "device_id": "tv-1", "name": "Test TV",
                         "app_version": "test", "paired": paired}));
    }

    /// The start of a long TLS record, then one byte at a time, until the PC leaves or `limit`.
    pub fn drip(&mut self, limit: Duration) {
        let socket = &mut self.stream.sock;
        let _ = socket.write_all(&[0x17, 0x03, 0x03, 0x40, 0x00]);
        let started = Instant::now();
        while started.elapsed() < limit && socket.write_all(&[0]).is_ok() {
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    pub fn client_fingerprint(&self) -> [u8; 32] {
        wire::sha256(&[self.stream.conn.peer_certificates().unwrap()[0].as_ref()])
    }
}
