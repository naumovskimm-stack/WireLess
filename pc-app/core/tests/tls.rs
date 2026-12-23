//! What the PC accepts from a TV, and pairing, over real TLS on this machine.

mod common;

use std::sync::mpsc::channel;
use std::thread;

use common::*;
use serde_json::json;
use wireless_core::link::{ConnectError, Link};
use wireless_core::pairing::{self, PairError};
use wireless_core::wire;

/// Runs a TV that records every message it gets until the PC leaves.
fn recording_tv(
    certificate: Keys,
    signer: Keys,
    version: &'static rustls::SupportedProtocolVersion,
) -> (std::net::SocketAddrV4, thread::JoinHandle<usize>) {
    let (listener, address) = listen();
    let config = server_config(&certificate, &signer, version);
    let tv = thread::spawn(move || {
        let mut tv = Tv::accept(&listener, &config);
        std::iter::from_fn(|| tv.read()).count()
    });
    (address, tv)
}

#[test]
fn a_tv_without_the_private_key_is_refused() {
    let (real, thief, pc) = (Keys::new(), Keys::new(), Keys::new());
    // Both while paired and while pairing, when any certificate is otherwise accepted.
    for pin in [Some(real.fingerprint()), None] {
        let (address, tv) = recording_tv(real.clone(), thief.clone(), &rustls::version::TLS13);
        let result = Link::connect(address, &pc.certificate, &pc.key, pin);
        let Err(ConnectError::Tls(problem)) = result else { panic!("accepted a forged handshake") };
        assert!(problem.contains("BadSignature"), "{problem}");
        assert_eq!(tv.join().unwrap(), 0);
    }
}

#[test]
fn another_certificate_is_not_the_paired_tv_and_gets_nothing() {
    let (paired, other, pc) = (Keys::new(), Keys::new(), Keys::new());
    let (address, tv) = recording_tv(other.clone(), other, &rustls::version::TLS13);
    let result = Link::connect(address, &pc.certificate, &pc.key, Some(paired.fingerprint()));
    assert!(matches!(result, Err(ConnectError::WrongTv)));
    assert_eq!(tv.join().unwrap(), 0);
}

#[test]
fn the_pinned_tv_is_accepted() {
    let (keys, pc) = (Keys::new(), Keys::new());
    let (address, tv) = recording_tv(keys.clone(), keys.clone(), &rustls::version::TLS13);
    let link = Link::connect(address, &pc.certificate, &pc.key, Some(keys.fingerprint())).unwrap();
    assert_eq!(link.fingerprint, keys.fingerprint());
    drop(link);
    tv.join().unwrap();
}

/// Reads the ClientHello off a plain socket.
#[test]
fn the_client_offers_only_tls_1_3() {
    use std::io::Read;
    let pc = Keys::new();
    let (listener, address) = listen();
    let server = thread::spawn(move || {
        let mut socket = listener.accept().unwrap().0;
        let mut hello = vec![0; 4096];
        let n = socket.read(&mut hello).unwrap();
        hello.truncate(n);
        hello
    });
    assert!(Link::connect(address, &pc.certificate, &pc.key, None).is_err());
    let hello = server.join().unwrap();
    // supported_versions (43): length 3, one list of 2 bytes, TLS 1.3 alone.
    let only_13 = [0x00, 0x2b, 0x00, 0x03, 0x02, 0x03, 0x04];
    assert!(hello.windows(only_13.len()).any(|w| w == only_13));
}

#[derive(Clone, Copy, PartialEq)]
enum Script {
    Allow,
    Deny,
    /// Says the pairing succeeded before the user typed anything.
    TooEarly,
    BadNonce,
    Closed,
}

