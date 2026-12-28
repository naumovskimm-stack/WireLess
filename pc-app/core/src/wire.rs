//! Frames and the few values that come from the network (protocol.md sections 2 and 3).

use std::fmt;

use serde_json::Value;

pub const VERSION: i64 = 1;
pub const CONTROL_PORT: u16 = 47320;
pub const DATA_PORT: u16 = 3240;
pub const MAX_FRAME: usize = 65536;

/// Attach failures the TV keeps a device importable for.
pub const ATTACH_REASONS: [&str; 5] = ["refused", "timeout", "driver_missing", "driver_error", "network"];

pub fn sha256(parts: &[&[u8]]) -> [u8; 32] {
    let mut context = ring::digest::Context::new(&ring::digest::SHA256);
    for part in parts {
        context.update(part);
    }
    let mut out = [0; 32];
    out.copy_from_slice(context.finish().as_ref());
    out
}

pub fn to_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Lowercase hex, or None.
pub fn from_hex(text: &str) -> Option<Vec<u8>> {
    let digit = |c: u8| match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        _ => None,
    };
    if !text.len().is_multiple_of(2) {
        return None;
    }
    text.as_bytes().chunks(2).map(|p| Some(digit(p[0])? << 4 | digit(p[1])?)).collect()
}

/// Exactly 64 lowercase hex characters, or None.
pub fn hex32(text: &str) -> Option<[u8; 32]> {
    from_hex(text)?.try_into().ok()
}

/// A length-prefixed frame.
pub fn frame(message: &Value) -> std::io::Result<Vec<u8>> {
    let body = message.to_string().into_bytes();
    if body.len() > MAX_FRAME {
        return Err(invalid("message too large"));
    }
    let mut out = (body.len() as u32).to_be_bytes().to_vec();
    out.extend(body);
    Ok(out)
}

/// Removes and returns the first complete frame. An error means the connection must close.
pub fn take_frame(buffer: &mut Vec<u8>) -> std::io::Result<Option<Value>> {
    let Some(head) = buffer.first_chunk::<4>() else { return Ok(None) };
    let length = u32::from_be_bytes(*head) as usize;
    if !(1..=MAX_FRAME).contains(&length) {
        return Err(invalid("bad frame length"));
    }
    if buffer.len() < 4 + length {
        return Ok(None);
    }
    let value: Value = serde_json::from_slice(&buffer[4..4 + length]).map_err(|_| invalid("invalid JSON"))?;
    buffer.drain(..4 + length);
    if value.get("type").and_then(Value::as_str).is_none() {
        return Err(invalid("no type"));
    }
    Ok(Some(value))
}

pub fn invalid(what: &str) -> std::io::Error {
    std::io::Error::new(std::io::ErrorKind::InvalidData, what)
}

pub fn text<'a>(message: &'a Value, field: &str) -> Option<&'a str> {
    message.get(field)?.as_str()
}

/// Text from the peer, safe to print: no control characters, at most 64 characters.
pub fn clean(text: &str) -> String {
    text.chars().filter(|c| !c.is_control()).take(64).collect()
}

/// A bus ID that matches `^[0-9]{1,3}-[0-9]{1,3}$`; the only kind handed to the driver.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct BusId(String);

