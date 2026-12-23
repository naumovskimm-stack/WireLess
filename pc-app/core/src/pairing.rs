//! Pairing from the PC side (protocol.md section 4).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, TryRecvError};
use std::time::{Duration, Instant};

use ring::rand::{SecureRandom, SystemRandom};
use serde_json::{json, Value};

use crate::config::{Identity, PairedTv};
use crate::link::{ConnectError, Link};
use crate::wire::{self, sha256};

const ANSWER: Duration = Duration::from_secs(10);
/// The TV closes pairing after two minutes.
const PAIRING: Duration = Duration::from_secs(130);

pub fn commit(pc_nonce: &[u8; 32]) -> [u8; 32] {
    sha256(&[pc_nonce])
}

/// The six digits both sides compute.
pub fn code(tv_cert: &[u8; 32], pc_cert: &[u8; 32], tv_nonce: &[u8; 32], pc_nonce: &[u8; 32]) -> String {
    let hash = sha256(&[b"wireless-pair-v1", tv_cert, pc_cert, tv_nonce, pc_nonce]);
    let number = u32::from_be_bytes([hash[0], hash[1], hash[2], hash[3]]);
    format!("{:06}", number % 1_000_000)
}

#[derive(Debug)]
pub enum PairError {
    Connect(ConnectError),
    Lost(std::io::Error),
    Version,
    /// The typed code differs from the one computed here.
    WrongCode,
    /// The TV's `pair_result` reason.
    Refused(String),
    /// The TV did something the protocol does not allow.
    Unexpected,
    Cancelled,
}

impl std::fmt::Display for PairError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        match self {
            PairError::Connect(e) => write!(f, "{e}"),
            PairError::Lost(e) => write!(f, "the connection was lost: {e}"),
            PairError::Version => write!(f, "the TV app and this program speak different versions; update both"),
            PairError::WrongCode => write!(f, "that is not the code. Nothing was paired; start again"),
            PairError::Refused(reason) => match reason.as_str() {
                "closed" => write!(f, "choose \"Pair a PC\" on the TV first"),
                "busy" => write!(f, "another PC is pairing with the TV"),
                "denied" => write!(f, "the TV user chose Deny"),
                "timeout" => write!(f, "pairing on the TV timed out"),
                _ => write!(f, "the TV refused pairing ({reason})"),
            },
            PairError::Unexpected => write!(f, "the TV sent an unexpected message"),
            PairError::Cancelled => write!(f, "cancelled"),
        }
    }
}

impl From<std::io::Error> for PairError {
    fn from(e: std::io::Error) -> Self {
        PairError::Lost(e)
    }
}

/// The TV's `hello`; also sends ours.
pub(crate) fn greet(link: &mut Link, identity: &Identity) -> Result<Value, PairError> {
    link.send(&json!({
        "type": "hello", "v": wire::VERSION, "device_id": identity.device_id,
        "name": identity.name, "app_version": env!("CARGO_PKG_VERSION"),
    }))?;
    let hello = link.expect(ANSWER)?;
    if wire::text(&hello, "type") == Some("error") && wire::text(&hello, "code") == Some("version") {
        return Err(PairError::Version);
    }
    if wire::text(&hello, "type") != Some("hello") {
        return Err(PairError::Unexpected);
    }
    if hello.get("v").and_then(Value::as_i64) != Some(wire::VERSION) {
        return Err(PairError::Version);
    }
    Ok(hello)
}

fn expect_type(message: Value, expected: &str) -> Result<Value, PairError> {
    match wire::text(&message, "type") {
        Some("pair_result") if message.get("ok").and_then(Value::as_bool) == Some(false) => {
            Err(PairError::Refused(wire::clean(wire::text(&message, "reason").unwrap_or("unknown"))))
        }
        Some(t) if t == expected => Ok(message),
        _ => Err(PairError::Unexpected),
    }
}

/// Pairs over a new connection to `address`. `typed` yields what the user types; `confirmed`
/// runs once the code matched. The TV is returned (to be pinned) only after that match and the
/// TV's `pair_result ok`. Setting `cancel` ends it at any waiting point.
pub fn pair(
    address: std::net::SocketAddrV4,
    identity: &Identity,
    typed: &Receiver<String>,
    cancel: &AtomicBool,
    ask: impl FnOnce(),
    confirmed: impl FnOnce(),
) -> Result<PairedTv, PairError> {
    let mut link = Link::connect(address, &identity.certificate, &identity.key, None).map_err(PairError::Connect)?;
    let hello = greet(&mut link, identity)?;
    let mut pc_nonce = [0; 32];
    SystemRandom::new().fill(&mut pc_nonce).map_err(|_| PairError::Unexpected)?;

    link.send(&json!({"type": "pair_request", "commit": wire::to_hex(&commit(&pc_nonce))}))?;
    let answer = expect_type(link.expect(ANSWER)?, "pair_nonce")?;
    let tv_nonce = wire::text(&answer, "nonce").and_then(wire::hex32).ok_or(PairError::Unexpected)?;
    link.send(&json!({"type": "pair_reveal", "nonce": wire::to_hex(&pc_nonce)}))?;
    let code = code(&link.fingerprint, &sha256(&[&identity.certificate]), &tv_nonce, &pc_nonce);

    ask();
    let started = Instant::now();
    let answer = loop {
        if cancel.load(Ordering::SeqCst) {
            return Err(PairError::Cancelled);
        }
        // Anything but a refusal here is wrong: the TV cannot accept before we confirm.
        if let Some(message) = link.receive()? {
            expect_type(message, "error")?;
            return Err(PairError::Unexpected);
        }
        match typed.try_recv() {
            Ok(text) => break text,
            Err(TryRecvError::Disconnected) => return Err(PairError::Cancelled),
            Err(TryRecvError::Empty) => {}
        }
        if started.elapsed() >= PAIRING {
            return Err(PairError::Refused("timeout".into()));
        }
    };
    if answer.chars().filter(|c| !c.is_whitespace()).collect::<String>() != code {
        return Err(PairError::WrongCode);
    }
    link.send(&json!({"type": "pair_confirm"}))?;
    confirmed();
    let asked = Instant::now();
    let result = loop {
        if cancel.load(Ordering::SeqCst) {
            return Err(PairError::Cancelled);
        }
        if let Some(message) = link.receive()? {
            break expect_type(message, "pair_result")?;
        }
        if asked.elapsed() >= PAIRING {
            return Err(PairError::Refused("timeout".into()));
        }
    };
    if result.get("ok").and_then(Value::as_bool) != Some(true) {
        return Err(PairError::Unexpected);
    }
    Ok(PairedTv {
        tv_id: wire::clean(wire::text(&hello, "device_id").unwrap_or_default()),
        name: wire::clean(wire::text(&hello, "name").unwrap_or("TV")),
        cert_sha256: wire::to_hex(&link.fingerprint),
        last_address: address.to_string(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_from_the_protocol() {
        for (tv, pc, tv_nonce, pc_nonce, start, expected) in [
            (0x11, 0x22, 0x33, 0x44, "bb391415", "366641"),
            (0x00, 0xff, 0x01, 0x02, "75877bb4", "274831"),
            (0xaa, 0xbb, 0xcc, 0xdd, "2b26816b", "904934"),
        ] {
            assert!(wire::to_hex(&commit(&[pc_nonce; 32])).starts_with(start));
            assert_eq!(code(&[tv; 32], &[pc; 32], &[tv_nonce; 32], &[pc_nonce; 32]), expected);
        }
    }
}