/// Returns the message types the TV got and the pairing result.
fn run_pairing(script: Script, typed_wrong: bool) -> (Vec<String>, Result<wireless_core::config::PairedTv, PairError>) {
    let (tv_keys, pc_keys) = (Keys::new(), Keys::new());
    let (listener, address) = listen();
    let config = server_config(&tv_keys, &tv_keys, &rustls::version::TLS13);
    let (show, shown) = channel::<String>();
    let tv_fingerprint = tv_keys.fingerprint();
    let tv = thread::spawn(move || {
        let mut seen = Vec::new();
        let mut tv = Tv::accept(&listener, &config);
        tv.greet(false);
        let request = tv.expect("pair_request");
        seen.push("pair_request".to_string());
        let commit = wire::hex32(request["commit"].as_str().unwrap()).unwrap();
        if script == Script::Closed {
            tv.send(json!({"type": "pair_result", "ok": false, "reason": "closed"}));
            return seen;
        }
        let tv_nonce = [7; 32];
        let nonce = if script == Script::BadNonce { "AB".repeat(32) } else { wire::to_hex(&tv_nonce) };
        tv.send(json!({"type": "pair_nonce", "nonce": nonce}));
        let Some(reveal) = tv.read() else { return seen };
        seen.push("pair_reveal".to_string());
        let pc_nonce = wire::hex32(reveal["nonce"].as_str().unwrap()).unwrap();
        assert_eq!(pairing::commit(&pc_nonce), commit);
        let code = pairing::code(&tv_fingerprint, &tv.client_fingerprint(), &tv_nonce, &pc_nonce);
        if script == Script::TooEarly {
            tv.send(json!({"type": "pair_result", "ok": true}));
        } else {
            show.send(code).unwrap();
        }
        if let Some(message) = tv.read() {
            seen.push(message["type"].as_str().unwrap().to_string());
            let answer = match script {
                Script::Deny => json!({"type": "pair_result", "ok": false, "reason": "denied"}),
                _ => json!({"type": "pair_result", "ok": true}),
            };
            tv.send(answer);
            tv.read();
        }
        seen
    });
    let (type_it, typed) = channel();
    let result = pairing::pair(
        address,
        &pc_keys.identity(),
        &typed,
        &std::sync::atomic::AtomicBool::new(false),
        || {
            if let Ok(code) = shown.recv_timeout(std::time::Duration::from_secs(2)) {
                let wrong = format!("{:06}", (code.parse::<u32>().unwrap() + 1) % 1_000_000);
                let typed = if typed_wrong { wrong } else { format!(" {} {} ", &code[..3], &code[3..]) };
                type_it.send(typed).unwrap();
            }
        },
        || {},
    );
    if let Ok(paired) = &result {
        assert_eq!(paired.cert_sha256, wire::to_hex(&tv_keys.fingerprint()));
        assert_eq!((paired.tv_id.as_str(), paired.name.as_str()), ("tv-1", "Test TV"));
        assert_eq!(paired.last_address, address.to_string());
    }
    (tv.join().unwrap(), result)
}

#[test]
fn the_right_code_and_allow_pair() {
    let (seen, result) = run_pairing(Script::Allow, false);
    assert!(result.is_ok(), "{result:?}");
    assert_eq!(seen, ["pair_request", "pair_reveal", "pair_confirm"]);
}

#[test]
fn a_wrong_code_sends_no_confirmation() {
    let (seen, result) = run_pairing(Script::Allow, true);
    assert!(matches!(result, Err(PairError::WrongCode)));
    assert_eq!(seen, ["pair_request", "pair_reveal"]);
}

#[test]
fn nothing_is_pinned_without_the_tvs_yes() {
    let (_, result) = run_pairing(Script::Deny, false);
    assert!(matches!(result, Err(PairError::Refused(r)) if r == "denied"));
    let (seen, result) = run_pairing(Script::TooEarly, false);
    assert!(matches!(result, Err(PairError::Unexpected)));
    assert!(!seen.contains(&"pair_confirm".to_string()));
    let (_, result) = run_pairing(Script::BadNonce, false);
    assert!(matches!(result, Err(PairError::Unexpected)));
    let (_, result) = run_pairing(Script::Closed, false);
    assert!(matches!(result, Err(PairError::Refused(r)) if r == "closed"));
}

#[test]
fn a_peer_that_drips_bytes_cannot_hold_the_handshake() {
    use std::io::Write;
    use std::time::{Duration, Instant};

    let (listener, address) = listen();
    let peer = thread::spawn(move || {
        let (mut socket, _) = listener.accept().unwrap();
        // The start of a long handshake record, then one byte at a time, well within each read wait.
        let _ = socket.write_all(&[0x16, 0x03, 0x03, 0x40, 0x00]);
        let started = Instant::now();
        while started.elapsed() < Duration::from_secs(12) && socket.write_all(&[0]).is_ok() {
            thread::sleep(Duration::from_millis(20));
        }
    });
    let pc = Keys::new();
    let started = Instant::now();
    let result = Link::connect(address, &pc.certificate, &pc.key, None);
    let took = started.elapsed();
    assert!(matches!(&result, Err(ConnectError::Unreachable(e)) if e.kind() == std::io::ErrorKind::TimedOut));
    assert!(took < Duration::from_secs(7), "{took:?}");
    peer.join().unwrap();
}

#[test]
fn a_tv_that_drips_bytes_after_the_handshake_is_still_silent() {
    use std::time::{Duration, Instant};

    let (keys, pc) = (Keys::new(), Keys::new());
    let (listener, address) = listen();
    let config = server_config(&keys, &keys, &rustls::version::TLS13);
    let tv = thread::spawn(move || {
        let mut tv = Tv::accept(&listener, &config);
        tv.expect("hello");
        tv.drip(Duration::from_secs(25));
    });
    let mut link = Link::connect(address, &pc.certificate, &pc.key, None).unwrap();
    link.send(&json!({"type": "hello"})).unwrap();
    let started = Instant::now();
    let mut longest = Duration::ZERO;
    let error = loop {
        let call = Instant::now();
        let result = link.receive();
        longest = longest.max(call.elapsed());
        match result {
            Ok(message) => assert!(message.is_none(), "{message:?}"),
            Err(error) => break error,
        }
    };
    assert_eq!(error.kind(), std::io::ErrorKind::TimedOut, "{error}");
    // One call must come back quickly, so that pings and Ctrl+C are not held up.
    assert!(longest < Duration::from_secs(1), "{longest:?}");
    assert!(started.elapsed() < Duration::from_secs(17), "{:?}", started.elapsed());
    drop(link);
    tv.join().unwrap();
}