impl BusId {
    pub fn parse(text: &str) -> Option<BusId> {
        let part = |p: &str| (1..=3).contains(&p.len()) && p.bytes().all(|b| b.is_ascii_digit());
        let (bus, dev) = text.split_once('-')?;
        (part(bus) && part(dev)).then(|| BusId(text.to_string()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl fmt::Display for BusId {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str(&self.0)
    }
}

#[derive(Clone, Debug)]
pub struct Device {
    pub key: String,
    pub busid: BusId,
    pub name: String,
    /// The maker's name, sent only while the TV can rename the device.
    pub original_name: Option<String>,
    /// Whether vibration reaches the controller; sent only if the TV can switch it.
    pub rumble: Option<bool>,
    pub vid: String,
    pub pid: String,
    pub state: String,
    pub reason: Option<String>,
    /// One of [`KINDS`]; it only picks an icon.
    pub kind: String,
}

/// What a TV may call a device. Missing or unknown means "other".
const KINDS: [&str; 5] = ["controller", "keyboard", "drive", "serial", "other"];

impl Device {
    /// None for a device with a missing field or a bus ID that does not match the pattern.
    pub fn parse(value: &Value) -> Option<Device> {
        let field = |name| text(value, name).map(clean);
        Some(Device {
            key: text(value, "key")?.chars().filter(|c| !c.is_control()).take(200).collect(),
            busid: BusId::parse(text(value, "busid")?)?,
            name: field("name")?,
            original_name: field("original_name"),
            rumble: value.get("rumble").and_then(Value::as_bool),
            vid: field("vid")?,
            pid: field("pid")?,
            state: field("state")?,
            reason: field("reason"),
            kind: text(value, "kind").filter(|k| KINDS.contains(k)).unwrap_or("other").to_string(),
        })
    }

    pub fn importable(&self) -> bool {
        match self.state.as_str() {
            "enabled" | "attached" => true,
            "error" => self.reason.as_deref().is_some_and(|r| ATTACH_REASONS.contains(&r)),
            _ => false,
        }
    }

    /// The name and key for a log: only the last two characters of a serial number stay.
    pub fn label(&self) -> String {
        format!("{} ({}, bus {})", self.name, redact(&self.key), self.busid)
    }
}

pub fn redact(key: &str) -> String {
    let mut parts = key.splitn(3, ':');
    match (parts.next(), parts.next(), parts.next()) {
        (Some(vid), Some(pid), Some(serial)) if serial != "-" && serial != "?" => {
            let skip = serial.chars().count().saturating_sub(2);
            format!("{vid}:{pid}:..{}", serial.chars().skip(skip).collect::<String>())
        }
        _ => key.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn bus_ids_follow_the_protocol_pattern() {
        for good in ["1-4", "001-010", "999-999"] {
            assert!(BusId::parse(good).is_some(), "{good}");
        }
        for bad in ["", "1", "1-", "-4", "1-4 ", "1-4;calc", "1000-1", "1-1000", "a-1", "1-2-3", "--stop-all", "1.4", "١-4"] {
            assert!(BusId::parse(bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn frames_wait_for_all_bytes_and_refuse_damage() {
        let bytes = frame(&json!({"type": "ping"})).unwrap();
        let mut buffer = Vec::new();
        for (i, byte) in bytes.iter().enumerate() {
            buffer.push(*byte);
            assert_eq!(take_frame(&mut buffer).unwrap().is_some(), i == bytes.len() - 1);
        }
        for bad in [&[0, 0, 0, 0][..], &[0, 1, 0, 1], &[0xff; 4], &[0, 0, 0, 1, b'{'], &[0, 0, 0, 2, b'{', b'}']] {
            assert!(take_frame(&mut bad.to_vec()).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn a_device_kind_is_one_of_five_words() {
        // As a TV from before M3 sends it, without the field.
        let mut old = json!({"key": "k", "busid": "1-4", "name": "Pad", "vid": "2dc8",
            "pid": "310a", "state": "available", "reason": null});
        assert_eq!(Device::parse(&old).unwrap().kind, "other");
        for kind in KINDS {
            old["kind"] = json!(kind);
            assert_eq!(Device::parse(&old).unwrap().kind, kind);
        }
        for bad in [json!("joystick"), json!("Controller"), json!(3), json!(null)] {
            old["kind"] = bad;
            assert_eq!(Device::parse(&old).unwrap().kind, "other");
        }
    }

    #[test]
    fn serial_numbers_are_cut_for_logs() {
        assert_eq!(redact("054c:0ce6:SERIAL123"), "054c:0ce6:..23");
        assert_eq!(redact("054c:0ce6:-"), "054c:0ce6:-");
        assert_eq!(redact("054c:0ce6:?"), "054c:0ce6:?");
    }
}
